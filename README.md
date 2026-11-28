# MCASeServer

MCA Selector als Web-Panel direkt auf dem Minecraft-Server: Weltdaten ansehen, auswählen, filtern und sicher bearbeiten,
ohne die Welt herunterzuladen. Fabric-Mod für **Minecraft 26.3, nur Dedicated Server**. Zugang ausschließlich für
Operatoren.

> **Status: Phase 9 von 9 abgeschlossen (Release-Kandidat).** Anmeldung, Karte (Zoom, Raster, Dimensionen, Render-Modi; Chunks ab DataVersion 100, also Minecraft 1.9 bis 26.3), Selektion mit CSV, Radius (0 bis 128) und Statistik-Jobs funktionieren. Chunks lassen sich per Filter (Text und Baum, alle Filtertypen, auch `Custom`/`Script`) auswählen, hinzufügen oder abziehen, „Beschädigte Chunks auswählen“ und als ZIP exportieren. Overlays (Wert je Chunk als Farbe über der Karte, „Summe der Selektion“, Import und Export von `overlays.json`) und der Bild-Export der Selektion als PNG sind enthalten, ebenso ein Screenshot der Ansicht. Schreibend möglich sind Löschen, Feldänderungen, Defragmentieren, Swap, Import (aus einer anderen Dimension oder einem hochgeladenen ZIP) und der Chunk-/NBT-Editor, jeweils mit Plan, Backup-Bestätigung, Passwort, Wartungsmodus mit Kick aller Spieler, atomarer Transaktion pro Region und Recovery beim Start; der Editor prüft zusätzlich, dass der Chunk seit dem Laden unverändert ist. Schreiboperationen lassen sich alternativ **für den nächsten Serverstart vormerken** (ohne Kick, angewendet vor dem Laden der Welt). Groovy-Skripte gibt es nur hinter `features.unsafeScripts` und einer Passwortbestätigung; sie sind **keine Sandbox** und führen beliebigen Code auf dem Host aus. Exporte lassen sich nur mit dem Konto herunterladen, das sie erzeugt hat. **Noch nicht enthalten:** Struktur-Icons, Koordinatenanzeige-Stile, Kopieren/Einfügen von Chunks, Vergleichstests gegen den originalen MCA Selector, ein Testlauf unter Linux, die Namensprüfung gegen die Live-Registries des Servers und Overlay-Skripte im Panel. Die Konfigurationsschlüssel `paths.importRoots`, `limits.tileCacheDiskMb`, `limits.maxHeapFraction` und `limits.maxSelectionCsvBytes` haben (noch) keine Wirkung. Die vollständige Liste steht in [`docs/architecture.md`](docs/architecture.md) §15 und im [Feature-Inventar](docs/feature-inventory.md).

> **Backups:** MCASeServer legt **keine** automatischen Backups an. Vor jeder schreibenden Operation (Löschen, Import, Defragmentieren,
> Feldänderung, Chunk-/NBT-Editor, Swap) selbst ein aktuelles Backup der Welt erstellen, auch bevor eine Operation für den
> nächsten Serverstart vorgemerkt wird. Das Panel verlangt vor jeder Ausführung eine ausdrückliche Bestätigung („Ich habe ein
> aktuelles Backup dieser Welt“) und das Passwort des Operators (bei eingerichtetem TOTP zusätzlich den Code). Während einer
> Schreiboperation werden **alle Spieler gekickt** und Joins gesperrt, bis sie beendet ist. Anleitung: [`docs/backup.md`](docs/backup.md).

> **Sicherheit:** Das Panel kann Weltdaten unwiderruflich zerstören und gehört nur über HTTPS (integriertes TLS oder
> Reverse-Proxy) ins Netz, möglichst mit `auth.requireTotp: true` und auf einer eigenen Origin. Standardmäßig lauscht es nur
> auf `127.0.0.1`. Groovy-Skripte (`features.unsafeScripts`) bleiben aus, solange nicht jeder Panel-Nutzer vollständig
> vertrauenswürdig ist.

## Voraussetzungen

- Minecraft-Server 26.3 (nur Dedicated Server) mit Fabric Loader ≥ 0.20.1
- Fabric API (0.165.0+26.3 oder neuer)
- Java 25

## Installation in Kürze

1. Server stoppen, Backup anlegen.
2. `MCASeServer-<version>.jar` und die Fabric API nach `mods/` kopieren, Server starten.
3. Beim ersten Start entstehen `config/mcaseserver.json` und das Verzeichnis `mcaseserver/`.
4. Als Operator im Spiel `/mcaseserver setup` ausführen (oder von der Konsole `/mcaseserver setup <spieler>`) und über den Link ein Passwort setzen.
5. Für den Zugriff von außen `network.publicBaseUrl` setzen und TLS oder einen Reverse-Proxy einrichten.

