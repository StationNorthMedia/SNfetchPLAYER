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

        val sessionPlayer = object : androidx.media3.common.ForwardingPlayer(player) {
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

            override fun seekToNext() {
                playNextTrack()
            }

            override fun seekToNextMediaItem() {
                playNextTrack()
            }

            override fun seekToPrevious() {
                playPreviousTrack()
            }

            override fun seekToPreviousMediaItem() {
                playPreviousTrack()
            }
        }
        mediaSession = androidx.media3.session.MediaSession.Builder(this, sessionPlayer).build()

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
        listener?.onTrackChanged(currentTrack, currentMode)
        listener?.onPlaybackStateChanged(player.isPlaying, player.playbackState == Player.STATE_BUFFERING)
        listener?.onRepeatStateChanged(isRepeatOneActive)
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
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
                player.prepare()
            }
            player.play()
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
        if (player.currentPosition > 3000) {
            player.seekTo(0)
            return
        }

        prepareJob?.cancel()
        prepareJob = serviceScope.launch {
            val prevTrack = playlistManager.getPreviousTrack()
            if (prevTrack != null) {
                loadAndPlayTrack(prevTrack)
            } else {
                player.seekTo(0)
            }
        }
    }

    fun playNextTrack() {
        prepareJob?.cancel()
        prepareJob = serviceScope.launch {
            AppLogger.d("RadioService", "playNextTrack requested immediately")
            if (player.mediaItemCount > 1 && player.hasNextMediaItem()) {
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
        mediaSession?.release()
        mediaSession = null
        player.release()
        super.onDestroy()
    }
}
