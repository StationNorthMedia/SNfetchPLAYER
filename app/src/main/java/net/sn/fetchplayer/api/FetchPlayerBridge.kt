package net.sn.fetchplayer.api

import android.content.Context
import android.content.Intent
import net.sn.fetchplayer.BuildConfig
import net.sn.fetchplayer.manager.CuratedCatalogManager
import net.sn.fetchplayer.manager.RemoteAssetSyncManager
import net.sn.fetchplayer.manager.SettingsManager
import net.sn.fetchplayer.service.RadioService
import net.sn.fetchplayer.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicit background control & telemetry bridge for AI agents and Companion integrations.
 * Allows SNfetchPLAYER to run standalone while exposing a stable contract for external orchestration.
 */
object FetchPlayerBridge {

    const val EXTRA_COMPANION_ID = "EXTRA_COMPANION_ID"
    const val EXTRA_SCENE_KEY = "EXTRA_SCENE_KEY"
    const val EXTRA_TARGET_MODE = "EXTRA_TARGET_MODE"
    const val EXTRA_SETTINGS_MODULE = "EXTRA_SETTINGS_MODULE"
    const val EXTRA_RELOAD_PLAYLIST = "EXTRA_RELOAD_PLAYLIST"
    const val EXTRA_AUTO_PLAY = "EXTRA_AUTO_PLAY"
    const val EXTRA_FULLSCREEN = "EXTRA_FULLSCREEN"
    const val EXTRA_PLAY_YT_ID = "EXTRA_PLAY_YT_ID"
    const val EXTRA_PLAY_TITLE = "EXTRA_PLAY_TITLE"
    const val EXTRA_PLAY_ARTIST = "EXTRA_PLAY_ARTIST"
    const val EXTRA_TV_BUMPER_PACK = "EXTRA_TV_BUMPER_PACK"
    const val EXTRA_RADIO_JINGLE_PACK = "EXTRA_RADIO_JINGLE_PACK"
    const val EXTRA_SYNC_ASSETS = "EXTRA_SYNC_ASSETS"

