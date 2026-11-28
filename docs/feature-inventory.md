# MCA Selector – Feature-Inventar und Portierungsstatus

Grundlage: `querz/mcaselector` Version **2.9** (Commit `d31bee6`, 24.09.2026, MIT), geprüft am Quellcode und am Wiki.
Pfadangaben relativ zu `src/main/java/net/querz/mcaselector/`.

**Status-Legende**

| Status | Bedeutung |
|---|---|
| `geplant Pn` | Wird wie im Original portiert, in Phase n |
| `angepasst Pn` | Wird portiert, aber für Server/Web verändert (Begründung in der Spalte „Anmerkung“) |
| `korrigiert Pn` | Wird portiert, ein Fehler des Originals wird dabei **nicht** übernommen |
| `entfällt` | Wird nicht portiert (Begründung angegeben) |
| `umgesetzt Pn` | Im Code vorhanden und geprüft; Abweichungen stehen in der Spalte „Anmerkung“ |
| `offen` | In der geplanten Phase nicht fertiggestellt; Grund und neuer Termin stehen in der Anmerkung |

Stand: **Phase 9 abgeschlossen (Release-Kandidat)**. Kurz zu Phase 6: Alle Filter, alle Feldänderungen sowie Export, Import, Swap, Defragmentieren und
Löschen per Filter sind umgesetzt (die Groovy-Filter und -Felder kamen in Phase 9 hinzu). Phase 7: Chunk-/NBT-Editor (§5). Phase 8: Rendern ab
DataVersion 100, Overlays (§6), Bild-Export und Screenshot (§7). Phase 9: Groovy-Skripte (hinter `features.unsafeScripts`, nicht für Overlays), „Summe der
Selektion“, Selektionsradius, „Beschädigte Chunks auswählen“, Abziehen eines Filterergebnisses und Anwenden von Operationen beim nächsten Serverstart (Variante C, siehe
architecture.md §8.6). Offen bleiben Vergleichstests gegen den originalen MCA Selector (das Original-JAR fehlt), Struktur-Icons, die Koordinatenanzeige-Stile, Kopieren/Einfügen von
Chunks (Ablage), die Namensprüfung gegen Live-Registries des Servers, Overlay-Skripte im Panel und ein Testlauf unter Linux; `paths.importRoots` hat keine Wirkung.

„Schreibt Welt“: **ja** = läuft über den sicheren Schreibpfad (architecture.md §8) mit Step-up und Backup-Bestätigung.

---

## 1. Welt- und Kartenansicht

| Feature | Original | Schreibt Welt | Status | Anmerkung |
|---|---|---|---|---|
| Welt öffnen | Ordnerauswahl, Drag & Drop (`io/FileHelper`, `ui/DialogHelper.openWorld`) | nein | **umgesetzt P4** | Es gibt nur die Welt des Servers. Dimensionen kommen vom Server (`getDimensionPath`), keine freie Ordnerwahl. |
| Dimensionen erkennen | 26.1-Layout `dimensions/minecraft/*`, Datapack-Dimensionen (Tiefe 4), Legacy `region/`, `DIM-1`, `DIM1`, `DIM-<id>` | nein | angepasst P2 | Liste aller vom Server geladenen Level inkl. Datapack-Dimensionen. |
| Unterordner region / poi / entities | `io/WorldDirectories`; Pfade im Original frei überschreibbar | nein | angepasst P2 | Feste Unterordner je Dimension, nicht konfigurierbar (Path-Traversal-Schutz). |
| Region-Dateifilter | nur `r.<x>.<z>.mca`, Dateien ≤ 8192 Byte gelten als leer | nein | geplant P2 | |
| Kachel = Region-Bild | 512×512 px pro Region (`tile/Tile`) | nein | **umgesetzt P4** | |
| Zoom | stufenlos 0,05–64, Bildstufen 1–32, Mausrad, Pinch, `+`/`-`, `Strg+0` | nein | **umgesetzt P4** | Touch-Pinch im Browser. |
| Navigation | WASD/Pfeile (Shift doppelt), Mittelklick-Ziehen, Trackpad | nein | **umgesetzt P4** | Zusätzlich Ein-/Zwei-Finger-Gesten auf Tablet/Handy. |
| Goto | `Strg+G`, Blockkoordinaten (`ui/dialog/GotoDialog`) | nein | **umgesetzt P4** | |
| Render: Standard (Draufsicht) | oberster Block bis `renderHeight` (`version/ChunkRenderer`, `tile/TileImage`) | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | Legacy-Renderer für 1.9 bis 1.17 (`LegacyChunkRenderer`, `ChunkRenderer_15w32a` bis `_21w15a`, `NumericColorMapping` für numerische Block-IDs). Chunks unter DataVersion 100 bleiben eine graue Fläche. Gegenüber dem Original korrigiert: Palettenbits, `Add`-Array, Höhengrenzen (siehe Klassenkommentar). Kachel-Cache-Version `r2`. |
| Schattierung | Höhenunterschied der Nachbarn, Höhenanteil (`TileImage.shade`) | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | |
| Wasserschattierung | Tiefenabhängige Mischung | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | |
| Höhenschattierung | Schalter `shadeAltitude` | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | |
| Höhlenmodus | `drawCaves` | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | |
| Nur-Ebene-Modus | `drawLayer` | nein | **umgesetzt P2** (ab DataVersion 2834), **P8** (ab DataVersion 100) | |
| Höhenregler | -64…319, leert Bild-Cache | nein | **umgesetzt P4** | Server rendert je Höhe; Cache-Schlüssel enthält Höhe. |
| Detailarm-Modus (nur Header) | ab Zoom ≥ 16 nur Chunk-Existenz aus Header, LOD-Farbe | nein | **umgesetzt P2/P4** (`/api/overview`) | Wichtig für große Welten. |
| Markierung beschädigter Chunks | Icon „corrupted“ beim Renderfehler | nein | angepasst P2 | Zusätzlich Unterscheidung „vorübergehend unlesbar“ (Live-Lesen) vs. „beschädigt“, siehe architecture.md §7. |
| Chunk-/Regionsraster | `Strg+T` / `Strg+R`, Chunkraster ab Maßstab ≤ 1,5 | nein | **umgesetzt P4** | |
| Koordinatenanzeige | Stile DYNAMIC, EDGE, GRID | nein | teilweise P4 (Koordinaten in der Statusleiste; Stile DYNAMIC/EDGE/GRID **offen**, auch in P9 nicht umgesetzt) | |
| Statusleiste | Block-/Chunk-/Region-Koordinaten, Strukturen, Overlay-Wert | nein | **umgesetzt P4**; Overlay-Wert **P8** | Der Wert des aktiven Overlays unter dem Mauszeiger kommt aus `GET /api/overlay/values`. |
| Struktur-Icons | aus `structure_starts`, Registry `structures.json`, Größe/Rand einstellbar | nein | **offen** (auch in P9 nicht umgesetzt) | |
| Render-Einstellungen | Schattierungen, Glättung, Hintergrundmuster, nicht existierende Regionen anzeigen, LOD-Stufe/-Farbe | nein | teilweise P4 (Höhe, Modus, drei Schattierungen; Glättung und Muster **offen**, in P9 nicht umgesetzt) | Pro Welt serverseitig gespeichert, pro Browser überschreibbar. |
| Hintergrundmuster | 6 Muster | nein | **offen** (ein festes Schachbrettmuster, in P9 nicht umgesetzt) | |
| Weltbezogene Einstellungen | `world_settings.json` im Cache | nein | **offen** (derzeit pro Browser-Sitzung, in P9 nicht umgesetzt) | In `mcaseserver/` gespeichert. |
| Bild-Cache | PNG je Region und Zoom, LevelDB, Veraltungsprüfung per `.mca`-mtime | nein | teilweise P4 (RAM-LRU mit ETag; Plattencache **offen**, `limits.tileCacheDiskMb` ohne Wirkung) | Eigener Cache (RAM-LRU + Platte), Schlüssel Größe+mtime(ns)+Renderer-Version, ohne LevelDB. |
| Cache-Aktionen | F5 neu laden, Cache leeren (sichtbar/alle), Selektions-Cache leeren | nein | teilweise P4 (Neu laden; Cache leeren **offen**) | „Alle leeren“ nur mit Bestätigung. |
| Cache vorab erzeugen (CLI `--mode cache`) | | nein | **offen** (nicht umgesetzt) | Vorgesehen war ein Hintergrundjob im Panel („Karte vorrendern“) mit Lastbegrenzung. |
| In-Memory-Regionscache `maxLoadedFiles` | | nein | teilweise P4 (feste Cache-Grenzen; `limits.maxHeapFraction` wird gelesen, aber nicht durchgesetzt) | Ersetzt durch Speicherbudget `limits.maxHeapFraction`. |
| Render-Priorität nach Abstand zur Bildmitte | `TileMap.getTilePriority` | nein | **umgesetzt P4** | Verwerfen nicht mehr sichtbarer Anfragen. |
| Sprachen | 19 UI-Sprachen | nein | **umgesetzt P4** | Start mit Deutsch und Englisch; Struktur für weitere Sprachen. |
| Update-Prüfung (GitHub) | Netzwerkzugriff beim Start | nein | entfällt | Keine Drittanfragen. |

