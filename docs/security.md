# MCASeServer – Sicherheitskonzept und Bedrohungsmodell

Status: **Phase 0 – Entscheidungen vom 26.10.2026 eingearbeitet, Gesamtfreigabe ausstehend**. Umsetzungsstand der Maßnahmen:
**Phase 9 von 9 abgeschlossen (Release-Kandidat)**. Die Abschnitte nennen, was im Code steht und was offen ist; die in Phase 9
nachgezogenen Härtungen fasst §8a zusammen, die Ergebnisse der Angriffsprobe am echten Server stehen in §17.

Betriebsanleitungen: [`installation.md`](installation.md), [`reverse-proxy.md`](reverse-proxy.md), [`backup.md`](backup.md),
[`operation.md`](operation.md).

Das Web-Panel ist aus dem Internet erreichbar und kann Weltdaten unwiderruflich zerstören. Es wird deshalb als
Hochrisiko-Angriffsfläche behandelt. Grundsatz: **Im Zweifel verweigern.** Jede Funktion ist standardmäßig so
konfiguriert, dass ein Fehlbetrieb nicht zu Datenverlust oder unautorisiertem Zugriff führt.

---

## 1. Schutzziele

| Ziel | Bedeutung |
|---|---|
| Integrität der Welt | Kein unautorisiertes oder halb ausgeführtes Schreiben in Region-, Entity-, POI-Dateien. |
| Verfügbarkeit des Spielservers | Panel darf Tick-Thread nie blockieren, Server nie abstürzen lassen, keinen Speicher/CPU erschöpfen. |
| Vertraulichkeit | Weltdaten (Basen, Koordinaten, Inventare) nur für berechtigte Operatoren sichtbar. Keine Account-Enumeration. |
| Nachvollziehbarkeit | Jede Anmeldung, jeder Fehlversuch, jede schreibende Aktion ist im Audit-Log zuordenbar. |
| Host-Isolation | OP-Status im Spiel ist **kein** Shell-Zugang zum Host. Das Panel darf keine Code-Ausführung oder beliebigen Dateizugriff auf dem Host ermöglichen. |

## 2. Assets

1. Weltdaten: `dimensions/<ns>/<dim>/{region,entities,poi}/*.mca`, externe `c.<x>.<z>.mcc`, `level.dat`.
2. Zugangsdaten: Passwort-Hashes, TOTP-Secrets, Setup-/Login-Tokens, Session-IDs, CSRF-Tokens.
3. Server-Verfügbarkeit (TPS, RAM, Datei-Handles, Threads).
4. Audit-Log.
5. TLS-Schlüssel (`tls.keyFile`).
6. Host-Dateisystem außerhalb der Welt (darf nie erreichbar sein).

## 3. Akteure und Vertrauensgrenzen

| Akteur | Vertrauen |
|---|---|
| Anonymer Internet-Client | Nicht vertrauenswürdig. Sieht nur Login-Seite und statische Assets. |
| Spieler ohne OP | Nicht vertrauenswürdig. Gleich wie anonym; kein Hinweis, ob ein Konto existiert. |
| Operator (Level ≥ `auth.minPermissionLevel`) mit eingerichtetem Zugang | Vertrauenswürdig für Lesen; für Schreiben nur nach Step-up und Backup-Bestätigung. |
| Ehemaliger Operator | Nicht vertrauenswürdig ab Sekunde des Entzugs; alle Sessions sofort ungültig. |
| Server-Konsole / Host-Admin | Voll vertrauenswürdig (hat ohnehin Dateizugriff). |
| Reverse-Proxy | Nur vertrauenswürdig, wenn Quell-IP in `network.trustedProxies`. |
| Hochgeladene Dateien, fremde Region-/NBT-Daten, auch eigene Weltdateien | **Nicht vertrauenswürdige Eingabe**, defensiv geparst. |

Vertrauensgrenzen: (a) Netzwerk zu Webserver, (b) Webserver zu Fabric-Integration (Server-Thread), (c) Mod zu Dateisystem,
(d) Parser zu Rohdaten.

## 4. Angriffsfläche

- TCP-Port des Panels (HTTP oder HTTPS, optional hinter Proxy).
- Statische Assets (`/assets/*`), Login-/Setup-Endpunkte, JSON-API (`/api/*`). Der Auftragsfortschritt kommt per Polling (`GET /api/jobs`), es gibt keinen Event-Stream.
- Datei-Uploads (Stand Phase 9: ZIP-Archive als Import-Quelle über `/api/uploads/*`). Selektions-CSV und `overlays.json`
  werden im Browser gelesen und geschrieben, nicht hochgeladen; der Server erhält Overlay-Definitionen nur als Parameter einzelner Requests.
- Download-Route für Export-Archive und Bilder (`GET /api/exports/download`) und Ergebnisablage von Filterläufen (`/api/filter/*`).
- Lesende Routen für Karte, Overlays und Editor: `/api/tile`, `/api/overview`, `/api/overlay`, `/api/overlay/values`, `/api/chunk`.
- `POST /api/image-export` (Bild-Export als Lesejob) und der Plantyp `edit-chunk` von `POST /api/ops/plan` (Chunk-/NBT-Editor, vom
  Client gelieferte NBT-Daten).
- `GET /api/ops/scheduled` und `POST /api/ops/scheduled/cancel` (für den nächsten Serverstart vorgemerkte Schreibvorgänge) sowie der Modus
  `restart` von `POST /api/ops/execute`.
- Ingame-/Konsolen-Befehle `/mcaseserver ...`.
- Konfigurationsdatei `config/mcaseserver.json` und Datenverzeichnis `mcaseserver/`.

## 5. Authentifizierung

### 5.1 Berechtigung = aktueller OP-Status

- Zugang hat nur, wer **in diesem Moment** in der OP-Liste steht und mindestens `auth.minPermissionLevel` hat
  (Standard **4**, konfigurierbar 1–4).
- Die OP-Liste (`ServerOpList`, eine `StoredUserList` auf `HashMap`-Basis) ist **nicht threadsicher**. Web-Threads lesen sie
  deshalb nie direkt. Stattdessen pflegt die Fabric-Integration einen **unveränderlichen Snapshot** (`OpSnapshot`:
  UUID zu Permission-Level), der per `volatile`-Referenz veröffentlicht wird:
  - sofort aktualisiert durch Mixins auf `PlayerList#op`, `PlayerList#deop` und `StoredUserList#add/remove/clear/load`
    (gefiltert auf die OP-Liste; deckt `/op`, `/deop` und Neuladen der `ops.json` ab, denn `load()` schreibt direkt
    in die interne Map),
  - zusätzlich jede Sekunde auf dem Server-Thread neu aufgebaut (Absicherung gegen übersehene Pfade).
- **Jeder** authentifizierte Request prüft den Snapshot. Fehlt die UUID oder ist das Level zu niedrig: Session wird
  gelöscht, Antwort `401`, Audit-Eintrag `session.revoked` mit `reason=op_lost`.
- Bei Entzug über die Mixins werden alle Sessions des Accounts aktiv invalidiert.
- Gespeicherte Zugangsdaten bleiben beim Entzug erhalten: Wird ein Spieler später erneut OP, gilt sein altes Passwort
  wieder (neue Sessions braucht er trotzdem). Wer das nicht will, entfernt den Zugang **vor** dem Deop mit
  `/mcaseserver account remove <spieler>`. Für bereits entzogene Operatoren gibt es **keinen** Befehl (die Befehle lösen den Namen
  nur über die aktuelle OP-Liste auf; ein UUID-Argument wurde nicht umgesetzt).
  Ein laufender **Schreibjob** prüft vor dem Betreten der Wartung erneut, ob der Operator noch berechtigt ist, und endet sonst ohne
  Änderung; nach dem Betreten wird er zu Ende geführt (Abbruch nur zwischen Regionen, nie innerhalb einer Transaktion). Bereits
  laufende **Lesejobs** werden beim Entzug nicht abgebrochen, sondern laufen zu Ende (begrenzt durch die Kontingente aus §8). Für den
  nächsten Start vorgemerkte Schreibvorgänge prüfen den Operator-Status erneut (§5.8a).
- Im 26.3-Quellcode bestätigt (Phase 1): `PlayerList#op(NameAndId, Optional<LevelBasedPermissionSet>, Optional<Boolean>)`,
  `#deop(NameAndId)`, `#isOp(NameAndId)`; `StoredUserList` nutzt eine ungesicherte `HashMap`; `DedicatedPlayerList`
  ruft `getOps().load()`.

### 5.2 Zugang einrichten (einmalig, im Spiel oder über die Konsole)

Das Passwort wird **nie** als Befehlsargument übergeben. Befehlsargumente landen in Konsolen-Logs, im OP-Feedback an andere
Operatoren und in Chat-Report-Daten.

Ablauf:
1. OP führt `/mcaseserver setup` aus (für sich selbst), oder die Konsole führt `/mcaseserver setup <spieler>` aus
   (nur für Spieler, die OP mit ausreichendem Level sind).
2. Der Mod erzeugt ein **Setup-Token** (256 Bit aus `SecureRandom`), speichert nur dessen SHA-256-Hash, gültig
   **15 Minuten**, **einmal verwendbar**, gebunden an die Spieler-UUID.
3. Ausgabe als klickbarer Link `<publicBaseUrl>/setup#t=<token>` **nur an den ausführenden Spieler**
   (direkte Systemnachricht, kein Broadcast an andere OPs). Das Token steht im **Fragment** (`#`): Browser senden Fragmente
   nicht an Server oder Proxys, sie erscheinen also nicht in Access-Logs.
4. Die Setup-Seite liest das Fragment per JavaScript, entfernt es sofort aus der Adresszeile (`history.replaceState`) und
   sendet es per `POST` zusammen mit dem neuen Passwort.
5. Optional (oder erzwungen bei `auth.requireTotp`) folgt die TOTP-Einrichtung (Abschnitt 5.4).
6. Erneutes `setup` erzeugt ein neues Token und invalidiert alte Tokens. Ein Passwortwechsel invalidiert **alle**
   Sessions des Accounts.

**Offline-Modus und Proxy-Netzwerke (Velocity, BungeeCord):** Bei `online-mode=false` werden UUIDs aus dem Namen
abgeleitet. Wer sich mit dem Namen eines OPs verbindet, ist für den Server dieser OP und könnte `/mcaseserver setup`
ausführen. Deshalb:
- Ist `online-mode=false`, ist `setup` und `login` **nur über die Server-Konsole** möglich; Ingame-Aufrufe werden
  abgelehnt. Beim Start erscheint eine Warnung.
- Hinter einem Proxy mit korrekt konfigurierter Weiterleitung (Velocity „modern forwarding“) sind die UUIDs echt. Ob
  das zuverlässig erkannt werden kann, wurde nicht geprüft; deshalb gilt die Konsolen-Regel auch dort, sofern
  `online-mode=false`. Die Option `auth.trustProxyForwardedIdentity` (Standard `false`) hebt die Sperre bewusst auf: Mit ihr sind
  `setup` und `login` im Spiel auch bei `online-mode=false` erlaubt. Sie darf nur gesetzt werden, wenn der vorgeschaltete Proxy
  echte UUIDs garantiert.

Restrisiko: Bei Ausführung über die Konsole steht der Link im Konsolen-Log. Wer das Konsolen-Log lesen kann, hat in der
Regel ohnehin Host-Zugriff. Kurze Gültigkeit und Einmalverwendung begrenzen das Risiko; die Einlösung wird im Audit-Log
und als Ingame-Meldung an den Kontoinhaber protokolliert.

### 5.3 Passwörter

