# MCASeServer – Architektur

Status: **Phase 0 – Entscheidungen vom 26.10.2026 eingearbeitet, Gesamtfreigabe ausstehend**. Annahmen, die in einer
späteren Phase gegen den echten 26.3-Code geprüft werden, mit **[PRÜFEN Pn]**.

Umsetzungsstand: **Phase 9 von 9 abgeschlossen (Release-Kandidat)**: Karte, Filter, Schreibpfad, Chunk-/NBT-Editor, Overlays, Bild-Export,
Groovy-Skripte, Anwenden beim nächsten Serverstart (Variante C) und die Härtung aus der unabhängigen Prüfung. Was bewusst oder aus Mangel an
Möglichkeiten offen blieb, steht am Ende von §15.

Begleitdokumente: [`feature-inventory.md`](feature-inventory.md) (Funktionsumfang MCA Selector und Portierungsstatus),
[`security.md`](security.md) (Bedrohungsmodell, Auth, Betrieb), [`installation.md`](installation.md) (Installation, Konfigurationsreferenz),
[`reverse-proxy.md`](reverse-proxy.md), [`backup.md`](backup.md) und [`operation.md`](operation.md) (Betrieb, Audit-Log, Fehlerbehebung).

---

## 1. Leitprinzipien

1. **Datensicherheit vor Funktion vor Geschwindigkeit.** Jede schreibende Operation ist entweder vollständig oder gar nicht
   ausgeführt, auch nach Absturz.
2. **Der Tick-Thread wartet nie auf das Panel.** Alle Panel-Arbeit läuft in eigenen, begrenzten Thread-Pools. Der
   Server-Thread führt nur kurze, vom Panel eingereichte Aufgaben aus.
3. **Default-Deny.** Zugriff, Netzwerk, Dateisystem, Funktionen: was nicht ausdrücklich erlaubt ist, ist verboten.
4. **Core ohne Minecraft.** Parsing, Filter, Operationen und Rendering sind reine Java-Bibliothek und vollständig ohne
   Server testbar.
5. **Verhalten wie MCA Selector**, soweit es auf einem laufenden Server sicher möglich ist.

## 2. Ergebnisse der Recherche

### 2.1 Lizenz

- `querz/mcaselector`: **MIT License**, „Copyright (c) 2018 - 2026 Querz“ (geprüft im Repo, Commit `d31bee6`,
  24.09.2026, Version 2.9). Portieren ist erlaubt; Lizenztext und Copyright kommen nach `THIRD_PARTY_LICENSES` und ins
  README.
- `Querz/NBT` (von MCA Selector genutzte NBT-Bibliothek): **MIT**, „Copyright (c) 2016 - 2020 Querz“.
- Weitere Abhängigkeiten von MCA Selector, die wir **nicht** übernehmen: JavaFX, RichTextFX, commons-cli,
  progressbar, leveldb, log4j-core. Die Schriftarten (Noto, OFL) werden nicht benötigt. **Groovy** wird seit Phase 9 übernommen, aber nur als
  optionale Laufzeitabhängigkeit für die Skriptfunktionen (siehe unten).
- Eigene Abhängigkeiten: Bouncy Castle (MIT-ähnliche Bouncy-Castle-Lizenz), Netty (Apache 2.0, vom Minecraft-Server
  mitgeliefert, nicht gebündelt), lz4-java und fastutil (Apache 2.0, ebenfalls vom Server mitgeliefert), **Apache Groovy 5.0.8** (Apache 2.0,
  unverändert als verschachteltes JAR im Mod-JAR, Hinweis und Lizenztext in `THIRD_PARTY_LICENSES`, wird nur bei aktivem `features.unsafeScripts` geladen).

### 2.2 Technik-Stand Minecraft 26.3 / Fabric (geprüft am 26.10.2026)

| Punkt | Stand | Quelle |
|---|---|---|
| Minecraft 26.3 | Release 15.09.2026, **DataVersion 5023**, Protokoll 777 | minecraft.wiki „Java Edition 26.3“, Mojang `version_manifest_v2` |
| Java | **Java 25** (`javaVersion.majorVersion = 25` im offiziellen Versions-JSON) | piston-meta.mojang.com |
| Obfuskierung/Mappings | Seit 26.1 **unobfuskiert**; Yarn wird ab 26.1 nicht mehr gepflegt; **keine Mappings nötig**, Mojang-Namen | docs.fabricmc.net „Migrating Mappings“, Fabric-Blog 26.3 |
| Loom | Plugin-ID **`net.fabricmc.fabric-loom`** (nicht remappend, für unobfuskierte Versionen; seit Loom 1.14). Blog empfiehlt 1.17; aktuell **1.19.3**. Wahl: **1.19.3** (neuester Release, gleiche Plugin-ID, Bugfixes; Rückfall auf 1.17 falls Probleme). | Loom-Releases, maven.fabricmc.net |
| Gradle | ≥ 9.4 (Loom 1.16+); Blog nennt 9.6.0 | Fabric-Blog, Loom-Releases |
| Fabric Loader | **0.20.1** (stabil) | meta.fabricmc.net `/v2/versions/loader/26.3` |
| Fabric API | **0.165.0+26.3** | maven.fabricmc.net `fabric-api/maven-metadata.xml` |
| Abhängigkeiten im Build | `modImplementation` entfällt, normales `implementation`/`compileOnly` | docs.fabricmc.net Porting 26.1 |
| Vom Server mitgeliefert | Netty **4.2.16.Final** inkl. `netty-codec-http`, lz4-java 1.10.1, fastutil 8.5.18, gson 2.14.0, log4j 2.26.0, slf4j 2.0.17 | Inhalt der offiziellen `server.jar` (SHA1 `33680f5f…`) |

**Weltformat seit 26.1** (Snapshot 6), bestätigt durch MCA Selector (`FileHelper`) und Drittquellen:

```
<world>/
  level.dat
  dimensions/minecraft/overworld/{region,entities,poi,data}/
  dimensions/minecraft/the_nether/...
  dimensions/minecraft/the_end/...
  dimensions/<namespace>/<pfad>/...     (Datapack-Dimensionen)
  players/{data,advancements,stats}/
  data/minecraft/...                     (namespaced)
```

Ältere Welten (Root-`region/`, `DIM-1/`, `DIM1/`) werden beim Upgrade umgezogen. Wir ermitteln Pfade **nicht** selbst,
sondern fragen den Server: `LevelStorageSource.LevelStorageAccess#getDimensionPath(ResourceKey<Level>)` (per `javap`
bestätigt).

**Region-Format:** unverändert Anvil (`r.<x>.<z>.mca`, 8 KiB Header, 4-KiB-Sektoren). Kompressionstypen 1 GZip, 2 Zlib,
3 unkomprimiert, 4 LZ4 (seit 24w04a, per `region-file-compression` in `server.properties`), 127 benutzerdefiniert;
+128 = externe Datei `c.<x>.<z>.mcc`. Chunk-NBT: `DataVersion`, `xPos`, `yPos`, `zPos`, `Status`, `sections`
(`block_states`, `biomes`, Licht), `block_entities`, `Heightmaps`, Ticks, `structures` usw. Das Wiki kündigt für 26.4
`Status` zu `status` an; das betrifft 26.3 noch nicht.

**MCA Selector und 26.3:** neueste Implementierungen bei DataVersion **5009** (26.3 Snapshot 7). Die Auswahl erfolgt per
`TreeMap.floorEntry`, d. h. 5023 nutzt die 5009-Logik. Konsequenz für uns:
- Lese-/Filterlogik für 26.3 funktioniert voraussichtlich, wird aber mit echten 26.3-Welten getestet.
- Die **Farbtabelle** endet bei Snapshot 7. Blöcke, die danach hinzukamen, haben dort keine Farbe. Ein Dedicated Server
  hat keine Client-Texturen, um die Tabelle neu zu erzeugen. Lösung: Fallback auf die `MapColor` des Blocks aus der
  Server-Registry (Fabric-Schicht liefert diese an den Core). Siehe 9.3.

**Relevante Server-Interna (per `javap` auf der 26.3-`server.jar` bestätigt):**
- `MinecraftServer#saveAllChunks(boolean, boolean, boolean)`, `#saveEverything(...)`, `#setAutoSave(boolean)`,
  `#isAutoSave()`.
- `ServerLevel#noSave` (Feld), `ServerLevel#save(ProgressListener, boolean, boolean)`.
- `ChunkMap extends SimpleRegionStorage`; `SimpleRegionStorage` hält einen `IOWorker`, `#synchronize(boolean)`, `#close()`.
- `IOWorker#synchronize(boolean)`, `#store`, `#loadAsync`; darunter `RegionFileStorage` mit Cache offener
  `RegionFile`-Handles (`Long2ObjectLinkedOpenHashMap`), `#flush()`, `#close()`.
- Drei getrennte Speicher je Dimension: Chunks (`ChunkMap`), Entities (`EntityStorage` mit eigener
  `SimpleRegionStorage`), POI (`PoiManager extends SectionStorage`).
- `TicketType`: `PLAYER_SPAWN`, `SPAWN_SEARCH`, `DRAGON`, `PLAYER_LOADING`, `PLAYER_SIMULATION`, `FORCED`, `PORTAL`,
  `ENDER_PEARL`, `UNKNOWN`. Kein dauerhaftes Spawn-Ticket mehr. Ohne Spieler halten nur `FORCED` (forceload),
  `PORTAL`, `ENDER_PEARL` und `DRAGON` Chunks geladen.
- `PlayerList#isOp(NameAndId)`, `#op`, `#deop`, `#getOps()`; `ServerOpList` (nicht threadsicher);
  Berechtigungen über `net.minecraft.server.permissions.*` (`PermissionLevel`, `LevelBasedPermissionSet`).

### 2.3 Referenzanalyse BlueMap, squaremap, Dynmap

| Aspekt | Befund | Übernahme |
|---|---|---|
| HTTP-Server | BlueMap: eigener NIO-Server ohne Limits (unbegrenzte Header/Bodies, 10 min Timeout). squaremap: Undertow. Dynmap: Jetty 9.4 (2020, geshaded, veraltet). | **Netty aus dem Server** mit eigenen Limits; kein eigener HTTP-Parser, keine zusätzlich gebündelte Server-Bibliothek. |
| Bindung | Alle drei standardmäßig `0.0.0.0`, ohne Auth. | Standard **`127.0.0.1`**, öffentlich nur bewusst. |
| TLS | Keiner der drei nativ (BlueMap: „won’t be added“). | **Natives TLS optional** + Proxy-Betrieb. |
| Proxy-Header | BlueMap loggt nur XFF (fälschbar), Dynmap hat `trusted-proxies` nur für Chat. | Auswertung nur von `trustedProxies`. |
| Auth | BlueMap/squaremap keine. Dynmap: SHA-256 mit globalem Salt, GET-Login, kein Rate-Limit, keine Session-Rotation, CVE-2019-12395 (fehlende Prüfung in einem Servlet). | Zentraler Default-Deny-Filter, Argon2id, POST-only, Rate-Limits, Rotation. |
| Assets | BlueMap entpackt Webapp auf Platte (veraltete Dateien nach Updates). | Assets direkt aus dem JAR, vorkomprimiert, mit ETag. |
| Push | BlueMap SSE mit 64er-Queue pro Client, Client wird bei Überlauf getrennt, 30 s Keepalive. | Zunächst SSE geplant; **umgesetzt ist Polling** (`GET /api/jobs`), siehe §10. |
| Last | BlueMap: Render-Pool, Pausieren ab Spielerzahl; Dynmap: Pausieren unter Mindest-TPS. | Render-Pool niedriger Priorität, Pause bei hoher MSPT. |
| Hosting | Pterodactyl: zusätzliche Allocation, Bindung `0.0.0.0` im Container, Host-Proxy auf `172.18.0.1`. Häufige Fehler: Port belegt, `https://` auf HTTP-Port, Firewall. | Klare Startmeldungen, Hinweis bei `BindException`, Doku. |

Details: Abschnitt 15 von `security.md` und die Rechercheunterlagen.

## 3. Modulaufteilung

Gradle-Multiprojekt, ein auslieferbares Mod-JAR.

```
mcaseserver/
├─ core/       reines Java 25, keine Minecraft-Abhängigkeit
├─ web/        HTTP-API, Auth, Sessions, Jobs, Kachel-Cache; hängt von core ab, Netty nur compileOnly
├─ fabric/     Mod-Einstieg, Befehle, OP-Snapshot, Wartungsmodus, Mixins; bündelt core, web, frontend
├─ frontend/   TypeScript-SPA, mit esbuild gebaut, Ergebnis als Ressourcen ins JAR
└─ docs/
```

### 3.1 `core`

| Paket | Inhalt | Herkunft |
|---|---|---|
| `nbt` | Gehärteter NBT-Leser/-Schreiber (Limits, siehe security.md §10), SNBT, **`NbtJson`** (verlustfreie, typisierte JSON-Form für den Editor, siehe unten) | Port von Querz/NBT, gehärtet; `NbtJson` eigen |
| `region` | `RegionFile`-Leser/-Schreiber, Header-Validierung, Kompression (GZip/Zlib/none/LZ4), externe `.mcc`, Fehlerberichte | Port MCA Selector `io.mca` |
| `world` | Modell: Dimension, Region-/Chunk-Koordinaten, `RegionTriple` (region/entities/poi) | eigen |
| `version` | DataVersion-Handler (Filter-, Änderungs-, Render-Logik je Version) | Port MCA Selector `version` |
| `selection` | Chunk-/Regionsselektion, Invertieren, CSV Import/Export (MCA-Selector-Format) | Port |
| `chunk` | Versionszugriff auf Chunk-NBT (`ChunkAccessors`-Registry ab DataVersion 0/1466/1921/2681/2834/2844/5009) und Schreibseite: `ChunkFormat` (nur DataVersion 2834–5023), `ChunkRelocator`, `ChunkMerger`, `ChunkEdits`, `Heightmaps`, `PalettedContainer`, `Snbt` | Port + eigen |
| `filter` | Filterbaum (AND/OR, Gruppen, Vergleichsoperatoren), alle Filtertypen, Textsyntax | Port |
| `change` | Feldänderungen (change/force): `ChangeParser`, `FieldType` | Port |
| `ops` | Reine Transformationen: Region-Inhalt alt zu Region-Inhalt neu (`DeleteOperation`, `ChangeOperation`, `ImportOperation`, `SwapOperation`, `DefragmentOperation`, `ExportOperation`, `ChunkEditOperation`; Ergebnis je Region als `RegionChanges`). Lesende Hilfsklasse für den Editor: `ChunkView` | Port + eigen |
| `render` | Kachel-Renderer, Schattierung, Farbtabellen, `ColorProvider`-Schnittstelle. Ab DataVersion 2834 `ChunkRenderer_21w37a` … `_26_3_snapshot_7`; **Legacy ab DataVersion 100** (`LegacyChunkRenderer` mit den Ausprägungen `ChunkRenderer_15w32a` bis `_21w15a`, `NumericColorMapping` für Blöcke mit numerischer ID bis 1.12) | Port |
| `overlay` | Overlay-Modell (`Overlay`, `OverlayType`, `OverlayBounds`, `PathSpec`), Werteberechnung je Region (`OverlayValues`, `RegionValues`), HSB-Farben (`OverlayColors`), Austauschformat `overlays.json` (`OverlayJson`) | Port |
| `image` | PNG-Kodierer (`PngEncoder`), streamender PNG-Schreiber (`StreamingPngWriter`), Selektions-Bild (`SelectionImage`) | Port + eigen |
| `txn` | Journal (Write-Ahead), atomares Schreiben, Recovery | eigen |
| `script` | Groovy-Skripte (nur mit `features.unsafeScripts`): `ScriptEngine`, `ScriptPolicy`, `CompiledScript`, `ScriptSession`, `ScriptChunk`; verwendet von `filter/CustomFilter`, `filter/ScriptFilter` und den Feldern `change/Field.Custom`, `Field.Script` | Port MCA Selector `io.GroovyScriptEngine`, mit Änderungen (siehe unten) |

`core` kennt keine Threads des Servers und kein Netzwerk. Alle Operationen arbeiten auf Dateien bzw. Byte-Puffern und sind
mit erzeugten und echten Testwelten testbar.