## 2. Selektion

| Feature | Original | Schreibt Welt | Status | Anmerkung |
|---|---|---|---|---|
| Chunk- vs. Regionsmodus | je nach Maßstab (≤ 1,5 Chunks, sonst Regionen) | nein | **umgesetzt P4** | |
| Klick-Selektion | links wählen, rechts abwählen | nein | **umgesetzt P4** | Auf Touch: Werkzeugwahl „Auswählen/Abwählen“. |
| Rechteck ziehen | | nein | **umgesetzt P4** | |
| Pinsel (Shift) | freies Malen | nein | **umgesetzt P4** | |
| Leeren / Invertieren / Regionen invertieren | `Strg+L`, `Strg+U`, `Strg+Shift+U` | nein | **umgesetzt P4** | |
| Datenmodell | Region-Schlüssel + 1024-Bit-`ChunkSet`, `null` = ganze Region, Invert-Flag, `getTrueSelection` | nein | **umgesetzt P2** (korrigiert) | `core.selection`; ganze Region als unveränderliches `ChunkSet.FULL` statt `null`; `materialize` ersetzt `getTrueSelection` ohne Dateizugriff. Chunk-Grenzen aus Region-Grenzen abgeleitet. Selektion liegt im Browser und wird bei Jobs mitgeschickt; serverseitig validiert und begrenzt. |
| Selektion per Filter | überschreiben / hinzufügen / abziehen, „nur Selektion“, Radius | nein | **umgesetzt P6/P9** | Überschreiben, hinzufügen, „nur Selektion“ (`onlySelected`), Weiterfiltern eines früheren Ergebnisses (`filterResultId`) und seit P9 **Abziehen** (das Filterergebnis wird im Browser von der Selektion subtrahiert). Der Radius ist ein eigener Schritt (Selektionsradius, unten), nicht Teil des Filters. Zusätzlich seit P9: „Beschädigte Chunks auswählen“ (`POST /api/filter/run` mit `corrupt: true`). |
| Selektionsradius | Kreis um gewählte Chunks, CLI 0–128, GUI unbegrenzt | nein | **umgesetzt P9** (angepasst) | Auf 0–128 begrenzt (DoS-Schutz). Die Erweiterung wird im **Browser** berechnet (`Selection.addRadius`, Abstand `dx²+dz² <= (r+0.3)²` wie im Original; abgelehnt bei invertierter Selektion, Radius außerhalb 0–128 oder mehr als 2 000 000 Zeilenspannen), nicht als Server-Job; der Server sieht nur die fertige, ohnehin begrenzte Selektion. Der Filter `Circle` (Kreise `x;z;r`) ist unabhängig davon umgesetzt. |
| CSV-Import/-Export | `;`-getrennt, optional `inverted`, `rx;rz` bzw. `rx;rz;cx;cz` (absolute Chunk-Koordinaten) | nein | **umgesetzt P2/P4** (Server und Browser) | Upload/Download im Browser, Format identisch zum Original. Zeilen-/Größenlimit. |
| Chunks kopieren (`Strg+C`) | Java-serialisierte Daten in der System-Zwischenablage | nein | offen (auch in P9 nicht umgesetzt) | Vorgesehen bleibt eine serverseitige „Ablage“ (Quelle = Dimension + Selektion), keine Java-Serialisierung. Als Ersatz kann der Import eine **andere Dimension** oder einen **Upload** als Quelle nutzen (siehe §4). |
| Chunks einfügen (`Strg+V`) | grünes Overlay verschieben, dann Import-Dialog | ja | teilweise **umgesetzt P6** | Import-Dialog mit Offset und Upload vorhanden (siehe §4); das Verschieben per grünem Overlay in der Karte gibt es nicht. |
| Selektionsfarben | konfigurierbar | nein | teilweise P4 (Farben über das Farbschema, nicht konfigurierbar) | |
| Warnung bei ungespeicherter Selektion | | nein | **umgesetzt P4** | Browser-`beforeunload`. |
| Selektion als Bild | siehe §7 | nein | **umgesetzt P8** | |
| Summe der Selektion | Summe des aktiven Overlay-Werts | nein | **umgesetzt P9** (angepasst) | Im **Browser** aus den Werten von `GET /api/overlay/values` je Region addiert (Summe, Anzahl, Minimum, Maximum, Chunks ohne Wert getrennt gezählt; 64-Bit-Werte per `BigInt`); höchstens 2000 Regionen je Lauf, abbrechbar. |
| Einzelchunk-Prüfungen | Editor braucht genau 1 Chunk, Swap genau 2 | nein | Swap **umgesetzt P6**, Editor **umgesetzt P7** | Der Swap-Ablauf verlangt im Panel genau zwei gewählte Chunks. Der Editor öffnet den gewählten oder zuletzt unter dem Mauszeiger liegenden Chunk (Schaltfläche „Chunk bearbeiten …“). |