- Hash: **Argon2id** (Bouncy Castle Lightweight-API `Argon2BytesGenerator`, geshaded und relokiert, nie als JCE-Provider
  registriert), Salt 16 Byte pro Hash, Standardparameter
  `m = 64 MiB, t = 3, p = 1` (über OWASP-Minimum), konfigurierbar. Parameter werden mit dem Hash gespeichert
  (PHC-String), damit spätere Anhebung möglich ist (Rehash beim nächsten Login).
- Gleichzeitige Hash-Berechnungen begrenzt (Semaphore, 2), damit Login-Fluten keinen Speicher erschöpfen. Wer keinen Platz bekommt,
  wartet höchstens **500 ms** und erhält dann `503 busy`.
- Richtlinie nach NIST SP 800-63B: Länge 12–128 Zeichen, keine Kompositionsregeln, nicht gleich dem Spielernamen.
  Obergrenze schützt vor Hash-DoS.
- Speicherung in `mcaseserver/accounts.json` (UUID, letzter bekannter Name, PHC-Hash, TOTP-Daten, Zeitstempel).
  Datei wird atomar geschrieben (Temp-Datei, `fsync`, Move). Auf POSIX-Systemen Dateirechte `600`.
- Klartext-Passwörter existieren nur kurz im Request-Puffer (`char[]`/`byte[]`, nach Verwendung überschrieben,
  soweit die JVM das zulässt). Sie werden nie geloggt, nie in Exceptions aufgenommen und nie an den Client zurückgegeben.

### 5.4 TOTP (zweiter Faktor)

- RFC 6238, HMAC-SHA1, 6 Ziffern, 30 s, Toleranz ±1 Zeitschritt.
- **Replay-Schutz:** zuletzt akzeptierter Zeitschritt wird gespeichert; gleicher oder älterer Schritt wird abgelehnt.
- Einrichtung zeigt QR-Code (serverseitig als SVG erzeugt, keine externe Bibliothek im Browser, kein Drittanbieter) und
  den Base32-Schlüssel. Aktivierung erst nach erfolgreicher Eingabe eines gültigen Codes.
- `auth.requireTotp` (Standard `false`, **empfohlen `true`**): ohne eingerichtetes TOTP ist dann kein Login möglich,
  nur die Einrichtung über einen Setup-Link.
- Zurücksetzen nur über Konsole/OP-Befehl `/mcaseserver totp reset <spieler>`.

### 5.5 Login im Browser

- Eingaben: Minecraft-Name, Passwort, ggf. TOTP-Code.
- Name wird über den OP-Snapshot auf die UUID abgebildet. Unbekannter Name, kein OP, kein Passwort, falsches Passwort,
  falscher TOTP-Code oder gesperrtes Konto liefern **dieselbe** Antwort (`Anmeldung fehlgeschlagen`) mit **gleicher
  Laufzeit**: für unbekannte Konten wird gegen einen Dummy-Hash mit gleichen Parametern verifiziert.
- TOTP wird im selben Request geprüft, damit die Antwort nicht verrät, ob das Passwort stimmte.
- Erfolgreicher Login erzeugt eine **neue** Session-ID (Schutz gegen Session-Fixation; vom Client mitgebrachte IDs werden
  nie übernommen).

### 5.6 Einmal-Login über Ingame-Befehl (optional)

- `/mcaseserver login` (nur für online anwesende OPs, `auth.allowIngameTokenLogin`, Standard `true`).
- Token 256 Bit, **2 Minuten** gültig, einmal verwendbar, Fragment-Link wie beim Setup, Einlösung per `POST`.
- Eine so erzeugte Session darf **lesen**. Schreibende Operationen verlangen trotzdem Step-up mit Passwort
  (und TOTP, falls eingerichtet). Konten ohne Passwort können daher nicht schreiben.
- **Restrisiko (bewusst):** Setup-Link und Einmal-Login erzeugen eine Session **ohne TOTP-Code**; wer im Spiel die OP-Rechte des Kontos
  kontrolliert, hat damit auch Lesezugriff auf das Panel. Mit `auth.requireTotp` und ohne eingerichtetes TOTP ist diese Session
  eingeschränkt (nur Einrichtung), bei bereits eingerichtetem TOTP aber voll lesefähig. Schreiben bleibt durch Passwort und TOTP-Code im
  Ausführen-Request geschützt, sofern TOTP eingerichtet ist. `auth.allowIngameTokenLogin: false` schließt nur den Weg über `/mcaseserver login`.
  Der Weg über `/mcaseserver setup` bleibt für jeden berechtigten Operator im Spiel (bei `online-mode=true`) offen und lässt sich nicht
  abschalten; ein Setup ersetzt zudem das Passwort des Kontos und beendet dessen andere Sessions. Wer das nicht hinnehmen will, richtet für alle
  Operatoren TOTP ein (`auth.requireTotp: true`) und vertraut die OP-Vergabe im Spiel nur zuverlässigen Personen.

### 5.7 Sessions

- Session-ID: 256 Bit aus `SecureRandom`, Base64url. Serverseitig wird nur der SHA-256-Hash gespeichert, Vergleich in
  konstanter Zeit.
- Ausschließlich serverseitige Verwaltung im Speicher. **Neustart des Servers invalidiert alle Sessions.**
- Lebensdauer: absolut `sessions.maxLifetimeMinutes` (Standard 480), Idle-Timeout `sessions.idleTimeoutMinutes`
  (Standard 30).
- Höchstens `sessions.maxPerAccount` gleichzeitige Sessions (Standard 3); bei Überschreitung wird die älteste beendet.
- Ungültig bei: Logout, Passwortwechsel, TOTP-Reset, OP-Entzug, `/mcaseserver sessions revoke <spieler>`,
  `/mcaseserver sessions revoke-all`, Serverstart.
- Cookie: `__Host-mcase_session`, `Secure`, `HttpOnly`, `SameSite=Strict`, `Path=/`, ohne `Domain`, ohne
  `Max-Age` (Session-Cookie). Das Präfix `__Host-` verhindert Überschreiben durch Subdomains.
  Bei Zugriff über `http://localhost` akzeptieren aktuelle Browser `Secure`-Cookies, da `localhost` als sicherer
  Kontext gilt. Nur bei aktivem `allowInsecureHttp` über Nicht-Loopback wird ein Cookie ohne `Secure` gesetzt
  (mit Warnung, siehe 6.3).
- Sessions sind an keine IP gebunden (Mobilfunk wechselt IPs), aber IP- und User-Agent-Wechsel werden im Audit-Log
  vermerkt.

### 5.8 Step-up und Bestätigung für schreibende Operationen

Stand Phase 9: umgesetzt für **Löschen, Ändern, Defragmentieren, Swap, Import und Chunk bearbeiten** (Plantyp `delete`, `change`,
`defragment`, `swap`, `import`, `edit-chunk`); alle laufen durch denselben Ablauf. Auch der Chunk-/NBT-Editor schreibt nur über
diesen Ablauf: Es gibt keinen Schreibweg an Step-up, Backup-Bestätigung und Wartungsmodus vorbei. Der **Export** (ZIP und Bild) schreibt nicht in die Welt und verlangt
kein Step-up (wohl aber Session und CSRF-Token). Jede schreibende Operation läuft in zwei Schritten:
1. `POST /api/ops/plan` (Typ, Dimension, Selektion als Base64-Binärformat oder `filterResultId`; bei `import` die Quelle als
   andere Dimension oder Upload, dieselbe Dimension wird abgelehnt; bei `edit-chunk` statt der Selektion ein Chunk mit den Teil-Hashes
   und den neuen Teilen, siehe §9b): Der Server startet einen Lesejob, der
   die exakte Wirkung berechnet (Chunks je Region- und Entities-/POI-Datei, gelöschte und neu geschriebene Dateien,
   übersprungene Problemregionen), und schreibt dabei nichts. Der Plan liegt nur im Speicher und ist **gebunden an
   Account und Session**, **10 Minuten gültig** und **einmal verwendbar**. Pro Account sind höchstens 2 Pläne offen, insgesamt
   höchstens 8 (Speicherschutz). `GET /api/ops/status` liefert `writesEnabled`, `blockedReason` und `planTtlSeconds`.
2. Die UI zeigt die Zusammenfassung (Anzahl Chunks/Regionen, Dimension, Folgen, Spieler-Kick, Wartung) und eine deutlich
   sichtbare **Backup-Empfehlung** mit Pflicht-Checkbox „Ich habe ein aktuelles Backup dieser Welt“.
3. `POST /api/ops/execute` mit `planId`, `backupConfirmed: true`, **Passwort** und ggf. **TOTP-Code**. Der Step-up wird
   **in genau diesem Request frisch geprüft**: Eine frühere Passwortbestätigung (auch `POST /api/auth/step-up`) zählt für
   Schreiboperationen nicht. Die Prüfung ist ratenbegrenzt, aber getrennt vom Login: eigener Schlüssel je Konto (`step-up:<uuid>`)
   und Client-Adresse, **ohne** globale Sperre des Namens, damit Fremde die Bestätigungen eines Operators nicht blockieren können.
   Erst danach startet der Schreibjob.
4. Der Schreibjob prüft vor dem Betreten der Wartung erneut, dass der Operator noch OP mit dem Mindestlevel ist und dass der
   Job nicht abgebrochen wurde (ein abgebrochener Job kickt niemanden). Abbrüche wirken zwischen den Regionen, nie
   innerhalb einer Transaktion.

Die Option `auth.stepUpGraceMinutes` (Standard 0) ist für Schreiboperationen **nicht wirksam**: Jede Ausführung verlangt das
Passwort. Sie bestimmt allein das Fenster, in dem eine Passwortbestätigung (`POST /api/auth/step-up`) für die **Groovy-Skripte** (§11)
gilt; wirksam sind mindestens 2 Minuten (`max(2, Wert)`, der Standard 0 ergibt also 2 Minuten). Die Backup-Bestätigung bleibt immer Pflicht.

**Schreiben ist gesperrt**, solange eine Recovery beim Start `UNRESOLVED` meldete oder eine Transaktion mit `failed`
endete (bis zum Neustart; `GET /api/ops/status` meldet `writesEnabled: false` mit Grund, das Panel zeigt ein Banner, `POST /api/ops/plan` und `/execute` antworten `409 writes_blocked`).

### 5.8a Vormerken für den nächsten Serverstart (Variante C, Phase 9)

`POST /api/ops/execute` mit `"mode": "restart"` merkt die bestätigte Operation vor, statt sie sofort auszuführen. Alle Prüfungen
des Ausführens bleiben bestehen: Plan (gebunden an Konto und Session), Backup-Bestätigung, **frisches Passwort und TOTP-Code im selben
Request**. Die Modusprüfung (`restart_not_supported` bei Upload-Quelle oder fehlendem Antrag, `too_many_scheduled` ab 8 Vormerkungen)
erfolgt vor der Passwortprüfung. Gespeichert wird nur eine feste Liste von Feldern je Operation (Selektion, Felder, Offsets usw.; ein
Filterergebnis wird durch die zugehörige Selektion ersetzt), in `mcaseserver/state/pending/<id>.json` (24 Hex-Zeichen). Audit:
`ops.scheduled`, beim Abbrechen `ops.scheduled.cancel`, beim Start `ops.scheduled.result`.

Beim Start (`SERVER_STARTING`, nach der Recovery, **vor** dem Laden einer Welt) wird jede Vormerkung nur ausgeführt, wenn

- die Recovery nichts Ungelöstes hinterließ, die Konfiguration gültig und das Panel aktiviert ist und `accounts.json` lesbar ist
  (sonst bleiben die Vormerkungen liegen bzw. werden nicht angewendet),
- der bestätigende Operator laut `ops.json` weiterhin die Mindeststufe hat, ein Passwort besitzt und der Versionsstand seiner Zugangsdaten
  (steigt bei jedem Passwort-/TOTP-Wechsel) unverändert ist (sonst `not_authorized`),