    fun getStatusJson(context: Context): String {
        val track = RadioService.getCurrentTrackSnapshot()
        val resolution = RadioService.getCurrentResolutionSnapshot()
        return JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("isServiceAlive", RadioService.isServiceAlive())
            put("isPlaying", RadioService.isCurrentlyPlaying())
            put("isBuffering", RadioService.isBufferingSnapshot())
            put("mode", RadioService.getCurrentModeSnapshot().name)
            put("repeatOne", RadioService.isRepeatOneSnapshot())
            put("nowPlayingSummary", RadioService.getNowPlayingSummary() ?: JSONObject.NULL)
            if (track != null) {
                put("track", JSONObject().apply {
                    put("id", track.id)
                    put("youtubeId", track.youtubeId ?: "")
                    put("title", track.title)
                    put("artist", track.artist)
                    put("sourceClient", track.sourceClient ?: "")
                    put("resolution", resolution)
                    put("isStationContent", track.isStationContent)
                })
            } else {
                put("track", JSONObject.NULL)
            }
            put("activeTvPlaylistId", SettingsManager.getTvPlaylistId(context))
            put("activeRadioPlaylistId", SettingsManager.getRadioPlaylistId(context))
            put("selectedTvBumperPack", SettingsManager.getSelectedTvPack(context))
            put("availableTvBumperPacks", JSONArray(SettingsManager.getAvailableTvPacks(context)))
            put("selectedRadioJinglePack", SettingsManager.getSelectedJinglePack(context))
            put("availableRadioJinglePacks", JSONArray(SettingsManager.getAvailableJinglePacks(context)))
        }.toString()
    }

    fun dispatchAction(context: Context, action: String, argsJson: String? = null): String {
        val args = runCatching {
            if (argsJson.isNullOrBlank()) JSONObject() else JSONObject(argsJson)
        }.getOrElse { JSONObject() }

        return when (action.lowercase().trim()) {
            "get_status" -> getStatusJson(context)

            "play" -> sendServiceAction(context, RadioService.ACTION_PLAY, "play")
            "pause" -> sendServiceAction(context, RadioService.ACTION_PAUSE, "pause")
            "next" -> sendServiceAction(context, RadioService.ACTION_NEXT, "next")
            "previous" -> sendServiceAction(context, RadioService.ACTION_PREVIOUS, "previous")
            "stop" -> sendServiceAction(context, RadioService.ACTION_STOP, "stop")

            "repeat_on" -> {
                RadioService.setRepeatOne(true)
                JSONObject().put("ok", true).put("action", "repeat_on").toString()
            }
            "repeat_off" -> {
                RadioService.setRepeatOne(false)
                JSONObject().put("ok", true).put("action", "repeat_off").toString()
            }
            "duck_on" -> {
                RadioService.setDucking(true)
                JSONObject().put("ok", true).put("action", "duck_on").toString()
            }
            "duck_off" -> {
                RadioService.setDucking(false)
                JSONObject().put("ok", true).put("action", "duck_off").toString()
            }

            "set_tv_bumper_pack" -> {
                val pack = args.optString("pack").trim()
                if (pack.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Missing 'pack' parameter").toString()
                } else {
                    SettingsManager.setSelectedTvPack(context, pack)
                    JSONObject().put("ok", true).put("selectedTvBumperPack", pack).toString()
                }
            }
            "set_radio_jingle_pack" -> {
                val pack = args.optString("pack").trim()
                if (pack.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Missing 'pack' parameter").toString()
                } else {
                    SettingsManager.setSelectedJinglePack(context, pack)
                    JSONObject().put("ok", true).put("selectedRadioJinglePack", pack).toString()
                }
            }

            "sync_assets" -> {
                RemoteAssetSyncManager.startRemoteAssetSync(context) {}
                JSONObject().put("ok", true).put("action", "sync_assets_started").toString()
            }

            "list_playlists" -> {
                val catalog = CuratedCatalogManager(context)
                val arr = JSONArray()
                catalog.getPlaylists().forEach { pl ->
                    arr.put(JSONObject().apply {
                        put("id", pl.id)
                        put("name", pl.name)
                        put("trackCount", pl.tracks.size)
                    })
                }
                JSONObject().put("ok", true).put("playlists", arr).toString()
            }

            "open_mode" -> {
                val mode = args.optString("mode", "SN_TV")
                val autoPlay = args.optBoolean("autoPlay", true)
                val fullscreen = if (args.has("fullscreen")) args.optBoolean("fullscreen") else null
                launchPlayer(context) {
                    putExtra(EXTRA_TARGET_MODE, mode)
                    putExtra(EXTRA_AUTO_PLAY, autoPlay)
                    if (fullscreen != null) putExtra(EXTRA_FULLSCREEN, fullscreen)
                }
                JSONObject().put("ok", true).put("mode", mode).toString()
            }

            "open_settings" -> {
                val module = args.optInt("module", 0)
                launchPlayer(context) {
                    putExtra(EXTRA_TARGET_MODE, "SN_SETTINGS")
                    putExtra(EXTRA_SETTINGS_MODULE, module)
                    putExtra(EXTRA_AUTO_PLAY, false)
                }
                JSONObject().put("ok", true).put("settingsModule", module).toString()
            }

            "play_track" -> {
                val ytId = args.optString("youtubeId").trim()
                if (ytId.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Missing 'youtubeId'").toString()
                } else {
                    val mode = args.optString("mode", "SN_TV")
                    val title = args.optString("title", "Track")
                    val artist = args.optString("artist", "Station North")
                    launchPlayer(context) {
                        putExtra(EXTRA_TARGET_MODE, mode)
                        putExtra(EXTRA_PLAY_YT_ID, ytId)
                        putExtra(EXTRA_PLAY_TITLE, title)
                        putExtra(EXTRA_PLAY_ARTIST, artist)
                    }
                    JSONObject().put("ok", true).put("youtubeId", ytId).put("mode", mode).toString()
                }
            }

            "play_playlist" -> {
                val playlistId = args.optString("playlistId").trim()
                val mode = args.optString("mode", "SN_TV")
                if (playlistId.isBlank()) {
                    JSONObject().put("ok", false).put("error", "Missing 'playlistId'").toString()
                } else {
                    if (mode == "SN_RADIO") SettingsManager.setRadioPlaylistId(context, playlistId)
                    else SettingsManager.setTvPlaylistId(context, playlistId)
                    launchPlayer(context) {
                        putExtra(EXTRA_TARGET_MODE, mode)
                        putExtra(EXTRA_RELOAD_PLAYLIST, true)
                        putExtra(EXTRA_AUTO_PLAY, true)
                    }
                    JSONObject().put("ok", true).put("playlistId", playlistId).put("mode", mode).toString()
                }
            }

            else -> JSONObject().put("ok", false).put("error", "Unknown action: $action").toString()
        }
    }

    private fun sendServiceAction(context: Context, serviceAction: String, label: String): String {
        val intent = Intent(context, RadioService::class.java).setAction(serviceAction)
        val started = runCatching {
            context.startService(intent)
            true
        }.getOrDefault(false)
        return JSONObject().put("ok", started).put("action", label).toString()
    }

    private fun launchPlayer(context: Context, configure: Intent.() -> Unit) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .apply(configure)
        context.startActivity(intent)
    }
}