## 3. Filter

Grammatik (`filter/FilterParser`): `expr := item (OP item)*`, `OP := AND | OR`, `item := ['!'] '(' expr ')' | Typ Vergleich Wert`.
AND bindet stärker als OR, Auswertung von links nach rechts mit Kurzschluss; nur Gruppen sind negierbar. Vergleiche: `=`,
`!=`, `<`, `>`, `>=`, `<=`, `contains`, `!contains`, `intersects`. Werte in Anführungszeichen (Escapes `\"`, `\\`) oder
unquotiert `[A-Za-z0-9,+:-]`. Dauerangaben (`5 minutes`, ×20 Ticks) und Zeitstempel (`yyyy-MM-dd[ HH[:mm][:ss]]`).
Regionen werden über `RegionMatcher` vorab ausgeschlossen, ohne die Datei zu öffnen.

**Stand Phase 6: umgesetzt** in `core/filter` (Engine) und `web/api/FilterApi` (Validierung, Lauf, Ergebnisablage), im Panel als
Filter-Dialog (Text und Baum, Live-Validierung). Abweichungen und Grenzen allgemein:
- Versionszugriff über die Registry `ChunkAccessors` (DataVersion 0/1466/1921/2681/2834/2844/5009). `Palette`, `Biome` und
  `Structures` gibt es nur ab DataVersion 2834; ältere Chunks werden als „nicht unterstützt“ gezählt, nie als Treffer.
- Parser-Limits: Text 16 KiB, Tiefe 32, Listen 256 Einträge (mit aktivierten Skripten bis 256 KiB). `Custom` und `Script` liefern „scripts disabled“, solange `features.unsafeScripts` aus ist oder die Session ihr Passwort nicht bestätigt hat; sonst laufen sie (Phase 9).
- `xPos`/`zPos` arbeiten mit den Slot-Koordinaten (Position im Regionsheader); der Regionsvorfilter ist exakt.
- Namenslisten (Blöcke, Biome, Strukturen, Entities) sind die **mitgelieferten Listen von MCA Selector**, nicht die
  Live-Registries des Servers. Problem- und Warntexte aus dem Core sind teilweise englisch.
- Seit Phase 8 speichert und synchronisiert der Filterlauf die Dimension vor dem Lesen (`flushForRead`, übersprungen bei `/save-off`);
  das Validieren führt nichts aus und flusht nie.
- Vergleichstests gegen den originalen MCA Selector: **offen** (Original-JAR nötig; auch nach Phase 9 nicht ausgeführt, weil das Kompilieren des Parsers aus dem Quelltext JavaFX nachzieht).

| Filter (Abfragename) | Bedeutung | Status | Anmerkung |
|---|---|---|---|
| `Group` / `!(...)` | AND/OR-Gruppe, Negation | **umgesetzt P6** | UI-Baum-Editor + Textfeld, wie Original. |
| `DataVersion` | DataVersion des Chunks | **umgesetzt P6** | |
| `InhabitedTime` | Ticks, Dauerangabe | **umgesetzt P6** | |
| `xPos` / `zPos` | Chunk-Koordinate, Region-Vorfilter | **umgesetzt P6** (korrigiert) | Debug-Ausgabe des Originals entfällt. Slot-Koordinaten, exakter Regionsvorfilter. |
| `yPos` | unterste Sektion (ab DataVersion 2844) | **umgesetzt P6** | Ältere Chunks als „nicht unterstützt“ gezählt. |
| `Timestamp` | Header-Zeitstempel | **umgesetzt P6** (korrigiert) | Original serialisiert fälschlich als `LastUpdate`. |
| `Compression` | Kompressionstyp aller vorhandenen Teil-Chunks | **umgesetzt P6** | |
| `LastUpdate` | Ticks | **umgesetzt P6** | |
| `Palette` | Blocknamen; contains / !contains / intersects / = / != | **umgesetzt P6** (korrigiert) | Original verwirft unbekannte Namen still (`BlockRegistry.parseBlockNames`); wir melden sie als Warnung. Ab DataVersion 5009 Palette-Schlüssel `id` statt `Name`. Nur ab DataVersion 2834; Namenslisten von MCA Selector, nicht Live-Registries. Auf echten Daten (26.3) fand der Filter genau die erwarteten Chunks. |
| `Biome` | Biome-Liste | **umgesetzt P6** | Nur ab DataVersion 2834; Namenslisten von MCA Selector. |
| `Status` | Generierungsstatus | **umgesetzt P6** | |
| `PlayerLocation` | Chunk enthält Spieler-Position; Original liest beliebigen Ordner | **umgesetzt P6** (angepasst) | Nur `players/data/*.dat` der Serverwelt (`PlayerDataFiles`), kein Pfadparameter. Positionen online Spieler kommen live aus dem Server (`FabricServerBridge`). |
| `PlayerSpawn` | Spawnpunkt der Spieler | **umgesetzt P6** (angepasst) | Wie oben. |
| `Selection` | Chunk liegt in CSV-Selektion; Original liest beliebige Datei | **umgesetzt P6** (angepasst) | Bezieht sich auf die **aktuelle Selektion des Browsers** (Name `current`), die mit dem Request mitgeschickt wird; kein Dateipfad, kein Upload. |
| `LightPopulated` | vor 1.13 | **umgesetzt P6** | |
| `Entities` | Entity-IDs | **umgesetzt P6** | Namenslisten von MCA Selector. |
| `Structures` | Strukturreferenzen | **umgesetzt P6** | Nur ab DataVersion 2834; Namenslisten von MCA Selector. |
| `#Entities` | Anzahl Entities | **umgesetzt P6** | |
| `#ProtoEntities` | Größe der Liste `entities` im Region-Chunk | **umgesetzt P6** | |
| `#TileEntities` | Anzahl Block-Entities | **umgesetzt P6** | |
| `Circle` | Kreise `x;z;r` | **umgesetzt P6** | |
| `Border` | fehlende Nachbarn voll generierter Chunks; nur Selektion | **umgesetzt P6** (korrigiert) | Original validiert nur 0–4, möglich sind 0–8; wir erlauben 0–8. Nur für die Aktion SELECT zulässig. |
| `Custom` (Groovy-Einzeiler) | beliebiger Code | **umgesetzt P9** (angepasst) | Nur mit `features.unsafeScripts: true` (Standard aus) **und** Passwortbestätigung der Session (`scripts_disabled` `400` / `scripts_require_step_up` `403`), security.md §11. Der Text ist der Rumpf eines Skripts (kein `def test()`-Wrapper), 2 Sekunden je Aufruf, bei der Validierung nur kompiliert; Audit `script.used`. Skripte des Originals mit Querz-NBT-Methoden müssen angepasst werden. |
| `Script` (Groovy-Datei) | beliebiger Code, `before()`/`after()` | **umgesetzt P9** (angepasst) | Wie oben; der Skripttext ersetzt den Dateipfad. Funktion `filter(chunk)` (Pflicht), optional `before()`, `after()` und `matchesRegion(regionX, regionZ)`; nur Vergleich `=`. |
| Aktionen: SELECT, EXPORT, DELETE | | **umgesetzt P6** | Im Dialog: Selektion setzen, hinzufügen, Export, Ändern und Löschen (jeweils mit `filterResultId`). DELETE und Ändern laufen über den Schreibpfad mit Plan, Backup-Bestätigung und Passwort. Ergebnisse: höchstens 8 je Account / 32 insgesamt, 30 Minuten gültig. |

