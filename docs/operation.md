# MCASeServer – Betrieb

Dieses Dokument richtet sich an Betreiber und Operatoren: wer was darf, wo das Audit-Log liegt und welche Ereignisse es kennt,
wie Aufträge, vorgemerkte Schreibvorgänge und der Wartungsmodus funktionieren, wie Groovy-Skripte benutzt werden und was bei
Störungen zu tun ist. Installation und Konfiguration: [`installation.md`](installation.md). Sicherheitskonzept:
[`security.md`](security.md).

> **Backups:** MCASeServer legt **keine** automatischen Backups an. Vor jeder schreibenden Operation (Löschen, Import,
> Defragmentieren, Feldänderung, Chunk-/NBT-Editor, Swap; auch wenn sie für den nächsten Serverstart vorgemerkt wird) selbst
> ein aktuelles Backup der Welt erstellen: [`backup.md`](backup.md). Während einer Schreiboperation werden **alle Spieler
> gekickt** und Joins gesperrt, bis sie beendet ist.

## 1. Rollen und Rechte

Das Panel kennt keine eigene Rollenverwaltung. Die Berechtigung ergibt sich aus dem **aktuellen OP-Status** im Spiel.

| Wer | Rechte im Panel |
|---|---|
| Spieler ohne OP oder OP unter `auth.minPermissionLevel` | keinen. Das Panel antwortet bei der Anmeldung wie bei jedem Fehlversuch („Anmeldung fehlgeschlagen“). |
| Operator ab `minPermissionLevel`, noch ohne Panel-Passwort | kann sich per Setup-Link ein Passwort setzen oder per `/mcaseserver login` anmelden. Eine so erzeugte Session darf lesen; Schreiben verlangt ein Passwort und ist ohne eines nicht möglich. |
| Operator mit Passwort | Karte, Statistik, Filter, Export (ZIP und Bild), Overlays und Chunk-Editor lesen; Schreiboperationen planen und mit frischem Passwort (und TOTP-Code) ausführen |
| Operator mit Passwort, bei aktivierten Skripten | zusätzlich Groovy-Skripte nach einer Passwortbestätigung der Session (Abschnitt 6) |
| Stufe 4 oder Server-Konsole | zusätzlich `sessions revoke-all`, `totp reset`, `account remove`, `reload-tls` |
| Host-Administrator | voller Zugriff auf Dateien und damit auf alles; das Panel schützt davor nicht |

Alle zugelassenen Operatoren haben im Panel dieselben Rechte. Daraus folgt:

- Entzieht der Server einem Spieler OP (oder senkt die Stufe unter `minPermissionLevel`), sind dessen Sessions sofort ungültig
  (`session.revoked` mit `reason=op_lost`). Bereits laufende **Lesejobs** werden dabei nicht abgebrochen und laufen zu Ende; ein
  Schreibjob prüft vor dem Betreten der Wartung erneut, ob der Operator noch berechtigt ist, und endet sonst ohne Änderung.
- **Jeder Operator sieht die Auftragsliste aller Operatoren**, kann aber nur **eigene** Aufträge abbrechen.
- Exportdateien, Uploads und Filterergebnisse sind an das erzeugende Konto gebunden; andere Operatoren erhalten `404`.
- **Jeder Operator kann vorgemerkte Schreibvorgänge anderer sehen und abbrechen** (Abschnitt 4). Das ist als Sicherheitsventil
  gewollt: Verliert ein Operator das Vertrauen, kann jeder andere dessen Vormerkung vor dem nächsten Start streichen.
- Ein kompromittiertes Operator-Konto mit Passwort (und TOTP) kann die Welt zerstören. Gegenmaßnahmen sind Step-up,
  Backup-Pflichtbestätigung und Audit-Log; das Backup bleibt die eigentliche Absicherung.

