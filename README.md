# gtun

Emergency proxy for internet-cutoff days: a local SOCKS5 proxy on
`127.0.0.1:1080` whose TCP connections are batched through a Google Apps
Script relay to a Cloudflare Worker (Durable Object holding the real
sockets). If Google stays reachable while the rest of the internet is cut,
messaging still works.

- Proxy only, no VPN/TUN. Point v2rayNG (or any SOCKS5 client) at
  `127.0.0.1:1080`.
- Enter your relay URL(s) and key in the app. Nothing is embedded.
- End-to-end encrypted (protocol v2): every relay call is AES-256-GCM
  encrypted between the app and the Worker (key material is SHA-256 of
  your key). The key itself is never sent; the Apps Script relay only
  forwards ciphertext and cannot see destinations or payload.
- Selectable Google SNI fronting: pick which Google hostname
  (www/mail/drive/... .google.com) the network sees as SNI; the relay
  host travels in the HTTP Host header, including the redirect hop.
  `script.google.com (direct)` disables fronting. Only Google domains
  can work (the edge certificate must match the SNI), and the chosen
  name must resolve in DNS.
- Multiple relays round-robin to spread the Apps Script quota
  (20,000 UrlFetch calls/day per Google account).
- Relay-call concurrency scales with bytes in flight (1-2 calls for light
  messaging, up to 8 for bulk), per-connection sequence numbers, adaptive
  polling and small-write coalescing to save quota. The app shows calls/min.
- APKs are signed with the fixed debug keystore in `app/keystore/` (debug
  only, public on purpose) so updates install over the previous version.
  Builds before build-7 used a per-run CI debug key: uninstall once when
  moving to build-7, after that updates overlay.
- "Connected" is shown only after a real fetch through the tunnel succeeds.
- TCP only; UDP/QUIC is not carried.

Built with AI assistance, directed and live-tested by the owner.