## 4. Operationen

| Feature | Original | Schreibt Welt | Status | Anmerkung |
|---|---|---|---|---|
| Selektion löschen („Ausgewählte Chunks löschen“) | ganze Region: Dateien löschen; teilweise: Offsets nullen + Defragmentieren (Rohkopie) | ja | **umgesetzt P5** (korrigiert, End-to-End-Tests laufen) | Abweichungen vom Original: (1) **atomar pro Regionskoordinate**: Region-, Entities-, POI-Datei und `.mcc` in einer Journal-Transaktion (architecture.md §8.3); (2) vorher ein **Plan** ohne Schreiben (Chunks je Datei, gelöschte und neu geschriebene Dateien); (3) **beschädigte oder nicht verarbeitbare Chunks, die behalten werden müssten, werden nie still verworfen**: Die Region wird im Plan übersprungen und aufgelistet (auch bei benutzerdefinierter Kompression 127); (4) behaltene Chunks werden als rohe komprimierte Bytes übernommen und Byte für Byte geprüft; (5) `.mcc`-Dateien gelöschter Chunks werden mitgelöscht (Original: verwaiste `.mcc`); (6) Backup-Bestätigung, frisches Passwort (+ TOTP) und Wartungsmodus (alle Spieler gekickt). Abbruch wirkt zwischen den Regionen; Ergebnis nennt `regionsDone` von `regionsPlanned`. |
| Löschen per Filter | | ja | **umgesetzt P6** (korrigiert) | Original prüft Selektion mit Region- statt Chunk-Koordinate (`io/mca/Region` Z. 309–311, `keepChunks` gleich); bestätigt, wird nicht übernommen. |
| Export (Selektion/Filter) | in Zielordner, vorhandene Dateien übersprungen, ohne `.mcc` | nein | **umgesetzt P6** (angepasst) | Ergebnis als ZIP-Download (region/entities/poi + `.mcc`, dazu `mcaseserver-export.json`), kein Server-Zielpfad. Archiv unter `mcaseserver/exports/`, Aufbewahrung `jobs.exportRetentionHours` (Standard 24), Größenlimit `limits.maxExportBytes` (Standard 8 GiB, neuer Schlüssel), Download gestreamt und seit P8 an den erzeugenden Account gebunden (andere Konten: `404`). Audit `export.created`/`export.download`. Läuft als Lesejob; der Job speichert und synchronisiert die Dimension vorher (`flushForRead`, übersprungen bei `/save-off`, architecture.md §7). Schreibt die Welt nicht. |
| Import | Quellwelt-Ordner, Offset X/Z (Chunks) und Y (Sektionen, -24…24), Überschreiben, nur Selektion, Sektionsbereiche; Relocate und Heightmap-Neuberechnung | ja | **umgesetzt P6** (angepasst) | Quelle: **andere Dimension** der laufenden Welt (dieselbe Dimension wird abgelehnt) oder **Upload** (ZIP, nur `region`/`entities`/`poi`, Teile à 3 MiB, höchstens 2 aktive Uploads je Account, `limits.maxUploadBytes`). `.mcc` aus der **Quell**welt (Original liest fälschlich aus der Zielwelt). Abweichungen: (1) Ordner unterhalb von `paths.importRoots` sind **nicht** umgesetzt (Schlüssel ohne Wirkung); (2) die Auswahl der Quell-Chunks (`sourceSelection`) gibt es nur in der **API**, nicht in der Oberfläche; (3) Chunks neuer als DataVersion 5023 werden **immer** übersprungen und mit Warnung gemeldet, auch bei reinen Kopien; (4) nach einem Y-Offset oder einem Sektions-Merge werden die Lichtdaten entfernt, der Server berechnet sie neu; (5) Entity-UUIDs werden erneuert; (6) bei laufender Quell-Dimension bestätigt der Operator die Chunkzahl, nicht den Inhalt. Ablauf mit Plan, Backup-Bestätigung, Passwort und Wartungsmodus; Upload wird festgehalten, solange ein Plan ihn nutzt, und beim Neustart gelöscht. End-to-End mit X- und mit Y-Offset (Block und Entity am Ziel) auf 26.3 geprüft. |
| Überschreiben-Semantik | `overwrite=false` behält vorhandene Chunks | ja | **umgesetzt P6** | Wie im Original. |
| Swap | genau 2 Chunks, zwei nicht-atomare Speichervorgänge | ja | **umgesetzt P6** (korrigiert) | Eine Transaktion über beide Regionen. End-to-End (Blöcke und Entity) auf 26.3 geprüft. |
| Defragmentieren | entfernt ungenutzte Sektoren | ja | **umgesetzt P6** | Plan und Transaktion wie bei den anderen Operationen. End-to-End: Datei schrumpfte, Blöcke unverändert. |
| Feldänderungen | Liste (§4a), Modi Change/Force, „nur Selektion“ | ja | **umgesetzt P6** | Alle Felder aus §4a außer `Custom`/`Script`. Dialog „Felder ändern“, Plan, Wartungsmodus. Nur DataVersion 2834–5023 wird geschrieben. End-to-End (`ReplaceBlocks`, `Biome`) und JVM-Halt bei `moved-original-0` (Roll-forward, nur die zwei Zielslots geändert) auf 26.3 geprüft. |
| Chunk-Editor übernehmen | siehe §5 | ja | **umgesetzt P7** (korrigiert) | Plantyp `edit-chunk` mit Plan, Backup-Bestätigung, Passwort, Wartungsmodus, Transaktion; Konfliktprüfung über Teil-Hashes. Am echten 26.3-Server geprüft. |
| Kompressionsumwandlung | über Feld `Compression` | ja | **umgesetzt P6** | Über das Feld `Compression` (§4a). |
| Datenverlust beim Neuschreiben | Original verwirft nicht parsbare Chunks beim Re-Encoding | ja | **umgesetzt P5** (für Löschen) | Behaltene Chunks werden roh übernommen; ist das nicht möglich oder ist ein Chunk beschädigt, wird die Region übersprungen statt Daten zu verlieren. |
| Atomares Schreiben | Original: keines (Temp-Datei im JVM-Temp, `REPLACE_EXISTING`, kein fsync, keine Sperre) | ja | **umgesetzt P5** (angepasst) | Journal (`<Welt>/mcaseserver-journal/`), Temp- und Undo-Dateien im Zielordner, fsync, atomare Moves, Verifikation, Recovery beim Start, Wartungsmodus. |
| Beim nächsten Serverstart ausführen | nicht im Original | ja | **umgesetzt P9** (neu) | Variante C aus architecture.md §8.1/§8.6: Statt „Jetzt“ (Wartungsmodus, Kick) wählt der Operator „Beim nächsten Serverstart“. Die Operation wird geplant, mit Backup-Bestätigung und frischem Passwort (und TOTP) bestätigt und als Vormerkung unter `mcaseserver/state/pending/` gespeichert (höchstens 8; nicht für Importe aus einem Upload). Beim Start, nach der Recovery und vor dem Laden der Welt, wird sie neu geplant und nur ausgeführt, wenn die Chunkzahlen unverändert sind und der Operator noch Operator ist (und sein Passwort/TOTP unverändert blieb). Ergebnis als Auftrag „Neustart“ und Audit `ops.scheduled.result`. Jeder Operator kann Vormerkungen sehen und abbrechen. Am echten Server geprüft (angewendet; nach Deop nicht angewendet). |
| Nicht im Original | kein Block-Füllen, kein Relight, keine level.dat-Bearbeitung, kein Undo, kein Backup, kein Probelauf | – | – | Der „Plan“-Schritt (security.md §5.8, ab P5 für Löschen, ab P6 für alle Schreiboperationen) liefert eine Vorschau der betroffenen Chunks, ohne zu schreiben. Ein Backup legt das Panel weiterhin **nicht** an. |

