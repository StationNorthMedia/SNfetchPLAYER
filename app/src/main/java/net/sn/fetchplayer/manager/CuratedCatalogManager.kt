package net.sn.fetchplayer.manager

import android.content.Context
import android.content.SharedPreferences
import net.sn.fetchplayer.manager.PlaylistManager.RawPlaylistItem
import net.sn.fetchplayer.util.AppLogger
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.io.File
import java.util.UUID

data class CustomPlaylist(
    val id: String,
    var name: String,
    val tracks: MutableList<RawPlaylistItem> = mutableListOf()
)

class CuratedCatalogManager(private val context: Context) {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val prefs: SharedPreferences = context.getSharedPreferences("sn_playlists_prefs", Context.MODE_PRIVATE)
    private val playlistsDir: File = File(context.filesDir, "playlists").apply { if (!exists()) mkdirs() }
    private val legacyCatalogFile: File = File(context.filesDir, "curated_catalog.json")

    init {
        ensureDefaultPlaylistsExist()
    }

    private data class BundledPreset(
        val id: String,
        val name: String,
        val assetFile: String
    )

    private fun ensureDefaultPlaylistsExist() {
        val mainTracks = loadPresetFromAssets("main_top100.json")
        val mainFile = File(playlistsDir, "default_main_top100.json")
        val mainMixUpgraded = prefs.getBoolean("main_mix_v49_seeded", false)
        if (!mainFile.exists()) {
            if (mainTracks.isNotEmpty()) {
                val mainPlaylist = CustomPlaylist(
                    id = "default_main_top100",
                    name = "Station North Main Mix",
                    tracks = mainTracks.toMutableList()
                )
                savePlaylistInternal(mainPlaylist)
                AppLogger.d("CuratedCatalogManager", "Seeded default main playlist: ${mainPlaylist.name}")
            }
            prefs.edit().putBoolean("main_mix_v49_seeded", true).apply()
        } else if (!mainMixUpgraded) {
            val existingMain = getPlaylistById("default_main_top100")
            if (existingMain != null && existingMain.tracks.size <= 100 && mainTracks.isNotEmpty()) {
                val updatedMain = CustomPlaylist(
                    id = "default_main_top100",
                    name = "Station North Main Mix",
                    tracks = mainTracks.toMutableList()
                )
                savePlaylistInternal(updatedMain)
                AppLogger.d("CuratedCatalogManager", "Upgraded untouched default main playlist to ${mainTracks.size} tracks")
            }
            prefs.edit().putBoolean("main_mix_v49_seeded", true).apply()
        }

        val presets = listOf(
            BundledPreset("preset_rnb_top50", "US R&B Top 50", "us_rnb_top50.json"),
            BundledPreset("preset_hiphop_top50", "US HipHop Top 50", "us_hiphop_top50.json"),
            BundledPreset("preset_female_kpop_50", "Female K-Pop Top 50", "female_kpop_top50.json"),
            BundledPreset("preset_late_night_alt_rnb_50", "Late Night Alt R&B 50", "late_night_alt_rnb_50.json"),
            BundledPreset("preset_neo_soul_50", "Neo Soul 50", "neo_soul_50.json"),
            BundledPreset("preset_groove_trap_50", "Groove Trap House 50", "groove_trap_house_50.json"),
            BundledPreset("preset_afrobeats_amapiano_50", "Afrobeats & Amapiano 50", "afrobeats_amapiano_50.json"),
            BundledPreset("preset_dancehall_reggae_50", "Dancehall & Reggae Fusion 50", "dancehall_reggae_fusion_50.json"),
            BundledPreset("preset_reggaeton_latin_30", "Reggaeton & Latin Urban 30", "reggaeton_latin_urban_30.json"),
            BundledPreset("preset_deep_house_ukg_50", "Deep House & UK Garage 50", "deep_house_uk_garage_50.json"),
            BundledPreset("preset_disco_house_50", "Disco House 50", "disco_house_50.json"),
            BundledPreset("preset_funk_soul_70s_80s_50", "Funk, Soul & Boogie 70s/80s 50", "funk_soul_boogie_70s_80s_50.json"),
            BundledPreset("preset_us_90s_pop_50", "US 90s Pop Throwbacks 50", "us_90s_pop_throwbacks_50.json"),
            BundledPreset("preset_soft_rock_30", "Soft Rock Top 30", "soft_rock_top30.json")
        )

        for (preset in presets) {
            val file = File(playlistsDir, "${preset.id}.json")
            if (!file.exists()) {
                val tracks = loadPresetFromAssets(preset.assetFile)
                if (tracks.isNotEmpty()) {
                    savePlaylistInternal(CustomPlaylist(preset.id, preset.name, tracks.toMutableList()))
                }
            }
        }

        if (!prefs.contains("active_playlist_id")) {
            setActivePlaylistId("default_main_top100")
        }
    }

