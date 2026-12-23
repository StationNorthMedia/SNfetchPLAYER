# Future Ideas ("Machen wir vielleicht später"-Liste)

## 1. AirBeam Party Mode (Multi-Device Synchronized Playback)
**Goal:** One device acts as the **Host (Main App)** and all connected devices (**Clients / Followers**, e.g. Tablet, AI Point TV, Waipu TV Stick) play the exact same video/audio, station IDs, and mode (`SN-TV` / `SN-RADIO`) in sync.

### Architecture & Key Mechanics (inspired by Google Nest Multiroom Sync)
1. **Transport Layer:**
   - Option A: Extend existing `NearbyCrateSyncManager` (AirBeam / `Nearby Connections`, `Strategy.P2P_STAR`) using real-time `BYTES` control payloads.
   - Option B (recommended for Android TV sticks): Local LAN **WebSocket + NSD/UDP Discovery** (e.g. port `8989`) so TV sticks don't get blocked by Bluetooth/Location/`NEARBY_WIFI_DEVICES` permission prompts.
2. **Clock Synchronization (NTP-style Ping):**
   - Measure `offsetMs` between Host and each Client via lightweight round-trip pings so all devices share a common group clock.
3. **2-Phase Start ("Pre-Buffer & Play at T"):**
   - **Phase 1 (`PREPARE`):** Host sends `{ cmd: "PREPARE", trackId, stationContentId, mode, startPosMs: 0 }`. All clients resolve stream URLs, buffer ExoPlayer to `STATE_READY` (`playWhenReady = false`), and reply `READY`.
   - **Phase 2 (`PLAY_AT`):** Once all clients are ready (or after a ~3–4 s timeout), Host broadcasts `{ cmd: "PLAY_AT", targetGroupTimeMs }`. Every device starts playback at the exact same group timestamp.
4. **Smooth Drift Correction (ExoPlayer Speed Micro-Adjustment):**
   - Host sends a lightweight heartbeat every ~5 s (`{ posMs, isPlaying, groupTimeMs }`).
   - Small drift (`30–150 ms`): gently nudge via `player.setPlaybackSpeed(0.98f..1.02f)` instead of hard seeking (avoids audible/visible glitches).
   - Large drift (`> 200 ms`): `player.seekTo(expectedPosMs)`.
5. **Same-Room vs. Multiroom Option:**
   - Optional client toggle: **"Audio On / Visuals Only (Mute)"** so secondary screens in the same room can show synchronized video without creating a ~40 ms audio echo.

---

## 2. A/B Double-Buffering for Remote Assets (Bumpers, Station IDs & Jingles)
**Goal:** Keep 500–1000+ bumpers/IDs in the active random rotation on GitHub/server while capping local TV-stick storage at ~25–50 MB.

### Mechanics
1. **Manifest-Only Index + Two Small Local Sets (Set A & Set B):**
   - App downloads only the lightweight `catalog_manifest.json` index, then picks a random **Set A** (e.g. 10 clips) to store locally.
2. **Early Background Pre-Fetch (Set B):**
   - As soon as Set A starts playing (or reaches halfway), a background worker pre-fetches a random **Set B** (10 clips), **excluding all IDs from Set A** to prevent repeats across the seam.
3. **Safe Swap & Offline Fallback:**
   - Set A is **only deleted once Set B is completely downloaded and verified**. If offline/WiFi drops, Set A's played flags simply reset and keep rotating locally until connectivity returns.
4. **Optional Bitrate Diet (Server/Asset Prep):**
   - Batch re-encode transition clips with FFmpeg (`-c:v libx264 -crf 26 -preset slow -r 30 -c:a aac -b:a 128k`) to shrink ~5 MB clips down to ~0.8–1.2 MB each.

---

## 3. YouTube Channel Query / Live-Zapping Channels (No Visible List)
**Goal:** Paste a single YouTube channel / category / search URL (with optional filter such as `minDuration >= 45 min` for full movies) -> *"Alles klar, Kanal angelegt!"* -> plays immediately via the existing random shuffle engine without showing or managing a playlist table.

### Mechanics
1. **Minimal Stored Config:** `{ channelName, sourceUrl, minDurationSec, excludeKeywords }`.
2. **Background Feed Resolution:** Fetch channel items lazily via InnerTube `browse` / NewPipe `ChannelExtractor` (with `continuationToken` pagination), filter by duration/keywords, and feed directly into `PlaylistManager` shuffle history.
3. **Zero Storage Footprint:** Only the active channel IDs/durations stay in memory/tiny cache; new uploads on the YouTube channel appear automatically on refresh.

---

## 4. Custom Cast Web Receiver (SN-Logo, Lower-Thirds, Loading-Screen & DASH Fallback)
**Goal:** Replace Google's Default Media Receiver (`CC1AD845`) with our own lightweight HTML/JS Cast Receiver hosted on GitHub Pages so every user worldwide gets full Station-North TV branding on their TV during Google Cast without any on-device re-encoding.

### Mechanics
1. **Static Receiver Shell on GitHub Pages (No Video Traffic via GitHub):**
   - Host a minimal HTML/JS page + `sn_logo.png` on GitHub Pages and register it once in the Google Cast Developer Console (one-time \$5 developer registration fee; set to **Published** so every Chromecast/Android TV worldwide works out-of-the-box with zero user setup).
   - Video/audio/jingle streams continue to flow **100% locally** over LAN from `CastHttpProxy` on the phone/tablet directly to the TV receiver.
2. **Station-North TV Overlays & Transitions:**
   - Fullscreen `<video>` player with persistent **SN-Logo watermark** (auto-hidden during station jingles/bumpers).
   - Custom **Station-North transition / loading screen** between tracks instead of Google's default grey buffering bar.
   - **Slanted Lower-Thirds (Bauchbinden)** triggered via Cast `MediaMetadata` / custom JSON messages (`artist`, `title`, `isStationContent`, `showLowerThirds`).
3. **Resolver Independence (On-the-Fly DASH `.mpd` via `CastHttpProxy`):**
   - Even if YouTube deprecates `VISIONOS`/`IOS` HLS, `CastHttpProxy` can generate an in-memory **DASH `.mpd` manifest** combining the separate 1080p video + audio URLs from our `TV_DOWNGRADED` resolver so Shaka Player on the TV plays full 720p/1080p DASH natively with 0% CPU re-encoding.

---

## 5. Takedown-Resilient Asset Sync Mirrors (Codeberg + Free S3 / Cloudflare R2)
**Goal:** Ensure `remote_assets/catalog_manifest.json`, Jingles, Bumpers, Station IDs, and Outros keep syncing for all users even if GitHub and/or GitLab accounts/repos are suspended or rate-limited.

### Mechanics
1. **Codeberg (`codeberg.org`) as 3rd Git Mirror:**
   - Add a `codeberg` mirror target to `.github/workflows/mirror-gitlab.yml` (or mirror script) and add `TERTIARY_MANIFEST_URL` in `RemoteAssetSyncManager.kt`.
2. **Free S3-Compatible Asset Host (e.g. Cloudflare R2 — 10 GB Free, Zero Egress) / Own Domain:**
   - Host only our own `remote_assets/` media + `catalog_manifest.json` on `assets.station-north.net` / Cloudflare R2 (completely decoupled from Git hosters and app/extractor source code).
   - Serve dynamic mirror URLs inside `catalog_manifest.json` so fallback asset hosts can be rotated server-side without requiring an APK update.