### 4a. Feldänderungen (`changer/FieldType`)

Syntax `Name = Wert[, Name = Wert …]`. Change setzt nur vorhandene Tags (bei DataVersion, InhabitedTime, LastUpdate,
LightPopulated, Status, Biome), alle anderen Felder wirken immer.

| Feld | Bedeutung | Status |
|---|---|---|
| `DataVersion` | Int setzen | **umgesetzt P6** |
| `InhabitedTime` | Long setzen | **umgesetzt P6** |
| `Timestamp` | Header-Zeitstempel | **umgesetzt P6** |
| `Compression` | Kompressionstyp | **umgesetzt P6** |
| `LastUpdate` | Long setzen | **umgesetzt P6** |
| `Status` | Generierungsstatus | **umgesetzt P6** |
| `Biome` | alle Biome des Chunks auf eines setzen | **umgesetzt P6** |
| `ReplaceBlocks` | `alt=neu`, inkl. Blockzustand und Block-Entity als SNBT; Heightmaps neu, Licht entfernt | **umgesetzt P6** |
| `DeleteEntities` | alle Entities löschen | **umgesetzt P6** |
| `DeleteSections` | Sektionsbereiche löschen | **umgesetzt P6** |
| `FixStatus` | `empty` mit Inhalt zu `full` | **umgesetzt P6** |
| `FixHeightmaps` | Heightmaps neu berechnen | **umgesetzt P6** |
| `DeleteStructureReference` | Strukturreferenzen entfernen | **umgesetzt P6** |
| `PreventRetrogen` | `below_zero_retrogen` entfernen | **umgesetzt P6** |
| `ForceBlend` | Blending erzwingen (ab 4317 per DataVersion-Trick) | **umgesetzt P6** |
| `RemoveLightingInfo` | Lichtdaten entfernen | **umgesetzt P6** |
| `LightPopulated` | Byte setzen | **umgesetzt P6** |
| `FixStructureReferences` | (nur CLI) entfernte Referenzen auf eigenen Chunk zurücksetzen | **umgesetzt P6** (im Panel sichtbar) |
| `Custom` (Groovy-Einzeiler) | beliebiger Code | **umgesetzt P9** (Rumpf eines Skripts, bearbeitet den Chunk; hinter `features.unsafeScripts` und Passwortbestätigung, sonst „scripts disabled“) |
| `Script` (Groovy-Datei) | beliebiger Code | **umgesetzt P9** (Funktion `apply(chunk)`, optional `before()`/`after()`; Skripttext statt Pfad; gleiche Bedingungen wie `Custom`) |