- die Dimension ein strenger Bezeichner ist, dessen Ordner **innerhalb von `dimensions/`** der Welt liegt,
- die Neuplanung dieselbe Chunkzahl je Einheit ergibt wie bestätigt (sonst `changed_since_plan`).

Die Datei wird vor der ersten Transaktion nach `.running` umbenannt; ein gefundenes `.running` wird als `interrupted` gemeldet und nie
ein zweites Mal ausgeführt. Das Ergebnis erscheint als fertiger Auftrag mit dem Besitzer „Neustart“. Am echten Server geprüft: Eine Vormerkung
wurde beim Start angewendet; nach einem zwischenzeitlichen Deop des Operators wurde sie nicht angewendet.

Grenzen: Jeder Operator sieht alle Vormerkungen und kann **jede** abbrechen (Sicherheitsventil, gewollt). Ein Skript in einer vorgemerkten
Feldänderung wird beim Start nur mit aktivem `features.unsafeScripts` kompiliert; die Passwortbestätigung für das Skript erfolgte beim Planen.

## 6. Transport

### 6.1 TLS

- Integrierte TLS-Unterstützung: Zertifikatskette und privater Schlüssel aus PEM-Dateien (`tls.certFile`, `tls.keyFile`),
  optional PKCS#12 (`tls.keystoreFile`). Nur TLS 1.2 und 1.3, JDK-Standard-Cipher ohne veraltete Suiten.
- Neuladen des Zertifikats ohne Neustart über `/mcaseserver reload-tls` (für Let’s-Encrypt-Erneuerung).
- Bei HTTPS: `Strict-Transport-Security: max-age=31536000` (ohne `includeSubDomains` und `preload` als Standard, da das
  Panel oft auf einer geteilten Domain läuft; konfigurierbar).

### 6.2 Reverse-Proxy

- `X-Forwarded-For` und `X-Forwarded-Proto` werden **nur** ausgewertet, wenn die direkte Gegenstelle in
  `network.trustedProxies` (IP/CIDR-Liste, Standard leer) liegt. `X-Forwarded-Host` und `Forwarded` (RFC 7239) werden
  nicht ausgewertet; ihr Vorhandensein zählt aber als Hinweis auf einen Proxy (kein Loopback-Sonderfall).
- Client-IP = die rechteste Adresse in `X-Forwarded-For`, die **nicht** selbst ein vertrauenswürdiger Proxy ist.
- Ein Request gilt als „sicher“, wenn er direkt über TLS kam oder ein vertrauenswürdiger Proxy `https` meldet.
- Ohne vertrauenswürdige Proxys werden diese Header ignoriert (und protokolliert, falls vorhanden).

### 6.3 Unverschlüsseltes HTTP

- Login, Setup, Token-Login und alle authentifizierten Endpunkte werden über unsicheres HTTP **verweigert**, außer
  **alle** folgenden Bedingungen gelten:
  - die direkte Gegenstelle ist Loopback (`127.0.0.0/8`, `::1`),
  - kein Proxy-Header (`X-Forwarded-*`, `Forwarded`) ist vorhanden,
  - bei `POST` ist der `Origin`-Header selbst eine Loopback-Origin (`http://localhost:<port>`, `http://127.0.0.1:<port>`,
    `http://[::1]:<port>`). Ein entfernter Browser kann seine Origin nicht fälschen.
- Hintergrund: Ein Reverse-Proxy auf demselben Host ohne `proxy_set_header` sendet keine Weiterleitungs-Header und setzt
  `Host: 127.0.0.1:<port>`. Ohne Origin-Prüfung sähe jeder externe Request lokal aus (HTTP-Login erlaubt, alle Clients in
  einem Rate-Limit-Topf, Aussperren des Admins möglich).
- Kommen Weiterleitungs-Header von einer Loopback-Gegenstelle, die **nicht** in `trustedProxies` steht, wird laut
  gewarnt (Log und UI): „Reverse-Proxy erkannt, aber nicht als vertrauenswürdig konfiguriert“.
- Stattdessen wird eine statische Hinweisseite ausgeliefert, die erklärt, wie HTTPS eingerichtet wird.
- `network.allowInsecureHttp: true` erlaubt es trotzdem. Dann: Warnung beim Start im Log (WARN, mehrzeilig), dauerhafter
  roter Hinweisbalken in der UI, Audit-Eintrag bei jedem Login.

## 7. Web-Härtung

