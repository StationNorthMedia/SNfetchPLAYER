# SNfetchPLAYER – YouTube Extractor & Playback Architecture (`v1.0.0.59`)

Dieses Dokument beschreibt exakt, wie die YouTube-Stream-Auflösung, Entschlüsselung, Anti-Throttling-Wiedergabe, Startzeit-Optimierung und TV-Fernbedienungs-Navigation in **SNfetchPLAYER** funktionieren. Es dient als vollständige Referenz für Wartung und Notfälle, falls YouTube zukünftig Clients oder APIs ändert.

---

## 1. Übersicht der Kaskade (Tier-System)

Die Stream-Auflösung läuft über `PlaylistManager` → `NativeInnerTubeExtractor` (Tier 1) → `NewPipe` (Tier 1.5) → weitere Fallbacks.

### Tier 1: `NativeInnerTubeExtractor.kt` (9-Client-Kaskade)
Datei: `app/src/main/java/net/sn/fetchplayer/extractor/NativeInnerTubeExtractor.kt`

Reihenfolge der Clients in `getClientCascade()`:
1. **`TV_DOWNGRADED`** (`TVHTML5`, Version `5.20260901`, UA: `Cobalt/4.13031-qa`, Referer: `https://www.youtube.com/tv`)
   - **Hauptclient für 720p / 1080p / 4K**.
   - Benötigt:
     1. `visitorData` (von InnerTube API)
     2. `PoToken` (BotGuard Proof-of-Origin über `PoTokenManager`)
     3. 5-stelligen `signatureTimestamp` (`sts`) aus YouTubes `base.js` (bevorzugt non-`tcl` Player)
     4. Live-Entschlüsselung von `n`-Parameter und `sig` (`signatureCipher`) über `SmartTubeJsSolver`
   - Liefert adaptive Video- + Audio-Streams (`MergingMediaSource` in `RadioService`).
   - Im **`auto`**-Modus wird **720p HD** vor 1080p bevorzugt (3–4x weniger Datenrate, deutlich schnelleres Zapping). Bei expliziter **4K**-Auswahl werden `video/mp4` und `video/webm` (VP9) akzeptiert.
2. **`ANDROID_20`** (`ANDROID`, Version `20.10.38`, UA: `com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip`)
   - **Schneller Notfall-Fallback** (~185–285 ms API-Latenz).
   - **Wichtig**: Auf dem `ANDROID`-Client geben `adaptiveFormats` (720p/1080p/Audio) ohne Google-App-DroidGuard-Attest `HTTP 403 Forbidden`. Deshalb überspringt `NativeInnerTubeExtractor` bei Video-Abfragen auf `clientName == "ANDROID"` die `adaptiveFormats` und nutzt direkt progressive `formats` (`itag=18`, 360p, `HTTP 200`).
3. Weitere Fallbacks: `ANDROID` (`RemoteConfigManager.androidClientVersion`), `TVHTML5_SIMPLY`, `TV_SAMSUNG`, `ANDROID_VR`, `IOS`, `MWEB`, `WEB_SAFARI`.

Jede aufgelöste Stream-URL wird vor Rückgabe per HTTP-Range-Probe (`probeStreamPlayable`) getestet, damit keine `403`-Links in den ExoPlayer gelangen.

### Tier 1.5 & Auto-Recovery
- Scheitern alle 9 InnerTube-Clients, springt **Tier 1.5 (`NewPipeExtractor` + Rhino JS)** ein.
- Hängt ein Stream während der Wiedergabe >20s im `BUFFERING`, schließt `BufferingDetector` in `RadioService.kt` genau den betroffenen `sourceClient` für diesen Track aus (`excludedClients`) und löst sofort über den nächsten Client der Kaskade neu auf.

---

## 2. Kernkomponenten & warum sie existieren

### A. `PoTokenManager.kt` (BotGuard Proof-of-Origin)
Datei: `app/src/main/java/net/sn/fetchplayer/extractor/PoTokenManager.kt` + `app/src/main/assets/potoken/po_token2.html`
- Lädt im versteckten WebView die YouTube-BotGuard-Challenge und mintet über `jnn-pa.googleapis.com/$rpc/google.internal.waa.v1.Waa/GenerateIT` ein an `visitorData` gebundenes **Web/TV-PoToken**.
- **Wichtig**: Dieses Token gilt für Web/TV-Clients (`TV_DOWNGRADED`, `WEB`, `MWEB`), **nicht** für native Android-App-Clients (die verlangen Play Integrity / DroidGuard).
- **Zapping-Schutz (`NonCancellable`)**: Die WebView-Initialisierung läuft in `withContext(NonCancellable)`, damit schnelles Weiterklicken (`prepareJob?.cancel()`) die Init nicht abbricht.
- **Timeout/Cooldown**: `6_000 ms` Init-Timeout, `10_000 ms` Failure-Cooldown, plus `onPageFinished`-Fallback-Trigger.
- **Persistenter Cache & Pre-Warming**: Speichert `(bindingId, poToken)` für 2 Stunden in `SharedPreferences("sn_potoken_cache")` und wärmt in `RadioService.onCreate()` parallel zum 2,2s-Splashscreen vor.