Stand Phase 9: Alle Felder sind umgesetzt; `Custom` und `Script` nur mit `features.unsafeScripts` und Passwortbestätigung (`core/change`: `ChangeParser`, `FieldType`; Schreiben über
`core/chunk`: `ChunkEdits`, `Heightmaps`, `PalettedContainer`, `Snbt`). Es werden nur Chunks mit DataVersion 2834 bis 5023
geschrieben; neuere Chunks werden übersprungen und mit Warnung gemeldet. `ReplaceBlocks` entfernt die Lichtdaten und
berechnet die Heightmaps neu, der Server berechnet das Licht beim Laden neu.

Hinweis: Boolesche Felder akzeptieren im Original nur `1`/`true`. Wird übernommen (Kompatibilität der Textsyntax).

## 5. NBT-/Chunk-Editor

Stand Phase 7: umgesetzt in `core/nbt/NbtJson`, `core/ops/ChunkView` und `ChunkEditOperation`, `web/api/ChunkApi` (`GET /api/chunk`), dem Plantyp
`edit-chunk` in `OpsApi` sowie `frontend/src/nbt-editor.ts` und `nbt-model.ts`. Der Editor lädt die drei Teile eines Chunks (Region, Entities, POI)
als typisiertes JSON (Long als Dezimalstring, NaN-Bitmuster erhalten) und speichert nur über den Schreibablauf (Plan, Backup-Bestätigung, Passwort, Wartungsmodus,
atomare Transaktion). Am echten 26.3-Server geprüft: Ein Paletteneintrag wurde über die Editor-API geändert und war nach dem Neustart im Spiel geändert; veraltete Hashes
wurden abgelehnt; keine Chunk-Ladefehler.

| Feature | Original | Schreibt Welt | Status | Anmerkung |
|---|---|---|---|---|
| Editor öffnen | genau ein Chunk, Tabs region / poi / entities | nein | **umgesetzt P7** | Der gewählte oder zuletzt unter dem Mauszeiger liegende Chunk; Tabs Region / Entities / POI mit Markierung geänderter Teile. Laden über `GET /api/chunk` (Lese-Gate, `503` während einer Schreiboperation). |
| Baumansicht, Namen/Werte bearbeiten | | nein | **umgesetzt P7** | Lazy gerenderter Baum, Listen und Arrays seitenweise zu je 200 Einträgen, Detailbereich mit Validierung (kanonische Zahlen, Float/Double wie `Float.toString`, Stringlänge höchstens 65 535 Byte in NBT, Tiefe höchstens 512). |
| Tags hinzufügen (alle 12 Typen) | Array-Länge bis `Integer.MAX_VALUE` | nein | **umgesetzt P7** (angepasst) | Array- und Listenlänge höchstens 1 000 000, höchstens 2 000 000 Tags, geschätzte Größe 64 MiB (`NbtJson.Limits.DEFAULT`); der Plan-Body ist auf rund 4 MiB begrenzt (Warnung ab 3,5 MiB). |
| Tag löschen (Wurzel löschen = Teil-Chunk löschen) | | ja (beim Übernehmen) | **umgesetzt P7** | Tags löschen; ganze Teile löschen oder neu anlegen (`delete`/`replace` je Teil, Hash `absent` für fehlende Teile). |
| Tags verschieben (Drag & Drop) | mit Typprüfung | nein | teilweise **P7** | Verschieben um eine Position und Duplizieren; **kein** Drag & Drop. |
| Kopieren/Einfügen im Baum | | nein | teilweise **P7** | Duplizieren innerhalb des Elternknotens; **kein** Kopieren/Einfügen zwischen Tags. Änderungen lassen sich als JSON exportieren (Zwischenablage). |
| Array-Editor mit Bit-Ansicht für Long-Arrays | | nein | teilweise **P7** | Arrays werden als Elementliste bzw. Text bearbeitet; **keine** Bit-Ansicht. |
| Übernehmen | lädt Datei, ersetzt Chunk; erzwingt Zlib, Zeitstempel 0, verwirft unlesbare Chunks | ja | **umgesetzt P7** (korrigiert) | Kompression und Zeitstempel bleiben erhalten (neuer Teil: Zlib, Zeitstempel 0); über den Schreibpfad; Konfliktprüfung über Teil-Hashes („Chunk wurde seit dem Laden geändert“, das Speichern ist dann gesperrt); Validierung: DataVersion 2834–5023, `xPos`/`zPos`, Entities-`Position`. Andere Slots bleiben Byte für Byte erhalten. |
| Undo/Redo | nicht vorhanden | – | **umgesetzt P7** (neu) | Bis zu 200 Schritte. |
| Suche | nicht vorhanden | – | **umgesetzt P7** (neu) | Suche nach Name/Wert im Baum (höchstens 1000 Treffer). |
| SNBT-Textbearbeitung | nicht vorhanden | – | entfällt (vorerst) | |

## 6. Overlays

Modell: Typ, aktiv, `min`/`max`, `minHue`/`maxHue` (Standard Blau zu Rot), Zusatzwerte; ein Wert pro Chunk, Farbe HSB.
`N` = nächster Overlay-Typ, `O` = nächstes Overlay gleichen Typs. Verwaltung im Dialog „Overlays bearbeiten“
(`Strg+H`), Speicherung in `overlays.json`.