Laufzeit-Bibliotheken von `core`, die der Minecraft-Server mitliefert (nur `compileOnly`, nie gebündelt): Gson 2.14.0
(Farbtabellen) und lz4-java 1.10.1 (`at.yawk.lz4`, LZ4-Chunks). `core` nutzt die neue Builder-API von lz4-java mit dem
reinen Java-Decoder; ändert ein künftiges Minecraft-Update diese Bibliothek, zeigt sich das als `NoSuchMethodError` beim
Lesen von LZ4-Chunks. Deshalb liest ein Integrationstest in Phase 3 einen LZ4-Chunk über den echten Mod auf einem echten
Server.

Umgesetzt in Phase 2: `nbt`, `region` (Lesen, Schreiben in Bytes, `.mcc`), `selection` (inkl. CSV), `version`,
`render` (DataVersion ≥ 2834), `image` (PNG). Umgesetzt in Phase 5: `txn` (Journal, Transaktion, Recovery) und
`ops.DeleteOperation`. Umgesetzt in Phase 6: `filter`, `change`, `chunk` und die Operationen Ändern, Importieren, Swap,
Defragmentieren, Exportieren (Details unten). Umgesetzt in Phase 7: `nbt.NbtJson`, `ops.ChunkView`,
`ops.ChunkEditOperation`. Umgesetzt in Phase 8: Legacy-Renderer (DataVersion 100 bis 2833), `overlay`, `image.StreamingPngWriter`
und `image.SelectionImage`. Umgesetzt in Phase 9: `script` (Groovy) mit den Skript-Filtern und -Feldern. Damit ist `core` vollständig.

**Groovy-Skripte (`core/script`, Phase 9).**
- `ScriptEngine` übersetzt Skripte mit der Groovy-API direkt (kein JSR 223). Ein Engine-Objekt hat einen eigenen `GroovyClassLoader`, einen LRU-Cache von
  höchstens 128 kompilierten Skripten und kompiliert seriell. Ohne aktive `ScriptPolicy` wird Groovy nie geladen (`ScriptsOffWithoutGroovyTest`).
- Grenzen: Skripttext höchstens 64 KiB (`ScriptPolicy.MAX_SCRIPT_BYTES`), **2 Sekunden je Aufruf** über die AST-Transformationen `TimedInterrupt` (Uhr startet
  mit dem Skriptobjekt, also je Aufruf) und `ThreadInterrupt` (Abbruch von Aufträgen). Beide greifen zu Beginn von Methoden und Closures und in Schleifen;
  blockierende Java-Aufrufe halten sie nicht an. **Keine Sandbox**: beliebige Code-Ausführung ist beabsichtigt, die Grenzen schützen nur vor Versehen.
- Standard-Importe: `de.mcaseserver.core.nbt.*`, `de.mcaseserver.core.script.*`. Variablen und Funktionen: siehe `operation.md` §6.
- Abweichungen vom Original: Der Text eines `Custom`-Filters ist der Rumpf eines Skripts (nicht `def test() {...}`), es wird bei der Validierung nichts
  ausgeführt, jeder Aufruf hat ein Zeitlimit, `ScriptChunk.getRegion()` liefert das Wurzel-`CompoundTag` dieses Projekts (die API weicht von Querz-NBT ab),
  `matchesRegion` ohne Definition schließt keine Region aus, der Skript-Text ersetzt den Dateipfad. Der Overlay-Typ `Script` ist im Panel nicht
  verfügbar, weil Overlay-Anfragen GET-Kachelanfragen sind.
- Der Zugang aus dem Web-Modul läuft über `ScriptAccess` (Konfigurationsschalter plus Passwortbestätigung der Session, Audit `script.used`, Archiv
  `mcaseserver/scripts/<sha256>.txt`, Fehlercodes `scripts_disabled` und `scripts_require_step_up`).

**Chunk-/NBT-Editor (`core`, Phase 7).**
- `NbtJson` ist eine verlustfreie, typisierte JSON-Form von NBT. Jeder Tag ist ein Objekt `{"t": <Typ 1..12>, "v": <Wert>}`;
  Byte/Short/Int sind JSON-Zahlen, Long und Long-Arrays Dezimal**strings** (64 Bit passen nicht in JavaScript-Zahlen), Float
  und Double Strings in der Form von `Float.toString`/`Double.toString` (inkl. `"NaN"`, `"Infinity"`, `"-0.0"`). Jede NaN mit
  anderem Bitmuster (Payload oder Vorzeichen) wird als `"NaN:0x<Hex>"` geschrieben (8 Stellen bei Float, 16 bei Double, Kleinbuchstaben),
  damit NBT zu JSON zu NBT die Bits exakt erhält. Compounds sind Arrays aus `[Name, Tag]`-Paaren in gespeicherter Reihenfolge
  (JSON-Objekte garantieren keine Ordnung); Listen tragen ihren Elementtyp als `et` (eine leere Liste mit Typ behält ihn).
- `NbtJson.fromJson` ist **streng**: genaue Struktur ohne zusätzliche Schlüssel, genaue Typen und Wertebereiche, kanonische Zahlentexte
  (keine führenden Nullen, kein `+`, bei Ganzzahlen kein Bruch und kein Exponent), Float/Double-Strings exakt wie das JDK sie
  druckt, keine doppelten Compound-Schlüssel, homogene Listen. Standardlimits (`NbtJson.Limits.DEFAULT`): Tiefe 512, 2 000 000 Tags,
  Strings und Schlüssel 1 000 000 Zeichen (zusätzlich höchstens 65 535 Byte in NBT), Arrays und Listen 1 000 000 Einträge,
  geschätzte Binärgröße 64 MiB. Fehler nennen den Pfad zur Fundstelle (`NbtJsonException`).
- `ChunkView.load` liest die drei Teile eines Chunks (Region, Entities, POI) mit je einem **Hash** des gespeicherten Streams.
  Kaputte oder nicht dekodierbare Teile werfen nie, sondern werden als `problem` gemeldet.
- `ChunkEditOperation` plant das Ersetzen oder Löschen der Teile **eines** Chunks (`KEEP`, `REPLACE`, `DELETE` je Teil) und schreibt nichts
  selbst; das Ergebnis ist ein `RegionChanges`, das die Transaktion anwendet. Der **Teil-Hash** (`partHash`) ist SHA-256 über
  Kompressions-ID, Extern-Flag, Zeitstempel und die komprimierten Bytes des Slots; ein fehlender Teil hat den Hash `absent`. Die Planung
  vergleicht die Hashes des Editors mit den aktuellen Dateien. Weicht auch nur ein Teil ab, endet sie mit dem Problem „Chunk wurde seit dem
  Laden geändert“ (kein Überschreiben neuerer Daten). Alle anderen Slots der betroffenen Dateien werden als rohe komprimierte Bytes
  übernommen und byteweise verifiziert; eine Datei mit unlesbarem anderem Slot wird nicht neu geschrieben. Der geänderte Slot behält Kompression und
  Zeitstempel (neuer Teil: Zlib, Zeitstempel 0); der Verifizierer dekodiert ihn und vergleicht das NBT. Das Löschen des letzten Chunks einer Datei
  löscht die Datei; `.mcc` bleibt konsistent wie bei den anderen Operationen.
- Validierung des neuen Inhalts: Region-Teil mit `DataVersion` im Bereich **2834 bis 5023** (`ChunkFormat.MIN_WRITE_VERSION` bis
  `McaseCore.MAX_TESTED_DATA_VERSION`), `xPos`/`zPos` müssen zum Chunk passen; Entities-Teil mit `Position` (Int-Array mit zwei Werten) passend zum Chunk und
  DataVersion nicht über 5023; POI-Teil mit DataVersion nicht über 5023. Zusätzlich muss das NBT kodierbar sein und die Größe `limits.maxChunkBytes`
  einhalten. Eine Änderung ohne einen Teil ungleich `KEEP` ist ein No-op.

**Filter-Engine (`core/filter`, Phase 6).**
- Versionszugriff: Die Registry `ChunkAccessors` wählt je DataVersion den Zugriff auf das Chunk-NBT (Stufen 0, 1466,
  1921, 2681, 2834, 2844, 5009). `Palette`, `Biome` und `Structures` gibt es nur ab DataVersion 2834; ältere Chunks werden
  dabei als „nicht unterstützt“ gezählt (nicht als Treffer, nicht als Fehler).
- Parser-Limits für die Textsyntax: 16 KiB Text, Verschachtelungstiefe 32, Listen höchstens 256 Einträge.
- `Custom` und `Script` liefern „scripts disabled“, solange der Parser keine aktive Skript-Engine bekommt (`ParseOptions.withScripts`). Seit Phase 9
  übergibt `FilterApi` die Engine nur, wenn `features.unsafeScripts` gesetzt ist **und** die Session ihr Passwort im Step-up-Fenster bestätigt hat; dann
  entstehen `CustomFilter` und `ScriptFilter` (Text bis 256 KiB statt 16 KiB). Beim Validieren werden Skripte nur kompiliert.
- `xPos`/`zPos` filtern auf Slot-Koordinaten (Position im Regionsheader); der Regionsvorfilter ist exakt.
- `Border` ist nur für die Aktion SELECT zulässig, Werte 0–8.
- Namenslisten (Blöcke, Biome, Strukturen, Entities) sind die mitgelieferten Listen von MCA Selector, nicht die Live-Registries
  des Servers. Problem- und Warntexte aus `core` sind teilweise englisch.

**Schreibseite (`core/chunk`, `core/change`, `core/ops`, Phase 6).**
- `ChunkFormat` schreibt nur DataVersion 2834 bis 5023. Chunks mit höherer DataVersion werden nie geschrieben, sondern
  übersprungen und mit Warnung gemeldet, auch bei reinen Kopien (Import ohne Änderung).
- Feldänderungen: `ChangeParser` und `FieldType` decken alle Felder aus feature-inventory §4a ab, außer `Custom` und
  `Script`.
- `ImportOperation` (mit `ImportOptions`): `.mcc`-Dateien kommen aus der **Quelle**; Überschreiben-Semantik wie im Original;
  nach einem Y-Offset oder dem Zusammenführen von Sektionen werden die Lichtdaten entfernt, damit der Server neu berechnet;
  Entity-UUIDs werden erneuert.
- `SwapOperation` vertauscht genau zwei Chunks in **einer** Transaktion über beide Regionen.
- `DefragmentOperation` entfernt ungenutzte Sektoren; `ExportOperation` schreibt Region, Entities, POI und `.mcc` in ein
  ZIP-Archiv.
- Alle schreibenden Operationen liefern ihr Ergebnis je Region als `RegionChanges`; die Transaktion (`core/txn`) bleibt
  die einzige Stelle, die Dateien ersetzt.

**Legacy-Renderer (`core/render`, Phase 8).**
- `DataVersions.MIN_RENDER_DATA_VERSION = 100` (Minecraft 1.9): Chunks ab DataVersion 100 werden gerendert. Die Registry
  bildet die Stufen 100 (15w32a, auch Chunks ohne DataVersion), 1451, 1466, 2203, 2529, 2694, 2709 und 2834, 2844, 5009 ab. Ältere Chunks
  erscheinen weiterhin als graue Fläche („nicht unterstützte Version“, `UNSUPPORTED_VERSION_COLOR`).
- `LegacyChunkRenderer` ist die gemeinsame Implementierung der Abschnittslayouts vor 1.18 (`Level.Sections` mit numerischen Block-IDs bis 1.12
  oder mit Palette und gepackten `BlockStates` für 1.13 bis 1.17); die Klassen `ChunkRenderer_15w32a` bis `_21w15a` sind Ausprägungen mit
  eigenem Block-/Biom-Speicher. `NumericColorMapping` liefert die Farben für Blöcke mit numerischer ID (Tabellen `java_1_9`).
- Gegenüber dem Original korrigiert: echte NBT-Array-Typen, Validierung von Palette und `BlockStates` beim ersten Zugriff,
  Bits pro Block aus der Palettengröße (wo das Layout Indizes an Long-Grenzen auffüllt), `Add`-Array (IDs über 255) wird gelesen,
  Höhengrenzen bei `_17w47a`/`_21w06a`.
- Die Renderer-Version im Kachel-Cache-Schlüssel ist `r2` (`TileService.RENDERER_VERSION`).

**Overlays und Bild-Export (`core/overlay`, `core/image`, Phase 8).**
- Typen wie im Original, mit dessen Konstantennamen in `overlays.json`: `InhabitedTime`, `Timestamp`, `LastUpdate`, `#Entities`, `#TileEntities`,
  `DataVersion`, `AverageHeight`, `#Blocks`, `Path`; `Script` wird erkannt und mit „scripts disabled“ **immer** abgelehnt, auch mit aktivem `features.unsafeScripts`: Overlay-Anfragen sind GET-Kachelanfragen und
  können keinen Skripttext tragen (Overlay-Skripte sind im Panel nicht verfügbar).
  `OverlayJson` liest und schreibt das Format von MCA Selector (`overlays.json`) streng (Syntax, Mitgliedertypen, Limits: 1 MiB Text, 256 Overlays,
  je Overlay 256 Block-Namen à 256 Zeichen, Rohtext 4096 Zeichen).
- `OverlayValues.compute` berechnet den Wert je Chunk einer Region und wirft nie bei beschädigten Daten: unlesbare oder nicht unterstützte Chunks haben
  keinen Wert und werden gezählt (anders als das Original, das 0 zeigt). `AverageHeight` gibt es nur ab DataVersion 2834, nur für Chunks mit Status `full`
  und liest die Höhe aus der Heightmap `WORLD_SURFACE` (das Original scannt die Blöcke; Abweichung bei `barrier`/`structure_void`). `#Blocks` ab
  DataVersion 2834; Abschnitte mit nur einem Paletteneintrag werden mitgezählt. `Path` folgt der Syntax des Originals (`region|poi|entities/…/[n]`, `.size`),
  mit Limits (Text 1024 Zeichen, 32 Elemente) und strengerer Fehlerbehandlung als das Original.
- `OverlayColors`: HSB-Farbverlauf zwischen `minHue` und `maxHue` (Standard Blau zu Rot), 64-Bit-Werte, Chunk ohne Wert vollständig transparent.
- `StreamingPngWriter` schreibt RGBA-PNGs zeilenweise (Speicher = eine Zeile, unabhängig von der Höhe); `SelectionImage` exportiert die Bounding-Box
  einer Selektion bandweise je Regionsreihe, nur gewählte Chunks sichtbar, optional mit Overlay bei 50 % Deckkraft, Maßstab 1 bis 16 Blöcke je Pixel,
  Größenprüfung vor dem ersten Byte.

### 3.2 `web`

- `http`: Netty-Pipeline (TLS optional, HTTP-Codec, Limits, Timeouts), Router, statische Assets aus dem Classpath.
- `auth`: Konten, Argon2id, TOTP, Setup-/Login-Tokens, Rate-Limiter, Sessions, CSRF, zentraler Autorisierungsfilter.
- `api`: JSON-Endpunkte (Abschnitt 11): u. a. `FilterApi` (Validieren, Filterlauf, Ergebnisablage), `ExportApi`
  (ZIP-Export, **Bild-Export** `exportImage`, Download), `UploadApi` (Import-Quellen), `OpsApi` (Pläne und Ausführung,
  seit Phase 7 auch der Plantyp `edit-chunk`, seit Phase 9 der Modus `restart` und die Routen für vorgemerkte Schreibvorgänge), `ScheduledWrites`
  (Vormerkungen für den nächsten Serverstart, Variante C, §8.6), `ScriptAccess` (Zugangsprüfung, Audit und Archiv der Groovy-Skripte), `WritePreparer`
  (gemeinsame Vorbereitung der Plantypen für Panel und Start), `ChunkApi` (Chunk-Teile für den Editor, `GET /api/chunk`), `OverlayApi`
  (Overlay-Kachel und Overlay-Werte), `SelectionInput` (Selektion aus Request lesen), `JsonBody` (strenger JSON-Zugriff, `parseDeep` für
  tief verschachteltes Editor-JSON). SSE-Kanal nicht umgesetzt (Polling, §10).