| Maßnahme | Umsetzung |
|---|---|
| CSRF | `SameSite=Strict` **plus** Synchronizer-Token pro Session im Header `X-CSRF-Token` für alle zustandsändernden Requests, **plus** Origin-Prüfung. API akzeptiert nur `application/json` (keine Formular-Posts); Uploads nur mit Token-Header. |
| Origin-Prüfung | `Origin` (ersatzweise `Referer`) muss exakt einer erlaubten Origin entsprechen (aus `network.publicBaseUrl` und `network.allowedHosts`), und das Schema muss zur tatsächlichen Verbindung passen. Fehlt beides bei zustandsändernden Requests: Ablehnung (`403 origin_rejected`). |
| Fetch-Metadaten | Anfragen an `/api/` mit `Sec-Fetch-Site: cross-site` oder `same-site` werden mit `403 cross_site_request` abgewiesen (Phase 9). Das deckt Lesezugriffe von fremden Seiten und Nachbar-Subdomains ab; `same-origin` und `none` bleiben erlaubt. |
| Host-Prüfung (DNS-Rebinding) | `Host` muss in der Allowlist stehen (`publicBaseUrl`, `allowedHosts`, bei Loopback zusätzlich `localhost`, `127.0.0.1`, `[::1]`). Sonst `421`. |
| CSP | `default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; worker-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'`. Kein Inline-Script, kein `eval`. |
| Weitere Header | `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `Cross-Origin-Opener-Policy: same-origin`, `Cross-Origin-Resource-Policy: same-origin`, `Permissions-Policy` (alles aus), `X-Frame-Options: DENY`, `Cache-Control: no-store` für API und HTML. |
| SSE | **Nicht umgesetzt.** Der Auftragsfortschritt wird per Polling abgefragt (`GET /api/jobs`, siehe architecture.md §10); es gibt keinen Stream. Die ursprünglich geplanten Muster (Queue je Client, Streams je Session) entfallen damit. |
| Fehlerseiten | Keine Stacktraces, keine Versionsangaben, kein `Server`-Header mit Version. |
| Konstantzeit | Alle Token- und Hash-Vergleiche mit `MessageDigest.isEqual`. |
| Zufall | Ausschließlich `SecureRandom` (Standard-Provider), nie `Random`/`Math.random`. |
| XSS | UI setzt Texte nur über `textContent`; NBT-Strings, Spielernamen, Dateinamen gelten als nicht vertrauenswürdig. |

## 8. Angriffsschutz und Ressourcenlimits

| Bereich | Standard (konfigurierbar) |
|---|---|
| Login pro IP | Token-Bucket 5 Versuche/Minute (`rateLimits.loginPerIpPerMinute`), danach exponentielle Verzögerung bis 15 min Sperre. IPv6-Clients werden je /64 gezählt. Der Eimer gilt auch für Setup-/Token-Einlösung und Passwortbestätigungen. |
| Login pro Konto | Nach 5 Fehlversuchen progressive Verzögerung (1, 2, 4 … bis 15 min) **pro Konto-IP-Kombination**, zusätzlich globale Kontodrosselung (ab 50 Fehlversuchen je Name und Stunde 1 Minute Verzögerung für alle). Keine harte Dauersperre (sonst kann ein Angreifer den Admin aussperren). Die Passwortbestätigung (Step-up) hat einen **eigenen** Schlüssel und keine globale Namenssperre. |
| Verbindungen | max. 128 gesamt (`rateLimits.maxConnections`), 16 pro Gegenstelle (`rateLimits.maxConnectionsPerIp`); IPv6 wird je /64 gezählt. Hinter einem Proxy ist die Gegenstelle der Proxy (siehe `reverse-proxy.md`). |
| Request-Header | max. 16 KiB, max. 100 Header. |
| Request-Body JSON | max. 256 KiB. Ausnahmen (genau fünf Routen): `POST /api/ops/plan` (Selektion als Base64-Binärformat; beim Plantyp `edit-chunk` die neuen NBT-Teile als JSON-String), `POST /api/export`, `POST /api/image-export`, `POST /api/filter/run` (jeweils Selektion als Base64-Binärformat) und `POST /api/uploads/chunk` (Upload-Teil, Base64) bis 4 MiB + 64 KiB. Davon höchstens 2 große Bodies gleichzeitig, weitere Anfragen erhalten `503`. Seit Phase 9 gilt: Ein Slot für einen großen Body wird **nur mit einer gültigen Session** (Cookie einer lebenden Session) vergeben, anonyme Anfragen erhalten `401`, und jede Client-Adresse belegt höchstens **einen** Slot (ausgenommen Loopback und `trustedProxies`). Der Slot wird freigegeben, sobald die Verbindung alle wartenden Anfragen beantwortet hat. 4 MiB Base64 entsprechen rund 22 000 teilweise gewählten Regionen (oder rund 300 000 vollständig gewählten) und liegen damit unter dem Regionslimit von 100 000 für teilweise Selektionen. Restrisiko: Hinter einem Proxy teilen sich alle Nutzer die zwei Slots; ein angemeldeter Operator kann sie vorübergehend belegen. |
| Pipelining | Anfragen werden strikt nacheinander beantwortet; je Verbindung höchstens 8 wartende Anfragen und höchstens 1 MiB wartende Body-Bytes (Phase 9), sonst wird die Verbindung geschlossen. |
| Uploads | Siehe §9a. Nur authentifiziert und mit CSRF-Token; kein Multipart, sondern JSON-Teile (Base64, höchstens 3 MiB dekodiert) lückenlos in Reihenfolge; Gesamtgröße höchstens `limits.maxUploadBytes` (Standard 1 GiB, einstellbar 1 MiB bis 16 GiB); höchstens 2 aktive und 4 behaltene Uploads pro Account; Speicherplatz-Prüfung vorab. |
| Chunk-Editor | Lesen (`GET /api/chunk`): Koordinaten auf `ChunkCoord.MIN`..`MAX` begrenzt, Chunk höchstens `limits.maxChunkBytes`, `503` während einer Schreiboperation. Schreiben (`edit-chunk`): NBT als JSON-String im Plan-Body (höchstens ca. 4 MiB, das Frontend warnt ab 3,5 MiB und blockiert darüber), JSON-Verschachtelung bis 4096, danach `NbtJson`-Limits (siehe §10). |
| Overlays | `GET /api/overlay` und `/values`: Definition als Query-Parameter (Header höchstens 16 KiB); Typ, Grenzen, Farbton (0–1), Zeitzone und Daten werden vor jeder Verarbeitung geprüft (ungültig: `400 bad_overlay`); höchstens 256 Blocknamen à 256 Zeichen, `Path` höchstens 1024 Zeichen und 32 Elemente. Overlay-Kacheln laufen über Render-Pool, MSPT-Pause und Lese-Gate wie Karten-Kacheln (`503` bei Schreibsperre oder Auslastung). `overlays.json` (Import im Browser): höchstens 1 MiB, 256 Overlays. |
| Bild-Export | Job `image`: höchstens 2^30 Pixel (1 Gpx), vor dem ersten geschriebenen Byte geprüft; Bild wird bandweise gestreamt (Speicher = ein Band, nie das ganze Bild); `limits.maxExportBytes` begrenzt die PNG-Größe (Abbruch beim Überschreiten); Aufbewahrung wie beim ZIP-Export (`jobs.exportRetentionHours`); eine Platzprüfung wie beim ZIP-Export gibt es für Bilder nicht; Maßstab nur 1, 2, 4, 8, 16. |
| Export | `limits.maxExportBytes` (Standard 8 GiB, einstellbar 1 MiB bis 1 TiB) je Archiv; freier Platz von mindestens 512 MiB wird vor jeder Region geprüft; Archive werden nach `jobs.exportRetentionHours` (Standard 24) gelöscht. Höchstens 8 Exporte je Account (ZIP und Bild; wartende und laufende zählen mit, `429 too_many_exports`). Der Download ist an den erzeugenden Account gebunden. |
| Filter-Ergebnisse | Nur im Speicher: höchstens 8 je Account, 32 insgesamt, 30 Minuten; an den Account gebunden. Filtertext höchstens 16 KiB, Tiefe 32, Listen 256 Einträge. |
| Selektions-CSV | Wird im Browser gelesen und geschrieben (der Schlüssel `limits.maxSelectionCsvBytes` hat keine Wirkung). Der Parser begrenzt max. 1 000 000 Zeilen, 128 Zeichen pro Zeile und 100 000 Regionen (Heap-Schutz: eine teilweise gewählte Region kostet rund 200 Byte). |
| Selektionsradius | Radius 0–128, im **Browser** berechnet (`Selection.addRadius`, höchstens 2 000 000 Zeilenspannen je Erweiterung, sonst abgelehnt). Keine Server-Route nutzt ihn; auf dem Server wirkt eine Selektion nur über die ohnehin begrenzten Regions- und Chunkzahlen. |
| Summe der Selektion | Im Browser aus den Werten von `GET /api/overlay/values` je Region addiert (höchstens 2000 Regionen je Lauf, je Region eine Anfrage über die üblichen Lese-Limits). |
| Timeouts (Slowloris) | Vollständiger Request (Header und Body) innerhalb von 10 s ab dem ersten Byte; Leerlauf zwischen Requests 30 s; Bearbeitung inkl. Antwort-Schreiben 60 s (Downloads: fortschrittsbasiert); TLS-Handshake 10 s. |
| API-Rate pro Session | **Nicht umgesetzt.** Es gibt keine Rate-Begrenzung je Session; Schutz bieten die Verbindungs-, Job- und Kachel-Limits (MSPT-Pause, Render-Pool). |
| Jobs | max. `limits.maxConcurrentJobs` (Standard 2) Lesejobs, Schreibjobs strikt nacheinander. Je Account höchstens 8 unfertige Aufträge, insgesamt höchstens 32 wartende (`429 too_many_jobs`). Abbrechen kann nur der Besitzer. |
| Hash-Berechnung | Semaphore 2 parallel, Wartezeit 500 ms, dann `503 busy`. |

Netzwerkseitig optional: `network.ipAllowlist` (CIDRs), `network.bindAddress`, `network.port`, `enabled: false` zum
vollständigen Abschalten (Port wird dann nicht geöffnet).

Standard-Bindung ist **`127.0.0.1`** (anders als BlueMap, squaremap und Dynmap, die standardmäßig auf `0.0.0.0` lauschen).
Öffentliche Erreichbarkeit ist eine bewusste Entscheidung des Betreibers (`network.bindAddress: "0.0.0.0"`); beim Start wird
dann deutlich geloggt, dass das Panel auf allen Schnittstellen erreichbar ist und ob TLS aktiv ist.

Autorisierung erfolgt zentral in **einem** Filter vor allen Routen (Default-Deny mit expliziter Liste öffentlicher Routen:
statische Assets, Login, Setup, HTTP-Hinweisseite). Einzelne Handler prüfen nicht selbst. Hintergrund: Dynmap hatte genau
eine vergessene Prüfung in einem Servlet (CVE-2019-12395). Der Test `RouteCoverageSecurityTest` findet die Routen per Reflection auf
der echten Routentabelle (eine später ergänzte Route ist ohne Testanpassung abgedeckt) und prüft die Richtlinien (Session, Origin, CSRF) für jede
Route; die erwartete öffentliche Oberfläche (`GET /`, `/login`, `/setup` sowie die drei POSTs `login`, `setup`, `token-login`) ist dort ausdrücklich
aufgelistet, eine neue öffentliche Route muss also bewusst eingetragen werden.

### 8a. Härtung aus der unabhängigen Prüfung (Phase 9)

Eine unabhängige Prüfung des Codes in Phase 9 führte zu den folgenden Änderungen (soweit nicht schon in §8 genannt):

| Maßnahme | Wirkung |
|---|---|
| Große Bodies nur mit lebender Session, je Client-Adresse ein Slot | Anonyme Clients können die zwei Slots nicht mehr blockieren (§8). Loopback und `trustedProxies` sind von der Pro-Adresse-Regel ausgenommen. |
| Audit-Drosselung | Wiederholbare, anonym auslösbare Ereignisse (`login.rate_limited`, `login.busy`, `login.failure`, `setup.failure`, `token_login.failure`) schreiben höchstens eine Zeile je Ereignisart und Client-Adresse und Minute, mit Zähler `suppressed`. |
| Audit-Tageslimit | Höchstens 256 MiB je Tagesdatei; danach wird verworfen, und eine Zeile `audit.overflow` hält das fest. `/mcaseserver status` warnt bei verlorenen Einträgen. |
| Wartezeit der Passwort-Hashes | 500 ms, danach `503 busy`. |
| Verbindungslimit je IPv6-/64 | Eine /64 zählt als ein Client (Verbindungslimit und Anmelde-Limit). |
| Eigenes Limit für Step-up | Eigener Schlüssel, keine globale Namenssperre (§5.8): Fremde können die Bestätigungen eines Operators nicht blockieren. |
| Auftrags-Warteschlange je Account | Höchstens 8 unfertige Aufträge je Konto; Abbrechen nur durch den Besitzer. |
| Kontingente für Uploads und Exporte | Uploads: 4 behaltene, 2 aktive je Account; Exporte: 8 je Account (ZIP und Bild, wartende und laufende zählen mit). |
| Fetch-Metadaten | `Sec-Fetch-Site: cross-site` oder `same-site` an `/api/` führt zu `403` (§7). |
| Wartende Pipelining-Bodies | Je Verbindung höchstens 1 MiB wartende Body-Bytes. |
| Pfade in Fehlermeldungen | Absolute Dateipfade werden aus Fehlertexten, die Operatoren sehen, auf ihr letztes Element gekürzt. |
| Vormerkungen speichern nur zugelassene Felder | Der Antrag für den nächsten Start wird aus einer festen Liste von Feldern je Operation gebildet (§5.8a). |
| Begrenzter Flush vor Lesejobs | `flushForRead` läuft je Dimension höchstens alle 30 Sekunden; Filter- und Export-Aufträge können den Server damit nicht mit Speichervorgängen überfluten. |
| Maschinenlesbares Veraltet-Merkmal | Die Zusammenfassung eines Plans enthält das Feld `stale` (Chunk wurde seit dem Laden geändert); die Oberfläche richtet sich danach. |
| Download an den Ersteller gebunden | Exporte und Bilder nur für das erzeugende Konto (§9a). |
| Abhängigkeiten | Gradle Dependency Verification (`gradle/verification-metadata.xml`) und Prüfsumme der Gradle-Distribution (§14). |

Bekannte Restrisiken dieser Stufe (zusammen mit §16):

- Setup-Link und Einmal-Login erzeugen Sessions **ohne TOTP-Code** (§5.6). Wer im Spiel die OP-Rechte eines Kontos kontrolliert, hat Lesezugriff
  auf das Panel; Schreiben bleibt durch Passwort und TOTP geschützt.
- Jeder Operator sieht alle Aufträge und alle Vormerkungen und kann **jede** Vormerkung für den nächsten Start abbrechen (Sicherheitsventil).
- Ein Operator kann Speicherplatz bis zu den Kontingenten belegen (Uploads, Exporte, Skriptarchiv).
- Hinter einem Reverse-Proxy teilen sich alle Nutzer die zwei Slots für große Bodies und das Verbindungslimit der Proxy-Adresse.
- Beim Entzug von OP laufen bereits gestartete Lesejobs zu Ende (§5.1).

## 9. Dateisystem und Path-Traversal

- Die API nimmt **keine Pfade** entgegen. Dimensionen werden über eine vom Server gelieferte ID (z. B.
  `minecraft:overworld`) adressiert, Regionen über Ganzzahl-Koordinaten im gültigen Bereich.
- Die Allowlist der erlaubten Ordner wird **aus der Speicherverwaltung des Servers** für die geladenen Level gebildet
  (nicht durch Scannen des Dateisystems): je Dimension `region/`, `entities/`, `poi/`.
- Dateinamen werden ausschließlich serverseitig aus Koordinaten gebildet (`r.<x>.<z>.mca`, `c.<x>.<z>.mcc`).
- Jeder Zugriff: Pfad normalisieren, `toRealPath()` des übergeordneten Ordners, Prüfung `startsWith` gegen die
  kanonisierte Allowlist. Symlinks auf Dateiebene werden abgelehnt (Ordner-Symlinks des Betreibers sind erlaubt, weil die
  Allowlist selbst kanonisiert ist).
- Export erzeugt einen Download für den Browser. **Keine** frei wählbaren Ausgabepfade auf dem Server. Stand Phase 9: Das
  Archiv liegt unter `mcaseserver/exports/<id>.zip`, ein Bild-Export unter `mcaseserver/exports/<id>.png`; der Dateiname besteht
  nur aus einer 128-Bit-ID (`[0-9a-f]{32}`), symbolische Links werden beim Download abgelehnt. Neben jeder Datei liegt eine
  Datei `<id>.owner` mit der Konto-UUID des Erstellers (siehe §9a).
- Chunk-Editor, Overlays und bildhafte Ausgaben nehmen keine Pfade entgegen: Der Editor adressiert einen Chunk über Dimension und
  Chunk-Koordinaten (im Bereich `ChunkCoord.MIN`..`MAX`), `Path`-Overlays über einen NBT-Pfad innerhalb des Chunks
  (`region`, `poi` oder `entities` als Wurzel), nie über einen Dateipfad.
- Import-Quellen (Stand Phase 9): eine **andere Dimension** derselben Welt oder ein **Upload**. Frei wählbare Ordner unterhalb
  von `paths.importRoots` sind **nicht** umgesetzt (der Konfigurationsschlüssel wird gelesen, hat aber keine
  Wirkung; Stand des Release-Kandidaten). Uploads werden nach `mcaseserver/uploads/<id>/` gestreamt; ZIP-Einträge werden gegen ein striktes Namensmuster
  geprüft und **nie** mit ihrem eigenen Namen entpackt (siehe §9a).

### 9a. Uploads, Exporte und Filter-Ergebnisse (Stand Phase 9)

**Upload als Import-Quelle (`UploadApi`).** Ein Upload ist ein ZIP-Archiv mit Weltdaten, das der Operator als Quelle für
einen Import nutzt. Das Archiv ist nicht vertrauenswürdige Eingabe. Maßnahmen:

| Bedrohung | Maßnahme |
|---|---|
| Zip-Slip (Einträge mit `..`, absoluten Pfaden, Laufwerksbuchstaben, Symlinks) | Der Zielpfad wird **nie** aus dem Namen des Eintrags übernommen, sondern aus geparsten Teilen gebildet: Der Name muss exakt dem Muster `[Ordner/](region\|entities\|poi)/r.<x>.<z>.mca` bzw. `c.<x>.<z>.mcc` entsprechen (optional ein einzelner Top-Level-Ordner aus `[A-Za-z0-9_. -]`, höchstens 64 Zeichen). Dateinamen müssen kanonisch sein (keine führenden Nullen, Koordinaten im Bereich). Alle anderen Einträge werden übersprungen, nicht entpackt. Ziel ist immer `uploads/<id>/world/{region,entities,poi}`. |
| Doppelte Einträge | Ein bereits vorhandenes Ziel führt zum Abbruch (`CREATE_NEW`, Prüfung ohne Symlinks zu folgen). |
| ZIP-Bomben | Höchstens 300 000 Einträge; höchstens rund 1 GiB je entpackter Datei (1024 Chunks × 255 Sektoren plus Header); Gesamtgröße entpackt höchstens das Achtfache von max(`limits.maxUploadBytes`, 1 GiB). Gezählt wird beim Lesen des Streams, nicht anhand der Angaben im Archiv. |
| Platte füllen | Beim Anlegen muss freier Platz für 512 MiB plus das Vierfache der angekündigten Größe vorhanden sein (sonst `507`); beim Entpacken wird vor jeder Datei erneut auf mindestens 512 MiB frei geprüft. |
| Ressourcen durch viele Uploads | Höchstens 2 aktive und 4 behaltene Uploads je Account (`429 too_many_uploads`); ein Upload im Zustand „empfangend“ wird nach 1 Stunde verworfen, fertige Uploads nach `jobs.exportRetentionHours` (Standard 24). |
| Fremder Zugriff | Jeder Upload gehört einem Account; andere Accounts erhalten `404`. Upload-IDs sind 128 Bit zufällig. Der Name wird auf `[A-Za-z0-9_. -]` bereinigt und nur angezeigt. |
| Löschen während der Nutzung | Solange ein Plan oder ein Schreibjob den Upload als Quelle nutzt, ist er **festgehalten** (gepinnt): kein Löschen, keine Bereinigung. |
| Dauerhafte Reste | Alle Uploads werden beim Start des Mods gelöscht (die Verwaltung liegt nur im Speicher). |
| Inhalt der Dateien | Die entpackten Region-Dateien werden beim Import wie alle Weltdaten defensiv geparst (§10). Chunks neuer als DataVersion 5023 werden nie geschrieben. |

Das Entpacken läuft als Job (`upload`) und blockiert weder Server-Thread noch Netty-Worker. Fehler werden als
„Archiv ungültig“ mit kurzer Ursache gemeldet. Das Audit-Ereignis `upload.ready` (`uploadId`, Bytes, Dateien) wird nach
erfolgreicher Prüfung geschrieben.

**Export-Downloads (`ExportApi`).** Das Archiv (ZIP) oder Bild (PNG) wird von einem Lesejob erzeugt (temporär als `.zip.tmp`
bzw. `.png.tmp`, danach atomar umbenannt) und per `GET /api/exports/download?id=` ausgeliefert: nur mit gültiger Session (der
OP-Status wird wie bei jeder Route geprüft), `Content-Disposition: attachment`, `Cache-Control: no-store`, Antwort wird von der
Platte gestreamt (nicht ins RAM geladen); der HTTP-Server wendet dafür ein fortschrittsbasiertes Zeitlimit an statt eines festen
Limits für die ganze Antwort. Der Download wird mit `export.download` protokolliert. **Bindung an den Ersteller:** Der Job
schreibt vor dem atomaren Umbenennen eine Begleitdatei `<id>.owner` mit der Konto-UUID des erzeugenden Accounts. Der Download
verlangt dieselbe UUID; jeder andere Account (auch ein anderer Operator mit bekannter ID), eine unbekannte ID, eine abgelaufene
Datei oder eine fehlende `.owner`-Datei ergeben dieselbe Antwort `404`. Die Export-ID bleibt zusätzlich 128 Bit zufällig und steht nur im Jobergebnis des Erstellers.
Die `.owner`-Dateien werden zusammen mit der Exportdatei bereinigt. Exportdateien enthalten Weltdaten und liegen
unverschlüsselt in `mcaseserver/exports/`; wer das Datenverzeichnis lesen kann, hat ohnehin Zugriff auf die Welt.

**Konsistenz vor dem Lesen.** Filterläufe, ZIP-Exporte und Bild-Exporte speichern die Dimension zu Beginn des Jobs und warten auf
die IO-Worker (`ServerBridge.flushForRead`), damit sie einen konsistenten Stand lesen. Das geschieht im Job, nie auf einem Request-Thread,
der Server-Thread führt nur den Speicherauftrag ohne Flush aus (kein `save-all flush`), das Warten auf die IO-Worker geschieht im Job. Der Aufruf ist
wirkungslos, solange der Betreiber das Speichern mit `/save-off` ausgeschaltet hat (etwa für ein Backup) oder eine Wartung läuft; außerhalb einer
Wartung schaltet das Panel das Speichern nie selbst ein oder aus.

**Filter-Ergebnisse (`FilterApi`).** Das Ergebnis eines Filterlaufs (`filterResultId`, 128 Bit zufällig) ist eine
Chunk-Selektion im Speicher, an den Account gebunden (ein anderes Konto erhält „unbekannt“), höchstens 8 je Account und 32
insgesamt, 30 Minuten gültig. Sie ersetzt bei Export, Ändern und Löschen nur das Feld `selection`; der Operator bestätigt
im Plan weiterhin die exakte Chunkzahl. Der Filtertext wird nur geparst, nie als Code ausgeführt; einzige Ausnahme sind die Skript-Filter `Custom` und `Script` bei aktivierten Skripten (§11). Pfade nimmt der
Filter nicht entgegen; `PlayerLocation` und `PlayerSpawn` lesen ausschließlich `players/data` der Serverwelt.

### 9b. Chunk-/NBT-Editor, Overlays und Bild-Export (Stand Phase 9)

**Editor (Lesen).** `GET /api/chunk` liefert die drei Teile eines Chunks als typisiertes JSON. Der Chunk wird über Dimension und
Koordinaten adressiert; die Koordinaten sind auf `ChunkCoord.MIN`..`MAX` begrenzt, die Dimension muss der Server kennen. Gelesen wird
über das Lese-Gate (`503` während einer Schreiboperation) mit den üblichen Parser-Limits (§10). Defekte Teile werfen nicht, sondern werden
mit `problem` gemeldet; das Ergebnis trägt `Cache-Control: no-store`. Die Daten sind Weltdaten und gelten im Browser als nicht vertrauenswürdig
(nur `textContent`, §7).

**Editor (Schreiben).** Ein Chunk wird ausschließlich über den Plantyp `edit-chunk` und damit über den vollständigen Schreibablauf (§5.8:
Plan, Backup-Bestätigung, frisches Passwort/TOTP, Wartungsmodus, atomare Transaktion, Recovery) geändert. Zusätzliche Schutzmaßnahmen:
- **Strenges Parsen des vom Client gelieferten NBT.** Das neue NBT kommt als typisiertes JSON in einem **String** im Plan-Body, weil der übrige Body nur
  geringe Verschachtelung zulässt (`JsonBody.parse`, Tiefe 8). Dieser String wird mit `JsonBody.parseDeep` gelesen (strikt nach RFC 8259, ohne Kommentare,
  ohne Restdaten, **Verschachtelung höchstens 4096**; ein NBT-Level braucht bis zu vier JSON-Ebenen, bei NBT-Tiefe 512 reichen 2048). Dann dekodiert
  `NbtJson.compoundFromJson` mit `NbtJson.Limits.DEFAULT`: NBT-Tiefe 512, höchstens 2 000 000 Tags, Strings und Schlüssel höchstens 1 000 000 Zeichen und 65 535 Byte in NBT,
  Arrays und Listen höchstens 1 000 000 Einträge, geschätzte Binärgröße höchstens 64 MiB. Die Dekodierung ist **streng**: genaue Struktur ohne zusätzliche Schlüssel, genaue
  Typen, Ganzzahlen im Wertebereich und in kanonischer Schreibweise, Long als Dezimalstring, Float/Double nur in der Form von `Float.toString`/`Double.toString`
  (Spezialwerte `NaN`, `Infinity`, `-Infinity`; abweichende NaN-Bitmuster nur als `NaN:0x<Hex>` mit fester Stellenzahl), keine doppelten Schlüssel, homogene Listen. Jede
  Verletzung ergibt `400 bad_nbt` (ohne Details in der Antwort), ungültiges JSON im String `400 malformed_json`.
- **Inhaltliche Validierung vor dem Schreiben.** Region-Teil: `DataVersion` im Bereich **2834 bis 5023** (neuere Daten werden nie geschrieben), `xPos` und `zPos` müssen
  zum Chunk passen. Entities-Teil: `Position` muss zum Chunk passen (Int-Array mit zwei Werten), DataVersion höchstens 5023. POI-Teil: DataVersion höchstens 5023.
  Das neue NBT muss kodierbar sein und die Chunk-Größe (`limits.maxChunkBytes`) einhalten. Ein Fehler hier verhindert den Plan; es wird nichts geschrieben.
- **Konfliktprüfung (stale check).** Der Editor liefert die Hashes der Teile, wie er sie geladen hat (SHA-256 über Kompression, Extern-Flag, Zeitstempel und komprimierte Bytes). Die Planung
  und die erneute Prüfung im Schreibjob vergleichen sie mit den aktuellen Dateien. Ein Unterschied in irgendeinem Teil ergibt das Problem „Chunk wurde seit dem Laden geändert“
  und es wird nichts geschrieben. So überschreibt ein Speichern nie Änderungen, die der Server (oder ein anderer Operator) seit dem Laden gemacht hat. Der Editor sperrt dann das Speichern.
- **Keine stillen Verluste.** Alle anderen Slots der betroffenen Dateien werden als rohe komprimierte Bytes übernommen und byteweise geprüft; ein unlesbarer anderer Slot verhindert das Neuschreiben der Datei.
  Der geänderte Slot behält Kompression und Zeitstempel, ein neuer Teil bekommt Zlib und Zeitstempel 0. Der Verifizierer dekodiert den geschriebenen Slot und vergleicht das NBT.
- **Audit.** `ops.plan` und `ops.execute` nennen `operation = edit-chunk`, `chunk` (Koordinaten) und `parts` (z. B. `region:replace,poi:delete`), `ops.result` wie bei jeder Schreiboperation. Der NBT-Inhalt selbst wird nicht protokolliert.

**Overlays.** Overlay-Definitionen liegen im Browser (`localStorage`) und gehören nicht dem Server; jede Anfrage (`/api/overlay`, `/api/overlay/values`, `/api/image-export`) trägt die vollständige
Definition und wird serverseitig neu geprüft: bekannter Typ, Grenzen als Zahl oder Dauer/Zeitangabe, Farbton 0–1, Zeitzone, Blocknamen (Anzahl und Länge begrenzt), `Path` mit festem Wurzelelement
(`region`, `poi`, `entities`) und Grenzen für Länge, Elementzahl und Index. Das Ergebnis ist nur eine Zahl je Chunk; es wird nichts ausgeführt. Der Typ `Script` wird erkannt und abgelehnt
(„scripts disabled“), unabhängig von `features.unsafeScripts`: Overlay-Skripte gibt es im Panel nicht, weil Overlay-Anfragen GET-Kachelanfragen sind, die keinen Skripttext tragen können (§11). Das Austauschformat `overlays.json` wird im Browser gelesen und geschrieben; der Server-Parser (`OverlayJson`) ist
ebenfalls streng (Syntax, Mitgliedertypen, 1 MiB, 256 Overlays) und lehnt `Script`-Overlays ab. Die Overlay-Berechnung liest wie Karten-Kacheln ohne Flush (architecture.md §7, Stufe 1) und wirft bei
beschädigten Daten nicht, sondern zählt die Chunks als unlesbar oder nicht unterstützt.

**Bild-Export.** `POST /api/image-export` ist ein Lesejob mit Session und CSRF-Token (kein Step-up, die Welt wird nicht verändert). Maßnahmen: Größenprüfung vor dem ersten Byte (höchstens 2^30 Pixel), bandweises
Streamen statt eines Pixelpuffers, Abbruch bei `limits.maxExportBytes` oder auf Wunsch des Operators, Ergebnis nur für den erzeugenden Account abrufbar (§9a), Aufbewahrung `jobs.exportRetentionHours`.
Der Screenshot der Kartenansicht entsteht ausschließlich im Browser (`canvas.toBlob`) und berührt den Server nicht.

## 10. Nicht vertrauenswürdige Daten parsen

Gilt für Uploads **und** eigene Weltdateien (die können beschädigt oder manipuliert sein).

- Region-Header: Offsets/Sektorzahlen auf Dateigrenzen prüfen, Überlappungen erkennen, Längenfeld gegen Sektorlänge.
- Kompression: GZip, Zlib, unkomprimiert, LZ4 (Typ 4); Typ 127 (benutzerdefiniert) wird gemeldet und nicht verarbeitet.
  Dekomprimierte Größe pro Chunk begrenzt (`limits.maxChunkBytes`, Standard 32 MiB), Stream-basiert abgebrochen.
- NBT: Tiefe max. 512, Gesamtzahl Tags, Array-Längen gegen Restbytes geprüft **bevor** Speicher alloziert wird,
  String-Länge max. 65 535 Byte (Modified UTF-8).
- ZIP-Uploads: max. Einträge, max. Größe je Datei, max. Gesamtgröße entpackt (ZIP-Bomben); umgesetzt in Phase 6, Details in
  §9a. Ein getrenntes Kompressionsverhältnis wird nicht geprüft; die Obergrenzen der entpackten Größe ersetzen es.
- Filtertext: höchstens 16 KiB, Verschachtelungstiefe 32, Listen höchstens 256 Einträge (Phase 6).
- Typisiertes NBT-JSON des Editors (Phase 7): JSON-Verschachtelung höchstens 4096, NBT-Tiefe 512, 2 000 000 Tags, Strings 1 000 000 Zeichen,
  Arrays 1 000 000 Einträge, 64 MiB; streng kanonische Zahlen- und Textformen (§9b).
- Overlay-Definitionen und `overlays.json` (Phase 8): Text 1 MiB, 256 Overlays, 256 Blocknamen je Overlay, Pfad 1024 Zeichen und 32 Elemente (§9b).
- Schreibseite (Phase 6, 7): Chunks werden nur im Bereich DataVersion 2834 bis 5023 geschrieben; neuere Chunks werden
  übersprungen und mit Warnung gemeldet (auch bei reinen Kopien). Unlesbare Chunks, die behalten werden müssten, führen zum
  Überspringen der Einheit, nicht zum stillen Verwerfen. Der Editor schreibt einen Teil mit neuerer DataVersion nie, sondern meldet ein Problem.
- Beschädigte Dateien: Fehler werden gemeldet (UI + Log + Statistik „beschädigt“). Es wird **nichts automatisch
  repariert oder gelöscht**. Das Löschen beschädigter Chunks ist eine ausdrückliche Handlung des Operators: Der Filterlauf „Beschädigte Chunks
  auswählen“ (`POST /api/filter/run` mit `corrupt: true`) setzt die Selektion, gelöscht wird anschließend über die normale Löschoperation mit
  Plan, Backup-Bestätigung und Passwort. Eine eigene Spezialoperation gibt es nicht.
- Parser laufen nie auf dem Server-Thread und fangen alle Exceptions inklusive `OutOfMemoryError`-Vorstufen durch Limits ab.
- Fuzz-/Property-Tests für Region-Header, NBT und Kompression (Phase 2).
- Skripttext (nur mit `features.unsafeScripts`): höchstens 64 KiB je Skript, Filter-/Feldtext mit Skripten höchstens 256 KiB (§11).

## 11. Skript-Funktionen von MCA Selector

MCA Selector enthält Groovy-Skripte (Skript-Filter und Skript-Feldänderung). Das bedeutet **beliebige Code-Ausführung
im Serverprozess**. Ein Minecraft-OP ist aber nicht zwingend vertrauenswürdig für den Host (z. B. bei Mietservern).

**Entscheidung (26.10.2026):** Portierung, aber **standardmäßig deaktiviert** hinter `features.unsafeScripts: false`.

- Aktivierbar **nur** in der Konfigurationsdatei, nie über das Panel oder einen Befehl.
- **Stand Phase 9: umgesetzt** (`core/.../script/`, Apache Groovy 5.0.8). Groovy steckt **unverändert als verschachteltes JAR** im
  Mod-JAR (nicht geshaded oder relokiert; Apache-2.0-Hinweis in `THIRD_PARTY_LICENSES`) und wird nur geladen, wenn der Schalter an ist.
  Skript-Filter (`Custom`, `Script`) und Skript-Feldänderungen (`Custom`, `Script`) funktionieren dann; Bedienung und Skriptvertrag
  stehen in [`operation.md`](operation.md) §6.
- Ist der Schalter aus, lehnt die API Skript-Filter und -Felder ab (auch in Textabfragen wie `Custom = "..."`) mit `scripts_disabled`
  (HTTP `400`); ein Skript wird weder kompiliert noch ausgeführt. Der Overlay-Typ `Script` wird **immer** abgelehnt („scripts disabled“),
  auch bei aktivem Schalter: Overlay-Anfragen sind GET-Kachelanfragen und können keinen Skripttext tragen, deshalb gibt es Overlay-Skripte im
  Panel nicht. Ob die Oberfläche die Skripteingabe bei ausgeschaltetem Schalter ausblendet, ist hier nicht zugesichert; maßgeblich ist die
  Ablehnung durch die API.
- Ist der Schalter an: eine WARN-Zeile beim Start (`features.unsafeScripts is ENABLED ...`), und jede Verwendung verlangt eine
  **Passwortbestätigung der Session** (`POST /api/auth/step-up`, gültig `max(2, auth.stepUpGraceMinutes)` Minuten; sonst `scripts_require_step_up`,
  HTTP `403`) – auch für **lesende** Skriptjobs, denn Skripte können schreiben. Die Passwortbestätigung ist ratenbegrenzt wie jeder Step-up.
- **Audit:** Jede Verwendung schreibt `script.used` mit `kind` (`filter` oder `fields`), `sha256` und `length`. Der volle Text liegt zusätzlich
  unter `mcaseserver/scripts/<sha256>.txt` und wird dem Audit-Eintrag über den Hash zugeordnet (der Text steht nicht in der Audit-Zeile selbst).
- Skripte werden beim Parsen/Validieren nur **kompiliert**, nie ausgeführt (anders als der `Custom`-Filter des Originals, der schon bei der
  Validierung `eval` aufruft); der Rumpf eines `Custom`-Skripts wird nicht in einen Wrapper gesetzt, aus dem sich per `}` ausbrechen ließe. Das
  Kompilieren selbst ist nicht frei von Code-Ausführung (Compile-Zeit-Transformationen wie `@ASTTest`).
- Grenzen: 64 KiB je Skript, **2 Sekunden je Aufruf** (Groovy `TimedInterrupt` und `ThreadInterrupt`; kooperativ, stoppt keinen blockierenden
  Java-Aufruf), höchstens 128 zwischengespeicherte Skripte. Vorgemerkte Schreibvorgänge (§5.8a) kompilieren Skripte beim Start nur bei aktivem
  Schalter.
- Eine echte Sandbox für Groovy gibt es nicht. Wer den Schalter aktiviert, gibt jedem Panel-Nutzer mit Passwort **beliebige Code-Ausführung** auf
  dem Host (Dateien lesen und schreiben, Verbindungen öffnen, Threads starten, die JVM beenden). Das steht so in Doku, Konfigurationskommentar
  und Startwarnung. Die Grenzen dienen nur dem Schutz vor Versehen.

## 12. Audit-Log

- Eigene Dateien `logs/mcaseserver-audit-YYYY-MM-DD.log` (JSON Lines, ein Ereignis pro Zeile, **eine Datei je UTC-Tag**, Aufbewahrung
  `audit.retentionDays`, höchstens 256 MiB je Tag mit einer Zeile `audit.overflow` beim Erreichen; Rechte `600` auf POSIX). Die vollständige
  Ereignisliste mit Details steht in [`operation.md`](operation.md) §2. Eine Zusammenfassung im Server-Log gibt es nur für Wartung,
  Recovery und Vormerkungen.
- Ereignisse: Login erfolgreich/fehlgeschlagen (mit Grund nur im Audit-Log, nicht in der Antwort), Logout,
  Session-Entzug (`session.revoked` mit `reason`), OP-Verlust, Setup-/Token-Erzeugung und -Einlösung, Passwort-/TOTP-Änderung,
  Schreiboperationen, Vormerkungen (`ops.scheduled`, `ops.scheduled.cancel`, `ops.scheduled.result`), Skriptverwendung (`script.used`),
  Recovery beim Start. **Nicht** als eigene Ereignisse protokolliert werden das Ablaufen von Sessions, Spieler-Kicks (sie sind Teil von `ops.execute`)
  und Konfigurationswarnungen (nur Server-Log). Für Schreiboperationen (Phase 5):
  `ops.plan` (Operation, Dimension, Regionen, Chunks), `ops.execute` (Start der Ausführung) und `ops.result` (`opId`,
  `status`, `regionsDone`, `chunksDeleted`, `worldUnchanged`, `detail`; Status u. a. `completed`, `changed_since_plan`,
  `cancelled`, `aborted`, `failed`). Seit Phase 6 gilt das für alle Schreiboperationen; `ops.plan` und `ops.execute` nennen
  zusätzlich die Operation (`delete`, `change`, `defragment`, `swap`, `import`, seit Phase 7 `edit-chunk`) und je nach Typ weitere Felder (`fields`, `force`,
  Chunk-Koordinaten bei `swap`, Quelle, Offset und Überschreiben bei `import`, `chunk` und `parts` bei `edit-chunk`; der NBT-Inhalt wird nicht protokolliert).
  Neu in Phase 6: `export.created` (Export
  fertiggestellt: Dimension, Chunks, Bytes; seit Phase 8 auch für Bild-Exporte, dann mit `kind = image` und `bytes`, ohne Chunkzahl), `export.download` (Download gestartet, mit `exportId`) und `upload.ready`
  (Upload geprüft: `uploadId`, Bytes, Dateien). Die Recovery beim Start meldet `recovery.rolled_back`, `recovery.rolled_forward`,
  `recovery.cleaned_up` und `recovery.unresolved`.
- Felder: Zeit (UTC, ISO 8601), Ereignis, Konto-UUID und -Name, Client-IP, Proxy-Kette, User-Agent (gekürzt),
  Session-Kennung (gekürzter Hash), Dimension, Anzahl Regionen/Chunks, Ergebnis. Wiederholbare anonyme Ereignisse sind gedrosselt (§8a).
- **Nie** im Log: Passwörter, Tokens, Session-IDs, Cookies, TOTP-Codes oder -Secrets. Log-Werte werden escaped
  (keine Zeilenumbrüche/Steuerzeichen aus Eingaben, Schutz gegen Log-Injection).

## 13. Ingame- und Konsolenbefehle

| Befehl | Zweck | Berechtigung |
|---|---|---|
| `/mcaseserver status` | Panel-Status: Adresse, TLS/HTTP-Modus, Anzahl Sessions und Operatoren, Mindeststufe, Warnungen | Stufe 4 (Owner); nur Konsole und Owner sehen Adresse und Zähler |
| `/mcaseserver setup [spieler]` | Setup-Link erzeugen (ohne Argument: für sich selbst; mit Argument nur Konsole) | OP / Konsole |
| `/mcaseserver login` | Einmal-Login-Link für sich selbst | OP, online |
| `/mcaseserver sessions list` | Sessions anzeigen (ohne IDs) | OP / Konsole |
| `/mcaseserver sessions revoke <spieler>` | Sessions eines aktuellen Operators beenden | OP / Konsole |
| `/mcaseserver sessions revoke-all` | alle Sessions beenden | Konsole oder OP Level 4 |
| `/mcaseserver totp reset <spieler>` | TOTP entfernen | Konsole oder OP Level 4 |
| `/mcaseserver account remove <spieler>` | Zugang löschen | Konsole oder OP Level 4 |
| `/mcaseserver reload-tls` | Zertifikat neu laden (gibt den SHA-256-Fingerabdruck aus) | Konsole oder OP Level 4 |

Einen Befehl `jobs` oder `jobs cancel` gibt es **nicht** (entgegen der ursprünglichen Planung): Aufträge werden im Panel angezeigt und abgebrochen.
Spielernamen werden nur über die **aktuelle** OP-Liste aufgelöst; für entzogene Operatoren gibt es kein UUID-Argument (§5.1).

Befehle senden Rückmeldungen nur an den Ausführenden, nicht als OP-Broadcast, sobald sie Links oder Tokens enthalten.

Wer einen Befehl ausführt, wird über das **Ausgabeziel** bestimmt, nicht über die Quell-Entity: `execute as <spieler>`
behält die Ausgabe des Aufrufers, sonst könnte ein niedrigerer OP den Setup-Link eines anderen erhalten. Zugelassen sind
nur (a) ein Spieler, dessen eigene Ausgabe es ist und der in der OP-Liste mindestens `minPermissionLevel` hat, und
(b) die Server-Konsole bzw. RCON ohne Quell-Entity. Befehlsblöcke, Funktionen und `execute`-Ketten werden abgelehnt.
Der Basisbefehl ist ab Stufe 2 sichtbar; ist `minPermissionLevel` 1, können Stufe-1-Operatoren das Panel nutzen, aber
keine `/mcaseserver`-Befehle ausführen (Zugang dann über die Konsole einrichten).

Bei `online-mode=false` sind `setup` (ohne Argument) und `login` im Spiel gesperrt.

## 14. Lieferkette

- Abhängigkeiten minimal: Netty (vom Minecraft-Server mitgeliefert, nicht gebündelt), Bouncy Castle (nur Argon2,
  geshaded und relokiert), Apache Groovy 5.0.8 (nur für die optionalen Skripte, unverändert als verschachteltes JAR; wird nur bei aktivem
  `features.unsafeScripts` geladen), keine Frontend-Frameworks aus CDNs. Alle Frontend-Assets liegen im JAR.
- Gepinnte Versionen, Prüfsumme der Gradle-Distribution (`distributionSha256Sum` im Wrapper), `package-lock.json` mit Integritäts-Hashes (Phase 1)
  und **Gradle Dependency Verification** (`gradle/verification-metadata.xml`, SHA-256 für Build-, Plugin- und Test-Abhängigkeiten; die von Loom lokal
  erzeugten `net.minecraft:minecraft-*`-Artefakte sind ausgenommen). Aktualisieren nach einer Versionsänderung mit `./gradlew -M sha256 build`;
  jeder neue Eintrag im Diff muss erwartet sein.
- Keine Laufzeit-Downloads.

## 15. Betriebsempfehlungen

### 15.1 Grundsätze

1. Panel nur über HTTPS betreiben: entweder integriertes TLS oder Reverse-Proxy mit TLS.
2. Wenn möglich `auth.requireTotp: true`.
3. Port nur so weit öffnen wie nötig; wenn möglich `network.ipAllowlist` nutzen oder das Panel nur an `127.0.0.1` binden
   und über Proxy/VPN/SSH-Tunnel erreichen.
4. **Vor jeder schreibenden Operation ein Backup anlegen** (auch vor einer Vormerkung für den nächsten Start und vor einem Update des Mods).
   Der Mod erstellt **keine** automatischen Backups; siehe [`backup.md`](backup.md).
5. Audit-Log regelmäßig prüfen ([`operation.md`](operation.md) §2).

6. Panel auf einer **eigenen Origin** betreiben (eigene Subdomain wie `panel.example.com` oder eigener Port). Ein
   Unterpfad (`example.com/mcase/`) auf einer Domain, die noch andere Anwendungen ausliefert, wird **nicht unterstützt**:
   Das Session-Cookie hat zwingend `Path=/`, und eine XSS-Lücke in einer anderen Anwendung derselben Origin könnte das
   Panel vollständig fernsteuern. Relative URLs funktionieren technisch trotzdem (z. B. Unterpfad auf einer sonst leeren
   Domain).

### 15.2 Firewall (Beispiel Linux, `ufw`)

```bash
ufw allow 8124/tcp
```

Mit IP-Beschränkung:

```bash
ufw allow from 203.0.113.10 to any port 8124 proto tcp
```

### 15.3 nginx (TLS am Proxy, Panel an Loopback)

`config/mcaseserver.json`: `network.bindAddress = "127.0.0.1"`, `network.trustedProxies = ["127.0.0.1/32"]`,
`network.publicBaseUrl = "https://panel.example.com"`.

```nginx
server {
    listen 443 ssl;
    http2 on;
    server_name panel.example.com;

    ssl_certificate     /etc/letsencrypt/live/panel.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/panel.example.com/privkey.pem;

    client_max_body_size 5m;   # große Bodies des Panels: höchstens 4 MiB + 64 KiB

    location / {
        proxy_pass http://127.0.0.1:8124;
        proxy_http_version 1.1;
        proxy_set_header Connection        "";
        proxy_set_header Host              $host;   # bei Port ungleich 443: $http_host
        proxy_set_header X-Forwarded-For   $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering    off;   # große Downloads (ZIP, PNG) ohne Zwischendatei durchreichen; es gibt keinen SSE-Stream
        proxy_read_timeout 300s;
    }
}
```

Hinweis: `X-Forwarded-For $remote_addr` überschreibt vom Client gesendete Werte; das ist hier gewollt, weil nginx der
einzige Proxy ist. Das vollständige Beispiel mit Fehlerbildern steht in [`reverse-proxy.md`](reverse-proxy.md).

### 15.4 Caddy

```caddy
panel.example.com {
    request_body {
        max_size 5MB
    }
    reverse_proxy 127.0.0.1:8124 {
        flush_interval -1
    }
}
```

Caddy setzt `X-Forwarded-For`/`-Proto` automatisch, reicht Antworten ohne Pufferung weiter (`flush_interval -1`) und holt Zertifikate selbst.

### 15.5 Hosting-Panels (Pterodactyl, Pelican u. ä.)

- Im Hoster-Panel einen **zusätzlichen Port (Allocation)** zuweisen lassen und diesen als `network.port` eintragen.
  `network.bindAddress` muss hier `0.0.0.0` sein (der Container sieht nur seine eigene Schnittstelle; eine Bindung an
  `127.0.0.1` im Container ist von außen nicht erreichbar).
- Steht ein nginx auf dem Host vor dem Container, ist das Proxy-Ziel das Docker-Bridge-Gateway (bei Pterodactyl
  typischerweise `172.18.0.1:<port>`). Diese Adresse dann in `network.trustedProxies` eintragen.
- Port darf nicht der Minecraft-Port sein und nicht mit BlueMap (8100), Dynmap (8123) oder squaremap (8080) kollidieren.
  Standardport von MCASeServer: **8124**.
- Ohne eigene Domain ist integriertes TLS mit einem echten Zertifikat schwierig. Empfehlung: Panel nur an einen vom Hoster
  bereitgestellten Proxy/Tunnel hängen oder einen eigenen Reverse-Proxy außerhalb nutzen. `allowInsecureHttp` ist
  **nicht** empfohlen; Zugangsdaten und Session-Cookies wären im Klartext mitlesbar.
- Selbstsigniertes Zertifikat ist besser als HTTP, erfordert aber eine bewusste Browser-Ausnahme; der Fingerabdruck
  (SHA-256 des Zertifikats) steht beim Start im Server-Log und wird von `/mcaseserver reload-tls` ausgegeben (nicht von `status`), damit er beim ersten
  Aufruf verglichen werden kann.

## 16. Restrisiken

| Risiko | Bewertung |
|---|---|
| Kompromittiertes OP-Konto mit Passwort und TOTP | Kann Welt zerstören. Gegenmaßnahmen: Step-up, Backup-Pflichtbestätigung, Audit, Kick-Hinweis an alle Spieler. Backups bleiben die eigentliche Absicherung. |
| Leser des Konsolen-Logs sieht Setup-Link | Kurze Gültigkeit, Einmalverwendung, Benachrichtigung bei Einlösung. |
| Schwachstelle in Netty/JDK-TLS | Abhängig von Minecraft- bzw. JDK-Updates; Proxy-Betrieb empfohlen. |
| Fehler im Schreibpfad | Siehe Architektur §8: Wartungsmodus, Plan mit Neuplanung, atomare Transaktion pro Region mit Verifikation, Recovery nach dem Alles-oder-nichts-Prinzip. Bei einer fehlgeschlagenen Transaktion oder ungelöster Recovery sind Panel-Schreibvorgänge bis zum Neustart gesperrt; Undo-Dateien bleiben für die manuelle Reparatur erhalten. Die Absturz-Simulation in jedem Journal-Schritt wurde am echten Server unter Windows geprüft (architecture.md §15, Phase 5); ein Lauf unter Linux steht aus. |
| TOTP nicht Pflicht für Setup-Link und Einmal-Login (bewusst) | Wer im Spiel die OP-Rechte eines Kontos kontrolliert, erhält über `/mcaseserver setup` bzw. `login` eine Lese-Session ohne TOTP-Code (§5.6) und kann mit `setup` das Passwort des Kontos ersetzen. Schreiben bleibt nur geschützt, wenn für das Konto TOTP eingerichtet ist (Passwort **und** Code im Ausführen-Request); `auth.requireTotp: true` macht die Einrichtung für alle Pflicht. `auth.allowIngameTokenLogin: false` schließt nur `login`; der Weg über `setup` ist nicht abschaltbar. |
| Jeder Operator kann Vormerkungen anderer abbrechen und sieht alle Aufträge (bewusst) | Sicherheitsventil: Ein verdächtiger vorgemerkter Schreibvorgang kann von jedem anderen Operator gestrichen werden, bevor der Server startet (§5.8a). Aufträge anderer lassen sich nicht abbrechen. |
| Operator belegt Speicherplatz bis zu den Kontingenten | Uploads (2 aktiv, 4 behalten, je höchstens `limits.maxUploadBytes`), Exporte (8, je höchstens `limits.maxExportBytes`), Skriptarchiv. Betreiber überwachen den Datenträger. |
| Skripte (`features.unsafeScripts`) | Beliebige Code-Ausführung auf dem Host für jeden Operator mit Passwort; keine Sandbox, nur Zeitlimit und Passwortbestätigung (§11). Nur aktivieren, wenn alle Panel-Nutzer vollständig vertrauenswürdig sind. |
| Operator-Entzug stoppt laufende Lesejobs nicht | Ein bereits laufender Lesejob endet normal; Schreibjobs prüfen den Status vor der Wartung erneut. Neue Anfragen sind sofort abgewiesen (§5.1). |
| Zugangsdaten entzogener Operatoren bleiben erhalten | Es gibt keinen Befehl, sie nach dem Deop zu löschen. Vor dem Deop `/mcaseserver account remove <spieler>` ausführen. Das alte Passwort gilt sonst wieder, sobald der Spieler erneut OP wird (neue Sessions braucht er trotzdem; ein Passwortwechsel im Spiel über `setup` ersetzt es). |
| Hinter einem Proxy: gemeinsame Slots und Verbindungslimit | Alle Nutzer teilen sich die zwei Slots für große Bodies und das Verbindungslimit der Proxy-Adresse (`rateLimits.maxConnectionsPerIp` anheben, siehe [`reverse-proxy.md`](reverse-proxy.md)). |
| Fehlende Prüfungen | Kein Lauf unter Linux, keine Vergleichstests gegen den originalen MCA Selector, keine Live-Registries für Namensprüfung (siehe architecture.md §15). |
| Schreiben unterbricht den Spielbetrieb | Jede Schreiboperation kickt **alle** Spieler und sperrt Joins für die Dauer der Wartung. Das ist gewollt (Variante A) und steht in der Bestätigung. |
| Ausfall des Servers während einer Schreiboperation | Beim nächsten Start läuft die Recovery vor dem Laden der Welt (architecture.md §8.4); ein Backup ersetzt sie nicht. |
| DoS über teure Lesejobs | Job-Limits, Thread-Prioritäten, Cache-Limits, Rate-Limits. Seit Phase 6 zusätzlich Filter-, Export- und Upload-Prüfjobs; begrenzt durch Parser-Limits, `limits.maxExportBytes`, `limits.maxUploadBytes`, Platzprüfungen und Aufbewahrungsfristen. Seit Phase 8 Overlay-Kacheln und -Werte (über Render-Pool, MSPT-Pause, Lese-Gate; Definitionen begrenzt) und Bild-Export-Jobs (höchstens 2^30 Pixel, bandweise, `limits.maxExportBytes`). |
| Plattenverbrauch durch Exporte und Uploads | Größenlimits, Mindest-Freiplatz (512 MiB) bei ZIP-Export und Upload, Aufbewahrung `jobs.exportRetentionHours`, Uploads werden beim Start gelöscht. Bild-Exporte haben keine Platzprüfung, aber das Größenlimit `limits.maxExportBytes`. Betreiber sollten das Datenverzeichnis überwachen. |
| Export-Archiv oder -Bild durch einen anderen Operator abrufbar | Behoben (Phase 8): Der Download ist an den erzeugenden Account gebunden (`.owner`-Datei, andere Konten und unbekannte IDs erhalten `404`, siehe §9a). Restrisiko: Wer das Datenverzeichnis lesen kann, liest auch die Exporte (und die Welt). |
| Fehlerhafte oder bösartige NBT-Daten aus dem Editor | Ein kompromittiertes OP-Konto kann über den Editor beliebiges (gültiges) NBT in einen Chunk schreiben, auch solches, das den Server beim Laden zum Absturz bringt. Gegenmaßnahmen: voller Schreibablauf mit Step-up und Backup-Bestätigung, strenge Parser mit Limits, Validierung (DataVersion, Koordinaten, Entity-Position), Konfliktprüfung, Audit. Inhaltlich sinnvolles NBT prüft das Panel nicht; das Backup bleibt die Absicherung. |
| Editor überschreibt Serveränderungen | Konfliktprüfung über Teil-Hashes (siehe §9b): Ändert der Server den Chunk zwischen Laden und Speichern, wird nichts geschrieben. Im Wartungsmodus (Spieler gekickt, Regionen entladen) wird vor dem Schreiben erneut geplant und geprüft. |
| Live-Quelle beim Import ändert sich | Der Operator bestätigt die **Anzahl** der Chunks, nicht deren Inhalt; bei einer laufenden Quell-Dimension kann der Inhalt bei gleicher Zahl abweichen (gewollt, siehe architecture.md §8.2). Das Backup bleibt die Absicherung. |

## 17. Sicherheitstests (Phase 3, 5, 6, 7, 8, 9)

Auth-Bypass (jede Route ohne/mit abgelaufener/fremder Session), Session-Fixation, CSRF (fehlendes/falsches Token,
fremde Origin), Host-Header/DNS-Rebinding, Proxy-Header-Spoofing ohne vertrauenswürdigen Proxy, Path-Traversal
(Koordinaten-Überlauf, manipulierte ZIP-Einträge, Symlinks), Rate-Limit und Lockout, Enumeration (Antwortinhalt und
Laufzeit), OP-Entzug während aktiver Session und während laufendem Job, Token-Wiederverwendung, TOTP-Replay,
HTTP-Verweigerung, Header-Prüfung, Uploads (ZIP-/NBT-Bomben, Größenlimits), Slowloris.

**Phase 9 – automatisierte Tests.** Neben den Tests der früheren Phasen decken im Web-Modul unter anderem `RouteCoverageSecurityTest` (Richtlinien für jede
Route der echten Routentabelle, ausdrücklich aufgelistete öffentliche Oberfläche), `RouteEnumerationSecurityTest`, `HostAndOriginSecurityTest`,
`FetchMetadataTest`, `TransportPolicySecurityTest`, `ProxyResolutionSecurityTest`, `LoginSecurityTest`, `RateLimitSecurityTest`, `StepUpRateLimitTest`,
`LargeBodySlotPolicyTest`, `PanelHttpServerPipelineBytesTest`, `PanelHttpServerSecurityTest`, `ExportAndUploadQuotaTest`, `PathRedactionTest`,
`AuditSecurityTest`, `ScheduledWritesTest`, `ScriptAccessTest` die Härtungen aus §8a und die neuen Funktionen ab; im Core `ScriptEngineTest` und
`ScriptsOffWithoutGroovyTest`. Die Namen sind Orientierung: maßgeblich ist der Quelltext.

**Phase 9 – Fabric-GameTests in CI** (`./gradlew :fabric:runGameTest`): Der Dedicated Server startet mit allen Mixins; `MixinGameTest`
(`mixinAuditPasses`, `duckInterfacesAreMixedIn`, `accessorsResolve`) prüft Mixin-Audit, Duck-Interfaces und Accessoren; `MaintenanceGameTest`
(`blockSurvivesMaintenanceOnOtherRegion`, `maintenanceOnLoadedRegionLeavesNormalState`) setzt einen Block, führt eine Wartung auf einer anderen Region aus und
prüft, dass der Block gespeichert bleibt, und dass der Abbruchpfad den Normalbetrieb wiederherstellt. Der Workflow `.github/workflows/build.yml` ist für
`ubuntu-latest` eingerichtet, ist aber noch **nie gelaufen** (siehe README, „Entwicklungsstand“): Ein Linux-Lauf hat bislang nicht stattgefunden.

**Phase 9 – Angriffsprobe am echten Server.** Eine Checkliste wurde gegen den laufenden 26.3-Server unter Windows ausgeführt; alle Punkte wurden wie
erwartet abgewiesen:

| Angriff | Ergebnis |
|---|---|
| DNS-Rebinding (`Host` mit fremdem Namen auf der Loopback-Adresse) | `421` |
| Fremder `Host` | `421` |
| Zu großer Header, zu viele Header | `400` |
| Path-Traversal (einfach, URL-kodiert, mit Backslash) | `400` |
| Traversal in der Download-ID | `404` |
| Absolute-Form-URI (`GET http://…`) | `400` |
| Request-Smuggling (`Transfer-Encoding` und `Content-Length` zugleich) | `400` |
| Fehlendes CSRF-Token / fremde `Origin` | `403` |
| Cross-Site-Anfrage (`Sec-Fetch-Site: cross-site`) | `403` |
| Großer Body ohne Session | `401` |
| Zu großer Body | `413` |
| Slowloris (Request tröpfelnd) | Verbindung nach 10 s geschlossen |

