# MCASeServer – Installation und Konfiguration

Diese Anleitung beschreibt, wie MCASeServer auf einem Minecraft-Server installiert, eingerichtet und aktualisiert wird.
Hintergründe zu Sicherheit und Betrieb stehen in [`security.md`](security.md), [`operation.md`](operation.md),
[`reverse-proxy.md`](reverse-proxy.md) und [`backup.md`](backup.md).

> **Backups:** MCASeServer legt **keine** automatischen Backups an. Vor jeder schreibenden Operation (Löschen, Import,
> Defragmentieren, Feldänderung, Chunk-/NBT-Editor, Swap) selbst ein aktuelles Backup der Welt erstellen. Das gilt
> ebenso vor einem Update des Mods. Siehe [`backup.md`](backup.md).

## 1. Voraussetzungen

| Komponente | Version |
|---|---|
| Minecraft-Server | 26.3 (Dedicated Server) |
| Fabric Loader | 0.20.1 oder neuer |
| Fabric API | 0.165.0+26.3 oder neuer |
| Java | 25 |

- Der Mod läuft **nur auf einem Dedicated Server** (`environment: "server"` in der `fabric.mod.json`). Auf einem Client
  oder in einer Einzelspielerwelt wird er nicht geladen.
- Weitere Bibliotheken müssen nicht installiert werden. Netty, Gson und lz4 liefert der Minecraft-Server selbst mit;
  Bouncy Castle (nur Argon2) und Apache Groovy (nur für die optionalen Skripte) stecken im Mod-JAR.
- Es gibt zur Laufzeit keine Downloads und keine Verbindung zu Drittanbietern.

## 2. Installation

1. Den Server stoppen und ein Backup anlegen (siehe [`backup.md`](backup.md)).
2. Das Mod-JAR `MCASeServer-<version>.jar` in den Ordner `mods/` des Servers kopieren. Das JAR entsteht beim Bauen
   (`./gradlew build`, Ergebnis unter `fabric/build/libs/`; benötigt JDK 25 und Node.js). Das Projekt ist ein
   Release-Kandidat; veröffentlichte Release-Dateien gibt es noch nicht.
3. Die Fabric API (Datei `fabric-api-0.165.0+26.3.jar` oder neuer) ebenfalls in `mods/` legen, falls sie dort noch fehlt.
4. Den Server starten.

## 3. Erster Start

Beim ersten Start legt der Mod an:

- `config/mcaseserver.json` mit allen Standardwerten und einem Feld `_doc` (siehe Abschnitt 4),
- das Datenverzeichnis `mcaseserver/` im Serverordner (Konten, Aufträge, Exporte, Uploads, Skriptarchiv, Zustand),
- die Audit-Datei unter `logs/` (siehe [`operation.md`](operation.md)).

Im Server-Log erscheint eine Zeile wie `MCASeServer panel listening on /127.0.0.1:8124 (HTTP)`. Das Panel ist
nach dem Start des Servers erreichbar (es startet im Ereignis `SERVER_STARTED`).

Wichtige Standardwerte:

- Das Panel lauscht nur auf **`127.0.0.1`**, Port **8124**. Von außen ist es zunächst nicht erreichbar.
- Anmeldung über unverschlüsseltes HTTP ist nur von derselben Maschine (Loopback) möglich. Von anderen Rechnern
  verweigert das Panel jede Anmeldung, bis TLS oder ein vertrauenswürdiger Reverse-Proxy mit HTTPS eingerichtet ist
  (Abschnitt 6 bis 8).
- Ist die Konfiguration ungültig, startet das Panel nicht; der Minecraft-Server läuft trotzdem weiter. Die Fehler stehen mit
  Pfadangabe im Server-Log (Präfix `MCASeServer config:`).

## 4. Konfigurationsdatei `config/mcaseserver.json`

Die Datei wird einmal beim Serverstart gelesen. **Änderungen wirken erst nach einem Neustart des Servers**; nur das
TLS-Zertifikat lässt sich ohne Neustart austauschen (`/mcaseserver reload-tls`).

Regeln des Ladens:

- Fehlende Schlüssel behalten ihren Standardwert.
- **Unbekannte Schlüssel** erzeugen eine Warnung im Log und werden ignoriert.
- **Falsche Typen oder Werte außerhalb des Bereichs** sind Fehler: Das Panel bleibt aus (`enabled` wird wie `false`
  behandelt), der Minecraft-Server läuft weiter. Es gibt nie eine halb gültige Mischung.
