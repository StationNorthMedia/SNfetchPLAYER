package net.sn.fetchplayer

import net.sn.fetchplayer.extractor.NativeInnerTubeExtractor
import net.sn.fetchplayer.extractor.NewPipeDownloader
import okhttp3.OkHttpClient
import org.junit.Test
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.TimeUnit

class NewPipeLiveProbeTest {
    @Test
    fun probeFGBhQbmPwH8() {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        NewPipe.init(NewPipeDownloader(client))

        for (vid in listOf("FGBhQbmPwH8", "GxBSyx85Kp8")) {
            println("=== Probing $vid with NewPipeExtractor v0.27.1 ===")
            try {
                val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$vid")
                println("Title: ${info.name}")
                println("Audio streams: ${info.audioStreams.size}, Video muxed: ${info.videoStreams.size}, VideoOnly: ${info.videoOnlyStreams.size}")
                val aud = info.audioStreams.firstOrNull()?.content
                val vidOnly = info.videoOnlyStreams.firstOrNull()?.content
                println("Audio GET playable: ${aud != null && NativeInnerTubeExtractor.verifyStreamPlayable(aud)}")
                println("VideoOnly GET playable: ${vidOnly != null && NativeInnerTubeExtractor.verifyStreamPlayable(vidOnly)}")
            } catch (e: Exception) {
                println("EXCEPTION for $vid: ${e.javaClass.name}: ${e.message}")
            }
        }
    }
}
