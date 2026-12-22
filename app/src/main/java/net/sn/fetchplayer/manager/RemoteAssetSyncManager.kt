package net.sn.fetchplayer.manager

import android.content.Context
import net.sn.fetchplayer.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class SyncProgress(
    val totalCount: Int = 0,
    val downloadedCount: Int = 0,
    val progressPercent: Int = 0,
    val statusMessage: String = "Idle",
    val isSyncing: Boolean = false
)

object RemoteAssetSyncManager {

    private const val TAG = "RemoteAssetSyncManager"
    private const val PRIMARY_MANIFEST_URL = "https://raw.githubusercontent.com/StationNorthMedia/SNfetchPLAYER/main/remote_assets/catalog_manifest.json"
    private const val FALLBACK_MANIFEST_URL = "https://gitlab.com/station-north-net-group/snfetchplayer/-/raw/main/remote_assets/catalog_manifest.json"

    private val _syncState = MutableStateFlow(SyncProgress())
    val syncState: StateFlow<SyncProgress> = _syncState

    private var syncJob: Job? = null

    fun checkLocalAssetsStatus(context: Context): SyncProgress {
        if (syncJob?.isActive == true && _syncState.value.isSyncing) {
            return _syncState.value
        }
        val selectedJinglePack = SettingsManager.getSelectedJinglePack(context)
        val selectedTvPacks = SettingsManager.getSelectedTvPacks(context)
        val jinglesDir = File(context.filesDir, "remote_assets/$selectedJinglePack").apply { mkdirs() }
        val comicDir = File(context.filesDir, "remote_assets/comic").apply { mkdirs() }
        val comicAudioDir = File(comicDir, "audio").apply { mkdirs() }

        val localJingles = jinglesDir.listFiles()?.count { it.isFile && it.length() > 5 * 1024 } ?: 0
        val localTvIds = selectedTvPacks.sumOf { packName ->
            val dir = File(context.filesDir, "remote_assets/$packName").apply { mkdirs() }
            dir.listFiles()?.count { it.isFile && it.length() > 5 * 1024 } ?: 0
        }
        val localComicImages = comicDir.listFiles()?.count { it.isFile && it.length() > 1 * 1024 } ?: 0
        val localComicAudio = comicAudioDir.listFiles()?.count { it.isFile && it.length() > 5 * 1024 } ?: 0
        val localComicTotal = localComicImages + localComicAudio

        val currentCount = localJingles + localTvIds + localComicTotal
        val savedTotal = context.getSharedPreferences("sn_asset_sync_prefs", Context.MODE_PRIVATE)
            .getInt("last_manifest_total", 0)
        val knownTotal = if (savedTotal > 0) savedTotal else currentCount.coerceAtLeast(242)

        val percent = if (knownTotal > 0) ((currentCount.toFloat() / knownTotal) * 100).toInt().coerceIn(0, 100) else 0
        val statusMsg = "Local Storage: $localJingles Jingles • $localTvIds TV Bumpers/IDs • $localComicTotal Chronicles ($percent% ready)"

        val state = SyncProgress(
            totalCount = knownTotal,
            downloadedCount = currentCount,
            progressPercent = percent,
            statusMessage = statusMsg,
            isSyncing = syncJob?.isActive == true
        )
        _syncState.value = state
        return state
    }

