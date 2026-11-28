# MCASeServer hinter einem Reverse-Proxy

Ein Reverse-Proxy (nginx, Caddy) terminiert HTTPS, holt Zertifikate und verteilt Anfragen; das Panel selbst bleibt an
`127.0.0.1` gebunden. Das ist der empfohlene Weg, wenn eine eigene Domain vorhanden ist. Die Grundsätze zu Sicherheit stehen in
[`security.md`](security.md) (§6 und §15), die Installation in [`installation.md`](installation.md).

> **Backups:** MCASeServer legt **keine** automatischen Backups an. Vor jeder schreibenden Operation selbst ein aktuelles
> Backup der Welt erstellen ([`backup.md`](backup.md)). Ein Proxy ändert daran nichts.

## 1. Grundregeln

- **HTTPS ist Pflicht** für Anmeldung und alle angemeldeten Routen. Hinter einem Proxy gilt eine Anfrage als sicher, wenn
  der Proxy in `network.trustedProxies` steht **und** `X-Forwarded-Proto: https` meldet.
- Das Panel gehört auf eine **eigene Origin** (eigene Subdomain wie `panel.example.com` oder eigener Port), nicht auf einen
  Unterpfad einer Domain mit anderen Anwendungen. Das Session-Cookie hat zwingend `Path=/`.
- Der Proxy muss die ursprünglichen Client-Adressen weiterreichen (`X-Forwarded-For`), sonst gelten alle Clients als eine
  Adresse (gemeinsames Anmelde-Limit, Aussperren des Admins möglich).
- Der Proxy darf **nichts cachen**: Das Panel sendet `Cache-Control: no-store` für API und HTML. Kein `proxy_cache` für
  `/api/`.
- Das Panel wertet `X-Forwarded-For` und `X-Forwarded-Proto` nur aus, wenn die direkte Gegenstelle in `network.trustedProxies`
  steht. `X-Forwarded-Host` und `Forwarded` (RFC 7239) werden nicht ausgewertet.

## 2. Konfiguration des Panels

```json
"network": {
  "bindAddress": "127.0.0.1",
  "port": 8124,
  "publicBaseUrl": "https://panel.example.com",
  "trustedProxies": ["127.0.0.1/32"]
},
"rateLimits": {
  "maxConnectionsPerIp": 128
}
```

| Schlüssel | Bedeutung hinter dem Proxy |
|---|---|
| `network.publicBaseUrl` | **Pflicht.** Die Adresse, die der Browser sieht, ohne Pfad. Daraus leiten sich die erlaubten `Host`- und `Origin`-Werte ab. |
| `network.allowedHosts` | Weitere erlaubte `Host`-Werte, wenn das Panel unter mehreren Namen erreichbar sein soll. |
| `network.trustedProxies` | Adresse des Proxys aus Sicht des Panels. Auf demselben Host `127.0.0.1/32` (und ggf. `::1/128`), bei Docker/Pterodactyl das Bridge-Gateway (z. B. `172.18.0.1/32`). **Nie** `0.0.0.0/0`. |
| `rateLimits.maxConnectionsPerIp` | Das Limit wird pro **Gegenstelle** gezählt. Hinter einem Proxy ist das der Proxy selbst: Alle Nutzer teilen sich die 16 Verbindungen des Standardwerts. Für mehrere gleichzeitige Nutzer oder viele Kartenkacheln den Wert anheben (z. B. auf 128); `rateLimits.maxConnections` begrenzt weiterhin die Gesamtzahl. |

### Host- und Origin-Prüfung

- Hinter einem Proxy werden Loopback-Hosts (`localhost`, `127.0.0.1`) **nicht** akzeptiert. Ohne `publicBaseUrl` oder
  `allowedHosts` beantwortet das Panel jede Anfrage mit `421`.
- Der erlaubte `Host` ist der Host aus `publicBaseUrl`. Bei Standardports (443 bei `https`, 80 bei `http`) wird der Port
  weggelassen; bei jedem anderen Port gehört er in den Wert (`panel.example.com:8443`).