- Die Datei darf höchstens 1 MiB groß sein. Der Parser toleriert Kommentare; die beim ersten Start erzeugte Datei ist
  striktes JSON.
- Pfade sind relativ zum Serverordner, sofern sie nicht absolut sind.
- Der Wert von `tls.keystorePassword` erscheint nie in Log oder Fehlermeldungen.

### 4.1 Vollständige Referenz

Größenangaben sind Byte, sofern nicht anders genannt. „ohne Wirkung“ bedeutet: Der Schlüssel wird gelesen und geprüft,
aber der Code wertet ihn derzeit nicht aus.

| Schlüssel | Typ | Standard | Bereich / Hinweis |
|---|---|---|---|
| `enabled` | Boolean | `true` | `false` hält den Port geschlossen. |
| **`network`** | | | |
| `network.bindAddress` | String | `"127.0.0.1"` | Literale IPv4- oder IPv6-Adresse (kein Hostname, keine Namensauflösung). `"0.0.0.0"` bzw. `"::"` für alle Schnittstellen. |
| `network.port` | Zahl | `8124` | 1 bis 65535. |
| `network.publicBaseUrl` | String | `""` | Öffentliche Origin des Panels, z. B. `"https://panel.example.com"`. Nur Schema (`http`/`https`), Host und optional Port; **kein Pfad, keine Query, kein Fragment, keine Benutzerangabe**, nur ASCII, höchstens 2048 Zeichen. Wird für die Host- und Origin-Prüfung und für die Links in `/mcaseserver setup` und `login` verwendet. Ohne diesen Wert funktionieren Links nur auf dem Server selbst, und entfernte Browser werden abgewiesen. |
| `network.allowedHosts` | Liste von Strings | `[]` | Zusätzlich erlaubte `Host`-Werte (`host` oder `host:port`, auch `[ipv6]`), ohne Schema und Pfad, höchstens 1000 Einträge. |
| `network.trustedProxies` | Liste von Strings | `[]` | IP-Adressen oder CIDR-Bereiche (z. B. `"127.0.0.1/32"`, `"172.18.0.0/16"`), deren `X-Forwarded-For`/`-Proto` ausgewertet werden. Ein Eintrag mit Präfix `/0` löst eine Warnung aus (vertraut jedem Client). |
| `network.ipAllowlist` | Liste von Strings | `[]` | Wenn nicht leer, dürfen nur diese Client-Adressen (nach Auflösung hinter einem vertrauenswürdigen Proxy) das Panel nutzen. |
| `network.allowInsecureHttp` | Boolean | `false` | Erlaubt Anmeldung über unverschlüsseltes HTTP von anderen Rechnern. **Nicht empfohlen**: Passwörter und Session-Cookies wären mitlesbar. Löst eine mehrzeilige Warnung beim Start aus. |
| **`tls`** | | | |
| `tls.enabled` | Boolean | `false` | Integriertes TLS (nur TLS 1.2 und 1.3). Verlangt entweder `certFile` und `keyFile` oder `keystoreFile`. |
| `tls.certFile` | String | `""` | PEM-Zertifikatskette. Zusammen mit `keyFile`. |
| `tls.keyFile` | String | `""` | PEM-Schlüssel. Zusammen mit `certFile`. Der Schlüssel muss unverschlüsselt sein (üblich: PKCS#8, `-----BEGIN PRIVATE KEY-----`). |
| `tls.keystoreFile` | String | `""` | PKCS#12-Keystore, Alternative zu `certFile`/`keyFile` (nicht beides). |
| `tls.keystorePassword` | String | `""` | Passwort des Keystores. Wird ohne `keystoreFile` ignoriert (Warnung). |
| `tls.hsts` | Boolean | `true` | Sendet `Strict-Transport-Security: max-age=31536000` bei sicheren Antworten (ohne `includeSubDomains`). |
| **`auth`** | | | |
| `auth.minPermissionLevel` | Zahl | `4` | 1 bis 4. Mindeststufe in der OP-Liste für den Zugang. Bei `1` können Stufe-1-Operatoren das Panel nutzen, aber keine `/mcaseserver`-Befehle ausführen (Einrichtung dann über die Konsole). |
| `auth.requireTotp` | Boolean | `false` | Verlangt TOTP. Ohne eingerichteten zweiten Faktor ist nur die Einrichtung möglich. **Empfohlen: `true`.** |
| `auth.allowIngameTokenLogin` | Boolean | `true` | Erlaubt `/mcaseserver login` (Einmal-Link). |
| `auth.trustProxyForwardedIdentity` | Boolean | `false` | Erlaubt `/mcaseserver setup` und `login` im Spiel auch bei `online-mode=false`, weil ein vorgeschalteter Proxy (z. B. Velocity mit „modern forwarding“) echte UUIDs liefert. Nur aktivieren, wenn das tatsächlich der Fall ist. |
| `auth.stepUpGraceMinutes` | Zahl | `0` | 0 bis 60. Gültigkeit einer Passwortbestätigung (`POST /api/auth/step-up`). Wirksam ist **mindestens 2 Minuten** (der Wert `0` ergibt also 2 Minuten). Gilt nur für die **Groovy-Skripte**. Schreiboperationen verlangen unabhängig davon in jedem Ausführen-Request das Passwort. |
| `auth.argon2.memoryKiB` | Zahl | `65536` | 8192 bis 1048576 (KiB). |
| `auth.argon2.iterations` | Zahl | `3` | 1 bis 10. |
| `auth.argon2.parallelism` | Zahl | `1` | 1 bis 4. |
| **`sessions`** | | | |
| `sessions.idleTimeoutMinutes` | Zahl | `30` | 1 bis 1440. |
| `sessions.maxLifetimeMinutes` | Zahl | `480` | 1 bis 10080, mindestens so groß wie `idleTimeoutMinutes`. |
| `sessions.maxPerAccount` | Zahl | `3` | 1 bis 20. Bei Überschreitung wird die älteste Session beendet. |
| **`rateLimits`** | | | |
| `rateLimits.loginPerIpPerMinute` | Zahl | `5` | 1 bis 1 000 000. |
| `rateLimits.maxConnections` | Zahl | `128` | 1 bis 1 000 000. Gleichzeitige Verbindungen insgesamt. |
| `rateLimits.maxConnectionsPerIp` | Zahl | `16` | 1 bis 1 000 000. Pro Gegenstelle; IPv6 wird je /64 gezählt. Hinter einem Reverse-Proxy ist die Gegenstelle der Proxy, siehe [`reverse-proxy.md`](reverse-proxy.md). |
| **`limits`** | | | |
| `limits.tileThreads` | Zahl | `0` | 0 bis 64. `0` = automatisch (`max(1, Kerne / 4)`). |
| `limits.maxConcurrentJobs` | Zahl | `2` | 1 bis 16. Gleichzeitige Lesejobs. Schreibjobs laufen immer einzeln nacheinander. |
| `limits.tileCacheMemoryMb` | Zahl | `128` | 16 bis 8192. RAM-Cache für Kacheln. |
| `limits.tileCacheDiskMb` | Zahl | `1024` | 0 bis 1 048 576. **Ohne Wirkung** (der Plattencache ist nicht umgesetzt). |
| `limits.maxHeapFraction` | Zahl | `0.25` | 0,05 bis 0,8. **Ohne Wirkung** (wird nicht durchgesetzt). |
| `limits.pauseAboveMspt` | Zahl | `45` | 10 bis 1000. Karten- und Hintergrundarbeit pausiert, wenn die Server-MSPT darüber liegt. Kartenbilder warten dabei höchstens 10 Sekunden; bleibt die Last länger hoch (große Modpacks liegen oft dauerhaft darüber), werden sie trotzdem mit niedriger Priorität erzeugt. Die Übersichtsbilder (nur Region-Header) warten nie. |
| `limits.maxUploadBytes` | Zahl | `1073741824` (1 GiB) | 1 MiB bis 16 GiB. Größe eines Uploads (ZIP als Import-Quelle). |
| `limits.maxChunkBytes` | Zahl | `33554432` (32 MiB) | 1 MiB bis 256 MiB. Höchste dekomprimierte Größe eines Chunks; gilt auch für Editor, Overlays und Schreiben. |
| `limits.maxSelectionCsvBytes` | Zahl | `16777216` (16 MiB) | 64 KiB bis 256 MiB. **Ohne Wirkung** (die Selektions-CSV wird im Browser gelesen und geschrieben). |
| `limits.maxExportBytes` | Zahl | `8589934592` (8 GiB) | 1 MiB bis 1 TiB. Größe **eines** Export-Archivs oder Bild-Exports. |
| **`write`** | | | |
| `write.unloadTimeoutSeconds` | Zahl | `60` | 5 bis 600. So lange wartet eine Schreiboperation, bis die betroffenen Chunks entladen sind. |
| `write.kickMessage` | String | `""` | Höchstens 256 Zeichen. Nachricht an gekickte Spieler; leer = eingebauter Text. |
| **`features`** | | | |
| `features.unsafeScripts` | Boolean | `false` | Aktiviert Groovy-Skripte. **Gibt jedem Panel-Nutzer beliebige Code-Ausführung auf dem Host.** Nur in der Datei einstellbar. Siehe [`security.md`](security.md) §11. |
| **`jobs`** | | | |
| `jobs.retentionDays` | Zahl | `14` | 1 bis 3650. So lange bleiben abgeschlossene Aufträge in der Liste. |
| `jobs.exportRetentionHours` | Zahl | `24` | 1 bis 87 600. Aufbewahrung von Exporten und Uploads. |
| **`paths`** | | | |
| `paths.importRoots` | Liste von Strings | `["mcaseserver/import"]` | Relative Ordner ohne `..` und Laufwerksbuchstaben, höchstens 64 Einträge. **Ohne Wirkung**: Import-Quellen sind eine andere Dimension oder ein Upload. |
| **`audit`** | | | |
| `audit.retentionDays` | Zahl | `90` | 1 bis 3650. Tägliche Audit-Dateien, die älter sind, werden gelöscht. |

### 4.2 Beispiel: öffentliches Panel hinter nginx

```json
{
  "enabled": true,
  "network": {
    "bindAddress": "127.0.0.1",
    "port": 8124,
    "publicBaseUrl": "https://panel.example.com",
    "trustedProxies": ["127.0.0.1/32"]
  },
  "auth": {
    "requireTotp": true
  },
  "rateLimits": {
    "maxConnectionsPerIp": 128
  }
}
```

Weitere Schlüssel dürfen weggelassen werden. Das vollständige Proxy-Beispiel steht in
[`reverse-proxy.md`](reverse-proxy.md).

## 5. Zugang einrichten (`/mcaseserver ...`)

Zugang hat nur, wer **in diesem Moment** in der OP-Liste steht (mindestens `auth.minPermissionLevel`) und ein Panel-Passwort
gesetzt hat. Das Passwort wird nie als Befehlsargument übergeben: Der Befehl erzeugt einen Einmal-Link, auf dessen
Seite das Passwort gewählt wird (12 bis 128 Zeichen, nicht gleich dem Spielernamen).

**Erster Zugang für einen Operator**

- Im Spiel als Operator: `/mcaseserver setup`. Der Link erscheint nur beim ausführenden Spieler, ist 15 Minuten gültig und
  einmal verwendbar. Danach folgt auf der Seite das Setzen des Passworts und, wenn `auth.requireTotp` gesetzt ist, die
  Einrichtung des zweiten Faktors.
- Von der Server-Konsole (oder RCON) für einen anderen Operator: `/mcaseserver setup <spieler>`.
- Bei `online-mode=false` sind `setup` und `login` im Spiel gesperrt (UUIDs sind dann fälschbar). Dann nur über die Konsole,
  oder `auth.trustProxyForwardedIdentity` aktivieren, wenn ein Proxy echte UUIDs liefert.

**Befehle**

Befehle werden nur akzeptiert, wenn sie direkt von einem Operator (mindestens `minPermissionLevel`, aus der OP-Liste) oder
von der Konsole bzw. RCON kommen. Befehlsblöcke, Funktionen und `execute`-Ketten werden abgelehnt. Der Basisbefehl ist
ab Stufe 2 sichtbar.

| Befehl | Zweck | Berechtigung |
|---|---|---|
| `/mcaseserver status` | Panel-Status: Adresse, HTTP/HTTPS, Sessions, Operatoren, Mindeststufe, Warnungen | Stufe 4 (Owner) |
| `/mcaseserver setup` | Setup-Link für sich selbst (Einmal-Link, 15 Minuten) | Operator im Spiel, nur bei `online-mode=true` (oder `trustProxyForwardedIdentity`) |
| `/mcaseserver setup <spieler>` | Setup-Link für einen Operator | nur Konsole/RCON |
| `/mcaseserver login` | Einmal-Login-Link (2 Minuten gültig, einmal verwendbar); die Session darf lesen, schreibende Operationen verlangen weiterhin das Passwort | Operator im Spiel; nur bei `auth.allowIngameTokenLogin` und vertrauenswürdiger Identität |
| `/mcaseserver sessions list` | aktive Sessions (ohne IDs) | Operator oder Konsole |
| `/mcaseserver sessions revoke <spieler>` | Sessions eines aktuellen Operators beenden | Operator oder Konsole |
| `/mcaseserver sessions revoke-all` | alle Sessions beenden | Stufe 4 oder Konsole |
| `/mcaseserver totp reset <spieler>` | TOTP eines Operators entfernen | Stufe 4 oder Konsole |
| `/mcaseserver account remove <spieler>` | Zugangsdaten (Passwort, TOTP) eines Operators löschen | Stufe 4 oder Konsole |
| `/mcaseserver reload-tls` | Zertifikat neu laden; gibt den SHA-256-Fingerabdruck aus | Stufe 4 oder Konsole |

Hinweise:

- Die Spielernamen in `sessions revoke`, `totp reset` und `account remove` müssen zu einem **aktuellen** Operator gehören.
  Für bereits entzogene Operatoren gibt es keinen Befehl. Wer Zugangsdaten eines Spielers löschen will, tut das **vor** dem
  `/deop` mit `/mcaseserver account remove <spieler>`. Das gespeicherte Passwort eines früheren Operators gilt sonst
  wieder, sobald er erneut OP wird.
- Wird einem Spieler OP entzogen, sind seine Panel-Sessions sofort ungültig.
- Ein Passwortwechsel, ein TOTP-Reset und das Entfernen des Zugangs beenden alle Sessions des Kontos.
- Jede Session endet beim Neustart des Servers.

## 6. Port, Firewall und Hoster-Panels

Der Standardport ist **8124** (TCP). Er darf nicht der Minecraft-Port sein und nicht mit anderen Diensten kollidieren
(BlueMap 8100, Dynmap 8123, squaremap 8080). Scheitert das Binden des Ports, steht im Log
`MCASeServer: web panel could not be started ...`; der Spielserver läuft weiter.

**Firewall (Linux, Beispiel `ufw`)**

```bash
ufw allow 8124/tcp
```

Eingeschränkt auf eine Adresse:

```bash
ufw allow from 203.0.113.10 to any port 8124 proto tcp
```

Wird das Panel ausschließlich über einen Reverse-Proxy auf demselben Host erreicht, bleibt `bindAddress` bei `127.0.0.1`
und der Port 8124 wird **nicht** in der Firewall geöffnet.

**Hoster-Panels (Pterodactyl, Pelican und ähnliche)**

- Im Hoster-Panel einen **zusätzlichen Port (Allocation)** zuweisen lassen und diesen als `network.port` eintragen.
- `network.bindAddress` muss in der Container-Umgebung `"0.0.0.0"` sein. Eine Bindung an `127.0.0.1` ist von außerhalb des
  Containers nicht erreichbar. Beim Start warnt der Mod dann, dass das Panel auf allen Schnittstellen lauscht.
- Steht ein nginx auf dem Host vor dem Container, ist das Ziel des Proxys das Docker-Bridge-Gateway (bei Pterodactyl
  typischerweise `172.18.0.1:<port>`). Diese Adresse (oder das Netz) gehört in `network.trustedProxies`.
- Ohne eigene Domain ist ein echtes TLS-Zertifikat schwierig. Dann den Port an einen vom Hoster bereitgestellten Proxy oder
  Tunnel hängen oder einen eigenen Reverse-Proxy außerhalb nutzen. `allowInsecureHttp` ist nicht empfohlen.
- Ein selbstsigniertes Zertifikat ist besser als HTTP, verlangt aber eine bewusste Browser-Ausnahme. Den SHA-256-Fingerabdruck
  gibt der Mod beim Start im Log aus (`MCASeServer TLS certificate SHA-256: ...`) und nach `/mcaseserver reload-tls`, damit er beim
  ersten Aufruf verglichen werden kann.
- Das Panel gehört auf eine **eigene Origin** (eigene Subdomain oder eigener Port), nicht auf einen Unterpfad einer Domain mit
  anderen Anwendungen (Cookie mit `Path=/`, siehe [`security.md`](security.md) §15.1).

## 7. TLS

Zwei Wege führen zu HTTPS:

1. **Integriertes TLS.** In der Konfiguration `tls.enabled: true` setzen und entweder `tls.certFile` und `tls.keyFile` (PEM) oder
   `tls.keystoreFile` (PKCS#12, mit `tls.keystorePassword`) angeben. Beispiel:

   ```json
   "tls": {
     "enabled": true,
     "certFile": "config/panel-fullchain.pem",
     "keyFile": "config/panel-key.pem"
   }
   ```

   Die Schlüsseldatei enthält einen privaten Schlüssel: nur dem Server-Benutzer lesbar machen. Nach der Erneuerung des
   Zertifikats (z. B. durch Let’s Encrypt) lädt `/mcaseserver reload-tls` die Dateien neu; neue Verbindungen nutzen sie
   sofort, ein Neustart ist nicht nötig.
2. **Reverse-Proxy mit TLS** (nginx, Caddy). Der Proxy terminiert HTTPS, das Panel bleibt an `127.0.0.1`. Siehe
   [`reverse-proxy.md`](reverse-proxy.md). Das ist für Betreiber mit Domain meist der einfachere Weg.

Der Mod unterstützt nur TLS 1.2 und 1.3 mit den JDK-Standard-Cipher-Suites.

## 8. Erreichbarkeit prüfen

- Lokal: `http://localhost:8124` im Browser auf dem Server selbst (oder über einen SSH-Tunnel, z. B.
  `ssh -L 8124:127.0.0.1:8124 benutzer@server`). Die Anmeldeseite muss erscheinen.
- Entfernt: `https://panel.example.com` (mit `publicBaseUrl` und Proxy) bzw. `https://<adresse>:<port>` mit integriertem TLS und
  passendem `publicBaseUrl` oder `allowedHosts`.
- Meldet die Seite „HTTPS erforderlich“ oder der Server `421`/`403`, hilft die Fehlertabelle in
  [`reverse-proxy.md`](reverse-proxy.md) §6.

## 9. Updates

1. **Vorher:** Offene Aufträge abwarten. In der Seitenleiste „Für den Serverstart vorgemerkt“ (oder `GET /api/ops/scheduled`)
   prüfen, ob vorgemerkte Schreibvorgänge existieren: Sie werden beim **nächsten Start** ausgeführt, auch mit der neuen
   Mod-Version. Nicht mehr gewünschte Einträge vorher abbrechen (siehe [`operation.md`](operation.md)).
2. Den Server stoppen.
3. **Backup anlegen:** Weltordner, `mcaseserver/` und `config/` (siehe [`backup.md`](backup.md)).
4. Die alte JAR-Datei in `mods/` durch die neue ersetzen (nicht beide gleichzeitig liegen lassen). Die Fabric API nur
   austauschen, wenn die neue Mod-Version das verlangt.
5. Den Server starten und das Log prüfen: Meldungen mit `MCASeServer config:` weisen auf neue, unbekannte oder ungültige
   Konfigurationsschlüssel hin; Zeilen mit `MCASeServer RECOVERY` auf unterbrochene Schreibvorgänge.
6. Ein Änderungsprotokoll mit Hinweisen zu Konfigurationsänderungen zwischen den Versionen gibt es noch nicht; der Abgleich
   der Datei mit Abschnitt 4.1 ersetzt es.

Sessions gehen bei jedem Neustart verloren, die Konten (`mcaseserver/accounts.json`) bleiben erhalten.

## 10. Dateien und Verzeichnisse

| Pfad | Inhalt |
|---|---|
| `config/mcaseserver.json` | Konfiguration |
| `mcaseserver/accounts.json` | Konten: Passwort-Hashes (Argon2id), TOTP-Secrets. **Vertraulich.** |
| `mcaseserver/jobs/` | Ergebnisse von Schreibaufträgen (`<id>.json`), `jobs.retentionDays` |
| `mcaseserver/exports/` | ZIP- und PNG-Exporte samt `<id>.owner` |
| `mcaseserver/uploads/` | Uploads (werden beim Start gelöscht) |
| `mcaseserver/scripts/` | Kopien benutzter Groovy-Skripte (`<sha256>.txt`) |
| `mcaseserver/state/maintenance.json` | Wartungsmarker (nur während einer Schreiboperation) |
| `mcaseserver/state/pending/` | Für den nächsten Serverstart vorgemerkte Schreibvorgänge |
| `<Welt>/mcaseserver-journal/` | Journal der Schreibtransaktionen (liegt im Weltordner) |
| `logs/mcaseserver-audit-YYYY-MM-DD.log` | Audit-Log, eine Datei pro UTC-Tag |

Der Kachel-Cache liegt ausschließlich im Arbeitsspeicher.