### B. `SmartTubeJsSolver.kt` (EJS Live-Signaturentschlüsselung)
Datei: `app/src/main/java/net/sn/fetchplayer/extractor/SmartTubeJsSolver.kt` + `app/src/main/assets/nsigsolver/*`
- Portierung von SmartTubes EJS-Solver (`meriyah`, `astring`, `yt.solver.core.js`) in einem versteckten WebView + WebWorker.
- Entschlüsselt `n`-Parameter (gegen CDN-Throttling) und `s`-Parameter (`signatureCipher`).
- Preprocessed `base.js` wird unter `cacheDir/nsig_<hash>.js` gecacht.
- Lädt ebenfalls mit `NonCancellable`, damit schnelles Zappen den Player-Load nicht abbricht.

### C. `ChunkedYoutubeDataSource.kt` (Anti-Throttling gegen Buffern mittendrin)
Datei: `app/src/main/java/net/sn/fetchplayer/service/ChunkedYoutubeDataSource.kt`
- **Problem**: YouTubes `googlevideo.com`-CDN drosselt einzelne offene HTTP-Verbindungen nach den ersten Megabytes künstlich herunter → Video buffert nach einigen Sekunden mittendrin.
- **Lösung**: `ChunkedYoutubeDataSource` (Wrap um `DefaultHttpDataSource`) teilt alle `googlevideo.com`-Abrufe transparent in **2-MB-HTTP-Range-Chunks** (`Range: bytes=start-end`). Jeder neue Chunk erhält vom CDN wieder volle Bandbreite.
- Andere URLs (z. B. GitHub `tv_bumper` oder lokale Dateien) werden direkt durchgereicht.

### D. `RadioService.kt` (ExoPlayer-Konfiguration)
Datei: `app/src/main/java/net/sn/fetchplayer/service/RadioService.kt`
- **`DefaultLoadControl`**: `minBufferMs = 25_000`, `maxBufferMs = 60_000`, `bufferForPlaybackMs = 500` (sofortiges Zappen), `bufferForPlaybackAfterRebufferMs = 1_000`.
- **Isolierte HTTP-Factory pro Track**: `buildMediaSource(track)` erzeugt pro Track eine eigene `DefaultHttpDataSource.Factory` mit passendem `User-Agent` und `Referer` (`TV*` → `USER_AGENT_TV_DOWNGRADED` + `https://www.youtube.com/tv`, `ANDROID_20` → `USER_AGENT_ANDROID_20`, `ANDROID` → `USER_AGENT_ANDROID`, sonst `USER_AGENT_WEB`), damit das Prefetching des nächsten Tracks niemals die Header des laufenden Tracks überschreibt.

---

## 3. OTA-Wartung & GitHub Action
- **Workflow**: `.github/workflows/update-extractor-rules.yml` (täglich 04:00 UTC + manuell per `workflow_dispatch`).
- **Skript**: `.github/scripts/update_extractor_rules.py` prüft Clients/Instanzen und aktualisiert `remote_assets/extractor_rules.json`.
- **App-Seitig**: `RemoteConfigManager` lädt beim Start `extractor_rules.json` nach (z. B. `androidClientVersion`).
- **Grenze**: Reine Versions-/Instanz-Updates gehen ohne App-Update über `extractor_rules.json`. Wenn YouTube neue Krypto-Protokolle einführt, müssen `NativeInnerTubeExtractor.kt` / `PoTokenManager.kt` / `SmartTubeJsSolver.kt` im Code angepasst werden (Vorbild: `yuliskov/SmartTube` bzw. `MediaServiceCore`).

---

## 4. TV-Fernbedienungs-Navigation (D-Pad) & `tv_bumper`
- **D-Pad Fokus**: `playerView` und `cardPlayerContainer` sind nicht fokussierbar; `btnModeTv`/`btnModeRadio` springen per `nextFocusDownId` direkt auf `fabPlayPause`. Im Vollbild springt das HUD beim erneuten Einblenden per `showHudTemporarily()` immer auf `hudPlayPause`. Alle Spinner-Dropdowns nutzen `res/drawable/bg_nord_spinner_dropdown_item.xml` für sichtbaren Cyan-Fokusrahmen.
- **SNTV Bumper Toggle**: Unter **Settings → 📺 TV & Display** schaltet `🎬 New SNTV Bumper Style (tv_bumper)` zwischen klassischen `tv_ids` und `remote_assets/tv_bumper` (156 Clips) um.

---

## 5. Diagnose & Debugging im Notfall (Checkliste)
1. **ADB-Logs live prüfen**:
   ```bash
   PID=$(adb -s <GERÄT> shell pidof net.sn.fetchplayer)
   adb -s <GERÄT> logcat -d --pid=$PID | grep -E "PoTokenManager|SmartTubeJsSolver|InnerTubeExtractor|RadioService"
   ```
   *(Hinweis: Auf Android 15 / MediaTek spammt `AudioEffect: command()`, daher ggf. `grep -v AudioEffect` nutzen oder per `am force-stop` frisch starten. Bei zu vielen `force-stop`/Install-Zyklen hintereinander kann Android 15 WebView-Sandbox-Prozesse temporär als `process is bad` blockieren – ein Geräte-Neustart behebt das sofort.)*
2. **Schneller InnerTube-Live-Test per Python**:
   Mit einem POST gegen `https://www.youtube.com/youtubei/v1/player?prettyPrint=false` (z. B. `ANDROID` `20.10.38` oder `TVHTML5`) lässt sich in <1s ohne Android-Build prüfen, ob YouTube einen Client-Namen/Version noch akzeptiert und ob `formats` / `adaptiveFormats` HTTP 200 oder 403 liefern.