Zum zweiten Faktor: Eine Session, die per Setup-Link oder `/mcaseserver login` entsteht, wird ohne TOTP-Code erzeugt, weil der Besitz der
Spielerkonto-Identität im Spiel als Nachweis gilt. Ist `auth.requireTotp` gesetzt und für das Konto noch kein TOTP eingerichtet,
ist die Session eingeschränkt, bis TOTP eingerichtet wurde. Hat das Konto TOTP bereits, ist die Session ohne Code nutzbar. Schreibende Operationen verlangen
in jedem Fall in ihrem Ausführen-Request Passwort **und** TOTP-Code, sofern TOTP eingerichtet ist. Ohne eingerichtetes TOTP schützt nur das Passwort,
und `/mcaseserver setup` kann das Passwort eines Kontos im Spiel ersetzen (der Weg ist für berechtigte Operatoren bei `online-mode=true` nicht abschaltbar;
`auth.allowIngameTokenLogin: false` schließt nur `/mcaseserver login`). Betreiber, die das nicht hinnehmen wollen, richten für alle Operatoren TOTP ein
(`auth.requireTotp: true`) und vergeben OP im Spiel nur an zuverlässige Personen.

## 2. Audit-Log

### 2.1 Ablage und Format

- Ordner `logs/` im Serverordner, eine Datei pro UTC-Tag: **`logs/mcaseserver-audit-YYYY-MM-DD.log`**.
- JSON Lines: ein Ereignis pro Zeile, jede Zeile wird mit einem Schreibvorgang angehängt und auf die Platte geschrieben.
  Auf POSIX-Systemen hat die Datei die Rechte `600`.
- Aufbewahrung: `audit.retentionDays` (Standard 90). Ältere Dateien mit passendem Namen werden beim Start und beim Tageswechsel
  gelöscht, andere Dateien nie.
- Tagesgrenze: Eine Datei wächst höchstens auf **256 MiB** pro Tag. Danach werden weitere Ereignisse verworfen, und genau
  eine Zeile `{"type":"audit.overflow", ...}` hält fest, dass das geschah. `/mcaseserver status` zeigt eine Warnung, wenn
  Einträge nicht geschrieben werden konnten.
- Nie protokolliert: Passwörter, Tokens, Session-IDs, Cookies, TOTP-Codes und -Secrets. Detailwerte, deren Schlüssel
  `password`, `token`, `session`, `cookie`, `totp` oder `secret` enthalten, erscheinen als `[redacted]`. Steuerzeichen und
  Zeilenumbrüche aus Eingaben werden entfernt (Schutz gegen Log-Injection).
- Pfade absoluter Dateien erscheinen in Fehlertexten, die Operatoren sehen, nur mit ihrem letzten Element.

Beispiel einer Zeile:

```json
{"time":"2026-10-27T09:14:03.512Z","type":"ops.execute","account":"069a79f4-44e9-4726-a5be-fca90e38aaf5","accountName":"Admin","clientIp":"203.0.113.10","userAgent":"Mozilla/5.0 ...","sessionTag":"a1b2c3d4","details":{"chunks":"128","dimension":"minecraft:overworld","operation":"delete","opId":"del-...","regions":"4"}}
```

Felder: `time`, `type`, `account` (UUID), `accountName`, `clientIp`, `proxyChain`, `userAgent` (gekürzt), `sessionTag` (gekürzter Hash der
Session-ID), `result`, `details`. Nicht vorhandene Felder fehlen.

### 2.2 Ereignisse

