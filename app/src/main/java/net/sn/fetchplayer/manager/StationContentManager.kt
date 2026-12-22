package net.sn.fetchplayer.manager

import android.content.Context
import android.net.Uri
import net.sn.fetchplayer.R
import net.sn.fetchplayer.model.PlaybackMode
import net.sn.fetchplayer.model.Track
import net.sn.fetchplayer.util.AppLogger
import java.io.File

class StationContentManager(private val context: Context) {

    companion object {
        private const val MIN_MEDIA_FILE_SIZE_BYTES = 10 * 1024L // 10 KB threshold
    }

    private data class StationIdSource(val idName: String, val uriString: String)
    private data class RadioJingleSource(val jingleName: String, val uriString: String)

    private val historyPrefs = context.getSharedPreferences("sn_station_shuffle_history", Context.MODE_PRIVATE)
    private val tvIdShufflePool = mutableListOf<StationIdSource>()
    private val radioJingleShufflePool = mutableListOf<RadioJingleSource>()

    private fun <T> shuffleWithHistory(items: List<T>, prefKey: String, idSelector: (T) -> String): List<T> {
        val raw = historyPrefs.getString(prefKey, null) ?: ""
        val recentAll = raw.split(",").filter { it.isNotBlank() }
        val effectiveWindow = (items.size / 2).coerceAtMost(recentAll.size)
        val recentSet = if (effectiveWindow > 0) recentAll.takeLast(effectiveWindow).toSet() else emptySet()

        val fresh = items.filter { idSelector(it) !in recentSet }.toMutableList()
        val recent = items.filter { idSelector(it) in recentSet }.toMutableList()
        fresh.shuffle()
        recent.shuffle()
        return fresh + recent
    }

    private fun recordStationHistory(prefKey: String, itemId: String) {
        if (itemId.isBlank()) return
        val raw = historyPrefs.getString(prefKey, null) ?: ""
        val recent = raw.split(",").filter { it.isNotBlank() }.toMutableList()
        recent.remove(itemId)
        recent.add(itemId)
        val trimmed = if (recent.size > 80) recent.takeLast(80) else recent
        historyPrefs.edit().putString(prefKey, trimmed.joinToString(",")).apply()
    }

    @Synchronized
    fun clearTvIdPool() {
        tvIdShufflePool.clear()
        AppLogger.d("StationContentManager", "Cleared TV ID/Bumper shuffle pool")
    }

    @Synchronized
    fun clearRadioJinglePool() {
        radioJingleShufflePool.clear()
        AppLogger.d("StationContentManager", "Cleared Radio Jingle shuffle pool")
    }

    @Synchronized
    fun getStationContentForMode(mode: PlaybackMode): Track? {
        return if (mode == PlaybackMode.SN_TV) {
            if (tvIdShufflePool.isEmpty()) {
                val allTvSources = getTvStationIdSources()
                if (allTvSources.isEmpty()) {
                    AppLogger.d("StationContentManager", "No Station TV IDs found.")
                    return null
                }
                tvIdShufflePool.addAll(shuffleWithHistory(allTvSources, "recent_tv_ids") { it.idName })
                AppLogger.d("StationContentManager", "Refreshed & Shuffled TV ID pool (${tvIdShufflePool.size} items)")
            }

            val source = tvIdShufflePool.removeAt(0)
            recordStationHistory("recent_tv_ids", source.idName)
            AppLogger.d("StationContentManager", "Selected Shuffled TV ID: ${source.idName} (${tvIdShufflePool.size} remaining in pool)")

            Track(
                id = "sn_id_${source.idName}",
                title = "Station North ID (${source.idName})",
                artist = "Station North TV",
                resolvedStreamUrl = source.uriString,
                isStationContent = true,
                isLocalVideo = true,
                localResourceUri = source.uriString
            )
        } else {
            if (radioJingleShufflePool.isEmpty()) {
                val selectedJinglePack = SettingsManager.getSelectedJinglePack(context)
                val customJingles = getExternalRadioJinglesForPack(selectedJinglePack)
                val allJingles = if (selectedJinglePack != "jingles" && customJingles.isNotEmpty()) {
                    customJingles
                } else {
                    getEmbeddedRadioJingles() + getExternalRadioJingles()
                }
                if (allJingles.isEmpty()) {
                    AppLogger.d("StationContentManager", "No Radio Jingles found.")
                    return null
                }
                radioJingleShufflePool.addAll(shuffleWithHistory(allJingles, "recent_jingles") { it.jingleName })
                AppLogger.d("StationContentManager", "Refreshed & Shuffled Radio Jingle pool (${radioJingleShufflePool.size} items, pack=$selectedJinglePack)")
            }

            val jingle = radioJingleShufflePool.removeAt(0)
            recordStationHistory("recent_jingles", jingle.jingleName)
            AppLogger.d("StationContentManager", "Selected Shuffled Radio Jingle: ${jingle.jingleName} (${radioJingleShufflePool.size} remaining in pool)")

            Track(
                id = "sn_jingle_${jingle.jingleName}",
                title = "Station North Jingle (${jingle.jingleName})",
                artist = "Station North Radio",
                resolvedStreamUrl = jingle.uriString,
                isStationContent = true,
                isLocalVideo = false,
                localResourceUri = jingle.uriString
            )
        }
    }

