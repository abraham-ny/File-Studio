# FileShare

Share folders read-only with other devices on the local network.

## Parts
- `workers/file-share` (Go, `presentation.mode = "background"`, so not listed as a tool): one long job. Starts an HTTP server, reports `item` kind `server` (port, key, urls, local_url, qr rows, share names) and kind `access` (one per request), stops on cancel (closed stdin) or when the time limit ends. Summary: requests, bytes_sent, reason, notice.
- `ShareManager` (shell): starts/stops the job (not recorded in job history), keeps the last 200 access entries, never starts by itself, never restarts after the app quits.
- `FileShareView`: toolbar button and Home quick action ("Share files"). Folder list, options, start/stop, address list with Copy, QR (black on white), access key, access table.

## Settings
`share.folders` (one path per line), `share.port` (8765; if busy the next 19 ports are tried; 0 = any free port), `share.requireKey` (true), `share.autoStopMinutes` (60; 0 = never), `share.includeHidden` (false), `share.localName` (filestudio; empty = no mDNS).

## Safety rules (each has a test)
- Only loopback, private (RFC 1918 / fc00::/7) and link-local clients are served; anything else gets 403, even if a router forwards the port.
- Access key (12 random bytes, base64url) unless turned off. `?k=` sets an HttpOnly, SameSite=Strict cookie and redirects to the clean address. 10 wrong keys within a minute from one device lock that device out for the rest of the minute.
- GET/HEAD only; everything else is 405. Nothing is ever written.
- Paths are cleaned and each component checked; the real path (symbolic links resolved) must stay inside the shared folder, otherwise 404. Folders that are a whole drive are refused.
- Never served or listed: names like `.env`, `.env.*`, `id_rsa*`, `id_ed25519*`, `id_ecdsa*`, `*.pem`, `*.key`, `*.pfx`, `*.p12`, `*.kdbx`, `wallet.dat`, `*.keystore`, `credentials*`, `*password*`, `*.ppk`, `authorized_keys`, `known_hosts`, and temporary files. Hidden files only if the person chose that. Ignore List patterns apply.
- `.html .htm .xhtml .svg .xml .js .mjs .hta` are sent as downloads; file responses carry `Content-Security-Policy: sandbox`, `X-Content-Type-Options: nosniff`, no caching. Names in listings are HTML-escaped.
- At most 64 requests at once (503 beyond), header read timeout 10 s, header size 16 KB. Range requests work (resumable downloads, video seeking).

## Address, QR and local name
- Addresses are the computer's private IPv4 addresses (home networks first). The QR encodes the first one including the key (own encoder: byte mode, level M, versions 1-10, up to 213 bytes; decoded successfully with OpenCV for versions 3, 5, 6 and 10).
- `.local` name: a minimal mDNS responder (UDP 5353, A records only, announces at start). Best effort; if the port is unavailable a warning is shown. Works with systems whose resolver uses mDNS (macOS, iOS, Windows 10+, most Linux); Android browsers often do not.

## Not built / not verified
Uploads, folder ZIP download, HTTPS, per-device approval, IPv6 addresses in the list. Not tried with real phones, routers, firewalls or on Windows/macOS.