- `ops`: Schreibplanung und -ausführung: `PlanStore`, `WritePlan` und `RegionWrite` (generische Einheiten, siehe §8),
  `DeletePlan`/`DeleteWrite`, `SelectionCodec`, `WriteGate`.
- `world`: Dimensionen und Pfade, `PlayerDataFiles` (liest `players/data/*.dat` für die Filter `PlayerLocation` und
  `PlayerSpawn`; Live-Positionen online Spieler über `FabricServerBridge`).
- `jobs`: Job-Manager (Warteschlange, Fortschritt, Abbruch, Ergebnisberichte, Persistenz der Ergebnisse).
- `tiles`: Kachel-Cache (RAM-LRU; ein Plattencache ist nicht umgesetzt), Render-Pool; `TileService` liefert Karten-, Übersichts- und **Overlay-Kacheln**
  (`TileService.overlay`, gleicher Cache, Schlüssel enthält die vollständige Overlay-Definition und Größe/Änderungszeit der drei Dateien).
- `audit`: Audit-Log.

`web` spricht mit dem Spielserver ausschließlich über die Schnittstelle **`ServerBridge`** (OP-Snapshot,
Dimensionsliste mit Pfaden, Wartungsmodus betreten/verlassen, Speichern/Flush, Kick, `ColorProvider`). Für Lesejobs gibt es
`flushForRead(dimension)` (siehe §7). In Tests ersetzt eine Fake-Implementierung den Server.

### 3.3 `fabric`

- `DedicatedServerModInitializer` (nur Dedicated Server; `environment: "server"` in `fabric.mod.json`).
- Lebenszyklus: Start des Webservers nach `SERVER_STARTED`, Stopp bei `SERVER_STOPPING`; **Recovery vor dem Laden der
  Level** im Event `SERVER_STARTING` (in Phase 1 auf 26.3 gemessen: dort sind 0 Level geladen, Region-Dateien also noch
  nicht geöffnet).
- `OpSnapshotService`: unveränderlicher Snapshot, Mixins auf `PlayerList#op/deop` und `StoredUserList#add/remove/clear/load`
  (gefiltert auf die OP-Liste; `load()` schreibt direkt in die interne Map und umgeht `add`).
- `MaintenanceController`: Wartungsmodus (Abschnitt 8).
- Mixins: Join-Sperre (Login), Autosave-Pause, Stolperdraht an `RegionFileStorage` für gesperrte Regionen, Zugriff auf den
  Handle-Cache (Accessor), Ticket-Abfrage.
- Befehle `/mcaseserver ...` (security.md §13).
- Vormerkungen für den nächsten Start: `McaseServerMod.runScheduledWrites` (§8.6).
- `ServerBridge`-Implementierung, `MapColorProvider` (Fallback-Farben aus der Block-Registry).

### 3.4 `frontend`

- TypeScript, **kein Framework**, keine Laufzeit-Abhängigkeiten. Gebaut mit esbuild (einzige Dev-Abhängigkeit,
  `package-lock.json`, `npm ci --ignore-scripts`), Gradle ruft den Build auf. Ergebnis: wenige gehashte Dateien
  (`app.<hash>.js`, `app.<hash>.css`), vorkomprimiert (gzip), im JAR unter `/web/`.
- Strikte CSP-Kompatibilität: kein Inline-Script/Style, kein `eval`.
- Relative URLs: Betrieb unter `/` oder einem Unterpfad hinter einem Proxy ohne Konfiguration.
- Karte auf `<canvas>` (eigene kleine Kartenkomponente: Zoom, Pan, Pinch, Raster, Selektion), Dialoge als native
  `<dialog>`-Elemente.
- **Chunk-/NBT-Editor** (`nbt-editor.ts`, Modell in `nbt-model.ts`, Phase 7): lädt die drei Teile eines Chunks als typisiertes JSON,
  zeigt sie als Baum (Listen und Arrays seitenweise zu je 200 Einträgen), Suche nach Name/Wert, Bearbeiten von Namen und Werten mit Validierung, Anlegen,
  Duplizieren, Verschieben und Löschen von Tags, Anlegen und Löschen ganzer Teile, Undo/Redo (höchstens 200 Schritte). Speichern geht als Plan `edit-chunk` durch den normalen Schreibablauf
  (Backup-Bestätigung, Passwort); Meldet der Server „Chunk wurde seit dem Laden geändert“ (stale), sperrt der Editor das Speichern; die Änderungen lassen sich vorher exportieren, danach wird der Chunk neu geladen (die Änderungen gehen dabei verloren).
  Alle Weltdaten werden nur über `textContent` gesetzt. Der Body eines Plans ist auf rund 4 MiB begrenzt (Warnung ab 3,5 MiB).
- **Overlays und Bild-Export** (Phase 8): `overlay-store.ts` (Definitionen im Browser, `localStorage`), `overlay-dialog.ts` (Dialog „Overlays bearbeiten“,
  Import und Export von `overlays.json`), `overlay-ui.ts`/`map/overlay-tiles.ts` (Legende, Ebene über der Karte, Hover-Wert über `/api/overlay/values`),
  `image-dialog.ts`/`image-export.ts` (Dialog „Selektion als Bild“ mit Größenabschätzung), Screenshot der Ansicht aus dem Canvas (`canvas.toBlob`, ohne Server).
  Tastenkürzel: `N` nächster Overlay-Typ, `O` nächstes Overlay gleichen Typs, `Strg+H` Dialog.

## 4. Datenflüsse

**Kachel lesen**
```
Browser ──GET /api/dim/{dim}/tile/{z}/{x}/{z}──▶ Netty-Worker ──Auth-Filter (Session, OP-Snapshot)──▶ Tile-Cache
  Treffer (ETag gleich) ──▶ 304 / PNG
  Fehltreffer ──▶ mcase-tiles: Region-Datei lesen (core.region, Validierung, Retry) ──▶ core.render ──▶ Cache ──▶ PNG
Server-Thread: nicht beteiligt
```

**Filterlauf (Lesejob)**
```
Browser ──POST /api/filter/validate {text, zone}──▶ Syntax und Limits prüfen (Live-Validierung im Dialog, führt nichts aus)
Browser ──POST /api/filter/run {dimension, text, zone, selection | filterResultId, onlySelected}──▶ Auth + CSRF ──▶ Validierung ──▶ JobManager (Queue)
mcase-jobs: Dimension speichern und synchronisieren (flushForRead, übersprungen bei /save-off, siehe §7)
         ─▶ Regionen iterieren (RegionMatcher-Vorfilter exakt, Parsen, Filter; Lesen über das Lese-Gate der Dimension)
         ─▶ Ergebnis-Selektion + Bericht (Problem- und Warnliste)
         ─▶ FilterApi-Ergebnisablage: filterResultId (je Account höchstens 8, insgesamt 32, 30 min)
Polling (GET /api/jobs) ──▶ Browser (Fortschritt); GET /api/filter/result?id= liefert die Ergebnis-Selektion (Base64)
Die Aktionen im Dialog: „Selektion setzen“ und „hinzufügen“ lesen das Ergebnis im Browser; Export, Ändern und Löschen
senden stattdessen nur die filterResultId (statt `selection`) an /api/export bzw. /api/ops/plan.
```
Lesejob-Ergebnisse bleiben im Speicher abrufbar (nur Schreibjobs werden persistiert, §10). Hinweis zum Flush siehe §7.

**Export (Lesejob, ab Phase 6)**
```
Browser ──POST /api/export {dimension, selection | filterResultId}──▶ Auth + CSRF ──▶ Lesejob "export"
   flushForRead ─▶ ExportOperation je Region (Lese-Gate) ─▶ ZIP in mcaseserver/exports/<id>.zip.tmp
   ─▶ Besitzer-Datei <id>.owner ─▶ atomarer Move auf <id>.zip
   Abbruch bei Überschreiten von limits.maxExportBytes (Standard 8 GiB) oder zu wenig freiem Platz; Audit export.created
Browser ──GET /api/exports/download?id=──▶ Auth ──▶ nur der erzeugende Account (sonst 404) ──▶ Datei per Response.file gestreamt (Audit export.download)
```

**Bild-Export (Lesejob, ab Phase 8)**
```
Browser ──POST /api/image-export {dimension, selection | filterResultId, scale, height, mode, shade, water, altitude, overlay?}──▶ Auth + CSRF
   ──▶ Lesejob "image": flushForRead ─▶ Größenprüfung vor dem ersten Byte (höchstens 2^30 Pixel = 1 Gpx)
   ─▶ SelectionImage: je Regionsreihe ein Band; Kartenpixel vom RegionRenderer, optional Overlay-Pixel (OverlayValues/OverlayColors, 50 %)
       ─▶ StreamingPngWriter ─▶ mcaseserver/exports/<id>.png.tmp ─▶ .owner ─▶ atomarer Move auf <id>.png
   Abbruch bei limits.maxExportBytes (LimitedOutputStream) oder Job-Abbruch; Audit export.created (kind=image)
Browser ──GET /api/exports/download?id=──▶ wie beim ZIP-Export (nur der Ersteller, Dateiendung .png)
Screenshot der Ansicht: nur im Browser (Canvas.toBlob), keine Anfrage.
```

**Overlay lesen (ab Phase 8)**
```
Browser ──GET /api/overlay?dim&x&z&scale&type&min&max&minHue&maxHue&data&zone──▶ Auth ──▶ TileService.overlay (RAM-Cache, Render-Pool)
   ─▶ OverlayValues.compute (Region/Entities/POI lesen, Lese-Gate) ─▶ OverlayColors ─▶ PNG (ETag, 204 = keine Werte, 503 = ausgelastet)
Browser ──GET /api/overlay/values?dim&x&z&type&…──▶ 1024 Werte einer Region (Dezimalstrings, null = kein Wert) für den Hover-Wert
Die Definitionen liegen im Browser; jede Anfrage trägt die vollständige Definition. Kein Flush (Stufe 1, §7).
```

**Chunk-/NBT-Editor (ab Phase 7)**
```
Browser ──GET /api/chunk?dim&cx&cz──▶ Auth ──▶ Lese-Gate ──▶ ChunkView.load: drei Teile (region/entities/poi) als typisiertes JSON (NbtJson)
   + je Teil hash, Kompression, extern, Zeitstempel, ggf. problem
Browser: bearbeiten, Undo/Redo, lokal validieren
Browser ──POST /api/ops/plan {type:"edit-chunk", dimension, cx, cz, hashes{region,entities,poi},
          region|entities|poi: {kind: "keep"|"replace"|"delete", nbt: <typisiertes JSON als String>}}──▶ Auth + CSRF
   ──▶ nbt-String mit JsonBody.parseDeep (Verschachtelung bis 4096), NbtJson.compoundFromJson (Limits DEFAULT) ──▶ Lesejob "plan-edit-chunk"
   ChunkEditOperation: Validierung, Hash-Vergleich (stale: "Chunk wurde seit dem Laden geändert"), eine Einheit (RegionWrite)
   ──▶ weiter wie bei jeder Schreiboperation (Plan, Backup-Bestätigung, Passwort/TOTP, Wartungsmodus, Transaktion)
```

**Upload als Import-Quelle (ab Phase 6)**
```
Browser ──POST /api/uploads/begin {name, size}──▶ uploadId (je Account höchstens 2 aktive; Größe ≤ limits.maxUploadBytes)
Browser ──POST /api/uploads/chunk {uploadId, offset, data}──▶ JSON-Teile, `data` Base64 mit höchstens 3 MiB dekodiert
   (Slot für große Bodies, ca. 4 MiB); Teile müssen lückenlos in Reihenfolge ankommen
Browser ──POST /api/uploads/finish {uploadId}──▶ Prüfjob "upload": ZIP-Einträge validieren, nur region/entities/poi mit kanonischen Namen
   entpacken (optional ein Top-Level-Ordner), Größen-, Eintrags- und Plattenlimits ─▶ Audit upload.ready
Der Upload wird beim Neustart gelöscht und ist festgehalten (gepinnt), solange ein Plan ihn als Quelle nutzt.
```

**Schreiboperation (Stand Phase 9: Löschen, Ändern, Defragmentieren, Swap, Import, Chunk bearbeiten)**
```
Browser ──POST /api/ops/plan {type:"delete"|"change"|"defragment"|"swap"|"import"|"edit-chunk", dimension, selection | filterResultId, …}──▶ Auth + CSRF
   (edit-chunk nimmt statt der Selektion `cx`, `cz`, `hashes` und die Teile; siehe „Chunk-/NBT-Editor“)
   ──▶ Lesejob "plan-<typ>" (schreibt nichts); Import: Quelle = andere Dimension (sourceDimension) oder Upload (sourceUpload),
       dieselbe Dimension wird abgelehnt
   WritePlan: je Region exakte Wirkung (Chunks in region/entities/poi, Dateien gelöscht oder neu geschrieben, Problemregionen,
   Warnungen, z. B. übersprungene Chunks neuer als DataVersion 5023) als generische Einheiten (RegionWrite)
   ──▶ PlanStore (Speicher, an Account + Session gebunden, 10 min, einmal verwendbar) ──▶ planId im Jobergebnis
Browser zeigt Zusammenfassung + Backup-Pflichtbestätigung
Browser ──POST /api/ops/execute {planId, backupConfirmed, Passwort, TOTP}──▶ frische Passwort-/TOTP-Prüfung im selben Request
   ──▶ Schreibjob <typ> (Schreibjobs laufen strikt nacheinander auf eigenem Thread)
Job: OP-Status und Abbruch prüfen ─▶ Wartung betreten (Marker, Kick, Join-Sperre, saveAllChunks ohne Flush)
   ─▶ Entladen abwarten (sonst Abbruch mit Ursachen) ─▶ synchronize ─▶ Autosave aus, Caches/Handles räumen, Stolperdraht
   ─▶ Fingerabdruck prüfen (Zielregionen und Import-Quelldateien; Quelle ist die laufende Dimension: Lese-Gate)
   ─▶ Durchgang 1 Neuplanung geänderter Regionen (Vergleich der bestätigten Chunkzahl), Durchgang 2 je Regionskoordinate eine
       Transaktion (core.txn); Swap: eine Transaktion über beide Regionen
   ─▶ Wartung verlassen (finally) ─▶ Audit (ops.result) ─▶ Ergebnis in mcaseserver/jobs/<id>.json
```

**Vormerken für den nächsten Serverstart (Variante C, ab Phase 9)**
```
Browser ──POST /api/ops/execute {planId, backupConfirmed, password, totp, mode:"restart"}──▶ Auth + CSRF ──▶ Modusprüfung (restart_not_supported / too_many_scheduled)
   ──▶ Vorprüfung (vormerkbar, max. 8; Plan bleibt bei Ablehnung gültig) ──▶ frische Passwort-/TOTP-Prüfung ──▶ Plan verbraucht ──▶ mcaseserver/state/pending/<id>.json (nur zugelassene Felder + bestätigte Chunkzahlen + credentialVersion)
   ──▶ Audit ops.scheduled; die Welt wird nicht berührt, niemand wird gekickt
Serverstart: Recovery ──▶ runScheduledWrites (vor dem Laden der Welt): Operator-Prüfung ─▶ strenge Dimension ─▶ Neuplanung ─▶ gleiche Chunkzahl? ─▶ .running
   ─▶ Transaktionen wie im Panel ─▶ Ergebnis als Auftrag „Neustart“ + Audit ops.scheduled.result
```

**Login und Step-up**
```
Ingame/Konsole: /mcaseserver setup ──▶ Setup-Token (Hash gespeichert) ──▶ Link mit #Fragment nur an den Spieler
Browser: Fragment ──POST /api/auth/setup──▶ Passwort (Argon2id) [+ TOTP] ──▶ accounts.json (atomar)
Browser ──POST /api/auth/login {Name, Passwort, TOTP}──▶ Rate-Limit ──▶ OP-Snapshot ──▶ Argon2id/Dummy ──▶ neue Session
Jeder Request: Host-/Origin-Prüfung ──▶ Session ──▶ OP-Snapshot ──▶ Route
```

## 5. Bedrohungsmodell (Kurzfassung)

Vollständig in [`security.md`](security.md). Wichtigste Punkte:
1. Angreifer aus dem Internet: Default-Bindung `127.0.0.1`, HTTPS-Pflicht für Login, Rate-Limits, keine Enumeration,
   zentraler Default-Deny-Filter.
