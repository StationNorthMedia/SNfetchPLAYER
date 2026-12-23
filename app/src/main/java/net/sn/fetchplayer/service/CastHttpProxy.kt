package net.sn.fetchplayer.service

import android.content.Context
import net.sn.fetchplayer.extractor.NativeInnerTubeExtractor
import net.sn.fetchplayer.util.AppLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lightweight LAN HTTP relay so Cast receivers can stream local files, bundled assets,
 * and client-locked YouTube URLs through the phone without 403/file:// failures.
 */
class CastHttpProxy(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val executor = Executors.newCachedThreadPool()
    private val urlRegistry = ConcurrentHashMap<String, ProxyTarget>()
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var running = false
    private var port: Int = 0
    @Volatile
    var lastMasterQualityLabel: String? = null
    @Volatile
    var onMasterManifestParsed: (() -> Unit)? = null

    data class ProxyTarget(
        val uriString: String,
        val mimeType: String,
        val userAgent: String = NativeInnerTubeExtractor.USER_AGENT_TV_DOWNGRADED,
        val qualityHint: String? = null
    )

    fun startIfNeeded(): Int {
        if (running && port > 0) return port
        return synchronized(this) {
            if (running && port > 0) return@synchronized port
            val ss = ServerSocket(0)
            serverSocket = ss
            port = ss.localPort
            running = true
            executor.execute { acceptLoop(ss) }
            AppLogger.d("CastHttpProxy", "Started LAN Cast HTTP proxy on port $port")
            port
        }
    }

    fun registerTarget(
        uriString: String,
        mimeType: String,
        userAgent: String? = null,
        qualityHint: String? = null
    ): String? {
        val listenPort = startIfNeeded()
        val lanIp = getWifiLanIp() ?: return null
        val id = Integer.toHexString(uriString.hashCode()) + "_" + (System.currentTimeMillis() and 0xFFFF)
        urlRegistry[id] = ProxyTarget(
            uriString = uriString,
            mimeType = mimeType,
            userAgent = userAgent ?: NativeInnerTubeExtractor.USER_AGENT_TV_DOWNGRADED,
            qualityHint = qualityHint
        )
        return "http://$lanIp:$listenPort/media?id=${URLEncoder.encode(id, "UTF-8")}"
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = 0
        urlRegistry.clear()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            try {
                val sock = ss.accept()
                executor.execute { handleClient(sock) }
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.use { s ->
                val reader = BufferedInputStream(s.getInputStream()).bufferedReader()
                val out = BufferedOutputStream(s.getOutputStream())
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1]

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(":").trim()
                    }
                }

                if (method == "OPTIONS") {
                    out.write(
                        ("HTTP/1.1 204 No Content\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                            "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                            "Connection: close\r\n\r\n").toByteArray()
                    )
                    out.flush()
                    return
                }

                val idParam = path.substringAfter("id=", "").substringBefore("&")
                val id = URLDecoder.decode(idParam, "UTF-8")
                val target = urlRegistry[id]
                if (target == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val isHlsManifest = target.mimeType == "application/x-mpegURL" ||
                    isManifestUrl(target.uriString)
                when {
                    isHlsManifest -> {
                        proxyHlsManifest(target, method, out)
                    }
                    target.uriString.startsWith("http://") || target.uriString.startsWith("https://") -> {
                        proxyRemoteHttp(target, method, rangeHeader, out)
                    }
                    target.uriString.startsWith("file:///android_asset/") -> {
                        val assetPath = target.uriString.removePrefix("file:///android_asset/")
                        proxyAsset(assetPath, target.mimeType, method, out)
                    }
                    target.uriString.startsWith("file://") || target.uriString.startsWith("/") -> {
                        val filePath = target.uriString.removePrefix("file://")
                        proxyLocalFile(File(filePath), target.mimeType, method, rangeHeader, out)
                    }
                    else -> {
                        out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Cast receivers routinely close probe/seek sockets early
        } catch (e: Exception) {
            AppLogger.w("CastHttpProxy", "Proxy client exception: ${e.message}")
        }
    }

    private fun isManifestUrl(url: String): Boolean {
        val pathOnly = url.substringBefore("?").substringBefore("#")
        return pathOnly.endsWith(".m3u8", ignoreCase = true)
    }

    private fun proxyHlsManifest(
        target: ProxyTarget,
        method: String,
        out: BufferedOutputStream
    ) {
        val req = Request.Builder()
            .url(target.uriString)
            .header("User-Agent", target.userAgent)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                out.write("HTTP/1.1 ${resp.code} Error\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            if (!target.qualityHint.isNullOrBlank() && target.qualityHint != lastMasterQualityLabel) {
                lastMasterQualityLabel = target.qualityHint
                onMasterManifestParsed?.invoke()
            }
            val raw = resp.body?.string() ?: ""
            val rawLines = raw.lines()
            val resRegex = Regex("""RESOLUTION=(\d+)x(\d+)""")
            val avcHeights = rawLines.mapNotNull { line ->
                val t = line.trim()
                if (t.startsWith("#EXT-X-STREAM-INF") && t.contains("avc1", ignoreCase = true)) {
                    resRegex.find(t)?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                } else {
                    null
                }
            }
            val hasAvc1 = avcHeights.isNotEmpty()
            val maxAvcHeight = avcHeights.maxOrNull() ?: 0
            val minTargetHeight = if (maxAvcHeight >= 720) 720 else maxAvcHeight
            if (hasAvc1 && maxAvcHeight > 0 && lastMasterQualityLabel.isNullOrBlank()) {
                lastMasterQualityLabel = when {
                    maxAvcHeight > 720 -> "720p–${maxAvcHeight}p (avc1)"
                    maxAvcHeight == 720 -> "720p (avc1)"
                    else -> "${maxAvcHeight}p max (avc1)"
                }
                onMasterManifestParsed?.invoke()
            }
            val linesToProcess = if (hasAvc1) {
                val filtered = ArrayList<String>(rawLines.size)
                var skipNextUri = false
                for (line in rawLines) {
                    val trimmed = line.trim()
                    if (skipNextUri) {
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                            skipNextUri = false
                            continue
                        }
                        if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                            skipNextUri = false
                        } else {
                            continue
                        }
                    }
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        val isAvc1 = !trimmed.contains("CODECS=\"") || trimmed.contains("avc1", ignoreCase = true)
                        val height = resRegex.find(trimmed)?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                        if (!isAvc1 || (minTargetHeight > 0 && height in 1 until minTargetHeight)) {
                            skipNextUri = true
                            continue
                        }
                    }
                    filtered.add(line)
                }
                filtered
            } else {
                rawLines
            }
            val urlRegex = Regex("""https?://[^\s"']+""")
            var pendingVariantQuality: String? = null
            val rewritten = linesToProcess.joinToString("\n") { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    val m = resRegex.find(trimmed)
                    pendingVariantQuality = if (m != null) {
                        "${m.groupValues[1]}×${m.groupValues[2]} (avc1)"
                    } else {
                        null
                    }
                    line
                } else when {
                    trimmed.startsWith("http://") || trimmed.startsWith("https://") -> {
                        val isChildM3u8 = isManifestUrl(trimmed)
                        val childMime = when {
                            isChildM3u8 -> "application/x-mpegURL"
                            trimmed.contains("/itag/233/") || trimmed.contains("/itag/234/") -> "audio/aac"
                            else -> "video/mp2t"
                        }
                        val qHint = pendingVariantQuality ?: target.qualityHint
                        pendingVariantQuality = null
                        registerTarget(trimmed, childMime, target.userAgent, qHint) ?: trimmed
                    }
                    trimmed.startsWith("#") && trimmed.contains("http") -> {
                        urlRegex.replace(line) { m ->
                            val u = m.value
                            val childMime = when {
                                isManifestUrl(u) -> "application/x-mpegURL"
                                trimmed.contains("TYPE=AUDIO") || u.contains("/itag/233/") || u.contains("/itag/234/") -> "audio/aac"
                                else -> "video/mp2t"
                            }
                            registerTarget(u, childMime, target.userAgent) ?: u
                        }
                    }
                    else -> line
                }
            }
            val bytes = rewritten.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/vnd.apple.mpegurl\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(headers.toByteArray())
            if (method != "HEAD") {
                out.write(bytes)
            }
            out.flush()
        }
    }

    private fun proxyRemoteHttp(
        target: ProxyTarget,
        method: String,
        rangeHeader: String?,
        out: BufferedOutputStream
    ) {
        if (!target.qualityHint.isNullOrBlank() && method != "HEAD" && target.qualityHint != lastMasterQualityLabel) {
            lastMasterQualityLabel = target.qualityHint
            onMasterManifestParsed?.invoke()
        }
        val reqBuilder = Request.Builder()
            .url(target.uriString)
            .header("User-Agent", target.userAgent)
            .header("Origin", "https://www.youtube.com")
            .header("Referer", "https://www.youtube.com/")
        if (!rangeHeader.isNullOrBlank()) {
            reqBuilder.header("Range", rangeHeader)
        }
        if (method == "HEAD") {
            reqBuilder.head()
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val rawCt = resp.header("Content-Type")
            val contentLength = resp.header("Content-Length")
            val contentRange = resp.header("Content-Range")
            val bodyStream = resp.body?.byteStream()

            val sniffBuf = ByteArray(12)
            var sniffLen = 0
            if (method != "HEAD" && bodyStream != null &&
                (rawCt.isNullOrBlank() || rawCt.equals("application/octet-stream", ignoreCase = true))
            ) {
                while (sniffLen < sniffBuf.size) {
                    val n = bodyStream.read(sniffBuf, sniffLen, sniffBuf.size - sniffLen)
                    if (n <= 0) break
                    sniffLen += n
                }
            }

            val contentType = if (rawCt.isNullOrBlank() || rawCt.equals("application/octet-stream", ignoreCase = true)) {
                when {
                    sniffLen >= 3 && sniffBuf[0] == 'I'.code.toByte() && sniffBuf[1] == 'D'.code.toByte() && sniffBuf[2] == '3'.code.toByte() ->
                        "audio/aac"
                    sniffLen >= 2 && (sniffBuf[0].toInt() and 0xFF) == 0xFF && (sniffBuf[1].toInt() and 0xF0) == 0xF0 ->
                        "audio/aac"
                    sniffLen >= 1 && (sniffBuf[0].toInt() and 0xFF) == 0x47 ->
                        "video/mp2t"
                    sniffLen >= 8 && sniffBuf[4] == 'f'.code.toByte() && sniffBuf[5] == 't'.code.toByte() && sniffBuf[6] == 'y'.code.toByte() && sniffBuf[7] == 'p'.code.toByte() ->
                        "video/mp4"
                    else -> target.mimeType
                }
            } else {
                rawCt
            }

            val sb = StringBuilder()
            sb.append("HTTP/1.1 $code ${resp.message.ifEmpty { "OK" }}\r\n")
            sb.append("Content-Type: $contentType\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Access-Control-Allow-Origin: *\r\n")
            if (contentLength != null) sb.append("Content-Length: $contentLength\r\n")
            if (contentRange != null) sb.append("Content-Range: $contentRange\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())

            if (method != "HEAD" && bodyStream != null) {
                bodyStream.use { input ->
                    if (sniffLen > 0) {
                        out.write(sniffBuf, 0, sniffLen)
                    }
                    val buf = ByteArray(16384)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        out.write(buf, 0, read)
                    }
                }
            }
            out.flush()
        }
    }

    private fun proxyLocalFile(
        file: File,
        mimeType: String,
        method: String,
        rangeHeader: String?,
        out: BufferedOutputStream
    ) {
        if (!file.exists()) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val total = file.length()
        var start = 0L
        var end = total - 1
        var isPartial = false
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").split("-")
            start = spec.getOrNull(0)?.toLongOrNull() ?: 0L
            end = spec.getOrNull(1)?.toLongOrNull() ?: (total - 1)
            end = end.coerceAtMost(total - 1)
            isPartial = true
        }
        val len = (end - start + 1).coerceAtLeast(0L)
        val status = if (isPartial) "206 Partial Content" else "200 OK"
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $status\r\n")
        sb.append("Content-Type: $mimeType\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Content-Length: $len\r\n")
        if (isPartial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())

        if (method != "HEAD" && len > 0) {
            FileInputStream(file).use { fis ->
                fis.skip(start)
                val buf = ByteArray(16384)
                var remaining = len
                while (remaining > 0) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = fis.read(buf, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
            }
        }
        out.flush()
    }

    private fun proxyAsset(assetPath: String, mimeType: String, method: String, out: BufferedOutputStream) {
        val bytes = runCatching { context.assets.open(assetPath).use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $mimeType\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Content-Length: ${bytes.size}\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        if (method != "HEAD") {
            out.write(bytes)
        }
        out.flush()
    }

    private fun getWifiLanIp(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank() && !host.startsWith("127.")) return host
                    }
                }
            }
            null
        }.getOrNull()
    }
}