| Ereignis | Wann | Wichtige Details |
|---|---|---|
| `panel.started`, `panel.stopped` | Panel startet/stoppt | `address`, `tls` |
| `tls.reloaded` | `/mcaseserver reload-tls` | |
| `login.success` | Anmeldung | `method` = `password` oder `ingame_token` |
| `login.failure` | Fehlversuch | `reason` = `unknown_or_not_op`, `permission_level`, `no_password`, `bad_password`, `bad_totp`, `totp_required_not_enrolled` (nur hier, nie in der Antwort) |
| `login.rate_limited`, `login.busy` | Anmelde-Limit erreicht; Passwort-Hashing ausgelastet | |
| `login.store_error`, `setup.store_error` | Konto konnte nicht gespeichert werden | `error` |
| `setup.token_issued`, `login.token_issued` | `/mcaseserver setup` bzw. `login` | bei `setup.token_issued`: `issuedBy` |
| `setup.success`, `setup.failure` | Setup-Link eingelöst bzw. abgelehnt | `revokedSessions`; `reason` = `token` oder `not_op` |
| `token_login.failure` | Einmal-Login abgelehnt | |
| `logout` | Abmeldung | |
| `session.revoked` | Session beendet | `reason` = `op_lost`, `account_removed`, `credentials_changed` |
| `session.client_changed` | IP-Adresse oder Browser einer Session hat gewechselt | |
| `sessions.revoked_by_admin`, `sessions.revoked_all` | Befehle `sessions revoke` bzw. `revoke-all` | `by`, `count` |
| `stepup.success`, `stepup.failure` | Passwortbestätigung (Skripte, Schreiboperationen) | |
| `password.changed`, `totp.enabled`, `totp.reset`, `account.removed` | Konto geändert | `by` bei Befehlen |
| `notify.failed` | Benachrichtigung an den Kontoinhaber im Spiel nicht zugestellt | `error` |
| `ops.plan` | Plan berechnet | `operation`, `dimension`, `units` bzw. `regions`, `chunks`, je nach Typ `fields`, `force`, `chunk`, `parts`, Quelle |
| `ops.execute` | Ausführung gestartet | `opId`, `operation`, `dimension`, `regions`, `chunks` |
| `ops.result` | Ergebnis einer Schreiboperation | `opId`, `status` (`completed`, `changed_since_plan`, `cancelled`, `aborted`, `failed`, `not_started`), `regionsDone`, `chunksDeleted` bzw. `chunksAffected`, `worldUnchanged`, `detail` |
| `ops.scheduled` | Vorgemerkt für den nächsten Start | `scheduledId`, `operation`, `dimension`, `units`, `chunks` |
| `ops.scheduled.cancel` | Vormerkung gestrichen | `scheduledId` |
| `ops.scheduled.result` | Ergebnis beim Start | `scheduledId`, `operation`, `dimension`, `status`, `detail`, `regionsDone` |
| `recovery.rolled_back`, `recovery.rolled_forward`, `recovery.cleaned_up`, `recovery.unresolved` | Recovery beim Start, je Transaktion | `tx`, `files`, `detail` |
| `export.created` | Export (ZIP oder `kind=image`) fertig | `dimension`, `chunks`, `bytes` |
| `export.download` | Download gestartet | `exportId` |
| `upload.ready` | Upload geprüft | `uploadId`, `bytes`, `files` |
| `script.used` | Skript in Filter oder Feldänderung benutzt | `kind` (`filter` oder `fields`), `sha256`, `length` |
| `audit.overflow` | Tageslimit erreicht | `limitBytes` |

Wiederholbare Ereignisse, die ein nicht angemeldeter Client beliebig oft auslösen kann (`login.rate_limited`, `login.busy`,
`login.failure`, `setup.failure`, `token_login.failure`), werden gedrosselt: höchstens eine Zeile pro Ereignisart und Client-Adresse
und Minute; die nächste Zeile trägt in `suppressed` die Zahl der ausgelassenen Ereignisse.

Konfigurationswarnungen, Kicks von Spielern und das Ablaufen von Sessions haben keinen eigenen Audit-Eintrag. Warnungen stehen im
Server-Log, der Kick ist Teil von `ops.execute`.

## 3. Aufträge (Jobs)

Jeder längere Vorgang ist ein Auftrag: Statistik (`stats`, `stats-deep`), Filterlauf, Planung (`plan-<typ>`), Export, Bild-Export
(`image`), Upload-Prüfung (`upload`) und jede Schreiboperation. Die Liste im Panel zeigt Typ, Besitzer, Fortschritt und Ergebnis.

- Zustände: `QUEUED`, `RUNNING`, `CANCELLING`, `SUCCEEDED`, `FAILED`, `CANCELLED`.
- Lesejobs laufen parallel bis `limits.maxConcurrentJobs`; **Schreibjobs laufen strikt nacheinander**.
- Pro Konto sind höchstens **8** unfertige Aufträge erlaubt, insgesamt höchstens 32 wartende. Weitere Anfragen erhalten `429 too_many_jobs`.
- Abbrechen kann nur der Besitzer (Schaltfläche oder `POST /api/jobs/cancel`). Ein Abbruch wirkt zwischen zwei Regionen, nie innerhalb
  einer Transaktion; das Ergebnis nennt `regionsDone` von `regionsPlanned`. Ein vor dem Start abgebrochener Schreibjob kickt niemanden.