    fun loadPresetFromAssets(assetFileName: String = "main_top100.json"): List<RawPlaylistItem> {
        return try {
            val jsonString = context.assets.open(assetFileName).bufferedReader().use { it.readText() }
            val type = object : TypeToken<List<RawPlaylistItem>>() {}.type
            gson.fromJson(jsonString, type) ?: emptyList()
        } catch (e: Exception) {
            AppLogger.e("CuratedCatalogManager", "Failed to load preset $assetFileName from assets", e)
            emptyList()
        }
    }

    @Synchronized
    fun getPlaylists(): List<CustomPlaylist> {
        val files = playlistsDir.listFiles { _, name -> name.endsWith(".json") } ?: return emptyList()
        val playlists = mutableListOf<CustomPlaylist>()
        val type = object : TypeToken<CustomPlaylist>() {}.type

        for (file in files) {
            try {
                val json = file.readText()
                val playlist = gson.fromJson<CustomPlaylist>(json, type)
                if (playlist != null) {
                    playlists.add(playlist)
                }
            } catch (e: Exception) {
                AppLogger.e("CuratedCatalogManager", "Failed to read playlist file ${file.name}", e)
            }
        }
        playlists.sortBy { it.name.lowercase() }
        return playlists
    }

    fun getActivePlaylistId(): String {
        return prefs.getString("active_playlist_id", "default_main_top100") ?: "default_main_top100"
    }

    fun setActivePlaylistId(playlistId: String) {
        prefs.edit().putString("active_playlist_id", playlistId).apply()
    }

    @Synchronized
    fun getActivePlaylist(): CustomPlaylist {
        val activeId = getActivePlaylistId()
        val file = File(playlistsDir, "$activeId.json")
        if (file.exists()) {
            try {
                val type = object : TypeToken<CustomPlaylist>() {}.type
                val playlist = gson.fromJson<CustomPlaylist>(file.readText(), type)
                if (playlist != null) return playlist
            } catch (e: Exception) {
                AppLogger.e("CuratedCatalogManager", "Error reading active playlist: $activeId", e)
            }
        }
        val fallback = getPlaylists().firstOrNull() ?: CustomPlaylist("default_main_top100", "Station North Main Mix (100 Hits)", loadPresetFromAssets("main_top100.json").toMutableList())
        setActivePlaylistId(fallback.id)
        return fallback
    }

    @Synchronized
    fun createPlaylist(name: String, tracks: List<RawPlaylistItem> = emptyList()): CustomPlaylist {
        val newId = "playlist_" + UUID.randomUUID().toString().take(8)
        val playlist = CustomPlaylist(
            id = newId,
            name = name.ifEmpty { "New Playlist" },
            tracks = tracks.toMutableList()
        )
        savePlaylistInternal(playlist)
        setActivePlaylistId(newId)
        AppLogger.d("CuratedCatalogManager", "Created new playlist: ${playlist.name} [$newId]")
        return playlist
    }

    @Synchronized
    fun renamePlaylist(id: String, newName: String): Boolean {
        val playlist = getPlaylistById(id) ?: return false
        playlist.name = newName.ifEmpty { "Untitled Playlist" }
        return savePlaylistInternal(playlist)
    }

    @Synchronized
    fun deletePlaylist(id: String): Boolean {
        val playlists = getPlaylists()
        if (playlists.size <= 1) {
            AppLogger.w("CuratedCatalogManager", "Cannot delete the last remaining playlist.")
            return false
        }
        val file = File(playlistsDir, "$id.json")
        val deleted = file.delete()
        if (deleted && getActivePlaylistId() == id) {
            val remaining = getPlaylists().firstOrNull()
            if (remaining != null) {
                setActivePlaylistId(remaining.id)
            }
        }
        return deleted
    }

    fun getPlaylistById(id: String): CustomPlaylist? {
        val file = File(playlistsDir, "$id.json")
        if (!file.exists()) return null
        return try {
            val type = object : TypeToken<CustomPlaylist>() {}.type
            gson.fromJson<CustomPlaylist>(file.readText(), type)
        } catch (e: Exception) {
            null
        }
    }