    fun startRemoteAssetSync(
        context: Context,
        forceRestart: Boolean = false,
        onProgressUpdate: ((SyncProgress) -> Unit)? = null
    ) {
        if (syncJob?.isActive == true) {
            if (!forceRestart) {
                AppLogger.d(TAG, "Sync already in progress.")
                return
            }
            AppLogger.d(TAG, "Force-restarting asset sync for updated pack selection.")
            syncJob?.cancel()
        }

        syncJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                updateProgress(SyncProgress(statusMessage = "Fetching remote catalog_manifest.json...", isSyncing = true), onProgressUpdate)

                var manifestJsonStr = downloadString(PRIMARY_MANIFEST_URL)
                if (manifestJsonStr.isNullOrEmpty()) {
                    AppLogger.w(TAG, "Primary GitHub manifest failed. Retrying with GitLab Fallback...")
                    manifestJsonStr = downloadString(FALLBACK_MANIFEST_URL)
                }

                if (manifestJsonStr.isNullOrEmpty()) {
                    updateProgress(SyncProgress(statusMessage = "Failed to load catalog_manifest.json from GitHub & GitLab mirrors.", isSyncing = false), onProgressUpdate)
                    return@launch
                }

                val json = JSONObject(manifestJsonStr)

                // Discover dynamic TV & Jingle packs from manifest
                val tvPacksObj = json.optJSONObject("tv_packs")
                val jinglePacksObj = json.optJSONObject("jingle_packs")

                val discoveredTvPacks = mutableListOf<String>()
                if (tvPacksObj != null) {
                    tvPacksObj.keys().forEach { discoveredTvPacks.add(it) }
                } else {
                    if (json.has("tv_outros")) discoveredTvPacks.add("tv_outros")
                    if (json.has("tv_remastered")) discoveredTvPacks.add("tv_remastered")
                    if (json.has("tv_bumper")) discoveredTvPacks.add("tv_bumper")
                    if (json.has("tv_ids")) discoveredTvPacks.add("tv_ids")
                }
                if (discoveredTvPacks.isNotEmpty()) {
                    SettingsManager.setAvailableTvPacks(context, discoveredTvPacks.sorted())
                }

                val discoveredJinglePacks = mutableListOf<String>()
                if (jinglePacksObj != null) {
                    jinglePacksObj.keys().forEach { discoveredJinglePacks.add(it) }
                } else if (json.has("jingles")) {
                    discoveredJinglePacks.add("jingles")
                }
                if (discoveredJinglePacks.isNotEmpty()) {
                    SettingsManager.setAvailableJinglePacks(context, discoveredJinglePacks.sorted())
                }

                val selectedTvPacks = SettingsManager.getSelectedTvPacks(context)
                val selectedJinglePack = SettingsManager.getSelectedJinglePack(context)

                val jinglesArray = jinglePacksObj?.optJSONArray(selectedJinglePack) ?: json.optJSONArray("jingles")
                val comicArray = json.optJSONArray("comic")
                val playlistsArray = json.optJSONArray("playlists")

                val downloadList = mutableListOf<Pair<String, File>>() // Primary URL to Local Target File

                val jinglesDir = File(context.filesDir, "remote_assets/$selectedJinglePack").apply { mkdirs() }
                val comicDir = File(context.filesDir, "remote_assets/comic").apply { mkdirs() }

                val jinglesCount = collectDeltaDownloads(jinglesArray, jinglesDir, 5 * 1024L, deleteStale = true, downloadList)
                val bundledTvAssets = runCatching {
                    context.assets.list("SNid")?.map { it.lowercase() }?.toSet() ?: emptySet()
                }.getOrDefault(emptySet())
                var tvPackCount = 0
                for (packName in selectedTvPacks) {
                    val tvPackArray = tvPacksObj?.optJSONArray(packName) ?: json.optJSONArray(packName) ?: continue
                    val tvPackDir = File(context.filesDir, "remote_assets/$packName").apply { mkdirs() }
                    tvPackCount += collectDeltaDownloads(
                        tvPackArray,
                        tvPackDir,
                        5 * 1024L,
                        deleteStale = true,
                        downloadList,
                        bundledFilenames = bundledTvAssets
                    )
                }

                if (comicArray != null) {
                    for (i in 0 until comicArray.length()) {
                        val item = comicArray.getJSONObject(i)
                        val fileUrl = item.optString("url")
                        val relPath = item.optString("id").ifEmpty { item.optString("filename") }
                        if (relPath.isNotEmpty()) {
                            val targetFile = File(comicDir, relPath).apply { parentFile?.mkdirs() }
                            val minSize = if (relPath.endsWith(".json")) 100L else 1 * 1024L
                            val expectedSize = item.optLong("size", -1L)
                            val expectedSha = item.optString("sha256", "")
                            if (needsDownload(targetFile, expectedSize, expectedSha, minSize)) {
                                downloadList.add(Pair(fileUrl, targetFile))
                            }
                        }
                    }
                }

                // Sync playlists OTA by sha256 without overwriting user-created custom playlists
                val playlistsSyncedCount = syncPlaylistsDelta(context, playlistsArray)

                val totalCount = jinglesCount + tvPackCount + (comicArray?.length() ?: 0)
                context.getSharedPreferences("sn_asset_sync_prefs", Context.MODE_PRIVATE)
                    .edit().putInt("last_manifest_total", totalCount).apply()
                val alreadyDownloaded = totalCount - downloadList.size

                val tvPacksLabel = selectedTvPacks.sorted().joinToString("+")
                if (downloadList.isEmpty()) {
                    val plNote = if (playlistsSyncedCount > 0) " ($playlistsSyncedCount playlists updated)" else ""
                    updateProgress(
                        SyncProgress(
                            totalCount = totalCount,
                            downloadedCount = totalCount,
                            progressPercent = 100,
                            statusMessage = "All $totalCount Remote Assets ($selectedJinglePack, $tvPacksLabel & Chronicles) up to date!$plNote",
                            isSyncing = false
                        ),
                        onProgressUpdate
                    )
                    return@launch
                }

                for ((index, pair) in downloadList.withIndex()) {
                    if (!kotlinx.coroutines.currentCoroutineContext()[Job]?.isActive!!) throw kotlinx.coroutines.CancellationException()
                    val (fileUrl, targetFile) = pair
                    val currentDownloaded = alreadyDownloaded + index + 1
                    val percent = ((currentDownloaded.toFloat() / totalCount) * 100).toInt().coerceIn(0, 100)
                    val fileName = targetFile.name

                    updateProgress(
                        SyncProgress(
                            totalCount = totalCount,
                            downloadedCount = currentDownloaded,
                            progressPercent = percent,
                            statusMessage = "Downloading [$currentDownloaded / $totalCount]: $fileName ($percent%)",
                            isSyncing = true
                        ),
                        onProgressUpdate
                    )

                    downloadFileWithFallback(fileUrl, targetFile)
                }

                updateProgress(
                    SyncProgress(
                        totalCount = totalCount,
                        downloadedCount = totalCount,
                        progressPercent = 100,
                        statusMessage = "Sync Complete! All $totalCount Remote Assets downloaded and ready.",
                        isSyncing = false
                    ),
                    onProgressUpdate
                )
                AppLogger.d(TAG, "Completed downloading all remote assets.")

            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error during asset sync", e)
                updateProgress(SyncProgress(statusMessage = "Sync Error: ${e.message}", isSyncing = false), onProgressUpdate)
            }
        }
    }

    private fun collectDeltaDownloads(
        items: org.json.JSONArray?,
        targetDir: File,
        minSizeFallback: Long,
        deleteStale: Boolean,
        downloadList: MutableList<Pair<String, File>>,
        bundledFilenames: Set<String> = emptySet()
    ): Int {
        if (items == null) return 0
        val validNames = HashSet<String>()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val fileUrl = item.optString("url")
            val fileName = item.optString("filename").ifEmpty { fileUrl.substringAfterLast("/") }
            if (fileName.isNotEmpty()) {
                validNames.add(fileName)
                if (fileName.lowercase() in bundledFilenames) {
                    continue
                }
                val targetFile = File(targetDir, fileName)
                val expectedSize = item.optLong("size", -1L)
                val expectedSha = item.optString("sha256", "")
                if (needsDownload(targetFile, expectedSize, expectedSha, minSizeFallback)) {
                    downloadList.add(Pair(fileUrl, targetFile))
                }
            }
        }
        if (deleteStale && validNames.isNotEmpty()) {
            targetDir.listFiles()?.forEach { local ->
                if (local.isFile && !validNames.contains(local.name)) {
                    if (local.delete()) {
                        AppLogger.d(TAG, "Removed stale remote asset: ${local.name}")
                    }
                }
            }
        }
        return items.length()
    }

    private fun needsDownload(file: File, expectedSize: Long, expectedSha: String, minSizeFallback: Long): Boolean {
        if (!file.exists() || file.length() < minSizeFallback) return true
        if (expectedSize > 0L && file.length() != expectedSize) return true
        if (expectedSha.isNotEmpty()) {
            val localSha = sha256File(file)
            if (!localSha.equals(expectedSha, ignoreCase = true)) return true
        }
        return false
    }

    private fun sha256File(file: File): String {
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16384)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    private fun syncPlaylistsDelta(context: Context, playlistsArray: org.json.JSONArray?): Int {
        if (playlistsArray == null || playlistsArray.length() == 0) return 0
        val prefs = context.getSharedPreferences("sn_playlist_sync_hashes", Context.MODE_PRIVATE)
        val catalogManager = CuratedCatalogManager(context)
        var updatedCount = 0
        for (i in 0 until playlistsArray.length()) {
            val item = playlistsArray.optJSONObject(i) ?: continue
            val id = item.optString("id")
            val name = item.optString("name")
            val url = item.optString("url")
            val fallbackUrl = item.optString("fallback_url")
            val expectedSha = item.optString("sha256", "")
            if (id.isBlank() || name.isBlank() || url.isBlank()) continue

            val storedSha = prefs.getString("sha_$id", "") ?: ""
            val localFile = File(context.filesDir, "playlists/$id.json")
            if (localFile.exists() && expectedSha.isNotEmpty() && storedSha == expectedSha) {
                continue
            }

            val rawJson = downloadString(url) ?: if (fallbackUrl.isNotBlank()) downloadString(fallbackUrl) else null
            if (!rawJson.isNullOrBlank() && catalogManager.syncPresetFromRemote(id, name, rawJson)) {
                prefs.edit().putString("sha_$id", expectedSha).apply()
                updatedCount++
            }
        }
        return updatedCount
    }

    private suspend fun updateProgress(progress: SyncProgress, onProgressUpdate: ((SyncProgress) -> Unit)?) = withContext(Dispatchers.Main) {
        _syncState.value = progress
        onProgressUpdate?.invoke(progress)
    }

    private fun downloadString(urlString: String): String? {
        return try {
            val conn = URL(urlString).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } catch (e: Exception) {
            null
        }
    }

    private fun downloadFileWithFallback(primaryUrl: String, outputFile: File) {
        val success = downloadFile(primaryUrl, outputFile)
        if (!success) {
            val gitlabFallbackUrl = primaryUrl.replace(
                "https://raw.githubusercontent.com/StationNorthMedia/SNfetchPLAYER/main/",
                "https://gitlab.com/station-north-net-group/snfetchplayer/-/raw/main/"
            )
            AppLogger.w(TAG, "Primary URL failed: $primaryUrl. Trying GitLab Fallback: $gitlabFallbackUrl")
            downloadFile(gitlabFallbackUrl, outputFile)
        }
    }

    private fun downloadFile(urlString: String, outputFile: File): Boolean {
        return try {
            val conn = URL(urlString).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                outputFile.parentFile?.mkdirs()
                val tempFile = File(outputFile.parentFile, "${outputFile.name}.tmp")
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        input.copyTo(output)
                    }
                }
                val minSize = if (outputFile.name.endsWith(".json")) 10L else 500L
                if (tempFile.length() > minSize) {
                    tempFile.renameTo(outputFile)
                    true
                } else {
                    tempFile.delete()
                    false
                }
            } else {
                false
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed downloading file $urlString", e)
            false
        }
    }
}