- Ergebnisse bleiben `jobs.retentionDays` (Standard 14) in der Liste. Lesejobs liegen nur im Speicher; **Schreibjobs werden in
  `mcaseserver/jobs/<id>.json` gespeichert**. Ein beim Neustart noch als laufend gespeicherter Schreibjob erscheint als `FAILED`
  („Unterbrochen …“); was mit den Dateien geschah, steht in der Recovery (Server-Log und Audit-Log).
- Exporte und Uploads: Exportdateien liegen in `mcaseserver/exports/` und werden nach `jobs.exportRetentionHours` gelöscht.
  Pro Konto sind höchstens 8 Exporte (inklusive Bilder und wartender) erlaubt (`429 too_many_exports`), höchstens 4 behaltene und 2 aktive
  Uploads (`429 too_many_uploads`). Uploads werden beim Start gelöscht.
- Planungen und Filterergebnisse im Speicher: höchstens 2 offene Pläne je Konto und 8 insgesamt (10 Minuten, einmal verwendbar);
  Filterergebnisse höchstens 8 je Konto, 32 insgesamt, 30 Minuten.
- Ein Operator kann den Speicherplatz bis zu diesen Kontingenten belegen. Betreiber sollten den Platz auf dem Datenträger des
  Serverordners überwachen.

## 4. Für den nächsten Serverstart vorgemerkte Schreibvorgänge

Beim Ausführen einer Schreiboperation fragt das Panel „Wann ausführen?“:

- **Jetzt:** Wartungsmodus (Abschnitt 5), alle Spieler werden gekickt.
- **Beim nächsten Serverstart:** Niemand wird gekickt, und die Welt wird jetzt **nicht** verändert. Auch hier sind Backup-Bestätigung
  und ein frisches Passwort (und TOTP-Code) Pflicht.

### 4.1 Was gespeichert wird

Die Vormerkung liegt in `mcaseserver/state/pending/<id>.json` (`<id>` = 24 Hex-Zeichen). Sie enthält Operation, Dimension, den
bestätigten Antrag (nur erlaubte Felder je Operation, ein Filterergebnis wird durch die zugehörige Selektion ersetzt), das Konto,
dessen Namen und Versionsstand der Zugangsdaten, die bestätigte Chunkzahl je Einheit und die Anzahl der Chunks. Höchstens
**8** Vormerkungen gleichzeitig (`409 too_many_scheduled`). Nicht vormerkbar ist ein Import aus einem Upload
(`400 restart_not_supported`): Uploads überleben keinen Neustart.

Die Liste der Vormerkungen zeigt das Panel in der Seitenleiste („Für den Serverstart vorgemerkt“); die API dazu sind
`GET /api/ops/scheduled` und `POST /api/ops/scheduled/cancel` (Audit: `ops.scheduled.cancel`). **Jeder Operator kann Vormerkungen
anderer sehen und abbrechen.**

### 4.2 Ausführung beim Start

Die Ausführung erfolgt im Ereignis `SERVER_STARTING`, **nach** der Recovery und **bevor** eine Welt geladen wird. Sie
läuft nur, wenn:

- die Recovery keine ungelöste Transaktion hinterlassen hat (sonst: Fehler im Log, nichts wird angewendet),
- die Konfiguration gültig und `enabled: true` ist (sonst bleiben die Vormerkungen liegen und werden bei einem späteren Start mit
  aktivem Panel angewendet),
- `accounts.json` lesbar ist (sonst: Fehler im Log, nichts wird angewendet).

Jede Vormerkung wird einzeln geprüft:

1. Der bestätigende Operator muss laut `ops.json` noch die Mindeststufe haben, ein Passwort besitzen und seit der Bestätigung weder sein
   Passwort noch sein TOTP geändert haben (Versionsstand der Zugangsdaten). Sonst Status `not_authorized`; es wird nichts geschrieben.
