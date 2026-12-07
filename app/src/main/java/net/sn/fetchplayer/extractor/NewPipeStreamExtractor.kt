package net.sn.fetchplayer.extractor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.sn.fetchplayer.util.AppLogger
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo

/**
 * Fallback stream extractor powered by NewPipeExtractor + embedded Rhino JS engine.
 * Fetches live YouTube player scripts (base.js) to decrypt signatureCipher and n-parameter
 * throttling tokens whenever direct InnerTube URLs are unavailable or blocked.
 */
object NewPipeStreamExtractor {

    private const val TAG = "NewPipeStreamExtractor"

    suspend fun extractStream(
        youtubeId: String,
        isAudioOnly: Boolean,
        targetQuality: String = "auto"
    ): NativeInnerTubeExtractor.ExtractedStream? = withContext(Dispatchers.IO) {
        try {
            YouTubePlaylistExtractor.ensureNewPipeInitialized()
            val url = "https://www.youtube.com/watch?v=$youtubeId"
            AppLogger.d(TAG, "Resolving [$youtubeId] via NewPipe JS Engine (audioOnly=$isAudioOnly, quality=$targetQuality)")
            val info = StreamInfo.getInfo(ServiceList.YouTube, url)

            if (isAudioOnly) {
                val audioUrl = info.audioStreams
                    .asSequence()
                    .filter { it.content.startsWith("http") }
                    .sortedByDescending { it.averageBitrate }
                    .map { it.content }
                    .firstOrNull { NativeInnerTubeExtractor.verifyStreamPlayable(it) }

                if (!audioUrl.isNullOrEmpty()) {
                    AppLogger.d(TAG, "SUCCESS NewPipe JS resolved playable audio stream for [$youtubeId]")
                    return@withContext NativeInnerTubeExtractor.ExtractedStream(audioUrl)
                }

                val fallbackMuxed = info.videoStreams
                    .asSequence()
                    .filter { it.content.startsWith("http") }
                    .map { it.content }
                    .firstOrNull { NativeInnerTubeExtractor.verifyStreamPlayable(it) }

                if (!fallbackMuxed.isNullOrEmpty()) {
                    AppLogger.d(TAG, "SUCCESS NewPipe JS resolved muxed fallback for audio [$youtubeId]")
                    return@withContext NativeInnerTubeExtractor.ExtractedStream(fallbackMuxed)
                }
            } else {
                // 1. Prefer muxed video+audio streams matching targetQuality
                val searchToken = if (targetQuality == "4k") "2160" else targetQuality
                val muxedStreams = info.videoStreams.filter { it.content.startsWith("http") }

                val muxedMatch = if (targetQuality != "auto") {
                    muxedStreams.firstOrNull { (it.resolution ?: "").contains(searchToken) }
                } else {
                    muxedStreams.firstOrNull { (it.resolution ?: "").contains("720") }
                        ?: muxedStreams.firstOrNull()
                }

                if (muxedMatch != null && NativeInnerTubeExtractor.verifyStreamPlayable(muxedMatch.content)) {
                    AppLogger.d(TAG, "SUCCESS NewPipe JS resolved muxed ${muxedMatch.resolution} for [$youtubeId]")
                    return@withContext NativeInnerTubeExtractor.ExtractedStream(muxedMatch.content)
                }

                // 2. Video-only + companion audio for MergingMediaSource
                val videoOnly = info.videoOnlyStreams.filter { it.content.startsWith("http") }
                val bestAudio = info.audioStreams
                    .filter { it.content.startsWith("http") }
                    .sortedByDescending { it.averageBitrate }
                    .map { it.content }
                    .firstOrNull { NativeInnerTubeExtractor.verifyStreamPlayable(it) }

                val selectedVideo = if (targetQuality != "auto") {
                    videoOnly.firstOrNull { (it.resolution ?: "").contains(searchToken) }
                } else {
                    videoOnly.firstOrNull { (it.resolution ?: "").contains("720") || (it.resolution ?: "").contains("1080") }
                        ?: videoOnly.firstOrNull()
                }

                if (selectedVideo != null && NativeInnerTubeExtractor.verifyStreamPlayable(selectedVideo.content)) {
                    AppLogger.d(TAG, "SUCCESS NewPipe JS resolved adaptive ${selectedVideo.resolution} + audio=${bestAudio != null} for [$youtubeId]")
                    return@withContext NativeInnerTubeExtractor.ExtractedStream(selectedVideo.content, bestAudio)
                }

                // 3. HLS manifest fallback
                val hls = info.hlsUrl
                if (!hls.isNullOrEmpty() && hls.startsWith("http")) {
                    AppLogger.d(TAG, "SUCCESS NewPipe JS resolved HLS manifest for [$youtubeId]")
                    return@withContext NativeInnerTubeExtractor.ExtractedStream(hls)
                }
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "NewPipe JS extraction failed for [$youtubeId]: ${e.javaClass.simpleName}: ${e.message}")
        }
        return@withContext null
    }
}
