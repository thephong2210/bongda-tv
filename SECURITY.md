# Security Policy

## Scope & Architecture

**Bóng Đá TV** is a client-only Android TV / Google TV live streaming player with no accounts, analytics SDKs, ad networks, or remote telemetry.

### Built-in Hardening Controls
- **Loopback-only HLS proxy:** `LiveSyncHlsProxyServer` binds strictly to `127.0.0.1` on an ephemeral port, reads HTTP request/header lines via a bounded strict-ASCII byte-level reader that stops strictly before buffering past `4096` bytes (request line -> `414`) or `8192` bytes / `64` headers (`431`) and rejects bare CR (including at EOF), control/non-ASCII bytes, and malformed request/header syntax (`400`) with graceful half-close teardown, enforces bounded HTTP workers (`2–12` threads, `32`-slot queue, `503` backpressure), validates integer session tokens, segment sequences, and asset IDs, parses HLS `#EXT-X-MAP`/`#EXT-X-KEY` attributes quote-aware and proxies HTTP(S) URIs through `/session/<tok>/asset/<id>` via `DohHttpClient` (`METHOD=NONE` and non-HTTP(S) URIs untouched, CRLF-sanitized `Content-Type`, atomic `AssetPayload` caching, bounded `64` entries / `2 MB` per asset / `4 MB` total per session), and closes sockets cleanly.
- **Anti-OOM bounded I/O (OkHttp 4.12.0):** `DohHttpClient` enforces strict byte caps on every response and both HTTP `Content-Encoding: gzip` and raw gzip decompression streams (`64 KB` DoH JSON, `4 MB` API JSON, `2 MB` club crests, `2 MB` per proxied init/key asset, `16 MB` per TS/fMP4 segment); `LiveSyncHlsProxyServer` caps per-session ring buffers at `24 MB` video (`18` segments) / `6 MB` audio (`45` segments) plus `4 MB` cached assets; and `MatchDiskCache` enforces a `1 MB` schema-versioned cache limit.
- **Input & header sanitization:** `HttpStreamPolicy` validates `http://`/`https://` schemes, rejects control characters/whitespace in URLs, truncates upstream-influenced header values at the first CR/LF to prevent header injection, strips outer `Referer` headers where CDNs reject them, and strips SVG/unsafe crest URLs.
- **Backup & data extraction locked down:** `android:allowBackup="false"`, `res/xml/backup_rules.xml` (`android:fullBackupContent`), and `res/xml/data_extraction_rules.xml` (`android:dataExtractionRules`) exclude all cloud backup and device-to-device transfer domains.
- **System-CA-only TLS & cleartext posture:** `res/xml/network_security_config.xml` explicitly restricts `<trust-anchors>` to `<certificates src="system" />` (rejecting user-installed CAs) with no custom `TrustManager` or permissive `HostnameVerifier`, and redundant `android:usesCleartextTraffic="true"` was removed from `AndroidManifest.xml` (`minSdk 24`). Cleartext HTTP (`cleartextTrafficPermitted="true"`) remains enabled strictly for the loopback `127.0.0.1`/`localhost` HLS proxy and third-party HTTP live streams.
- **Known residual DNS pool behavior:** `DohHttpClient.resolveSmart` bounds system DNS waits to `2.5s` on `ThreadPoolExecutor(core=4, max=4, queue=4, AbortPolicy)` with `allowCoreThreadTimeOut(true)`, purges cancelled futures on timeout, and restores interrupt state on `InterruptedException`. Because POSIX/Android `getaddrinfo` is uninterruptible, up to 4 threads can remain occupied while an ISP resolver is completely blackholed, and up to 4 queued callers can still wait `2.5s`; excess requests reject immediately via `AbortPolicy` and fall straight through to DoH.

## Supported Versions

| Version | Supported |
|---------|-----------|
| 2.2.x   | Yes       |
| < 2.2   | No        |

## Reporting a Vulnerability

Please report security issues privately via GitHub Security Advisories on the repository rather than opening a public issue.