2. Gestohlene/übernommene Session: kurze Lebensdauer, Bindung an aktuellen OP-Status, Step-up mit Passwort für jede
   Schreiboperation.
3. Browserseitige Angriffe (CSRF, DNS-Rebinding, XSS): `SameSite=Strict` + Token + Origin-/Host-Prüfung, strikte CSP,
   eigene (Sub-)Domain.
4. Bösartige oder beschädigte Dateien: gehärtete Parser mit Limits, keine Pfade in der API, keine Skriptausführung.
5. Datenverlust durch Fehlbedienung oder Absturz: Bestätigung mit Zusammenfassung, Backup-Hinweis, Wartungsmodus,
   Journal, Recovery, Audit-Log.

## 6. Threading-Modell

| Thread/Pool | Aufgabe | Größe (Standard) | Darf blockieren? |
|---|---|---|---|
| Server-Thread (Minecraft) | Nur kurze Aufgaben via `server.execute`: Snapshot, Kick, Speichern anstoßen, Ticket-Prüfung | – | Nein, wir warten dort nie auf das Panel |
| Netty Boss | Accept | 1 | Nein |
| Netty Worker | Nicht blockierende IO, Parsing, Limits | 2 | Nein |
| `mcase-api` | Blockierende Handler (Argon2, Datei-IO kleiner Anfragen) | virtuelle Threads, per Semaphore auf 32 begrenzt | Ja |
| `mcase-tiles` | Kachel-Rendering | `limits.tileThreads` = max(1, Kerne/4), niedrige Priorität, begrenzte Queue | Ja |
| `mcase-jobs` | Lese- und Schreibjobs | `limits.maxConcurrentJobs` (1 schreibend, 2 lesend) | Ja |

Regeln:
- Wartet ein Panel-Thread auf den Server-Thread, dann immer mit Timeout (`CompletableFuture#get(timeout)`), nie unbegrenzt.
- Rendering und Lesejobs pausieren, wenn die Server-MSPT über `limits.pauseAboveMspt` (Standard 45 ms) liegt. Für Kartenbilder gilt das nur für kurze Spitzen: Liegt die Last schon 10 Sekunden lang darüber, wird ohne weitere Pause gerendert (sonst lief bei dauerhaft ausgelasteten Servern jede Kachel in den Timeout und die Karte blieb leer). Übersichtsbilder lesen nur Header und pausieren nie. Render-Fehler werden geloggt (höchstens eine Meldung pro 30 s) und mit `500 render_failed` beantwortet; die Statuszeile der Karte zeigt dann einen Hinweis.
- Speicherbudget: `limits.maxHeapFraction` (Standard 0,25 des maximalen Heaps) für Caches und Job-Puffer. Bei Überschreitung
  werden neue Jobs abgelehnt und Caches geleert.

## 7. Lesepfad (Karte, Statistik, Filter-Vorschau, Export)

Problem: Der Server schreibt Region-Dateien **in-place** und hält sie offen. Ein paralleler Leser kann einen Chunk im
Moment des Schreibens sehen.

Lösung in drei Stufen:

1. **Kacheln und Vorschau (live, tolerant):** Lesen ohne Flush. Jeder Chunk wird vollständig validiert (Header-Offset,
   Längenfeld, Kompressionstyp, vollständige Dekompression, vollständiges NBT-Parsing). Schlägt das fehl, wird bis zu
   dreimal mit Wartezeit erneut gelesen; danach gilt der Chunk als „vorübergehend unlesbar“ und wird in der Karte markiert,
   aber **nicht** als beschädigt gemeldet. Erst wenn der Fehler auch nach einem Flush besteht, ist er „beschädigt“.
   Kacheln dürfen leicht veraltet sein; Cache-Schlüssel ist Größe und Änderungszeit der Region-Datei.
2. **Filterläufe, Statistiken, Export (konsistent pro Chunk):** Vor dem Start einmalig auf dem Server-Thread speichern
   **ohne** Flush (`saveAllChunks` mit `flush = false`; ein Flush auf dem Server-Thread blockiert den Tick wie
   `save-all flush`). Danach vom **Job-Thread** aus `synchronize(true)` der drei Speicher abwarten, mit Timeout. Erst dann
   wie Stufe 1 lesen. Kein Flush pro Kachel (sonst Tick-Lag). Im 26.3-Quellcode bestätigt:
   `saveAllChunks(silent, flush, force)`; mit `flush = false` werden alle ungespeicherten Chunks an den IO-Worker übergeben
   (`ChunkMap#saveChunkIfNeeded`, Zeitsperre vorher geleert), Entities per `autoSave`, `level.dat` synchron (klein).
   Mit `flush = true` wartet der Server-Thread per `managedBlock`/`join` auf alle Schreibvorgänge.

**Abweichung von der Vorgabe** („vorher flushen“): Kacheln werden ohne vorherigen Flush gelesen, weil ein Flush pro
Kachelanfrage den Spielbetrieb spürbar belasten würde. Konsistenz pro Chunk sichert die Validierung aus Stufe 1;
Filterläufe und Exporte flushen vorher (Stufe 2). **Freigegeben am 26.10.2026.**
3. **Punktgenauer Export ganzer Regionen (optional):** Autosave kurz pausieren, flushen, betroffene Dateien in ein
   Temp-Verzeichnis kopieren, Autosave fortsetzen; Export aus der Kopie. Ob das Entladen von Chunks während der Pause
   Schreibzugriffe auslöst, wird geprüft **[PRÜFEN P6]** (der Wartungsmodus aus §8.2 wartet das Entladen ab, bevor er Autosave ausschaltet; für Export noch nicht bewertet); falls ja, wird stattdessen aus einer Kopie im Wartungsmodus exportiert.
   Bekannt aus Phase 1: Entladen speichert Chunks; `noSave` unterdrückt das Entladen ganz (`ChunkMap#tick`).

**Stand Phase 9 (unverändert seit Phase 8):** Stufe 2 ist umgesetzt. Filterläufe (`FilterApi`), ZIP-Exporte und Bild-Exporte (`ExportApi`) rufen zu
Beginn des Jobs `ServerBridge.flushForRead(dimension)` auf (`MaintenanceController.flushForRead`): Auf dem Server-Thread wird das Level
mit `ServerLevel#save(null, false, false)` gespeichert (ohne Flush), danach warten Chunk-, POI- und Entity-Speicher per
`synchronize(false)` mit Timeout 120 s auf dem Job-Thread. Der Aufruf tut **nichts**, solange der Operator das Speichern mit `/save-off`
ausgeschaltet hat (z. B. für ein Backup) oder eine Wartung läuft; dann gilt der Stand auf der Platte. Danach liest der Job wie Stufe 1
(validiert, tolerant, Lese-Gate). Weiterhin **ohne** Flush: Kacheln, Overlay-Kacheln und -Werte, Planungsjobs und Statistik (Stufe 1). Stufe 3 ist nicht umgesetzt. Ein
Chunk, der im Moment des Lesens vom Server geschrieben wird, kann daher bei Kacheln und Overlays als vorübergehend unlesbar gelten.

## 8. Schreibpfad

Gilt für Löschen, Import, Swap, Feldänderung, Chunk-/NBT-Editor und das Löschen beschädigter Chunks.

### 8.1 Varianten

| Variante | Beschreibung | Bewertung |
|---|---|---|
| **A: Globaler Wartungsmodus (Empfehlung v1)** | Für die Dauer der Operation: **alle** Spieler gekickt, Joins gesperrt, betroffene Regionen entladen und für Server-IO gesperrt, Speicher geflusht und Handles geschlossen. Server läuft weiter. | Einfachster sicherer Zustand, gut testbar. Spielbetrieb ist für Sekunden bis Minuten unterbrochen. |
| B: Regionale Sperren | Nur Spieler in/nahe den Regionen werden gekickt; Bewegung/Teleport in gesperrte Regionen verhindert. | Komfortabler, aber deutlich mehr Eingriffe (Bewegung, Teleport, Portale, Pearls, Ticket-Propagation). Erst nach stabiler Variante A (Phase 9 oder später). |
| C: Anwenden beim nächsten Start | Operation wird geplant, bestätigt und als Vormerkung (`mcaseserver/state/pending/`) gespeichert; Ausführung beim nächsten Serverstart vor dem Laden der Welt (umgesetzt in Phase 9, §8.6). | Maximal sicher, aber benötigt einen Neustart, den viele Hoster nicht automatisch ausführen. Als **Rückfalloption** für sehr große Operationen und für den Fall, dass Variante A ihren sicheren Zustand nicht herstellen kann. |

**Entscheidung (26.10.2026): A als Standard in v1, C als Option**, B später. Stand Phase 9: A und C sind umgesetzt (C in §8.6); B nicht.

### 8.2 Ablauf Variante A

Stand Phase 5: umgesetzt für **Löschen** (`DeleteOperation` im Core, `DeletePlan`/`DeleteWrite` im Web-Modul,
`MaintenanceController` und `RegionLocks` in der Fabric-Schicht). Stand Phase 6: derselbe Ablauf gilt für **Ändern,
Defragmentieren, Swap und Import**; Stand Phase 7 auch für den **Chunk-Editor** (Plantyp `edit-chunk`). Dafür gibt es neben `DeletePlan`/`DeleteWrite` den generischen `WritePlan` mit
`RegionWrite`-Einheiten (eine Einheit = eine atomare Transaktion über die Dateien einer oder mehrerer Regionskoordinaten, z. B. beide Regionen beim Swap);
`PlanStore` verwaltet beide Plan-Arten. Die Beschreibung unten nennt `delete` als Beispiel. Jeder Schritt hat einen definierten Rückweg. Ein
`try/finally` stellt den Normalzustand in jedem Fehlerfall wieder her. Die Marker-Datei
`mcaseserver/state/maintenance.json` hält fest, dass eine Wartung läuft; sie wird beim Verlassen gelöscht.

**Planen (ohne Sperre, Lesejob)**

1. `POST /api/ops/plan` mit `{type: "delete", dimension, selection}`. Die Selektion ist ein Base64-kodiertes Binärformat
   (`SelectionCodec`, Version 1), kein CSV. Der Server startet einen Lesejob `plan-delete`. Dieser berechnet die exakte
   Wirkung, ohne zu schreiben (`DeletePlan`): je Region die zu löschenden Chunks in der Region-, Entities- und
   POI-Datei, welche Dateien ganz gelöscht und welche neu geschrieben werden. Regionen mit Problemen werden **übersprungen
   und aufgelistet**, etwa bei einem beschädigten Chunk, der behalten werden müsste, oder bei benutzerdefinierter
   Kompression (Typ 127). Es wird nichts still verworfen oder repariert.
2. Der Plan liegt im Speicher (`PlanStore`): gebunden an Account und Session, 10 Minuten gültig, **einmal verwendbar**,
   höchstens 2 Pläne pro Account und 8 insgesamt (ein Plan einer großen Selektion kann mehrere zehn MB belegen). `GET /api/ops/status` liefert `writesEnabled`, `blockedReason` und
   `planTtlSeconds`.

**Bestätigen und Ausführen**

3. `POST /api/ops/execute` mit `{planId, backupConfirmed: true, password, totp}`. Backup-Bestätigung und eine **frische**
   Passwort- (und TOTP-)Prüfung im selben Request sind Pflicht; ein früherer Step-up zählt nicht. Die Prüfung ist wie der
   Login ratenbegrenzt (security.md §5.8). Danach startet ein Schreibjob `delete`. Schreibjobs laufen strikt nacheinander
   auf einem eigenen Thread.
4. Vor der Wartung prüft der Job, dass der Operator noch OP mit dem Mindestlevel ist und dass der Job nicht abgebrochen
   wurde. Ein abgebrochener Job kickt niemanden.

**Wartung betreten und verlassen (`MaintenanceController`)**

Reihenfolge ist entscheidend: Erst wird **alles gespeichert**, dann erst wird Speichern unterdrückt. Sonst gingen die
letzten Änderungen der Spieler vor dem Kick verloren.

5. Marker schreiben, alle Spieler kicken, Joins sperren (Mixin am Login und Join-Event; Meldung „Wartung:
   Weltbearbeitung läuft“). Spielerdaten speichert dabei Vanilla.
6. `saveAllChunks` **ohne** Flush anstoßen (siehe §7). Danach auf das Entladen der betroffenen Regionen warten
   (Server tickt weiter, kein Blockieren). Geprüft werden: geladene und sichtbare Chunks, anstehende Entladungen, aktive
   Chunk-Schreibvorgänge, Entity-Ladestatus und -Entladungen sowie ungespeicherte POI-Daten. Timeout:
   `write.unloadTimeoutSeconds` (Standard 60). Halten Tickets (`forceload`, Portale usw.) Chunks fest oder läuft das
   Entladen nicht rechtzeitig durch, **bricht v1 ab**, nennt die Ursachen und hat nichts verändert. Temporäres Aussetzen
   solcher Tickets ist nicht vorgesehen, weil persistente Tickets nicht verloren gehen dürfen.
7. Chunk-, Entity- und POI-Speicher des Levels synchronisieren (`synchronize`, mit Timeout). Ab jetzt liegt alles auf der
   Platte.
8. **Erst jetzt** Autosave ausschalten (`setAutoSave(false)`, vorheriger Wert gemerkt), POI-Sektionen und den
   Chunk-Typ-Cache der betroffenen Regionen verwerfen und den **Stolperdraht** (`RegionLocks`) scharf schalten. Danach
   werden gecachte Region-Datei-Handles und der Negativ-Cache jedes `IOWorker`s **auf dessen eigenem Executor**
   freigegeben (damit kein paralleler Zugriff besteht), ebenso der Blending-Cache. Hat der Server in dieser
   Vorbereitung eine gesperrte Region berührt, bricht die Wartung ab. Hinweis: `setAutoSave(false)` setzt in 26.3
   `ServerLevel#noSave`, und bei `noSave` überspringt `ChunkMap#tick` das Entladen komplett
   (`if (!this.level.noSave()) processUnloads(...)`). Deshalb wird Autosave **erst nach** Entladen und Synchronisieren
   ausgeschaltet. Beim Verlassen wird der vorherige Wert wiederhergestellt und geprüft; schlägt das fehl, endet der Job
   mit Fehler, Schreiben wird gesperrt und das Panel fordert `/save-on` bzw. einen Neustart. Beim Server-Stopp setzt
   `MinecraftServer#stopServer` `noSave` ohnehin zurück.
9. **Stolperdraht statt Sperre:** Ein Zugriff des Servers auf eine gesperrte Region **vor** dem Commit einer Transaktion
   (§8.3) bricht diese ab, bevor ein Ziel angefasst wurde; der Server läuft auf den unveränderten Originaldaten
   weiter. Nur während der kurzen Commit-Phase wird ein Zugriff kurz angehalten. Begründung: Ein dauerhaft blockierter
   IO-Worker kann über `managedBlock` den Tick-Thread hängen lassen; der Watchdog (`max-tick-time`) würde den Server
   dann mitten in der Transaktion beenden. Da Spieler gekickt und Regionen entladen sind, sollte der Stolperdraht nie
   auslösen. Ein Lesefehler wird nie an Vanilla weitergereicht: `ChunkMap#handleChunkLoadFailure` würde bei
   `IOException`/`NbtException` einen **leeren `ProtoChunk`** liefern, der Chunk würde neu generiert und später über die
   echten Daten gespeichert (im 26.3-Quellcode bestätigt).
10. **Schreiben** (`DeleteWrite`, Job-Thread):
    - **Durchgang 1:** Jede Region, deren Dateien sich seit der Planung geändert haben (Fingerabdruck aus Größe und
      Änderungszeit), wird neu geplant. Weicht die Zahl der zu löschenden Chunks der Region-Datei ab oder taucht ein
      Problem auf, endet der Job mit `changed_since_plan`, **bevor etwas geschrieben wurde**; der Plan muss neu erstellt
      werden. Entity- und POI-Zahlen dürfen abweichen (die Wartungs-Speicherung kann sie ändern), diese Dateien werden nur
      an den bestätigten Chunk-Positionen angefasst.
    - **Durchgang 2:** Pro Regionskoordinate **eine atomare Transaktion** über Region-, Entities-, POI-Datei und `.mcc`
      zusammen (§8.3). Die Zahlen werden unmittelbar vor jeder Transaktion erneut verglichen. Ein Abbruch durch den
      Admin wirkt zwischen den Regionen, nie innerhalb einer Transaktion.
