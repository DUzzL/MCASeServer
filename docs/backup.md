# Backups und Datensicherheit beim Schreiben

> **MCASeServer legt keine automatischen Backups an.** Vor jeder schreibenden Operation (Löschen, Import, Defragmentieren,
> Feldänderung, Chunk-/NBT-Editor, Swap, auch als „beim nächsten Serverstart anwenden“) selbst ein aktuelles Backup der
> Welt erstellen. Das Panel verlangt dafür eine ausdrückliche Bestätigung („Ich habe ein aktuelles Backup dieser Welt“) und
> zusätzlich das Passwort des Operators (bei eingerichtetem TOTP auch den Code). Die Bestätigung ersetzt kein Backup.

Dieses Dokument beschreibt, wie ein Backup vor Schreiboperationen angelegt wird, wie die Absicherung im Mod funktioniert und
wo sie endet. Der Ablauf einer Schreiboperation steht in [`architecture.md`](architecture.md) §8, der Betrieb in
[`operation.md`](operation.md).

## 1. Was gesichert werden muss

| Was | Pfad | Warum |
|---|---|---|
| Die Welt | der Weltordner (`level-name` aus `server.properties`, einschließlich `dimensions/`, `players/`, `level.dat`) | Die Daten, die geändert werden. Das Journal `mcaseserver-journal/` liegt im Weltordner und gehört dazu. |
| Daten des Mods | `mcaseserver/` | Konten (`accounts.json`), vorgemerkte Schreibvorgänge (`state/pending/`), Ergebnisse, Skriptarchiv |
| Konfiguration | `config/mcaseserver.json` | Ohne sie startet das Panel mit Standardwerten |
| Operatorliste | `ops.json` | Der Zugang folgt dieser Liste |

Nur die Welt zu sichern genügt für eine Rücknahme einer Operation. Wer auch die Konten behalten will, sichert die
übrigen Verzeichnisse mit. Das Audit-Log (`logs/mcaseserver-audit-*.log`) ist ein Protokoll und wird bei Bedarf separat
archiviert.

## 2. Backup anlegen

### 2.1 Server gestoppt (sicherste Variante)

1. Server mit `/stop` beenden.
2. Weltordner (und die Verzeichnisse aus Abschnitt 1) kopieren oder archivieren.
3. Die Kopie prüfen (Dateigröße, Archiv entpackbar, Stichprobe).
4. Server starten.

Wurden Schreibvorgänge für den nächsten Start vorgemerkt (Variante „Beim nächsten Serverstart anwenden“), ist **dieser** Weg
der richtige: Das Backup entsteht, nachdem der Server gestoppt wurde und bevor er wieder startet. Die vorgemerkten
Operationen laufen unmittelbar beim Start, vor dem Laden der Welt; ein früher angelegtes Backup bildet dann möglicherweise
nicht mehr den letzten Spielstand ab.

### 2.2 Server läuft (`/save-off`)

```text
/save-all flush
/save-off
```

Danach den Weltordner kopieren und anschließend wieder einschalten:

```text
/save-on
```

Beachten:

- `/save-all flush` schreibt alle Änderungen auf die Platte, `/save-off` hält den Server vom weiteren Schreiben ab. Erst
  dann ist die Kopie konsistent.
- **`/save-on` nicht vergessen.** Bleibt das Speichern ausgeschaltet, gehen Änderungen der Spieler verloren, und die
  Welt wird nicht mehr gesichert.
- Solange `/save-off` aktiv ist, speichert das Panel vor Filterläufen, Exporten und Bild-Exporten nicht selbst (der
  Vorab-Flush ist dann wirkungslos); die Jobs lesen den Stand auf der Platte.
- Eine Schreiboperation des Panels braucht den normalen Speicherbetrieb: Sie schaltet das automatische Speichern während der
  Wartung selbst aus und danach wieder auf den vorherigen Wert. Das Backup deshalb **vor** dem Start der Operation abschließen
  und mit `/save-on` wieder einschalten. Ist das Speichern ausgeschaltet, werden Chunks nach dem Code-Stand von
  Minecraft 26.3 nicht entladen (architecture.md §8.2); es ist zu erwarten, dass die Operation nach
  `write.unloadTimeoutSeconds` abbricht, ohne etwas zu ändern. Dieses Verhalten ist nicht eigens getestet.
- Kopiert werden Dateien, die der Server noch geöffnet hat. Auf Windows kann das Kopieren einzelner Dateien scheitern.
  Dann besser einen Snapshot oder die gestoppte Variante nutzen.

### 2.3 Snapshots und Hoster-Backups

Dateisystem-Snapshots (LVM, ZFS, Btrfs, VM-Snapshots) oder die Backup-Funktion des Hosters sind geeignet, wenn sie den
Weltordner zu einem Zeitpunkt festhalten. Auch hier gilt: erst `/save-all flush` und `/save-off`, Snapshot auslösen, dann
`/save-on`, oder den Server vorher stoppen. Gelegentlich einen Rücksprung testen: Ein Backup, das sich nie
zurückspielen ließ, ist keines.

## 3. Wie Schreiboperationen abgesichert sind

Jede schreibende Operation läuft so ab (Einzelheiten in [`architecture.md`](architecture.md) §8):

1. **Plan ohne Schreiben.** Das Panel berechnet die genaue Wirkung (Chunks je Datei, gelöschte und neu geschriebene Dateien,
   übersprungene Regionen) und zeigt sie an. Der Plan gilt 10 Minuten und ist einmal verwendbar.