Alle Einzelheiten, die vollständige Konfigurationsreferenz, Befehle, Firewall und Hoster-Panels: [`docs/installation.md`](docs/installation.md).

## Bauen

```bash
./gradlew build
```

Das Mod-JAR liegt danach unter `fabric/build/libs/MCASeServer-<version>.jar`. Der Build braucht JDK 25 und Node.js
(für das Web-Panel; Abhängigkeiten werden mit `npm ci --ignore-scripts` aus dem Lockfile installiert). Die Server-GameTests
laufen mit `./gradlew :fabric:runGameTest`. Die Abhängigkeiten sind mit Gradle Dependency Verification
(`gradle/verification-metadata.xml`) abgesichert; nach einer Versionsänderung mit `./gradlew -M sha256 build` aktualisieren.

## Projektaufbau

| Modul | Inhalt |
|---|---|
| `core/` | Region-/NBT-Parsing, Filter, Operationen, Rendering, Overlays, Bild-Export, Groovy-Skripte – ohne Minecraft-Abhängigkeit |
| `web/` | HTTP-Server, Authentifizierung, Jobs |
| `fabric/` | Mod-Einstieg, Befehle, Server-Integration |
| `frontend/` | Web-Panel (TypeScript, ohne Framework) |
| `docs/` | Architektur, Sicherheitskonzept, Feature-Inventar, Betriebsanleitungen |

## Dokumentation

- [Installation und Konfiguration](docs/installation.md) – Voraussetzungen, erster Start, Konfigurationsreferenz, Zugang einrichten, TLS, Updates
- [Reverse-Proxy (nginx, Caddy)](docs/reverse-proxy.md)
- [Backups und Datensicherheit beim Schreiben](docs/backup.md)
- [Betrieb](docs/operation.md) – Rollen, Audit-Log, Aufträge, vorgemerkte Schreibvorgänge, Wartungsmodus, Skripte, Fehlerbehebung
- [Architektur](docs/architecture.md)
- [Sicherheitskonzept und Betrieb](docs/security.md)
- [Feature-Inventar (Abgleich mit MCA Selector)](docs/feature-inventory.md)

## Entwicklungsstand

- Alle Phasen des Plans (0 bis 9) sind abgeschlossen (siehe [`docs/architecture.md`](docs/architecture.md) §15); das Projekt ist ein **Release-Kandidat**.
  Veröffentlichte Release-Dateien gibt es noch nicht, das JAR muss selbst gebaut werden.
- **Git:** Das Repository hat noch **keinen Commit**. Auf dieser Entwicklungsmaschine ist keine Git-Identität konfiguriert
  (`git var GIT_COMMITTER_IDENT` meldet „Committer identity unknown“). Es gibt außerdem noch kein Remote.
- **CI:** Der Workflow `.github/workflows/build.yml` (Build, Tests, Server-GameTests, Artefakt; `ubuntu-latest`, Java 25) ist eingerichtet, ist aber
  **noch nie gelaufen**, weil es keinen Commit und kein Remote gibt. Ein Lauf unter Linux hat bisher nicht stattgefunden; getestet wurde unter Windows.
- Leistungsmessung (Windows, synthetische Welt mit 4010 Regionen und 1,3 Mio. Chunks): Regionsliste 283 ms, 81 Übersichtskacheln 1,6 s, 200 Regionskacheln
  1,8 s (rund 110 Kacheln/s bei 8 Clients), Filter über die ganze Welt 75 s, Statistik 1 s; Tick-Dauer P99 höchstens 6 ms unter Kachel-Last und 0,5 ms während des Filters;
  Heap unter 500 MB bei `-Xmx2G`.
- Eine Angriffsprobe gegen den laufenden Server (DNS-Rebinding, fremder Host, Traversal, Request-Smuggling, fehlendes CSRF-Token, Cross-Site-Anfragen, übergroße Header
  und Bodies, Slowloris) wurde vollständig bestanden; Einzelheiten und Restrisiken in [`docs/security.md`](docs/security.md).
- Offen: siehe Statusabschnitt oben und [`docs/architecture.md`](docs/architecture.md) §15 („Offen nach Phase 9“).

## Lizenzen und Danksagung

MCASeServer portiert Logik aus [MCA Selector](https://github.com/Querz/mcaselector) und
[Querz/NBT](https://github.com/Querz/NBT), beide © Querz, MIT-Lizenz. Für die optionalen Skripte liegt Apache Groovy 5.0.8
(Apache-2.0) als verschachteltes JAR bei. Lizenztexte siehe [THIRD_PARTY_LICENSES](THIRD_PARTY_LICENSES).