11. **Wartung verlassen** (immer, im `finally`, auch bei Fehlern): Stolperdraht lösen, Autosave wiederherstellen, Joins
    wieder erlauben, Marker löschen. Danach Audit-Eintrag und Ergebnis im Panel.

**Besonderheiten der Phase-6-Operationen (`WritePlan`/`RegionWrite`):**
- Der Fingerabdruck der Planung umfasst bei einem Import auch die **Quelldateien**. Ist die Quelle eine andere Dimension
  des laufenden Servers, liest der Job sie über das Lese-Gate der Quell-Dimension.
- Die erneute Prüfung vor jeder Einheit vergleicht die **bestätigte Chunkzahl**. Bei einer laufenden Quell-Dimension kann
  sich der Inhalt eines Chunks bei gleicher Zahl ändern; das ist gewollt: Der Operator bestätigt die Anzahl der Chunks,
  nicht deren Inhalt.
- Chunks mit DataVersion über 5023 werden bei Ändern, Import und Swap nie geschrieben, sondern übersprungen und als Warnung im Plan
  und im Ergebnis genannt (auch bei reinen Kopien).
- Import: Quelle ist eine andere Dimension oder ein Upload (§4, `sourceUpload`); dieselbe Dimension als Quelle wird
  abgelehnt. Ein Upload bleibt festgehalten (gepinnt), solange ein Plan ihn nutzt. Eine Auswahl der Quell-Chunks
  (`sourceSelection`) gibt es nur in der API, nicht in der Oberfläche.
- Fixiert in Phase 6: Request-Ereignisse erreichen jetzt `BodyLimit`; der Slot für große Bodies wird nach jeder Anfrage
  freigegeben (vorher konnten Slots hängen bleiben).
- Chunk-Editor (Plantyp `edit-chunk`, Phase 7): genau ein Chunk, also eine Einheit (`RegionWrite`) einer Regionskoordinate. Die Planung
  prüft die vom Editor mitgeschickten **Teil-Hashes** (Region, Entities, POI) gegen die aktuellen Dateien; bei Abweichung bricht sie mit dem
  Problem „Chunk wurde seit dem Laden geändert“ ab. Das ist die Konfliktprüfung gegenüber Schreibvorgängen des Servers. Zusätzlich vergleicht der
  Schreibjob wie bei den anderen Typen vor der Transaktion die bestätigte Chunkzahl. Der neue Inhalt wird vor dem Plan validiert (siehe
  §3.1, Chunk-/NBT-Editor). Audit: `ops.plan` und `ops.execute` mit `operation = edit-chunk`, `chunk` und `parts` (z. B. `region:replace`).
  Anders als im Original (Zlib, Zeitstempel 0) bleiben Kompression und Zeitstempel des Slots erhalten.

**Ergebnisse eines Schreibjobs:** `completed`, `changed_since_plan`, `cancelled`, `aborted` (Stolperdraht oder Abbruch
vor dem Commit, `worldUnchanged`), `failed` (eine Transaktion konnte nicht abgeschlossen werden; Schreiben ist danach bis
zum Neustart gesperrt, §8.5) und `not_started`. Teilergebnisse nennen `regionsDone` von `regionsPlanned`.

**Eigene Leser des Panels:** Während einer Schreiboperation hält `WriteGate` die Panel-Leser aus der Dimension fern:
Kacheln antworten mit `503` (ausgelastet), Statistik- und Planungsjobs pausieren.

**Herunterfahren während einer Schreiboperation:** Aufrufe an den Server schlagen sofort fehl, die laufende
Regionstransaktion wird zu Ende geführt, der Job endet zwischen den Regionen. `PanelWeb` wartet dafür bis zu 90 Sekunden.
Minecrafts `stopServer` schaltet das Speichern wieder ein.

**Oberfläche (`frontend/src/delete-flow.ts`):** Schaltfläche „Ausgewählte Chunks löschen“, Planungsfortschritt mit
Abbrechen, Bestätigungsdialog mit Zusammenfassung, Folgen (Spieler gekickt, Wartung), Pflicht-Checkbox für das Backup,
Passwortfeld (bei TOTP zusätzlich Code) und Ablauf-Countdown des Plans, danach Schreibfortschritt und Ergebnis (nutzt
`worldUnchanged` und `regionsDone`). Kacheln werden neu geladen; die Selektion wird nur bei `completed` geleert. Sind
Schreibvorgänge gesperrt, zeigt das Panel einen Hinweisbalken.

Pflicht-GameTest (P5): Block setzen, Spieler kicken, Operation an anderer Stelle ausführen, danach prüfen, dass der Block
gespeichert ist. Stand: noch offen, die End-to-End-Tests laufen.

### 8.3 Atomare Transaktion mit Journal

Mehrere Dateien (`.mca` + `.mcc` + entities + poi) lassen sich nicht gemeinsam atomar ersetzen. Daher ein
Write-Ahead-Journal (`core/txn`, `Transaction`, `Manifest`, `FileOps`):

- Das Manifest liegt unter `<Welt>/mcaseserver-journal/<txId>.json` (nicht im Datenverzeichnis `mcaseserver/`).
- Temp-Dateien (`<ziel>.mcase-tmp-<tx>`) und Undo-Dateien (`<ziel>.mcase-undo-<tx>`) liegen **im selben Ordner wie das
  Ziel**. Damit sind alle Moves atomare Umbenennungen auf demselben Dateisystem.

Ablauf:

1. Manifest `PREPARED` (Zieldateien, SHA-256 von Original und neuem Inhalt je Datei) atomar schreiben (Temp, `fsync`, Move).
2. Neue Inhalte als Temp-Dateien schreiben, jeweils `fsync`. Unveränderte (behaltene) Chunks werden als **rohe
   komprimierte Bytes** übernommen, nicht neu kodiert.
3. **Verifizieren:** jede Temp-Datei neu einlesen (Hash, Parsen bzw. Byte-Vergleich mit dem erwarteten Inhalt). Behaltene
   Chunks müssen Byte für Byte mit dem Original übereinstimmen.
4. `beforeCommit`-Hook (Stolperdraht-Prüfung), danach erneut prüfen, dass **jedes Ziel noch den Hash aus Schritt 1** hat.
5. Manifest `COMMITTING` (`fsync`). **Ab hier wird nach einem Absturz vorwärts vervollständigt** bzw. nach den Regeln aus
   §8.4 entschieden, davor zurückgerollt.
6. Je Datei: Original per atomarem Move zur Undo-Datei, Temp-Datei per atomarem Move auf den Zielnamen. Zu löschende
   Dateien (ganze Region, `.mcc`) werden nur zur Undo-Datei verschoben.
7. Ziele verifizieren, Manifest `COMMITTED`.
8. Undo-Dateien und Manifest löschen.

**Abbruch vor dem Commit:** Zuerst wird das Manifest auf `PREPARED` zurückgesetzt (oder gelöscht), und erst danach werden
die Temp-Dateien gelöscht. So kann Recovery nie ein Manifest `COMMITTING` mit fehlenden Temp-Dateien sehen.

Verzeichnis-`fsync` (POSIX) ist unter Windows nicht möglich; dort sorgt NTFS-Journaling für Metadatenkonsistenz
(dokumentiert).

Die Undo-Dateien sind **kein Backup** im Sinne der Anforderung: Sie existieren nur während der Transaktion und werden nach
Erfolg gelöscht.

Windows: Ein offener Handle verhindert Move/Replace. Deshalb gibt die Wartung die Handles vorher frei (§8.2, Schritt 8).

### 8.4 Recovery beim Start

Recovery läuft bei `SERVER_STARTING`, **bevor die Welten geladen werden** (`Recovery` in `core/txn`, aufgerufen aus
`McaseServerMod`). Das Manifest wird zuerst geprüft: Die `txId` muss dem Muster entsprechen und dem Dateinamen gleichen.
Entscheidung je Transaktion:

| Zustand | Aktion | Ergebnis (Audit) |
|---|---|---|
| `PREPARED` | Temp-Dateien löschen, Manifest entfernen. Die Welt ist unverändert. | `recovery.rolled_back` |
| `COMMITTING` | **Alles oder nichts:** Vorwärts nur, wenn jede Datei den neuen Zustand erreichen kann; sonst zurück, wenn jede Datei den alten Zustand erreichen kann; sonst `UNRESOLVED`. | `recovery.rolled_forward`, `recovery.rolled_back` oder `recovery.unresolved` |
| `COMMITTED` | Aufräumen (Undo-Dateien, Manifest). | `recovery.cleaned_up` |

Bei `UNRESOLVED` wird **nichts verschoben**; Undo- und Temp-Dateien bleiben für eine manuelle Reparatur erhalten. Der
Serverstart wird nicht blockiert, aber **Panel-Schreiboperationen bleiben bis zum Neustart gesperrt**: Banner im Panel
(`GET /api/ops/status` mit `writesEnabled: false` und `blockedReason`), Log-Eintrag auf Stufe ERROR und Audit-Ereignis
`recovery.*`.

Der Wartungsmarker wird beim Start protokolliert (WARN) und gelöscht. Join-Sperre, Autosave-Pause und Stolperdraht sind nur
im Speicher und nach einem Neustart automatisch weg. Ein nicht lesbares Manifest zählt als `UNRESOLVED`.

Offener Punkt: Die Recovery arbeitet ausschließlich über Manifeste. Temp-Dateien (`*.mcase-tmp-*`), die nach einem Abbruch
ohne Manifest übrig bleiben (Absturz genau zwischen dem Löschen des Manifests und dem der Temp-Dateien), werden nicht
aufgeräumt. Sie sind für die Welt harmlos. Das Aufräumen ist im Release-Kandidaten weiterhin offen.

### 8.5 Grundregeln

- Keine automatischen Backups. Vor jeder schreibenden Operation Backup-Empfehlung mit Pflichtbestätigung (UI und
  `backupConfirmed` im Request) und Hinweis in der Doku.
- Nur ein schreibender Job gleichzeitig.
- Abbruch durch den Admin: möglich bis zum Beginn der nächsten Regionstransaktion; eine laufende Transaktion wird zu
  Ende geführt (`cancelled` mit `regionsDone` von `regionsPlanned`).
- Beschädigte Dateien werden nie still repariert. Regionen mit Problemen werden im Plan übersprungen und aufgelistet;
  eine eigene Spezialoperation „beschädigte Chunks löschen“ gibt es nicht. Seit Phase 9 wählt der Filterlauf „Beschädigte Chunks auswählen“
  (`corrupt: true`) die unlesbaren Chunks aus; gelöscht wird anschließend über die normale Löschoperation.
- Nach einer fehlgeschlagenen Transaktion (`failed`) oder ungelöster Recovery sind Panel-Schreiboperationen bis zum
  Neustart gesperrt.
- Chunks mit DataVersion über der höchsten unterstützten Version werden nie neu kodiert oder verändert. Löschen ist
  versionsunabhängig: Behaltene Chunks werden als rohe komprimierte Bytes übernommen. Seit Phase 6 gilt für alle Operationen, die Chunk-Inhalte schreiben (Ändern, Import, Swap): Chunks mit
  DataVersion über 5023 werden übersprungen und im Plan und im Ergebnis als Warnung genannt.
- Offener Punkt (bleibt im Release-Kandidaten offen): Der Plan prüft den freien Speicherplatz noch nicht (geplant: mindestens das Doppelte der
  betroffenen Dateien).
- Unterstützte Schreib-Versionen: Löschen, Swap und Import sind versionsunabhängig auf Chunk-Ebene (Import nur bei
  gleicher DataVersion-Familie, wie MCA Selector). Feldänderungen nur, wenn ein Versionshandler existiert. Der Chunk-Editor
  schreibt Region-Teile nur mit DataVersion 2834 bis 5023, Entities und POI nur bis 5023.
- Variante C (Anwenden beim nächsten Start) ist seit Phase 9 umgesetzt, siehe §8.6.
- Nur zum Testen: `-Dmcaseserver.test.haltAt=<Schritt>` beendet die JVM hart (`Runtime.halt`) an einem Transaktionsschritt
  (`prepared`, `tmp-written`, `committing`, `moved-original-<n>`, `moved-new-<n>`, `verified`, `committed`), um Abstürze
  für die Recovery-Tests zu simulieren. `-Dmcaseserver.test.sleepAt=<Schritt>:<ms>` hält an einem Schritt (zusätzlich
  `maintenance-entered`) für die angegebene Zeit an, um Abläufe wie „Server-Stopp während der Wartung“ reproduzierbar zu
  machen. **Beide nie in Produktion setzen.**
- Per `/forceload` dauerhaft geladene Chunks in den betroffenen Regionen werden **vor** dem Kick geprüft; die Operation
  wird dann sofort abgelehnt (kein Kick, kein Warten auf den Entlade-Timeout).

### 8.6 Variante C: Anwenden beim nächsten Serverstart (Phase 9)

Die Oberfläche fragt beim Ausführen „Wann ausführen?“. Wählt der Operator „Beim nächsten Serverstart“, ruft sie `POST /api/ops/execute` mit
`"mode": "restart"` auf. Dasselbe Plan-, Backup- und Passwort-Verfahren wie in §8.2 gilt (frisches Passwort und TOTP im selben Request); ein Kick und
der Wartungsmodus entfallen, weil die Welt nicht berührt wird.

**Vormerken (`OpsApi`, `ScheduledWrites`).** Die Modusprüfung passiert vor Passwort und vor dem Verbrauch des Plans: ohne Ablageordner oder ohne gemerkten
Antrag `400 restart_not_supported` (so auch bei einem Import aus einem Upload), ab 8 Vormerkungen `409 too_many_scheduled`. Beim Planen merkt sich der Server
den Antrag (höchstens 32 gemerkte Anträge im Speicher, älteste fallen heraus); gespeichert wird nur eine feste Liste von Feldern je Operation (`REPLAY_FIELDS`),
ein Filterergebnis wird durch die zugehörige Selektion ersetzt. Die Vormerkung liegt als `mcaseserver/state/pending/<id>.json` (`<id>` = 24 Hex-Zeichen) mit
Operation, Dimension, Beschreibung, Konto, Kontoname, Versionsstand der Zugangsdaten (`credentialVersion`), bestätigter Chunkzahl je Einheit und dem Antrag.
Audit `ops.scheduled`. `GET /api/ops/scheduled` listet, `POST /api/ops/scheduled/cancel` streicht (Audit `ops.scheduled.cancel`); beide stehen jedem Operator offen.

**Ausführen (`McaseServerMod.runScheduledWrites`, `ScheduledWrites.runAll`).** Im Ereignis `SERVER_STARTING`, **nach** der Recovery (§8.4) und **vor** dem Laden
einer Welt. Voraussetzungen: keine ungelöste Recovery, gültige und aktivierte Konfiguration (sonst bleiben die Vormerkungen liegen), lesbare `accounts.json`. Je
Vormerkung, nacheinander:

1. Operator-Prüfung gegen `ops.json` (Mindeststufe) und `accounts.json` (Passwort vorhanden, `credentialVersion` unverändert); sonst `not_authorized`.
2. Dimensionsbezeichner streng (`namespace:pfad` mit einfachen Segmenten); der Ordner muss innerhalb von `dimensions/` der Welt liegen und existieren.
3. Neuplanung mit `WritePreparer` und `WritePlan.compute` genau wie im Panel; die Chunkzahl je Einheit muss der bestätigten entsprechen, sonst
   `changed_since_plan`.
4. Die Datei wird in `<id>.running` umbenannt, dann laufen die Transaktionen (`RegionWrite`, Operations-ID `start-` plus die ersten 12 Zeichen der Kennung) mit demselben Journal wie im Panel,
   ohne Wartungsmodus. Danach wird die Datei gelöscht.

Fehlgeschlagene oder abgelehnte Vormerkungen werden zu `<id>.failed` und bleiben liegen. Findet der Start noch ein `.running`, meldet er `interrupted` und führt
nichts ein zweites Mal aus; was mit den Dateien geschah, hat die Recovery entschieden. Das Ergebnis erscheint als fertiger Auftrag („Neustart“) in
`mcaseserver/jobs/`, im Audit-Log (`ops.scheduled.result`) und im Server-Log. Uploads werden nicht unterstützt, weil sie keinen Neustart überleben.
Skripte in Feldänderungen werden beim Start nur mit aktivem `features.unsafeScripts` kompiliert.

