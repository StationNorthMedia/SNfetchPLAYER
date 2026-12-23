package net.sn.fetchplayer.manager

import android.content.Context
import net.sn.fetchplayer.extractor.ExternalApiExtractor
import net.sn.fetchplayer.extractor.NativeInnerTubeExtractor
import net.sn.fetchplayer.extractor.NewPipeStreamExtractor
import net.sn.fetchplayer.model.PlaybackMode
import net.sn.fetchplayer.model.Track
import net.sn.fetchplayer.util.AppLogger
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class PlaylistManager(
    private val context: Context,
    private val stationContentManager: StationContentManager
) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    data class ResolvedMedia(
        val url: String,
        val audioUrl: String? = null,
        val sourceClient: String? = null,
        val muxedVideoUrl: String? = null
    )

    private val gson = Gson()
    private val shufflePrefs = context.getSharedPreferences("sn_shuffle_history", Context.MODE_PRIVATE)
    private val resolvedCache = ConcurrentHashMap<String, ResolvedMedia>()
    private val mutex = Mutex()
    private val historyStack = ArrayDeque<Track>()

    private var masterCatalog: List<RawPlaylistItem> = emptyList()
    private val currentShuffleList = mutableListOf<RawPlaylistItem>()
    private var shuffleIndex = 0
    private var globalTrackCounter = 0

    data class RawPlaylistItem(
        val youtubeId: String,
        val title: String,
        val artist: String
    ) : java.io.Serializable

    init {
        initMasterCatalog()
    }

    private fun initMasterCatalog() {
        try {
            val curatedTracks = CuratedCatalogManager(context).getCuratedTracks()
            if (curatedTracks.isNotEmpty()) {
                masterCatalog = curatedTracks
                AppLogger.d("PlaylistManager", "Loaded ${curatedTracks.size} tracks into masterCatalog from CuratedCatalogManager")
                reshuffleCatalog()
                return
            }
        } catch (e: Exception) {
            AppLogger.e("PlaylistManager", "Failed to load catalog via CuratedCatalogManager", e)
        }

        try {
            val jsonString = context.assets.open("us_rnb_top50.json").bufferedReader().use { it.readText() }
            val type = object : TypeToken<List<RawPlaylistItem>>() {}.type
            val items: List<RawPlaylistItem> = gson.fromJson(jsonString, type)
            if (items.isNotEmpty()) {
                masterCatalog = items
                AppLogger.d("PlaylistManager", "Loaded ${items.size} tracks from assets/us_rnb_top50.json")
                reshuffleCatalog()
                return
            }
        } catch (e: Exception) {
            AppLogger.e("PlaylistManager", "Failed to load us_rnb_top50.json from assets", e)
        }

        masterCatalog = listOf(
            RawPlaylistItem("GxBSyx85Kp8", "Yeah!", "Usher ft. Lil Jon, Ludacris"),
            RawPlaylistItem("o3IWTfcks4k", "U Got It Bad", "Usher"),
            RawPlaylistItem("t5XNWFw5HVw", "Burn", "Usher"),
            RawPlaylistItem("fPgf2meEX1w", "My Boo", "Usher ft. Alicia Keys"),
            RawPlaylistItem("YtC92pzp5vw", "Goodies", "Ciara ft. Petey Pablo")
        )
        reshuffleCatalog()
    }

    fun updateMasterCatalog(newCatalog: List<RawPlaylistItem>) {
        if (newCatalog.isNotEmpty()) {
            masterCatalog = newCatalog
            AppLogger.d("PlaylistManager", "Master catalog updated with ${newCatalog.size} items. Triggering reshuffle.")
            reshuffleCatalog()
        }
    }

    private fun getRecentIds(): MutableList<String> {
        val raw = shufflePrefs.getString("recent_youtube_ids", null) ?: return mutableListOf()
        return raw.split(",").filter { it.isNotBlank() }.toMutableList()
    }

    private fun recordRecentlyPlayed(youtubeId: String) {
        if (youtubeId.isBlank()) return
        val recent = getRecentIds()
        recent.remove(youtubeId)
        recent.add(youtubeId)
        val trimmed = if (recent.size > 150) recent.takeLast(150) else recent
        shufflePrefs.edit().putString("recent_youtube_ids", trimmed.joinToString(",")).apply()
    }

    private fun reshuffleCatalog() {
        currentShuffleList.clear()
        val recentAll = getRecentIds()
        val effectiveWindow = (masterCatalog.size / 2).coerceAtMost(recentAll.size)
        val recentSet = if (effectiveWindow > 0) recentAll.takeLast(effectiveWindow).toSet() else emptySet()

        val fresh = masterCatalog.filter { it.youtubeId !in recentSet }.toMutableList()
        val recent = masterCatalog.filter { it.youtubeId in recentSet }.toMutableList()
        fresh.shuffle()
        recent.shuffle()

        currentShuffleList.addAll(fresh)
        currentShuffleList.addAll(recent)
        shuffleIndex = 0
        AppLogger.d("PlaylistManager", "Reshuffled playlist catalog (${currentShuffleList.size} tracks: ${fresh.size} fresh, ${recent.size} recent deferred)")
    }

    suspend fun getPreviousTrack(): Track? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (historyStack.size > 1) {
                historyStack.pop() // Remove current
                val prev = historyStack.peek()
                AppLogger.d("PlaylistManager", "Popped previous track from history: '${prev?.title}'")
                return@withContext prev
            }
        }
        return@withContext null
    }

    suspend fun getNextTrack(mode: PlaybackMode): Track = withContext(Dispatchers.IO) {
        mutex.withLock {
            globalTrackCounter++

            // Count how many consecutive YouTube tracks exist at the top of historyStack since the last Station Content
            var ytTracksSinceLastStation = 0
            for (pastTrack in historyStack) {
                if (pastTrack.isStationContent) {
                    break
                }
                ytTracksSinceLastStation++
            }

            AppLogger.d("PlaylistManager", "2:1 Rotation Check -> YouTube tracks since last Station Content: $ytTracksSinceLastStation")

            // Check if 2 YouTube tracks played since last Station Content -> insert Station Content (ID or Jingle)
            if (ytTracksSinceLastStation >= 2) {
                val stationTrack = stationContentManager.getStationContentForMode(mode)
                if (stationTrack != null) {
                    AppLogger.d("PlaylistManager", "ROTATION -> Inserting Station Content [${stationTrack.title}] for mode $mode")
                    historyStack.push(stationTrack)
                    return@withContext stationTrack
                } else {
                    AppLogger.d("PlaylistManager", "ROTATION -> Station Content unavailable/placeholder. Skipping directly to YouTube track.")
                }
            }

            // Pick next YouTube track
            var attempts = 0
            while (attempts < 10) {
                attempts++
                if (shuffleIndex >= currentShuffleList.size) {
                    reshuffleCatalog()
                }

                val rawItem = currentShuffleList[shuffleIndex]
                shuffleIndex++

                AppLogger.d("PlaylistManager", "Resolving track #$globalTrackCounter (Attempt $attempts): '${rawItem.artist} - ${rawItem.title}' [${rawItem.youtubeId}]")

                val isAudioOnly = (mode == PlaybackMode.SN_RADIO)
                val resolved = resolveStreamMedia(rawItem.youtubeId, isAudioOnly)

                if (resolved != null && resolved.url.isNotEmpty()) {
                    AppLogger.d("PlaylistManager", "SUCCESS resolved stream URL for [${rawItem.youtubeId}]")
                    val track = Track(
                        id = rawItem.youtubeId + "_" + globalTrackCounter,
                        title = rawItem.title,
                        artist = rawItem.artist,
                        youtubeId = rawItem.youtubeId,
                        resolvedStreamUrl = resolved.url,
                        resolvedAudioUrl = resolved.audioUrl,
                        resolvedMuxedVideoUrl = resolved.muxedVideoUrl,
                        sourceClient = resolved.sourceClient,
                        isStationContent = false,
                        isLocalVideo = false,
                        localResourceUri = null
                    )
                    historyStack.push(track)
                    recordRecentlyPlayed(rawItem.youtubeId)
                    return@withContext track
                } else {
                    AppLogger.d("PlaylistManager", "Failed to resolve stream for [${rawItem.youtubeId}]")
                }
            }

            AppLogger.e("PlaylistManager", "All resolution attempts failed.")
            val fallbackTrack = Track(
                id = "fallback_$globalTrackCounter",
                title = "Station North Stream Fallback",
                artist = "Station North Network",
                resolvedStreamUrl = null,
                isStationContent = false,
                isLocalVideo = false,
                localResourceUri = null
            )
            return@withContext fallbackTrack
        }
    }

    suspend fun prefetchNextTracks(mode: PlaybackMode, count: Int = 2) = withContext(Dispatchers.IO) {
        mutex.withLock {
            var tempIndex = shuffleIndex
            val isAudioOnly = (mode == PlaybackMode.SN_RADIO)
            for (i in 1..count) {
                if (tempIndex < currentShuffleList.size) {
                    val item = currentShuffleList[tempIndex]
                    tempIndex++
                    AppLogger.d("PlaylistManager", "Prefetching stream for [${item.youtubeId}]")
                    resolveStreamUri(item.youtubeId, isAudioOnly)
                }
            }
        }
    }

    suspend fun resolveTrack(rawItem: RawPlaylistItem, mode: PlaybackMode): Track? = withContext(Dispatchers.IO) {
        val isAudioOnly = (mode == PlaybackMode.SN_RADIO)
        val resolved = resolveStreamMedia(rawItem.youtubeId, isAudioOnly)
        if (resolved != null && resolved.url.isNotEmpty()) {
            return@withContext Track(
                id = rawItem.youtubeId + "_curator_" + System.currentTimeMillis(),
                title = rawItem.title,
                artist = rawItem.artist,
                youtubeId = rawItem.youtubeId,
                resolvedStreamUrl = resolved.url,
                resolvedAudioUrl = resolved.audioUrl,
                resolvedMuxedVideoUrl = resolved.muxedVideoUrl,
                sourceClient = resolved.sourceClient,
                isStationContent = false,
                isLocalVideo = false,
                localResourceUri = null
            )
        }
        return@withContext null
    }

    fun invalidateCache(youtubeId: String) {
        val prefix = "${youtubeId}_"
        resolvedCache.keys.removeIf { it.startsWith(prefix) }
        AppLogger.d("PlaylistManager", "Invalidated stream cache for [$youtubeId]")
    }

    suspend fun resolveTrackWithFallback(
        track: Track,
        mode: PlaybackMode,
        excludedClients: Set<String>
    ): Track? = withContext(Dispatchers.IO) {
        val ytId = track.youtubeId ?: return@withContext null
        invalidateCache(ytId)
        val isAudioOnly = (mode == PlaybackMode.SN_RADIO)
        val resolved = resolveStreamMedia(ytId, isAudioOnly, excludedClients)
        if (resolved != null && resolved.url.isNotEmpty()) {
            return@withContext track.copy(
                resolvedStreamUrl = resolved.url,
                resolvedAudioUrl = resolved.audioUrl,
                resolvedMuxedVideoUrl = resolved.muxedVideoUrl,
                sourceClient = resolved.sourceClient
            )
        }
        return@withContext null
    }

    suspend fun resolveStreamUri(youtubeId: String, isAudioOnly: Boolean): String? =
        resolveStreamMedia(youtubeId, isAudioOnly)?.url

    suspend fun resolveStreamMedia(
        youtubeId: String,
        isAudioOnly: Boolean,
        excludedClients: Set<String> = emptySet()
    ): ResolvedMedia? {
        val targetQuality = if (isAudioOnly) "auto" else SettingsManager.getVideoQuality(context)
        val cacheKey = "${youtubeId}_${if (isAudioOnly) "AUDIO" else "VIDEO_${targetQuality}"}"
        if (excludedClients.isEmpty()) {
            resolvedCache[cacheKey]?.let {
                AppLogger.d("PlaylistManager", "Using cached stream URL for $youtubeId ($cacheKey)")
                return it
            }
        }

        // Waterfall resolution in priority order based on user checkboxes
        // Tier 1: Native InnerTube Engine
        if (SettingsManager.isInnerTubeEnabled(context)) {
            AppLogger.d("PlaylistManager", "Tier 1: Native InnerTube Engine for $youtubeId")
            val extracted = NativeInnerTubeExtractor.extractStream(youtubeId, isAudioOnly, targetQuality, excludedClients)
            if (extracted != null && extracted.url.isNotEmpty()) {
                AppLogger.d("PlaylistManager", "Tier 1 SUCCESS via Native InnerTube (${extracted.sourceClient})")
                val media = ResolvedMedia(extracted.url, extracted.audioUrl, extracted.sourceClient, extracted.muxedVideoUrl)
                resolvedCache[cacheKey] = media
                return media
            }

            // Tier 1.5: NewPipeExtractor + Rhino JS Engine (live base.js signature & n-sig decryption)
            if (!excludedClients.contains("NEWPIPE")) {
                AppLogger.d("PlaylistManager", "Tier 1.5: NewPipe JS Engine for $youtubeId")
                val npExtracted = NewPipeStreamExtractor.extractStream(youtubeId, isAudioOnly, targetQuality)
                if (npExtracted != null && npExtracted.url.isNotEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 1.5 SUCCESS via NewPipe JS Engine")
                    val media = ResolvedMedia(npExtracted.url, npExtracted.audioUrl, "NEWPIPE")
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        // Tier 2: Official Station North Cloud (obfuscated endpoints)
        if (SettingsManager.isStationNorthEnabled(context)) {
            val snEndpoints = ExternalApiExtractor.getStationNorthEndpoints()
            for (endpoint in snEndpoints) {
                AppLogger.d("PlaylistManager", "Tier 2: Station North Cloud [$endpoint] for $youtubeId")
                val snUrl = ExternalApiExtractor.resolveViaStationNorthApi(youtubeId, endpoint, isAudioOnly)
                if (!snUrl.isNullOrEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 2 SUCCESS via Station North Cloud")
                    val media = ResolvedMedia(snUrl)
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        // Tier 3: yt-dlp API (User Portainer / Private Server)
        if (SettingsManager.isYtdlpApiEnabled(context)) {
            val customYtdlpUrl = SettingsManager.getYtdlpApiUrl(context)
            if (customYtdlpUrl.isNotEmpty()) {
                AppLogger.d("PlaylistManager", "Tier 3: yt-dlp Private Server [$customYtdlpUrl] for $youtubeId")
                val ytdlpUrl = ExternalApiExtractor.resolveViaStationNorthApi(youtubeId, customYtdlpUrl, isAudioOnly)
                if (!ytdlpUrl.isNullOrEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 3 SUCCESS via yt-dlp Private Server")
                    val media = ResolvedMedia(ytdlpUrl)
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        // Tier 4: Invidious Instances
        if (SettingsManager.isInvidiousEnabled(context)) {
            val customInvidiousUrl = SettingsManager.getInvidiousUrl(context)
            val instances = if (customInvidiousUrl.isNotEmpty()) listOf(customInvidiousUrl) else RemoteConfigManager.getInvidiousInstances()
            for (instance in instances) {
                AppLogger.d("PlaylistManager", "Tier 4: Invidious [$instance] for $youtubeId")
                val invidiousUrl = ExternalApiExtractor.resolveViaInvidious(youtubeId, instance, isAudioOnly)
                if (!invidiousUrl.isNullOrEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 4 SUCCESS via Invidious [$instance]")
                    val media = ResolvedMedia(invidiousUrl)
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        // Tier 5: Cobalt API
        if (SettingsManager.isCobaltEnabled(context)) {
            val customCobaltUrl = SettingsManager.getCobaltUrl(context)
            val instances = if (customCobaltUrl.isNotEmpty()) listOf(customCobaltUrl) else RemoteConfigManager.getCobaltInstances()
            for (instance in instances) {
                AppLogger.d("PlaylistManager", "Tier 5: Cobalt API [$instance] for $youtubeId")
                val cobaltUrl = ExternalApiExtractor.resolveViaCobalt(youtubeId, instance, isAudioOnly)
                if (!cobaltUrl.isNullOrEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 5 SUCCESS via Cobalt [$instance]")
                    val media = ResolvedMedia(cobaltUrl)
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        // Tier 6: Piped API
        if (SettingsManager.isPipedEnabled(context)) {
            val customPipedUrl = SettingsManager.getPipedUrl(context)
            val instances = if (customPipedUrl.isNotEmpty()) listOf(customPipedUrl) else RemoteConfigManager.getPipedInstances()
            for (instance in instances) {
                AppLogger.d("PlaylistManager", "Tier 6: Piped [$instance] for $youtubeId")
                val pipedUrl = ExternalApiExtractor.resolveViaPiped(youtubeId, instance, isAudioOnly)
                if (!pipedUrl.isNullOrEmpty()) {
                    AppLogger.d("PlaylistManager", "Tier 6 SUCCESS via Piped [$instance]")
                    val media = ResolvedMedia(pipedUrl)
                    resolvedCache[cacheKey] = media
                    return media
                }
            }
        }

        return null
    }
}