| Overlay | Bedeutung | Status | Anmerkung |
|---|---|---|---|
| `InhabitedTime` | Ticks | **umgesetzt P8** | Tag in Ticks, fehlender Tag = 0. |
| `Timestamp` | Header-Zeitstempel | **umgesetzt P8** | Aus dem Regionsheader, der Chunk wird nicht dekodiert. Grenzen auch als Datum mit Zeitzone. |
| `LastUpdate` | Ticks | **umgesetzt P8** | |
| `#Entities` | Anzahl Entities | **umgesetzt P8** | Ab DataVersion 2681 aus der Entities-Datei, davor aus dem Region-Chunk. |
| `#TileEntities` | Anzahl Block-Entities | **umgesetzt P8** | |
| `DataVersion` | DataVersion | **umgesetzt P8** | |
| `AverageHeight` | Durchschnittshöhe | **umgesetzt P8** (angepasst) | Nur ab DataVersion 2834 und nur für Chunks mit Status `full`; Höhe aus der Heightmap `WORLD_SURFACE` (das Original scannt die Blöcke und behandelt `barrier`/`structure_void` wie Luft, `WORLD_SURFACE` nicht). Chunks ohne diese Heightmap haben keinen Wert. |
| `#Blocks` | Anzahl gelisteter Blöcke | **umgesetzt P8** (korrigiert) | Nur ab DataVersion 2834. Abschnitte mit einem einzigen Paletteneintrag werden mitgezählt (das Original überspringt sie). Blocknamen werden auf Syntax geprüft, nicht still verworfen; höchstens 256 Namen. |
| `Path` | Wert/Größe an NBT-Pfad | **umgesetzt P8** (korrigiert) | Syntax wie im Original (`region`/`poi`/`entities` als Wurzel, `[n]` für Listen, `.size`); Pfad höchstens 1024 Zeichen und 32 Elemente, leere Elemente, unbekannte Wurzeln und ungültige Escapes sind Fehler, Zahlen werden nicht auf 32 Bit gekürzt. |
| `Script` (Groovy-Datei) | beliebiger Code | **offen** (im Panel nicht verfügbar) | Der Typ wird erkannt und **immer** mit „scripts disabled“ abgelehnt (`OverlayType.SCRIPT`, API und `overlays.json`-Import), auch mit aktivem `features.unsafeScripts`: Overlay-Anfragen sind GET-Kachelanfragen und können keinen Skripttext tragen. |
| Overlay-Import/-Export | im Original **keine** eigene Funktion, nur `overlays.json` | **umgesetzt P8** (angepasst) | Neu: Overlay-Definitionen als JSON herunter-/hochladen (Format von `overlays.json`, streng geparst: 1 MiB, 256 Overlays), damit Konfigurationen zwischen Original und Panel austauschbar sind. Die Definitionen liegen im Browser (`localStorage`), nicht auf dem Server; Import und Export laufen im Browser. |
| Overlay im Bild-Export (CLI) | | **umgesetzt P8** | Optionales Overlay im Bild-Export bei 50 % Deckkraft; nur auf gewählten Chunks sichtbar. |
| Overlay-Ebene auf der Karte | farbige Quadrate je Chunk, Legende, Wert unter dem Mauszeiger | **umgesetzt P8** | `GET /api/overlay` (Kachel, ETag, 204/503) und `GET /api/overlay/values` (1024 Werte als Dezimalstrings); Legende und Hover-Wert im Panel. Chunks ohne Wert sind transparent (das Original färbt sie wie den Wert 0). Werte sind 64 Bit breit (das Original kürzt auf 32 Bit). |
| Tastenkürzel | `N`, `O`, `Strg+H` | **umgesetzt P8** | `N` nächster Overlay-Typ, `O` nächstes Overlay gleichen Typs, `Strg+H` öffnet den Dialog „Overlays bearbeiten“. |

## 7. Bild-Export

| Feature | Original | Status | Anmerkung |
|---|---|---|---|
| Selektion als Bild | PNG der Bounding-Box, 1 px pro Block, Overlay 50 % Alpha, Limit 2³¹ Pixel im Speicher | **umgesetzt P8** (angepasst) | Lesejob `image` (`POST /api/image-export`) mit Download (`GET /api/exports/download`, nur für den Ersteller, `.png`). Bounding-Box der gewählten Chunks, nur gewählte Chunks sichtbar, Rest transparent; Kartenmodi (Standard, Höhlen, Ebene), Höhe und Schattierungen wie in der Karte. Streamendes PNG-Schreiben (`StreamingPngWriter`, bandweise je Regionsreihe) statt Pixelpuffer. Grenzen: höchstens 2^30 Pixel (1 Gpx, vor dem Schreiben geprüft), PNG höchstens `limits.maxExportBytes`; Aufbewahrung `jobs.exportRetentionHours`. Der Job speichert die Dimension vorher (`flushForRead`). Ein Dialog schätzt die Größe vorab. Am echten 26.3-Server geprüft (PNG-Abmessungen). |
| Screenshot der Ansicht | Canvas als PNG | **umgesetzt P8** (angepasst) | Im Browser aus dem Canvas (`canvas.toBlob`), ohne Server. |
| CLI `--mode image` | | **umgesetzt P8** | Entspricht dem Job oben. |
| Zoomstufe | immer 1:1 | **umgesetzt P8** (neu) | Maßstab 1, 2, 4, 8 oder 16 Blöcke je Pixel. |

## 8. CLI-Modus

Der CLI-Modus (`cli/ParamExecutor`: select, export, import, defragment, delete, change, cache, image) **entfällt** als
Kommandozeile. Alle Modi sind im Panel als Jobs verfügbar (Status je Funktion siehe oben). Die Textsyntax für Filter
(`--query`) und Felder (`--fields`) wird übernommen, damit Befehle aus der MCA-Selector-Doku im Panel funktionieren.
Interne Übersetzungsmodi entfallen.

## 9. Versionen

| Feature | Original | Status | Anmerkung |
|---|---|---|---|
| Unterstützte Versionen | 1.2.1 bis 26.3 (DataVersion bis 5023+, Implementierungen bis 5009) | angepasst P2 | Lesen aller Versionen umgesetzt (P2). Rendern ab DataVersion 2834 (1.18) umgesetzt (P2) und ab DataVersion 100 (1.9) umgesetzt (P8, Legacy-Renderer); Chunks unter DataVersion 100 erscheinen weiterhin als graue Fläche („nicht unterstützte Version“). Overlays: `AverageHeight` und `#Blocks` nur ab 2834, die übrigen Typen für alle Versionen, soweit der Chunk den Wert liefert (sonst kein Wert). Der Chunk-Editor schreibt Region-Teile nur mit DataVersion 2834 bis 5023. Filtern (P6, umgesetzt): Zugriffsstufen ab DataVersion 0; `Palette`, `Biome` und `Structures` nur ab 2834, ältere Chunks werden als „nicht unterstützt“ gezählt. Schreiben nur im Bereich DataVersion 2834 bis 5023; neuere Chunks werden nie geschrieben, sondern übersprungen und mit Warnung gemeldet, auch bei reinen Kopien (Original nutzt still die neueste Implementierung). |
| Versions-Dispatch | `@MCVersionImplementation`, `TreeMap.floorEntry` | **umgesetzt P2** | Sortierte Tabelle (`VersionRegistry`) statt Classindex-Annotationsprozessor; Renderer-Stufen 100, 1451, 1466, 2203, 2529, 2694, 2709, 2834, 2844, 5009. |
| Farbtabellen | JSON je Version bis 26.3 Snapshot 7 | angepasst P2 | Fallback `MapColor` aus Server-Registry für fehlende Blöcke. Für Chunks vor 1.13 (DataVersion 100 bis 1450, numerische Block-IDs) gibt es seit P8 zusätzlich die Tabellen `java_1_9` (`colors.csv`, `biome_colors.csv`); IDs ohne Eintrag werden schwarz gezeichnet. |
| Mapping-Generator | lädt Mojang-JARs, startet Server, braucht JavaFX | entfällt | Nicht auf dem Server. Neue Farbtabellen kommen mit Updates des Originals oder über den `MapColor`-Fallback. |
| Registry-Validierung | Namen gegen Registries, `'…'` für eigene | **umgesetzt P6** (teilweise) | Phase 6 validiert gegen die **mitgelieferten Listen von MCA Selector**; unbekannte Namen erzeugen Warnungen. Die Prüfung gegen die Live-Registries des Servers (Mod-Blöcke) ist **offen**. |