2. Die Dimension muss gültig sein und im Ordner `dimensions/` der Welt liegen (strenge Bezeichner ohne Pfadanteile).
3. Der Antrag wird **neu geplant** wie im Panel. Die Zahl der betroffenen Chunks je Einheit muss mit der bestätigten Zahl übereinstimmen,
   sonst Status `changed_since_plan`; es wird nichts geschrieben.
4. Dann läuft die Operation mit denselben Transaktionen wie im Panel, ohne Wartungsmodus (es sind keine Spieler verbunden, die Welt ist nicht
   geladen).

Zustandsdateien: Die Vormerkung wird vor der ersten Transaktion in `<id>.running` umbenannt. Fand der Server beim nächsten Start noch eine
`.running`-Datei, meldet er `interrupted` (der Server wurde während der Ausführung beendet; die Recovery hat jede Region abgeschlossen oder
zurückgesetzt) und führt sie **nicht** erneut aus. Abgelehnte oder fehlgeschlagene Vormerkungen werden zu `<id>.failed` und bleiben zur
Ansicht erhalten; sie werden nie automatisch gelöscht. Fertig ausgeführte Vormerkungen werden gelöscht.

### 4.3 Wo das Ergebnis steht

- Im Panel als **fertiger Auftrag** mit dem Besitzer „Neustart“ (Meldung „Beim Serverstart ausgeführt“ bzw. „Beim Serverstart: <Grund>“). Das gilt für Vormerkungen, die geprüft oder ausgeführt wurden; ein gefundenes
  `.running` (`interrupted`) erscheint nur im Audit-Log und im Server-Log.
- Im Audit-Log als `ops.scheduled.result` mit `status` (`completed`, `changed_since_plan`, `not_authorized`, `failed`, `interrupted`, bei
  teilweisem Lauf auch `aborted` u. a.) und `detail`.
- Im Server-Log: WARN bei Erfolg, ERROR sonst (`MCASeServer: scheduled write ... NOT applied`).

Wer vorgemerkt hat, sollte nach dem Start das Ergebnis prüfen. Ein Backup für diesen Weg wird nach dem Stoppen des Servers und **vor** dem Start
angelegt ([`backup.md`](backup.md) §2.1).

Skripte: Enthält eine vorgemerkte Feldänderung Groovy-Code, wird er beim Start nur kompiliert und ausgeführt, wenn `features.unsafeScripts`
dann aktiv ist; andernfalls scheitert die Vormerkung.

## 5. Wartungsmodus

Eine Schreiboperation mit „Jetzt ausführen“ versetzt den Server in einen sicheren Zustand (Details: [`architecture.md`](architecture.md) §8.2):

1. Der Marker `mcaseserver/state/maintenance.json` wird geschrieben.
2. **Alle Spieler werden gekickt**, Joins sind gesperrt. Der Kick-Text ist `write.kickMessage`, sonst der eingebaute
   Text („Weltbearbeitung (…) durch <Name> läuft. Bitte in einigen Minuten erneut verbinden.“). Es ist ratsam, vorher anzukündigen.
3. Der Server speichert; das Panel wartet bis zu `write.unloadTimeoutSeconds` (Standard 60 Sekunden), bis die betroffenen Chunks, Entities und
   POI-Daten entladen und geschrieben sind.
4. Autosave wird ausgeschaltet, Datei-Handles werden freigegeben, und ein Wachposten meldet unerwartete Zugriffe des Servers auf die
   gesperrten Regionen. Danach laufen die Transaktionen pro Regionskoordinate.
5. Im Normalfall und bei jedem Fehler stellt das Panel den Normalbetrieb wieder her: Wachposten lösen, Autosave auf den vorherigen Wert, Joins
   erlauben, Marker löschen.

Während der Wartung liefern Kacheln `503`; Statistik- und Planungsjobs pausieren. Fährt der Server während einer Schreiboperation herunter, führt das
Panel die laufende Regionstransaktion zu Ende (es wartet dafür bis zu 90 Sekunden), die Recovery beim nächsten Start räumt sonst auf.

Findet der Server beim Start einen Wartungsmarker, protokolliert er eine Warnung und löscht ihn; Join-Sperre und Autosave-Pause sind nur im Speicher
und nach einem Neustart weg.

