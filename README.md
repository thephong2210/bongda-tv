<div align="center">

# ⚽ Bóng Đá TV

**Ultra-lean 1.4 MB Android TV / Google TV live football broadcast player with Dual-Stream A/V Sync Proxy, Dynamic MPEG-TS Audio Repackaging, Adaptive 50/60 Hz VSYNC Frame Pacing & built-in DoH DNS bypass.**

[![Android CI](https://github.com/thephong2210/bongda-tv/actions/workflows/ci.yml/badge.svg)](https://github.com/thephong2210/bongda-tv/actions/workflows/ci.yml)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%7C%20Google%20TV-3DDC84?logo=android&logoColor=white)](https://developer.android.com/tv)
[![API](https://img.shields.io/badge/API-24%E2%80%9334-0F172A?logo=android&logoColor=22C55E)](#)
[![Media3](https://img.shields.io/badge/Media3-ExoPlayer%201.4.1-38BDF8)](#)
[![APK Size](https://img.shields.io/badge/Release%20APK-1.45%20MB-FBBF24)](#)
[![License: MIT](https://img.shields.io/badge/License-MIT-22C55E.svg)](LICENSE)

<img src="docs/screenshots/home.png" alt="Bóng Đá TV OLED Broadcast Dashboard on 1080p Smart TV Pro" width="92%" />

*Real 1920×1080 screenshot captured directly from a TCL Google TV (`Smart_TV_Pro`).*

</div>

---

## Why This Repo Stands Out

Most Android TV streaming apps wrap a single WebView or crash on low-RAM televisions. **Bóng Đá TV** is engineered from scratch in pure Java (~1.45 MB R8-shrunk APK, **zero heavy image libraries, zero Compose/Kotlin overhead**) to solve four notoriously hard live-broadcast problems:

### 1. Dual-Stream Live A/V Sync Proxy (`LiveSyncHlsProxyServer` + `TsAudioRepackager`)
Pair **any clean 1080p stadium video feed** with **any independent Vietnamese commentary feed** — and sync them live with your TV remote (**`±0.25s` / `±1s` / `±5s` / `0s Reset` / `Về LIVE`**).
- **Dynamic PAT/PMT MPEG-TS rewriting:** Parses `PAT`/`PMT` dynamically by `stream_type` (handles inverted PIDs like audio `0x100` / video `0x101`) and strips video PID cleanly so Media3's `HlsSampleStreamWrapper` never stalls waiting on a missing video sample queue.
- **ADTS + ID3v2.4 `PRIV` packing:** When audio is AAC-ADTS (`0x0F`), extracts PES payloads, detects ADTS sync, and prepends Apple HLS `com.apple.streaming.transportStreamTimestamp` 90 kHz PTS headers for sample-accurate Media3 timing.
- **Rolling ~90s ring buffer:** Eliminates `BehindLiveWindowException` on ultra-short 6-second upstream live windows and enables instant commentary time-shifting without buffering.
- **HTTP `HEAD` + transient retry + adaptive backoff + live `SessionStats` telemetry.**

### 2. Zero-Allocation Hardware VSYNC Frame Pacer (`AdaptiveFramePacer` + `SmoothVideoRenderer`)
Smart TVs frequently report **60 Hz** via Android `Display.getRefreshRate()` while the physical panel actually runs at **50 Hz** (20 ms VSYNC). Standard ExoPlayer release quantization beats into ugly 20 ms / 60 ms judder during fast football camera pans.
- Observes real hardware `OnFrameRenderedListener` deltas, locks onto true 50 / 59.94 / 60 Hz panel period, and continuously smooths release timestamps with **zero per-frame allocations** on the playback hot path.

### 3. Built-in DoH DNS Bypass & Anti-OOM Networking (`DohHttpClient` + `HttpStreamPolicy`)
- Automatic **Cloudflare (`1.1.1.1`) / Google (`8.8.8.8`) DNS-over-HTTPS** fallback when ISP DNS returns poisoned loopback (`127.0.0.1` / `::1`) addresses.
- Bounded response & gzip decompression guards (4 MB API / 2 MB crest image / 16 MB TS segment) protect low-RAM Android TVs from OOM crashes.
- Per-CDN `Referer` sanitization policy to prevent upstream HTTP 403 rejections.

### 4. Cinema-Grade OLED Broadcast UI (10-Foot Couch UX)
- **Featured Hero Spotlight** with real club crests, live status (`H1`, `HT`, `H2`, `HP`, `PEN`), pulsing `LIVE` indicator, dual-sync badge, and instant `XEM NGAY` CTA.
- **Concurrent multi-source aggregation** with smart Vietnamese & international club alias deduplication (`Man Utd` ↔ `Manchester United`, `PSG`, `Spurs`, `Barca`, `CAHN`…), major-league priority ranking, and dynamic league filter chips.
- **Lightweight `TeamLogoLoader`:** 4 MB LRU cache over `DohHttpClient` with request coalescing (`WeakReference` fan-out) and automatic crisp stadium monogram badges when crests are missing.
- **Pro Player HUD:** visual sync offset meter (`-30s…0…+60s`), independent Stadium/BLV volume mixer, Aspect Ratio cycle (`Vừa khung` / `Lấp đầy` / `Phóng to`), quick live match switcher, custom dark TV picker dialogs, and live **Stats for Nerds** overlay (`Thông số phát trực tiếp`).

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
| **OK / Enter** | Open match player | Play / Pause |
| **Long-press OK** | Pin / Unpin Favorite | — |
| **◄ / ►** | Navigate chips & cards | Instant BLV sync **±1s** |
| **CH+ / CH- (FF / REW)** | — | Coarse BLV sync **±5s** |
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
Release APK output: `app/build/outputs/apk/release/app-release.apk` (**~1.45 MB**).

---

## Project Structure

```text
app/src/main/java/com/bongda/tv/
├── model/       FootballMatch, StreamSource, MatchSessionCache
├── net/         DohHttpClient, HttpStreamPolicy, MatchRepository,
│                MatchFilterAndSorter, TeamLogoLoader
├── proxy/       LiveSyncHlsProxyServer, TsAudioRepackager
├── player/      DualSyncPlayerController, AdaptiveFramePacer,
│                SmoothVideoRenderer, SyncPrefsStore, MatchPrefsStore
└── ui/          MainActivity, MatchAdapter, PlayerActivity

app/src/test/java/com/bongda/tv/
├── net/         MatchRepositoryTest, MatchFilterAndSorterTest, HttpPolicyAndProxyTest
├── player/      AdaptiveFramePacerTest
└── proxy/       LiveSyncHlsProxyServerTest, TsAudioRepackagerTest
```

---

## Tiếng Việt — Tóm tắt nhanh

**Bóng Đá TV** là ứng dụng xem bóng đá trực tiếp siêu nhẹ (**1.45 MB**) thiết kế riêng cho **Android TV / Google TV**:
- **Ghép Hình 1080p + BLV Tiếng Việt độc lập**: chỉnh lệch tiếng tức thì bằng remote (`±0.25s / ±1s / ±5s / 0s / Về LIVE`) nhờ proxy HLS cục bộ + tự động đóng gói lại âm thanh MPEG-TS/AAC-ID3.
- **Mượt từng khung hình trên TV 50/60 Hz**: tự phát hiện tần số quét thực của tấm nền và bù pha VSYNC không cấp phát bộ nhớ.
- **Tự vượt DNS nhà mạng**: tích hợp sẵn DoH Cloudflare/Google + giới hạn bộ nhớ chống crash TV RAM thấp.
- **Giao diện OLED chuẩn TV**: Hero Spotlight, logo CLB thật, lọc giải đấu động, tìm kiếm không dấu, ghim trận yêu thích, đổi tỷ lệ khung hình, chuyển trận nhanh và bảng **Thông số phát trực tiếp**.

---

## Disclaimer

This repository is published for **educational and technical demonstration purposes** (Android TV UI/UX, Media3 ExoPlayer architecture, MPEG-TS PSI rewriting, DoH networking, and hardware VSYNC frame pacing). It does not host, store, or distribute any copyrighted video or audio streams.

## License

Released under the [MIT License](LICENSE).
