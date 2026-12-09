package net.sn.fetchplayer.service

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import kotlin.math.min

/**
 * Wraps [DefaultHttpDataSource] and splits long `googlevideo.com` reads into
 * 2 MB HTTP Range chunks so YouTube's CDN does not throttle sustained single-socket transfers.
 */
@UnstableApi
class ChunkedYoutubeDataSource(
    private val upstreamFactory: DefaultHttpDataSource.Factory,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : DataSource {

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB per HTTP range request
        private val CONTENT_RANGE_REGEX = Regex("""bytes\s+\d+-\d+/(\d+|\*)""")
    }

    class Factory(
        private val upstreamFactory: DefaultHttpDataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return ChunkedYoutubeDataSource(upstreamFactory, chunkSizeBytes)
        }
    }

    private var upstream: DefaultHttpDataSource? = null
    private val transferListeners = mutableListOf<TransferListener>()
    private var baseSpec: DataSpec? = null
    private var isChunkingActive = false

    private var currentPosition = 0L
    private var totalRemaining = C.LENGTH_UNSET.toLong()
    private var chunkRemaining = 0L
    private var opened = false

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.add(transferListener)
        upstream?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        baseSpec = dataSpec
        currentPosition = dataSpec.position
        val host = dataSpec.uri.host?.lowercase() ?: ""
        val shouldChunk = host.contains("googlevideo.com") &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSizeBytes)

        if (!shouldChunk) {
            isChunkingActive = false
            val ds = createUpstream()
            val len = ds.open(dataSpec)
            opened = true
            totalRemaining = len
            return len
        }

        isChunkingActive = true
        totalRemaining = dataSpec.length
        val firstChunkLen = openNextChunk(dataSpec)
        opened = true
        return firstChunkLen
    }

    private fun createUpstream(): DefaultHttpDataSource {
        val ds = upstreamFactory.createDataSource()
        transferListeners.forEach { ds.addTransferListener(it) }
        upstream = ds
        return ds
    }

    private fun openNextChunk(spec: DataSpec): Long {
        upstream?.let {
            try { it.close() } catch (_: Exception) {}
        }
        val ds = createUpstream()

        val requestedLen = if (totalRemaining != C.LENGTH_UNSET.toLong()) {
            min(chunkSizeBytes, totalRemaining)
        } else {
            chunkSizeBytes
        }

        val chunkSpec = spec.buildUpon()
            .setPosition(currentPosition)
            .setLength(requestedLen)
            .build()

        val openedLen = ds.open(chunkSpec)
        val totalFromHeader = parseTotalLengthFromHeaders(ds.responseHeaders)

        if (totalRemaining == C.LENGTH_UNSET.toLong()) {
            if (totalFromHeader != C.LENGTH_UNSET.toLong()) {
                totalRemaining = (totalFromHeader - currentPosition).coerceAtLeast(0L)
            } else if (openedLen != C.LENGTH_UNSET.toLong() && openedLen > requestedLen) {
                // Server ignored Range and returned full 200 stream; disable chunking
                isChunkingActive = false
                totalRemaining = openedLen
                chunkRemaining = openedLen
                return totalRemaining
            }
        }

        chunkRemaining = if (openedLen != C.LENGTH_UNSET.toLong()) openedLen else requestedLen
        return totalRemaining
    }

    private fun parseTotalLengthFromHeaders(headers: Map<String, List<String>>): Long {
        val header = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return C.LENGTH_UNSET.toLong()
        val match = CONTENT_RANGE_REGEX.find(header) ?: return C.LENGTH_UNSET.toLong()
        val totalStr = match.groupValues[1]
        return if (totalStr == "*") C.LENGTH_UNSET.toLong() else totalStr.toLongOrNull() ?: C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!isChunkingActive) {
            return upstream?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }
        if (totalRemaining == 0L) return C.RESULT_END_OF_INPUT

        if (chunkRemaining <= 0L) {
            val spec = baseSpec ?: return C.RESULT_END_OF_INPUT
            openNextChunk(spec)
            if (chunkRemaining <= 0L) return C.RESULT_END_OF_INPUT
        }

        val toRead = min(length.toLong(), chunkRemaining).toInt()
        val bytesRead = upstream?.read(buffer, offset, toRead) ?: C.RESULT_END_OF_INPUT
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            if (totalRemaining != C.LENGTH_UNSET.toLong() && totalRemaining > 0L) {
                val spec = baseSpec ?: return C.RESULT_END_OF_INPUT
                openNextChunk(spec)
                val retryRead = upstream?.read(buffer, offset, min(length.toLong(), chunkRemaining).toInt())
                    ?: C.RESULT_END_OF_INPUT
                if (retryRead > 0) {
                    currentPosition += retryRead
                    chunkRemaining -= retryRead
                    if (totalRemaining != C.LENGTH_UNSET.toLong()) totalRemaining -= retryRead
                }
                return retryRead
            }
            return C.RESULT_END_OF_INPUT
        }

        currentPosition += bytesRead
        chunkRemaining -= bytesRead
        if (totalRemaining != C.LENGTH_UNSET.toLong()) {
            totalRemaining -= bytesRead
        }
        return bytesRead
    }

    override fun getUri(): Uri? = upstream?.uri ?: baseSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        upstream?.responseHeaders ?: emptyMap()

    override fun close() {
        opened = false
        baseSpec = null
        isChunkingActive = false
        try {
            upstream?.close()
        } finally {
            upstream = null
        }
    }
}
