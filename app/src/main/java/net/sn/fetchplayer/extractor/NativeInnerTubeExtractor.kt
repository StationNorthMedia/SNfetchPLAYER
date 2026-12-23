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
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object NativeInnerTubeExtractor {

    private const val TAG = "InnerTubeExtractor"
    private const val VISITOR_ID_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id"
    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    private const val USER_AGENT_IOS = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
    private const val USER_AGENT_VISIONOS = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"
    const val USER_AGENT_ANDROID = "com.google.android.youtube/21.02.35 (Linux; U; Android 11) gzip"
    const val USER_AGENT_ANDROID_20 = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
    private const val USER_AGENT_VR = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val USER_AGENT_MWEB = "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)"
    private const val USER_AGENT_SAFARI = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)"
    const val USER_AGENT_TV_DOWNGRADED = "Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1"
    private const val USER_AGENT_TV_COBALT = "Mozilla/5.0 (Linux armeabi-v7a; Android 7.1.2; Fire OS 6.0) Cobalt/22.lts.3.306369-gold (unlike Gecko) v8/8.8.278.8-jit gles Starboard/13, Amazon_ATV_mediatek8695_2019/NS6294 (Amazon, AFTMM, Wireless) com.amazon.firetv.youtube/22.3.r2.v66.0"
    private const val USER_AGENT_TV_SAMSUNG = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
    const val USER_AGENT_WEB = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    data class ExtractedStream(
        val url: String,
        val audioUrl: String? = null,
        val sourceClient: String? = null,
        val muxedVideoUrl: String? = null
    )

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var cachedVisitorData: String? = null
    @Volatile
    private var appContext: android.content.Context? = null

    private const val CACHE_PREFS = "sn_innertube_cache"
    private const val CACHE_TTL_MS = 2L * 3600L * 1000L

    suspend fun prewarm(context: android.content.Context) = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        appContext = ctx
        try {
            val prefs = ctx.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)
            val savedAt = prefs.getLong("saved_at", 0L)
            if (System.currentTimeMillis() - savedAt < CACHE_TTL_MS) {
                if (cachedVisitorData.isNullOrEmpty()) {
                    cachedVisitorData = prefs.getString("visitor_data", null)
                }
                if (cachedSignatureTimestamp == null) {
                    val sts = prefs.getInt("sts", 0)
                    if (sts > 0) cachedSignatureTimestamp = sts
                }
                if (cachedPlayerUrl.isNullOrEmpty()) {
                    cachedPlayerUrl = prefs.getString("player_url", null)
                }
            }
        } catch (_: Throwable) {
        }
        getVisitorData()
        ensurePlayerData()
    }

    @Volatile
    private var cachedSignatureTimestamp: Int? = null

    @Volatile
    private var cachedPlayerUrl: String? = null

    @Volatile
    private var cachedPlayerSource: String? = null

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
        val userAgent: String,
        val displayName: String = clientName,
        val innerTubeClientId: String? = null,
        val referer: String? = null
    )

    private fun getClientCascade(): List<ClientConfig> {
        val dynamicVer = net.sn.fetchplayer.manager.RemoteConfigManager.androidClientVersion
        val dynamicUa = net.sn.fetchplayer.manager.RemoteConfigManager.androidUserAgent
        return listOf(
            ClientConfig("TVHTML5", "5.20260901", USER_AGENT_TV_DOWNGRADED, "TV_DOWNGRADED", "7", "https://www.youtube.com/tv"),
            ClientConfig("ANDROID", "20.10.38", USER_AGENT_ANDROID_20, "ANDROID_20", "3"),
            ClientConfig("ANDROID", dynamicVer, dynamicUa, "ANDROID", "3"),
            ClientConfig("TVHTML5_SIMPLY", "1.0", USER_AGENT_TV_COBALT, "TVHTML5_SIMPLY", "74", "https://www.youtube.com/tv"),
            ClientConfig("TVHTML5", "5.20260707", USER_AGENT_TV_SAMSUNG, "TV_SAMSUNG", "7", "https://www.youtube.com/tv"),
            ClientConfig("ANDROID_VR", "1.65.10", USER_AGENT_VR, "ANDROID_VR", "28"),
            ClientConfig("VISIONOS", "1.02", USER_AGENT_VISIONOS, "VISIONOS", "101"),
            ClientConfig("iOS", "21.26.4", USER_AGENT_IOS, "IOS", "5"),
            ClientConfig("MWEB", "2.20260907.05.00", USER_AGENT_MWEB, "MWEB", "2", "https://m.youtube.com"),
            ClientConfig("WEB", "2.20260907.06.00", USER_AGENT_SAFARI, "WEB_SAFARI", "1", "https://www.youtube.com")
        )
    }

    private fun ensurePlayerData(): Pair<String, String>? {
        val url = cachedPlayerUrl
        val src = cachedPlayerSource
        if (!url.isNullOrEmpty() && !src.isNullOrEmpty()) return Pair(url, src)

        try {
            val html = client.newCall(
                Request.Builder().url("https://www.youtube.com").header("User-Agent", USER_AGENT_WEB).build()
            ).execute().use { if (it.isSuccessful) it.body?.string() else null }
            if (!html.isNullOrEmpty()) {
                val jsPath = Regex(""""jsUrl":"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)
                if (!jsPath.isNullOrEmpty()) {
                    // Prefer non-tcl player (5-digit sts & standard n/sig, matching SmartTube BasePlayerDataExtractor)
                    val fixedJsPath = jsPath
                        .replace("player_es6_tcl.vflset", "player_es6.vflset")
                        .replace("-tcl.vflset", ".vflset")
                    val candidatePaths = listOf(fixedJsPath, jsPath).distinct()
                    for (path in candidatePaths) {
                        val fullUrl = "https://www.youtube.com$path"
                        val js = client.newCall(
                            Request.Builder().url(fullUrl).header("User-Agent", USER_AGENT_WEB).build()
                        ).execute().use { if (it.isSuccessful) it.body?.string() else null }
                        if (!js.isNullOrEmpty()) {
                            cachedPlayerUrl = fullUrl
                            cachedPlayerSource = js
                            val stsStr = Regex("""signatureTimestamp:(\d+)""").find(js)?.groupValues?.getOrNull(1)
                            val sts5 = stsStr?.take(5)?.toIntOrNull()
                            if (sts5 != null) {
                                cachedSignatureTimestamp = sts5
                                AppLogger.d(TAG, "Acquired 5-digit signatureTimestamp: $sts5 (raw=$stsStr, path=$path)")
                                appContext?.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)?.edit()
                                    ?.putString("player_url", fullUrl)
                                    ?.putInt("sts", sts5)
                                    ?.putLong("saved_at", System.currentTimeMillis())
                                    ?.apply()
                            }
                            return Pair(fullUrl, js)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to fetch player script (${e.message})")
        }
        return null
    }

    private fun getSignatureTimestamp(): Int {
        cachedSignatureTimestamp?.let { return it }
        ensurePlayerData()
        return cachedSignatureTimestamp ?: 20793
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
                        appContext?.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)?.edit()
                            ?.putString("visitor_data", visitorData)
                            ?.putLong("saved_at", System.currentTimeMillis())
                            ?.apply()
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
        val cascade = getClientCascade().filterNot {
            excludedClients.contains(it.displayName) || excludedClients.contains(it.clientName)
        }
        AppLogger.d(TAG, "Extracting stream for [$youtubeId] (isAudioOnly=$isAudioOnly, targetQuality=$targetQuality, ${cascade.size}-tier cascade, excluded=$excludedClients)")

        for (config in cascade) {
            AppLogger.d(TAG, "Attempting extraction via client [${config.displayName}] for [$youtubeId]...")
            net.sn.fetchplayer.util.BootStatusTracker.report(
                "CLIENT CASCADE • ${config.displayName}",
                "Knocking on ${config.displayName} for [$youtubeId]..."
            )
            val poToken = if (config.displayName in setOf("TV_DOWNGRADED", "TV_SAMSUNG", "MWEB", "WEB_SAFARI")) {
                PoTokenManager.getPoToken(if (config.displayName.startsWith("TV")) (visitorData ?: youtubeId) else youtubeId)
            } else null

            val result = queryInnerTubePlayer(
                youtubeId = youtubeId,
                config = config,
                visitorData = visitorData,
                poToken = poToken,
                isAudioOnly = isAudioOnly,
                targetQuality = targetQuality
            )

            if (result != null) {
                if (verifyStreamPlayable(result.url, config.userAgent, config.referer)) {
                    AppLogger.d(TAG, "SUCCESS [${config.displayName}] resolved playable stream for [$youtubeId]")
                    return@withContext result.copy(sourceClient = config.displayName)
                } else {
                    AppLogger.w(TAG, "Rejected [${config.displayName}] stream for [$youtubeId] (HTTP probe failed / 403)")
                }
            }
        }

        AppLogger.e(TAG, "All ${cascade.size} InnerTube client extraction attempts failed for [$youtubeId]")
        return@withContext null
    }

    fun verifyStreamPlayable(
        url: String,
        userAgent: String = USER_AGENT_ANDROID,
        referer: String? = "https://www.youtube.com/"
    ): Boolean {
        return try {
            // Use an unbounded GET (matching ExoPlayer's DefaultHttpDataSource) so 403-gated CDN URLs are caught immediately
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
            if (!referer.isNullOrEmpty()) {
                reqBuilder.header("Origin", "https://www.youtube.com")
                reqBuilder.header("Referer", referer)
            }
            probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                resp.isSuccessful || resp.code == 206
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Stream probe error: ${e.message}")
            false
        }
    }

    suspend fun resolveCastHlsUrl(youtubeId: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val visitorData = getVisitorData()
        val hlsClients = getClientCascade().filter { it.displayName == "VISIONOS" || it.displayName == "IOS" }
        for (config in hlsClients) {
            val res = queryInnerTubePlayer(
                youtubeId = youtubeId,
                config = config,
                visitorData = visitorData,
                poToken = null,
                isAudioOnly = false,
                targetQuality = "auto",
                preferHls = true
            )
            if (res != null && res.url.contains(".m3u8")) {
                AppLogger.d(TAG, "Resolved Cast HLS [${config.displayName}] for [$youtubeId]")
                return@withContext Pair(res.url, config.displayName)
            }
        }
        null
    }

    private suspend fun queryInnerTubePlayer(
        youtubeId: String,
        config: ClientConfig,
        visitorData: String?,
        poToken: String?,
        isAudioOnly: Boolean,
        targetQuality: String,
        preferHls: Boolean = false
    ): ExtractedStream? {
        val clientName = config.clientName
        val clientVersion = config.clientVersion
        val userAgent = config.userAgent
        val isAndroid = clientName == "ANDROID"
        try {
            val clientObj = JsonObject().apply {
                addProperty("clientName", clientName)
                addProperty("clientVersion", clientVersion)
                if (!isAndroid) {
                    addProperty("clientScreen", "WATCH")
                    addProperty("userAgent", userAgent)
                }
                addProperty("hl", "en")
                addProperty("gl", "US")
                when (clientName) {
                    "iOS" -> {
                        addProperty("deviceMake", "Apple")
                        addProperty("deviceModel", "iPhone16,2")
                        addProperty("osName", "iPhone")
                        addProperty("osVersion", "18.3.2.22D82")
                    }
                    "VISIONOS" -> {
                        addProperty("deviceMake", "Apple")
                        addProperty("deviceModel", "RealityDevice17,1")
                        addProperty("osName", "visionOS")
                        addProperty("osVersion", "2.2")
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

            val isTv = clientName.startsWith("TV")
            val sts = if (isTv || clientName == "WEB" || clientName == "MWEB") getSignatureTimestamp() else null

            val payload = JsonObject().apply {
                addProperty("videoId", youtubeId)
                if (!isAndroid) {
                    addProperty("racyCheckOk", true)
                    addProperty("contentCheckOk", true)
                }
                add("context", JsonObject().apply {
                    add("client", clientObj)
                    if (!isAndroid) {
                        add("user", JsonObject().apply {
                            addProperty("enableSafetyMode", false)
                            addProperty("lockedSafetyMode", false)
                        })
                    }
                })
                if (sts != null) {
                    add("playbackContext", JsonObject().apply {
                        add("contentPlaybackContext", JsonObject().apply {
                            addProperty("html5Preference", "HTML5_PREF_WANTS")
                            addProperty("lactMilliseconds", 60000)
                            addProperty("isInlinePlaybackNoAd", true)
                            addProperty("signatureTimestamp", sts)
                        })
                        add("devicePlaybackCapabilities", JsonObject().apply {
                            addProperty("supportsVp9Encoding", true)
                            addProperty("supportXhr", !isTv)
                        })
                    })
                }
                if (!poToken.isNullOrEmpty()) {
                    add("serviceIntegrityDimensions", JsonObject().apply {
                        addProperty("poToken", poToken)
                    })
                }
            }

            val requestBuilder = Request.Builder()
                .url(if (isAndroid) PLAYER_ENDPOINT else "$PLAYER_ENDPOINT?prettyPrint=false")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("User-Agent", userAgent)
                .header("Origin", "https://www.youtube.com")

            if (!isAndroid) {
                config.referer?.let { requestBuilder.header("Referer", it) }
                config.innerTubeClientId?.let { requestBuilder.header("X-YouTube-Client-Name", it) }
                requestBuilder.header("X-YouTube-Client-Version", clientVersion)
            }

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
                if (status == "LOGIN_REQUIRED") {
                    cachedVisitorData = null
                    appContext?.getSharedPreferences(CACHE_PREFS, android.content.Context.MODE_PRIVATE)?.edit()
                        ?.remove("visitor_data")?.apply()
                }
                return null
            }

            val streamingData = root.getAsJsonObject("streamingData") ?: return null
            if (preferHls) {
                val hlsUrl = streamingData.get("hlsManifestUrl")?.asString
                if (!hlsUrl.isNullOrEmpty()) {
                    return ExtractedStream(hlsUrl, sourceClient = config.displayName)
                }
            }

            // 1. Check formats array (combined video + audio)
            val formats = streamingData.getAsJsonArray("formats")
            if (formats != null && formats.size() > 0 && !isAudioOnly) {
                // Pass 1: Try matching requested targetQuality (e.g. 1080, 720, 480, 360, 2160/4k)
                if (targetQuality != "auto") {
                    val searchToken = if (targetQuality == "4k") "2160" else targetQuality
                    for (i in 0 until formats.size()) {
                        val fmt = formats.get(i).asJsonObject
                        val quality = fmt.get("qualityLabel")?.asString ?: ""
                        if (hasPlayableSource(fmt) && quality.contains(searchToken)) {
                            val resolved = resolveFormatUrl(fmt, youtubeId, poToken)
                            if (!resolved.isNullOrEmpty()) {
                                val itag = fmt.get("itag")?.asInt ?: 0
                                AppLogger.d(TAG, "Selected targetQuality [$targetQuality] format itag=$itag ($quality) for [$youtubeId]")
                                return ExtractedStream(resolved)
                            }
                        }
                    }
                }

                // Pass 2: Prefer 720p HD (itag 22) in combined formats
                for (i in 0 until formats.size()) {
                    val fmt = formats.get(i).asJsonObject
                    val itag = fmt.get("itag")?.asInt ?: 0
                    val quality = fmt.get("qualityLabel")?.asString ?: ""
                    if (hasPlayableSource(fmt) && (itag == 22 || quality.contains("720"))) {
                        val resolved = resolveFormatUrl(fmt, youtubeId, poToken)
                        if (!resolved.isNullOrEmpty()) {
                            AppLogger.d(TAG, "Selected 720p HD format itag=$itag for [$youtubeId]")
                            return ExtractedStream(resolved)
                        }
                    }
                }
            }

            // 2. Check adaptiveFormats array (skip video adaptiveFormats on ANDROID client since they 403 without DroidGuard PoToken)
            val adaptiveFormats = streamingData.getAsJsonArray("adaptiveFormats")
            if (adaptiveFormats != null && adaptiveFormats.size() > 0 && (isAudioOnly || clientName != "ANDROID")) {
                // Find best adaptive audio (prefer audio/mp4 itag 140 for maximum Android/ExoPlayer compatibility)
                var bestAudioFmt: JsonObject? = null
                for (i in 0 until adaptiveFormats.size()) {
                    val fmt = adaptiveFormats.get(i).asJsonObject
                    val mimeType = fmt.get("mimeType")?.asString ?: ""
                    val itag = fmt.get("itag")?.asInt ?: 0
                    if (hasPlayableSource(fmt) && mimeType.contains("audio/")) {
                        if (itag == 140 || (bestAudioFmt == null && mimeType.contains("audio/mp4"))) {
                            bestAudioFmt = fmt
                            if (itag == 140) break
                        } else if (bestAudioFmt == null) {
                            bestAudioFmt = fmt
                        }
                    }
                }

                if (isAudioOnly) {
                    val bestAudioUrl = bestAudioFmt?.let { resolveFormatUrl(it, youtubeId, poToken) }
                    if (!bestAudioUrl.isNullOrEmpty()) {
                        AppLogger.d(TAG, "Selected adaptive audio stream for [$youtubeId]")
                        return ExtractedStream(bestAudioUrl)
                    }
                } else {
                    var selectedVideoFmt: JsonObject? = null

                    // Pass 1 for Video mode: Match requested targetQuality if set (prefer video/mp4, fallback to video/webm e.g. 4K VP9)
                    if (targetQuality != "auto") {
                        val searchToken = if (targetQuality == "4k") "2160" else targetQuality
                        for (mimePref in listOf("video/mp4", "video/webm")) {
                            for (i in 0 until adaptiveFormats.size()) {
                                val fmt = adaptiveFormats.get(i).asJsonObject
                                val mimeType = fmt.get("mimeType")?.asString ?: ""
                                val quality = fmt.get("qualityLabel")?.asString ?: ""
                                if (hasPlayableSource(fmt) && mimeType.contains(mimePref) && quality.contains(searchToken)) {
                                    selectedVideoFmt = fmt
                                    break
                                }
                            }
                            if (selectedVideoFmt != null) break
                        }
                    }

                    // Pass 2 for Video mode: Prefer 720p HD first for instant zapping, then 1080p adaptive video/mp4 format
                    if (selectedVideoFmt == null) {
                        for (preferredQuality in listOf("720", "1080")) {
                            for (i in 0 until adaptiveFormats.size()) {
                                val fmt = adaptiveFormats.get(i).asJsonObject
                                val mimeType = fmt.get("mimeType")?.asString ?: ""
                                val quality = fmt.get("qualityLabel")?.asString ?: ""
                                if (hasPlayableSource(fmt) && mimeType.contains("video/mp4") && quality.contains(preferredQuality)) {
                                    selectedVideoFmt = fmt
                                    AppLogger.d(TAG, "Selected adaptive $preferredQuality format for [$youtubeId]")
                                    break
                                }
                            }
                            if (selectedVideoFmt != null) break
                        }
                    }

                    // Pass 3 for Video mode: Any valid adaptive video format
                    if (selectedVideoFmt == null) {
                        for (i in 0 until adaptiveFormats.size()) {
                            val fmt = adaptiveFormats.get(i).asJsonObject
                            val mimeType = fmt.get("mimeType")?.asString ?: ""
                            if (hasPlayableSource(fmt) && mimeType.contains("video/")) {
                                selectedVideoFmt = fmt
                                break
                            }
                        }
                    }

                    val selectedVideoUrl = selectedVideoFmt?.let { resolveFormatUrl(it, youtubeId, poToken) }
                    if (!selectedVideoUrl.isNullOrEmpty()) {
                        val bestAudioUrl = bestAudioFmt?.let { resolveFormatUrl(it, youtubeId, poToken) }
                        var muxedUrl: String? = null
                        if (!isAudioOnly && formats != null && formats.size() > 0) {
                            var fallbackFmt: com.google.gson.JsonObject? = null
                            for (i in 0 until formats.size()) {
                                val fmt = formats.get(i).asJsonObject
                                if (!hasPlayableSource(fmt)) continue
                                val itag = fmt.get("itag")?.asInt ?: 0
                                val mime = fmt.get("mimeType")?.asString ?: ""
                                if (itag == 22) {
                                    fallbackFmt = fmt
                                    break
                                } else if (itag == 18 || (fallbackFmt == null && mime.contains("video/mp4"))) {
                                    fallbackFmt = fmt
                                }
                            }
                            muxedUrl = fallbackFmt?.let { resolveFormatUrl(it, youtubeId, poToken) }
                        }
                        AppLogger.d(TAG, "Selected adaptive video + companion audio (hasAudio=${bestAudioUrl != null}, hasMuxed=${muxedUrl != null}) for [$youtubeId]")
                        return ExtractedStream(selectedVideoUrl, bestAudioUrl, muxedVideoUrl = muxedUrl)
                    }
                }
            }

            // Fallback to low-res combined format (e.g. itag 18 / 360p) only if adaptiveFormats yielded nothing
            if (formats != null && formats.size() > 0) {
                for (i in 0 until formats.size()) {
                    val fmt = formats.get(i).asJsonObject
                    if (hasPlayableSource(fmt)) {
                        val resolved = resolveFormatUrl(fmt, youtubeId, poToken)
                        if (!resolved.isNullOrEmpty()) {
                            val itag = fmt.get("itag")?.asInt ?: 0
                            val quality = fmt.get("qualityLabel")?.asString ?: ""
                            AppLogger.d(TAG, "Selected fallback format itag=$itag ($quality) for [$youtubeId]")
                            return ExtractedStream(resolved)
                        }
                    }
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

    private fun hasPlayableSource(fmt: JsonObject): Boolean {
        return !fmt.get("url")?.asString.isNullOrEmpty() ||
            !fmt.get("signatureCipher")?.asString.isNullOrEmpty() ||
            !fmt.get("cipher")?.asString.isNullOrEmpty()
    }

    private suspend fun resolveFormatUrl(fmt: JsonObject, youtubeId: String, poToken: String?): String? {
        val directUrl = fmt.get("url")?.asString
        var baseUrl: String
        var rawSig: String? = null
        var sp = "signature"

        if (!directUrl.isNullOrEmpty()) {
            baseUrl = directUrl
        } else {
            val rawCipher = fmt.get("signatureCipher")?.asString ?: fmt.get("cipher")?.asString
            if (rawCipher.isNullOrEmpty()) return null

            val params = rawCipher.split("&").mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null
                else URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(part.substring(idx + 1), "UTF-8")
            }.toMap()

            baseUrl = params["url"] ?: return null
            rawSig = params["s"]
            sp = params["sp"] ?: "signature"
        }

        val nMatch = Regex("""([?&]n=)([^&]+)""").find(baseUrl)
        val rawN = nMatch?.groupValues?.getOrNull(2)?.let { URLDecoder.decode(it, "UTF-8") }

        if (!rawSig.isNullOrEmpty() || !rawN.isNullOrEmpty()) {
            val playerData = ensurePlayerData()
            if (playerData == null) {
                if (!rawSig.isNullOrEmpty()) return null
            } else {
                val solved = SmartTubeJsSolver.solve(
                    playerUrl = playerData.first,
                    playerSource = playerData.second,
                    nParams = if (!rawN.isNullOrEmpty()) listOf(rawN) else emptyList(),
                    sParams = if (!rawSig.isNullOrEmpty()) listOf(rawSig) else emptyList()
                )
                if (!rawSig.isNullOrEmpty()) {
                    val decryptedSig = solved?.sigMap?.get(rawSig)
                    if (decryptedSig.isNullOrEmpty()) {
                        AppLogger.w(TAG, "SmartTubeJsSolver failed to decrypt signature for [$youtubeId]")
                        return null
                    }
                    val sep = if (baseUrl.contains("?")) "&" else "?"
                    baseUrl = "$baseUrl$sep$sp=${URLEncoder.encode(decryptedSig, "UTF-8")}"
                }
                if (!rawN.isNullOrEmpty()) {
                    val decryptedN = solved?.nMap?.get(rawN)
                    if (!decryptedN.isNullOrEmpty()) {
                        baseUrl = baseUrl.replaceFirst(
                            Regex("""([?&]n=)([^&]+)"""),
                            "$1${URLEncoder.encode(decryptedN, "UTF-8")}"
                        )
                    }
                }
            }
        }

        if (!poToken.isNullOrEmpty() && !baseUrl.contains("pot=")) {
            val sep = if (baseUrl.contains("?")) "&" else "?"
            baseUrl = "$baseUrl${sep}pot=${URLEncoder.encode(poToken, "UTF-8")}"
        }

        return baseUrl
    }
}