Außerdem am echten Server geprüft: Eine für den nächsten Start vorgemerkte Operation wurde beim Start angewendet und – nach einem Deop des
Operators – **nicht** angewendet (§5.8a).

Phase 8 (Tests in `OverlayApiTest`, `ImageExportApiTest`, `ImageExportLimitTest`, `ExportOwnerTest`, `FlushForReadTest`; im Core `OverlayValuesTest`,
`OverlayJsonTest`, `OverlayModelTest`, `OverlayColorsTest`, `StreamingPngWriterTest`, `SelectionImageTest`, `LegacyChunkRendererTest`, `LegacyColorMappingsTest`;
Real-Server-Tests siehe architecture.md §15): Overlay- und Bild-Routen ohne Session und ohne CSRF-Token, ungültige Overlay-Definitionen (`400`), Skript-Overlay führt nichts aus,
Bildgrenzen (über 1 Gpx und über der Maximalbreite scheitern ohne Dateien, Byte-Limit), Abbruch hinterlässt keine Dateien, **Download eines fremden Bildes oder Archivs ergibt `404`**
(auch ohne oder mit unlesbarer `.owner`-Datei), temporäre und abgelaufene Dateien werden samt `.owner` bereinigt, Symlinks werden nicht ausgeliefert, jeder Filter-/Export-/Bild-Job
flusht genau einmal und vor dem Lesen, ein fehlschlagender Flush lässt den Job ohne Ergebnis scheitern, Lesen eines Chunks flusht nie, Overlay-Lesen verändert die Weltdateien nicht.

