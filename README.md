<div align="center">

# ⚽ Bóng Đá TV

**Ultra-lean 1.54 MB Android TV / Google TV live football broadcast player with 4K UHD / HDR10 / HLG / Dolby Vision / AV1 playback readiness, Dual-Stream A/V Sync Proxy (with demuxed CMAF audio & HTTP byte-range), Dynamic MPEG-TS Audio Repackaging, Adaptive 50/60 Hz VSYNC Frame Pacing, Atomic Offline Disk Cache & built-in DoH DNS bypass (OkHttp 4.12.0).**

[![Android CI](https://github.com/thephong2210/bongda-tv/actions/workflows/ci.yml/badge.svg)](https://github.com/thephong2210/bongda-tv/actions/workflows/ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%7C%20Google%20TV-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![API](https://img.shields.io/badge/API-24%E2%80%9334-0F172A?logo=android&logoColor=22C55E)](#)
[![Media3](https://img.shields.io/badge/Media3-ExoPlayer%201.4.1-38BDF8)](#)
[![APK Size](https://img.shields.io/badge/Release%20APK-1.54%20MB-FBBF24)](#)
[![Tests](https://img.shields.io/badge/Unit%20Tests-106%20passing-22C55E)](#)
[![Lint](https://img.shields.io/badge/Android%20Lint-0%20errors%20%7C%205%20advisories-22C55E)](#)
[![License: MIT](https://img.shields.io/badge/License-MIT-22C55E.svg)](LICENSE)

<img src="docs/screenshots/home.png" alt="Bóng Đá TV OLED Broadcast Dashboard on 1080p Smart TV Pro" width="92%" />

*Real 1920×1080 screenshot captured directly from a TCL Google TV (`Smart_TV_Pro`).*

</div>

---

## Why This Repo Stands Out

Most Android TV streaming apps wrap a single WebView or crash on low-RAM televisions. **Bóng Đá TV v2.2.0** is engineered from scratch in pure Java (**1.54 MB / 1,573.1 KB** single-DEX R8-shrunk APK, **zero heavy image libraries, zero Compose/Kotlin/ConstraintLayout bloat**) to solve four notoriously hard live-broadcast problems:

### 1. Dual-Stream Live A/V Sync Proxy (`LiveSyncHlsProxyServer` + `TsAudioRepackager`)
Pair **any clean 4K UHD / 1080p stadium video feed** with **any independent Vietnamese commentary feed** — and sync them live with your TV remote (**`±0.25s` / `±1s` / `±5s` / `0s Reset` / `Về LIVE`**).
- **Dynamic PAT/PMT MPEG-TS rewriting:** Parses `PAT`/`PMT` dynamically by `stream_type` (handles inverted PIDs like audio `0x100` / video `0x101`), preserves only complete ISO/IEC 13818-1 TLV descriptors, and strips video PID cleanly so Media3's `HlsSampleStreamWrapper` never stalls waiting on a missing video sample queue.
- **ADTS + ID3v2.4 `PRIV` packing:** When audio is AAC-ADTS (`0x0F`), extracts PES payloads, detects ADTS sync, and prepends Apple HLS `com.apple.streaming.transportStreamTimestamp` 90 kHz PTS headers (33-bit masked) for sample-accurate Media3 timing.
- **Adaptive 4K / low-RAM ring buffer, demuxed CMAF audio & HTTP byte-range:** Retains up to `18` video segments and `45` audio segments (`6 MB` cap), scaling video memory tiers across hardware classes (`16 MB` seg / `24 MB` proxy / `36 MB` ExoPlayer target on low-RAM `<128 MB` or non-4K devices; `24 MB` / `32 MB` / `48 MB` on `128–255 MB` 4K TVs; `32 MB` / `64 MB` / `64 MB` on `>=256 MB` 4K TVs). Proxies RFC 8216 demuxed `#EXT-X-MEDIA:TYPE=AUDIO` renditions even when `CODECS` lists both video and audio (preserving `NAME`/`LANGUAGE`/`CHANNELS`/`CHARACTERISTICS`, stripping dangling `SUBTITLES`/`CLOSED-CAPTIONS`, synchronizing child session lifecycle to prevent leaks, and surfacing demuxed stats as `A-DMX` in Stats for Nerds). Supports HTTP `Range:` (`206 Partial Content` + `Content-Range` + `Accept-Ranges: bytes` + `416 Range Not Satisfiable`) on `/asset/{id}` and `/seg/{seq}`, `#EXT-X-MAP` (`BYTERANGE` rebased to `@0`) and `#EXT-X-BYTERANGE` upstream fetching, per-segment & asset request coalescing, `/session/<tok>/asset/<id>` (`64` entries / `2 MB` each / `4 MB` total per session, atomic `AssetPayload` caching) over `DohHttpClient` with DoH DNS bypass, `Referer`/`Origin` forwarding, quote-aware HLS attribute parsing, `METHOD=NONE` / non-HTTP(S) URIs untouched, and `Content-Type` preservation, keeps encrypted MPEG-TS segments as `.ts`, propagates `#EXT-X-ENDLIST` for VOD/replays, preserves fMP4/CMAF (`.m4s`/`.mp4`/`.m4a`) verbatim (preferring `.m4a` / `audio/mp4` when `audio/mp4` header or ambiguous `audioOnly` fallback applies), caps HTTP worker threads (`503` backpressure with RFC 7230 graceful teardown), and self-heals expired CDN variant URLs (403/404/410) with `#EXT-X-DISCONTINUITY` insertion.
- **4K UHD / HDR10 / HLG / Dolby Vision / AV1 capability policy & audio probing (`VideoQualityPolicy` + `DualSyncPlayerController` + `LiveSyncHlsProxyServer`):** Probes hardware decoders accurately for `4K50` vs `4K59.94/60`, separates `HDR10`/`HDR10+`/`HLG` from `Dolby Vision`-only displays, probes `AC-3`/`EC-3`/Atmos audio decoders (`supportsAudioCodecToken`), ranks variants `DV > allowed HDR > SDR > unsupported HDR` (hard-blocking `dvh1`/`dvhe` on non-DV devices at all heights, hard-gating unsupported codecs at `>= 1800p`, and soft-demoting unverified `> 1080p` codecs such as `2560x1440` AV1 on non-AV1 TVs below `<= 1080p` tiers), selects optimal physical display refresh cadence (e.g. `50 Hz`/`100 Hz` for 50 fps, `60 Hz`/`120 Hz` for 60 fps), falls back to `AdaptiveFramePacer.getFormatFrameRate()` when `Format.frameRate <= 0`, guards 4K→1080p decoder fallback strictly to `> 1080p` failing formats/sources, exposes active `1080p (Hạ)` fallback state in the Quality HUD pill and picker, and supports clean VOD replay/seeking (`STATE_ENDED` `Phát lại` / `Phát từ đầu`, `◄/►` `±10s`, `CH±` `±30s`, and safe `MEDIA_PAUSE` no-op at end) for `#EXT-X-ENDLIST` football replays.
- **Independent commentary-only reconnect & seamless BLV switching:** Switching commentators in the picker, failing over across backups, or recovering from transient audio CDN blips keeps the 4K/1080p video feed playing uninterrupted.
- **Strict offset clamp + bounded ASCII HTTP server:** Enforces `-30s…+60s` deltas cleanly, parses HLS `BANDWIDTH=` with attribute boundaries (never matching `AVERAGE-BANDWIDTH=`), ignores `#EXT-X-I-FRAME-STREAM-INF`, supports HTTP `HEAD` and `HTTP/1.0`+`HTTP/1.1`, and uses a bounded strict-ASCII byte-level line reader rejecting oversized request lines (`414`), oversized/excess headers (`431`), and bare CR (including at EOF), control/non-ASCII bytes, or malformed request/header syntax (`400`) before buffering past the cap.

### 2. Zero-Allocation Hardware VSYNC Frame Pacer (`AdaptiveFramePacer` + `SmoothVideoRenderer`)
Smart TVs frequently report **60 Hz** via Android `Display.getRefreshRate()` while the physical panel actually runs at **50 Hz** (20 ms VSYNC). Standard ExoPlayer release quantization beats into ugly 20 ms / 60 ms judder during fast football camera pans.
- Observes real hardware `OnFrameRenderedListener` deltas, locks onto true 50 / 59.94 / 60 Hz panel periods, preserves measured hardware timing across seeks, and continuously smooths release timestamps with **zero per-frame allocations** on the playback hot path.

### 3. Shared DoH DNS Bypass, Atomic Disk Cache & Anti-OOM Networking (`DohHttpClient` + `HttpStreamPolicy` + `MatchDiskCache`)
- **Shared singleton `DohHttpClient` (OkHttp 4.12.0)** reuses TLS sessions, HTTP connection pools, and smart DNS cache across `MainActivity` → `PlayerActivity` for faster match switching and lower RAM.
- Automatic **Cloudflare (`1.1.1.1`) / Google (`8.8.8.8`) DNS-over-HTTPS** fallback when ISP DNS returns poisoned loopback (`127.0.0.1` / `::1`) addresses (IPv4-preferred, bounded 64 KB DoH JSON guard).
- Bounded response & gzip decompression guards (4 MB API / 2 MB crest image / 2 MB proxied init/key asset / 16–32 MB adaptive per TS/fMP4 segment) with single-array in-place growth past `Content-Length`, overflow-safe HTTP byte-range fetching with `Accept-Encoding: identity` and safe gzip rejection on `Range` `200`/`206` responses, CRLF-safe HTTP header truncation, and strict `http`/`https` URL validation.
- **Atomic JSON disk cache (`MatchDiskCache`):** Instant cold-boot rendering with stale-age indicator (`Đã lưu · 5p trước` / `Ngoại tuyến · dữ liệu cũ`) and automatic offline resilience.

### 4. Cinema-Grade OLED Broadcast UI (10-Foot Couch UX & WCAG AA)
- **Featured Hero Spotlight** (deduplicated from the match grid when >= 2 matches exist so 5 unique matches fit above the fold!) with real club crests on rounded stadium badges, live status (`H1`, `HT`, `H2`, `HP`, `PEN`), reduced-motion-aware pulsing `LIVE` badge (`#DC2626`, **4.83:1** WCAG AA contrast), dual-sync badge, and instant `XEM NGAY` CTA.
- **Flicker-free `DiffUtil` match grid** keeps D-pad focus locked on the active card across 60s live score auto-refreshes, with flat XML layouts (zero nested weights), HT scoreline, and crisp broadcast red-card icons.
- **Smart Vietnamese league filter chips** with horizontal fading edge, clean non-truncated labels (`AFC Champions`, `Cúp C1`, `V-League`…), concurrent multi-source aggregation preferring live score/status over stale duplicates, expanded club alias deduplication, and full `strings.xml` externalization (zero hardcoded UI text).
- **Lightweight `TeamLogoLoader`:** 4 MB LRU cache over shared `DohHttpClient` with request coalescing (`WeakReference` fan-out), `onTrimMemory` eviction on low-RAM TVs, failed-URL retry on manual refresh, and safe stadium monogram badges.
- **Pro Player HUD:** live clock, visual sync offset meter (`-30s…0…+60s`), cancellable fade animations, semantic icon tint restoration, hardware-aware Quality picker & active `1080p (Hạ)` fallback indicator, independent Stadium/BLV volume mixer, Aspect Ratio cycle (`Vừa khung` / `Lấp đầy` / `Phóng to`), quick live match switcher with `DUAL` tags, custom dark TV picker dialogs, progressive video reconnect backoff, and **Stats for Nerds v2** overlay (video/audio codecs, HDR/DV range, hardware decoder & device caps, buffer ahead in seconds, panel VSYNC/mismatch/phase, dropped/rebuffers, proxy `V-BUF`/`A-BUF`/`A-DMX` HTTP code/latency/cache).

---

## Architecture

```mermaid
flowchart LR
    APIs["Live Schedule & Stream APIs"] --> Repo["MatchRepository<br/>(Concurrent Fetch + Alias Merge)"]
    Repo --> DoH["DohHttpClient<br/>(1.1.1.1 / 8.8.8.8 DoH + Anti-OOM)"]
    Repo --> UI["MainActivity & Hero Spotlight<br/>(OLED Broadcast + TeamLogoLoader)"]
    UI --> Player["PlayerActivity<br/>(Visual Sync HUD + Stats Overlay)"]
    Player --> Controller["DualSyncPlayerController<br/>(Video Master + Audio Slave)"]
    Controller --> Proxy["LiveSyncHlsProxyServer<br/>(Rolling Ring Buffer + Retry)"]
    Proxy --> Repack["TsAudioRepackager<br/>(Dynamic PAT/PMT + ID3 PRIV AAC)"]
    Controller --> Pacer["SmoothVideoRenderer +<br/>AdaptiveFramePacer (50/60 Hz VSYNC)"]
```

---

## TV Remote Controls

| Key | Home Screen | Player Screen |
|-----|-------------|---------------|
| **OK / Enter** | Open match player | Play / Pause (Replay at VOD end) |
| **Long-press OK** | Pin / Unpin Favorite | — |
| **◄ / ►** | Navigate chips & cards | Instant BLV sync **±1s** (VOD replay: seek **±10s**) |
| **CH+ / CH- (FF / REW)** | — | Coarse BLV sync **±5s** (VOD replay: seek **±30s**) |
| **▲ / ▼ / MENU** | Refresh (`MENU`) | Toggle Full Control HUD |
| **INFO** | — | Toggle **Stats for Nerds** + HUD |
| **YELLOW** | Toggle Favorite on Hero | — |
| **GREEN / SEARCH** | Open Match Search | — |
| **BACK** | Clear search / Focus tabs | Hide Stats / Hide HUD / Exit |

---

## Quick Start

### Build & Run Unit Tests
```bash
./gradlew testDebugUnitTest lintDebug assembleRelease
```

### Build & Sideload to Android TV / Google TV over Wi-Fi (PowerShell)
```powershell
.\build-and-install.ps1 -TvHost 192.168.1.13
```
Or build APK only without ADB:
```powershell
.\build-and-install.ps1 -BuildOnly
```
Release APK output: `app/build/outputs/apk/release/app-release.apk` (**1.54 MB / 1,573.1 KB**, single DEX).

---

## Quality Metrics (`v2.2.0`)

| Metric | v2.0.0 | v2.1.0 | v2.2.0 |
|--------|--------|--------|--------|
| Release APK Size | 1,485,633 B | 1,484,322 B | **1,610,860 B** (`1.54 MB`) |
| Unit & Integration Tests | 17 passing | 38 passing | **106 passing** (0 failures) |
| Android Lint Issues | 100 warnings | 4 advisories | **5 advisories** (4 `GradleDependency` + 1 intentional `InsecureBaseConfiguration`; 0 errors) |
| Hardcoded XML/Java UI Strings | 76 warnings | 0 | **0** (100% `strings.xml`) |
| Layout Nested Weights / Overdraw | 2 / 1 | 0 / 0 | **0 / 0** |
| WCAG AA `LIVE` Badge Contrast | 3.76:1 (`#EF4444`) | 4.83:1 (`#DC2626`) | **4.83:1** (`#DC2626`) |

---

## Project Structure

```text
app/src/main/java/com/bongda/tv/
├── model/       FootballMatch, StreamSource, MatchSessionCache
├── net/         DohHttpClient, HttpStreamPolicy, MatchDiskCache,
│                MatchRepository, MatchFilterAndSorter, TeamLogoLoader
├── proxy/       LiveSyncHlsProxyServer, TsAudioRepackager
├── player/      DualSyncPlayerController, AdaptiveFramePacer,
│                SmoothVideoRenderer, VideoQualityPolicy,
│                SyncPrefsStore, MatchPrefsStore
└── ui/          MainActivity, MatchAdapter, PlayerActivity

app/src/test/java/com/bongda/tv/
├── net/         DohHttpClientTest, HttpPolicyAndProxyTest, MatchDiskCacheTest,
│                MatchFilterAndSorterTest, MatchRepositoryTest
├── player/      AdaptiveFramePacerTest, DualSyncOffsetTest, VideoQualityPolicyTest
├── proxy/       LiveSyncHlsProxyServerTest, TsAudioRepackagerTest
└── ui/          MatchAdapterTest, PlayerActivityTest
```

---

## Tiếng Việt — Tóm tắt nhanh

**Bóng Đá TV v2.2.0** là ứng dụng xem bóng đá trực tiếp siêu nhẹ (**1.54 MB / 1,573.1 KB**) thiết kế riêng cho **Android TV / Google TV**:
- **Sẵn sàng 4K UHD / HDR10 / HLG / Dolby Vision / AV1 & ghép Hình + BLV Tiếng Việt độc lập**: giữ giao diện thuần bóng đá (đã gỡ tab `4K HDR/DV` demo không phải bóng đá); tự nhận diện phần cứng giải mã `4K50`/`4K60`, âm thanh `AC-3`/`EC-3`/Atmos, xếp hạng `DV > HDR > SDR`, chặn `dvh1`/`dvhe` trên TV không có DV, hạ ưu tiên `1440p` AV1 trên TV không hỗ trợ AV1, hỗ trợ phát lại & tua cho VOD replay (`STATE_ENDED`, `◄/►` `±10s` / `CH±` `±30s`), chọn tầng bộ nhớ thích ứng (`16/24/36 MB`, `24/32/48 MB`, `32/64/64 MB`), hỗ trợ CMAF demuxed audio & HTTP `Range` (`206`/`416`), chỉnh lệch tiếng trực tiếp tức thì bằng remote (`±0.25s / ±1s / ±5s / 0s / Về LIVE`), tự gộp request segment chống tải trùng, tự lấy lại token CDN hết hạn, và **tự kết nối lại riêng luồng BLV mà không ngắt video**.
- **Mượt từng khung hình trên TV 50/59.94/60 Hz**: tự phát hiện tần số quét thực của tấm nền, bù pha VSYNC không cấp phát bộ nhớ và giữ thông số qua các lần tua.
- **Tự vượt DNS nhà mạng & mở app tức thì**: dùng chung `DohHttpClient` (DoH Cloudflare/Google, giới hạn chống OOM & chống header injection) kèm **cache đĩa nguyên tử** giúp hiển thị ngay khi vừa mở TV hoặc mất mạng.
- **Giao diện OLED chuẩn TV & WCAG AA**: Hero Spotlight không trùng thẻ đầu, `DiffUtil` không nháy mất focus khi cập nhật tỷ số, logo CLB bo góc sắc nét, thẻ đỏ trực quan, tỷ số hiệp 1 (`HT`), đồng hồ trực tiếp trên HUD, chip giải đấu không cắt ngang chữ và bảng **Thông số phát trực tiếp v2**.

See [CHANGELOG.md](CHANGELOG.md) and [SECURITY.md](SECURITY.md) for release notes and security posture.

---

## Disclaimer

This repository is published for **educational and technical demonstration purposes** (Android TV UI/UX, Media3 ExoPlayer architecture, MPEG-TS PSI rewriting, DoH networking, and hardware VSYNC frame pacing). It does not host, store, or distribute any copyrighted video or audio streams.

## License

Released under the [MIT License](LICENSE).
