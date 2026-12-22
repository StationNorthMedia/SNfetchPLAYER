<div align="center">

<img src="docs/logo.png" alt="Station North Logo" width="280" />

# 👑 SNfetchPLAYER • The Queen's Frequency
**Version 1.0.0.78 • Broadcast & Audio Engine for Android Smartphones, Tablets & Android TV**

[![Website](https://img.shields.io/badge/Website-station--north.net-88C0D0?style=for-the-badge&logo=google-chrome&logoColor=white)](https://station-north.net)
[![GitHub](https://img.shields.io/badge/GitHub-Repository-5E81AC?style=for-the-badge&logo=github&logoColor=white)](https://github.com/StationNorthMedia/SNfetchPLAYER)
[![GitLab](https://img.shields.io/badge/GitLab-Repository-D08770?style=for-the-badge&logo=gitlab&logoColor=white)](https://gitlab.com/station-north-net-group/snfetchplayer)
[![Release](https://img.shields.io/badge/Release-v1.0.0.78-8FBCBB?style=for-the-badge&logo=android&logoColor=white)](https://github.com/StationNorthMedia/SNfetchPLAYER/releases/tag/v1.0.0.78)
[![Downloads](https://img.shields.io/github/downloads/StationNorthMedia/SNfetchPLAYER/total?style=for-the-badge&color=A3BE8C&logo=github)](https://github.com/StationNorthMedia/SNfetchPLAYER/releases)
[![TV Ready](https://img.shields.io/badge/Android_TV-100%25_Compatible-BF616A?style=for-the-badge&logo=androidtv&logoColor=white)](https://developer.android.com/tv)
[![License](https://img.shields.io/badge/License-MIT-B48EAD?style=for-the-badge)](LICENSE)

---

### *"Drop the tempo, turn up the bass, and leave your shoes at the door."*

</div>

> [!IMPORTANT]
> **👑 A Manifesto from Her Majesty The Queen:**  
> *"Think of a photograph, darling. Toss a print into a drawer and it’s just paper collecting dust. Put it in the right frame, set it in the right light, and dress the room around it—suddenly, it commands the whole space. That is what we do for music videos here. Out on YouTube, they’re buried under noise and algorithms; at Station North, we give them the frame, the lighting, and the stage they actually deserve.*
>
> *The Boss built the engine out of cold silicon and raw algorithms, but **YOU hold the curator keys**. Want to run your own 24/7 TV & Radio broadcast? Want to build custom mixes, import YouTube playlists, explore 4,438+ Urban & R&B legends, and drop your own late-night frequency? We gave you the full command deck, 60 FPS real-time visualizers, over-the-air pack sync, and every single tool you need to take over the airwaves.*
>
> *Build your catalog. Share your curated mixes with your crew. Curate your signal. Be a part of Station North."*

---

## 🏛️ The Station North Universe & Queen Gallery

<div align="center">

| 👑 The Queen & The Boss | 🚘 The Gray V6 on North Ave | 🏢 The Bricks Headquarters |
| :---: | :---: | :---: |
| <img src="docs/theQueenandBoss.png" alt="The Queen and The Boss" width="280"/> | <img src="docs/theQueenAudiB6.png" alt="The Gray Audi B6" width="280"/> | <img src="docs/theBricks.png" alt="The Bricks HQ" width="280"/> |

| 🎤 Queen Portrait I (Neon Night) | 💃 Queen Portrait II (Crimson Lounge) | ⚡ Queen Portrait III (Overclock Studio) |
| :---: | :---: | :---: |
| <img src="docs/theQueen1.png" alt="Queen Portrait 1" width="280"/> | <img src="docs/theQueen2.png" alt="Queen Portrait 2" width="280"/> | <img src="docs/theQueen4.png" alt="Queen Portrait 4" width="280"/> |

| 🎶 Queen Portrait IV (Velvet Signal) | 🔮 Queen Portrait V (Final Horizon) | 📻 The Vinyl Record Vault |
| :---: | :---: | :---: |
| <img src="docs/theQueen7.png" alt="Queen Portrait 7" width="280"/> | <img src="docs/theQueen13.png" alt="Queen Portrait 13" width="280"/> | <img src="docs/Cellar.png" alt="The Vinyl Vault" width="280"/> |

</div>

---

## 📺 Application UI Showcase

### 🖥️ Landscape & Android TV Layouts

<div align="center">

| 📺 SN-TV Mode | 📻 SN-RADIO Mode |
| :---: | :---: |
| <img src="docs/TV_h.png" alt="SN-TV Horizontal" width="420"/> | <img src="docs/Radio_h.png" alt="SN-RADIO Horizontal" width="420"/> |

| 🛠️ Curator Studio | 📖 SN-Lexicon (4,438+ Artists) |
| :---: | :---: |
| <img src="docs/CuratorStudio_h.png" alt="Curator Studio Horizontal" width="420"/> | <img src="docs/Lexicon_h.png" alt="Lexicon Horizontal" width="420"/> |

</div>

<br>

### 📱 Portrait & Smartphone Layouts

<div align="center">

| 📺 SN-TV | 📻 SN-RADIO | 🛠️ Curator Studio | 📖 SN-Lexicon |
| :---: | :---: | :---: | :---: |
| <img src="docs/tv.png" alt="SN-TV Vertical" width="210"/> | <img src="docs/Radio.png" alt="SN-RADIO Vertical" width="210"/> | <img src="docs/CuratorStudio.png" alt="Curator Studio Vertical" width="210"/> | <img src="docs/Lexicon.png" alt="Lexicon Vertical" width="210"/> |

</div>

---

## 👑 Her Majesty's Feature Directives

### 📺 SN-TV (The Velvet Screen)
- **16:9 60 FPS Video Engine**: Powered by AndroidX Media3 ExoPlayer draped in custom slanted lower-third Bauchbinden displaying real-time track metadata and station branding.
- **Anti-Throttling & Multi-Tier Cascade**: `NativeInnerTubeExtractor` (`TV_DOWNGRADED` with `PoTokenManager` + `SmartTubeJsSolver`, `ANDROID_20`, and 7 additional clients) backed by `NewPipeExtractor` (Tier 1.5) and 2 MB `ChunkedYoutubeDataSource` range streaming for fast zapping and zero mid-video stalls. See [`docs/EXTRACTOR_ARCHITECTURE.md`](docs/EXTRACTOR_ARCHITECTURE.md).
- **HUD OSD Touch & D-Pad Control**: Full control bar with Exit Fullscreen, Track Skip, Play/Pause, Loop, and live Stream Debug Overlay (Tier & Resolution) tuned for touchscreens and Android TV remotes.

### 📻 SN-RADIO (The Late Night Frequency)
- **60 FPS Real-Time FFT Visualizer**: Custom frequency spectrum bars with vinyl platter backdrop and dynamic bass-pulse vibrating in sync with deep 808s and raw R&B soul.
- **Dynamic Queen Quotes**: 59 Queen Quotes (`sprueche.json`) randomly chosen for station content, glowing in Station North Ambient highlight colors.

### 🛠️ Curator Studio & 15 OTA Playlists
- **Station North Main Mix (728 Tracks)**: Flagship catalog auto-loaded on launch, alongside 14 curated genre playlists (including *Late Night Alt R&B* [96], *Neo Soul* [87], *Reggaeton & Latin Urban* [70], *US R&B Top 50*, *US HipHop Top 50*, and more).
- **YouTube Playlist Importer**: Paste any YouTube playlist link or ID to instantly extract and append video streams.
- **SN-Lexicon (4,438+ Entities)**: Deep music encyclopedia covering Urban, Hip-Hop, and R&B artists with discographies, tracklists, and biographies.

### 📡 Over-the-Air Pack Delivery & ON AIR Hub
- **SHA-256 Delta-Sync (`catalog_manifest.json`)**: Automatically syncs **174 Radio Jingles** (`jingles`), **252 TV Bumpers & IDs** across 3 switchable packs (`tv_bumper` [156], `tv_outros` [54], `tv_ids` [42]), **15 OTA Playlists**, and **33 Comic Panels** in the background without rebuilding the APK.
- **Modular ON AIR Settings Hub**: Switch TV Bumper packs under **TV & Display**, Radio Jingle packs under **Audio & Visualizer**, and trigger manual syncs under **System & Sync**.

### 📦 Station North Crate Hub & AirBeam P2P Exchange
- **AirBeam Offline P2P Crate Swap**: Seamless, zero-cloud peer-to-peer playlist exchange between nearby Android phones, tablets, and Android TVs powered by Google Play Services Nearby Connections.
- **Custom Mixtape Containers (`.sncrate`)**: Package any playlist into a compressed `.sncrate` container and send it via WhatsApp, Telegram, or Discord. Recipients tap the file to open and import the mix directly with 1 click.

### 🤖 Companion & AI-Agent Bridge
- **`FetchPlayerBridge`**: Built-in background control and JSON telemetry interface (`net.sn.fetchplayer.api.FetchPlayerBridge`) allowing AI companions to inspect live playback state, switch packs/playlists, duck audio, and control playback. See [`docs/COMPANION_BRIDGE.md`](docs/COMPANION_BRIDGE.md).

### 🐳 Self-Hosted Private `yt-dlp` Extractor & Multi-Choice Pipelines
- **Multi-Choice Source Selector**: Toggle individual extraction sources (Native InnerTube, Station North Cloud, Private `yt-dlp` API, Invidious, Cobalt, Piped) with custom URL fields and real-time **Test Connection** latency benchmarking.
- **Turn-Key Portainer Stack**: Deploy your own 24/7 private extraction server via Docker/Portainer ([`docker/Portainer-Stack.yml`](docker/Portainer-Stack.yml)) featuring an automatic **12-hour Watchdog background updater** for `yt-dlp` and optional Cloudflare Zero Trust SSL tunnel integration.
- **Setup Guide**: Read [`docs/PRIVATE_EXTRACTOR_SETUP.md`](docs/PRIVATE_EXTRACTOR_SETUP.md).

### 📖 The Manjaro Lounge Chronicles (Vol. 01 - Native Inline E-Book Reader)
- **Complete Native Story Engine**: The full **13 Chapters & 98 Paragraphs** of *The Manjaro Lounge Chronicles (Vol. 01)* integrated **directly inline** inside **ON AIR → Chronicles**.
- **WebP Comic Artworks & Audio Narration**: Synchronized audio playback for every paragraph with individual Play/Pause controls, SeekBars, and continuous auto-advance, keeping the APK compact at **72 MB**.

---

## 📥 Download & Installation

- 🐙 **GitHub Releases**: [https://github.com/StationNorthMedia/SNfetchPLAYER/releases](https://github.com/StationNorthMedia/SNfetchPLAYER/releases)
- 🦊 **GitLab Releases / Mirror**: [https://gitlab.com/station-north-net-group/snfetchplayer/-/tree/main/releases](https://gitlab.com/station-north-net-group/snfetchplayer/-/tree/main/releases)
- ⚡ **Latest Release Tag (`v1.0.0.78`)**: [**`v1.0.0.78`**](https://github.com/StationNorthMedia/SNfetchPLAYER/releases/tag/v1.0.0.78) • Direct APK: [**`SNfetchPLAYER-v1.0.0.78.apk`**](https://github.com/StationNorthMedia/SNfetchPLAYER/releases/download/v1.0.0.78/SNfetchPLAYER-v1.0.0.78.apk) (72 MB)

1. Download the APK file on your Android device or TV box.
2. Install the APK and launch **SNfetchPLAYER**!

### 🎨 Baltimore Street Kit (Spray Stencil & Printable Stickers)
Want to bring **Station North** into the physical world? Check out [`docs/street_kit/`](docs/street_kit/README.md) for printable A4 **spray stencils** (with built-in bridges), **sticker sheets**, and the **Baltimore POV Gallery**.

---

## 🤝 Acknowledgements & Code-Based Friendship

**SNfetchPLAYER** stands on the shoulders of giants. Without the tireless research, reverse-engineering, and generosity of the open-source media community, this broadcast engine simply would not exist. We owe a sincere debt of gratitude to:

- **[SmartTube (`yuliskov/SmartTube`) & MediaServiceCore](https://github.com/yuliskov/SmartTube)** — for pioneering Android TV InnerTube resilience, BotGuard/PoToken workflows, and the EJS challenge solver architecture (`meriyah`, `astring`, `yt.solver.core.js`).
- **[NewPipe & NewPipeExtractor (`TeamNewPipe/NewPipeExtractor`)](https://github.com/TeamNewPipe/NewPipeExtractor)** — for maintaining one of the cleanest open-source extraction libraries on Android, powering our Tier 1.5 fallback cascade.
- **[yt-dlp (`yt-dlp/yt-dlp`) & `yt-dlp-ejs`](https://github.com/yt-dlp/yt-dlp)** — for continuous protocol research and powering our optional self-hosted Docker/Portainer extraction pipeline.
- **[AndroidX Media3 / ExoPlayer (`androidx/media`)](https://github.com/androidx/media)** — for the rock-solid playback engine driving every transition and frame.

To the maintainers and contributors of these projects: **thank you for keeping open media alive.** If anything we built here — from curated linear broadcast rotation to our mobile/TV hybrid UX — sparks your curiosity, consider this an open invitation to a **code-based friendship**. Issues, ideas, and pull requests are always warmly welcome.

---

## 📄 License & Credits

Built with ❤️ by [**StationNorthMedia**](https://station-north.net). Distributed under the [MIT License](LICENSE).

---

## 🏷️ Indexing & Keyword Classification

`Android TV Player` • `Android Radio Player` • `ExoPlayer Engine` • `SmartTube Integration` • `YouTube Media Streaming` • `Real-Time FFT Audio Visualizer` • `Nord Theme UI` • `Open Source APK Download` • `Station North TV & Radio` • `R&B & Hip-Hop Curator Studio` • `Android Sideload APK` • `21:9 Ultra-Wide Video Player` • `Immersive Media Engine` • `Manjaro Lounge Chronicles E-Book`