## 10. Einstellungen, Threads, Speicher

| Feature | Original | Status | Anmerkung |
|---|---|---|---|
| Globale Einstellungen (`settings.json`) | Sprache, Farben, Threads, Raster, Koordinaten, zuletzt geöffnet, Skripte | teilweise P4 (Sprache pro Browser; weitere Einstellungen pro Konto **offen**) | UI-Einstellungen pro Konto/Browser; Threads/Limits nur in `config/mcaseserver.json`. |
| Threads | process/write/parse-Pools, Prioritätsqueue | angepasst P2/P4 | Eigene Pools mit Limits und MSPT-Pause (architecture.md §6). |
| Speicher | kein Limit im Programm | **offen** (`limits.maxHeapFraction` ohne Wirkung) | `limits.maxHeapFraction`. |
| LevelDB-Cache | | entfällt | Ersetzt durch eigenen Cache ohne native Abhängigkeit. |
| Debug-Log | | angepasst P3 | Server-Log + Audit-Log. |

## 11. Formate, Kompression, Fehlerbehandlung

| Feature | Original | Status | Anmerkung |
|---|---|---|---|
| Region-Header | 8 KiB, Offset/Sektoren, Zeitstempel | **umgesetzt P2** | Zusätzlich Validierung (Header-Überlappung, Grenzen, Überlappungen zwischen Chunks). Dateien nie memory-mapped (Windows-Sperre). |
| Kompression | GZip, Zlib, keine, LZ4 (`LZ4BlockInputStream`), externe Varianten; Typ 127 nicht unterstützt | **umgesetzt P2** | Typ 127 wird gemeldet, nie überschrieben. Dekompression mit Größenlimit; LZ4 nur mit reinem Java-Decoder (kein JNI/Unsafe). |
| Externe `.mcc` | Schwelle 1 044 475 Byte, ab DataVersion 2203 | Lesen/Schreiben **umgesetzt P2** (korrigiert) | Immer im Ordner der Region-Datei, Symlinks abgelehnt; Mitbehandlung beim Löschen **umgesetzt P5**, bei Export und Import **umgesetzt P6** (Import liest die `.mcc` der Quelle). |
| Beschädigte Daten | Chunk wird übersprungen, Region bei Header-Fehler übersprungen | angepasst P2 | Gemeldet (Bericht, Statistik, Markierung), nie still repariert. |
| „Beschädigte Chunks löschen“ | nicht vorhanden | teilweise **P9** | „Beschädigte Chunks auswählen“ (`POST /api/filter/run` mit `corrupt: true`, jeder Chunk wird dekodiert, unlesbare sind das Ergebnis) setzt die Selektion; gelöscht wird anschließend über die normale Löschoperation mit Plan, Backup-Bestätigung und Passwort. Eine eigene Spezialoperation gibt es nicht. |
| Statistik | nicht vorhanden | **umgesetzt P4** (Lesejob) | Zähler je Dimension: Regionen, Chunks, beschädigt, Versionen, Kompression. |

---

## Bekannte Fehler des Originals, die nicht übernommen werden

1. Löschen/Export per Filter prüfen die Selektion mit der Region- statt der Chunk-Koordinate (`io/mca/Region`).
2. `TimestampFilter.toString` schreibt `LastUpdate`.
3. `BlockRegistry.parseBlockNames` verwirft unbekannte Namen still.
4. Abfragetyp `Script` erzeugt einen `CustomFilter`.
5. `Border`-Filter validiert nur 0–4.
6. `.mcc`-Dateien werden aus der falschen Welt gelesen, beim Löschen/Export nicht mitbehandelt.
7. NBT-Editor setzt Zeitstempel auf 0 und erzwingt Zlib.
8. Re-Encoding verwirft nicht parsbare Chunks.
9. Kein atomares Schreiben, keine Sperren, Temp-Dateien auf evtl. anderem Laufwerk.
10. Renderer bestimmt die Bits pro Biom aus der Array-Länge statt aus der Palettengröße (falsche Biomfarben bei 5–8 und
    17–32 Palettenwerten); im 26.3-Code geprüft: Vanilla nutzt `ceillog2(Palettengröße)`.
11. Renderer bestimmt die Bits pro Block aus der Array-Länge (falsch bei 11-Bit-Paletten).
12. Selektion: `invertAll` ändert die Map während der Iteration; `subtract`/`addAll` speichern das `ChunkSet` des
    Aufrufers per Referenz; `ChunkSet.removeIf`/`forEachFromInverse` mit Positions- bzw. Off-by-one-Fehlern.

## Sicherheitsrelevante Funktionen des Originals

| Funktion | Risiko | Umgang |
|---|---|---|
| Groovy: `Custom`-Filter/-Feld, `Script`-Filter/-Feld, `Script`-Overlay, `before()`/`after()` | Beliebige Code-Ausführung mit allen Rechten der JVM; beim `Custom`-Filter schon bei der Validierung (Ausbruch aus dem Wrapper per `}`) | Hinter `features.unsafeScripts` (Standard aus) und einer Passwortbestätigung der Session; keine Sandbox; kein Overlay-Skript im Panel; Audit `script.used` (security.md §11) |
| Beliebige Pfade in Filtern (`PlayerLocation`, `PlayerSpawn`, `Selection`), Import-/Export-Zielen, Weltordnern | Lesen/Schreiben außerhalb der Welt | Keine Pfade in der API (security.md §9) |
| Java-Serialisierung über die Zwischenablage | Deserialisierung nicht vertrauenswürdiger Daten | entfällt |
| Netzwerkzugriff (Update-Prüfung, Mapping-Generator) | Drittanfragen | entfällt |
| Unbegrenzte Eingaben (Radius, Array-Länge, Bildgröße, ganze Regionen im Heap) | Speicher-/CPU-Erschöpfung | Limits (security.md §8) |