Am echten 26.3-Server geprüft: Die Vormerkung wurde beim Start angewendet; nach einem Deop des Operators wurde sie nicht angewendet.

## 9. Karte und Kacheln

### 9.1 Rendering

- Port des MCA-Selector-Renderers: pro Region ein 512×512-Bild (1 Pixel je Block), Schattierung und Wasserschattierung wie
  im Original, weitere Modi (Höhe, Höhlen, Ebene) laut Inventar. Gerendert werden Chunks ab **DataVersion 100** (seit Phase 8,
  Legacy-Renderer für 1.9 bis 1.17 neben den Renderern ab 2834); ältere Chunks sind eine graue Fläche.
- **Overlay-Kacheln** (`GET /api/overlay`) sind gleich groß wie die Kacheln der Karte (ein Quadrat je Chunk) und werden über dieselbe Kachel-Pipeline
  (Render-Pool, MSPT-Pause, Lese-Gate) erzeugt.
- Zoomstufen wie MCA Selector (Region-Bilder herunterskaliert); bei weitem Herauszoomen werden mehrere Regionen zu einer
  Kachel zusammengefasst.
- Render-Pool niedriger Priorität, begrenzte Queue; Anfragen für nicht mehr sichtbare Kacheln werden verworfen.

### 9.2 Cache

- RAM: LRU nach Bytes (`limits.tileCacheMemoryMb`, Standard 128).
- Platte: **nicht umgesetzt** (vorgesehen war `mcaseserver/cache/...`); der Schlüssel `limits.tileCacheDiskMb` wird gelesen, hat aber keine Wirkung. Der Cache liegt
  nur im Arbeitsspeicher.
  Der Schlüssel enthält Größe und Änderungszeit (ns) der Quelldatei, die Render-Einstellungen und eine Renderer-Version
  (`r2` seit Phase 8). Bei Overlay-Kacheln gehören die vollständige Overlay-Definition und Größe/Änderungszeit der Region-, Entities- und POI-Datei dazu.
- Übersicht weit herausgezoomt: `/api/overview` liefert 8×8 Regionen als ein 256×256-Bild (ein Pixel pro vorhandenem
  Chunk, nur aus den Region-Headern).
- HTTP: starkes `ETag` aus diesem Schlüssel, `Cache-Control: private, no-cache` (immer revalidieren). Fehlende Region =
  `204`.
- Invalidierung nach jeder schreibenden Operation für die betroffenen Regionen.

### 9.3 Farben

- Basis: Farbtabellen von MCA Selector (bis DataVersion 5009).
- Fallback für unbekannte Blöcke: `MapColor` aus der Block-Registry des Servers (Fabric-Schicht erzeugt beim Start eine
  Tabelle Block-ID zu Farbe und reicht sie als `ColorProvider` an den Core). Abweichungen gegenüber dem Original sind im
  Inventar vermerkt.

## 10. Jobs

- Jeder lange Vorgang (Filterlauf, Statistik, Planung, Export, Upload-Prüfung, jede schreibende Operation, Bild-Export) ist ein Job mit
  ID, Typ, Account, Zeitstempeln, Fortschritt (verarbeitete/gesamt Regionen), Zustand (`QUEUED`, `RUNNING`,
  `CANCELLING`, `SUCCEEDED`, `FAILED`, `CANCELLED`) und Ergebnisbericht. Ob die Welt bei einem Abbruch oder Fehler
  unverändert blieb, steht im Ergebnis des Schreibjobs (`worldUnchanged`, `regionsDone`, `regionsPlanned`), nicht in einem
  eigenen Zustand.
- Lesejobs (u. a. die Planungen `plan-delete`, `plan-change`, `plan-defragment`, `plan-swap`, `plan-import`, außerdem
  `plan-edit-chunk`, `filter`, `export`, `image` (Bild-Export) und `upload`) laufen parallel bis `limits.maxConcurrentJobs`. **Schreibjobs laufen strikt
  nacheinander** auf einem eigenen Thread (§8.5).
- Fortschritt per Polling von `GET /api/jobs` (alle 2 s während Jobs laufen, sonst seltener, pausiert bei verstecktem
  Tab). Entscheidung in Phase 4: kein SSE, weil das weniger offene Verbindungen, keine Proxy-Pufferprobleme und
  weniger Angriffsfläche bedeutet. Polling-Routen verlängern den Session-Idle-Timer **nicht** (passive Routen).
- Jobs laufen unabhängig vom Browser weiter. Ergebnisberichte bleiben für `jobs.retentionDays` (Standard 14) abrufbar.
  **Lesejobs liegen nur im Speicher** (bis zum Neustart). **Schreibjobs werden persistiert** in
  `mcaseserver/jobs/<id>.json`: beim Start wird ein Datensatz mit Zustand `RUNNING` geschrieben, beim Ende das Ergebnis
  (atomarer Austausch). Nach einem Neustart oder Absturz erscheint ein noch als laufend gespeicherter Job als `FAILED` mit
  der Meldung „Unterbrochen …“; was mit den Dateien geschah, entscheidet die Recovery (§8.4) und steht im Audit-Log.
  Persistieren ist Best Effort: scheitert es, bleibt das Ergebnis im Speicher.
- **Exportdateien** (Stand Phase 8): ZIP-Archive in `mcaseserver/exports/<id>.zip`, Aufbewahrung
  `jobs.exportRetentionHours` (Standard 24), Größenlimit `limits.maxExportBytes` (Standard 8 GiB), Mindestplatz auf dem
  Datenträger wird vor jeder Region geprüft. Der Download wird per `Response.file` gestreamt; der HTTP-Server gibt der
  Übertragung ein **fortschrittsbasiertes** Zeitlimit statt eines festen Limits für die gesamte Antwort.
  Seit Phase 8 liegen dort auch **Bild-Exporte** als `<id>.png` (gleiche Aufbewahrung; `limits.maxExportBytes` begrenzt auch die PNG-Größe).
  Jede Exportdatei hat eine Begleitdatei `<id>.owner` mit der UUID des erzeugenden Accounts; der Download ist **an diesen Account gebunden**
  (andere Accounts erhalten `404`). Die `.owner`-Dateien werden mit der Exportdatei bereinigt.
- Lesejobs, die konsistente Daten brauchen (`filter`, `export`, `image`), speichern und synchronisieren die Dimension zu Beginn
  (`flushForRead`, §7). Seit Phase 9 läuft dieser Flush je Dimension höchstens alle 30 Sekunden.
- Kontingente (Phase 9): je Account höchstens 8 unfertige Aufträge (insgesamt 32 wartende; `429 too_many_jobs`); **Abbrechen kann nur der Besitzer**
  (`POST /api/jobs/cancel`), die Liste sehen alle Operatoren. Exporte: höchstens 8 je Account (ZIP und Bild, wartende und laufende zählen mit,
  `429 too_many_exports`); Uploads: höchstens 4 behaltene und 2 aktive je Account (`429 too_many_uploads`).
- Ergebnisse von Vormerkungen für den nächsten Start (§8.6) erscheinen als fertige Schreibaufträge mit dem Besitzer „Neustart“.
- **Filter-Ergebnisse** (`filterResultId`) liegen nur im Speicher: je Account höchstens 8, insgesamt 32, 30 Minuten.
- **Uploads** (`mcaseserver/uploads/`) überleben keinen Neustart (beim Start gelöscht) und werden nach
  `jobs.exportRetentionHours` verworfen, außer ein Plan hält sie fest.
- Laufende Jobs überleben keinen Serverneustart. Eine unterbrochene Transaktion schließt die Recovery beim nächsten Start
  ab oder rollt sie zurück (§8.4).

## 11. HTTP-API (Skizze)

Alle Antworten JSON, alle zustandsändernden Requests `POST` mit `X-CSRF-Token`. Öffentlich sind nur die mit (ö) markierten
Routen.

| Route | Zweck | Stand |
|---|---|---|
| `GET /`, `/login`, `/setup`, `GET /assets/*` (ö) | SPA und statische Dateien | P3 |
| `POST /api/auth/login` (ö) | Login (Name, Passwort, TOTP) | P3 |
| `POST /api/auth/setup` (ö) | Setup-Token einlösen, Passwort setzen | P3 |
| `POST /api/auth/token-login` (ö) | Einmal-Login-Token einlösen | P3 |
| `POST /api/auth/logout`, `POST /api/auth/step-up` | Logout, erneute Passwortbestätigung | P3 |
| `GET /api/me`, `POST /api/me/totp/begin`, `/confirm`, `POST /api/me/password` | Konto, TOTP, Passwort | P3 |
| `GET /api/world` | Dimensionen, DataVersion, Höhenbereich | P4 |
| `GET /api/regions?dim=` | Vorhandene Regionen (Koordinaten, Größe, Änderungszeit) | P4 |
| `GET /api/tile?dim&x&z&scale&height&mode&shade&water&altitude` | Region-Kachel (PNG, ETag, 204 = fehlt, 503 = ausgelastet) | P4 |
| `GET /api/overview?dim&gx&gz` | Übersicht 8×8 Regionen (PNG) | P4 |
| `POST /api/jobs`, `GET /api/jobs` (passiv), `POST /api/jobs/cancel` | Lesejobs (Statistik), Liste, Abbruch | P4 |
| `GET /api/chunk?dim&cx&cz` | Die drei Teile eines Chunks (`parts.region`, `entities`, `poi`) für den Editor: je `exists`, `hash`, `compression`, `external`, `timestamp`, `problem`, `nbt` (typisiertes JSON); `cx`/`cz` in `ChunkCoord.MIN`..`MAX`; 503 bei Schreiboperation | P7 |
| `GET /api/overlay?dim&x&z&scale&type&min&max&minHue&maxHue&data&zone` | Overlay-Kachel einer Region (PNG, ETag, 204 = keine Werte/Region fehlt, 503 = ausgelastet); Definition komplett in der Query | P8 |
| `GET /api/overlay/values?dim&x&z&type&…` | Werte der 1024 Chunks einer Region (`status`, `values` als Dezimalstrings oder `null`, `unreadable`, `unsupported`) | P8 |
| `POST /api/image-export` | Bild-Export der Selektion als PNG (Lesejob `image`): `dimension`, `selection` oder `filterResultId`, `scale` (1, 2, 4, 8, 16), `height`, `mode` (`default`, `caves`, `layer`), `shade`, `water`, `altitude`, optional `overlay`; höchstens 2^30 Pixel; Body bis ca. 4 MiB; Audit `export.created` | P8 |
| `POST /api/filter/validate` | Filtertext prüfen (Syntax, Limits, Warnungen); führt nichts aus | P6 |
| `POST /api/filter/run` | Filter ausführen (Lesejob): Body `dimension`, `text`, `zone`, optional `selection` oder `filterResultId`, `onlySelected`; Ergebnis mit `filterResultId`; Body bis ca. 4 MiB | P6 |
| `GET /api/filter/result?id=` | Ergebnis-Selektion (Base64) eines Filterlaufs | P6 |
| `POST /api/export` | Export als ZIP (Lesejob): `dimension`, `selection` oder `filterResultId`; Body bis ca. 4 MiB; Audit `export.created` | P6 |
| `GET /api/exports/download?id=` | ZIP- oder PNG-Download (gestreamt, Audit `export.download`); seit P8 nur für den erzeugenden Account (sonst 404, `.owner`-Datei) | P6, Bindung an den Ersteller P8 |
| `POST /api/uploads/begin` | Upload anlegen (`name`, `size`, höchstens `limits.maxUploadBytes`; je Account höchstens 2 aktive) | P6 |
| `POST /api/uploads/chunk` | Upload-Teil (`uploadId`, `offset`, `data` Base64, höchstens 3 MiB dekodiert); Body bis ca. 4 MiB | P6 |
| `POST /api/uploads/finish` | Upload abschließen: Prüfjob entpackt `region`/`entities`/`poi`; Audit `upload.ready` | P6 |
| `POST /api/uploads/delete`, `GET /api/uploads` | Upload löschen, eigene Uploads auflisten | P6 |
| `GET /api/ops/status` | Schreibstatus: `writesEnabled`, `blockedReason`, `planTtlSeconds` | P5 |
| `POST /api/ops/plan` | Plan berechnen (Lesejob `plan-<typ>`, schreibt nichts); Typen `delete`, `change`, `defragment`, `swap`, `import`, `edit-chunk`; Body bis ca. 4 MiB. `edit-chunk`: `cx`, `cz`, `hashes` (je Teil), je Teil `{kind: keep\|replace\|delete, nbt: <typisiertes JSON als String>}`; Fehler `bad_nbt` bei ungültigem NBT-JSON, `nothing_to_change`, Problem „Chunk wurde seit dem Laden geändert“ bei veralteten Hashes | P5 (`delete`), P6 (`change`, `defragment`, `swap`, `import`), P7 (`edit-chunk`) |
| `POST /api/ops/execute` | Plan ausführen (`planId`, `backupConfirmed`, `password`, `totp`; frische Prüfung). Optional `"mode": "restart"`: für den nächsten Serverstart vormerken (Antwort `{scheduledId}`; Fehler `restart_not_supported` `400`, `too_many_scheduled` `409`) | P5 (`delete`), P6 (alle Typen), P7 (`edit-chunk`), P9 (`mode`) |
| `GET /api/ops/scheduled` | Vorgemerkte Schreibvorgänge (`enabled`, `scheduled[]` mit `id`, `operation`, `dimension`, `description`, `owner`, `created`, `units`, `chunks`) | P9 |
| `POST /api/ops/scheduled/cancel` | Vormerkung streichen (`id`; `204`, sonst `404 not_found`); Audit `ops.scheduled.cancel` | P9 |

Mit aktivem `features.unsafeScripts` und einer Passwortbestätigung der Session (`POST /api/auth/step-up`) akzeptieren `POST /api/filter/validate`, `/api/filter/run`
und der Plantyp `change` Skripte; sonst antworten sie mit `scripts_disabled` (`400`) bzw. `scripts_require_step_up` (`403`).

Gegenüber der ursprünglichen Skizze entfallen `GET /api/jobs/download` und `POST /api/uploads`; sie sind durch die
Export- und Upload-Routen oben ersetzt.

Parameter werden als Query-Parameter übergeben (keine Pfadsegmente mit Nutzerdaten); der Dispatcher lässt nur Pfade aus
`[A-Za-z0-9/._-]` zu. Selektionen (CSV im MCA-Selector-Format) werden im Browser gelesen und geschrieben; Planung und
Ausführung von Schreiboperationen erhalten sie stattdessen als Base64-kodiertes Binärformat (`SelectionCodec`, Version 1).

Body-Limit: 256 KiB für alle Routen. Nur fünf Routen dürfen bis 4 MiB + 64 KiB senden: `POST /api/ops/plan`,
`POST /api/export`, `POST /api/image-export`, `POST /api/filter/run` und `POST /api/uploads/chunk`. Von diesen großen Bodies sind höchstens 2
gleichzeitig zulässig, weitere Anfragen erhalten `503`. Seit Phase 9 vergibt der Server einen Slot **nur an Anfragen mit einem Cookie einer lebenden Session**
(sonst `401`) und höchstens einen je Client-Adresse (Loopback und `trustedProxies` ausgenommen); die frühere Einschränkung, dass anonyme Clients die Slots
belegen konnten, ist behoben (security.md §8). Ein Slot wird freigegeben, sobald die Verbindung alle wartenden Anfragen beantwortet hat (in Phase 6 behoben:
Request-Ereignisse erreichen `BodyLimit`). Große Uploads laufen als viele JSON-Teile (`/api/uploads/chunk`), nicht als ein einzelner Body.
Anfragen an `/api/` mit `Sec-Fetch-Site: cross-site` oder `same-site` beantwortet der Dispatcher mit `403 cross_site_request`.

Dimensionen werden über ihre Ressourcen-ID adressiert (`minecraft:overworld`, URL-kodiert), nie über Pfade.

## 12. Konfiguration