Phase 7 (Tests in `NbtJsonTest`, `ChunkViewTest`, `ChunkEditOperationTest` im Core, `ChunkApiTest`, `ChunkEditApiTest`, `JsonBodyTest` im Web-Modul): Session-Pflicht von `GET /api/chunk`, Koordinaten
an und knapp außerhalb der Weltgrenze, fehlende oder unbekannte Parameter, `no-store`, defekte Slots als `problem` ohne Ausnahme, Lese-Gate (`503` während einer Schreiboperation) und Freigabe des Gates;
für `edit-chunk`: fehlende, zu lange oder falsche Hashes, unbekannte `kind`, NBT nicht als String, ungültiges typisiertes JSON (`bad_nbt`), kein JSON, **tief verschachteltes NBT**
(über 100 Ebenen angenommen, tiefste zulässige Ebene angenommen, tiefer als das NBT-Limit abgelehnt, JSON-Verschachtelung über dem Parser-Limit abgelehnt), **veraltete Teile**
(geänderter, hinzugekommener oder verschwundener Teil, falscher Hash; auch zwischen Plan und Ausführung), Validierung (andere Chunk-Position, DataVersion außerhalb 2834–5023, fehlende DataVersion,
Entities mit fremder Position, DataVersion über 5023 bei Entities/POI), Plan nur einmal ausführbar und an die Session gebunden, andere Slots unverändert (Byte für Byte), unlesbarer Nachbar-Slot blockiert
das Schreiben, Audit nennt Chunk und Teile, aber nicht den Inhalt.