## 6. Groovy-Skripte (nur mit `features.unsafeScripts`)

> **Warnung:** Skripte sind beliebiger Code im Serverprozess. Das ist **keine Sandbox** und kann auch nicht eine werden: Ein Skript kann alle Dateien lesen
> und schreiben, die der Server lesen und schreiben darf, Verbindungen öffnen, Threads starten und die JVM beenden. Das Zeitlimit schützt nur vor
> Versehen. Wer die Funktion aktiviert, gibt jedem Operator mit Passwort Zugriff auf den Host. Nur aktivieren, wenn **alle** Panel-Nutzer
> uneingeschränkt vertrauenswürdig sind.

### 6.1 Freischaltung

1. In `config/mcaseserver.json` `features.unsafeScripts: true` setzen und den Server neu starten. Nur dort ist der Schalter änderbar. Der Server
   protokolliert beim Start eine WARN-Zeile (`features.unsafeScripts is ENABLED ...`). Ohne den Schalter wird Groovy nicht geladen.
2. Pro Session muss das Passwort innerhalb des **Step-up-Fensters** bestätigt worden sein (`POST /api/auth/step-up`, im Panel eine Passwortabfrage;
   bei eingerichtetem TOTP auch der Code). Das Fenster beträgt `max(2, auth.stepUpGraceMinutes)` Minuten.
3. Fehlercodes: `scripts_disabled` (`400`): Schalter aus. `scripts_require_step_up` (`403`): Passwortbestätigung fehlt oder ist abgelaufen.

Dies gilt unabhängig davon, ob das Skript nur liest: Skripte dürfen auch schreiben. Jede Schreiboperation verlangt zusätzlich Plan, Backup-Bestätigung und
Passwort wie üblich.

### 6.2 Wo Skripte erlaubt sind

| Stelle | Typ | Vertrag |
|---|---|---|
| Filter `Custom` | Einzeiler | Der Text ist der Rumpf eines Skripts, wird pro Chunk ausgewertet; das Ergebnis (letzter Ausdruck oder `return`) muss ein `boolean` sein, alles andere zählt als `false`. Vergleich `=` oder `!=`. Variablen siehe unten. |
| Filter `Script` | Funktionen | Das Skript definiert `filter(chunk)` (liefert `true` bei Treffer). Optional `before()` und `after()` (am Anfang/Ende des Laufs) und `matchesRegion(regionX, regionZ)` (`false` überspringt die Region). Vergleich nur `=`. |
| Feldänderung `Custom` | Einzeiler | Rumpf eines Skripts, bearbeitet den Chunk; Änderungen an den Wurzel-Tags wirken auf den Chunk. |
| Feldänderung `Script` | Funktionen | Das Skript definiert `apply(chunk)`, optional `before()` und `after()`. |
| Overlay `Script` | – | **Im Panel nicht verfügbar**, weil Overlay-Anfragen GET-Kachelanfragen sind, die keinen Skripttext tragen können. Overlay-Skripte (auch in `overlays.json`) werden abgelehnt. |

Variablen eines Skripts (für `Custom` und als Parameter `chunk` der Funktionen): `chunk`, `region`, `entities`, `poi` (Wurzel-`CompoundTag` des Teils oder `null`),
`chunkX`, `chunkZ`, `dataVersion`, `timestamp`. Das Objekt `chunk` bietet `chunk.region`, `chunk.entities`, `chunk.poi`, `chunk.x`, `chunk.z`,
`chunk.dataVersion` und `chunk.timestamp`. Standard-Importe: `de.mcaseserver.core.nbt.*` und `de.mcaseserver.core.script.*`.

Zustand zwischen Aufrufen eines `Script`-Skripts liegt in Variablen, die **ohne `def`** zugewiesen werden (`count = 0` auf oberster Ebene, `count++` in einer Funktion);
`def`-Variablen und `@Field` überleben nicht, weil jeder Aufruf ein frisches Skriptobjekt bekommt. Die Anweisungen der obersten Ebene laufen einmal vor dem ersten Aufruf.
Läuft ein Skript parallel, verliert ein nicht atomares `count++` Zähler.

### 6.3 Grenzen und Unterschiede zum Original