Datei `config/mcaseserver.json` (wird beim ersten Start mit Kommentar-Feld `_doc` und Standardwerten erzeugt; unbekannte
Schlüssel erzeugen eine Warnung, ungültige Werte verhindern den Start des Panels, **nicht** des Servers).

```json
{
  "enabled": true,
  "network": {
    "bindAddress": "127.0.0.1",
    "port": 8124,
    "publicBaseUrl": "",
    "allowedHosts": [],
    "trustedProxies": [],
    "ipAllowlist": [],
    "allowInsecureHttp": false
  },
  "tls": { "enabled": false, "certFile": "", "keyFile": "", "keystoreFile": "", "keystorePassword": "", "hsts": true },
  "auth": {
    "minPermissionLevel": 4,
    "requireTotp": false,
    "allowIngameTokenLogin": true,
    "trustProxyForwardedIdentity": false,
    "stepUpGraceMinutes": 0,
    "argon2": { "memoryKiB": 65536, "iterations": 3, "parallelism": 1 }
  },
  "sessions": { "idleTimeoutMinutes": 30, "maxLifetimeMinutes": 480, "maxPerAccount": 3 },
  "rateLimits": { "loginPerIpPerMinute": 5, "maxConnections": 128, "maxConnectionsPerIp": 16 },
  "limits": {
    "tileThreads": 0,
    "maxConcurrentJobs": 2,
    "tileCacheMemoryMb": 128,
    "tileCacheDiskMb": 1024,
    "maxHeapFraction": 0.25,
    "pauseAboveMspt": 45,
    "maxUploadBytes": 1073741824,
    "maxChunkBytes": 33554432,
    "maxSelectionCsvBytes": 16777216,
    "maxExportBytes": 8589934592
  },
  "write": { "unloadTimeoutSeconds": 60, "kickMessage": "" },
  "features": { "unsafeScripts": false },
  "jobs": { "retentionDays": 14, "exportRetentionHours": 24 },
  "paths": { "importRoots": ["mcaseserver/import"] },
  "audit": { "retentionDays": 90 }
}
```

`limits.maxExportBytes` (neu in Phase 6, Standard 8 GiB, zulässig 1 MiB bis 1 TiB) begrenzt die Größe **eines** Export-Archivs
und seit Phase 8 auch die Größe **eines** exportierten PNG-Bildes; der Export bricht beim Überschreiten ab. `limits.maxChunkBytes` gilt auch für
die Chunks, die der Chunk-Editor (`GET /api/chunk`) und die Overlays lesen und schreiben. `limits.maxUploadBytes` (1 MiB bis 16 GiB) begrenzt die Größe eines Uploads.
`jobs.exportRetentionHours` gilt für Export-Archive und Uploads.
Stand des Release-Kandidaten: Vier Schlüssel werden gelesen und geprüft, haben aber **keine Wirkung**: `paths.importRoots` (Import-Quellen sind eine andere
Dimension oder ein Upload, §4), `limits.tileCacheDiskMb` (kein Plattencache), `limits.maxHeapFraction` (nicht durchgesetzt) und `limits.maxSelectionCsvBytes`
(die Selektions-CSV wird im Browser verarbeitet). `auth.stepUpGraceMinutes` bestimmt allein das Fenster der Passwortbestätigung für Skripte (mindestens 2 Minuten);
`auth.trustProxyForwardedIdentity` erlaubt `setup` und `login` im Spiel auch bei `online-mode=false`. Die vollständige Referenz mit Bereichen steht in
[`installation.md`](installation.md) §4.

`tileThreads: 0` bedeutet automatisch (max(1, Kerne/4)). Datenverzeichnis des Mods: `mcaseserver/` im Serverordner
(Konten `accounts.json`, `jobs/`, `exports/`, `uploads/`, `scripts/`, `state/maintenance.json` und `state/pending/`); das Journal liegt im Weltordner
(`<Welt>/mcaseserver-journal/`), das Audit-Log unter `logs/`.

## 13. Build, Projekt-Setup, Qualität

- Gradle Wrapper 9.8.2 (Prüfsumme gepinnt), Java-Toolchain 25, Loom `net.fabricmc.fabric-loom` 1.19.3, Fabric Loader 0.20.1,
  Fabric API 0.165.0+26.3 (nur benötigte Module: Lifecycle, Command API, Networking nicht nötig).
- Paketname und Maven-Gruppe: `de.mcaseserver`.
- Groovy 5.0.8 (nur für `features.unsafeScripts`): **unverändert als verschachteltes JAR** im Mod-JAR (jar-in-jar), nicht geshaded oder relokiert; wird nur geladen,
  wenn der Schalter aktiv ist. Apache-2.0-Hinweis und Lizenztext in `THIRD_PARTY_LICENSES`.
- Bundling: `core`, `web`, Frontend-Assets ins Mod-JAR; Bouncy Castle (nur benötigte Klassen) geshaded und nach
  `de.mcaseserver.shaded.bc` relokiert, damit kein Konflikt mit anderen Mods entsteht. Genutzt wird nur die
  Lightweight-API (`Argon2BytesGenerator`); Bouncy Castle wird **nie** als JCE-`Provider` registriert (relokierte
  Provider scheitern an Signaturprüfungen, globale Registrierung beeinflusst andere Mods). Netty, fastutil, lz4, gson nur
  `compileOnly` (liefert der Server).
- Tests: JUnit 5, jqwik (Property-/Fuzz-Tests), Fabric GameTest (Wartungsmodus, Kick, Join-Sperre, Recovery), Netty-
  Integrationstests für `web` mit Fake-`ServerBridge`. Für Absturztests der Transaktion beendet
  `-Dmcaseserver.test.haltAt=<Schritt>` die JVM hart an einem Transaktionsschritt (§8.5). **Nur für Tests, nie in
  Produktion setzen.**
- Vergleichstests: gleiche Eingabewelt durch MCA Selector 2.9 (CLI-Modus, einmalig lokal ausgeführt) und durch unseren
  Core; Ergebnisdateien chunkweise per NBT-Vergleich.
- Statische Analyse: `-Xlint:all -Werror`, Error Prone 2.50.0 (auf JDK 25 in Phase 1 geprüft). Frontend: `tsc --strict`.
- **Lieferkette (Phase 9):** Gradle Dependency Verification mit `gradle/verification-metadata.xml` (SHA-256; die lokal von Loom erzeugten
  `net.minecraft:minecraft-*`-Artefakte sind ausgenommen); Aktualisieren nach einer Versionsänderung mit `./gradlew -M sha256 build`. Der Gradle-Wrapper
  hat eine gepinnte Prüfsumme (`distributionSha256Sum`).
- **Server-GameTests in CI (Phase 9):** `./gradlew :fabric:runGameTest` startet einen Dedicated Server mit dem Mod (alle Mixins angewendet) und führt
  `MixinGameTest` (Mixin-Audit, Duck-Interfaces, Accessoren) und `MaintenanceGameTest` (eine Wartungsoperation behält einen gesetzten Block; der Abbruchpfad
  stellt den Normalzustand wieder her) aus. Der Workflow `.github/workflows/build.yml` ruft `./gradlew build -x :fabric:runGameTest` und danach die GameTests
  als eigenen Schritt auf (`ubuntu-latest`, Temurin 25, Node 24). Er ist eingerichtet, aber noch **nie gelaufen**: Das Repository hat keinen Commit und kein Remote.
- Bekanntes Problem (Phase 1): Im Dev-Server (`runServer`) schlägt ein per stdin gesendetes `stop` mit „An unexpected error
  occurred while trying to execute that command“ fehl (ohne Stacktrace); auf dem Produktions-Launcher funktioniert es.
  Vor den GameTests in Phase 5 klären.
- Performance: synthetische Welt mit mehreren tausend Regionen; Messung von MSPT während Rendering und Jobs (Ergebnisse in §15, Phase 9).
- CI: GitHub Actions (Build, Tests, GameTests, Artefakt), eingerichtet, aber noch nicht gelaufen (siehe oben).

## 14. Arbeitsteilung (Opus/Sonnet)

Projektbezogene Subagents unter `.claude/agents/` mit `model: sonnet` (in Phase 1 angelegt):

| Agent | Aufgaben | Grenzen |
|---|---|---|
| `mcase-builder` | Boilerplate, Datenklassen, Konfiguration, einfache Endpunkte, Ports klar umrissener MCA-Selector-Klassen (Filter, Changer, Overlays) | Keine Auth-, Session-, Pfad- oder Schreibpfad-Logik |
| `mcase-tester` | Tests nach Vorgabe (Fixtures, Property-Tests, Regressionen) | Ändert keinen Produktivcode |
| `mcase-frontend` | UI-Komponenten ohne Sicherheitsbezug (Karte, Dialoge, Listen) | Kein Auth-Flow, keine CSP-Ausnahmen |
| `mcase-docs` | Doku, README, Konfigurationsreferenz | – |

Auth, Sessions, Pfadprüfung, Netzwerk-Härtung, Wartungsmodus, Journal/Transaktion, Recovery und alle Mixins schreibt
oder reviewt Opus selbst. Jede Sonnet-Lieferung wird vor Integration geprüft.

## 15. Phasenplan

Jede Phase endet mit: Build grün, Tests grün, Statusbericht, Freigabe.

| Phase | Inhalt | Abnahmekriterien |
|---|---|---|
| **0** | Recherche, Inventar, Architektur, Sicherheitskonzept | Diese Dokumente freigegeben |
| **1** | Projekt-Setup: Git, Gradle-Multiprojekt, Loom, leerer Mod lädt auf 26.3-Dedicated-Server (EULA am 26.10.2026 vom Auftraggeber akzeptiert), Frontend-Build, Subagents, CI, `THIRD_PARTY_LICENSES`. Offene **[PRÜFEN P1]**-Punkte am echten Code klären. | `./gradlew build` grün; Mod startet auf 26.3-Server und loggt; Dokumente aktualisiert |
| **2** | Core: NBT (gehärtet), Region-IO inkl. LZ4/`.mcc`, Fehlerberichte, Versionshandler, Renderer, Selektion | Unit- und Fuzz-Tests inkl. beschädigter Dateien; Renderer erzeugt Bilder einer echten 26.3-Welt; kein Absturz bei Fuzzing |
| **3** | Web: Netty-Server, TLS, Limits, Proxy-Logik, Auth (Setup, Argon2id, TOTP, Login, Sessions, CSRF, Step-up-Grundlage), OP-Snapshot, Befehle, Audit; Integrationstest: LZ4-Chunk über den echten Mod lesen | Sicherheitstests aus security.md §17 für diese Teile grün |
| **4** | Frontend (Hintergrund-Polling darf den Session-Idle-Timer **nicht** verlängern; ein SSE-Stream wurde nicht umgesetzt): Login/Setup/TOTP, Karte mit Zoom/Pan/Pinch, Raster, Selektion (Klick, Rechteck, Mehrfach), Kacheln, Dimensionen, Lesejobs mit Fortschritt | Bedienbar auf Desktop und Tablet; keine CSP-Verletzungen; MSPT-Messung ok |
| **5** | Schreibpfad: Wartungsmodus, Kick/Join-Sperre, Synchronisieren, Handles, Stolperdraht, Journal, Recovery, Step-up/Backup-Dialog, **Löschen**. **Stand: abgeschlossen (26.10.2026).** Löschen mit Plan, Wartung, Transaktion, Recovery, Frontend-Ablauf. End-to-End am echten 26.3-Server unter Windows geprüft: Löschen mit byte-identischen behaltenen Chunks, Spawn-Region inkl. Entity-Datei, Forceload-Abbruch ohne Änderung, JVM-Halt an allen 7 Transaktionsschritten (vor `COMMITTING` alt, ab `COMMITTING` neu, keine Reste), Server-Stopp während Wartung und während einer Transaktion, Kachelabrufe während des Schreibens. Der automatisierte Server-Start-Test in CI wurde in Phase 9 ergänzt (GameTests); weiter offen: Test unter Linux, Test mit verbundenem Spieler im betroffenen Bereich, Vergleich mit MCA Selector. | GameTests: Absturz-Simulation in jedem Journal-Schritt (`-Dmcaseserver.test.haltAt`), Recovery korrekt; Windows und Linux; gelöschte Chunks identisch zu MCA Selector |
| **6** | Filter (alle Typen, AND/OR, Textsyntax), Selektion per Filter, Export/Import, Feldänderungen, Swap, Defragmentieren. **Stand: abgeschlossen (26.10.2026), mit den unten genannten offenen Punkten.** | Vergleichstests gegen MCA Selector (siehe Offen) |
| **7** | Chunk-/NBT-Editor. **Stand: abgeschlossen.** Typisierte JSON-Form (`NbtJson`), `ChunkView`, `ChunkEditOperation`, `ChunkApi`, Plantyp `edit-chunk`, Editor im Frontend. Am echten 26.3-Server geprüft (siehe unten). | Bearbeiten über Schreibpfad, Validierung, Tests |
| **8** | Overlays inkl. Import/Export, Bild-Export. **Stand: abgeschlossen.** Legacy-Renderer ab DataVersion 100, Overlays, Bild-Export, Screenshot. Am echten 26.3-Server geprüft (siehe unten). Der Vergleich mit MCA Selector steht auch nach Phase 9 aus. | Vergleich mit MCA Selector |
| **9** | Härtung, Pen-Test-artige Selbstprüfung, Performance mit großen Welten, Doku (Installation, Konfiguration, Sicherheit, Proxy, Backups), Release-Build. **Stand: abgeschlossen (Release-Kandidat).** Groovy-Skripte, Variante C, Härtung aus der unabhängigen Prüfung, CI-GameTests, Dependency Verification, Messungen und Dokumentation; offen blieb eine Liste, die unten steht. | Abschlussbericht, Release-JAR |

**Phase 6 – Stand (abgeschlossen am 26.10.2026).**

*Core.* Filter-Engine (`core/filter`) mit Versionszugriff `core/chunk` (`ChunkAccessors` für DataVersion 0/1466/1921/2681/2834/2844/5009;
`Palette`, `Biome`, `Structures` nur ab 2834, ältere Chunks als „nicht unterstützt“ gezählt), Parser-Limits (16 KiB, Tiefe 32,
Listen 256), `Custom`/`Script` liefern „scripts disabled“, `xPos`/`zPos` auf Slot-Koordinaten, exakter Regionsvorfilter,
`Border` nur für SELECT mit Werten 0–8. Schreibseite: `ChunkFormat` (nur 2834–5023), `ChunkRelocator`, `ChunkMerger`,
`ChunkEdits`, `Heightmaps`, `PalettedContainer`, `Snbt`; `core/change` (`ChangeParser`, `FieldType`, alle Felder aus
feature-inventory §4a außer `Custom`/`Script`); Operationen `ChangeOperation`, `ImportOperation` (+ `ImportOptions`;
`.mcc` aus der Quelle, Überschreiben-Semantik wie im Original, Chunks neuer als DataVersion 5023 werden immer mit Warnung
übersprungen, auch bei reinen Kopien; nach Y-Offset oder Sektions-Merge werden Lichtdaten entfernt, damit der Server neu
berechnet; Entity-UUIDs erneuert), `SwapOperation` (eine Transaktion über beide Regionen), `DefragmentOperation`,
`ExportOperation`; Ergebnisform `RegionChanges`.

*Web.* `FilterApi` (Validieren, Lauf als Lesejob, Ergebnisablage 8 je Account / 32 gesamt / 30 min, `filterResultId`),
`ExportApi` (ZIP in `mcaseserver/exports/`, `jobs.exportRetentionHours`, `limits.maxExportBytes` Standard 8 GiB als neuer
Konfigurationsschlüssel, Download gestreamt per `Response.file`, Audit `export.created`/`export.download`), `UploadApi`
(JSON-Teile mit Base64 ≤ 3 MiB dekodiert, `limits.maxUploadBytes`, höchstens 2 aktive je Account, Entpacken nur von
`region`/`entities`/`poi` mit kanonischen Namen, optional ein Top-Level-Ordner, Größen-, Eintrags- und Plattenlimits,
Festhalten solange ein Plan den Upload nutzt, beim Neustart gelöscht, Audit `upload.ready`), `OpsApi` (Plantypen
`delete`/`change`/`defragment`/`swap`/`import`; Quelle = andere Dimension oder Upload, dieselbe Dimension abgelehnt),
`SelectionInput`, `WritePlan` und `RegionWrite` (generische Einheiten, Fingerabdruck inkl. Import-Quelldateien, Lese-Gate
der Quell-Dimension; die erneute Prüfung vergleicht die bestätigte Chunkzahl – eine laufende Quelle darf bei gleicher Zahl
den Inhalt ändern, das ist gewollt), `PlanStore` für beide Plan-Arten, `PlayerDataFiles` (`players/data/*.dat`, Live-Positionen
über `FabricServerBridge`). Große Bodies laufen über `/api/ops/plan`, `/api/export`, `/api/filter/run`,
`/api/uploads/chunk`. HTTP-Dateiübertragung mit fortschrittsbasiertem Zeitlimit. Behoben: Request-Ereignisse erreichen
`BodyLimit`, der Slot wird nach jeder Anfrage freigegeben.