Phase 6 (Tests in `UploadApiTest`, `ExportApiTest`, `ExportFilterResultTest`, `FilterApiTest`, `OpsWriteApiTest`, `BodyLimitTest`;
Real-Server-Tests siehe architecture.md §15): Upload-Routen ohne Session und ohne CSRF-Token, Größen- und
Reihenfolgefehler, fremde und unbekannte Upload-IDs, nur kanonische Region-Dateien werden entpackt, unbekannte oder fremde
Filter-Ergebnisse werden abgelehnt. Nicht umgesetzt (offen): zufälliges Fuzzing mit manipulierten ZIPs (die Unit-Tests von `UploadApiTest` decken gezielte Fälle ab:
unsichere Eintragsnamen, abgeschnittene und beschädigte Archive, Größenlimits) und Slowloris gezielt auf Upload-Teilen (die allgemeinen
Zeitlimits gelten auch dort). (Der Download einer fremden
Export-ID ist seit Phase 8 getestet, siehe oben.)

Phase 5 (umgesetzt in `OpsApiTest`, `BodyLimitTest`, `PlanStoreTest`, Stand 26.10.2026): Plan fremder Session oder fremden Accounts verwenden, abgelaufenen oder bereits verbrauchten Plan
ausführen, Ausführung ohne `backupConfirmed`, mit falschem Passwort oder TOTP und ohne frische Prüfung (früherer Step-up
darf nicht reichen), OP-Entzug zwischen Planen und Ausführen, Ablehnung großer Bodies über dem Limit sowie das Verhalten bei
belegten Slots für große Bodies (die damals bekannte Einschränkung wurde in Phase 9 behoben, siehe §8 und §8a).
