# gtun

Emergency proxy for internet-cutoff days: a local SOCKS5 proxy on
`127.0.0.1:1080` whose TCP connections are batched through a Google Apps
Script relay to a Cloudflare Worker (Durable Object holding the real
sockets). If Google stays reachable while the rest of the internet is cut,
messaging still works.

- Proxy only, no VPN/TUN. Point v2rayNG (or any SOCKS5 client) at
  `127.0.0.1:1080`.
- Enter your relay URL(s) and key in the app. Nothing is embedded.
- Multiple relays round-robin to spread the Apps Script quota
  (20,000 UrlFetch calls/day per Google account).
- K=8 overlapping relay calls, per-connection sequence numbers,
  adaptive polling to save quota.
- "Connected" is shown only after a real fetch through the tunnel succeeds.
- TCP only; UDP/QUIC is not carried.

Built with AI assistance, directed and live-tested by the owner.