*Frontend.* Filter-Dialog (Text und Baum, Live-Validierung; Aktionen Selektion setzen, hinzufügen, Export, Ändern, Löschen
mit `filterResultId`), Export-Ablauf, Schreibablauf für alle Operationen, Dialog für Feldänderungen, Import-Dialog mit
Upload in Teilen, Swap (genau zwei Chunks), Defragmentieren.

*End-to-End am echten 26.3-Server unter Windows geprüft:* Ändern (ReplaceBlocks und Biome), Swap (Blöcke und Entity),
Export, Upload und Import mit X-Offset sowie mit Y-Offset (Block und Entity am Ziel), Defragmentieren (Datei schrumpfte,
Blöcke unverändert), JVM-Halt bei `moved-original-0` während einer Änderung (Roll-forward, nur die zwei Zielslots
geändert), Palette-Filter auf echten Daten fand genau die erwarteten Chunks; keine Chunk-Ladefehler in den Logs.

*Offen / nicht Teil von Phase 6:*
- Groovy-Skripte (`Custom`, `Script`) hinter `features.unsafeScripts`: in Phase 9 nachgeholt (Overlay-Skripte gibt es im Panel nicht).
- Vergleichstests gegen den originalen MCA Selector: brauchen das Original-JAR, auch nach Phase 9 offen.
- `sourceSelection` beim Import gibt es nur in der API, nicht in der Oberfläche.
- Namenslisten sind die mitgelieferten Listen von MCA Selector, nicht die Live-Registries des Servers.
- Problem- und Warntexte aus `core` sind teilweise englisch.
- Filterläufe und Exporte lasen in Phase 6 ohne vorherigen Flush; **nachgeholt** (siehe §7, Stand Phase 8).
- Weiterhin offen aus Phase 5: Test unter Linux, Test mit verbundenem Spieler (der automatisierte Server-Start-Test in CI kam in Phase 9).

**Phase 7 – Stand (abgeschlossen).**

*Core.* `NbtJson` (typisierte, verlustfreie JSON-Form mit strenger Dekodierung und Limits, NaN-Nutzlast als `NaN:0x…`), `ChunkView`
(drei Teile mit Hashes), `ChunkEditOperation` (`KEEP`/`REPLACE`/`DELETE` je Teil, Teil-Hashes, Validierung: DataVersion 2834 bis 5023, `xPos`/`zPos`,
Entities-`Position`; Konfliktmeldung „Chunk wurde seit dem Laden geändert“). Details in §3.1.

*Web.* `ChunkApi` (`GET /api/chunk`), Plantyp `edit-chunk` in `OpsApi` (NBT als JSON-String, mit `JsonBody.parseDeep` bei
Verschachtelung bis 4096 geparst, danach `NbtJson` mit den Standardlimits), `Cache-Control: no-store`. Läuft durch denselben Schreibablauf wie alle anderen Operationen.

*Frontend.* `nbt-editor.ts` und `nbt-model.ts`: Baum mit seitenweiser Anzeige (200 Einträge), Suche, Bearbeiten von Namen und Werten, Anlegen und Löschen
von Tags und Teilen, Duplizieren und Verschieben, Undo/Redo, Umgang mit veralteten Chunks (Speichern gesperrt, Export der Änderungen als JSON, Neuladen).

*Am echten 26.3-Server geprüft:* Ein Paletteneintrag wurde über die Editor-API geändert; nach dem Neustart war der Block im Spiel geändert. Veraltete Hashes
wurden abgelehnt. Keine Chunk-Ladefehler in den Logs.

*Nicht umgesetzt in Phase 7:* SNBT-Textbearbeitung (vorerst entfallen), Verschieben per Drag & Drop (stattdessen Verschieben um eine Position und Duplizieren),
Kopieren/Einfügen zwischen Tags, Bit-Ansicht für Long-Arrays (Arrays werden als Text bearbeitet). Genauer Stand: feature-inventory §5.

**Phase 8 – Stand (abgeschlossen).**

*Core.* Legacy-Renderer für DataVersion 100 bis 2833 (`LegacyChunkRenderer`, `ChunkRenderer_15w32a` bis `_21w15a`, `NumericColorMapping`,
`MIN_RENDER_DATA_VERSION = 100`, Kachel-Cache-Version `r2`); Overlays (`core/overlay`: Typen, `overlays.json`-Kompatibilität, Werte, HSB-Farben,
`AverageHeight` nur aus `WORLD_SURFACE` und nur für volle Chunks ab 2834, `#Blocks`, `Path` mit der Syntax des Originals); `StreamingPngWriter` und `SelectionImage`.

*Web.* `OverlayApi` (`GET /api/overlay`, `GET /api/overlay/values`), `TileService.overlay`, `ExportApi.exportImage` (`POST /api/image-export`,
Grenze 2^30 Pixel, `limits.maxExportBytes`, Download nur für den Ersteller).

*Frontend.* Overlay-Verwaltung (Dialog, Ebene, Legende, Hover-Wert, `N`/`O`/`Strg+H`), Import und Export von `overlays.json`, Bild-Export-Dialog mit Größenabschätzung,
Screenshot im Browser.

*Zusätzlich seit Phase 6 nachgeholt:* Filter- und Export-Jobs (auch Bild-Export) speichern die Dimension vorher (`ServerBridge.flushForRead`, übersprungen bei `/save-off`); Exportdownloads
sind an den erzeugenden Account gebunden (`.owner`-Datei); Chunk-Koordinaten werden mit `ChunkCoord.MIN`/`MAX` begrenzt.

*Am echten 26.3-Server geprüft:* Overlay-Kachel und Overlay-Werte; Bild-Export (PNG-Abmessungen stimmen).

**Phase 9 – Stand (abgeschlossen, Release-Kandidat).**

*Variante C.* `web/.../api/ScheduledWrites`, `OpsApi` (`mode: "restart"`, `GET /api/ops/scheduled`, `POST /api/ops/scheduled/cancel`) und
`fabric/.../McaseServerMod.runScheduledWrites`; Ablauf in §8.6. Beim Start nach der Recovery und nur mit gültiger, aktivierter Konfiguration; strikte
Neuplanung mit Vergleich der Chunkzahlen; Prüfung von Operator und `credentialVersion` aus `ops.json` und `accounts.json`; strenge Dimensionsbezeichner innerhalb von
`dimensions/`; `.running`/`.failed`; Ergebnis als fertiger Auftrag „Neustart“ und Audit `ops.scheduled.result`. Uploads werden nicht unterstützt. Am echten
Server geprüft: beim Start angewendet, nach einem Deop des Operators nicht angewendet.

*Groovy-Skripte.* `core/.../script/` (Groovy 5.0.8, verschachteltes JAR, Apache-2.0-Hinweis in `THIRD_PARTY_LICENSES`). Nur mit `features.unsafeScripts: true`
**und** einer Passwortbestätigung der Session im Step-up-Fenster (`POST /api/auth/step-up`, `auth.stepUpGraceMinutes`, mindestens 2 Minuten). Skript-Filter
`Custom`/`Script`, Skript-Feldänderungen `Custom`/`Script`; Overlay-Skripte gibt es im Panel nicht (GET-Kachelanfragen können sie nicht tragen). Audit `script.used`
mit SHA-256 und Kopie unter `mcaseserver/scripts/<sha>.txt`; 2 Sekunden je Aufruf (`TimedInterrupt`), keine Sandbox, beliebige Code-Ausführung ist gewollt;
Fehlercodes `scripts_disabled` (`400`) und `scripts_require_step_up` (`403`). Details: §3.1, security.md §11, operation.md §6.

*Härtung aus der unabhängigen Prüfung.* Große Bodies nur mit lebender Session und höchstens einem Slot je Client-Adresse (Loopback und vertrauenswürdige Proxys
ausgenommen); Audit-Drosselung für anonym auslösbare Ereignisse und ein Tageslimit von 256 MiB mit Marker `audit.overflow`; Wartezeit der Passwort-Hashes 500 ms
(`503 busy`); Verbindungslimit je IPv6-/64; Step-up mit eigenem Limit ohne globale Namenssperre; höchstens 8 Aufträge je Account in der Warteschlange und Abbruch nur durch den
Besitzer; Kontingente für Uploads (4 behalten, 2 aktiv) und Exporte (8 je Account, wartende mitgezählt); `Sec-Fetch-Site: cross-site|same-site` auf `/api/` führt
zu `403`; wartende Body-Bytes bei Pipelining höchstens 1 MiB je Verbindung; absolute Pfade werden aus Fehlertexten für Operatoren entfernt; Vormerkungen speichern nur zugelassene Felder;
`flushForRead` höchstens alle 30 Sekunden je Dimension; maschinenlesbares Merkmal `stale` in Plan-Zusammenfassungen; Export-Downloads an den Ersteller gebunden. Der Test
`RouteCoverageSecurityTest` prüft die Routentabelle. Alle Punkte und die Restrisiken stehen in security.md §8a und §16. Restrisiken, ehrlich benannt: TOTP ist für Setup-Link und Einmal-Login nicht
erforderlich (OP-Kontrolle im Spiel bedeutet Panel-Zugang); jeder Operator sieht alle Aufträge und kann die Vormerkungen anderer abbrechen (Sicherheitsventil); ein Operator kann
Speicherplatz bis zu den Kontingenten belegen.

*Angriffsprobe am echten Server (Windows), alles bestanden:* DNS-Rebinding-`Host` → `421`; fremder `Host` → `421`; zu großer Header oder zu viele Header → `400`; Traversal (einfach,
kodiert, Backslash) → `400`; Traversal in der Download-ID → `404`; Absolute-Form-URI → `400`; `Transfer-Encoding` zusammen mit `Content-Length` → `400`; fehlendes CSRF-Token oder
fremde `Origin` → `403`; Cross-Site-Fetch → `403`; großer Body ohne Session → `401`; zu großer Body → `413`; Slowloris-Verbindung nach 10 s geschlossen.

*CI.* Fabric-GameTests (`./gradlew :fabric:runGameTest`: Serverstart mit allen Mixins, Mixin-Duck- und -Accessor-Prüfungen, eine Wartungsoperation behält einen Block, der Abbruchpfad
stellt den Zustand wieder her), Gradle Dependency Verification (`gradle/verification-metadata.xml`, Aktualisierung mit `./gradlew -M sha256 build`) und die Wrapper-Prüfsumme (§13).

*Leistung (Windows, synthetische Welt mit 4010 Regionen und 1,3 Mio. Chunks).*

| Messung | Ergebnis |
|---|---|
| Regionsliste | 283 ms |
| 81 Übersichtskacheln | 1,6 s |
| 200 Regionskacheln (8 Clients) | 1,8 s (rund 110 Kacheln/s) |
| Filter über die ganze Welt | 75 s (53 Regionen/s) |
| Statistik | 1 s |
| Tick-Dauer (P99) | höchstens 6 ms unter Kachel-Last, 0,5 ms während des Filters |
| Heap | unter 500 MB bei `-Xmx2G` |

*Parität mit MCA Selector (nachgeholt).* „Beschädigte Chunks auswählen“ (`POST /api/filter/run` mit `corrupt: true`), Filterergebnis von der Selektion abziehen, Selektionsradius
0–128 (im Browser, `Selection.addRadius`) und „Summe der Selektion“ (Summe der Overlay-Werte über die Selektion, höchstens 2000 Regionen, im Browser aus `GET /api/overlay/values`).

*Dokumentation.* [`installation.md`](installation.md) (inklusive vollständiger Konfigurationsreferenz), [`reverse-proxy.md`](reverse-proxy.md), [`backup.md`](backup.md),
[`operation.md`](operation.md); Überarbeitung von README, security.md und feature-inventory.md.

*Beim Abgleich mit dem Code gefundene Abweichungen von früheren Dokumentständen* (jetzt in den Dokumenten korrigiert): Audit-Dateiname `mcaseserver-audit-YYYY-MM-DD.log`, kein Befehl `jobs`,
`sessions revoke-all` verlangt Stufe 4, `/mcaseserver status` zeigt den TLS-Fingerabdruck nicht, kein UUID-Argument für entzogene Operatoren, Groovy ist nicht geshaded, kein SSE und keine
Rate-Begrenzung je Session, das Audit-Ereignis `script.used` enthält den Hash und nicht den Text, vier Konfigurationsschlüssel ohne Wirkung (`paths.importRoots`, `limits.tileCacheDiskMb`,
`limits.maxHeapFraction`, `limits.maxSelectionCsvBytes`) und `auth.stepUpGraceMinutes` gilt nur für Skripte.

**Offen nach Phase 9:**
- Struktur-Icons auf der Karte (`structure_starts`) und die Koordinatenanzeige-Stile `DYNAMIC`, `EDGE`, `GRID`.
- Kopieren und Einfügen von Chunks („Ablage“); als Ersatz dient der Import aus einer anderen Dimension oder einem Upload.
- Vergleichstests gegen den originalen MCA Selector: Das Original-JAR müsste heruntergeladen werden, und das Kompilieren des Parsers aus dem Quelltext zieht JavaFX nach.
- Ein Testlauf unter Linux (hier nicht verfügbar); der CI-Workflow ist eingerichtet, aber noch nie gelaufen, weil es keinen Commit und kein Remote gibt.
- Test mit einem verbundenen Spieler im betroffenen Bereich.
- Namensprüfung gegen die Live-Registries des Servers (bisher die mitgelieferten Listen von MCA Selector, Mod-Blöcke werden als unbekannt gewarnt).
- Overlay-Skripte im Panel.
- `paths.importRoots` ohne Wirkung; ebenso `limits.tileCacheDiskMb` (kein Plattencache), `limits.maxHeapFraction` und `limits.maxSelectionCsvBytes`.
- Speicherplatzprüfung der Pläne, Aufräumen verwaister `*.mcase-tmp-*`-Dateien, eine Auswahl der Quell-Chunks beim Import in der Oberfläche (`sourceSelection` gibt es nur in der API).
- Internationalisierung der Core-Meldungen (Problem- und Warntexte sind teilweise englisch).
- Fuzzing mit zufällig manipulierten ZIPs und Slowloris gezielt auf Upload-Teilen.
- Befehl zum Entfernen von Zugängen bereits entzogener Operatoren (UUID-Argument).
- Der Git-Verlauf: Das Repository hat keinen Commit, weil auf dieser Maschine keine Git-Identität konfiguriert ist (siehe README, „Entwicklungsstand“).

## 16. Entscheidungen (26.10.2026)

| Nr. | Thema | Entscheidung |
|---|---|---|
| 1 | Skript-Funktionen (Groovy) | Portiert, aber standardmäßig aus; nur per Konfigurationsdatei (`features.unsafeScripts`), security.md §11 |
| 2 | Schreibvariante | A (globaler Wartungsmodus) als Standard, C (beim nächsten Start) als Option, B später (§8.1) |
| 3 | Paketname / Maven-Gruppe | `de.mcaseserver` |
| 4 | Kacheln lesen | ohne vorherigen Flush, mit Validierung; Filterläufe und Exporte flushen vorher (§7, seit Phase 8 umgesetzt) |
| 5 | Standard-Bindung | `127.0.0.1`; öffentliche Erreichbarkeit per Konfiguration (security.md §8) |
| 6 | `minPermissionLevel` | Standard 4, konfigurierbar |

Gesamtfreigabe von Phase 0 steht aus.
