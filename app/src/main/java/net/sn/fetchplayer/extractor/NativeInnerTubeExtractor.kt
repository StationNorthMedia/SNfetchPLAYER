package net.sn.fetchplayer.extractor

import net.sn.fetchplayer.util.AppLogger
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

object NativeInnerTubeExtractor {

    private const val TAG = "InnerTubeExtractor"
    private const val VISITOR_ID_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id"
    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    private const val USER_AGENT_IOS = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val USER_AGENT_ANDROID = "com.google.android.youtube/21.02.35 (Linux; U; Android 11) gzip"
    private const val USER_AGENT_VR = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val USER_AGENT_MWEB = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val USER_AGENT_SAFARI = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_5) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Safari/605.1.15"
    private const val USER_AGENT_TV = "Mozilla/5.0 (SmartTV; Cobalt/24.lts.4-G) gzip"
    private const val USER_AGENT_ANDROID_TV = "com.google.android.youtube.tv/21.02.35 (Linux; U; Android 11) gzip"

    data class ExtractedStream(
        val url: String,
        val audioUrl: String? = null,
        val sourceClient: String? = null
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var cachedVisitorData: String? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private data class ClientConfig(
        val clientName: String,
        val clientVersion: String,
        val userAgent: String
    )

    private fun getClientCascade(): List<ClientConfig> {
        val dynamicVer = net.sn.fetchplayer.manager.RemoteConfigManager.androidClientVersion
        val dynamicUa = net.sn.fetchplayer.manager.RemoteConfigManager.androidUserAgent
        return listOf(
            ClientConfig("ANDROID", dynamicVer, dynamicUa),
            ClientConfig("ANDROID_VR", "1.65.10", USER_AGENT_VR),
            ClientConfig("MWEB", "2.20260920.00.00", USER_AGENT_MWEB),
            ClientConfig("WEB_SAFARI", "2.20260920.00.00", USER_AGENT_SAFARI),
            ClientConfig("IOS", "20.10.4", USER_AGENT_IOS),
            ClientConfig("TVHTML5", "7.20260920.00.00", USER_AGENT_TV),
            ClientConfig("TVHTML5_SIMPLY", "7.20260920.00.00", USER_AGENT_TV),
            ClientConfig("ANDROID_TV", dynamicVer, USER_AGENT_ANDROID_TV)
        )
    }

    private suspend fun getVisitorData(): String? = withContext(Dispatchers.IO) {
        cachedVisitorData?.let { return@withContext it }

        try {
            val dynamicVer = net.sn.fetchplayer.manager.RemoteConfigManager.androidClientVersion
            val dynamicUa = net.sn.fetchplayer.manager.RemoteConfigManager.androidUserAgent
            AppLogger.d(TAG, "Fetching fresh visitorData from YouTube InnerTube API (version $dynamicVer)...")
            val payload = JsonObject().apply {
                add("context", JsonObject().apply {
                    add("client", JsonObject().apply {
                        addProperty("clientName", "ANDROID")
                        addProperty("clientVersion", dynamicVer)
                    })
                })
            }

            val request = Request.Builder()
                .url(VISITOR_ID_ENDPOINT)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("User-Agent", dynamicUa)
                .build()

            val response = client.newCall(request).execute()
            if (response.isSuccessful) {
                val json = response.body?.string()
                if (!json.isNullOrEmpty()) {
                    val root = JsonParser.parseString(json).asJsonObject
                    val responseContext = root.getAsJsonObject("responseContext")
                    val visitorData = if (responseContext != null && responseContext.has("visitorData")) {
                        val element = responseContext.get("visitorData")
                        if (element.isJsonObject) {
                            element.asJsonObject.get("visitorData")?.asString
                        } else if (element.isJsonPrimitive) {
                            element.asString
                        } else null
                    } else null

                    if (!visitorData.isNullOrEmpty()) {
                        cachedVisitorData = visitorData
                        AppLogger.d(TAG, "Acquired visitorData: ${visitorData.take(30)}...")
                        return@withContext visitorData
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to fetch visitorData (${e.message})")
        }
        return@withContext null
    }

    suspend fun extractStreamUrl(
        youtubeId: String,
        isAudioOnly: Boolean,
        targetQuality: String = "auto"
    ): String? = extractStream(youtubeId, isAudioOnly, targetQuality)?.url

    suspend fun extractStream(
        youtubeId: String,
        isAudioOnly: Boolean,
        targetQuality: String = "auto",
        excludedClients: Set<String> = emptySet()
    ): ExtractedStream? = withContext(Dispatchers.IO) {
        val visitorData = getVisitorData()
        val cascade = getClientCascade().filterNot { excludedClients.contains(it.clientName) }
        AppLogger.d(TAG, "Extracting stream for [$youtubeId] (isAudioOnly=$isAudioOnly, targetQuality=$targetQuality, ${cascade.size}-tier cascade, excluded=$excludedClients)")

        for (config in cascade) {
            AppLogger.d(TAG, "Attempting extraction via client [${config.clientName}] for [$youtubeId]...")
            val poToken = if (config.clientName in setOf("MWEB", "WEB_SAFARI", "IOS", "TVHTML5", "TVHTML5_SIMPLY")) {
                PoTokenManager.getPoToken(visitorData ?: youtubeId)
            } else null

            val result = queryInnerTubePlayer(
                youtubeId = youtubeId,
                clientName = config.clientName,
                clientVersion = config.clientVersion,
                userAgent = config.userAgent,
                visitorData = visitorData,
                poToken = poToken,
                isAudioOnly = isAudioOnly,
                targetQuality = targetQuality
            )

            if (result != null) {
                if (verifyStreamPlayable(result.url)) {
                    AppLogger.d(TAG, "SUCCESS [${config.clientName}] resolved playable stream for [$youtubeId]")
                    return@withContext result.copy(sourceClient = config.clientName)
                } else {
                    AppLogger.w(TAG, "Rejected [${config.clientName}] stream for [$youtubeId] (HTTP probe failed / 403)")
                }
            }
        }

        AppLogger.e(TAG, "All ${cascade.size} InnerTube client extraction attempts failed for [$youtubeId]")
        return@withContext null
    }

    fun verifyStreamPlayable(url: String): Boolean {
        return try {
            // Use an unbounded GET (matching ExoPlayer's DefaultHttpDataSource) so 403-gated CDN URLs are caught immediately
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT_ANDROID)
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .build()
            probeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful || resp.code == 206
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Stream probe error: ${e.message}")
            false
        }
    }

    private fun queryInnerTubePlayer(
        youtubeId: String,
        clientName: String,
        clientVersion: String,
        userAgent: String,
        visitorData: String?,
        poToken: String?,
        isAudioOnly: Boolean,
        targetQuality: String
    ): ExtractedStream? {
        try {
            val clientObj = JsonObject().apply {
                addProperty("clientName", clientName)
                addProperty("clientVersion", clientVersion)
                addProperty("hl", "en")
                addProperty("gl", "US")
                when (clientName) {
                    "IOS" -> {
                        addProperty("deviceMake", "Apple")
                        addProperty("deviceModel", "iPhone16,2")
                        addProperty("osName", "iPhone")
                        addProperty("osVersion", "18.3.2.22D82")
                    }
                    "ANDROID" -> {
                        addProperty("androidSdkVersion", 30)
                        addProperty("osName", "Android")
                        addProperty("osVersion", "11")
                    }
                    "ANDROID_VR" -> {
                        addProperty("deviceMake", "Oculus")
                        addProperty("deviceModel", "Quest 3")
                        addProperty("androidSdkVersion", 32)
                        addProperty("osName", "Android")
                        addProperty("osVersion", "12L")
                    }
                    "MWEB" -> {
                        addProperty("osName", "Android")
                        addProperty("osVersion", "13")
                        addProperty("platform", "MOBILE")
                    }
                    "WEB_SAFARI" -> {
                        addProperty("osName", "Macintosh")
                        addProperty("osVersion", "14_5")
                        addProperty("platform", "DESKTOP")
                    }
                    "TVHTML5", "TVHTML5_SIMPLY" -> {
                        addProperty("deviceMake", "Cobalt")
                        addProperty("deviceModel", "SmartTV")
                        addProperty("userInterfaceTheme", "USER_INTERFACE_THEME_DARK")
                    }
                    "ANDROID_TV" -> {
                        addProperty("androidSdkVersion", 30)
                        addProperty("osName", "Android")
                        addProperty("osVersion", "11")
                        addProperty("userInterfaceTheme", "USER_INTERFACE_THEME_DARK")
                    }
                }
                if (!visitorData.isNullOrEmpty()) {
                    addProperty("visitorData", visitorData)
                }
            }

            val payload = JsonObject().apply {
                addProperty("videoId", youtubeId)
                add("context", JsonObject().apply {
                    add("client", clientObj)
                })
                if (!poToken.isNullOrEmpty()) {
                    add("serviceIntegrityDimensions", JsonObject().apply {
                        addProperty("poToken", poToken)
                    })
                }
            }

            val requestBuilder = Request.Builder()
                .url(PLAYER_ENDPOINT)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("User-Agent", userAgent)
                .header("Origin", "https://www.youtube.com")

            if (!visitorData.isNullOrEmpty()) {
                requestBuilder.header("X-Goog-Visitor-Id", visitorData)
            }

            val response = client.newCall(requestBuilder.build()).execute()
            if (!response.isSuccessful) {
                AppLogger.d(TAG, "Client $clientName HTTP ${response.code} for [$youtubeId]")
                return null
            }

            val body = response.body?.string() ?: return null
            val root = JsonParser.parseString(body).asJsonObject

            val playability = root.getAsJsonObject("playabilityStatus")
            val status = playability?.get("status")?.asString
            if (status != "OK") {
                val reason = playability?.get("reason")?.asString ?: "Unknown reason"
                AppLogger.d(TAG, "Client $clientName playability status: $status ($reason) for [$youtubeId]")
                return null
            }

            val streamingData = root.getAsJsonObject("streamingData") ?: return null

            // 1. Check formats array (combined video + audio)
            val formats = streamingData.getAsJsonArray("formats")
            if (formats != null && formats.size() > 0 && !isAudioOnly) {
                // Pass 1: Try matching requested targetQuality (e.g. 1080, 720, 480, 360, 2160/4k)
                if (targetQuality != "auto") {
                    val searchToken = if (targetQuality == "4k") "2160" else targetQuality
                    for (i in 0 until formats.size()) {
                        val fmt = formats.get(i).asJsonObject
                        val url = fmt.get("url")?.asString
                        val quality = fmt.get("qualityLabel")?.asString ?: ""
                        if (!url.isNullOrEmpty() && quality.contains(searchToken)) {
                            val itag = fmt.get("itag")?.asInt ?: 0
                            AppLogger.d(TAG, "Selected targetQuality [$targetQuality] format itag=$itag ($quality) for [$youtubeId]")
                            return ExtractedStream(url)
                        }
                    }
                }

                // Pass 2: Prefer 720p HD (itag 22) or highest combined format
                for (i in 0 until formats.size()) {
                    val fmt = formats.get(i).asJsonObject
                    val url = fmt.get("url")?.asString
                    val itag = fmt.get("itag")?.asInt ?: 0
                    val quality = fmt.get("qualityLabel")?.asString ?: ""
                    if (!url.isNullOrEmpty() && (itag == 22 || quality.contains("720"))) {
                        AppLogger.d(TAG, "Selected 720p HD format itag=$itag for [$youtubeId]")
                        return ExtractedStream(url)
                    }
                }

                // Pass 3: Fallback to any valid combined format (e.g. itag 18)
                for (i in 0 until formats.size()) {
                    val fmt = formats.get(i).asJsonObject
                    val url = fmt.get("url")?.asString
                    if (!url.isNullOrEmpty()) {
                        val itag = fmt.get("itag")?.asInt ?: 0
                        val quality = fmt.get("qualityLabel")?.asString ?: ""
                        AppLogger.d(TAG, "Selected fallback format itag=$itag ($quality) for [$youtubeId]")
                        return ExtractedStream(url)
                    }
                }
            }

            // 2. Check adaptiveFormats array
            val adaptiveFormats = streamingData.getAsJsonArray("adaptiveFormats")
            if (adaptiveFormats != null && adaptiveFormats.size() > 0) {
                // Find best adaptive audio (prefer audio/mp4 itag 140 for maximum Android/ExoPlayer compatibility)
                var bestAudioUrl: String? = null
                for (i in 0 until adaptiveFormats.size()) {
                    val fmt = adaptiveFormats.get(i).asJsonObject
                    val url = fmt.get("url")?.asString
                    val mimeType = fmt.get("mimeType")?.asString ?: ""
                    val itag = fmt.get("itag")?.asInt ?: 0
                    if (!url.isNullOrEmpty() && mimeType.contains("audio/")) {
                        if (itag == 140 || (bestAudioUrl == null && mimeType.contains("audio/mp4"))) {
                            bestAudioUrl = url
                            if (itag == 140) break
                        } else if (bestAudioUrl == null) {
                            bestAudioUrl = url
                        }
                    }
                }

                if (isAudioOnly) {
                    if (!bestAudioUrl.isNullOrEmpty()) {
                        AppLogger.d(TAG, "Selected adaptive audio stream for [$youtubeId]")
                        return ExtractedStream(bestAudioUrl)
                    }
                } else {
                    var selectedVideoUrl: String? = null

                    // Pass 1 for Video mode: Match requested targetQuality if set (prefer video/mp4)
                    if (targetQuality != "auto") {
                        val searchToken = if (targetQuality == "4k") "2160" else targetQuality
                        for (i in 0 until adaptiveFormats.size()) {
                            val fmt = adaptiveFormats.get(i).asJsonObject
                            val url = fmt.get("url")?.asString
                            val mimeType = fmt.get("mimeType")?.asString ?: ""
                            val quality = fmt.get("qualityLabel")?.asString ?: ""
                            if (!url.isNullOrEmpty() && mimeType.contains("video/mp4") && quality.contains(searchToken)) {
                                selectedVideoUrl = url
                                break
                            }
                        }
                    }

                    // Pass 2 for Video mode: Look for 720p or 1080p adaptive video/mp4 format
                    if (selectedVideoUrl == null) {
                        for (i in 0 until adaptiveFormats.size()) {
                            val fmt = adaptiveFormats.get(i).asJsonObject
                            val url = fmt.get("url")?.asString
                            val mimeType = fmt.get("mimeType")?.asString ?: ""
                            val quality = fmt.get("qualityLabel")?.asString ?: ""
                            if (!url.isNullOrEmpty() && mimeType.contains("video/mp4") && (quality.contains("720") || quality.contains("1080"))) {
                                selectedVideoUrl = url
                                break
                            }
                        }
                    }

                    // Pass 3 for Video mode: Any valid adaptive video format
                    if (selectedVideoUrl == null) {
                        for (i in 0 until adaptiveFormats.size()) {
                            val fmt = adaptiveFormats.get(i).asJsonObject
                            val url = fmt.get("url")?.asString
                            val mimeType = fmt.get("mimeType")?.asString ?: ""
                            if (!url.isNullOrEmpty() && mimeType.contains("video/")) {
                                selectedVideoUrl = url
                                break
                            }
                        }
                    }

                    if (!selectedVideoUrl.isNullOrEmpty()) {
                        AppLogger.d(TAG, "Selected adaptive video + companion audio (hasAudio=${bestAudioUrl != null}) for [$youtubeId]")
                        return ExtractedStream(selectedVideoUrl, bestAudioUrl)
                    }
                }
            }

            // Fallback for audio-only if adaptiveFormats had no audio but formats has combined
            if (formats != null && formats.size() > 0 && isAudioOnly) {
                for (i in 0 until formats.size()) {
                    val url = formats.get(i).asJsonObject.get("url")?.asString
                    if (!url.isNullOrEmpty()) return ExtractedStream(url)
                }
            }

            // 3. Check HLS manifest URL as fallback
            val hlsUrl = streamingData.get("hlsManifestUrl")?.asString
            if (!hlsUrl.isNullOrEmpty()) {
                AppLogger.d(TAG, "Selected HLS manifest URL for [$youtubeId]")
                return ExtractedStream(hlsUrl)
            }

        } catch (e: Exception) {
            AppLogger.e(TAG, "Exception in queryInnerTubePlayer ($clientName) for [$youtubeId]", e)
        }

        return null
    }
}
