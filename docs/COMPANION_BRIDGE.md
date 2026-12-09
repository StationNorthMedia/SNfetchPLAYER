# Companion & AI-Agent Bridge (`FetchPlayerBridge`)

Dieses Dokument beschreibt die interne Schnittstelle von **SNfetchPLAYER**, über die ein KI-Agent oder die **Station North Companion App** (`GEMINI2027/companion-android`) den Player direkt steuern und seinen Status abfragen kann – während dieses Repo weiterhin eigenständig als Standalone-APK gebaut wird.

---

## 1. Zentrale Kotlin-API (`net.sn.fetchplayer.api.FetchPlayerBridge`)

### Status abfragen
```kotlin
val json = FetchPlayerBridge.getStatusJson(context)
```
Liefert einen JSON-Snapshot mit:
- `appVersion`, `isServiceAlive`, `isPlaying`, `isBuffering`, `mode` (`SN_TV` / `SN_RADIO`), `repeatOne`, `nowPlayingSummary`
- `track` (`id`, `youtubeId`, `title`, `artist`, `sourceClient`, `resolution`, `isStationContent`)
- `activeTvPlaylistId`, `activeRadioPlaylistId`
- `selectedTvBumperPack`, `availableTvBumperPacks`
- `selectedRadioJinglePack`, `availableRadioJinglePacks`

### Aktionen ausführen
```kotlin
val resultJson = FetchPlayerBridge.dispatchAction(context, action, argsJson)
```
Unterstützte `action`-Werte:
- **Transport:** `play`, `pause`, `next`, `previous`, `stop`
- **Modi & Flags:** `repeat_on`, `repeat_off`, `duck_on`, `duck_off`
- **Packs & Sync:** `set_tv_bumper_pack` (`{"pack": "..."}`), `set_radio_jingle_pack` (`{"pack": "..."}`), `sync_assets`
- **Listen & Navigation:** `list_playlists`, `open_mode` (`{"mode": "SN_TV|SN_RADIO", "autoPlay": true, "fullscreen": false}`), `open_settings` (`{"module": 0..7}`)
- **Direkt-Playback:** `play_track` (`{"youtubeId": "...", "title": "...", "artist": "...", "mode": "SN_TV|SN_RADIO"}`), `play_playlist` (`{"playlistId": "...", "mode": "SN_TV|SN_RADIO"}`)
- **Telemetrie:** `get_status`

---

## 2. `RadioService` Companion-Hooks (100 % kompatibel zu `GEMINI2027`)

- `RadioService.isServiceAlive(): Boolean`
- `RadioService.isCurrentlyPlaying(): Boolean`
- `RadioService.getNowPlayingSummary(): String?`
- `RadioService.getCurrentRawTrack(): PlaylistManager.RawPlaylistItem?`
- `RadioService.getCurrentTrackSnapshot(): Track?`
- `RadioService.getCurrentModeSnapshot(): PlaybackMode`
- `RadioService.getCurrentResolutionSnapshot(): String`
- `RadioService.isBufferingSnapshot(): Boolean`
- `RadioService.isRepeatOneSnapshot(): Boolean`
- `RadioService.setRepeatOne(enabled: Boolean)`
- `RadioService.setDucking(active: Boolean)`
- `RadioService.pauseIfPlaying(): Boolean`
- `RadioService.resumeIfAlive()`
- Service-Actions: `ACTION_PLAY`, `ACTION_PAUSE`, `ACTION_NEXT`, `ACTION_PREVIOUS`, `ACTION_STOP`

---

## 3. `MainActivity` Intent-Extras

`MainActivity` verarbeitet folgende Extras sowohl in `onCreate` (über `pendingBridgeIntent` auch bei Kaltstart bis `onServiceConnected`) als auch in `onNewIntent`:

- `EXTRA_COMPANION_ID`, `EXTRA_SCENE_KEY` (gespeichert in `sn_fetchplayer_ui`)
- `EXTRA_TARGET_MODE`: `"SN_TV"`, `"SN_RADIO"`, `"SN_SETTINGS"`
- `EXTRA_SETTINGS_MODULE`: `Int` (`0..7`)
- `EXTRA_RELOAD_PLAYLIST`: `Boolean`
- `EXTRA_AUTO_PLAY`: `Boolean`
- `EXTRA_FULLSCREEN`: `Boolean`
- `EXTRA_PLAY_YT_ID`, `EXTRA_PLAY_TITLE`, `EXTRA_PLAY_ARTIST`
- `EXTRA_TV_BUMPER_PACK`, `EXTRA_RADIO_JINGLE_PACK`
- `EXTRA_SYNC_ASSETS`: `Boolean`

---

## 4. Einbindung in `GEMINI2027/companion-android` (zweite kombinierte APK)

Dieses Repo bleibt eine eigenständige Android-App (`com.android.application`). Um den aktuellen Stand in `GEMINI2027/companion-android` als `:fetchplayer`-Submodul für die kombinierte Companion-APK einzubinden:
1. Code/Ressourcen aus `app/src/` in `companion-android/fetchplayer/src/` übernehmen.
2. Im Modul-`build.gradle.kts` von `:fetchplayer` `id("com.android.library")` statt `com.android.application` (ohne `applicationId`) verwenden und `buildConfigField("String", "VERSION_NAME", "\"<version>\"")` setzen.
3. Alle Aufrufe aus `CuratorVoiceHandler.kt`, `SnViewModel.kt`, `SnAudioManager.kt` und `AndroidDeviceTools.kt` funktionieren ohne Anpassung weiter – plus Zugriff auf die neuen `FetchPlayerBridge`-Funktionen.
