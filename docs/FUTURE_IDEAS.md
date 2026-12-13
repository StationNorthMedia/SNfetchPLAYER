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