    private fun savePlaylistInternal(playlist: CustomPlaylist): Boolean {
        return try {
            val file = File(playlistsDir, "${playlist.id}.json")
            file.writeText(gson.toJson(playlist))
            true
        } catch (e: Exception) {
            AppLogger.e("CuratedCatalogManager", "Failed to save playlist ${playlist.id}", e)
            false
        }
    }

    @Synchronized
    fun getCuratedTracks(): List<RawPlaylistItem> {
        return getActivePlaylist().tracks
    }

    @Synchronized
    fun resetToDefaultCatalog(): List<RawPlaylistItem> {
        val active = getActivePlaylist()
        val defaultTracks = loadPresetFromAssets("us_rnb_top50.json")
        active.tracks.clear()
        active.tracks.addAll(defaultTracks)
        savePlaylistInternal(active)
        AppLogger.d("CuratedCatalogManager", "Reset playlist '${active.name}' to default Top 50 (${defaultTracks.size} tracks)")
        return defaultTracks
    }

    @Synchronized
    fun replaceCatalog(newTracks: List<RawPlaylistItem>): Boolean {
        val active = getActivePlaylist()
        active.tracks.clear()
        active.tracks.addAll(newTracks)
        return savePlaylistInternal(active)
    }

    @Synchronized
    fun appendCatalog(newTracks: List<RawPlaylistItem>): List<RawPlaylistItem> {
        val active = getActivePlaylist()
        val existingIds = active.tracks.map { it.youtubeId }.toSet()
        var addedCount = 0
        for (track in newTracks) {
            if (!existingIds.contains(track.youtubeId)) {
                active.tracks.add(track)
                addedCount++
            }
        }
        savePlaylistInternal(active)
        AppLogger.d("CuratedCatalogManager", "Appended $addedCount tracks to playlist '${active.name}'")
        return active.tracks
    }

    @Synchronized
    fun saveCatalog(tracks: List<RawPlaylistItem>): Boolean {
        return replaceCatalog(tracks)
    }

    @Synchronized
    fun isSaved(youtubeId: String): Boolean {
        return getCuratedTracks().any { it.youtubeId == youtubeId }
    }

    @Synchronized
    fun addTrack(youtubeId: String, title: String, artist: String): Boolean {
        val active = getActivePlaylist()
        if (active.tracks.any { it.youtubeId == youtubeId }) return false
        active.tracks.add(RawPlaylistItem(youtubeId, title, artist))
        return savePlaylistInternal(active)
    }

    @Synchronized
    fun removeTrack(youtubeId: String): Boolean {
        val active = getActivePlaylist()
        val removed = active.tracks.removeAll { it.youtubeId == youtubeId }
        if (removed) {
            savePlaylistInternal(active)
        }
        return removed
    }

    @Synchronized
    fun updateTrack(youtubeId: String, newTitle: String, newArtist: String): Boolean {
        val active = getActivePlaylist()
        val index = active.tracks.indexOfFirst { it.youtubeId == youtubeId }
        if (index != -1) {
            active.tracks[index] = RawPlaylistItem(youtubeId, newTitle, newArtist)
            return savePlaylistInternal(active)
        }
        return false
    }

    @Synchronized
    fun getJsonContent(): String {
        val active = getActivePlaylist()
        return gson.toJson(active.tracks)
    }

    @Synchronized
    fun getJsonContentForPlaylist(playlistId: String?): String {
        val target = if (!playlistId.isNullOrBlank()) getPlaylistById(playlistId) else null
        val playlist = target ?: getActivePlaylist()
        return gson.toJson(playlist.tracks)
    }

    @Synchronized
    fun syncPresetFromRemote(presetId: String, displayName: String, rawJson: String): Boolean {
        return try {
            val listType = object : TypeToken<List<RawPlaylistItem>>() {}.type
            val tracks: List<RawPlaylistItem> = gson.fromJson(rawJson, listType) ?: emptyList()
            if (tracks.isEmpty()) return false
            val playlist = CustomPlaylist(presetId, displayName, tracks.toMutableList())
            savePlaylistInternal(playlist)
            AppLogger.d("CuratedCatalogManager", "OTA synced playlist '$displayName' (${tracks.size} tracks)")
            true
        } catch (e: Exception) {
            AppLogger.e("CuratedCatalogManager", "Failed to OTA sync playlist '$presetId'", e)
            false
        }
    }

    fun getFilePath(): String {
        val activeId = getActivePlaylistId()
        return File(playlistsDir, "$activeId.json").absolutePath
    }
}
