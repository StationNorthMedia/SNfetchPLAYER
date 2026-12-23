package net.sn.fetchplayer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat as MediaNotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import net.sn.fetchplayer.R
import net.sn.fetchplayer.manager.CuratedCatalogManager
import net.sn.fetchplayer.manager.PlaylistManager
import net.sn.fetchplayer.manager.SettingsManager
import net.sn.fetchplayer.manager.StationContentManager
import net.sn.fetchplayer.model.PlaybackMode
import net.sn.fetchplayer.model.Track
import net.sn.fetchplayer.ui.MainActivity
import net.sn.fetchplayer.util.AppLogger
import net.sn.fetchplayer.util.BufferingDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RadioService : Service() {

    companion object {
        const val CHANNEL_ID = "sn_radio_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_PLAY = "action_play"
        const val ACTION_PAUSE = "action_pause"
        const val ACTION_NEXT = "action_next"
        const val ACTION_PREVIOUS = "action_previous"
        const val ACTION_STOP = "action_stop"

        @Volatile
        private var activeInstance: RadioService? = null
        @Volatile
        private var isPlayingCached: Boolean = false
        @Volatile
        private var isBufferingCached: Boolean = false
        @Volatile
        private var currentTrackCached: Track? = null
        @Volatile
        private var currentModeCached: PlaybackMode = PlaybackMode.SN_TV
        @Volatile
        private var currentResolutionCached: String = ""
        @Volatile
        private var currentRepeatOneCached: Boolean = false

        fun isServiceAlive(): Boolean = activeInstance != null

        fun isCurrentlyPlaying(): Boolean = activeInstance != null && isPlayingCached

        fun isBufferingSnapshot(): Boolean = activeInstance != null && isBufferingCached

        fun isRepeatOneSnapshot(): Boolean = activeInstance != null && currentRepeatOneCached

        fun getCurrentTrackSnapshot(): Track? = if (activeInstance != null) currentTrackCached else null

        fun getCurrentModeSnapshot(): PlaybackMode = currentModeCached

        fun getCurrentResolutionSnapshot(): String = if (activeInstance != null) currentResolutionCached else ""

        fun getNowPlayingSummary(): String? {
            if (activeInstance == null) return null
            val track = currentTrackCached ?: return null
            val modeLabel = if (currentModeCached == PlaybackMode.SN_RADIO) "SN-RADIO" else "SN-TV"
            val stateLabel = if (isPlayingCached) "läuft gerade" else "pausiert"
            return "${track.artist} – ${track.title} ($modeLabel, $stateLabel)"
        }

        fun getCurrentRawTrack(): PlaylistManager.RawPlaylistItem? {
            val track = currentTrackCached ?: return null
            val ytId = track.youtubeId ?: return null
            if (track.isStationContent || ytId.startsWith("SN_")) return null
            return PlaylistManager.RawPlaylistItem(ytId, track.title, track.artist)
        }

        fun setRepeatOne(enabled: Boolean) {
            val svc = activeInstance ?: return
            svc.mainHandler.post {
                if (svc.isRepeatOneActive != enabled) {
                    svc.toggleRepeatOne()
                }
            }
        }

        fun setDucking(active: Boolean) {
            activeInstance?.let { svc ->
                svc.mainHandler.post {
                    runCatching { svc.player.volume = if (active) 0.22f else 1.0f }
                }
            }
        }

        fun pauseIfPlaying(): Boolean {
            val svc = activeInstance ?: return false
            if (!isPlayingCached) return false
            svc.mainHandler.post {
                runCatching { svc.player.pause() }
            }
            return true
        }

        fun resumeIfAlive() {
            val svc = activeInstance ?: return
            svc.mainHandler.post {
                runCatching {
                    if (!svc.player.isPlaying && svc.player.mediaItemCount > 0) {
                        svc.player.play()
                    }
                }
            }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val binder = RadioBinder()
    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)

    lateinit var player: ExoPlayer
        private set

    private var mediaSession: androidx.media3.session.MediaSession? = null
    private var castContext: com.google.android.gms.cast.framework.CastContext? = null
    private var castPlayer: androidx.media3.cast.CastPlayer? = null
    private var mediaRouter: androidx.mediarouter.media.MediaRouter? = null
    private var mediaRouterCallback: androidx.mediarouter.media.MediaRouter.Callback? = null
    private val castHttpProxy by lazy {
        CastHttpProxy(this).also { proxy ->
            proxy.onMasterManifestParsed = {
                mainHandler.post {
                    val name = castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName
                    listener?.onCastStateChanged(isCastingActive, name)
                }
            }
        }
    }
    @Volatile
    private var isCastingActive: Boolean = false
    @Volatile
    private var activeCastClient: String? = null
    @Volatile
    private var activeCastQuality: String? = null
    private var castFinishedGuardTrackId: String? = null

    fun isCastingNow(): Boolean = isCastingActive

    fun getCastDebugText(): String? {
        if (!isCastingActive) return null
        val client = activeCastClient ?: currentTrack?.sourceClient ?: "CAST"
        val quality = castHttpProxy.lastMasterQualityLabel?.let { "Cast HLS • $it" }
            ?: activeCastQuality
            ?: "Cast"
        return "$client • $quality"
    }

    private val snArtworkBitmap: android.graphics.Bitmap by lazy {
        val size = 256
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        canvas.drawColor(androidx.core.content.ContextCompat.getColor(this, R.color.nord0))
        val drawable = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.sn_logo)
        if (drawable != null) {
            val maxBox = size * 0.72f
            val dw = drawable.intrinsicWidth.coerceAtLeast(1).toFloat()
            val dh = drawable.intrinsicHeight.coerceAtLeast(1).toFloat()
            val scale = minOf(maxBox / dw, maxBox / dh)
            val targetW = (dw * scale).toInt()
            val targetH = (dh * scale).toInt()
            val left = (size - targetW) / 2
            val top = (size - targetH) / 2
            drawable.setBounds(left, top, left + targetW, top + targetH)
            drawable.draw(canvas)
        }
        bmp
    }

    private val snArtworkBytes: ByteArray by lazy {
        val stream = java.io.ByteArrayOutputStream()
        snArtworkBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
        stream.toByteArray()
    }

    private lateinit var httpDataSourceFactory: androidx.media3.datasource.DefaultHttpDataSource.Factory

    lateinit var playlistManager: PlaylistManager
        private set

    lateinit var stationContentManager: StationContentManager
        private set

    var currentMode: PlaybackMode = PlaybackMode.SN_TV
        private set

    var currentTrack: Track? = null
        private set

    var isRepeatOneActive: Boolean = false
        private set

    private var listener: ServiceListener? = null
    private var prepareJob: Job? = null
    private lateinit var mediaSourceFactory: DefaultMediaSourceFactory
    private var consecutiveErrorCount = 0
    private val failedClientsForCurrentTrack = mutableSetOf<String>()
    private var recoveryAttemptsForCurrentTrack = 0
    private lateinit var bufferingDetector: BufferingDetector

    interface ServiceListener {
        fun onTrackChanged(track: Track?, mode: PlaybackMode)
        fun onPlaybackStateChanged(isPlaying: Boolean, isBuffering: Boolean)
        fun onRepeatStateChanged(isRepeatOne: Boolean)
        fun onCastStateChanged(isCasting: Boolean, deviceName: String?) {}
    }

    inner class RadioBinder : Binder() {
        fun getService(): RadioService = this@RadioService
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        currentModeCached = currentMode
        createNotificationChannel()
        net.sn.fetchplayer.extractor.PoTokenManager.init(this)
        serviceScope.launch(Dispatchers.IO) {
            net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.prewarm(this@RadioService)
            net.sn.fetchplayer.extractor.PoTokenManager.prewarm(this@RadioService)
        }

        stationContentManager = StationContentManager(this)
        playlistManager = PlaylistManager(this, stationContentManager)
        bufferingDetector = BufferingDetector {
            attemptStreamRecovery("Long buffering (>20s)")
        }

        val headers = mapOf(
            "Origin" to "https://www.youtube.com",
            "Referer" to "https://www.youtube.com/"
        )

        httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_TV_DOWNGRADED)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)

        val defaultDataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(
            this,
            ChunkedYoutubeDataSource.Factory(httpDataSourceFactory)
        )
        mediaSourceFactory = DefaultMediaSourceFactory(defaultDataSourceFactory)

        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(25_000, 60_000, 500, 1_000)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()
        player.repeatMode = Player.REPEAT_MODE_OFF

        mediaSession = androidx.media3.session.MediaSession.Builder(this, wrapForSession(player)).build()
        setupCastIntegration()

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (player.currentMediaItemIndex > 0) {
                    try {
                        player.removeMediaItem(0)
                        AppLogger.d("RadioService", "Removed old played media item at index 0 from queue")
                    } catch (e: Exception) {
                        AppLogger.e("RadioService", "Error removing old media item from queue", e)
                    }
                }

                mediaItem?.localConfiguration?.tag?.let { tag ->
                    if (tag is Track) {
                        currentTrack = tag
                        currentTrackCached = tag
                        currentModeCached = currentMode
                        currentResolutionCached = ""
                        failedClientsForCurrentTrack.clear()
                        recoveryAttemptsForCurrentTrack = 0
                        bufferingDetector.reset()
                        AppLogger.d("RadioService", "Track Transition -> '${tag.artist} - ${tag.title}' [Mode: $currentMode, Client: ${tag.sourceClient ?: "direct"}]")
                        listener?.onTrackChanged(tag, currentMode)
                        updateNotification()
                        queueNextMediaItem()
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                currentResolutionCached = if (videoSize.width > 0 && videoSize.height > 0) {
                    "${videoSize.width}x${videoSize.height}"
                } else {
                    ""
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuffering = playbackState == Player.STATE_BUFFERING
                isBufferingCached = isBuffering
                val stateName = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> "UNKNOWN"
                }
                AppLogger.d("RadioService", "ExoPlayer State -> $stateName (IsPlaying=${player.isPlaying})")
                if (playbackState == Player.STATE_BUFFERING) {
                    net.sn.fetchplayer.util.BootStatusTracker.report(
                        "BUFFERING STREAM",
                        "Polishing the opening frames for '${currentTrack?.title ?: "broadcast"}'..."
                    )
                    bufferingDetector.onBufferingStart()
                } else {
                    bufferingDetector.onBufferingEnd()
                }
                if (playbackState == Player.STATE_READY) {
                    consecutiveErrorCount = 0
                }
                val nextWillAutoAdvance = playbackState == Player.STATE_ENDED && !isRepeatOneActive
                listener?.onPlaybackStateChanged(player.isPlaying, isBuffering || nextWillAutoAdvance)

                if (playbackState == Player.STATE_ENDED) {
                    if (isRepeatOneActive) {
                        AppLogger.d("RadioService", "Repeat One active -> Replaying current song")
                        player.seekTo(0)
                        player.play()
                    } else {
                        AppLogger.d("RadioService", "Playback ENDED -> Triggering playNextTrack()")
                        playNextTrack()
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                AppLogger.e("RadioService", "ExoPlayer Exception [Code: ${error.errorCodeName}] message: ${error.message}", error)
                bufferingDetector.onBufferingEnd()
                consecutiveErrorCount++
                if (consecutiveErrorCount <= 8) {
                    attemptStreamRecovery("ExoPlayer ${error.errorCodeName}")
                } else {
                    AppLogger.e("RadioService", "Paused auto-skip after $consecutiveErrorCount consecutive playback errors")
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                isPlayingCached = isPlaying
                AppLogger.d("RadioService", "IsPlayingChanged -> $isPlaying")
                listener?.onPlaybackStateChanged(isPlaying, player.playbackState == Player.STATE_BUFFERING)
                updateNotification()
            }
        })

        // Initial track load
        serviceScope.launch {
            playNextTrack()
        }

        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
                    player.prepare()
                }
                player.play()
            }
            ACTION_PAUSE -> player.pause()
            ACTION_NEXT -> playNextTrack()
            ACTION_PREVIOUS -> playPreviousTrack()
            ACTION_STOP -> stopForegroundAndService()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    fun setServiceListener(serviceListener: ServiceListener?) {
        this.listener = serviceListener
        val active = activeMediaPlayer()
        listener?.onTrackChanged(currentTrack, currentMode)
        listener?.onPlaybackStateChanged(active.isPlaying, active.playbackState == Player.STATE_BUFFERING)
        listener?.onRepeatStateChanged(isRepeatOneActive)
        val castName = if (isCastingActive) {
            castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName
        } else null
        listener?.onCastStateChanged(isCastingActive, castName)
    }

    fun stopAndClear() {
        prepareJob?.cancel()
        player.stop()
        player.clearMediaItems()
        currentTrack = null
        listener?.onTrackChanged(null, currentMode)
        listener?.onPlaybackStateChanged(false, false)
        AppLogger.d("RadioService", "Playback stopped and media items cleared completely")
    }

    fun loadModePlaylistAndPlay(mode: PlaybackMode, catalogManager: CuratedCatalogManager) {
        currentMode = mode
        currentModeCached = mode
        val playlistId = if (mode == PlaybackMode.SN_TV) {
            SettingsManager.getTvPlaylistId(this)
        } else {
            SettingsManager.getRadioPlaylistId(this)
        }
        val playlist = catalogManager.getPlaylistById(playlistId) ?: catalogManager.getActivePlaylist()
        val rawItems = playlist.tracks.map { PlaylistManager.RawPlaylistItem(it.youtubeId, it.title, it.artist) }
        playlistManager.updateMasterCatalog(rawItems)
        AppLogger.d("RadioService", "Loaded playlist '${playlist.name}' (${rawItems.size} items) for mode $mode")
        player.clearMediaItems()
        playNextTrack()
    }

    fun setPlaybackMode(newMode: PlaybackMode) {
        if (currentMode == newMode) return
        currentMode = newMode
        currentModeCached = newMode
        AppLogger.d("RadioService", "Switched playback mode to: $newMode")

        player.clearMediaItems()
        playNextTrack()
    }

    fun togglePlayPause() {
        val active = activeMediaPlayer()
        if (active.isPlaying) {
            active.pause()
        } else {
            if (!isCastingActive && active.playbackState == Player.STATE_IDLE && active.mediaItemCount > 0) {
                active.prepare()
            }
            active.play()
        }
    }

    fun toggleRepeatOne() {
        isRepeatOneActive = !isRepeatOneActive
        currentRepeatOneCached = isRepeatOneActive
        player.repeatMode = if (isRepeatOneActive) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        AppLogger.d("RadioService", "Repeat One toggled -> Active: $isRepeatOneActive")
        listener?.onRepeatStateChanged(isRepeatOneActive)
    }

    fun playPreviousTrack() {
        val active = activeMediaPlayer()
        if (active.currentPosition > 3000) {
            active.seekTo(0)
            return
        }

        prepareJob?.cancel()
        prepareJob = serviceScope.launch {
            val prevTrack = playlistManager.getPreviousTrack()
            if (prevTrack != null) {
                loadAndPlayTrack(prevTrack)
            } else {
                active.seekTo(0)
            }
        }
    }

    fun playNextTrack() {
        prepareJob?.cancel()
        prepareJob = serviceScope.launch {
            AppLogger.d("RadioService", "playNextTrack requested immediately (cast=$isCastingActive)")
            if (!isCastingActive && player.mediaItemCount > 1 && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) {
                    player.prepare()
                }
                player.playWhenReady = true
                player.play()
            } else {
                val nextTrack = playlistManager.getNextTrack(currentMode)
                loadAndPlayTrack(nextTrack)
            }
        }
    }

    fun playCuratorTrack(rawItem: PlaylistManager.RawPlaylistItem) {
        prepareJob?.cancel()
        prepareJob = serviceScope.launch {
            AppLogger.d("RadioService", "playCuratorTrack requested: '${rawItem.artist} - ${rawItem.title}' [${rawItem.youtubeId}]")
            val track = playlistManager.resolveTrack(rawItem, currentMode)
            if (track != null) {
                loadAndPlayTrack(track)
            } else {
                AppLogger.e("RadioService", "Failed to resolve stream for curator track [${rawItem.youtubeId}]")
            }
        }
    }

    private fun attemptStreamRecovery(reason: String) {
        val track = currentTrack
        if (track != null && !track.isStationContent && !track.youtubeId.isNullOrEmpty() && recoveryAttemptsForCurrentTrack < 2) {
            recoveryAttemptsForCurrentTrack++
            track.sourceClient?.let { failedClientsForCurrentTrack.add(it) }
            val resumePosMs = player.currentPosition.coerceAtLeast(0L)
            AppLogger.w("RadioService", "Stream recovery #$recoveryAttemptsForCurrentTrack for '${track.title}' ($reason), excluding=$failedClientsForCurrentTrack")

            prepareJob?.cancel()
            prepareJob = serviceScope.launch {
                val recovered = playlistManager.resolveTrackWithFallback(track, currentMode, failedClientsForCurrentTrack.toSet())
                val source = if (recovered != null) buildMediaSource(recovered) else null
                if (source != null) {
                    withContext(Dispatchers.Main) {
                        currentTrack = recovered
                        bufferingDetector.reset()
                        player.setMediaSource(source)
                        if (resumePosMs > 3000L) {
                            player.seekTo(resumePosMs)
                        }
                        player.prepare()
                        player.playWhenReady = true
                        AppLogger.d("RadioService", "Recovered '${track.title}' via client=${recovered?.sourceClient ?: "fallback"}")
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        playNextTrack()
                    }
                }
            }
        } else {
            playNextTrack()
        }
    }

    private fun buildMediaSource(track: Track): MediaSource? {
        val streamUrl = track.resolvedStreamUrl
        if (streamUrl.isNullOrEmpty()) return null

        val client = track.sourceClient ?: ""
        val ua = when {
            client.startsWith("TV") -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_TV_DOWNGRADED
            client == "ANDROID_20" -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_ANDROID_20
            client == "ANDROID" -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_ANDROID
            else -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_WEB
        }
        val referer = if (client.startsWith("TV")) "https://www.youtube.com/tv" else "https://www.youtube.com/"
        val trackHttpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setDefaultRequestProperties(mapOf("Origin" to "https://www.youtube.com", "Referer" to referer))
            .setAllowCrossProtocolRedirects(true)
        val trackSourceFactory = DefaultMediaSourceFactory(
            androidx.media3.datasource.DefaultDataSource.Factory(
                this,
                ChunkedYoutubeDataSource.Factory(trackHttpFactory)
            )
        )

        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setArtworkData(snArtworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()

        val primaryItem = MediaItem.Builder()
            .setUri(Uri.parse(streamUrl))
            .setMediaMetadata(mediaMetadata)
            .setTag(track)
            .build()

        return try {
            val primarySource = trackSourceFactory.createMediaSource(primaryItem)
            val companionAudioUrl = track.resolvedAudioUrl
            if (!companionAudioUrl.isNullOrEmpty()) {
                val audioItem = MediaItem.Builder()
                    .setUri(Uri.parse(companionAudioUrl))
                    .build()
                val audioSource = trackSourceFactory.createMediaSource(audioItem)
                MergingMediaSource(primarySource, audioSource)
            } else {
                primarySource
            }
        } catch (e: Throwable) {
            AppLogger.e("RadioService", "Failed to create MediaSource for '${track.title}' [${track.sourceClient}]: ${e.message}", e)
            null
        }
    }

    private suspend fun loadAndPlayTrack(track: Track) {
        net.sn.fetchplayer.util.BootStatusTracker.report(
            "OPENING BROADCAST",
            "Summoning '${track.title}'..."
        )
        withContext(Dispatchers.Main) {
            isBufferingCached = true
            listener?.onPlaybackStateChanged(false, true)
        }
        if (isCastingActive && castPlayer != null) {
            withContext(Dispatchers.Main) {
                playTrackOnCast(track, 0L)
            }
            playlistManager.prefetchNextTracks(currentMode, 2)
            return
        }

        val source = buildMediaSource(track)
        if (source != null) {
            withContext(Dispatchers.Main) {
                player.setMediaSource(source)
                player.prepare()
                player.playWhenReady = true
            }
        } else {
            AppLogger.e("RadioService", "Cannot play track [${track.title}], skipping to next track")
            withContext(Dispatchers.Main) {
                playNextTrack()
            }
        }

        playlistManager.prefetchNextTracks(currentMode, 2)
    }

    private fun queueNextMediaItem() {
        serviceScope.launch {
            val nextTrack = playlistManager.getNextTrack(currentMode)
            val source = buildMediaSource(nextTrack)
            if (source != null) {
                withContext(Dispatchers.Main) {
                    if (player.mediaItemCount <= 1) {
                        player.addMediaSource(source)
                        AppLogger.d("RadioService", "Seamless pre-queued next track in ExoPlayer: '${nextTrack.artist} - ${nextTrack.title}'")
                    }
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = getString(R.string.channel_name)
            val descriptionText = getString(R.string.channel_description)
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager: NotificationManager =
                getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseAction = if (player.isPlaying) {
            val pauseIntent = Intent(this, RadioService::class.java).apply { action = ACTION_PAUSE }
            val pausePending = PendingIntent.getService(this, 1, pauseIntent, PendingIntent.FLAG_IMMUTABLE)
            NotificationCompat.Action(R.drawable.ic_pause, getString(R.string.pause), pausePending)
        } else {
            val playIntent = Intent(this, RadioService::class.java).apply { action = ACTION_PLAY }
            val playPending = PendingIntent.getService(this, 2, playIntent, PendingIntent.FLAG_IMMUTABLE)
            NotificationCompat.Action(R.drawable.ic_play, getString(R.string.play), playPending)
        }

        val nextIntent = Intent(this, RadioService::class.java).apply { action = ACTION_NEXT }
        val nextPending = PendingIntent.getService(this, 3, nextIntent, PendingIntent.FLAG_IMMUTABLE)
        val nextAction = NotificationCompat.Action(R.drawable.ic_next, getString(R.string.next), nextPending)

        val modeTitle = if (currentMode == PlaybackMode.SN_TV) "SN-TV" else "SN-RADIO"
        val title = currentTrack?.title ?: getString(R.string.station_north)
        val artist = currentTrack?.artist ?: modeTitle

        val mediaStyle = MediaNotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0, 1)
        mediaSession?.let { session ->
            mediaStyle.setMediaSession(session.sessionCompatToken)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("$modeTitle: $title")
            .setContentText(artist)
            .setSmallIcon(R.drawable.sn_logo_header)
            .setLargeIcon(snArtworkBitmap)
            .setColor(androidx.core.content.ContextCompat.getColor(this, R.color.nord8))
            .setContentIntent(pendingIntent)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .setOngoing(true)
            .setStyle(mediaStyle)
            .build()
    }

    private fun updateNotification() {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    fun stopForegroundAndService() {
        AppLogger.d("RadioService", "stopForegroundAndService called -> Stopping playback and service")
        try {
            player.stop()
            player.clearMediaItems()
        } catch (e: Exception) {
            AppLogger.e("RadioService", "Error stopping player during service shutdown", e)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
            isPlayingCached = false
            isBufferingCached = false
            currentTrackCached = null
            currentResolutionCached = ""
            currentRepeatOneCached = false
        }
        bufferingDetector.release()
        serviceJob.cancel()
        mediaRouterCallback?.let { cb -> runCatching { mediaRouter?.removeCallback(cb) } }
        mediaRouterCallback = null
        castPlayer?.setSessionAvailabilityListener(null)
        castPlayer?.release()
        castPlayer = null
        castHttpProxy.stop()
        mediaSession?.release()
        mediaSession = null
        player.release()
        super.onDestroy()
    }

    private fun activeMediaPlayer(): Player = if (isCastingActive && castPlayer != null) castPlayer!! else player

    private fun wrapForSession(delegate: Player): Player {
        return object : androidx.media3.common.ForwardingPlayer(delegate) {
            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun seekToNext() = playNextTrack()
            override fun seekToNextMediaItem() = playNextTrack()
            override fun seekToPrevious() = playPreviousTrack()
            override fun seekToPreviousMediaItem() = playPreviousTrack()
        }
    }

    private fun setupCastIntegration() {
        runCatching {
            val router = androidx.mediarouter.media.MediaRouter.getInstance(this)
            mediaRouter = router
            router.setRouterParams(
                androidx.mediarouter.media.MediaRouterParams.Builder()
                    .setOutputSwitcherEnabled(true)
                    .setTransferToLocalEnabled(true)
                    .build()
            )
            val selector = androidx.mediarouter.media.MediaRouteSelector.Builder()
                .addControlCategory(
                    com.google.android.gms.cast.CastMediaControlIntent.categoryForCast(
                        com.google.android.gms.cast.CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
                    )
                )
                .build()
            val cb = object : androidx.mediarouter.media.MediaRouter.Callback() {
                override fun onRouteSelected(
                    router: androidx.mediarouter.media.MediaRouter,
                    route: androidx.mediarouter.media.MediaRouter.RouteInfo,
                    reason: Int
                ) {
                    AppLogger.d("RadioService", "MediaRouter route selected: ${route.name} (reason=$reason)")
                }
            }
            mediaRouterCallback = cb
            router.addCallback(
                selector,
                cb,
                androidx.mediarouter.media.MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY
            )

            val ctx = com.google.android.gms.cast.framework.CastContext.getSharedInstance(this)
            castContext = ctx
            val cp = androidx.media3.cast.CastPlayer(ctx)
            castPlayer = cp
            cp.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!isCastingActive) return
                    val idleReason = castContext?.sessionManager?.currentCastSession
                        ?.remoteMediaClient?.mediaStatus?.idleReason
                    val finished = playbackState == Player.STATE_ENDED ||
                        (playbackState == Player.STATE_IDLE &&
                            (idleReason == com.google.android.gms.cast.MediaStatus.IDLE_REASON_FINISHED ||
                                idleReason == com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR))
                    if (finished) {
                        val activeId = currentTrack?.id
                        if (activeId != null && castFinishedGuardTrackId != activeId) {
                            castFinishedGuardTrackId = activeId
                            AppLogger.d("RadioService", "Cast track ended (state=$playbackState, idleReason=$idleReason) -> advancing to next track")
                            mainHandler.postDelayed({
                                if (isCastingActive && currentTrack?.id == activeId) {
                                    playNextTrack()
                                }
                            }, if (idleReason == com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR) 400L else 0L)
                        }
                    }
                    isBufferingCached = playbackState == Player.STATE_BUFFERING
                    listener?.onPlaybackStateChanged(cp.isPlaying, isBufferingCached)
                    updateNotification()
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    if (!isCastingActive) return
                    val activeId = currentTrack?.id
                    AppLogger.w("RadioService", "CastPlayer error on '${currentTrack?.title}': ${error.message}")
                    if (activeId != null && castFinishedGuardTrackId != activeId) {
                        castFinishedGuardTrackId = activeId
                        mainHandler.postDelayed({
                            if (isCastingActive && currentTrack?.id == activeId) {
                                playNextTrack()
                            }
                        }, 400L)
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isCastingActive) return
                    isPlayingCached = isPlaying
                    listener?.onPlaybackStateChanged(isPlaying, cp.playbackState == Player.STATE_BUFFERING)
                    updateNotification()
                }
            })
            cp.setSessionAvailabilityListener(object : androidx.media3.cast.SessionAvailabilityListener {
                override fun onCastSessionAvailable() {
                    val resumePos = player.currentPosition.coerceAtLeast(0L)
                    val track = currentTrack
                    val deviceName = ctx.sessionManager.currentCastSession?.castDevice?.friendlyName
                    isCastingActive = true
                    player.pause()
                    mediaSession?.player = wrapForSession(cp)
                    listener?.onCastStateChanged(true, deviceName)
                    AppLogger.d("RadioService", "Cast session available -> switching output to CastPlayer ($deviceName)")
                    if (track != null) {
                        playTrackOnCast(track, resumePos)
                    }
                }

                override fun onCastSessionUnavailable() {
                    val resumePos = cp.currentPosition.coerceAtLeast(0L)
                    runCatching {
                        cp.stop()
                        cp.clearMediaItems()
                        ctx.sessionManager.currentCastSession?.remoteMediaClient?.stop()
                    }
                    isCastingActive = false
                    mediaSession?.player = wrapForSession(player)
                    listener?.onCastStateChanged(false, null)
                    AppLogger.d("RadioService", "Cast session ended -> stopped remote Cast & returned to local ExoPlayer")
                    if (player.mediaItemCount > 0) {
                        if (resumePos > 0L) player.seekTo(resumePos)
                        player.prepare()
                        player.play()
                    }
                }
            })
            if (cp.isCastSessionAvailable) {
                isCastingActive = true
                mediaSession?.player = wrapForSession(cp)
                val deviceName = ctx.sessionManager.currentCastSession?.castDevice?.friendlyName
                listener?.onCastStateChanged(true, deviceName)
            }
        }.onFailure {
            AppLogger.w("RadioService", "Cast unavailable on this device: ${it.message}")
        }
    }

    private fun playTrackOnCast(track: Track, resumePosMs: Long) {
        val cp = castPlayer ?: return
        val deviceSupportsVideo = castContext?.sessionManager?.currentCastSession
            ?.castDevice?.hasCapability(com.google.android.gms.cast.CastDevice.CAPABILITY_VIDEO_OUT) == true

        if (deviceSupportsVideo && currentMode == PlaybackMode.SN_TV && !track.isStationContent && !track.youtubeId.isNullOrBlank()) {
            castFinishedGuardTrackId = null
            castHttpProxy.lastMasterQualityLabel = null
            activeCastClient = "VISIONOS"
            activeCastQuality = "Cast HLS (resolving...)"
            currentTrack = track
            currentTrackCached = track
            listener?.onTrackChanged(track, currentMode)
            updateNotification()
            prepareJob?.cancel()
            prepareJob = serviceScope.launch {
                val hlsPair = runCatching {
                    net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.resolveCastHlsUrl(track.youtubeId)
                }.getOrNull()
                if (!isCastingActive) return@launch
                if (hlsPair != null) {
                    activeCastClient = hlsPair.second
                    activeCastQuality = "Cast HLS (starting...)"
                    listener?.onCastStateChanged(true, castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName)
                    val ua = if (hlsPair.second == "VISIONOS") {
                        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"
                    } else {
                        "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
                    }
                    val proxiedHlsUrl = castHttpProxy.registerTarget(
                        hlsPair.first,
                        androidx.media3.common.MimeTypes.APPLICATION_M3U8,
                        ua
                    ) ?: hlsPair.first
                    val metadata = MediaMetadata.Builder()
                        .setTitle(track.title)
                        .setArtist(track.artist)
                        .build()
                    val item = MediaItem.Builder()
                        .setUri(proxiedHlsUrl)
                        .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                        .setMediaMetadata(metadata)
                        .build()
                    AppLogger.d("RadioService", "Casting HD HLS (${hlsPair.second}) '${track.artist} - ${track.title}' via $proxiedHlsUrl")
                    cp.playWhenReady = true
                    cp.setMediaItem(item, resumePosMs)
                    cp.prepare()
                    return@launch
                }
                playTrackOnCastDirect(track, resumePosMs, deviceSupportsVideo)
            }
            return
        }

        playTrackOnCastDirect(track, resumePosMs, deviceSupportsVideo)
    }

    private fun playTrackOnCastDirect(track: Track, resumePosMs: Long, deviceSupportsVideo: Boolean) {
        val cp = castPlayer ?: return
        val muxedVideoUrl = if (deviceSupportsVideo && currentMode == PlaybackMode.SN_TV) {
            track.resolvedMuxedVideoUrl?.takeIf { it.isNotBlank() }
                ?: if (track.resolvedAudioUrl.isNullOrBlank()) track.resolvedStreamUrl else null
        } else {
            null
        }
        val useMuxedVideo = !muxedVideoUrl.isNullOrBlank()

        val rawUrl = if (useMuxedVideo) {
            muxedVideoUrl
        } else {
            track.resolvedAudioUrl?.takeIf { it.isNotBlank() } ?: track.resolvedStreamUrl
        }
        if (rawUrl.isNullOrBlank()) {
            AppLogger.w("RadioService", "Cast skipped track '${track.title}' (no resolved URL)")
            playNextTrack()
            return
        }
        val isVideo = useMuxedVideo ||
            (track.resolvedAudioUrl.isNullOrBlank() &&
                (rawUrl.endsWith(".mp4", ignoreCase = true) || track.isStationContent))
        val mimeType = when {
            rawUrl.endsWith(".mp3", ignoreCase = true) -> androidx.media3.common.MimeTypes.AUDIO_MPEG
            isVideo -> androidx.media3.common.MimeTypes.VIDEO_MP4
            else -> androidx.media3.common.MimeTypes.AUDIO_MP4
        }
        castFinishedGuardTrackId = null
        castHttpProxy.lastMasterQualityLabel = null
        val client = track.sourceClient ?: ""
        activeCastClient = if (track.isStationContent) "STATION" else client.ifBlank { "DIRECT" }
        activeCastQuality = when {
            track.isStationContent -> "Cast MP4 (Station)"
            useMuxedVideo -> "Cast MP4 (360p)"
            else -> "Cast Audio"
        }
        val ua = when {
            client.startsWith("TV") -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_TV_DOWNGRADED
            client == "ANDROID_20" -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_ANDROID_20
            client == "ANDROID" -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_ANDROID
            else -> net.sn.fetchplayer.extractor.NativeInnerTubeExtractor.USER_AGENT_WEB
        }
        val castUrl = castHttpProxy.registerTarget(rawUrl, mimeType, ua) ?: rawUrl

        currentTrack = track
        currentTrackCached = track
        listener?.onTrackChanged(track, currentMode)
        updateNotification()

        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .build()
        val item = MediaItem.Builder()
            .setUri(castUrl)
            .setMimeType(mimeType)
            .setMediaMetadata(metadata)
            .build()

        AppLogger.d("RadioService", "Casting '${track.artist} - ${track.title}' ($mimeType) via $castUrl")
        cp.playWhenReady = true
        cp.setMediaItem(item, resumePosMs)
        cp.prepare()
    }
}