2. **Bestätigung.** Backup-Checkbox, frisches Passwort und gegebenenfalls TOTP-Code im selben Request.
3. **Wartungsmodus** (Variante „jetzt“). Alle Spieler werden gekickt und Joins gesperrt; die betroffenen Chunks werden
   gespeichert, entladen und für den Server gesperrt. Lassen sich Chunks nicht entladen (zum Beispiel wegen `/forceload`,
   Portalen, Enderperlen oder des Drachenkampfs), bricht die Operation ab, ohne etwas zu ändern.
4. **Journalierte Transaktion pro Regionskoordinate.** Region-, Entities- und POI-Datei sowie `.mcc`-Dateien einer Region werden
   gemeinsam ersetzt:
   - Das Manifest (`<Welt>/mcaseserver-journal/<id>.json`) hält Zieldateien und Hashes fest, bevor etwas verändert wird.
   - Neue Inhalte entstehen als Temp-Dateien (`<ziel>.mcase-tmp-<id>`) im selben Ordner, werden mit `fsync` geschrieben und
     zurückgelesen und gegen den erwarteten Inhalt geprüft. Behaltene Chunks werden als rohe komprimierte Bytes
     übernommen und Byte für Byte verglichen.
   - Erst dann folgt der Wechsel: Originale wandern als Undo-Dateien (`<ziel>.mcase-undo-<id>`) zur Seite, die neuen Dateien
     werden per atomarer Umbenennung eingesetzt.
   - Nach erfolgreichem Abschluss werden Undo-Dateien und Manifest gelöscht.
5. **Recovery beim Serverstart** (vor dem Laden der Welt):

   | Zustand beim Absturz | Aktion |
   |---|---|
   | vor dem Wechsel (`PREPARED`) | Temp-Dateien löschen; die Welt ist unverändert |
   | während des Wechsels (`COMMITTING`) | vollständig vorwärts, wenn jede Datei den neuen Zustand erreichen kann; sonst vollständig zurück; sonst `UNRESOLVED` |
   | nach dem Wechsel (`COMMITTED`) | aufräumen |

   Die Ergebnisse stehen im Server-Log (`MCASeServer RECOVERY ...`) und im Audit-Log (`recovery.rolled_back`,
   `recovery.rolled_forward`, `recovery.cleaned_up`, `recovery.unresolved`).
6. **Bei `UNRESOLVED` bleibt alles liegen**: Nichts wird verschoben, Undo- und Temp-Dateien bleiben neben den Zieldateien für
   eine manuelle Reparatur erhalten, und Schreiboperationen des Panels sind bis zum nächsten Neustart gesperrt (Banner im
   Panel, `writes_blocked`). Im Zweifel das Backup einspielen.
7. Eine Transaktion pro Region wird nie halb abgebrochen. Ein Abbruch durch den Operator wirkt zwischen den Regionen. Das
   Ergebnis nennt `regionsDone` von `regionsPlanned`; die bereits abgeschlossenen Regionen bleiben geändert.

Beim Vorab-Prüfen gilt zusätzlich: Beschädigte oder nicht verarbeitbare Chunks, die behalten werden müssten, werden nie still
verworfen; die betroffene Region wird im Plan übersprungen und aufgelistet. Chunks mit einer DataVersion über 5023 werden nie
geschrieben.

## 4. Was das Journal nicht ersetzt

Journal, Verifikation und Recovery schützen vor **Abstürzen und Teilausfällen während einer Transaktion**. Sie sind kein
Backup:

- Nach einer erfolgreichen Operation gibt es **kein Rückgängig**. Die Undo-Dateien existieren nur während der Transaktion.
- Sie prüfen nicht, ob die Auswahl **inhaltlich richtig** war (falsche Selektion, falscher Filter, falsche Dimension, unsinniges
  NBT im Editor). Das Panel führt aus, was bestätigt wurde.
- Sie schützen nicht vor Datenträgerfehlern, Dateisystemfehlern, Ransomware, Fehlern von Fremd-Tools oder Fehlern des
  Betreibers außerhalb des Panels.
- Unter Windows ist ein `fsync` des Verzeichnisses nicht möglich; dort verlässt sich der Mod auf das NTFS-Journaling.
- Eine laufende Quelle bei einem Import ist nicht eingefroren: Bestätigt wird die Anzahl der Chunks, nicht deren Inhalt.
- Bei einer unterbrochenen Transaktion ohne Manifest können `*.mcase-tmp-*`-Dateien übrig bleiben. Sie sind für die Welt
  harmlos und werden bisher nicht automatisch aufgeräumt.
- Schreiboperationen, die als „beim nächsten Serverstart anwenden“ vorgemerkt wurden, laufen ohne dass jemand zusieht. Ihr
  Ergebnis erscheint erst danach in der Auftragsliste (Besitzer „Neustart“) und im Audit-Log.

## 5. Einspielen eines Backups

1. Server stoppen.
2. Den Weltordner durch die gesicherte Kopie **ersetzen** (nicht zusammenführen), damit Regionsdateien und das Journal aus
   demselben Zeitpunkt stammen.
3. Bei Bedarf `mcaseserver/`, `config/mcaseserver.json` und `ops.json` zurückspielen. Vorgemerkte Schreibvorgänge in
   `mcaseserver/state/pending/` sind Teil dieses Verzeichnisses: Nach dem Einspielen einer älteren Welt prüfen, ob dort noch
   Einträge liegen, die nicht mehr gelten sollen, und sie im Panel abbrechen (oder die Dateien löschen).
4. Server starten und das Log auf `MCASeServer RECOVERY` prüfen.