- nginx’ `$host` enthält **nie** einen Port. Läuft das Panel öffentlich auf einem anderen Port als 443, wird deshalb
  `proxy_set_header Host $http_host;` benötigt, sonst antwortet das Panel mit `421`.
- Bei jedem `POST` muss der `Origin` (ersatzweise `Referer`) einer erlaubten Origin entsprechen **und** das Schema muss zur
  tatsächlichen Verbindung passen: `https` nur, wenn der Proxy `X-Forwarded-Proto: https` sendet.
- Anfragen an `/api/` mit `Sec-Fetch-Site: cross-site` oder `same-site` weist das Panel mit `403` (`cross_site_request`) ab.
  Der Browser des Operators sendet `same-origin`; ein Proxy sollte den Header nicht verändern.
- Kommen `X-Forwarded-*`-Header von einer Loopback-Gegenstelle, die **nicht** in `trustedProxies` steht, behandelt das Panel
  die Anfrage als entfernte, unverschlüsselte Anfrage: Anmeldung verweigert, einmalige Warnung im Log
  („received X-Forwarded-* headers ... not in network.trustedProxies“).

## 3. nginx

```nginx
server {
    listen 443 ssl;
    http2 on;
    server_name panel.example.com;

    ssl_certificate     /etc/letsencrypt/live/panel.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/panel.example.com/privkey.pem;

    # Große Bodies des Panels sind höchstens 4 MiB + 64 KiB (Selektionen, Upload-Teile zu 3 MiB).
    client_max_body_size 5m;

    location / {
        proxy_pass http://127.0.0.1:8124;
        proxy_http_version 1.1;
        proxy_set_header Connection        "";
        proxy_set_header Host              $host;   # bei Port ungleich 443: $http_host
        proxy_set_header X-Forwarded-For   $remote_addr;
        proxy_set_header X-Forwarded-Proto $scheme;

        # Antworten (Kacheln, Exporte) nicht zwischenspeichern; große ZIP-Downloads laufen so ohne Temp-Dateien durch.
        proxy_buffering off;
        proxy_read_timeout 300s;
        proxy_send_timeout 300s;
    }
}

server {
    listen 80;
    server_name panel.example.com;
    return 301 https://$host$request_uri;
}
```

Hinweise:

- `X-Forwarded-For $remote_addr` überschreibt vom Client gesendete Werte. Das ist gewollt, wenn nginx der einzige Proxy ist.
  Stehen mehrere Proxys hintereinander, `$proxy_add_x_forwarded_for` verwenden und alle Zwischen-Proxys in
  `network.trustedProxies` eintragen; das Panel nimmt die am weitesten rechts stehende Adresse, die nicht selbst
  vertrauenswürdig ist.
- Die Request-Pufferung von nginx (Standard) bleibt eingeschaltet. Sie schützt das Panel vor langsamen Clients, denn das
  Panel verlangt, dass eine Anfrage binnen 10 Sekunden nach dem ersten Byte vollständig ankommt.
- Es gibt **keinen** SSE-Stream; der Fortschritt von Aufträgen wird per Polling abgefragt. `proxy_buffering off` dient
  allein dem Streamen großer Downloads.
- Kein `proxy_cache`, keine `add_header`-Zeilen für `Content-Security-Policy` und ähnliche Header: Das Panel setzt sie selbst.
- Zertifikat erneuern (Let’s Encrypt) betrifft nur nginx, nicht das Panel.

## 4. Caddy

```caddy
panel.example.com {
    request_body {
        max_size 5MB
    }
    reverse_proxy 127.0.0.1:8124 {
        # Antworten sofort weiterreichen (große Downloads).
        flush_interval -1
    }
}
```

Caddy holt Zertifikate selbst, setzt `X-Forwarded-For`, `X-Forwarded-Proto` und `X-Forwarded-Host` und reicht den
ursprünglichen `Host` (inklusive eines nicht standardmäßigen Ports) unverändert weiter. Mit einem Port ungleich 443 muss
`publicBaseUrl` den Port enthalten. `X-Forwarded-Host` wertet das Panel nicht aus.