- Skripttext höchstens 64 KiB; Filter-/Feldtext mit Skripten höchstens 256 KiB (sonst 16 KiB).
- **2 Sekunden pro Aufruf.** Die Begrenzung (Groovy `TimedInterrupt`, `ThreadInterrupt`) greift zu Beginn von Methoden, Closures und in Schleifen. Sie stoppt keinen
  blockierenden Java-Aufruf wie `Thread.sleep`. Ein Zeitüberschreitungsfehler beendet die Prüfung der Region; ein anderer Fehler in einem Chunk zählt den Chunk als unlesbar
  und er wird nie als Treffer gewertet.
- Ein Skript wird bei der Validierung nur **kompiliert**, nie ausgeführt (das Original führt `Custom` schon beim Validieren aus). Auch das Kompilieren ist nicht harmlos: Compile-Zeit-
  Transformationen (z. B. `@ASTTest`) führen Code aus.
- `chunk.region` ist das Wurzel-`CompoundTag` dieses Projekts (zum Beispiel `getInt(key, default)` statt `getInt(key)`). Skripte des Originals, die Querz-NBT-Methoden aufrufen, müssen angepasst werden.
  Der Skripttext ist der Skript selbst, kein Dateipfad.
- Höchstens 128 kompilierte Skripte werden zwischengespeichert.

### 6.4 Nachvollziehbarkeit

- Jede Verwendung (Filterlauf, Planen einer Feldänderung mit Skript) erzeugt `script.used` mit `kind`, `sha256` und `length` im Audit-Log.
- Der volle Text liegt in `mcaseserver/scripts/<sha256>.txt` und lässt sich anhand des Hashes zuordnen. Das Archiv wird nicht automatisch gelöscht.
- Groovy 5.0.8 steckt unverändert als verschachteltes JAR im Mod-JAR (Apache-2.0, Hinweis in `THIRD_PARTY_LICENSES`).

## 7. Fehlerbehebung

### 7.1 Logs

Alle Meldungen des Mods tragen das Präfix `MCASeServer` (Logger `MCASeServer`). Wichtige Stellen:

