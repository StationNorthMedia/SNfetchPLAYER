package net.sn.fetchplayer.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.widget.ProgressBar
import android.media.audiofx.Visualizer
import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AnimationUtils
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import net.sn.fetchplayer.R
import net.sn.fetchplayer.databinding.ActivityMainBinding
import android.widget.ImageButton
import android.widget.LinearLayout
import net.sn.fetchplayer.databinding.DialogCrateHubBinding
import net.sn.fetchplayer.databinding.ItemNearbyDeviceBinding
import net.sn.fetchplayer.manager.CrateArchiveManager
import net.sn.fetchplayer.manager.NearbyCrateSyncManager
import net.sn.fetchplayer.data.ArtistLexiconRepository
import net.sn.fetchplayer.data.LexiconArtist
import net.sn.fetchplayer.data.WikipediaArtistFetcher
import net.sn.fetchplayer.extractor.YouTubePlaylistExtractor
import net.sn.fetchplayer.extractor.ExternalApiExtractor
import net.sn.fetchplayer.manager.CuratedCatalogManager
import net.sn.fetchplayer.manager.CustomPlaylist
import net.sn.fetchplayer.manager.PlaylistManager.RawPlaylistItem
import net.sn.fetchplayer.model.PlaybackMode
import net.sn.fetchplayer.model.Track
import net.sn.fetchplayer.service.RadioService
import net.sn.fetchplayer.util.AppLogger
import net.sn.fetchplayer.util.CacheManager
import net.sn.fetchplayer.manager.RemoteConfigManager
import net.sn.fetchplayer.manager.SettingsManager
import net.sn.fetchplayer.ui.QueenTutorialDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity(), RadioService.ServiceListener {

    private lateinit var binding: ActivityMainBinding
    private var radioService: RadioService? = null
    private var isBound = false
    private var isFullscreen = false
    private var isHudHiding = false

    private var audioVisualizerFx: Visualizer? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var bauchbindeRunnable: Runnable? = null
    private var hudTimeoutRunnable: Runnable? = null

    private lateinit var curatedCatalogManager: CuratedCatalogManager
    private lateinit var curatorAdapter: CuratorPlaylistAdapter
    private lateinit var artistHistoryAdapter: ArtistHistoryAdapter
    private lateinit var lexiconSearchDropdownAdapter: LexiconSearchDropdownAdapter
    private var currentLexiconArtist: LexiconArtist? = null
    private var isSettingsModeActive = false
    private var activeSettingsModuleId = 0
    private var isShowingSavedCatalogTab = false
    private var pendingBridgeIntent: Intent? = null
    private var isSplashActive = false
    private var splashMinElapsed = false
    private var firstPlaybackReady = false
    private var splashFallbackRunnable: Runnable? = null
    private var pendingPackSyncRunnable: Runnable? = null

    private var chroniclesMediaPlayer: android.media.MediaPlayer? = null
    private var chroniclesItems: List<net.sn.fetchplayer.model.ChronicleCardItem> = emptyList()
    private var chroniclesAdapter: ChroniclesAdapter? = null
    private var chroniclesCurrentTrackId: Int = 1
    private var chroniclesIsAutoScroll: Boolean = true
    private var isChroniclesFullscreen: Boolean = false
    private val chroniclesHandler = Handler(Looper.getMainLooper())

    private val chroniclesProgressRunnable = object : Runnable {
        override fun run() {
            chroniclesMediaPlayer?.let { player ->
                if (player.isPlaying && player.duration > 0) {
                    val currentMs = player.currentPosition.toLong()
                    val totalMs = player.duration.toLong()
                    val progressPercent = currentMs.toFloat() / totalMs.toFloat()
                    chroniclesAdapter?.setActiveState(chroniclesCurrentTrackId, true, progressPercent, currentMs, totalMs)
                    chroniclesHandler.postDelayed(this, 200)
                }
            }
        }
    }

    private val importedPlaylistItems = mutableListOf<RawPlaylistItem>()

    private var pendingExportPlaylistId: String? = null

    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val targetPlaylistId = pendingExportPlaylistId
        pendingExportPlaylistId = null
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    val jsonStr = curatedCatalogManager.getJsonContentForPlaylist(targetPlaylistId)
                    outputStream.write(jsonStr.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "JSON exported successfully!", Toast.LENGTH_SHORT).show()
                AppLogger.d("MainActivity", "Exported JSON catalog (playlist=$targetPlaylistId) to URI: $uri")
            } catch (e: Exception) {
                AppLogger.e("MainActivity", "Failed to export JSON to SAF URI", e)
                Toast.makeText(this, "Error exporting file.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val exportLogsTxtLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { outputStream ->
                    val logs = AppLogger.getLogHistory()
                    outputStream.write(logs.toByteArray(Charsets.UTF_8))
                }
                Toast.makeText(this, "Terminal logs saved to file!", Toast.LENGTH_SHORT).show()
                AppLogger.d("MainActivity", "Saved terminal logs to URI: $uri")
            } catch (e: Exception) {
                AppLogger.e("MainActivity", "Failed to save terminal logs to file", e)
                Toast.makeText(this, "Failed to save log file.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val importJsonLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val rawBytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (rawBytes == null || rawBytes.isEmpty()) {
                    Toast.makeText(this, "Selected file is empty.", Toast.LENGTH_SHORT).show()
                    return@registerForActivityResult
                }
                // If user picked a .sncrate ZIP archive via JSON Import, handle it seamlessly
                if (rawBytes.size >= 2 && rawBytes[0] == 'P'.code.toByte() && rawBytes[1] == 'K'.code.toByte()) {
                    handleCrateImportFromUri(uri)
                    return@registerForActivityResult
                }

                val jsonString = String(rawBytes, Charsets.UTF_8).trim()
                val parsed = parseImportedJsonTracks(jsonString)
                if (parsed.isNotEmpty()) {
                    showImportChoiceDialog(parsed)
                } else {
                    Toast.makeText(this, "No valid tracks found in JSON file!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                AppLogger.e("MainActivity", "Failed to import JSON from SAF URI", e)
                Toast.makeText(this, "Error reading JSON file: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun parseImportedJsonTracks(jsonString: String): List<RawPlaylistItem> {
        val root = com.google.gson.JsonParser.parseString(jsonString)
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.has("tracks") && root.asJsonObject.get("tracks").isJsonArray ->
                root.asJsonObject.getAsJsonArray("tracks")
            else -> return emptyList()
        }

        val items = mutableListOf<RawPlaylistItem>()
        for (el in array) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val ytId = listOf("youtubeId", "youtube_id", "videoId", "id")
                .firstNotNullOfOrNull { key ->
                    if (obj.has(key) && !obj.get(key).isJsonNull) obj.get(key).asString.trim() else null
                } ?: ""
            if (ytId.isEmpty()) continue

            val title = if (obj.has("title") && !obj.get("title").isJsonNull) obj.get("title").asString.trim() else "Unknown Title"
            val artist = if (obj.has("artist") && !obj.get("artist").isJsonNull) obj.get("artist").asString.trim() else "Station North"
            items.add(RawPlaylistItem(youtubeId = ytId, title = title.ifEmpty { "Unknown Title" }, artist = artist.ifEmpty { "Station North" }))
        }
        return items
    }

    private lateinit var nearbyCrateSyncManager: NearbyCrateSyncManager
    private var activeCrateHubDialog: AlertDialog? = null

    private val importCrateFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            handleCrateImportFromUri(uri)
        }
    }

    private val nearbyPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            nearbyCrateSyncManager.startAirBeamSession()
        } else {
            Toast.makeText(this, "Nearby permissions are needed to scan and beam crates.", Toast.LENGTH_LONG).show()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as RadioService.RadioBinder
            val srv = binder.getService()
            radioService = srv
            isBound = true

            binding.playerView.player = srv.player
            srv.setServiceListener(this@MainActivity)
            srv.player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    updateStreamDebugOverlay()
                    updateTvWatermarkBounds(videoSize)
                    checkSplashWarmupReady()
                }

                override fun onRenderedFirstFrame() {
                    checkSplashWarmupReady()
                }
            })

            updateUiMode(srv.currentMode)
            updateStreamDebugOverlay()
            updateRepeatButtonState(srv.isRepeatOneActive)
            setupAudioSessionVisualizer()

            pendingBridgeIntent?.let { pending ->
                pendingBridgeIntent = null
                applyTargetModeFromIntent(pending)
            }

            AppLogger.d("MainActivity", "Service connected and bound successfully")
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            releaseAudioVisualizer()
            radioService = null
            AppLogger.d("MainActivity", "Service disconnected")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.tvAppSubHeader.text = "SNfetchPLAYER • Your TV & Radio Engine"
        binding.settingsHub.tvAppVersion.text = "Installierte Version: v${net.sn.fetchplayer.BuildConfig.VERSION_NAME}"
        binding.playerView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            binding.playerView.post { updateTvWatermarkBounds() }
        }
        startNordButtonStageBlend()

        curatedCatalogManager = CuratedCatalogManager(this)
        nearbyCrateSyncManager = NearbyCrateSyncManager(this)
        net.sn.fetchplayer.extractor.PoTokenManager.init(this)
        net.sn.fetchplayer.data.ArtistLexiconRepository.init(this)
        net.sn.fetchplayer.manager.QueenQuotesManager.init(this)

        val initialSyncState = net.sn.fetchplayer.manager.RemoteAssetSyncManager.checkLocalAssetsStatus(this)
        updateAssetSyncUi(initialSyncState)

        lifecycleScope.launch {
            net.sn.fetchplayer.manager.RemoteAssetSyncManager.syncState.collect { progress ->
                updateAssetSyncUi(progress)
            }
        }

        net.sn.fetchplayer.manager.RemoteAssetSyncManager.startRemoteAssetSync(this) { }

        runCatching {
            com.google.android.gms.cast.framework.CastContext.getSharedInstance(this)
            val castBtn = findViewById<androidx.mediarouter.app.MediaRouteButton>(R.id.btnCastRoute)
            if (castBtn != null) {
                com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(this, castBtn)
                castBtn.visibility = if (SettingsManager.isCastButtonEnabled(this)) View.VISIBLE else View.GONE
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            RemoteConfigManager.fetchAndCacheConfig(applicationContext)
        }

        if (savedInstanceState != null) {
            isSettingsModeActive = savedInstanceState.getBoolean("isSettingsModeActive", false)
            activeSettingsModuleId = savedInstanceState.getInt("activeSettingsModuleId", 0)
            isShowingSavedCatalogTab = savedInstanceState.getBoolean("isShowingSavedCatalogTab", false)
            isFullscreen = savedInstanceState.getBoolean("isFullscreen", false)
            @Suppress("UNCHECKED_CAST")
            val savedItems = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                savedInstanceState.getSerializable("importedPlaylistItems", ArrayList::class.java) as? ArrayList<RawPlaylistItem>
            } else {
                @Suppress("DEPRECATION")
                savedInstanceState.getSerializable("importedPlaylistItems") as? ArrayList<RawPlaylistItem>
            }
            if (savedItems != null) {
                importedPlaylistItems.clear()
                importedPlaylistItems.addAll(savedItems)
            }
        }

        if (savedInstanceState == null) {
            setupKineticSplashScreen()
        } else {
            binding.layoutSplashOverlay.visibility = View.GONE
        }
        setupTerminalLogger()
        setupBauchbindeDesign()
        setupCuratorStudio()
        setupArtistHistoryRecyclerView()
        setupSettingsHub()
        checkPermissions()
        setupListeners()
        setupTvFocusEffects()
        restoreSavedUiState()
        startAndBindService()
        checkAppUpdate(isManualCheck = false)

        if (intent?.action == Intent.ACTION_VIEW && intent?.data != null) {
            handleCrateImportFromUri(intent.data!!)
        }
        applyTargetModeFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            handleCrateImportFromUri(intent.data!!)
        }
        applyTargetModeFromIntent(intent)
    }

    private fun applyTargetModeFromIntent(intent: Intent?) {
        if (intent == null) return

        val prefs = getSharedPreferences("sn_fetchplayer_ui", MODE_PRIVATE)
        val fromExtraComp = intent.getStringExtra("EXTRA_COMPANION_ID")?.takeIf { it.isNotBlank() }
        val fromExtraScene = intent.getStringExtra("EXTRA_SCENE_KEY")?.takeIf { it.isNotBlank() }
        if (fromExtraComp != null || fromExtraScene != null) {
            prefs.edit().apply {
                if (fromExtraComp != null) putString("last_companion_id", fromExtraComp)
                if (fromExtraScene != null) putString("last_scene_key", fromExtraScene)
            }.apply()
        }

        val tvBumperPack = intent.getStringExtra("EXTRA_TV_BUMPER_PACK")?.takeIf { it.isNotBlank() }
        if (tvBumperPack != null) {
            SettingsManager.setSelectedTvPack(this, tvBumperPack)
            refreshPackSpinners()
        }
        val jinglePack = intent.getStringExtra("EXTRA_RADIO_JINGLE_PACK")?.takeIf { it.isNotBlank() }
        if (jinglePack != null) {
            SettingsManager.setSelectedJinglePack(this, jinglePack)
            refreshPackSpinners()
        }
        if (intent.getBooleanExtra("EXTRA_SYNC_ASSETS", false)) {
            net.sn.fetchplayer.manager.RemoteAssetSyncManager.startRemoteAssetSync(this) { progress ->
                updateAssetSyncUi(progress)
            }
        }

        val playYtId = intent.getStringExtra("EXTRA_PLAY_YT_ID")
        val playTitle = intent.getStringExtra("EXTRA_PLAY_TITLE") ?: "Track"
        val playArtist = intent.getStringExtra("EXTRA_PLAY_ARTIST") ?: "Station North"
        val settingsModule = intent.getIntExtra("EXTRA_SETTINGS_MODULE", -1)
        val reloadPlaylist = intent.getBooleanExtra("EXTRA_RELOAD_PLAYLIST", false)
        val targetMode = intent.getStringExtra("EXTRA_TARGET_MODE")
        val autoPlay = intent.getBooleanExtra("EXTRA_AUTO_PLAY", true)
        val hasFullscreen = intent.hasExtra("EXTRA_FULLSCREEN")
        val wantsFullscreen = intent.getBooleanExtra("EXTRA_FULLSCREEN", false)

        val needsService = !playYtId.isNullOrBlank() || reloadPlaylist || targetMode == "SN_RADIO" || targetMode == "SN_TV"
        if (needsService && radioService == null) {
            pendingBridgeIntent = Intent(intent)
            return
        }

        intent.removeExtra("EXTRA_TV_BUMPER_PACK")
        intent.removeExtra("EXTRA_RADIO_JINGLE_PACK")
        intent.removeExtra("EXTRA_SYNC_ASSETS")
        intent.removeExtra("EXTRA_PLAY_YT_ID")
        intent.removeExtra("EXTRA_PLAY_TITLE")
        intent.removeExtra("EXTRA_PLAY_ARTIST")
        intent.removeExtra("EXTRA_SETTINGS_MODULE")
        intent.removeExtra("EXTRA_RELOAD_PLAYLIST")
        intent.removeExtra("EXTRA_TARGET_MODE")
        intent.removeExtra("EXTRA_AUTO_PLAY")
        intent.removeExtra("EXTRA_FULLSCREEN")

        if (!playYtId.isNullOrBlank()) {
            val svc = radioService
            if (svc != null) {
                isSettingsModeActive = false
                if (targetMode == "SN_RADIO") {
                    if (binding.toggleModeGroup.checkedButtonId != R.id.btnModeRadio) {
                        binding.toggleModeGroup.check(R.id.btnModeRadio)
                    }
                    svc.setPlaybackMode(PlaybackMode.SN_RADIO)
                    updateUiMode(PlaybackMode.SN_RADIO)
                } else {
                    if (binding.toggleModeGroup.checkedButtonId != R.id.btnModeTv) {
                        binding.toggleModeGroup.check(R.id.btnModeTv)
                    }
                    svc.setPlaybackMode(PlaybackMode.SN_TV)
                    updateUiMode(PlaybackMode.SN_TV)
                }
                svc.playCuratorTrack(RawPlaylistItem(playYtId, playTitle, playArtist))
            }
            return
        }

        when (targetMode) {
            "SN_RADIO" -> {
                val alreadyActive = binding.toggleModeGroup.checkedButtonId == R.id.btnModeRadio && !isSettingsModeActive
                if (!alreadyActive) {
                    binding.toggleModeGroup.check(R.id.btnModeRadio)
                } else if (reloadPlaylist) {
                    radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_RADIO, curatedCatalogManager)
                } else if (autoPlay) {
                    radioService?.let { svc ->
                        if (!svc.player.isPlaying) {
                            if (svc.player.mediaItemCount > 0) svc.player.play()
                            else svc.loadModePlaylistAndPlay(PlaybackMode.SN_RADIO, curatedCatalogManager)
                        }
                    }
                }
            }
            "SN_TV" -> {
                val alreadyActive = binding.toggleModeGroup.checkedButtonId == R.id.btnModeTv && !isSettingsModeActive
                if (!alreadyActive) {
                    binding.toggleModeGroup.check(R.id.btnModeTv)
                } else if (reloadPlaylist) {
                    radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_TV, curatedCatalogManager)
                } else if (autoPlay) {
                    radioService?.let { svc ->
                        if (!svc.player.isPlaying) {
                            if (svc.player.mediaItemCount > 0) svc.player.play()
                            else svc.loadModePlaylistAndPlay(PlaybackMode.SN_TV, curatedCatalogManager)
                        }
                    }
                }
            }
            "SN_SETTINGS" -> {
                binding.toggleModeGroup.check(R.id.btnModeSettings)
                if (settingsModule >= 0) {
                    showSettingsModule(settingsModule)
                }
            }
        }

        if (hasFullscreen) {
            if (wantsFullscreen && !isFullscreen) enterTrueFullscreen()
            else if (!wantsFullscreen && isFullscreen) exitTrueFullscreen()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("isSettingsModeActive", isSettingsModeActive)
        outState.putInt("activeSettingsModuleId", activeSettingsModuleId)
        outState.putBoolean("isShowingSavedCatalogTab", isShowingSavedCatalogTab)
        outState.putBoolean("isFullscreen", isFullscreen)
        outState.putSerializable("importedPlaylistItems", ArrayList(importedPlaylistItems))
    }

    private fun restoreSavedUiState() {
        if (isSettingsModeActive) {
            binding.toggleModeGroup.check(R.id.btnModeSettings)
            binding.cardSettingsContainer.visibility = View.VISIBLE
            binding.cardArtistInfoContainer.visibility = View.GONE
            binding.cardPlayerContainer.visibility = View.GONE
            binding.cardTrackInfo.visibility = View.GONE
            showSettingsModule(activeSettingsModuleId)
            if (isShowingSavedCatalogTab) {
                binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabSaved)
                binding.settingsHub.layoutPlaylistInputRow.visibility = View.GONE
                curatorAdapter.isSavedCatalogView = true
                val savedTracks = curatedCatalogManager.getCuratedTracks().map { RawPlaylistItem(it.youtubeId, it.title, it.artist) }
                curatorAdapter.setItems(savedTracks)
            } else {
                binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabImported)
                binding.settingsHub.layoutPlaylistInputRow.visibility = View.VISIBLE
                curatorAdapter.isSavedCatalogView = false
                curatorAdapter.setItems(importedPlaylistItems)
            }
            updateCuratorStatusCount()
        }
        if (isFullscreen) {
            enterTrueFullscreen()
        }
    }

    private fun setupCuratorStudio() {
        val savedIds = curatedCatalogManager.getCuratedTracks().map { it.youtubeId }.toMutableSet()
        curatorAdapter = CuratorPlaylistAdapter(
            items = mutableListOf(),
            savedYtIds = savedIds,
            isSavedCatalogView = false,
            onPlayClick = { item ->
                AppLogger.d("MainActivity", "Curator selected track: '${item.title}' [${item.youtubeId}]")
                radioService?.playCuratorTrack(item)
                curatorAdapter.updatePlayingId(item.youtubeId)
            },
            onSaveClick = { item ->
                saveTrackToCuratedJson(item)
            },
            onEditClick = { item, pos ->
                showEditTrackDialog(item, pos)
            },
            onRemoveClick = { item, pos ->
                if (isShowingSavedCatalogTab) {
                    val removed = curatedCatalogManager.removeTrack(item.youtubeId)
                    if (removed) {
                        curatorAdapter.removeItemAt(pos)
                        curatorAdapter.markRemoved(item.youtubeId)
                        updateCuratorStatusCount()
                        syncMasterCatalogWithRadioService()
                        renderPlaylistManagerList()
                        Toast.makeText(this, "Removed from playlist", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    curatorAdapter.removeItemAt(pos)
                    updateCuratorStatusCount()
                    Toast.makeText(this, "Removed track from import queue", Toast.LENGTH_SHORT).show()
                }
            }
        )

        binding.settingsHub.rvCuratorPlaylist.layoutManager = LinearLayoutManager(this)
        binding.settingsHub.rvCuratorPlaylist.adapter = curatorAdapter

        updateCuratorStatusCount()
    }

    private fun showEditTrackDialog(item: RawPlaylistItem, position: Int) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_edit_track, null)
        val tvYtId = dialogView.findViewById<TextView>(R.id.tvEditYtId)
        val etTitle = dialogView.findViewById<EditText>(R.id.etEditTitle)
        val etArtist = dialogView.findViewById<EditText>(R.id.etEditArtist)

        tvYtId.text = "YouTube ID: ${item.youtubeId}"
        etTitle.setText(item.title)
        etArtist.setText(item.artist)

        AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = etTitle.text.toString().trim()
                val newArtist = etArtist.text.toString().trim()
                if (newTitle.isNotEmpty() && newArtist.isNotEmpty()) {
                    val updated = curatedCatalogManager.updateTrack(item.youtubeId, newTitle, newArtist)
                    if (updated) {
                        val updatedItem = RawPlaylistItem(item.youtubeId, newTitle, newArtist)
                        curatorAdapter.updateItemAt(position, updatedItem)
                        syncMasterCatalogWithRadioService()
                        Toast.makeText(this, "Track metadata updated!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveTrackToCuratedJson(item: RawPlaylistItem) {
        val success = curatedCatalogManager.addTrack(
            youtubeId = item.youtubeId,
            title = item.title,
            artist = item.artist
        )
        if (success) {
            curatorAdapter.markSaved(item.youtubeId)
            updateCuratorStatusCount()
            syncMasterCatalogWithRadioService()
            renderPlaylistManagerList()
            Toast.makeText(this, "✓ '${item.title}' saved to playlist!", Toast.LENGTH_SHORT).show()
            AppLogger.d("MainActivity", "CURATOR -> Saved '${item.title}' to playlist")
        } else {
            Toast.makeText(this, "'${item.title}' is already in this playlist!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncMasterCatalogWithRadioService() {
        val currentCatalog = curatedCatalogManager.getCuratedTracks()
        radioService?.playlistManager?.updateMasterCatalog(currentCatalog)
        AppLogger.d("MainActivity", "Synced master catalog with RadioService (${currentCatalog.size} tracks)")
    }

    private fun updateCuratorTabStyles() {
        val hub = binding.settingsHub
        if (isShowingSavedCatalogTab) {
            hub.btnTabSaved.setBackgroundColor(ContextCompat.getColor(this, R.color.nord15))
            hub.btnTabSaved.setTextColor(ContextCompat.getColor(this, R.color.nord0))
            hub.btnTabImported.setBackgroundColor(ContextCompat.getColor(this, R.color.nord2))
            hub.btnTabImported.setTextColor(ContextCompat.getColor(this, R.color.nord4))
        } else {
            hub.btnTabImported.setBackgroundColor(ContextCompat.getColor(this, R.color.nord8))
            hub.btnTabImported.setTextColor(ContextCompat.getColor(this, R.color.nord0))
            hub.btnTabSaved.setBackgroundColor(ContextCompat.getColor(this, R.color.nord2))
            hub.btnTabSaved.setTextColor(ContextCompat.getColor(this, R.color.nord4))
        }
    }

    private fun updateCuratorStatusCount() {
        val loadedCount = importedPlaylistItems.size
        val activePlaylist = curatedCatalogManager.getActivePlaylist()
        val savedCount = activePlaylist.tracks.size
        binding.settingsHub.btnTabImported.text = "Import Queue ($loadedCount)"
        binding.settingsHub.btnTabSaved.text = "✓ ${activePlaylist.name} ($savedCount)"

        val currentCount = curatorAdapter.itemCount
        binding.settingsHub.tvCuratorStatusCount.text = if (isShowingSavedCatalogTab) "$currentCount in Playlist" else "$currentCount Loaded"
        updateCuratorTabStyles()
    }

    private fun updateCuratorCatalogView() {
        val savedTracks = curatedCatalogManager.getCuratedTracks()
        curatorAdapter.setSavedIds(savedTracks.map { it.youtubeId }.toSet())
        if (isShowingSavedCatalogTab) {
            curatorAdapter.setItems(savedTracks)
        } else {
            curatorAdapter.setItems(importedPlaylistItems)
        }
        updateCuratorStatusCount()
    }

    private fun showPlaylistManagerDialog() {
        val playlists = curatedCatalogManager.getPlaylists()
        val activeId = curatedCatalogManager.getActivePlaylistId()
        val options = playlists.map { playlist ->
            val activePrefix = if (playlist.id == activeId) "▶️ [ACTIVE] " else "📁 "
            "$activePrefix${playlist.name} (${playlist.tracks.size} tracks)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("📁 Playlist Library")
            .setItems(options) { _, index ->
                val selected = playlists[index]
                curatedCatalogManager.setActivePlaylistId(selected.id)
                updateCuratorCatalogView()
                syncMasterCatalogWithRadioService()
                Toast.makeText(this, "Switched active playlist to '${selected.name}'", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("+ New Playlist") { _, _ ->
                showCreatePlaylistDialog()
            }
            .setNeutralButton("Manage Active") { _, _ ->
                showManagePlaylistOptionsDialog()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCreatePlaylistDialog() {
        val input = EditText(this).apply {
            hint = "Playlist Name"
            setPadding(32, 24, 32, 24)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord6))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord3))
        }
        AlertDialog.Builder(this)
            .setTitle("Create New Playlist")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val created = curatedCatalogManager.createPlaylist(name)
                    updateCuratorCatalogView()
                    syncMasterCatalogWithRadioService()
                    renderPlaylistManagerList()
                    Toast.makeText(this, "Created playlist '${created.name}'", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManagePlaylistOptionsDialog() {
        val active = curatedCatalogManager.getActivePlaylist()
        val options = arrayOf("✏️ Rename '${active.name}'", "🗑️ Delete '${active.name}'")
        AlertDialog.Builder(this)
            .setTitle("Manage '${active.name}'")
            .setItems(options) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        setText(active.name)
                        setPadding(32, 24, 32, 24)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Rename Playlist")
                        .setView(input)
                        .setPositiveButton("Save") { _, _ ->
                            val newName = input.text.toString().trim()
                            if (newName.isNotEmpty()) {
                                curatedCatalogManager.renamePlaylist(active.id, newName)
                                updateCuratorCatalogView()
                                renderPlaylistManagerList()
                                Toast.makeText(this, "Renamed playlist to '$newName'", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else if (which == 1) {
                    AlertDialog.Builder(this)
                        .setTitle("Delete Playlist?")
                        .setMessage("Are you sure you want to delete '${active.name}'?")
                        .setPositiveButton("Delete") { _, _ ->
                            if (curatedCatalogManager.deletePlaylist(active.id)) {
                                updateCuratorCatalogView()
                                syncMasterCatalogWithRadioService()
                                renderPlaylistManagerList()
                                Toast.makeText(this, "Deleted playlist.", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "Cannot delete the last remaining playlist.", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getRequiredNearbyPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return permissions.toTypedArray()
    }

    private fun hasNearbyPermissions(): Boolean {
        return getRequiredNearbyPermissions().all { perm ->
            ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkAndStartAirBeam() {
        if (hasNearbyPermissions()) {
            nearbyCrateSyncManager.startAirBeamSession()
        } else {
            nearbyPermissionLauncher.launch(getRequiredNearbyPermissions())
        }
    }

    private fun showCrateHubDialog() {
        val dialogBinding = DialogCrateHubBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        activeCrateHubDialog = dialog

        dialogBinding.btnCloseCrateHub.setOnClickListener {
            dialog.dismiss()
        }

        fun switchMode(toAirBeam: Boolean) {
            if (toAirBeam) {
                dialogBinding.layoutSectionAirBeam.visibility = View.VISIBLE
                dialogBinding.layoutSectionMessenger.visibility = View.GONE
                checkAndStartAirBeam()
            } else {
                dialogBinding.layoutSectionAirBeam.visibility = View.GONE
                dialogBinding.layoutSectionMessenger.visibility = View.VISIBLE
                nearbyCrateSyncManager.stopAll()
            }
        }

        dialogBinding.btnTabAirBeam.setOnClickListener { switchMode(true) }
        dialogBinding.btnTabMessenger.setOnClickListener { switchMode(false) }

        fun updateMessengerDetails(playlistIndex: Int) {
            val playlists = curatedCatalogManager.getPlaylists()
            if (playlistIndex in playlists.indices) {
                val p = playlists[playlistIndex]
                val sampleTracks = p.tracks.take(3).joinToString("\n") { "• ${it.artist} - ${it.title}" }
                val more = if (p.tracks.size > 3) "\n...and ${p.tracks.size - 3} more tracks" else ""
                dialogBinding.tvMessengerCrateDetails.text = "📦 Mixtape: \"${p.name}\" (${p.tracks.size} tracks)\n$sampleTracks$more"
            } else {
                dialogBinding.tvMessengerCrateDetails.text = "📦 Ready to export: Compressed .sncrate container"
            }
        }

        fun refreshSpinners() {
            val playlists = curatedCatalogManager.getPlaylists()
            val labels = playlists.map { "${it.name} (${it.tracks.size} tracks)" }
            val adapter = android.widget.ArrayAdapter(this, R.layout.item_nord_spinner, labels).apply {
                setDropDownViewResource(R.layout.item_nord_spinner_dropdown)
            }
            dialogBinding.spinnerAirBeamPlaylist.adapter = adapter
            dialogBinding.spinnerMessengerPlaylist.adapter = adapter

            val activeId = curatedCatalogManager.getActivePlaylistId()
            val activeIdx = playlists.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
            dialogBinding.spinnerAirBeamPlaylist.setSelection(activeIdx)
            dialogBinding.spinnerMessengerPlaylist.setSelection(activeIdx)
            updateMessengerDetails(activeIdx)
        }
        refreshSpinners()

        dialogBinding.spinnerMessengerPlaylist.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateMessengerDetails(position)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        dialogBinding.tvLocalDeviceBadge.text = "📻 Your Device: ${nearbyCrateSyncManager.localDeviceName}"

        fun renderDevices(devices: List<NearbyCrateSyncManager.DiscoveredDevice>) {
            dialogBinding.layoutDiscoveredDevices.removeAllViews()
            if (devices.isEmpty()) {
                val emptyTv = TextView(this).apply {
                    text = "No nearby devices found yet. Make sure the other device is in Crate Hub AirBeam mode."
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord3))
                    textSize = 11.5f
                    setPadding(8, 12, 8, 12)
                }
                dialogBinding.layoutDiscoveredDevices.addView(emptyTv)
                return
            }

            for (device in devices) {
                val itemBinding = ItemNearbyDeviceBinding.inflate(layoutInflater, dialogBinding.layoutDiscoveredDevices, false)
                itemBinding.tvDeviceName.text = device.deviceName
                itemBinding.tvDeviceStatus.text = "Nearby Station North Device • Tap to Connect"
                itemBinding.btnConnectDevice.setOnClickListener {
                    itemBinding.btnConnectDevice.isEnabled = false
                    itemBinding.btnConnectDevice.text = "CONNECTING..."
                    nearbyCrateSyncManager.connectToDevice(device)
                }
                setupTvFocusHighlight(itemBinding.cardDevice)
                setupTvFocusHighlight(itemBinding.btnConnectDevice)
                dialogBinding.layoutDiscoveredDevices.addView(itemBinding.root)
            }
        }

        dialogBinding.btnBeamPlaylist.setOnClickListener {
            val selectedIdx = dialogBinding.spinnerAirBeamPlaylist.selectedItemPosition
            val playlists = curatedCatalogManager.getPlaylists()
            if (selectedIdx in playlists.indices) {
                val playlistToBeam = playlists[selectedIdx]
                nearbyCrateSyncManager.sendPlaylist(playlistToBeam)
                Toast.makeText(this, "Beaming '${playlistToBeam.name}'...", Toast.LENGTH_SHORT).show()
            }
        }

        dialogBinding.btnShareViaMessenger.setOnClickListener {
            val selectedIdx = dialogBinding.spinnerMessengerPlaylist.selectedItemPosition
            val playlists = curatedCatalogManager.getPlaylists()
            if (selectedIdx in playlists.indices) {
                val playlistToShare = playlists[selectedIdx]
                try {
                    val file = CrateArchiveManager.packCrateToFile(this, playlistToShare)
                    // Copy mixtape description to clipboard as backup for WhatsApp/Messenger
                    val summaryText = "Station North Mixtape Crate: \"${playlistToShare.name}\" (${playlistToShare.tracks.size} tracks) — Open with SNfetchPLAYER!"
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("SNfetch Mixtape Crate", summaryText)
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this, "Mixtape info copied to clipboard! Opening share...", Toast.LENGTH_SHORT).show()

                    val shareIntent = CrateArchiveManager.createShareIntent(this, file, playlistToShare.name)
                    startActivity(shareIntent)
                } catch (e: Exception) {
                    AppLogger.e("MainActivity", "Failed to package crate for sharing", e)
                    Toast.makeText(this, "Error packaging crate: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        dialogBinding.btnImportCrateFile.setOnClickListener {
            importCrateFileLauncher.launch(arrayOf("*/*", "application/octet-stream", "application/zip"))
        }

        listOf(
            dialogBinding.btnCloseCrateHub,
            dialogBinding.btnTabAirBeam,
            dialogBinding.btnTabMessenger,
            dialogBinding.btnBeamPlaylist,
            dialogBinding.btnShareViaMessenger,
            dialogBinding.btnImportCrateFile,
            dialogBinding.spinnerAirBeamPlaylist,
            dialogBinding.spinnerMessengerPlaylist
        ).forEach { setupTvFocusHighlight(it) }

        val syncJob = lifecycleScope.launch {
            nearbyCrateSyncManager.syncState.collect { state ->
                if (!dialog.isShowing) return@collect
                when (state) {
                    is NearbyCrateSyncManager.SyncState.Idle -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "Idle"
                        dialogBinding.pbAirBeamScanning.visibility = View.GONE
                        dialogBinding.layoutConnectedSession.visibility = View.GONE
                    }
                    is NearbyCrateSyncManager.SyncState.Searching -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "📡 Scanning for nearby Station North players..."
                        dialogBinding.pbAirBeamScanning.isIndeterminate = true
                        dialogBinding.pbAirBeamScanning.visibility = View.VISIBLE
                        dialogBinding.layoutConnectedSession.visibility = View.GONE
                        renderDevices(emptyList())
                    }
                    is NearbyCrateSyncManager.SyncState.DiscoveredDevices -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "Found ${state.devices.size} nearby device(s)"
                        dialogBinding.pbAirBeamScanning.isIndeterminate = true
                        dialogBinding.pbAirBeamScanning.visibility = View.VISIBLE
                        renderDevices(state.devices)
                    }
                    is NearbyCrateSyncManager.SyncState.Connecting -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "Connecting to ${state.deviceName}..."
                        dialogBinding.pbAirBeamScanning.isIndeterminate = true
                        dialogBinding.pbAirBeamScanning.visibility = View.VISIBLE
                    }
                    is NearbyCrateSyncManager.SyncState.Connected -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "Connected to ${state.deviceName}!"
                        dialogBinding.pbAirBeamScanning.visibility = View.GONE
                        dialogBinding.layoutDiscoveredDevices.removeAllViews()
                        dialogBinding.layoutConnectedSession.visibility = View.VISIBLE
                        dialogBinding.tvConnectedTargetName.text = "Connected: ${state.deviceName}"
                    }
                    is NearbyCrateSyncManager.SyncState.Sending -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "🚀 Beaming playlist (${state.progressPercent}%)..."
                        dialogBinding.pbAirBeamScanning.isIndeterminate = false
                        dialogBinding.pbAirBeamScanning.progress = state.progressPercent
                        dialogBinding.pbAirBeamScanning.visibility = View.VISIBLE
                    }
                    is NearbyCrateSyncManager.SyncState.Receiving -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "📥 Receiving crate (${state.progressPercent}%)..."
                        dialogBinding.pbAirBeamScanning.isIndeterminate = false
                        dialogBinding.pbAirBeamScanning.progress = state.progressPercent
                        dialogBinding.pbAirBeamScanning.visibility = View.VISIBLE
                    }
                    is NearbyCrateSyncManager.SyncState.CrateReceived -> {
                        dialogBinding.pbAirBeamScanning.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.GONE
                        dialogBinding.cardAirBeamSuccess.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamSuccessTitle.text = "MIXTAPE RECEIVED & SAVED!"
                        dialogBinding.tvAirBeamSuccessDetail.text = "Received \"${state.manifest.playlistName}\" (${state.tracks.size} tracks) from ${state.senderDeviceName}! Added to your library."

                        var finalName = state.manifest.playlistName
                        val existingNames = curatedCatalogManager.getPlaylists().map { it.name }
                        if (existingNames.any { it.equals(finalName, ignoreCase = true) }) {
                            finalName = "$finalName (AirBeam)"
                        }
                        val imported = curatedCatalogManager.createPlaylist(finalName, state.tracks)
                        updateCuratorCatalogView()
                        syncMasterCatalogWithRadioService()
                        renderPlaylistManagerList()
                        refreshSpinners()
                        Toast.makeText(
                            this@MainActivity,
                            "Saved AirBeam Crate '${imported.name}' (${state.tracks.size} tracks)!",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is NearbyCrateSyncManager.SyncState.Success -> {
                        dialogBinding.pbAirBeamScanning.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.GONE
                        dialogBinding.cardAirBeamSuccess.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamSuccessTitle.text = "BEAM TRANSFER COMPLETED!"
                        dialogBinding.tvAirBeamSuccessDetail.text = state.message
                        Toast.makeText(this@MainActivity, state.message, Toast.LENGTH_LONG).show()
                    }
                    is NearbyCrateSyncManager.SyncState.Error -> {
                        dialogBinding.cardAirBeamSuccess.visibility = View.GONE
                        dialogBinding.tvAirBeamStatus.visibility = View.VISIBLE
                        dialogBinding.tvAirBeamStatus.text = "⚠️ ${state.errorMessage}"
                        dialogBinding.pbAirBeamScanning.visibility = View.GONE
                        Toast.makeText(this@MainActivity, "AirBeam Error: ${state.errorMessage}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            syncJob.cancel()
            nearbyCrateSyncManager.stopAll()
            activeCrateHubDialog = null
        }

        dialog.show()

        checkAndStartAirBeam()
    }

    private fun handleCrateImportFromUri(uri: Uri) {
        try {
            val result = CrateArchiveManager.unpackCrateFromUri(this, uri)
            if (result == null) {
                Toast.makeText(this, "Could not read or invalid .sncrate mixtape file.", Toast.LENGTH_LONG).show()
                return
            }
            val (manifest, tracks) = result
            if (tracks.isEmpty()) {
                Toast.makeText(this, "Mixtape '${manifest.playlistName}' contains no tracks.", Toast.LENGTH_SHORT).show()
                return
            }

            val previewTracks = tracks.take(5).mapIndexed { idx, t -> "${idx + 1}. ${t.artist} - ${t.title}" }.joinToString("\n")
            val remainingTracks = if (tracks.size > 5) "\n...and ${tracks.size - 5} more tracks" else ""

            AlertDialog.Builder(this)
                .setTitle("📦 Import Mixtape Crate")
                .setMessage("Mixtape: \"${manifest.playlistName}\"\nCurator: ${manifest.curatorName}\nTracks: ${tracks.size}\n\nTrack Preview:\n$previewTracks$remainingTracks\n\nDo you want to import this mixtape into your playlist collection?")
                .setPositiveButton("Import") { _, _ ->
                    var finalName = manifest.playlistName
                    val existingNames = curatedCatalogManager.getPlaylists().map { it.name }
                    if (existingNames.any { it.equals(finalName, ignoreCase = true) }) {
                        finalName = "$finalName (Imported)"
                    }
                    val newPlaylist = curatedCatalogManager.createPlaylist(finalName, tracks)
                    updateCuratorCatalogView()
                    syncMasterCatalogWithRadioService()
                    renderPlaylistManagerList()
                    Toast.makeText(
                        this,
                        "Successfully imported '${newPlaylist.name}' (${tracks.size} tracks)!",
                        Toast.LENGTH_LONG
                    ).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } catch (e: Exception) {
            AppLogger.e("MainActivity", "Failed to handle crate import from URI: $uri", e)
            Toast.makeText(this, "Error importing mixtape: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupBauchbindeDesign() {
        val density = resources.displayMetrics.density
        val nord8Color = ContextCompat.getColor(this, R.color.nord8)
        val glassBgColor = android.graphics.Color.parseColor("#E62E3440")

        binding.tvBauchbindeBadge.background = SlantedBackgroundDrawable(
            fillColor = nord8Color,
            slantWidthDp = 10f,
            density = density,
            slantSide = SlantSide.LEFT,
            slantInverted = true
        )

        binding.layoutBauchbindeContent.background = SlantedBackgroundDrawable(
            fillColor = glassBgColor,
            strokeColor = nord8Color,
            strokeWidthPx = 1.5f * density,
            slantWidthDp = 14f,
            density = density,
            slantSide = SlantSide.LEFT,
            slantInverted = true
        )
    }

    private fun setupKineticSplashScreen() {
        isSplashActive = true
        splashMinElapsed = false
        firstPlaybackReady = false
        net.sn.fetchplayer.util.BootStatusTracker.reset()
        binding.layoutSplashOverlay.visibility = View.VISIBLE

        lifecycleScope.launch {
            net.sn.fetchplayer.util.BootStatusTracker.status.collect { st ->
                if (!isSplashActive) return@collect
                binding.tvSplashBootStatus?.text = st.headline
                binding.tvSplashBootDetail?.text = st.detail
                val colorRes = if (st.isWarning) R.color.nord12 else R.color.nord8
                binding.tvSplashBootStatus?.setTextColor(
                    androidx.core.content.ContextCompat.getColor(this@MainActivity, colorRes)
                )
            }
        }

        mainHandler.postDelayed({
            splashMinElapsed = true
            checkSplashWarmupReady()
            if (firstPlaybackReady || isSettingsModeActive) {
                dismissSplashScreen("Warm-up ready")
            }
        }, 2200)

        val fallback = Runnable {
            net.sn.fetchplayer.util.BootStatusTracker.report(
                "ROYAL BOOT • PROCEEDING",
                "Taking the stage while the stream finishes buffering...",
                isWarning = true
            )
            dismissSplashScreen("Warm-up timeout")
        }
        splashFallbackRunnable = fallback
        mainHandler.postDelayed(fallback, 35_000)
    }

    private fun checkSplashWarmupReady() {
        val srv = radioService ?: return
        val playing = srv.player.isPlaying
        val hasVideoFrame = srv.currentMode == PlaybackMode.SN_RADIO ||
            (srv.player.videoSize.width > 0 && srv.player.videoSize.height > 0)
        if (playing && hasVideoFrame) {
            firstPlaybackReady = true
            net.sn.fetchplayer.util.BootStatusTracker.report(
                "ON AIR",
                "The curtain rises. Enjoy the broadcast."
            )
            if (isSplashActive && splashMinElapsed) {
                dismissSplashScreen("First stream playing")
            }
        }
    }

    private fun dismissSplashScreen(reason: String = "Completed") {
        if (!isSplashActive) return
        isSplashActive = false
        splashFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        splashFallbackRunnable = null
        val fadeOut = AnimationUtils.loadAnimation(this, R.anim.fade_out)
        binding.layoutSplashOverlay.startAnimation(fadeOut)
        binding.layoutSplashOverlay.visibility = View.GONE
        AppLogger.d("MainActivity", "Kinetic Splash Screen dismissed ($reason)")
        if (!isFullscreen && !isSettingsModeActive) {
            binding.fabPlayPause.post { binding.fabPlayPause.requestFocus() }
        }
    }

    private fun setupTerminalLogger() {
        AppLogger.d("MainActivity", "Terminal logger active")
    }

    private fun checkPermissions() {
        val permissionsNeeded = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissionsNeeded.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this,
                permissionsNeeded.toTypedArray(),
                101
            )
        }
    }

    private fun setupAudioSessionVisualizer() {
        if (!SettingsManager.isFftVisualizerEnabled(this)) {
            releaseAudioVisualizer()
            return
        }
        val srv = radioService ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AppLogger.d("MainActivity", "RECORD_AUDIO permission required for Real FFT Audio Visualizer")
            return
        }

        try {
            val audioSessionId = srv.player.audioSessionId
            if (audioSessionId != 0 && audioVisualizerFx == null) {
                audioVisualizerFx = Visualizer(audioSessionId).apply {
                    captureSize = Visualizer.getCaptureSizeRange()[1]
                    setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                        override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                            if (fft != null && srv.currentMode == PlaybackMode.SN_RADIO && SettingsManager.isFftVisualizerEnabled(this@MainActivity)) {
                                binding.audioVisualizer.updateFft(fft)
                            }
                        }
                    }, Visualizer.getMaxCaptureRate() / 2, false, true)
                    enabled = true
                }
                AppLogger.d("MainActivity", "Real Android FFT Visualizer attached (session $audioSessionId)")
            }
        } catch (e: Exception) {
            AppLogger.e("MainActivity", "Failed to initialize Real Android Visualizer API", e)
        }
    }

    private fun releaseAudioVisualizer() {
        try {
            audioVisualizerFx?.enabled = false
            audioVisualizerFx?.release()
            audioVisualizerFx = null
        } catch (_: Exception) {}
    }

    private fun applyVisualizerSettings() {
        val isFftEnabled = SettingsManager.isFftVisualizerEnabled(this)
        val isRadioActive = radioService?.currentMode == PlaybackMode.SN_RADIO && !isSettingsModeActive

        if (isFftEnabled && isRadioActive) {
            binding.audioVisualizer.visibility = View.VISIBLE
            binding.audioVisualizer.setAudioPlaying(radioService?.player?.isPlaying == true)
            setupAudioSessionVisualizer()
        } else {
            binding.audioVisualizer.visibility = View.GONE
            releaseAudioVisualizer()
        }

        val isQueenQuotesEnabled = SettingsManager.isQueenQuotesEnabled(this)
        if (!isRadioActive || !isQueenQuotesEnabled) {
            binding.cardRadioWikipediaPanel.visibility = View.GONE
        }
    }

    private fun setupTvFocusHighlight(view: View) {
        view.isFocusable = true
        view.isClickable = true
        view.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                v.animate().scaleX(1.03f).scaleY(1.03f).setDuration(150).start()
                if (v is com.google.android.material.card.MaterialCardView) {
                    v.strokeColor = ContextCompat.getColor(this, R.color.nord8)
                    v.strokeWidth = (3 * resources.displayMetrics.density).toInt()
                } else if (v is com.google.android.material.button.MaterialButton) {
                    v.strokeColor = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord8))
                    v.strokeWidth = (2 * resources.displayMetrics.density).toInt()
                }
            } else {
                v.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150).start()
                if (v is com.google.android.material.card.MaterialCardView) {
                    v.strokeColor = ContextCompat.getColor(this, R.color.nord2)
                    v.strokeWidth = (1 * resources.displayMetrics.density).toInt()
                } else if (v is com.google.android.material.button.MaterialButton) {
                    v.strokeWidth = 0
                }
            }
        }
    }

    private fun setupListeners() {
        // Prevent non-interactive video/card containers from stealing D-Pad focus into "nothing"
        binding.playerView.isFocusable = false
        binding.playerView.isFocusableInTouchMode = false
        binding.cardPlayerContainer.isFocusable = false
        binding.cardPlayerContainer.isFocusableInTouchMode = false

        // Apply visible focus borders & scale to all main-screen and fullscreen HUD controls
        listOf(
            binding.btnModeTv, binding.btnModeRadio, binding.btnModeSettings,
            binding.btnFullscreenToggle, binding.fabPrevious, binding.fabPlayPause,
            binding.fabNext, binding.fabRepeat,
            binding.btnExitFullscreen, binding.hudPrevious, binding.hudPlayPause,
            binding.hudNext, binding.hudRepeat
        ).forEach { setupTvFocusHighlight(it) }

        // Direct vertical D-Pad bridge between top mode bar and player bar (skipping video/track info)
        binding.btnModeTv.nextFocusDownId = R.id.fabPlayPause
        binding.btnModeRadio.nextFocusDownId = R.id.fabPlayPause
        listOf(
            binding.btnFullscreenToggle, binding.fabPrevious, binding.fabPlayPause,
            binding.fabNext, binding.fabRepeat
        ).forEach { it.nextFocusUpId = R.id.btnModeTv }

        // Clean horizontal D-Pad chain in fullscreen HUD
        binding.btnExitFullscreen.nextFocusRightId = R.id.hudPrevious
        binding.hudPrevious.nextFocusLeftId = R.id.btnExitFullscreen
        binding.hudPrevious.nextFocusRightId = R.id.hudPlayPause
        binding.hudPlayPause.nextFocusLeftId = R.id.hudPrevious
        binding.hudPlayPause.nextFocusRightId = R.id.hudNext
        binding.hudNext.nextFocusLeftId = R.id.hudPlayPause
        binding.hudNext.nextFocusRightId = R.id.hudRepeat
        binding.hudRepeat.nextFocusLeftId = R.id.hudNext

        binding.toggleModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnModeTv -> {
                        isSettingsModeActive = false
                        AppLogger.d("MainActivity", "Switched UI mode to SN-TV (16:9 HD)")
                        radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_TV, curatedCatalogManager)
                        updateUiMode(PlaybackMode.SN_TV)
                        binding.fabPlayPause.post {
                            if (!isFullscreen && !isSettingsModeActive) binding.fabPlayPause.requestFocus()
                        }
                    }
                    R.id.btnModeRadio -> {
                        isSettingsModeActive = false
                        AppLogger.d("MainActivity", "Switched UI mode to SN-RADIO")
                        radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_RADIO, curatedCatalogManager)
                        updateUiMode(PlaybackMode.SN_RADIO)
                        binding.fabPlayPause.post {
                            if (!isFullscreen && !isSettingsModeActive) binding.fabPlayPause.requestFocus()
                        }
                    }
                    R.id.btnModeSettings -> {
                        isSettingsModeActive = true
                        AppLogger.d("MainActivity", "Switched UI mode to SETTINGS HUB")
                        radioService?.stopAndClear()
                        updateUiMode(radioService?.currentMode ?: PlaybackMode.SN_TV)
                    }
                }
            }
        }

        // Curator Sub-Tab Switcher: [ Import-Arbeitsliste ] vs [ Gespeicherter Katalog ]
        binding.settingsHub.toggleCuratorTabGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnTabImported -> {
                        isShowingSavedCatalogTab = false
                        binding.settingsHub.layoutPlaylistInputRow.visibility = View.VISIBLE
                        curatorAdapter.isSavedCatalogView = false
                        curatorAdapter.setItems(importedPlaylistItems)
                        updateCuratorStatusCount()
                    }
                    R.id.btnTabSaved -> {
                        isShowingSavedCatalogTab = true
                        binding.settingsHub.layoutPlaylistInputRow.visibility = View.GONE
                        curatorAdapter.isSavedCatalogView = true
                        val savedTracks = curatedCatalogManager.getCuratedTracks()
                        curatorAdapter.setItems(savedTracks)
                        updateCuratorStatusCount()
                    }
                }
            }
        }

        binding.settingsHub.btnTabSaved.setOnClickListener {
            if (isShowingSavedCatalogTab) {
                showPlaylistManagerDialog()
            }
        }

        binding.fabPrevious.setOnClickListener { radioService?.playPreviousTrack() }
        binding.hudPrevious.setOnClickListener {
            radioService?.playPreviousTrack()
            showHudTemporarily()
        }
        binding.settingsHub.btnCuratorPrev.setOnClickListener { radioService?.playPreviousTrack() }

        binding.fabPlayPause.setOnClickListener { radioService?.togglePlayPause() }
        binding.hudPlayPause.setOnClickListener {
            radioService?.togglePlayPause()
            showHudTemporarily()
        }
        binding.settingsHub.btnCuratorPlayPause.setOnClickListener { radioService?.togglePlayPause() }

        binding.fabNext.setOnClickListener { radioService?.playNextTrack() }
        binding.hudNext.setOnClickListener {
            radioService?.playNextTrack()
            showHudTemporarily()
        }
        binding.settingsHub.btnCuratorNext.setOnClickListener { radioService?.playNextTrack() }

        binding.fabRepeat.setOnClickListener { radioService?.toggleRepeatOne() }
        binding.hudRepeat.setOnClickListener {
            radioService?.toggleRepeatOne()
            showHudTemporarily()
        }
        binding.settingsHub.btnCuratorRepeat.setOnClickListener { radioService?.toggleRepeatOne() }

        binding.btnFullscreenToggle.setOnClickListener { toggleFullscreen() }
        binding.settingsHub.btnCuratorFullscreen.setOnClickListener { toggleFullscreen() }
        binding.btnExitFullscreen.setOnClickListener { exitTrueFullscreen() }

        binding.playerView.setOnClickListener {
            if (isFullscreen) {
                showHudTemporarily()
            }
        }
        binding.settingsHub.curatorPlayerView.setOnClickListener {
            if (isFullscreen) {
                showHudTemporarily()
            }
        }
        binding.layoutRadioOverlay.setOnClickListener {
            if (isFullscreen) {
                showHudTemporarily()
            }
        }
        binding.audioVisualizer.setOnClickListener {
            if (isFullscreen) {
                showHudTemporarily()
            }
        }
        binding.cardRadioWikipediaPanel.setOnClickListener {
            if (isFullscreen) {
                showHudTemporarily()
            }
        }
        // Keep touch-tap working while preventing D-Pad focus from getting trapped in video/radio overlays
        listOf(
            binding.playerView,
            binding.settingsHub.curatorPlayerView,
            binding.layoutRadioOverlay,
            binding.audioVisualizer,
            binding.cardRadioWikipediaPanel
        ).forEach {
            it.isFocusable = false
            it.isFocusableInTouchMode = false
        }

        binding.audioVisualizer.setOnBassPulseListener(object : NordAudioVisualizerView.OnBassPulseListener {
            override fun onBassPulse(amplitude: Float) {
                if (!SettingsManager.isBassPulseEnabled(this@MainActivity)) {
                    binding.cardRadioArtistIconContainer.scaleX = 1.0f
                    binding.cardRadioArtistIconContainer.scaleY = 1.0f
                    return
                }
                val scale = 1.0f + (amplitude * 0.15f)
                binding.cardRadioArtistIconContainer.scaleX = scale
                binding.cardRadioArtistIconContainer.scaleY = scale
            }
        })

        setupButtonTouchEffects()

        // Curator Content Resolve & Add Button
        binding.settingsHub.btnLoadPlaylist.setOnClickListener {
            val input = binding.settingsHub.etPlaylistInput.text.toString().trim()
            if (input.isEmpty()) {
                Toast.makeText(this, "Please enter a YouTube link or ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            binding.settingsHub.progressLoadPlaylist.visibility = View.VISIBLE
            binding.settingsHub.btnLoadPlaylist.isEnabled = false

            lifecycleScope.launch(Dispatchers.IO) {
                AppLogger.d("MainActivity", "CURATOR -> Fetching YouTube content: $input")
                val tracks = YouTubePlaylistExtractor.fetchPlaylistTracks(input)
                withContext(Dispatchers.Main) {
                    binding.settingsHub.progressLoadPlaylist.visibility = View.GONE
                    binding.settingsHub.btnLoadPlaylist.isEnabled = true

                    if (tracks.isNotEmpty()) {
                        if (tracks.size == 1) {
                            val track = tracks.first()
                            val existingIndex = importedPlaylistItems.indexOfFirst { it.youtubeId == track.youtubeId }
                            if (existingIndex >= 0) {
                                importedPlaylistItems[existingIndex] = track
                            } else {
                                importedPlaylistItems.add(0, track)
                            }
                            binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabImported)
                            curatorAdapter.isSavedCatalogView = false
                            curatorAdapter.setItems(importedPlaylistItems)
                            updateCuratorStatusCount()
                            binding.settingsHub.etPlaylistInput.text?.clear()
                            Toast.makeText(this@MainActivity, "✓ Added '${track.title}' to queue! Tap 'Save' to add to playlist.", Toast.LENGTH_SHORT).show()
                            AppLogger.d("MainActivity", "CURATOR -> Successfully added single track '${track.title}' [${track.youtubeId}]")
                        } else {
                            importedPlaylistItems.clear()
                            importedPlaylistItems.addAll(tracks)

                            binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabImported)
                            curatorAdapter.isSavedCatalogView = false
                            curatorAdapter.setItems(importedPlaylistItems)
                            updateCuratorStatusCount()
                            binding.settingsHub.etPlaylistInput.text?.clear()
                            Toast.makeText(this@MainActivity, "${tracks.size} tracks loaded from playlist!", Toast.LENGTH_SHORT).show()
                            AppLogger.d("MainActivity", "CURATOR -> Successfully loaded ${tracks.size} tracks into Curator UI")
                        }
                    } else {
                        Toast.makeText(this@MainActivity, "Could not resolve video or playlist. Please check link.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        // Curator Export JSON Button
        binding.settingsHub.btnExportJson.setOnClickListener {
            showExportJsonDialog()
        }

        // Curator Import JSON File Button (SAF)
        binding.settingsHub.btnImportJsonFile.setOnClickListener {
            importJsonLauncher.launch(arrayOf("application/json", "*/*"))
        }

        // Curator Reset Catalog Button (Reset to Top 50 default)
        binding.settingsHub.btnResetCatalog.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Reset Catalog to Top 50?")
                .setMessage("Do you really want to reset the curated catalog to the default Top 50 R&B Hits?")
                .setPositiveButton("Reset") { _, _ ->
                    curatedCatalogManager.resetToDefaultCatalog()
                    updateCuratorCatalogView()
                    syncMasterCatalogWithRadioService()
                    renderPlaylistManagerList()
                    Toast.makeText(this, "Catalog reset to Top 50!", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Curator Clear List Button
        binding.settingsHub.btnClearCuratorList.setOnClickListener {
            if (isShowingSavedCatalogTab) {
                AlertDialog.Builder(this)
                    .setTitle("Clear Entire Catalog?")
                    .setMessage("Do you really want to delete all entries from the saved catalog?")
                    .setPositiveButton("Clear") { _, _ ->
                        curatedCatalogManager.replaceCatalog(emptyList())
                        updateCuratorCatalogView()
                        syncMasterCatalogWithRadioService()
                        renderPlaylistManagerList()
                        Toast.makeText(this, "Saved catalog cleared.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            } else {
                importedPlaylistItems.clear()
                curatorAdapter.setItems(emptyList())
                updateCuratorStatusCount()
                Toast.makeText(this, "Import queue cleared.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showExportJsonDialog() {
        val activePlaylist = curatedCatalogManager.getActivePlaylist()
        val jsonStr = curatedCatalogManager.getJsonContent()
        val filePath = curatedCatalogManager.getFilePath()
        val count = activePlaylist.tracks.size
        val safeName = activePlaylist.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifEmpty { "curated_catalog" }

        val message = "Saved JSON File ($count entries):\n$filePath\n\n$jsonStr"

        AlertDialog.Builder(this)
            .setTitle("Export '${activePlaylist.name}' (JSON)")
            .setMessage(message)
            .setPositiveButton("Save File (SAF)") { _, _ ->
                pendingExportPlaylistId = activePlaylist.id
                exportJsonLauncher.launch("$safeName.json")
            }
            .setNeutralButton("Copy to Clipboard") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("$safeName.json", jsonStr)
                clipboard.setPrimaryClip(clip)
                Toast.makeText(this, "JSON copied to clipboard!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showImportChoiceDialog(importedItems: List<RawPlaylistItem>) {
        val activePlaylist = curatedCatalogManager.getActivePlaylist()
        AlertDialog.Builder(this)
            .setTitle("Import JSON File")
            .setMessage("${importedItems.size} tracks found in file.\n\nTarget playlist: \"${activePlaylist.name}\"\n\nWould you like to append these tracks or replace the current playlist?")
            .setPositiveButton("Append") { _, _ ->
                curatedCatalogManager.appendCatalog(importedItems)
                isShowingSavedCatalogTab = true
                binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabSaved)
                binding.settingsHub.layoutPlaylistInputRow.visibility = View.GONE
                curatorAdapter.isSavedCatalogView = true
                updateCuratorCatalogView()
                syncMasterCatalogWithRadioService()
                renderPlaylistManagerList()
                Toast.makeText(this, "${importedItems.size} tracks appended!", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Replace") { _, _ ->
                curatedCatalogManager.replaceCatalog(importedItems)
                isShowingSavedCatalogTab = true
                binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabSaved)
                binding.settingsHub.layoutPlaylistInputRow.visibility = View.GONE
                curatorAdapter.isSavedCatalogView = true
                updateCuratorCatalogView()
                syncMasterCatalogWithRadioService()
                renderPlaylistManagerList()
                Toast.makeText(this, "Catalog replaced with ${importedItems.size} tracks!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupButtonTouchEffects() {
        val buttons = listOf(
            binding.btnFullscreenToggle,
            binding.fabPrevious,
            binding.fabPlayPause,
            binding.fabNext,
            binding.fabRepeat,
            binding.btnExitFullscreen,
            binding.hudPrevious,
            binding.hudPlayPause,
            binding.hudNext,
            binding.hudRepeat
        )

        for (btn in buttons) {
            btn.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate()
                            .scaleX(0.92f)
                            .scaleY(0.92f)
                            .setDuration(100)
                            .start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate()
                            .scaleX(1.0f)
                            .scaleY(1.0f)
                            .setDuration(150)
                            .setInterpolator(OvershootInterpolator(1.5f))
                            .start()
                    }
                }
                false
            }
        }
    }

    private fun toggleFullscreen() {
        if (isFullscreen) {
            exitTrueFullscreen()
        } else {
            enterTrueFullscreen()
        }
    }

    private fun updateTabConsoleVisibility() {
        if (isFullscreen) {
            binding.cardPlayerContainer.visibility = View.VISIBLE
            binding.cardArtistInfoContainer.visibility = View.GONE
            binding.cardSettingsContainer.visibility = View.GONE
            return
        }

        if (isSettingsModeActive) {
            binding.btnModeSettings.nextFocusDownId = View.NO_ID
            binding.cardPlayerContainer.visibility = View.GONE
            binding.cardTrackInfo.visibility = View.GONE
            binding.cardArtistInfoContainer.visibility = View.GONE
            binding.cardSettingsContainer.visibility = View.VISIBLE
            if (radioService?.player?.isPlaying == true) {
                radioService?.player?.pause()
            }
        } else {
            binding.btnModeSettings.nextFocusDownId = R.id.fabPlayPause
            binding.cardPlayerContainer.visibility = View.VISIBLE
            binding.cardTrackInfo.visibility = View.VISIBLE
            binding.cardSettingsContainer.visibility = View.GONE
            binding.cardArtistInfoContainer.visibility = View.VISIBLE
        }
    }

    private fun enterTrueFullscreen() {
        isFullscreen = true
        AppLogger.d("MainActivity", "Entered True Immersive Fullscreen Mode")

        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())

        binding.rootLayout.setBackgroundColor(ContextCompat.getColor(this, R.color.black))
        binding.rootLayout.setPadding(0, 0, 0, 0)
        binding.layoutHeader.visibility = View.GONE
        binding.toggleModeGroup.visibility = View.GONE
        binding.cardTrackInfo.visibility = View.GONE
        binding.layoutControls.visibility = View.GONE
        binding.cardSettingsContainer.visibility = View.GONE
        binding.cardArtistInfoContainer.visibility = View.GONE
        binding.cardPlayerStage?.visibility = View.GONE

        updateUiMode(radioService?.currentMode ?: PlaybackMode.SN_TV)

        // Remove card rounding and stroke in full screen for seamless 16:9 video edges
        binding.cardPlayerContainer.visibility = View.VISIBLE
        binding.cardPlayerContainer.radius = 0f
        binding.cardPlayerContainer.strokeWidth = 0

        val constraintSet = ConstraintSet()
        constraintSet.clone(binding.rootLayout)
        constraintSet.setDimensionRatio(R.id.cardPlayerContainer, "16:9")
        constraintSet.connect(R.id.cardPlayerContainer, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP, 0)
        constraintSet.connect(R.id.cardPlayerContainer, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM, 0)
        constraintSet.connect(R.id.cardPlayerContainer, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START, 0)
        constraintSet.connect(R.id.cardPlayerContainer, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END, 0)
        constraintSet.setHorizontalBias(R.id.cardPlayerContainer, 0.5f)
        constraintSet.setVerticalBias(R.id.cardPlayerContainer, 0.5f)
        constraintSet.applyTo(binding.rootLayout)

        showHudTemporarily()
    }

    private fun exitTrueFullscreen() {
        isFullscreen = false
        AppLogger.d("MainActivity", "Exited Fullscreen Mode")

        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        windowInsetsController.show(WindowInsetsCompat.Type.systemBars())

        // Restore card rounding, stroke, and root padding in normal view
        val density = resources.displayMetrics.density
        val paddingPx = (12 * density).toInt()
        binding.rootLayout.setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
        binding.cardPlayerContainer.radius = 12f * density
        binding.cardPlayerContainer.strokeWidth = (1.5f * density).toInt()

        binding.rootLayout.setBackgroundColor(ContextCompat.getColor(this, R.color.nord0))
        binding.layoutHeader.visibility = View.VISIBLE
        binding.toggleModeGroup.visibility = View.VISIBLE
        binding.cardTrackInfo.visibility = View.VISIBLE
        binding.cardPlayerStage?.visibility = View.VISIBLE
        binding.layoutControls.visibility = View.VISIBLE
        binding.layoutTouchHud.visibility = View.GONE

        val constraintSet = ConstraintSet()
        constraintSet.clone(this, R.layout.activity_main)
        constraintSet.applyTo(binding.rootLayout)

        updateUiMode(radioService?.currentMode ?: PlaybackMode.SN_TV)

        binding.layoutSplashOverlay.visibility = View.GONE
        binding.btnFullscreenToggle.setIconResource(R.drawable.ic_fullscreen)
        if (!isSettingsModeActive) {
            binding.fabPlayPause.post {
                if (!isFullscreen && !isSettingsModeActive) {
                    binding.fabPlayPause.requestFocus()
                }
            }
        }
    }

    private fun showHudTemporarily() {
        hudTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        isHudHiding = false
        binding.layoutTouchHud.animate().cancel()
        binding.layoutTouchHud.clearAnimation()
        binding.layoutTouchHud.alpha = 1f
        val wasHidden = binding.layoutTouchHud.visibility != View.VISIBLE
        binding.layoutTouchHud.visibility = View.VISIBLE
        if (wasHidden) {
            binding.hudPlayPause.post {
                if (isFullscreen && !isHudHiding && binding.layoutTouchHud.visibility == View.VISIBLE) {
                    binding.hudPlayPause.requestFocus()
                }
            }
        }

        val timeoutSec = SettingsManager.getOsdTimeoutSeconds(this)
        if (timeoutSec < 0) {
            // -1 means Always Visible (do not schedule hide)
            return
        }

        hudTimeoutRunnable = Runnable {
            isHudHiding = true
            binding.layoutTouchHud.animate()
                .alpha(0f)
                .setDuration(400)
                .withEndAction {
                    if (isHudHiding) {
                        binding.layoutTouchHud.visibility = View.GONE
                        binding.layoutTouchHud.alpha = 1f
                        if (binding.layoutTouchHud.hasFocus()) {
                            binding.rootLayout.clearFocus()
                        }
                        isHudHiding = false
                    }
                }
                .start()
        }
        val timeoutMs = if (timeoutSec > 0) timeoutSec * 1000L else 5000L
        mainHandler.postDelayed(hudTimeoutRunnable!!, timeoutMs)
    }

    private fun startAndBindService() {
        val intent = Intent(this, RadioService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun updateUiMode(mode: PlaybackMode) {
        updatePlayerBinding()
        updateTabConsoleVisibility()

        if (isSettingsModeActive && !isFullscreen) {
            binding.toggleModeGroup.check(R.id.btnModeSettings)
            binding.audioVisualizer.setAudioPlaying(false)
        } else if (mode == PlaybackMode.SN_TV || (isSettingsModeActive && isFullscreen)) {
            binding.playerView.visibility = View.VISIBLE
            binding.layoutRadioOverlay.visibility = View.GONE
            binding.imgTvWatermark.visibility = if (isSettingsModeActive) View.GONE else View.VISIBLE
            if (!isSettingsModeActive) {
                binding.toggleModeGroup.check(R.id.btnModeTv)
            }
            binding.audioVisualizer.setAudioPlaying(false)
        } else {
            // SN_RADIO Mode
            binding.playerView.visibility = View.GONE
            binding.layoutRadioOverlay.visibility = View.VISIBLE
            binding.imgTvWatermark.visibility = View.GONE
            binding.toggleModeGroup.check(R.id.btnModeRadio)
            binding.audioVisualizer.setAudioPlaying(radioService?.player?.isPlaying == true)
            setupAudioSessionVisualizer()

            if (isFullscreen) {
                binding.cardRadioWikipediaPanel.visibility = View.VISIBLE
                binding.layoutRadioHeader.visibility = View.GONE
            } else {
                binding.cardRadioWikipediaPanel.visibility = View.GONE
                binding.layoutRadioHeader.visibility = View.VISIBLE
            }
        }

        if (isFullscreen) {
            binding.layoutHeader.visibility = View.GONE
            binding.toggleModeGroup.visibility = View.GONE
            binding.cardTrackInfo.visibility = View.GONE
            binding.layoutControls.visibility = View.GONE
        }
    }

    private fun updatePlayerBinding() {
        val player = radioService?.player
        if (isFullscreen) {
            binding.settingsHub.curatorPlayerView.player = null
            binding.playerView.player = player
        } else if (isSettingsModeActive) {
            binding.playerView.player = null
            binding.settingsHub.curatorPlayerView.player = player
        } else {
            binding.settingsHub.curatorPlayerView.player = null
            binding.playerView.player = player
        }
    }

    private fun triggerLowerThirdsBauchbinde(track: Track) {
        bauchbindeRunnable?.let { mainHandler.removeCallbacks(it) }

        if (!SettingsManager.isSlantedBauchbindenEnabled(this) ||
            (track.isStationContent && !SettingsManager.isBauchbindeOnStationContentEnabled(this))
        ) {
            binding.cardLowerThirds.visibility = View.GONE
            return
        }

        if (track.isStationContent) {
            binding.tvBauchbindeBadge.text = "STATION ID // TV SIGNAL"
        } else {
            binding.tvBauchbindeBadge.text = "NOW PLAYING // STATION NORTH"
        }

        binding.tvBauchbindeTitle.text = track.title
        binding.tvBauchbindeArtist.text = track.artist

        binding.cardLowerThirds.visibility = View.VISIBLE
        val slideIn = AnimationUtils.loadAnimation(this, R.anim.slide_in_right)
        binding.cardLowerThirds.startAnimation(slideIn)

        bauchbindeRunnable = Runnable {
            val fadeOut = AnimationUtils.loadAnimation(this@MainActivity, R.anim.fade_out)
            binding.cardLowerThirds.startAnimation(fadeOut)
            binding.cardLowerThirds.visibility = View.GONE
        }
        mainHandler.postDelayed(bauchbindeRunnable!!, 5000)
    }

    private fun setupArtistHistoryRecyclerView() {
        artistHistoryAdapter = ArtistHistoryAdapter(
            context = this,
            items = net.sn.fetchplayer.data.ArtistHistoryRepository.getHistory().toMutableList(),
            onItemClick = { track ->
                if (track.youtubeId != null) {
                    AppLogger.d("MainActivity", "User clicked history item: '${track.title}' [${track.youtubeId}]")
                    radioService?.playCuratorTrack(RawPlaylistItem(track.youtubeId, track.title, track.artist))
                }
            }
        )
        binding.rvArtistHistory.layoutManager = LinearLayoutManager(this)
        binding.rvArtistHistory.adapter = artistHistoryAdapter
    }

    private fun showSettingsModule(moduleId: Int) {
        activeSettingsModuleId = moduleId
        val hub = binding.settingsHub
        hub.layoutSettingsDashboardGrid.visibility = if (moduleId == 0) View.VISIBLE else View.GONE
        hub.layoutBroadcastSettings.visibility = if (moduleId == 1) View.VISIBLE else View.GONE
        hub.layoutCuratorStudio.visibility = if (moduleId == 2) View.VISIBLE else View.GONE
        hub.layoutNordLogsStudio.visibility = if (moduleId == 3) View.VISIBLE else View.GONE
        hub.layoutTvDisplaySettings.visibility = if (moduleId == 4) View.VISIBLE else View.GONE
        hub.layoutAudioVisualizerSettings.visibility = if (moduleId == 5) View.VISIBLE else View.GONE
        hub.layoutChroniclesSettings.visibility = if (moduleId == 6) View.VISIBLE else View.GONE
        hub.layoutQueenTutorialSettings.visibility = if (moduleId == 7) View.VISIBLE else View.GONE
        hub.layoutSystemCacheUpdateSettings.visibility = if (moduleId == 8) View.VISIBLE else View.GONE

        if (moduleId != 6) {
            pauseChroniclesAudio()
            if (isChroniclesFullscreen) {
                isChroniclesFullscreen = false
                binding.layoutHeader.visibility = View.VISIBLE
                binding.toggleModeGroup.visibility = View.VISIBLE
                hub.btnChroniclesFullscreenInline.setIconResource(R.drawable.ic_fullscreen)
            }
        }

        // Dynamic border accent per module
        val accentColorRes = when (moduleId) {
            1 -> R.color.nord11 // Broadcast: #BF616A Aurora Red
            2 -> R.color.nord15 // Curator: #B48EAD Aurora Purple
            3 -> R.color.nord7  // Lexicon: #8FBCBB Soft Teal
            4 -> R.color.nord12 // TV Display: #D08770 Aurora Orange
            5 -> R.color.nord8  // Audio Visualizer: #88C0D0 Frost Cyan
            6 -> R.color.nord13 // Chronicles: #EBCB8B Aurora Yellow
            7 -> R.color.nord9  // Queen Tutorial: #81A1C1 Soft Blue
            8 -> R.color.nord14 // System & Cache: #A3BE8C Aurora Green
            else -> R.color.nord14 // Dashboard Grid: default Aurora Green
        }
        binding.cardSettingsContainer.strokeColor = ContextCompat.getColor(this, accentColorRes)

        if (moduleId == 1) {
            renderPlaylistManagerList()
        } else if (moduleId == 2) {
            updateCuratorCatalogView()
        } else if (moduleId == 3) {
            displayRandomLexiconArtist()
        }

        hub.root.post {
            when (moduleId) {
                0 -> hub.cardTileBroadcast.requestFocus()
                1 -> hub.btnBackFromBroadcast.requestFocus()
                2 -> hub.btnBackFromCurator.requestFocus()
                3 -> hub.btnBackFromLexicon.requestFocus()
                4 -> hub.btnBackFromTvDisplay.requestFocus()
                5 -> hub.btnBackFromAudioVisualizer.requestFocus()
                6 -> hub.btnBackFromChronicles.requestFocus()
                7 -> hub.btnBackFromQueenTutorial.requestFocus()
                8 -> hub.btnBackFromSystemCache.requestFocus()
            }
        }
    }

    private fun setupInlineChroniclesEngine() {
        val hub = binding.settingsHub
        chroniclesItems = net.sn.fetchplayer.data.ChroniclesRepository.loadChroniclesData(this)
        if (chroniclesItems.isEmpty()) return

        chroniclesCurrentTrackId = SettingsManager.getLastChronicleTrackId(this)

        val layoutManager = LinearLayoutManager(this)
        hub.rvChroniclesCardsInline.layoutManager = layoutManager

        chroniclesAdapter = ChroniclesAdapter(
            items = chroniclesItems,
            onPlayPauseClick = { item ->
                if (chroniclesCurrentTrackId == item.id && chroniclesMediaPlayer?.isPlaying == true) {
                    pauseChroniclesAudio()
                } else {
                    playChroniclesTrack(item.id)
                }
            },
            onSeek = { item, positionPercent ->
                if (chroniclesCurrentTrackId == item.id && chroniclesMediaPlayer != null) {
                    val targetMs = (positionPercent * (chroniclesMediaPlayer?.duration ?: 0)).toInt()
                    chroniclesMediaPlayer?.seekTo(targetMs)
                }
            }
        )
        hub.rvChroniclesCardsInline.adapter = chroniclesAdapter

        // Restore initial active state & scroll to saved position
        chroniclesAdapter?.setActiveState(chroniclesCurrentTrackId, false, 0f, 0L, 0L)
        hub.tvNowPlayingStatusInline.text = "🎧 AUDIO #$chroniclesCurrentTrackId Ready"
        val initialIndex = chroniclesItems.indexOfFirst { it.id == chroniclesCurrentTrackId }
        if (initialIndex != -1) {
            layoutManager.scrollToPositionWithOffset(initialIndex, 0)
        }

        hub.btnChroniclesFullscreenInline.setOnClickListener {
            isChroniclesFullscreen = !isChroniclesFullscreen
            if (isChroniclesFullscreen) {
                binding.layoutHeader.visibility = View.GONE
                binding.toggleModeGroup.visibility = View.GONE
                hub.btnChroniclesFullscreenInline.setIconResource(R.drawable.ic_fullscreen_exit)
            } else {
                binding.layoutHeader.visibility = View.VISIBLE
                binding.toggleModeGroup.visibility = View.VISIBLE
                hub.btnChroniclesFullscreenInline.setIconResource(R.drawable.ic_fullscreen)
            }
        }

        hub.btnTogglePlayAllInline.setOnClickListener {
            if (chroniclesMediaPlayer?.isPlaying == true) {
                pauseChroniclesAudio()
            } else {
                playChroniclesTrack(chroniclesCurrentTrackId)
            }
        }

        hub.btnPrevTrackInline.setOnClickListener {
            if (chroniclesCurrentTrackId > 1) {
                playChroniclesTrack(chroniclesCurrentTrackId - 1)
            }
        }

        hub.btnNextTrackInline.setOnClickListener {
            if (chroniclesCurrentTrackId < chroniclesItems.size) {
                playChroniclesTrack(chroniclesCurrentTrackId + 1)
            }
        }

        hub.btnAutoScrollToggleInline.setOnClickListener {
            chroniclesIsAutoScroll = !chroniclesIsAutoScroll
            val nord14 = ContextCompat.getColor(this, R.color.nord14)
            val nord3 = ContextCompat.getColor(this, R.color.nord3)
            hub.btnAutoScrollToggleInline.backgroundTintList = ColorStateList.valueOf(if (chroniclesIsAutoScroll) nord14 else nord3)
            hub.btnAutoScrollToggleInline.setStrokeColorResource(if (chroniclesIsAutoScroll) R.color.nord14 else R.color.nord3)
        }
    }

    private fun playChroniclesTrack(id: Int) {
        stopChroniclesAudio()
        chroniclesCurrentTrackId = id
        SettingsManager.setLastChronicleTrackId(this, id)

        val item = chroniclesItems.find { it.id == id } ?: return
        val audioPath = if (item.audio.startsWith("audio/")) item.audio else "audio/${item.audio}"
        val assetPath = "comic/$audioPath"

        val hub = binding.settingsHub
        try {
            val localAudioFile = java.io.File(filesDir, "remote_assets/comic/$audioPath")
            chroniclesMediaPlayer = android.media.MediaPlayer().apply {
                if (localAudioFile.exists() && localAudioFile.length() > 0) {
                    setDataSource(localAudioFile.absolutePath)
                } else {
                    val afd: android.content.res.AssetFileDescriptor = assets.openFd(assetPath)
                    setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    afd.close()
                }
                prepare()
                start()

                setOnCompletionListener {
                    if (id < chroniclesItems.size) {
                        playChroniclesTrack(id + 1)
                    } else {
                        hub.tvNowPlayingStatusInline.text = "✅ Vol. 01 Completed!"
                        hub.btnTogglePlayAllInline.setIconResource(R.drawable.ic_play)
                        chroniclesAdapter?.setActiveState(id, false, 1.0f, duration.toLong(), duration.toLong())
                    }
                }
            }

            hub.tvNowPlayingStatusInline.text = "🎧 AUDIO #$id Playing..."
            hub.btnTogglePlayAllInline.setIconResource(R.drawable.ic_pause)

            chroniclesHandler.post(chroniclesProgressRunnable)

            if (chroniclesIsAutoScroll) {
                val index = chroniclesItems.indexOfFirst { it.id == id }
                if (index != -1) {
                    val smoothScroller = object : androidx.recyclerview.widget.LinearSmoothScroller(this) {
                        override fun getVerticalSnapPreference(): Int = SNAP_TO_START
                    }
                    smoothScroller.targetPosition = index
                    hub.rvChroniclesCardsInline.layoutManager?.startSmoothScroll(smoothScroller)
                }
            }
        } catch (e: Exception) {
            AppLogger.e("MainActivity", "Error playing asset audio $assetPath: ${e.message}", e)
            hub.tvNowPlayingStatusInline.text = "🔴 Audio Error (#$id)"
        }
    }

    private fun pauseChroniclesAudio() {
        chroniclesHandler.removeCallbacks(chroniclesProgressRunnable)
        chroniclesMediaPlayer?.let { player ->
            if (player.isPlaying) {
                player.pause()
                val currentMs = player.currentPosition.toLong()
                val totalMs = player.duration.toLong()
                val progressPercent = currentMs.toFloat() / totalMs.toFloat()
                chroniclesAdapter?.setActiveState(chroniclesCurrentTrackId, false, progressPercent, currentMs, totalMs)
            }
        }
        val hub = binding.settingsHub
        hub.tvNowPlayingStatusInline.text = "⏸ AUDIO #$chroniclesCurrentTrackId Paused"
        hub.btnTogglePlayAllInline.setIconResource(R.drawable.ic_play)
    }

    private fun stopChroniclesAudio() {
        chroniclesHandler.removeCallbacks(chroniclesProgressRunnable)
        try {
            chroniclesMediaPlayer?.stop()
            chroniclesMediaPlayer?.release()
        } catch (e: Exception) {
            AppLogger.w("MainActivity", "Error stopping Chronicles MediaPlayer: ${e.message}")
        }
        chroniclesMediaPlayer = null
    }

    private fun setupSettingsHub() {
        setupLexiconStudio()

        val hub = binding.settingsHub

        // Open current active module (defaults to Dashboard Grid 0)
        showSettingsModule(activeSettingsModuleId)

        // 1. Dashboard 8-Tile Click Listeners
        hub.cardTileBroadcast.setOnClickListener { showSettingsModule(1) }
        hub.cardTileCurator.setOnClickListener { showSettingsModule(2) }
        hub.cardTileLexicon.setOnClickListener { showSettingsModule(3) }
        hub.cardTileTvDisplay.setOnClickListener { showSettingsModule(4) }
        hub.cardTileAudioVisualizer.setOnClickListener { showSettingsModule(5) }
        hub.cardTileChronicles.setOnClickListener { showSettingsModule(6) }
        hub.cardTileQueenTutorial.setOnClickListener { showSettingsModule(7) }
        hub.cardTileSystemCache.setOnClickListener { showSettingsModule(8) }

        // 2. Standardized Back Buttons (Return to Dashboard 8-Tile Grid)
        hub.btnBackFromBroadcast.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromCurator.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromLexicon.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromTvDisplay.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromAudioVisualizer.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromChronicles.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromQueenTutorial.setOnClickListener { showSettingsModule(0) }
        hub.btnBackFromSystemCache.setOnClickListener { showSettingsModule(0) }

        // 3. Module 1: Playlist Manager & Module 2 Curator Dropdown
        hub.btnOpenCrateHub.setOnClickListener {
            showCrateHubDialog()
        }

        hub.btnCreateNewPlaylist.setOnClickListener {
            showCreatePlaylistDialog()
        }

        hub.spinnerTvPlaylist.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val playlists = curatedCatalogManager.getPlaylists()
                if (position in playlists.indices) {
                    val selected = playlists[position]
                    SettingsManager.setTvPlaylistId(this@MainActivity, selected.id)
                    if (!isSettingsModeActive && radioService?.currentMode == PlaybackMode.SN_TV) {
                        radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_TV, curatedCatalogManager)
                    }
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        hub.spinnerRadioPlaylist.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val playlists = curatedCatalogManager.getPlaylists()
                if (position in playlists.indices) {
                    val selected = playlists[position]
                    SettingsManager.setRadioPlaylistId(this@MainActivity, selected.id)
                    if (!isSettingsModeActive && radioService?.currentMode == PlaybackMode.SN_RADIO) {
                        radioService?.loadModePlaylistAndPlay(PlaybackMode.SN_RADIO, curatedCatalogManager)
                    }
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        hub.spinnerCuratorPlaylistSelect.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val playlists = curatedCatalogManager.getPlaylists()
                if (position in playlists.indices) {
                    val selected = playlists[position]
                    if (selected.id != curatedCatalogManager.getActivePlaylistId()) {
                        curatedCatalogManager.setActivePlaylistId(selected.id)
                        updateCuratorCatalogView()
                    }
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        renderPlaylistManagerList()

        // 4. Module 4: TV & Display Settings
        val currentQuality = SettingsManager.getVideoQuality(this)
        val initialQualityBtn = when (currentQuality) {
            "360p", "360" -> R.id.btnQuality360
            "480p", "480" -> R.id.btnQuality480
            "720p", "720" -> R.id.btnQuality720
            "1080p", "1080" -> R.id.btnQuality1080
            "4k", "2160" -> R.id.btnQuality4K
            else -> R.id.btnQualityAuto
        }
        hub.toggleQualityGroup.check(initialQualityBtn)

        hub.toggleQualityGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val selectedQuality = when (checkedId) {
                    R.id.btnQuality360 -> "360p"
                    R.id.btnQuality480 -> "480p"
                    R.id.btnQuality720 -> "720p"
                    R.id.btnQuality1080 -> "1080p"
                    R.id.btnQuality4K -> "4k"
                    else -> "auto"
                }
                SettingsManager.setVideoQuality(this, selectedQuality)
                Toast.makeText(this, "📺 Stream resolution set to $selectedQuality", Toast.LENGTH_SHORT).show()
            }
        }

        val bauchbindenEnabled = SettingsManager.isSlantedBauchbindenEnabled(this)
        hub.switchSlantedBauchbinden.isChecked = bauchbindenEnabled
        hub.switchSlantedBauchbinden.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setSlantedBauchbindenEnabled(this, isChecked)
            if (!isChecked) {
                bauchbindeRunnable?.let { mainHandler.removeCallbacks(it) }
                binding.cardLowerThirds.visibility = View.GONE
            }
            Toast.makeText(this, if (isChecked) "Lower-Thirds Enabled" else "Lower-Thirds Disabled", Toast.LENGTH_SHORT).show()
        }

        hub.switchBauchbindeOnStationContent.isChecked = SettingsManager.isBauchbindeOnStationContentEnabled(this)
        hub.switchBauchbindeOnStationContent.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setBauchbindeOnStationContentEnabled(this, isChecked)
            if (!isChecked && radioService?.currentTrack?.isStationContent == true) {
                bauchbindeRunnable?.let { mainHandler.removeCallbacks(it) }
                binding.cardLowerThirds.visibility = View.GONE
            }
            Toast.makeText(
                this,
                if (isChecked) "Lower-Thirds on Bumpers/IDs Enabled" else "Lower-Thirds on Bumpers/IDs Disabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        val castBtnEnabled = SettingsManager.isCastButtonEnabled(this)
        hub.switchCastButton?.let { sw ->
            sw.isChecked = castBtnEnabled
            sw.text = if (castBtnEnabled) "ON" else "OFF"
            sw.setOnCheckedChangeListener { _, isChecked ->
                SettingsManager.setCastButtonEnabled(this, isChecked)
                sw.text = if (isChecked) "ON" else "OFF"
                findViewById<View>(R.id.btnCastRoute)?.visibility = if (isChecked) View.VISIBLE else View.GONE
                Toast.makeText(
                    this,
                    if (isChecked) "Google Cast Button Enabled" else "Google Cast Button Hidden",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val currentTimeout = SettingsManager.getOsdTimeoutSeconds(this)
        val initialTimeoutBtn = when (currentTimeout) {
            3 -> R.id.btnOsd3s
            10 -> R.id.btnOsd10s
            -1 -> R.id.btnOsdAlways
            else -> R.id.btnOsd5s
        }
        hub.toggleOsdTimeoutGroup.check(initialTimeoutBtn)
        hub.toggleOsdTimeoutGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val timeoutSec = when (checkedId) {
                    R.id.btnOsd3s -> 3
                    R.id.btnOsd10s -> 10
                    R.id.btnOsdAlways -> -1
                    else -> 5
                }
                SettingsManager.setOsdTimeoutSeconds(this, timeoutSec)
            }
        }

        // 5. Module 5: Audio & Visualizer Settings
        hub.switchFftVisualizer.isChecked = SettingsManager.isFftVisualizerEnabled(this)
        hub.switchFftVisualizer.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setFftVisualizerEnabled(this, isChecked)
            applyVisualizerSettings()
        }

        hub.switchBassPulse.isChecked = SettingsManager.isBassPulseEnabled(this)
        hub.switchBassPulse.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setBassPulseEnabled(this, isChecked)
            if (!isChecked) {
                binding.cardRadioArtistIconContainer.scaleX = 1.0f
                binding.cardRadioArtistIconContainer.scaleY = 1.0f
            }
        }

        hub.switchQueenQuotes.isChecked = SettingsManager.isQueenQuotesEnabled(this)
        hub.switchQueenQuotes.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setQueenQuotesEnabled(this, isChecked)
            applyVisualizerSettings()
        }

        refreshPackSpinners()

        hub.switchStreamDebugOverlay.isChecked = SettingsManager.isStreamDebugOverlayEnabled(this)
        hub.switchStreamDebugOverlay.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setStreamDebugOverlayEnabled(this, isChecked)
            updateStreamDebugOverlay()
        }

        // Apply Focus Highlights for TV remote navigation
        val allFocusableElements = listOf(
            hub.cardTileBroadcast, hub.cardTileCurator, hub.cardTileLexicon, hub.cardTileTvDisplay,
            hub.cardTileAudioVisualizer, hub.cardTileChronicles, hub.cardTileQueenTutorial, hub.cardTileSystemCache,
            hub.btnBackFromBroadcast, hub.btnBackFromCurator, hub.btnBackFromLexicon, hub.btnBackFromTvDisplay,
            hub.btnBackFromAudioVisualizer, hub.btnBackFromChronicles, hub.btnBackFromQueenTutorial, hub.btnBackFromSystemCache,
            hub.btnOpenCrateHub, hub.btnCreateNewPlaylist, hub.spinnerTvPlaylist, hub.spinnerRadioPlaylist, hub.spinnerCuratorPlaylistSelect,
            hub.btnQualityAuto, hub.btnQuality360, hub.btnQuality480, hub.btnQuality720, hub.btnQuality1080, hub.btnQuality4K,
            hub.btnOsd3s, hub.btnOsd5s, hub.btnOsd10s, hub.btnOsdAlways,
            hub.spinnerJinglePack,
            hub.switchFftVisualizer, hub.switchBassPulse, hub.switchQueenQuotes, hub.switchStreamDebugOverlay,
            hub.switchSlantedBauchbinden, hub.switchBauchbindeOnStationContent, hub.btnTabImported, hub.btnTabSaved, hub.btnLoadPlaylist,
            hub.btnChroniclesFullscreenInline, hub.btnPrevTrackInline, hub.btnTogglePlayAllInline, hub.btnNextTrackInline, hub.btnAutoScrollToggleInline, hub.btnOpenQueenTutorial,
            hub.cbInnerTube, hub.cbStationNorth, hub.cbYtdlpApi, hub.cbInvidious, hub.cbCobalt, hub.cbPiped,
            hub.btnTestInnerTube, hub.btnTestStationNorth, hub.btnTestYtdlpApi, hub.btnTestInvidious, hub.btnTestCobalt, hub.btnTestPiped, hub.btnHelpYtdlpApi,
            hub.btnSyncAssetsNow
        )
        allFocusableElements.forEach { setupTvFocusHighlight(it) }
        hub.switchCastButton?.let { setupTvFocusHighlight(it) }

        // Ensure D-Pad Up from top controls in each Settings sub-panel always hits its Back button
        listOf(hub.spinnerTvPlaylist, hub.spinnerRadioPlaylist).forEach { it.nextFocusUpId = R.id.btnBackFromBroadcast }
        hub.spinnerCuratorPlaylistSelect.nextFocusUpId = R.id.btnBackFromCurator
        listOf(hub.etLexiconSearch, hub.btnRandomArtist).forEach { it.nextFocusUpId = R.id.btnBackFromLexicon }
        listOf(
            hub.btnQualityAuto, hub.btnQuality360, hub.btnQuality480,
            hub.btnQuality720, hub.btnQuality1080, hub.btnQuality4K
        ).forEach { it.nextFocusUpId = R.id.btnBackFromTvDisplay }
        listOf(hub.spinnerJinglePack, hub.switchFftVisualizer).forEach { it.nextFocusUpId = R.id.btnBackFromAudioVisualizer }
        hub.btnChroniclesFullscreenInline.nextFocusUpId = R.id.btnBackFromChronicles
        listOf(hub.cbInnerTube, hub.btnTestInnerTube).forEach { it.nextFocusUpId = R.id.btnBackFromSystemCache }
        listOf(
            hub.btnBackFromBroadcast, hub.btnBackFromCurator, hub.btnBackFromLexicon, hub.btnBackFromTvDisplay,
            hub.btnBackFromAudioVisualizer, hub.btnBackFromChronicles, hub.btnBackFromQueenTutorial, hub.btnBackFromSystemCache
        ).forEach { it.nextFocusUpId = R.id.btnModeSettings }

        // 6. Module 6: Chronicles E-Book (Inline Native Reader)
        setupInlineChroniclesEngine()

        // 7. Module 7: Queen Tutorial (Personal Guided Walkthrough in Sub-Boxes)
        fun showTutorialChapter(index: Int) {
            val sections: List<Pair<String, String>> = when (index) {
                1 -> listOf(
                    "👑 CHAPTER 1: PLAYLIST MANAGER, SHARING & CURATOR STUDIO" to "\"Come sit with me, darling. Let me take you by the hand through our two music command rooms: Playlist Manager (where you route channels and share crates) and Curator Studio (where you build and polish every track).\"",
                    "📺 PLAYLIST MANAGER: ASSIGNING CHANNELS & CREATING LISTS" to "Open 'Playlist Manager' (the first red tile in ON AIR). Right at the top you'll see two dropdowns: one assigns which playlist feeds SN-TV (your video channel), and the other feeds SN-RADIO (your audio channel)—they can run completely different vibes at the same time. Below that, tap '➕ New' to create a fresh playlist from scratch, or use 'Manage All Playlists' to switch, rename, or delete any list.",
                    "📦 HOW SHARING WORKS: TURN ON 'SYNC CRATE' IN PLAYLIST MANAGER" to "Want to send a playlist straight to your other phone or tablet? Here is the exact step: open 'Playlist Manager' and tap '📦 Sync Crate'—that is where you turn the sharing engine on! Keep both devices nearby with Wi-Fi/Bluetooth active, let Nearby Connections pair them, and beam your curated playlists straight across the room. No accounts, no cloud uploads, just device-to-device crate swapping.",
                    "🎛️ CURATOR STUDIO: LOADING YOUTUBE & JSON IMPORT/EXPORT" to "Now step into 'Curator Studio' (the purple tile). Pick which playlist you want to work on, paste any YouTube Playlist or single Video URL into the input bar, and tap 'Load'. You can switch between the live 'Active Queue' and your permanent 'Saved Catalog', tap 'JSON Import' to load a playlist file from storage, or tap 'JSON Export' to save your work as a shareable .json file.",
                    "✏️ CURATOR STUDIO: EDITING, REORDERING & RESET TOP 50" to "See messy YouTube titles like '(Official Video)'? Tap the '✏️' pencil on any track to edit the artist or title—that immediately cleans up your Lower-Thirds and Wikipedia lookups too. Drag tracks to reorder them, tap '🗑️' to remove anything you don't like, or hit 'Reset Top 50' anytime to restore Her Majesty's signature rotation."
                )
                2 -> listOf(
                    "📺 CHAPTER 2: TV & DISPLAY + AUDIO & FFT" to "\"Now let's tune how your station looks and sounds. Everything in 'TV & Display' and 'Audio & FFT' is built to turn raw streams into a real broadcast.\"",
                    "🎞️ TV & DISPLAY: RESOLUTION, DEBUG OVERLAY & GOOGLE CAST" to "Inside 'TV & Display' (orange tile), start at the top card: pick your preferred Stream Resolution (Auto up to 4K). If you're curious which extractor tier is running or what resolution is actually arriving, flip on 'Stream Debug Overlay'. And if you want to throw audio to a Nest speaker or video to your TV, switch on 'Google Cast (Beta)'—a Cast button appears in your top bar, streaming via your phone's local relay (YouTube video in compatible 360p MP4; Station IDs in crisp 720p HD) with a 'CAST NOW' radar stage.",
                    "🎬 TV & DISPLAY: BUMPER PACKS & THE 2:1 ROTATION ENGINE" to "Every 2 music tracks, our 2:1 engine automatically plays 1 Station ID, Bumper, or Outro—19 compact Outros are built into the app, and the rest sync over-the-air. In the middle card of 'TV & Display', tick which packs ('tv_outros', 'tv_remastered', 'tv_bumper', 'tv_ids') should enter your TV rotation.",
                    "🏷️ TV & DISPLAY: LOWER-THIRDS (BAUCHBINDEN) & TIMEOUT" to "In the third card, control your slanted Lower-Thirds OSD banners: toggle them on or off, choose whether Bumpers & IDs show a banner (kept OFF by default so your station IDs look pure), and set the Auto-Hide Timeout to 3s, 5s, 10s, or Always On.",
                    "📻 AUDIO & FFT: JINGLES, SPECTRUM, BASS PULSE & QUOTES" to "Switch to 'Audio & FFT' (cyan tile) for SN-RADIO. Pick your active Radio Jingle Pack at the top, then customize the three radio effects: the 60 FPS Real FFT Spectrum Visualizer, Dynamic Bass Pulse (which reacts to low-end beats), and my royal Queen Quotes across the radio screen—while your lockscreen widget keeps Next/Previous controls ready."
                )
                3 -> listOf(
                    "📖 CHAPTER 3: SN-LEXICON & THE CHRONICLES" to "\"Short, sweet, and full of culture—here is where your station keeps its encyclopedia and its story.\"",
                    "🔍 SN-LEXICON: 4,438+ ARTISTS AT YOUR FINGERTIPS" to "Open 'SN-Lexicon' (teal tile) to search over 4,438 Urban, R&B, and Hip-Hop artists by name, album, or song. Tap '🎲 Random' whenever you want fate to pick an artist, and tap any album or track inside a discography to search and play it on YouTube in one tap.",
                    "📜 THE CHRONICLES & LIVE WIKIPEDIA FEED" to "Open 'Chronicles' (gold tile) for our built-in illustrated e-book reader covering Station North's chapters—synced automatically with your remote assets. Meanwhile, during playback, our Wikipedia feed quietly pulls artist portraits and bios right beside your player."
                )
                4 -> listOf(
                    "⚡ CHAPTER 4: SYSTEM & CACHE EXPLAINED" to "\"Let's open the hood on 'System & Cache' (green tile) so you know exactly what every switch and button does.\"",
                    "🚀 APP VERSION & UPDATES" to "At the top you'll see your installed build version. Tap 'Check for App Updates' to check GitHub Releases for a newer signed APK and download it straight to your device.",
                    "📡 REMOTE ASSET CLOUD SYNC (GITHUB + GITLAB FALLBACK)" to "Tap 'Sync Now' to verify every Jingle, TV Bumper Pack, Chronicle, and preset playlist against catalog_manifest.json using SHA-256 hashes. If GitHub ever fails to respond, the app automatically switches to our GitLab backup mirror so your assets still arrive.",
                    "💾 OFFLINE MEDIA & BIO CACHE" to "Turn this ON if you want Wikipedia artist bios and portraits saved locally for instant offline loading on phones or large tablets. Keep it OFF on Android TV sticks or small budget tablets with tight storage!",
                    "🌐 EXTRACTION PIPELINES & SN-LOGS TERMINAL" to "Under 'Extraction Pipelines & Sources', you control which stream resolvers are active (InnerTube, Station North Cloud, yt-dlp API, Invidious, Cobalt, Piped) and can test each source's latency individually. Need to see what's happening live? Open 'SN-Logs' right below to read the terminal, copy logs, or save a .txt file."
                )
                else -> emptyList()
            }

            val container = hub.layoutTutorialCardsContainer ?: return
            container.removeAllViews()
            val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }
            sections.forEachIndexed { idx, (title, body) ->
                val card = com.google.android.material.card.MaterialCardView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) topMargin = dp(8) }
                    setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.nord0))
                    radius = dp(8).toFloat()
                    cardElevation = 0f
                    strokeWidth = 0
                }
                val ll = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                }
                val tvTitle = TextView(this).apply {
                    text = title
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord9))
                    textSize = 12f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                val tvBody = TextView(this).apply {
                    text = body
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord4))
                    textSize = 11f
                    setLineSpacing(dp(2).toFloat(), 1f)
                    if (idx == 0) setTypeface(null, android.graphics.Typeface.ITALIC)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                ll.addView(tvTitle)
                ll.addView(tvBody)
                card.addView(ll)
                container.addView(card)
            }
        }

        hub.toggleTutorialTabGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btnTutorialCh1 -> showTutorialChapter(1)
                    R.id.btnTutorialCh2 -> showTutorialChapter(2)
                    R.id.btnTutorialCh3 -> showTutorialChapter(3)
                    R.id.btnTutorialCh4 -> showTutorialChapter(4)
                }
            }
        }
        showTutorialChapter(1)
        hub.btnOpenQueenTutorial.setOnClickListener {
            QueenTutorialDialog(this).show()
        }

        // 8. Module 8: System Diagnostics, Cache & Updates
        hub.btnShowNordLogs.setOnClickListener {
            if (hub.layoutNordLogsInline.visibility == View.VISIBLE) {
                hub.layoutNordLogsInline.visibility = View.GONE
                hub.btnShowNordLogs.text = "💻 Toggle Logs"
            } else {
                hub.layoutNordLogsInline.visibility = View.VISIBLE
                hub.btnShowNordLogs.text = "💻 Hide Logs"
                hub.tvNordLogsTerminal.text = AppLogger.getLogHistory().ifEmpty { "System Initialized. Awaiting YouTube stream pipeline..." }
            }
        }

        hub.btnCopyNordLogs.setOnClickListener {
            val logs = AppLogger.getLogHistory()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("SN Terminal Logs", logs)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Logs copied to clipboard!", Toast.LENGTH_SHORT).show()
        }

        hub.btnSaveNordLogsTxt.setOnClickListener {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            exportLogsTxtLauncher.launch("sn_terminal_logs_$timestamp.txt")
        }

        hub.btnSyncAssetsNow.setOnClickListener {
            net.sn.fetchplayer.manager.RemoteAssetSyncManager.startRemoteAssetSync(this) { progress ->
                updateAssetSyncUi(progress)
            }
        }

        val cacheEnabled = CacheManager.isCacheEnabled(this)
        hub.switchEnableCache.isChecked = cacheEnabled
        updateCacheSizeUi()

        hub.switchEnableCache.setOnCheckedChangeListener { _, isChecked ->
            CacheManager.setCacheEnabled(this, isChecked)
            updateCacheSizeUi()
            val msg = if (isChecked) "Offline Media & Bio Cache Enabled" else "Offline Cache Disabled"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        hub.btnClearCacheNow.setOnClickListener {
            CacheManager.clearAllCache(this)
            updateCacheSizeUi()
            Toast.makeText(this, "Offline Cache Cleared!", Toast.LENGTH_SHORT).show()
        }

        hub.btnCheckAppUpdate.setOnClickListener {
            checkAppUpdate(isManualCheck = true)
        }

        // Multi-Choice Extractor Sources Binding
        hub.cbInnerTube.isChecked = SettingsManager.isInnerTubeEnabled(this)
        hub.cbInnerTube.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setInnerTubeEnabled(this, isChecked)
        }

        hub.cbStationNorth.isChecked = SettingsManager.isStationNorthEnabled(this)
        hub.cbStationNorth.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setStationNorthEnabled(this, isChecked)
        }

        hub.cbYtdlpApi.isChecked = SettingsManager.isYtdlpApiEnabled(this)
        hub.cbYtdlpApi.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setYtdlpApiEnabled(this, isChecked)
        }
        hub.etYtdlpApiUrl.setText(SettingsManager.getYtdlpApiUrl(this))

        hub.cbInvidious.isChecked = SettingsManager.isInvidiousEnabled(this)
        hub.cbInvidious.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setInvidiousEnabled(this, isChecked)
        }
        hub.etInvidiousUrl.setText(SettingsManager.getInvidiousUrl(this))

        hub.cbCobalt.isChecked = SettingsManager.isCobaltEnabled(this)
        hub.cbCobalt.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setCobaltEnabled(this, isChecked)
        }
        hub.etCobaltUrl.setText(SettingsManager.getCobaltUrl(this))

        hub.cbPiped.isChecked = SettingsManager.isPipedEnabled(this)
        hub.cbPiped.setOnCheckedChangeListener { _, isChecked ->
            SettingsManager.setPipedEnabled(this, isChecked)
        }
        hub.etPipedUrl.setText(SettingsManager.getPipedUrl(this))

        fun saveExtractorUrls() {
            SettingsManager.setYtdlpApiUrl(this, hub.etYtdlpApiUrl.text.toString())
            SettingsManager.setInvidiousUrl(this, hub.etInvidiousUrl.text.toString())
            SettingsManager.setCobaltUrl(this, hub.etCobaltUrl.text.toString())
            SettingsManager.setPipedUrl(this, hub.etPipedUrl.text.toString())
        }

        fun runSourceTest(sourceType: String, customUrl: String, button: com.google.android.material.button.MaterialButton) {
            saveExtractorUrls()
            val originalText = button.text
            button.text = "⏳"
            button.isEnabled = false
            lifecycleScope.launch {
                val (_, resultMsg) = ExternalApiExtractor.testConnection(sourceType, customUrl)
                button.text = originalText
                button.isEnabled = true
                Toast.makeText(this@MainActivity, "Source Test [$sourceType]: $resultMsg", Toast.LENGTH_LONG).show()
            }
        }

        hub.btnTestInnerTube.setOnClickListener { runSourceTest("innertube", "", hub.btnTestInnerTube) }
        hub.btnTestStationNorth.setOnClickListener { runSourceTest("station_north", "", hub.btnTestStationNorth) }
        hub.btnTestYtdlpApi.setOnClickListener { runSourceTest("ytdlp_api", hub.etYtdlpApiUrl.text.toString().trim(), hub.btnTestYtdlpApi) }
        hub.btnTestInvidious.setOnClickListener { runSourceTest("invidious", hub.etInvidiousUrl.text.toString().trim(), hub.btnTestInvidious) }
        hub.btnTestCobalt.setOnClickListener { runSourceTest("cobalt", hub.etCobaltUrl.text.toString().trim(), hub.btnTestCobalt) }
        hub.btnTestPiped.setOnClickListener { runSourceTest("piped", hub.etPipedUrl.text.toString().trim(), hub.btnTestPiped) }

        hub.btnHelpYtdlpApi.setOnClickListener {
            showYtdlpApiSetupGuide()
        }
    }

    private fun showYtdlpApiSetupGuide() {
        val guideText = """
            🚀 PRIVATE YT-DLP EXTRACTOR API SETUP GUIDE
            
            1. Deploy Portainer Stack from docker/Portainer-Stack.yml
            2. Run on local network (http://192.168.x.x:9003) or Cloudflare Zero Trust domain.
            3. Enter URL in Module 8 -> '3. yt-dlp API (Private Extractor / Portainer)'
            4. Tap 'Test Connection' to verify!
            
            Included Services in Docker Stack:
            • FastAPI + yt-dlp server (Port 9003)
            • Automatic 12-hour yt-dlp background update cron (Watchdog)
            • Optional Cloudflare Zero Trust Tunnel
            • Watchtower container auto-updates
            
            Detailed guide available at: docs/PRIVATE_EXTRACTOR_SETUP.md
        """.trimIndent()

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("📖 yt-dlp Extractor API Setup Guide")
            .setMessage(guideText)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun renderPlaylistManagerList() {
        val hub = binding.settingsHub
        hub.layoutPlaylistManagerList.removeAllViews()

        val playlists = curatedCatalogManager.getPlaylists()
        val playlistNames = playlists.map { it.name }

        val spinnerAdapter = android.widget.ArrayAdapter(this, R.layout.item_nord_spinner, playlistNames).apply {
            setDropDownViewResource(R.layout.item_nord_spinner_dropdown)
        }

        hub.spinnerTvPlaylist.adapter = spinnerAdapter
        hub.spinnerRadioPlaylist.adapter = spinnerAdapter
        hub.spinnerCuratorPlaylistSelect.adapter = spinnerAdapter

        val currentTvId = SettingsManager.getTvPlaylistId(this)
        val tvIdx = playlists.indexOfFirst { it.id == currentTvId }.coerceAtLeast(0)
        hub.spinnerTvPlaylist.setSelection(tvIdx)

        val currentRadioId = SettingsManager.getRadioPlaylistId(this)
        val radioIdx = playlists.indexOfFirst { it.id == currentRadioId }.coerceAtLeast(0)
        hub.spinnerRadioPlaylist.setSelection(radioIdx)

        val activeCuratorId = curatedCatalogManager.getActivePlaylistId()
        val curatorIdx = playlists.indexOfFirst { it.id == activeCuratorId }.coerceAtLeast(0)
        hub.spinnerCuratorPlaylistSelect.setSelection(curatorIdx)

        val density = resources.displayMetrics.density

        for (playlist in playlists) {
            val cardContainer = com.google.android.material.card.MaterialCardView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
                setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.nord1))
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.nord2)
                strokeWidth = (1 * density).toInt()
                radius = 8 * density
                isFocusable = true
                isClickable = true
            }

            val contentBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            }

            val tvInfo = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                text = "🎵 ${playlist.name} (${playlist.tracks.size} Tracks)"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord8))
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            contentBox.addView(tvInfo)

            // Sub-row 1: Edit in Curator & Rename
            val rowButtonsTop = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (6 * density).toInt()
                }
            }

            val btnJumpToCurator = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1f)
                text = "✏️ Edit in Curator"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord15))
                textSize = 11f
                insetTop = 0
                insetBottom = 0
                setOnClickListener {
                    curatedCatalogManager.setActivePlaylistId(playlist.id)
                    isShowingSavedCatalogTab = true
                    binding.settingsHub.toggleCuratorTabGroup.check(R.id.btnTabSaved)
                    binding.settingsHub.layoutPlaylistInputRow.visibility = View.GONE
                    curatorAdapter.isSavedCatalogView = true
                    updateCuratorCatalogView()
                    updateCuratorStatusCount()

                    val allPlaylists = curatedCatalogManager.getPlaylists()
                    val targetCuratorIdx = allPlaylists.indexOfFirst { it.id == playlist.id }.coerceAtLeast(0)
                    binding.settingsHub.spinnerCuratorPlaylistSelect.setSelection(targetCuratorIdx)

                    showSettingsModule(2)
                }
            }

            val btnRename = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1f).apply {
                    marginStart = (4 * density).toInt()
                }
                text = "✏️ Rename"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord6))
                textSize = 11f
                insetTop = 0
                insetBottom = 0
                setOnClickListener {
                    showRenamePlaylistDialog(playlist)
                }
            }

            rowButtonsTop.addView(btnJumpToCurator)
            rowButtonsTop.addView(btnRename)
            contentBox.addView(rowButtonsTop)

            // Sub-row 2: Export & Delete
            val rowButtonsBottom = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (4 * density).toInt()
                }
            }

            val btnExport = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1f)
                text = "💾 Export JSON"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord13))
                textSize = 11f
                insetTop = 0
                insetBottom = 0
                setOnClickListener {
                    val safeName = playlist.name.replace(Regex("[^a-zA-Z0-9_]"), "_").ifEmpty { "playlist" }
                    pendingExportPlaylistId = playlist.id
                    exportJsonLauncher.launch("$safeName.json")
                }
            }

            val btnDelete = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                layoutParams = LinearLayout.LayoutParams(0, (38 * density).toInt(), 1f).apply {
                    marginStart = (4 * density).toInt()
                }
                text = "🗑️ Delete"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord11))
                textSize = 11f
                insetTop = 0
                insetBottom = 0
                setOnClickListener {
                    confirmDeletePlaylist(playlist)
                }
            }

            rowButtonsBottom.addView(btnExport)
            rowButtonsBottom.addView(btnDelete)
            contentBox.addView(rowButtonsBottom)

            setupTvFocusHighlight(cardContainer)
            setupTvFocusHighlight(btnJumpToCurator)
            setupTvFocusHighlight(btnRename)
            setupTvFocusHighlight(btnExport)
            setupTvFocusHighlight(btnDelete)

            cardContainer.addView(contentBox)
            hub.layoutPlaylistManagerList.addView(cardContainer)
        }
    }

    private fun showRenamePlaylistDialog(playlist: CustomPlaylist) {
        val etInput = EditText(this).apply {
            setText(playlist.name)
            setPadding(40, 30, 40, 30)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nord6))
        }
        AlertDialog.Builder(this)
            .setTitle("Rename Playlist")
            .setView(etInput)
            .setPositiveButton("Save") { _, _ ->
                val newName = etInput.text.toString().trim()
                if (newName.isNotEmpty()) {
                    curatedCatalogManager.renamePlaylist(playlist.id, newName)
                    renderPlaylistManagerList()
                    Toast.makeText(this, "Playlist renamed to $newName", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeletePlaylist(playlist: CustomPlaylist) {
        if (curatedCatalogManager.getPlaylists().size <= 1) {
            Toast.makeText(this, "Cannot delete the last remaining playlist!", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete Playlist")
            .setMessage("Are you sure you want to delete '${playlist.name}'?")
            .setPositiveButton("Delete") { _, _ ->
                val deleted = curatedCatalogManager.deletePlaylist(playlist.id)
                if (deleted) {
                    renderPlaylistManagerList()
                    Toast.makeText(this, "Playlist deleted!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun updateCacheSizeUi() {
        val isEnabled = CacheManager.isCacheEnabled(this)
        val formattedSize = CacheManager.getFormattedCacheSize(this)
        binding.settingsHub.switchEnableCache.text = if (isEnabled) "ON" else "OFF"
        binding.settingsHub.tvCacheSizeInfo.text = if (isEnabled) {
            "Cache Status: ENABLED • $formattedSize Used"
        } else {
            "Cache Status: DISABLED • $formattedSize Used"
        }
    }

    private fun checkAppUpdate(isManualCheck: Boolean = false) {
        val currentVer = net.sn.fetchplayer.BuildConfig.VERSION_NAME
        binding.settingsHub.btnCheckAppUpdate.isEnabled = false
        binding.settingsHub.btnCheckAppUpdate.text = "⏳ Check..."

        lifecycleScope.launch(Dispatchers.IO) {
            val updateInfo = net.sn.fetchplayer.manager.AppUpdateManager.checkForUpdate(currentVer)
            withContext(Dispatchers.Main) {
                binding.settingsHub.btnCheckAppUpdate.isEnabled = true
                binding.settingsHub.btnCheckAppUpdate.text = "🚀 Update Check"

                if (updateInfo != null && updateInfo.isUpdateAvailable) {
                    showAppUpdateDialog(updateInfo)
                } else {
                    if (isManualCheck) {
                        val cleanCurrent = net.sn.fetchplayer.manager.AppUpdateManager.cleanVersionString(currentVer)
                        Toast.makeText(
                            this@MainActivity,
                            "You already have the latest version (v$cleanCurrent)!",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showAppUpdateDialog(updateInfo: net.sn.fetchplayer.manager.AppUpdateInfo) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_app_update, null)
        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(true)
            .create()

        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))

        val tvBadge = dialogView.findViewById<TextView>(R.id.tvNewVersionBadge)
        val tvSub = dialogView.findViewById<TextView>(R.id.tvUpdateVersionSub)
        val tvChangelog = dialogView.findViewById<TextView>(R.id.tvUpdateChangelog)
        val layoutProgress = dialogView.findViewById<LinearLayout>(R.id.layoutDownloadProgress)
        val pbProgress = dialogView.findViewById<ProgressBar>(R.id.pbDownloadProgress)
        val tvProgressStatus = dialogView.findViewById<TextView>(R.id.tvDownloadProgressStatus)
        val btnDownload = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnDownloadUpdate)
        val btnLater = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnLaterUpdate)
        val btnGitHub = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOpenGitHub)

        val currVerClean = net.sn.fetchplayer.manager.AppUpdateManager.cleanVersionString(net.sn.fetchplayer.BuildConfig.VERSION_NAME)
        tvBadge.text = updateInfo.tagName
        tvSub.text = "Installed: v$currVerClean  •  Available on GitHub: ${updateInfo.tagName}"
        tvChangelog.text = updateInfo.releaseNotes.ifBlank { "No release notes provided." }

        btnGitHub.setOnClickListener {
            val targetUrl = updateInfo.htmlUrl.ifEmpty { "https://github.com/StationNorthMedia/SNfetchPLAYER/releases" }
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
        }

        btnLater.setOnClickListener {
            dialog.dismiss()
        }

        btnDownload.setOnClickListener {
            if (updateInfo.apkDownloadUrl.isEmpty()) {
                Toast.makeText(this, "No APK asset found in GitHub Release. Opening web browser...", Toast.LENGTH_SHORT).show()
                val targetUrl = updateInfo.htmlUrl.ifEmpty { "https://github.com/StationNorthMedia/SNfetchPLAYER/releases" }
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
                dialog.dismiss()
                return@setOnClickListener
            }

            btnDownload.isEnabled = false
            btnLater.isEnabled = false
            btnGitHub.isEnabled = false
            layoutProgress.visibility = View.VISIBLE

            lifecycleScope.launch(Dispatchers.IO) {
                val apkFile = net.sn.fetchplayer.manager.AppUpdateManager.downloadApk(
                    context = applicationContext,
                    downloadUrl = updateInfo.apkDownloadUrl,
                    fileName = updateInfo.apkFileName,
                    onProgress = { percent, downloadedBytes, totalBytes ->
                        pbProgress.progress = percent
                        val downloadedMb = String.format(Locale.US, "%.1f", downloadedBytes / (1024.0 * 1024.0))
                        val totalMb = String.format(Locale.US, "%.1f", totalBytes / (1024.0 * 1024.0))
                        tvProgressStatus.text = "Downloading APK... $percent% ($downloadedMb MB / $totalMb MB)"
                    }
                )

                withContext(Dispatchers.Main) {
                    if (apkFile != null && apkFile.exists()) {
                        tvProgressStatus.text = "Download complete! Launching package installer..."
                        val installed = net.sn.fetchplayer.manager.AppUpdateManager.installApk(this@MainActivity, apkFile)
                        if (!installed) {
                            Toast.makeText(this@MainActivity, "Please allow 'Install unknown apps' in Android Settings and tap Download again!", Toast.LENGTH_LONG).show()
                            btnDownload.isEnabled = true
                            btnLater.isEnabled = true
                            btnGitHub.isEnabled = true
                        } else {
                            dialog.dismiss()
                        }
                    } else {
                        tvProgressStatus.text = "Download failed!"
                        btnDownload.isEnabled = true
                        btnLater.isEnabled = true
                        btnGitHub.isEnabled = true
                        Toast.makeText(this@MainActivity, "Download failed! Please try again later.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        dialog.show()
    }

    private var lastReportedDownloadedCount = -1

    private fun updateAssetSyncUi(progress: net.sn.fetchplayer.manager.SyncProgress) {
        runOnUiThread {
            binding.settingsHub.pbRemoteAssetSync.progress = progress.progressPercent
            binding.settingsHub.tvAssetSyncStatus.text = progress.statusMessage
            if (progress.isSyncing) {
                binding.settingsHub.btnSyncAssetsNow.isEnabled = false
                binding.settingsHub.btnSyncAssetsNow.text = "⏳ Syncing..."

                // Chronicles inline sync progress banner
                binding.settingsHub.layoutChroniclesSyncProgress.visibility = View.VISIBLE
                binding.settingsHub.tvChroniclesSyncStatus.text = "⏳ Syncing Chronicles media: ${progress.downloadedCount}/${progress.totalCount} (${progress.progressPercent}%)"
                binding.settingsHub.pbChroniclesSync.progress = progress.progressPercent

                // Live update Chronicles cards as new assets land on disk
                if (progress.downloadedCount != lastReportedDownloadedCount) {
                    lastReportedDownloadedCount = progress.downloadedCount
                    chroniclesAdapter?.notifyDataSetChanged()
                }
            } else {
                binding.settingsHub.btnSyncAssetsNow.isEnabled = true
                binding.settingsHub.btnSyncAssetsNow.text = "🔄 Sync Now"
                binding.settingsHub.layoutChroniclesSyncProgress.visibility = View.GONE

                // Final refresh when sync finishes
                refreshPackSpinners()
                if (lastReportedDownloadedCount != -1) {
                    lastReportedDownloadedCount = -1
                    chroniclesAdapter?.notifyDataSetChanged()
                }
            }
        }
    }

    private fun scheduleDebouncedPackSync() {
        pendingPackSyncRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            net.sn.fetchplayer.manager.RemoteAssetSyncManager.startRemoteAssetSync(this@MainActivity, forceRestart = true) { progress ->
                updateAssetSyncUi(progress)
                if (!progress.isSyncing) {
                    radioService?.stationContentManager?.clearTvIdPool()
                    radioService?.stationContentManager?.clearRadioJinglePool()
                }
            }
        }
        pendingPackSyncRunnable = task
        mainHandler.postDelayed(task, 800L)
    }

    private fun refreshPackSpinners() {
        val hub = binding.settingsHub
        val tvPacks = SettingsManager.getAvailableTvPacks(this)
        val selectedTvPacks = SettingsManager.getSelectedTvPacks(this).toMutableSet()
        val existingPackNames = (0 until hub.layoutTvBumperPacksContainer.childCount).mapNotNull { idx ->
            (hub.layoutTvBumperPacksContainer.getChildAt(idx) as? com.google.android.material.checkbox.MaterialCheckBox)?.text?.toString()
        }
        if (existingPackNames == tvPacks) {
            for (idx in 0 until hub.layoutTvBumperPacksContainer.childCount) {
                val cb = hub.layoutTvBumperPacksContainer.getChildAt(idx) as? com.google.android.material.checkbox.MaterialCheckBox ?: continue
                val shouldCheck = cb.text.toString() in selectedTvPacks
                if (cb.isChecked != shouldCheck) {
                    cb.isChecked = shouldCheck
                }
            }
        } else {
            hub.layoutTvBumperPacksContainer.removeAllViews()
            val nordTextColor = androidx.core.content.ContextCompat.getColor(this, R.color.nord6)
            val nordTint = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.nord12)
            )
            for (packName in tvPacks) {
                val cb = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
                    text = packName
                    isChecked = packName in selectedTvPacks
                    setTextColor(nordTextColor)
                    textSize = 12f
                    buttonTintList = nordTint
                    isFocusable = true
                    setPadding(8, 6, 8, 6)
                }
                setupTvFocusHighlight(cb)
                cb.setOnCheckedChangeListener { _, isChecked ->
                    val current = SettingsManager.getSelectedTvPacks(this@MainActivity).toMutableSet()
                    if (isChecked) {
                        current.add(packName)
                    } else {
                        if (current.size <= 1) {
                            cb.isChecked = true
                            Toast.makeText(this@MainActivity, "At least one TV pack must remain active.", Toast.LENGTH_SHORT).show()
                            return@setOnCheckedChangeListener
                        }
                        current.remove(packName)
                    }
                    SettingsManager.setSelectedTvPacks(this@MainActivity, current)
                    radioService?.stationContentManager?.clearTvIdPool()
                    val label = current.sorted().joinToString(" + ")
                    Toast.makeText(this@MainActivity, "TV Packs: $label — Syncing...", Toast.LENGTH_SHORT).show()
                    scheduleDebouncedPackSync()
                }
                hub.layoutTvBumperPacksContainer.addView(cb)
            }
        }

        val jinglePacks = SettingsManager.getAvailableJinglePacks(this)
        val selectedJingle = SettingsManager.getSelectedJinglePack(this)
        val jingleAdapter = android.widget.ArrayAdapter(this, R.layout.item_nord_spinner, jinglePacks).apply {
            setDropDownViewResource(R.layout.item_nord_spinner_dropdown)
        }
        hub.spinnerJinglePack.onItemSelectedListener = null
        hub.spinnerJinglePack.adapter = jingleAdapter
        val jingleIdx = jinglePacks.indexOf(selectedJingle).coerceAtLeast(0)
        hub.spinnerJinglePack.setSelection(jingleIdx, false)
        hub.spinnerJinglePack.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = jinglePacks.getOrNull(position) ?: return
                if (chosen != SettingsManager.getSelectedJinglePack(this@MainActivity)) {
                    SettingsManager.setSelectedJinglePack(this@MainActivity, chosen)
                    radioService?.stationContentManager?.clearRadioJinglePool()
                    Toast.makeText(this@MainActivity, "Radio Jingle Pack: $chosen — Syncing...", Toast.LENGTH_SHORT).show()
                    scheduleDebouncedPackSync()
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun updateRadioWikipediaPanel(artistName: String, title: String, extract: String?, bitmap: android.graphics.Bitmap?, textColor: Int? = null) {
        binding.tvRadioArtistName.text = "$artistName • $title"
        if (!extract.isNullOrBlank()) {
            binding.tvRadioWikipediaSummary.text = extract
        } else {
            binding.tvRadioWikipediaSummary.text = "Station North Digital Radio Stream • Pure R&B & Urban Culture"
        }

        if (textColor != null) {
            binding.tvRadioWikipediaSummary.setTextColor(textColor)
        } else {
            binding.tvRadioWikipediaSummary.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.nord4))
        }

        if (bitmap != null) {
            binding.imgRadioArtistIcon.setImageBitmap(bitmap)
        } else {
            binding.imgRadioArtistIcon.setImageResource(R.drawable.sn_logo)
        }
    }

    private fun loadWikipediaArtistInfo(track: Track) {
        val lowerArtist = track.artist.lowercase()
        val isStation = track.isStationContent ||
                lowerArtist.contains("station north") ||
                lowerArtist.contains("station id") ||
                lowerArtist.contains("sn-tv")

        if (isStation) {
            val quote = net.sn.fetchplayer.manager.QueenQuotesManager.getRandomQuote()
            val quoteText = quote?.text ?: "The Queen is watching. Station North."
            val quoteColor = quote?.colorInt

            val stationItem = ArtistHistoryItem(
                track = track,
                displayTitle = "👑 THE QUEEN // STATION NORTH",
                imageUrl = null,
                imageBitmap = null,
                extract = quoteText,
                textColor = quoteColor
            )
            net.sn.fetchplayer.data.ArtistHistoryRepository.addOrUpdateItem(stationItem)
            artistHistoryAdapter.setItems(net.sn.fetchplayer.data.ArtistHistoryRepository.getHistory())
            binding.rvArtistHistory.scrollToPosition(0)
            updateRadioWikipediaPanel("👑 THE QUEEN", track.title, quoteText, null, quoteColor)
            return
        }

        val existingEntry = net.sn.fetchplayer.data.ArtistHistoryRepository.getHistory().firstOrNull { it.track.artist.equals(track.artist, ignoreCase = true) }
        if (existingEntry != null) {
            artistHistoryAdapter.setItems(net.sn.fetchplayer.data.ArtistHistoryRepository.getHistory())
            binding.rvArtistHistory.scrollToPosition(0)
            binding.progressArtistInfo.visibility = View.GONE
            updateRadioWikipediaPanel(existingEntry.track.artist, track.title, existingEntry.extract, existingEntry.imageBitmap)
            return
        }

        binding.progressArtistInfo.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.Main) {
            val info = net.sn.fetchplayer.data.WikipediaArtistFetcher.fetchArtistInfo(track.artist, this@MainActivity)
            binding.progressArtistInfo.visibility = View.GONE

            val displayTitle = info?.title ?: track.artist
            val extractText = if (info != null && info.extract.isNotBlank()) {
                info.extract
            } else {
                "Keine Wikipedia-Beschreibung für \"${track.artist}\" gefunden."
            }

            val historyItem = ArtistHistoryItem(
                track = track,
                displayTitle = displayTitle,
                imageUrl = info?.imageUrl,
                imageBitmap = info?.imageBitmap,
                extract = extractText
            )
            net.sn.fetchplayer.data.ArtistHistoryRepository.addOrUpdateItem(historyItem)
            artistHistoryAdapter.setItems(net.sn.fetchplayer.data.ArtistHistoryRepository.getHistory())
            binding.rvArtistHistory.scrollToPosition(0)
            updateRadioWikipediaPanel(track.artist, track.title, extractText, info?.imageBitmap)
        }
    }

    override fun onTrackChanged(track: Track?, mode: PlaybackMode) {
        runOnUiThread {
            if (track != null) {
                binding.tvTrackTitle.text = track.title
                binding.tvTrackArtist.text = track.artist
                binding.settingsHub.tvCuratorPreviewTitle.text = track.title
                binding.settingsHub.tvCuratorPreviewArtist.text = track.artist

                if (track.youtubeId != null) {
                    curatorAdapter.updatePlayingId(track.youtubeId)
                }

                updateRadioWikipediaPanel(track.artist, track.title, "Loading artist information...", null)
                triggerLowerThirdsBauchbinde(track)
                loadWikipediaArtistInfo(track)
            } else {
                binding.tvTrackTitle.text = getString(R.string.unknown_title)
                binding.tvTrackArtist.text = getString(R.string.unknown_artist)
                binding.settingsHub.tvCuratorPreviewTitle.text = "Select a track to play"
                binding.settingsHub.tvCuratorPreviewArtist.text = "SNFETCH PLAYER // CURATOR STUDIO"
                updateRadioWikipediaPanel("SN-RADIO", "LIVE AUDIO", "Station North Digital Radio Stream • Pure R&B & Urban Culture", null)
            }
            updateStreamDebugOverlay()
        }
    }

    private fun updateStreamDebugOverlay() {
        val srv = radioService
        val show = SettingsManager.isStreamDebugOverlayEnabled(this) &&
            srv?.currentMode == PlaybackMode.SN_TV &&
            !isSettingsModeActive
        if (!show) {
            binding.tvStreamDebugOverlay?.visibility = View.GONE
            return
        }
        val castText = srv?.getCastDebugText()
        if (castText != null) {
            binding.tvStreamDebugOverlay?.text = castText
            binding.tvStreamDebugOverlay?.visibility = View.VISIBLE
            return
        }
        val tier = srv?.currentTrack?.sourceClient ?: "unknown"
        val vs = srv?.player?.videoSize
        val resText = if (vs != null && vs.width > 0 && vs.height > 0) "${vs.width}×${vs.height}" else "loading..."
        val codec = srv?.player?.videoFormat?.codecs?.substringBefore('.')?.takeIf { it.isNotBlank() }
        binding.tvStreamDebugOverlay?.text = if (codec != null) "$tier • $resText ($codec)" else "$tier • $resText"
        binding.tvStreamDebugOverlay?.visibility = View.VISIBLE
    }

    override fun onPlaybackStateChanged(isPlaying: Boolean, isBuffering: Boolean) {
        runOnUiThread {
            if (isPlaying) {
                checkSplashWarmupReady()
                binding.fabPlayPause.setIconResource(R.drawable.ic_pause)
                binding.hudPlayPause.setIconResource(R.drawable.ic_pause)
                binding.settingsHub.btnCuratorPlayPause.setIconResource(R.drawable.ic_pause)
            } else {
                binding.fabPlayPause.setIconResource(R.drawable.ic_play)
                binding.hudPlayPause.setIconResource(R.drawable.ic_play)
                binding.settingsHub.btnCuratorPlayPause.setIconResource(R.drawable.ic_play)
            }

            if (radioService?.currentMode == PlaybackMode.SN_RADIO) {
                binding.audioVisualizer.setAudioPlaying(isPlaying)
            }

            if (isBuffering) {
                binding.progressBarBuffering.visibility = View.VISIBLE
            } else {
                binding.progressBarBuffering.visibility = View.GONE
            }
        }
    }

    override fun onRepeatStateChanged(isRepeatOne: Boolean) {
        runOnUiThread {
            updateRepeatButtonState(isRepeatOne)
        }
    }

    override fun onCastStateChanged(isCasting: Boolean, deviceName: String?) {
        runOnUiThread {
            val castOverlay = findViewById<View>(R.id.layoutCastOverlay)
            val castLabel = findViewById<TextView>(R.id.tvCastDeviceLabel)
            if (isCasting) {
                castLabel?.text = if (!deviceName.isNullOrBlank()) "CAST NOW • $deviceName" else "CAST NOW"
                castOverlay?.visibility = View.VISIBLE
            } else {
                castOverlay?.visibility = View.GONE
            }
            updateStreamDebugOverlay()
        }
    }

    private fun updateRepeatButtonState(isRepeatOne: Boolean) {
        if (isRepeatOne) {
            binding.fabRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))
            binding.fabRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.fabRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))

            binding.hudRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))
            binding.hudRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.hudRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))

            binding.settingsHub.btnCuratorRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))
            binding.settingsHub.btnCuratorRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.settingsHub.btnCuratorRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord14))
        } else {
            binding.fabRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))
            binding.fabRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.fabRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))

            binding.hudRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))
            binding.hudRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.hudRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))

            binding.settingsHub.btnCuratorRepeat.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))
            binding.settingsHub.btnCuratorRepeat.iconTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord0))
            binding.settingsHub.btnCuratorRepeat.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.nord13))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                setupAudioSessionVisualizer()
            }
        }
    }

    private fun setupTvFocusEffects() {
        val nord8Color = ContextCompat.getColor(this, R.color.nord8)
        val nord0Color = ContextCompat.getColor(this, R.color.nord0)
        val nord6Color = ContextCompat.getColor(this, R.color.nord6)
        val density = resources.displayMetrics.density

        val toggleGroupButtons = listOf(
            binding.btnModeTv,
            binding.btnModeRadio,
            binding.btnModeSettings,
            binding.settingsHub.btnTabImported,
            binding.settingsHub.btnTabSaved
        )

        val standaloneButtons = listOf(
            binding.btnFullscreenToggle,
            binding.fabPrevious,
            binding.fabPlayPause,
            binding.fabNext,
            binding.fabRepeat,
            binding.btnExitFullscreen,
            binding.hudPrevious,
            binding.hudPlayPause,
            binding.hudNext,
            binding.hudRepeat,
            binding.settingsHub.btnCuratorPlayPause,
            binding.settingsHub.btnCuratorPrev,
            binding.settingsHub.btnCuratorNext,
            binding.settingsHub.btnCuratorRepeat,
            binding.settingsHub.btnCuratorFullscreen,
            binding.settingsHub.etPlaylistInput,
            binding.settingsHub.btnLoadPlaylist,
            binding.settingsHub.btnExportJson,
            binding.settingsHub.btnClearCuratorList,
            binding.settingsHub.btnChroniclesFullscreenInline,
            binding.settingsHub.btnPrevTrackInline,
            binding.settingsHub.btnTogglePlayAllInline,
            binding.settingsHub.btnNextTrackInline,
            binding.settingsHub.btnAutoScrollToggleInline,
            binding.settingsHub.btnBackFromBroadcast,
            binding.settingsHub.btnBackFromCurator,
            binding.settingsHub.btnBackFromChronicles,
            binding.settingsHub.btnBackFromLexicon,
            binding.settingsHub.btnBackFromAudioVisualizer,
            binding.settingsHub.btnBackFromTvDisplay,
            binding.settingsHub.btnBackFromQueenTutorial,
            binding.settingsHub.btnBackFromSystemCache,
            binding.settingsHub.spinnerCuratorPlaylistSelect,
            binding.settingsHub.spinnerTvPlaylist,
            binding.settingsHub.spinnerRadioPlaylist
        )

        // 1. Toggle Group Buttons: Field Illumination / Inward Glow (No scaling blowout)
        for (btn in toggleGroupButtons) {
            btn.isFocusable = true
            val origBgTint = btn.backgroundTintList
            val origTextColor = btn.textColors
            val origIconTint = btn.iconTint
            val origStrokeColor = btn.strokeColor
            val origStrokeWidth = btn.strokeWidth

            btn.setOnFocusChangeListener { v, hasFocus ->
                if (v is com.google.android.material.button.MaterialButton) {
                    if (hasFocus) {
                        v.backgroundTintList = ColorStateList.valueOf(nord8Color)
                        v.setTextColor(nord0Color)
                        v.iconTint = ColorStateList.valueOf(nord0Color)
                        v.strokeColor = ColorStateList.valueOf(nord6Color)
                        v.strokeWidth = (2.5f * density).toInt()
                    } else {
                        v.backgroundTintList = origBgTint
                        v.setTextColor(origTextColor)
                        v.iconTint = origIconTint
                        v.strokeColor = origStrokeColor
                        v.strokeWidth = origStrokeWidth
                    }
                }
            }
        }

        val nord1Color = ContextCompat.getColor(this, R.color.nord1)
        val nord2Color = ContextCompat.getColor(this, R.color.nord2)

        // 2. On Air Dashboard Category Tiles: Inward High-Contrast Stroke & Background Illumination
        val dashboardCards = listOf(
            binding.settingsHub.cardTileBroadcast to R.color.nord11,
            binding.settingsHub.cardTileCurator to R.color.nord15,
            binding.settingsHub.cardTileChronicles to R.color.nord13,
            binding.settingsHub.cardTileLexicon to R.color.nord7,
            binding.settingsHub.cardTileAudioVisualizer to R.color.nord14,
            binding.settingsHub.cardTileTvDisplay to R.color.nord10,
            binding.settingsHub.cardTileQueenTutorial to R.color.nord12,
            binding.settingsHub.cardTileSystemCache to R.color.nord9
        )

        for ((card, defaultColorRes) in dashboardCards) {
            val defaultColor = ContextCompat.getColor(this, defaultColorRes)
            card.isFocusable = true
            card.isClickable = true
            card.setOnFocusChangeListener { v, hasFocus ->
                if (v is com.google.android.material.card.MaterialCardView) {
                    if (hasFocus) {
                        v.strokeColor = nord8Color
                        v.strokeWidth = (3.5f * density).toInt()
                        v.setCardBackgroundColor(nord2Color)
                        v.elevation = 10f * density
                    } else {
                        v.strokeColor = defaultColor
                        v.strokeWidth = (1.5f * density).toInt()
                        v.setCardBackgroundColor(nord1Color)
                        v.elevation = 3f * density
                    }
                }
            }
        }

        // 3. Standalone Action Tiles & HUD Controls: Inward Glow & Elevation
        for (view in standaloneButtons) {
            view.isFocusable = true
            view.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    v.elevation = 8f * density
                    if (v is com.google.android.material.button.MaterialButton) {
                        v.strokeColor = ColorStateList.valueOf(nord6Color)
                        v.strokeWidth = (2.5f * density).toInt()
                    } else if (v is android.widget.Spinner) {
                        v.setBackgroundColor(nord2Color)
                    }

                    if (!isHudHiding && binding.layoutTouchHud.visibility == View.VISIBLE &&
                        (v == binding.btnExitFullscreen || v == binding.hudPrevious ||
                        v == binding.hudPlayPause || v == binding.hudNext || v == binding.hudRepeat)) {
                        showHudTemporarily()
                    }
                } else {
                    v.elevation = 2f * density
                    if (v is com.google.android.material.button.MaterialButton) {
                        v.strokeColor = ColorStateList.valueOf(nord8Color)
                        v.strokeWidth = (1.5f * density).toInt()
                    } else if (v is android.widget.Spinner) {
                        v.setBackgroundColor(nord0Color)
                    }
                }
            }
        }

        binding.fabPlayPause.post {
            binding.fabPlayPause.requestFocus()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isFullscreen) {
            showHudTemporarily()
            val isDpadKey = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                    keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                    keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                    keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    keyCode == KeyEvent.KEYCODE_ENTER

            if (isDpadKey) {
                val currentFocused = currentFocus
                val isHudFocused = currentFocused == binding.btnExitFullscreen ||
                        currentFocused == binding.hudPrevious ||
                        currentFocused == binding.hudPlayPause ||
                        currentFocused == binding.hudNext ||
                        currentFocused == binding.hudRepeat

                if (!isHudFocused) {
                    binding.hudPlayPause.requestFocus()
                    return true
                }
            }
        }

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                radioService?.togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (radioService?.player?.isPlaying == false) {
                    radioService?.player?.play()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (radioService?.player?.isPlaying == true) {
                    radioService?.player?.pause()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                radioService?.playNextTrack()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                radioService?.playPreviousTrack()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                radioService?.player?.pause()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (handleBackPressed()) {
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleBackPressed(): Boolean {
        if (isFullscreen) {
            exitTrueFullscreen()
            return true
        }

        if (isSettingsModeActive) {
            if (activeSettingsModuleId != 0) {
                showSettingsModule(0)
                return true
            }
            isSettingsModeActive = false
            val activeMode = radioService?.currentMode ?: PlaybackMode.SN_TV
            binding.toggleModeGroup.check(if (activeMode == PlaybackMode.SN_RADIO) R.id.btnModeRadio else R.id.btnModeTv)
            updateUiMode(activeMode)
            return true
        }

        showTvExitConfirmationDialog()
        return true
    }

    private fun showTvExitConfirmationDialog() {
        AlertDialog.Builder(this)
            .setTitle("Exit SNfetchPLAYER?")
            .setMessage("Would you like to completely exit the app and stop playback, or keep playing music in the background?")
            .setPositiveButton("Exit App & Service") { _, _ ->
                AppLogger.d("MainActivity", "User selected complete exit -> Stopping service & terminating task")
                radioService?.stopForegroundAndService()
                finishAndRemoveTask()
            }
            .setNeutralButton("Play in Background") { _, _ ->
                AppLogger.d("MainActivity", "User selected background playback -> Moving task to back")
                moveTaskToBack(true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setupLexiconStudio() {
        binding.settingsHub.rvSearchDropdown.layoutManager = LinearLayoutManager(this)
        lexiconSearchDropdownAdapter = LexiconSearchDropdownAdapter(emptyList()) { suggestion ->
            binding.settingsHub.cardSearchDropdown.visibility = View.GONE
            binding.settingsHub.etLexiconSearch.clearFocus()

            val artist = suggestion.artist
            renderLexiconArtistDetail(
                artist = artist,
                openAlbumTitle = suggestion.albumTitle,
                highlightTrackName = suggestion.trackName
            )
        }
        binding.settingsHub.rvSearchDropdown.adapter = lexiconSearchDropdownAdapter

        binding.settingsHub.etLexiconSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim() ?: ""
                if (query.isEmpty()) {
                    binding.settingsHub.cardSearchDropdown.visibility = View.GONE
                } else {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val suggestions = ArtistLexiconRepository.searchSuggestions(query, maxResults = 12)
                        withContext(Dispatchers.Main) {
                            if (suggestions.isNotEmpty() && binding.settingsHub.etLexiconSearch.hasFocus()) {
                                lexiconSearchDropdownAdapter.updateData(suggestions)
                                binding.settingsHub.cardSearchDropdown.visibility = View.VISIBLE
                            } else {
                                binding.settingsHub.cardSearchDropdown.visibility = View.GONE
                            }
                        }
                    }
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        binding.settingsHub.etLexiconSearch.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                binding.settingsHub.cardSearchDropdown.visibility = View.GONE
            } else {
                val query = binding.settingsHub.etLexiconSearch.text.toString().trim()
                if (query.isNotEmpty()) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val suggestions = ArtistLexiconRepository.searchSuggestions(query, maxResults = 12)
                        withContext(Dispatchers.Main) {
                            if (suggestions.isNotEmpty()) {
                                lexiconSearchDropdownAdapter.updateData(suggestions)
                                binding.settingsHub.cardSearchDropdown.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }
        }

        binding.settingsHub.btnRandomArtist.setOnClickListener {
            displayRandomLexiconArtist()
        }
    }

    private fun displayRandomLexiconArtist() {
        lifecycleScope.launch(Dispatchers.IO) {
            ArtistLexiconRepository.ensureLoaded(this@MainActivity)
            val randomArtist = ArtistLexiconRepository.getRandomArtist()
            withContext(Dispatchers.Main) {
                randomArtist?.let { artist ->
                    renderLexiconArtistDetail(artist)
                }
            }
        }
    }

    private fun renderLexiconArtistDetail(
        artist: LexiconArtist,
        openAlbumTitle: String = "",
        highlightTrackName: String = ""
    ) {
        currentLexiconArtist = artist
        binding.settingsHub.cardSearchDropdown.visibility = View.GONE
        binding.settingsHub.etLexiconSearch.setText("")

        binding.settingsHub.tvArtistDetailName.text = artist.name
        binding.settingsHub.tvArtistDetailGenreBadge.text = when (artist.genre) {
            "US Hip-Hop" -> "🎤 US HIP-HOP"
            "R&B & Hip-Hop" -> "🔥 R&B & HIP-HOP"
            else -> "🎵 R&B / URBAN"
        }
        binding.settingsHub.imgArtistAvatar.setImageResource(R.drawable.sn_logo)
        binding.settingsHub.tvArtistDetailBio.text = artist.bio.ifEmpty { "No biography available in SN-Lexicon." }

        binding.settingsHub.btnArtistYoutube.setOnClickListener {
            openYoutubeSearch(artist.name)
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val info = WikipediaArtistFetcher.fetchArtistInfo(artist.name, this@MainActivity)
            val bitmap = info?.imageBitmap
            withContext(Dispatchers.Main) {
                if (currentLexiconArtist?.id == artist.id && bitmap != null) {
                    binding.settingsHub.imgArtistAvatar.setImageBitmap(bitmap)
                }
            }
        }

        binding.settingsHub.layoutDiscographyContainer.removeAllViews()

        if (artist.discography.isEmpty()) {
            val tvEmpty = TextView(this).apply {
                text = "No albums listed."
                setTextColor(ContextCompat.getColor(context, R.color.nord4))
                textSize = 11f
                setPadding(0, 8, 0, 8)
            }
            binding.settingsHub.layoutDiscographyContainer.addView(tvEmpty)
        } else {
            for (album in artist.discography) {
                val albumView = layoutInflater.inflate(R.layout.item_lexicon_album, binding.settingsHub.layoutDiscographyContainer, false)
                val tvAlbumYear = albumView.findViewById<TextView>(R.id.tvAlbumYear)
                val tvAlbumTitle = albumView.findViewById<TextView>(R.id.tvAlbumTitle)
                val tvAlbumTrackBadge = albumView.findViewById<TextView>(R.id.tvAlbumTrackBadge)
                val tvAlbumExpandIndicator = albumView.findViewById<TextView>(R.id.tvAlbumExpandIndicator)
                val layoutAlbumHeader = albumView.findViewById<View>(R.id.layoutAlbumHeader)
                val layoutTracklistContainer = albumView.findViewById<View>(R.id.layoutTracklistContainer)
                val layoutTrackItems = albumView.findViewById<LinearLayout>(R.id.layoutTrackItems)

                tvAlbumYear.text = album.year.ifEmpty { "N/A" }
                tvAlbumTitle.text = album.title
                tvAlbumTrackBadge.text = "${album.tracks.size} Songs"

                layoutTrackItems.removeAllViews()

                var containsHighlight = false

                for (track in album.tracks) {
                    val trackRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(0, 6, 0, 6)
                    }

                    val isHighlighted = highlightTrackName.isNotEmpty() && track.equals(highlightTrackName, ignoreCase = true)
                    if (isHighlighted) {
                        containsHighlight = true
                        trackRow.setBackgroundColor(ContextCompat.getColor(this, R.color.nord2))
                    }

                    val tvTrackName = TextView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        text = track
                        textSize = 11.5f
                        setTextColor(ContextCompat.getColor(context, if (isHighlighted) R.color.nord13 else R.color.nord6))
                        if (isHighlighted) typeface = android.graphics.Typeface.DEFAULT_BOLD
                    }

                    val btnYt = com.google.android.material.button.MaterialButton(
                        this,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle
                    ).apply {
                        text = "▶️ YT"
                        textSize = 9.5f
                        insetTop = 0
                        insetBottom = 0
                        minHeight = 0
                        minimumHeight = 0
                        setPadding(16, 4, 16, 4)
                        setTextColor(ContextCompat.getColor(context, R.color.nord11))
                        strokeColor = ColorStateList.valueOf(ContextCompat.getColor(context, R.color.nord11))
                        strokeWidth = 1
                        setOnClickListener {
                            openYoutubeSearch("${artist.name} - $track")
                        }
                    }

                    trackRow.addView(tvTrackName)
                    trackRow.addView(btnYt)
                    layoutTrackItems.addView(trackRow)
                }

                val shouldExpand = (openAlbumTitle.isNotEmpty() && album.title.equals(openAlbumTitle, ignoreCase = true)) || containsHighlight
                if (shouldExpand) {
                    layoutTracklistContainer.visibility = View.VISIBLE
                    tvAlbumExpandIndicator.text = "▲"
                } else {
                    layoutTracklistContainer.visibility = View.GONE
                    tvAlbumExpandIndicator.text = "▼"
                }

                layoutAlbumHeader.setOnClickListener {
                    if (layoutTracklistContainer.visibility == View.VISIBLE) {
                        layoutTracklistContainer.visibility = View.GONE
                        tvAlbumExpandIndicator.text = "▼"
                    } else {
                        layoutTracklistContainer.visibility = View.VISIBLE
                        tvAlbumExpandIndicator.text = "▲"
                    }
                }

                binding.settingsHub.layoutDiscographyContainer.addView(albumView)
            }
        }

        binding.settingsHub.layoutRelatedContainer.removeAllViews()

        if (artist.relatedArtists.isEmpty()) {
            binding.settingsHub.tvRelatedTitle.visibility = View.GONE
        } else {
            binding.settingsHub.tvRelatedTitle.visibility = View.VISIBLE
            for (rel in artist.relatedArtists) {
                val relCard = layoutInflater.inflate(R.layout.item_related_artist, binding.settingsHub.layoutRelatedContainer, false)
                val tvPlaceholder = relCard.findViewById<TextView>(R.id.tvRelatedAvatarPlaceholder)
                val tvName = relCard.findViewById<TextView>(R.id.tvRelatedName)

                tvPlaceholder.text = rel.name.take(1).uppercase()
                tvName.text = rel.name

                relCard.setOnClickListener {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val found = ArtistLexiconRepository.findArtistById(rel.id)
                            ?: ArtistLexiconRepository.findArtist(rel.name)
                        withContext(Dispatchers.Main) {
                            if (found != null) {
                                renderLexiconArtistDetail(found)
                            } else {
                                Toast.makeText(this@MainActivity, "No further details for ${rel.name}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }

                binding.settingsHub.layoutRelatedContainer.addView(relCard)
            }
        }

        binding.settingsHub.scrollArtistDetail.scrollTo(0, 0)
    }

    private fun openYoutubeSearch(query: String) {
        try {
            val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
            val ytUrl = "https://www.youtube.com/results?search_query=$encodedQuery"
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(ytUrl))
            startActivity(intent)
        } catch (e: Exception) {
            AppLogger.e("MainActivity", "Failed to open YouTube link for query: $query", e)
            Toast.makeText(this, "Could not open web browser.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatChroniclesSsb(raw: String): android.text.SpannableStringBuilder {
        val ssb = android.text.SpannableStringBuilder()
        val lines = raw.split("\n")

        val nord15 = ContextCompat.getColor(this, R.color.nord15)
        val nord8 = ContextCompat.getColor(this, R.color.nord8)
        val nord4 = ContextCompat.getColor(this, R.color.nord4)

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Chapter", ignoreCase = true) || trimmed.startsWith("THE MANJARO", ignoreCase = true)) {
                val start = ssb.length
                ssb.append(trimmed).append("\n\n")
                val end = ssb.length
                ssb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(android.text.style.ForegroundColorSpan(nord15), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(android.text.style.RelativeSizeSpan(1.3f), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (trimmed.startsWith("Volume", ignoreCase = true) || trimmed.contains("//")) {
                val start = ssb.length
                ssb.append(trimmed).append("\n\n")
                val end = ssb.length
                ssb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(android.text.style.ForegroundColorSpan(nord8), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                val start = ssb.length
                ssb.append(line).append("\n")
                val end = ssb.length
                ssb.setSpan(android.text.style.ForegroundColorSpan(nord4), start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return ssb
    }

    /**
     * Anchors and scales the TV corner watermark relative to the actual rendered video bounds
     * inside PlayerView (preventing drift into letterbox/pillarbox bars on flexible desktop windows).
     */
    private fun updateTvWatermarkBounds(explicitVideoSize: androidx.media3.common.VideoSize? = null) {
        val containerW = binding.playerView.width
        val containerH = binding.playerView.height
        if (containerW <= 0 || containerH <= 0) return

        val videoSize = explicitVideoSize ?: radioService?.player?.videoSize
        val videoRatio = if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
            (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
        } else {
            16f / 9f
        }
        if (videoRatio <= 0f) return

        val containerRatio = containerW.toFloat() / containerH.toFloat()
        val renderedW: Int
        val renderedH: Int
        if (containerRatio > videoRatio) {
            renderedH = containerH
            renderedW = (containerH * videoRatio).toInt().coerceAtLeast(1)
        } else {
            renderedW = containerW
            renderedH = (containerW / videoRatio).toInt().coerceAtLeast(1)
        }

        val barX = ((containerW - renderedW) / 2).coerceAtLeast(0)
        val barY = ((containerH - renderedH) / 2).coerceAtLeast(0)
        val targetW = (renderedW * 0.20f).toInt().coerceAtLeast(1)
        val targetH = (renderedH * 0.16f).toInt().coerceAtLeast(1)
        val baseInset = (14f * resources.displayMetrics.density).toInt()
        val inset = minOf(baseInset, (renderedH / 24).coerceAtLeast(4))
        val targetEndMargin = barX + inset
        val targetBottomMargin = barY + inset

        val lp = binding.imgTvWatermark.layoutParams as? androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
            ?: return
        if (lp.width != targetW || lp.height != targetH || lp.marginEnd != targetEndMargin || lp.bottomMargin != targetBottomMargin) {
            lp.width = targetW
            lp.height = targetH
            lp.marginEnd = targetEndMargin
            lp.bottomMargin = targetBottomMargin
            binding.imgTvWatermark.layoutParams = lp
        }
    }

    private var stageColorAnimator: android.animation.ValueAnimator? = null

    /**
     * Smoothly cycles the 5 player button Nord colors (muted over nord1) across the desktop stage
     * behind the 16:9 video box whenever vertical space is visible above/below the player.
     */
    private fun startNordButtonStageBlend() {
        val stageView = binding.viewPlayerStageGradient ?: return
        stageColorAnimator?.cancel()

        val baseNord1 = ContextCompat.getColor(this, R.color.nord1)
        val rawButtonColors = intArrayOf(
            ContextCompat.getColor(this, R.color.nord7),   // Teal
            ContextCompat.getColor(this, R.color.nord12),  // Orange
            ContextCompat.getColor(this, R.color.nord8),   // Cyan
            ContextCompat.getColor(this, R.color.nord15),  // Purple
            ContextCompat.getColor(this, R.color.nord13)   // Yellow
        )
        val argb = android.animation.ArgbEvaluator()
        val mutedPalette = IntArray(rawButtonColors.size) { idx ->
            argb.evaluate(0.30f, baseNord1, rawButtonColors[idx]) as Int
        }

        val gradientDrawable = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            intArrayOf(mutedPalette[0], mutedPalette[1])
        )
        stageView.background = gradientDrawable

        val count = mutedPalette.size
        stageColorAnimator = android.animation.ValueAnimator.ofFloat(0f, count.toFloat()).apply {
            duration = 20000L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.RESTART
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { anim ->
                val v = (anim.animatedValue as Float) % count
                val idx = v.toInt()
                val frac = v - idx
                val cStart = argb.evaluate(frac, mutedPalette[idx], mutedPalette[(idx + 1) % count]) as Int
                val cEnd = argb.evaluate(frac, mutedPalette[(idx + 1) % count], mutedPalette[(idx + 2) % count]) as Int
                gradientDrawable.colors = intArrayOf(cStart, cEnd)
            }
            start()
        }
    }

    override fun onPause() {
        super.onPause()
        pauseChroniclesAudio()
    }

    override fun onStop() {
        super.onStop()
        pauseChroniclesAudio()
    }

    override fun onDestroy() {
        super.onDestroy()
        stageColorAnimator?.cancel()
        stopChroniclesAudio()
        releaseAudioVisualizer()
        nearbyCrateSyncManager.stopAll()
        bauchbindeRunnable?.let { mainHandler.removeCallbacks(it) }
        hudTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        AppLogger.setLogListener(null)
        if (isBound) {
            radioService?.setServiceListener(null)
            unbindService(connection)
            isBound = false
        }
    }
}