Läuft Caddy nicht auf demselben Host, die Adresse des Caddy-Servers in `network.trustedProxies` eintragen.

## 5. Zeitlimits und Größen des Panels

| Wert | Panel | Folge für den Proxy |
|---|---|---|
| JSON-Body | 256 KiB | Standard für alle Routen. |
| Großer Body | 4 MiB + 64 KiB | Nur `POST /api/ops/plan`, `/api/export`, `/api/image-export`, `/api/filter/run`, `/api/uploads/chunk`. `client_max_body_size 5m` genügt; Uploads kommen in Teilen zu höchstens 3 MiB (Base64), nie als ein großer Body. |
| Große Bodies gleichzeitig | 2 insgesamt, je ein Slot pro Client-Adresse (Proxys auf der Gegenstelle und Loopback sind ausgenommen) | Nur mit gültiger Session. Hinter einem Proxy teilen sich alle Nutzer die zwei globalen Slots; weitere große Anfragen erhalten kurz `503`. |
| Vollständige Anfrage | 10 s ab dem ersten Byte | Langsame Clients darf der Proxy pufferen. |
| Bearbeitung inkl. Antwort | 60 s (bei Downloads fortschrittsbasiert) | `proxy_read_timeout` großzügig lassen. |
| Leerlauf zwischen Anfragen | 30 s | Keep-Alive zum Panel (`proxy_http_version 1.1`, `Connection ""`) funktioniert; das Panel schließt untätige Verbindungen nach 30 s. |
| Header | 16 KiB, höchstens 100 | Cookies und Header nicht aufblähen. |
| Pipelining | höchstens 8 wartende Anfragen und 1 MiB wartender Body-Bytes je Verbindung | Überschreitung schließt die Verbindung. |

## 6. Fehlerbilder

| Symptom | Ursache | Abhilfe |
|---|---|---|
| `421` (`misdirected_request`) bei jeder Anfrage | `Host` nicht erlaubt: `publicBaseUrl`/`allowedHosts` fehlt oder passt nicht (Port!) | `publicBaseUrl` setzen; bei Port ungleich 443 `$http_host` nutzen |
| `403` `https_required` oder Seite „HTTPS erforderlich“ | `X-Forwarded-Proto` fehlt oder der Proxy steht nicht in `trustedProxies` | Header setzen; Proxy-Adresse eintragen (Log-Warnung beachten) |
| `403` `origin_rejected` bei `POST` | `Origin` passt nicht zu `publicBaseUrl` oder das Schema stimmt nicht mit `X-Forwarded-Proto` überein | `publicBaseUrl` mit dem Schema und Host des Browsers abgleichen |
| `403` `cross_site_request` | Anfrage mit `Sec-Fetch-Site: cross-site` oder `same-site` (anderer Ursprung, z. B. eingebettete Seite) | Panel nur direkt unter seiner eigenen Origin aufrufen |
| `403` `forbidden` | `network.ipAllowlist` schließt die Client-Adresse aus (oder der Proxy meldet eine falsche) | Allowlist prüfen; `X-Forwarded-For` kontrollieren |
| `401` `unauthenticated` für ein gerade eingeloggtes Konto | Cookie wird nicht gesendet: Domain-/Schema-Wechsel, `Secure`-Cookie über HTTP | Immer über die HTTPS-Adresse zugreifen |
| `413` bei Planung, Export oder Upload | Proxy begrenzt den Body zu klein | `client_max_body_size 5m` bzw. `max_size 5MB` |
| `503` bei großen Anfragen | Beide Slots für große Bodies belegt | kurz warten und erneut senden |
| Verbindungen werden geschlossen, wenn mehrere Nutzer arbeiten | `rateLimits.maxConnectionsPerIp` zu klein, da alle über die Proxy-Adresse kommen | Wert erhöhen |
| Alle Nutzer teilen sich das Anmelde-Limit | `X-Forwarded-For` fehlt oder Proxy nicht vertrauenswürdig | Header setzen, `trustedProxies` prüfen |