- `MCASeServer config: ...` – Warnungen und Fehler der Konfiguration, mit JSON-Pfad.
- `MCASeServer panel listening on ...` – Panel läuft; `web panel could not be started ... Cause: ...` – Port belegt, TLS-Datei fehlerhaft o. ä.
- `MCASeServer RECOVERY: ...` – Ergebnis der Recovery beim Start (`ERROR` bei `could NOT be resolved`).
- `MCASeServer: scheduled write ...` – Vormerkungen beim Start.
- Audit-Log: [Abschnitt 2](#2-audit-log).

### 7.2 Schreiben ist gesperrt (`writes_blocked`, Banner im Panel)

Schreiboperationen sind bis zum **nächsten Neustart** gesperrt, wenn

- die Recovery beim Start eine Transaktion nicht auflösen konnte (`UNRESOLVED`), oder
- eine Transaktion mit `failed` endete, oder
- der Normalbetrieb nach einer Schreiboperation nicht wiederhergestellt werden konnte.

Vorgehen bei **ungelöster Recovery**:

1. Server-Log lesen (`MCASeServer RECOVERY: transaction <id> could NOT be resolved ...`) und die genannten Dateien notieren.
2. Das Journal liegt in `<Welt>/mcaseserver-journal/<id>.json`; Undo-Dateien (`*.mcase-undo-*`) und Temp-Dateien (`*.mcase-tmp-*`) liegen neben den Zieldateien. Sie bleiben
   bewusst unverändert erhalten.
3. Im Zweifel das letzte Backup der betroffenen Dateien einspielen ([`backup.md`](backup.md)). Eine Reparatur von Hand ist nur mit Kenntnis des Formats
   sinnvoll.
4. Server neu starten. Erst wenn die Recovery fehlerfrei läuft, entfällt die Sperre. Bis dahin lesen Karte, Filter und Export weiter.

War der Normalbetrieb nicht wiederhergestellt (Meldung „Der Normalbetrieb konnte nach dem Schreiben nicht wiederhergestellt werden“ oder
`autosave may still be off`): `/save-on` ausführen und den Server neu starten.

### 7.3 Schreiboperation bricht ab, ohne etwas zu ändern

| Meldung | Ursache und Abhilfe |
|---|---|
| „Betroffene Chunks sind per /forceload dauerhaft geladen (…). Bitte zuerst /forceload remove ausführen.“ | Chunks in den betroffenen Regionen sind mit `/forceload` dauerhaft geladen. Die Operation wird **vor dem Kick** abgelehnt. `/forceload remove <x> <z>` (oder `/forceload remove all` in der Dimension) ausführen, danach neu planen. |
| „Betroffene Chunks werden vom Server geladen gehalten (…)“ | Chunks entladen sich nicht in `write.unloadTimeoutSeconds`: Portale, Enderperlen, Drachenkampf oder noch laufende Speicher­vorgänge. Warten und erneut versuchen, Ursache beseitigen oder den Wert erhöhen. |
| „Dimension nicht geladen“ | Die Zieldimension ist auf dem Server nicht geladen. |
| „Server hat während der Vorbereitung auf … zugegriffen“ | Der Wachposten hat einen Zugriff auf eine gesperrte Region gemeldet; die Transaktion wurde vor dem Commit abgebrochen, die Welt ist unverändert. Erneut versuchen. |
| `changed_since_plan` | Die Welt hat sich seit der Planung verändert (Chunkzahl weicht ab). Neu planen. |
| `plan_not_found` (404) | Der Plan ist abgelaufen (10 Minuten), verbraucht oder gehört einer anderen Session. Neu planen. |
| „Chunk wurde seit dem Laden geändert“ (Chunk-Editor) | Der Chunk wurde nach dem Laden im Editor verändert; Speichern ist gesperrt. Änderungen exportieren und neu laden. |
| `insufficient_storage` (507) | Zu wenig freier Platz für Export oder Upload (mindestens 512 MiB frei). |

### 7.4 Anmeldung und Erreichbarkeit

| Problem | Hinweis |
|---|---|
| Anmeldung schlägt fehl, ohne Grund | Absichtlich immer dieselbe Antwort. Der Grund steht nur im Audit-Log (`login.failure`, `reason`). |
| `429` bei Anmeldung | Anmelde-Limit (5 Versuche pro Minute und Adresse, danach wachsende Wartezeit bis 15 Minuten). `Retry-After` beachten. Hinter einem Proxy: `X-Forwarded-For` und `trustedProxies` prüfen. |
| `503` `busy` bei Anmeldung oder Bestätigung | Zu viele gleichzeitige Passwortprüfungen (Wartezeit 500 ms für einen Platz). Kurz warten. |
| Setup-Link „ungültig“ | Der Link ist 15 Minuten gültig und einmal verwendbar; ein neuer `/mcaseserver setup` entwertet alte Links. Ist `network.publicBaseUrl` leer, zeigt der Link `localhost`. |
| Seite „HTTPS erforderlich“, `421`, `403` | Siehe [`reverse-proxy.md`](reverse-proxy.md) §6 und [`installation.md`](installation.md) §8. |
| Panel startet nicht | Log `MCASeServer config:` und `web panel could not be started` lesen (ungültige Konfiguration, Port belegt, TLS-Datei fehlt). |
| Aussperren | Konsole: `/mcaseserver setup <spieler>` erzeugt einen neuen Link. Sessions mit `/mcaseserver sessions revoke-all` beenden. Ein TOTP-Verlust: `/mcaseserver totp reset <spieler>`. |
| `/mcaseserver status` meldet „Audit-Einträge konnten nicht geschrieben werden“ | Platz auf dem Datenträger und Rechte im Ordner `logs/` prüfen; das Tageslimit von 256 MiB kann erreicht sein. |

### 7.5 Aufräumen

- `*.mcase-tmp-*`-Dateien neben Region-Dateien können nach einem Abbruch ohne Manifest übrig bleiben. Sie sind harmlos und werden noch nicht automatisch gelöscht.
- `mcaseserver/state/pending/<id>.failed` bleiben zur Ansicht liegen, bis sie von Hand gelöscht werden.
- `mcaseserver/scripts/` wächst mit jedem neuen Skript.