    private fun getEmbeddedRadioJingles(): List<RadioJingleSource> {
        val list = mutableListOf<RadioJingleSource>()
        val packageName = context.packageName

        // 1. Check embedded Manjaro Lounge Queen Talk 0001 - 0069
        for (i in 1..69) {
            val name = String.format("sn_manjaro_lounge_queen_talk_%04d", i)
            val resId = context.resources.getIdentifier(name, "raw", packageName)
            if (resId != 0 && isValidRawMediaResource(resId)) {
                val uriStr = "android.resource://$packageName/$resId"
                list.add(RadioJingleSource(name, uriStr))
            }
        }

        // 2. Check fallback sn_jingle_1
        val fallbackResId = R.raw.sn_jingle_1
        if (list.isEmpty() && isValidRawMediaResource(fallbackResId)) {
            val uriStr = "android.resource://$packageName/$fallbackResId"
            list.add(RadioJingleSource("sn_jingle_1", uriStr))
        }

        return list
    }

    private fun getExternalRadioJinglesForPack(packName: String): List<RadioJingleSource> {
        val list = mutableListOf<RadioJingleSource>()
        val candidateDirs = listOf(
            File(context.filesDir, "remote_assets/$packName"),
            File(context.getExternalFilesDir(null), "remote_assets/$packName")
        )
        for (dir in candidateDirs) {
            if (dir.exists() && dir.isDirectory) {
                val files = dir.listFiles { _, name ->
                    val lower = name.lowercase()
                    lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".ogg") || lower.endsWith(".m4a")
                }?.sortedBy { it.name } ?: emptyList()

                for (file in files.filter { it.length() >= MIN_MEDIA_FILE_SIZE_BYTES }) {
                    val nameWithoutExt = file.nameWithoutExtension
                    if (list.none { it.jingleName.equals(nameWithoutExt, ignoreCase = true) }) {
                        list.add(RadioJingleSource(nameWithoutExt, Uri.fromFile(file).toString()))
                    }
                }
            }
        }
        return list
    }

    private fun getExternalRadioJingles(): List<RadioJingleSource> {
        val list = mutableListOf<RadioJingleSource>()
        val candidateDirs = listOf(
            File(context.filesDir, "SNjingle"),
            File(context.getExternalFilesDir(null), "SNjingle"),
            File(context.filesDir, "remote_assets/jingles"),
            File(context.getExternalFilesDir(null), "remote_assets/jingles")
        )

        for (dir in candidateDirs) {
            if (dir.exists() && dir.isDirectory) {
                val files = dir.listFiles { _, name ->
                    val lower = name.lowercase()
                    (lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".ogg"))
                }?.sortedBy { it.name } ?: emptyList()

                val validFiles = files.filter { it.length() >= MIN_MEDIA_FILE_SIZE_BYTES }
                for (file in validFiles) {
                    val nameWithoutExt = file.nameWithoutExtension
                    if (list.none { it.jingleName.equals(nameWithoutExt, ignoreCase = true) }) {
                        list.add(RadioJingleSource(nameWithoutExt, Uri.fromFile(file).toString()))
                    }
                }
            }
        }
        return list
    }

    private fun getTvStationIdSources(): List<StationIdSource> {
        val sources = mutableListOf<StationIdSource>()
        val selectedTvPacks = SettingsManager.getSelectedTvPacks(context)

        // 0. Collect clips from every selected custom TV pack (e.g. tv_bumper, tv_outros, etc.)
        for (packName in selectedTvPacks) {
            if (packName == "tv_ids") continue
            val packDirs = listOf(
                File(context.filesDir, "remote_assets/$packName"),
                File(context.getExternalFilesDir(null), "remote_assets/$packName")
            )
            for (dir in packDirs) {
                if (dir.exists() && dir.isDirectory) {
                    val files = dir.listFiles { _, name ->
                        val lower = name.lowercase()
                        lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm")
                    }?.sortedBy { it.name } ?: emptyList()
                    for (file in files.filter { it.length() >= MIN_MEDIA_FILE_SIZE_BYTES }) {
                        val nameWithoutExt = file.nameWithoutExtension
                        if (sources.none { it.idName.equals(nameWithoutExt, ignoreCase = true) }) {
                            sources.add(StationIdSource(nameWithoutExt, Uri.fromFile(file).toString()))
                        }
                    }
                }
            }
        }

        // If tv_ids is not selected and tv_outros is not selected, return selected custom pack(s) directly.
        // When tv_outros is selected, also append the 19 bundled outros from assets/SNid/.
        if ("tv_ids" !in selectedTvPacks && "tv_outros" !in selectedTvPacks && sources.isNotEmpty()) {
            AppLogger.d("StationContentManager", "Using selected TV packs $selectedTvPacks (${sources.size} clips)")
            return sources
        }

        // 1. Check downloaded/local tv_ids files only when tv_ids is selected (or as fallback if no pack has clips)
        if ("tv_ids" in selectedTvPacks || sources.isEmpty()) {
            val candidateDirs = listOf(
                File(context.filesDir, "SNids"),
                File(context.getExternalFilesDir(null), "SNids"),
                File(context.filesDir, "SNid"),
                File(context.getExternalFilesDir(null), "SNid"),
                File(context.filesDir, "SNid_720"),
                File(context.getExternalFilesDir(null), "SNid_720"),
                File(context.filesDir, "remote_assets/tv_ids"),
                File(context.getExternalFilesDir(null), "remote_assets/tv_ids")
            )

            for (dir in candidateDirs) {
                if (dir.exists() && dir.isDirectory) {
                    val files = dir.listFiles { _, name ->
                        val lower = name.lowercase()
                        (lower.startsWith("sjsn") || lower.startsWith("sn_id") || lower.startsWith("sn_tv")) && (lower.endsWith(".mp4") || lower.endsWith(".mkv"))
                    }?.sortedBy { it.name } ?: emptyList()

                    val validFiles = files.filter { it.length() >= MIN_MEDIA_FILE_SIZE_BYTES }
                    for (file in validFiles) {
                        val nameWithoutExt = file.nameWithoutExtension
                        if (sources.none { it.idName.equals(nameWithoutExt, ignoreCase = true) }) {
                            sources.add(StationIdSource(nameWithoutExt, Uri.fromFile(file).toString()))
                        }
                    }
                }
            }
        }

        // 2. Check bundled asset files in assets/SNid/ (when tv_outros is active or as offline fallback)
        if ("tv_outros" in selectedTvPacks || sources.isEmpty()) {
            try {
                val assetFiles = context.assets.list("SNid")?.filter { name ->
                    val lower = name.lowercase()
                    lower.endsWith(".mp4") || lower.endsWith(".mkv")
                }?.sorted() ?: emptyList()

                for (assetName in assetFiles) {
                    val nameWithoutExt = assetName.substringBeforeLast(".")
                    if (sources.none { it.idName.equals(nameWithoutExt, ignoreCase = true) }) {
                        sources.add(StationIdSource(nameWithoutExt, "asset:///SNid/$assetName"))
                    }
                }
            } catch (e: Exception) {
                AppLogger.d("StationContentManager", "No assets/SNid/ directory found or error reading assets: ${e.message}")
            }
        }

        // 3. Fallback raw resource sn_id_1
        val resId = R.raw.sn_id_1
        if (sources.isEmpty() && isValidRawMediaResource(resId)) {
            val packageName = context.packageName
            sources.add(StationIdSource("sn_id_1", "android.resource://$packageName/$resId"))
        }

        return sources
    }

    private fun isValidRawMediaResource(resId: Int): Boolean {
        return try {
            val afd = context.resources.openRawResourceFd(resId)
            val length = afd?.length ?: 0L
            afd?.close()
            length >= MIN_MEDIA_FILE_SIZE_BYTES
        } catch (e: Exception) {
            false
        }
    }
}
