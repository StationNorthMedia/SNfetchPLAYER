package net.sn.fetchplayer.extractor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.sn.fetchplayer.util.AppLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Generates YouTube BotGuard Proof-of-Origin (PoToken) credentials locally on-device
 * using a hidden WebView running po_token2.html (modeled after SmartTube's PoTokenWebView4).
 */
object PoTokenManager {

    private const val TAG = "PoTokenManager"
    private const val JS_INTERFACE = "SNPoTokenBridge"
    private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
    private const val WAA_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
    private const val GENERATE_IT_URL =
        "https://jnn-pa.googleapis.com/\$rpc/google.internal.waa.v1.Waa/GenerateIT"
    private const val WEB_USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val MAX_TRUSTED_POT_LENGTH = 256

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val PROTOBUF_MEDIA_TYPE = "application/json+protobuf; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private var appContext: Context? = null
    private val initMutex = Mutex()
    private val mintMutex = Mutex()

    private var webView: WebView? = null
    private var isInitialized = false
    private var expirationMs: Long = 0L
    private var lastFailureMs: Long = 0L
    private const val FAILURE_COOLDOWN_MS = 10_000L

    private var initDeferred: CompletableDeferred<Boolean>? = null
    private val pendingMints = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val tokenCache = ConcurrentHashMap<String, String>()

    private const val PREFS_NAME = "sn_potoken_cache"
    private const val KEY_BINDING = "binding_id"
    private const val KEY_TOKEN = "po_token"
    private const val KEY_SAVED_AT = "saved_at"
    private const val DISK_CACHE_TTL_MS = 2L * 3600L * 1000L

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        SmartTubeJsSolver.init(ctx)
        loadPersistedToken(ctx)
    }

    private fun loadPersistedToken(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedAt = prefs.getLong(KEY_SAVED_AT, 0L)
            if (System.currentTimeMillis() - savedAt < DISK_CACHE_TTL_MS) {
                val b = prefs.getString(KEY_BINDING, null)
                val t = prefs.getString(KEY_TOKEN, null)
                if (!b.isNullOrBlank() && !t.isNullOrBlank()) {
                    tokenCache[b] = t
                    AppLogger.d(TAG, "Restored cached PoToken (len=${t.length}) for fast startup")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistToken(context: Context, bindingId: String, token: String) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_BINDING, bindingId)
                .putString(KEY_TOKEN, token)
                .putLong(KEY_SAVED_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Throwable) {
        }
    }

    suspend fun prewarm(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureInitialized(ctx)
    }

    suspend fun getPoToken(bindingId: String): String? {
        if (bindingId.isBlank()) return null
        val ctx = appContext ?: return null

        tokenCache[bindingId]?.let { cached ->
            return cached
        }

        val ready = ensureInitialized(ctx)
        if (!ready) return null

        tokenCache[bindingId]?.let { return it }

        return mintMutex.withLock {
            tokenCache[bindingId]?.let { return@withLock it }
            for (attempt in 1..3) {
                val pot = mintPoTokenOnce(bindingId)
                if (!pot.isNullOrEmpty()) {
                    if (pot.length <= MAX_TRUSTED_POT_LENGTH || attempt == 3) {
                        tokenCache[bindingId] = pot
                        persistToken(ctx, bindingId, pot)
                        AppLogger.d(TAG, "Minted PoToken (len=${pot.length}, attempt=$attempt) for binding=${bindingId.take(16)}...")
                        return@withLock pot
                    } else {
                        AppLogger.w(TAG, "PoToken length ${pot.length} > $MAX_TRUSTED_POT_LENGTH (attempt $attempt), retrying...")
                    }
                }
            }
            null
        }
    }

    private suspend fun ensureInitialized(context: Context): Boolean {
        val now = System.currentTimeMillis()
        if (isInitialized && now < expirationMs && webView != null) {
            return true
        }
        if (lastFailureMs > 0L && (now - lastFailureMs) < FAILURE_COOLDOWN_MS) {
            AppLogger.d(TAG, "Skipping PoToken WebView init (in failure cooldown)")
            return false
        }
        return initMutex.withLock {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val lockNow = System.currentTimeMillis()
                if (isInitialized && lockNow < expirationMs && webView != null) {
                    return@withContext true
                }
                if (lastFailureMs > 0L && (lockNow - lastFailureMs) < FAILURE_COOLDOWN_MS) {
                    return@withContext false
                }
                destroyWebView()
                tokenCache.clear()

                val deferred = CompletableDeferred<Boolean>()
                initDeferred = deferred

                try {
                    net.sn.fetchplayer.util.BootStatusTracker.report(
                        "BOTGUARD MINT",
                        "Minting royal PoToken credentials..."
                    )
                    val html = context.assets.open("potoken/po_token2.html").bufferedReader().use { it.readText() }
                    withContext(Dispatchers.Main) {
                        setupWebViewAndLoad(context, html)
                    }
                    val ok = withTimeoutOrNull(6_000L) { deferred.await() } ?: false
                    isInitialized = ok
                    if (!ok) {
                        lastFailureMs = System.currentTimeMillis()
                        AppLogger.w(TAG, "PoToken WebView initialization timed out or failed")
                        net.sn.fetchplayer.util.BootStatusTracker.report(
                            "BOTGUARD TIMEOUT",
                            "PoToken WebView took too long — proceeding without...",
                            isWarning = true
                        )
                        destroyWebView()
                    } else {
                        lastFailureMs = 0L
                    }
                    ok
                } catch (e: Throwable) {
                    lastFailureMs = System.currentTimeMillis()
                    AppLogger.e(TAG, "Failed to initialize PoToken WebView: ${e.message}")
                    destroyWebView()
                    false
                } finally {
                    initDeferred = null
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViewAndLoad(context: Context, html: String) {
        val wv = WebView(context)
        webView = wv
        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.userAgentString = WEB_USER_AGENT
        settings.blockNetworkLoads = true
        wv.onResume()
        wv.resumeTimers()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                settings.safeBrowsingEnabled = false
            } catch (_: Throwable) {
            }
        }

        wv.addJavascriptInterface(Bridge(), JS_INTERFACE)

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                AppLogger.d(TAG, "WebView console [${m.messageLevel()}]: ${m.message()}")
                if (m.message().contains("Uncaught")) {
                    initDeferred?.complete(false)
                }
                return super.onConsoleMessage(m)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(
                    "if (!window.__bgStarted) { window.__bgStarted = true; $JS_INTERFACE.downloadAndRunBotguard(); }",
                    null
                )
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                AppLogger.e(TAG, "WebView renderer gone")
                isInitialized = false
                initDeferred?.complete(false)
                destroyWebView()
                return true
            }
        }

        val injectedHtml = html.replaceFirst(
            "</script>",
            "\nwindow.__bgStarted = true;\n$JS_INTERFACE.downloadAndRunBotguard();\n</script>"
        )
        wv.loadDataWithBaseURL("https://www.youtube.com", injectedHtml, "text/html", "utf-8", null)
    }

    private suspend fun mintPoTokenOnce(bindingId: String): String? {
        val wv = webView ?: return null
        val deferred = CompletableDeferred<String?>()
        pendingMints[bindingId] = deferred

        val bytes = bindingId.toByteArray(Charsets.UTF_8)
        val u8Literal = bytes.joinToString(prefix = "[", postfix = "]") { (it.toInt() and 0xFF).toString() }
        val escapedId = bindingId.replace("\\", "\\\\").replace("\"", "\\\"")

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(
                """try {
                    var poTokenU8 = obtainPoToken($u8Literal);
                    var poTokenU8String = "";
                    for (var i = 0; i < poTokenU8.length; i++) {
                        if (i !== 0) poTokenU8String += ",";
                        poTokenU8String += poTokenU8[i];
                    }
                    $JS_INTERFACE.onObtainPoTokenResult("$escapedId", poTokenU8String);
                } catch (error) {
                    $JS_INTERFACE.onObtainPoTokenError("$escapedId", String(error));
                }""".trimIndent(),
                null
            )
        }

        return try {
            withTimeoutOrNull(10_000L) { deferred.await() }
        } finally {
            pendingMints.remove(bindingId)
        }
    }

    private fun destroyWebView() {
        isInitialized = false
        val wv = webView ?: return
        webView = null
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    wv.stopLoading()
                    wv.destroy()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private class Bridge {
        @JavascriptInterface
        fun downloadAndRunBotguard() {
            Thread {
                try {
                    val (challengeJson, ytcfg) = fetchHomepageChallenge() ?: fetchLegacyChallenge() ?: run {
                        initDeferred?.complete(false)
                        return@Thread
                    }
                    val wv = webView ?: run {
                        initDeferred?.complete(false)
                        return@Thread
                    }
                    AppLogger.d(TAG, "Posting runBotGuard to WebView (challengeLen=${challengeJson.length}, hasYtcfg=${ytcfg != null})")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        AppLogger.d(TAG, "Inside mainHandler.post, calling evaluateJavascript...")
                        val ytcfgSetup = if (ytcfg != null) "yt = { config_: $ytcfg };" else ""
                        wv.evaluateJavascript(
                            """try {
                                console.log("BG step 1: typeof runBotGuard=" + typeof runBotGuard);
                                $ytcfgSetup
                                console.log("BG step 2: calling runBotGuard");
                                runBotGuard($challengeJson).then(function(result) {
                                    console.log("BG step 3: runBotGuard resolved");
                                    webPoSignalOutput = result.webPoSignalOutput;
                                    if (!webPoSignalOutput || !webPoSignalOutput.length) {
                                        $JS_INTERFACE.onJsInitializationError("webPoSignalOutput is empty");
                                    } else {
                                        $JS_INTERFACE.onRunBotguardResult(result.botguardResponse);
                                    }
                                }, function(error) {
                                    $JS_INTERFACE.onJsInitializationError(String(error));
                                });
                            } catch (error) {
                                $JS_INTERFACE.onJsInitializationError(String(error));
                            }""".trimIndent()
                        ) { res -> AppLogger.d(TAG, "evaluateJavascript callback: $res") }
                    }
                } catch (e: Throwable) {
                    AppLogger.e(TAG, "downloadAndRunBotguard failed: ${e.message}")
                    initDeferred?.complete(false)
                }
            }.start()
        }

        @JavascriptInterface
        fun onRunBotguardResult(botguardResponse: String) {
            Thread {
                try {
                    val bodyStr = """["$REQUEST_KEY","$botguardResponse"]"""
                    val req = Request.Builder()
                        .url(GENERATE_IT_URL)
                        .post(bodyStr.toRequestBody(PROTOBUF_MEDIA_TYPE))
                        .header("User-Agent", WEB_USER_AGENT)
                        .header("Accept", "application/json")
                        .header("X-Goog-Api-Key", WAA_API_KEY)
                        .header("Origin", "https://www.youtube.com")
                        .header("Referer", "https://www.youtube.com/")
                        .build()

                    val respStr = httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string()
                        if (!resp.isSuccessful) {
                            AppLogger.e(TAG, "GenerateIT HTTP ${resp.code}: ${body?.take(200)}")
                            null
                        } else {
                            body
                        }
                    }
                    if (respStr.isNullOrEmpty()) {
                        AppLogger.e(TAG, "GenerateIT returned empty response")
                        initDeferred?.complete(false)
                        return@Thread
                    }

                    val arr = JsonParser.parseString(respStr).asJsonArray
                    if (arr.size() == 0 || arr.get(0).isJsonNull) {
                        AppLogger.e(TAG, "GenerateIT returned null integrity token: ${respStr.take(120)}")
                        initDeferred?.complete(false)
                        return@Thread
                    }
                    val integrityToken = arr.get(0).asString
                    val ttlSecs = if (arr.size() > 1 && !arr.get(1).isJsonNull) arr.get(1).asLong else 3600L
                    expirationMs = System.currentTimeMillis() + ((ttlSecs - 600L).coerceAtLeast(300L) * 1000L)

                    val quotedToken = Gson().toJson(integrityToken)
                    val wv = webView ?: run {
                        initDeferred?.complete(false)
                        return@Thread
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        wv.evaluateJavascript(
                            """try {
                                var getMinter = webPoSignalOutput[0];
                                mintCallback = getMinter($quotedToken);
                                if (typeof mintCallback === 'undefined') {
                                    $JS_INTERFACE.onJsInitializationError("mintCallback is undefined");
                                } else {
                                    $JS_INTERFACE.onJsInitializationDone($ttlSecs);
                                }
                                webPoSignalOutput = null;
                            } catch (error) {
                                $JS_INTERFACE.onJsInitializationError(String(error));
                            }""".trimIndent(),
                            null
                        )
                    }
                } catch (e: Throwable) {
                    AppLogger.e(TAG, "onRunBotguardResult failed: ${e.message}")
                    initDeferred?.complete(false)
                }
            }.start()
        }

        @JavascriptInterface
        fun onJsInitializationDone(ttlSecs: Long) {
            AppLogger.d(TAG, "PoToken WebView initialized successfully (TTL=${ttlSecs}s)")
            initDeferred?.complete(true)
        }

        @JavascriptInterface
        fun onJsInitializationError(error: String) {
            AppLogger.e(TAG, "PoToken JS init error: $error")
            initDeferred?.complete(false)
        }

        @JavascriptInterface
        fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
            val bytes = poTokenU8.split(",").mapNotNull { it.trim().toIntOrNull()?.toByte() }.toByteArray()
            val pot = Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
            pendingMints.remove(identifier)?.complete(pot)
        }

        @JavascriptInterface
        fun onObtainPoTokenError(identifier: String, error: String) {
            AppLogger.e(TAG, "onObtainPoTokenError [$identifier]: $error")
            pendingMints.remove(identifier)?.complete(null)
        }
    }

    private fun fetchHomepageChallenge(): Pair<String, String?>? {
        return try {
            val req = Request.Builder()
                .url("https://www.youtube.com")
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept", "*/*")
                .header("Accept-Language", "en-US,en;q=0.7")
                .build()

            val html = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            } ?: return null

            val ytcfgMatcher = Pattern.compile("""ytcfg\.set\((\{.+?\})\);""", Pattern.DOTALL).matcher(html)
            val ytcfg = if (ytcfgMatcher.find()) ytcfgMatcher.group(1) else null

            val attMatcher = Pattern.compile("""window\.ytAtN\(\s*(\{[\s\S]*?\})\s*\)""").matcher(html)
            if (!attMatcher.find()) return null

            val loose = attMatcher.group(1) ?: return null
            val rMatch = Pattern.compile("""['"]?R['"]?\s*:\s*'((?:[^'\\]|\\.)*)'""").matcher(loose)
            if (!rMatch.find()) return null

            val hexRegex = Regex("""\\x([0-9a-fA-F]{2})""")
            val rawChallenge = hexRegex.replace(rMatch.group(1)!!) { mr ->
                mr.groupValues[1].toInt(16).toChar().toString()
            }
                .replace("""\'""", "'")
                .replace("""\\""", "\\")
            if (!rawChallenge.contains("bgChallenge") || !rawChallenge.contains("interpreterUrl")) return null

            val root = JsonParser.parseString(rawChallenge).asJsonObject
            val bg = root.getAsJsonObject("bgChallenge") ?: return null
            val interpreterUrl = bg.getAsJsonObject("interpreterUrl")
                ?.get("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue")?.asString ?: return null

            val scriptReq = Request.Builder()
                .url("https:$interpreterUrl")
                .header("User-Agent", WEB_USER_AGENT)
                .build()
            val scriptBody = httpClient.newCall(scriptReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            } ?: return null

            val out = JsonObject().apply {
                add("interpreterJavascript", JsonObject().apply {
                    addProperty("privateDoNotAccessOrElseSafeScriptWrappedValue", scriptBody)
                    addProperty("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", interpreterUrl)
                })
                addProperty("interpreterHash", bg.get("interpreterHash")?.asString)
                addProperty("program", bg.get("program")?.asString)
                addProperty("globalName", bg.get("globalName")?.asString)
                addProperty("clientExperimentsStateBlob", bg.get("clientExperimentsStateBlob")?.asString)
            }
            AppLogger.d(TAG, "Fetched BotGuard challenge from YouTube homepage")
            Pair(out.toString(), ytcfg)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Homepage challenge fetch failed: ${e.message}")
            null
        }
    }

    private fun fetchLegacyChallenge(): Pair<String, String?>? {
        return try {
            val payload = """{"context":{"client":{"clientName":"WEB","clientVersion":"2.20260920.00.00"}},"engagementType":"ENGAGEMENT_TYPE_UNBOUND"}"""
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/att/get?prettyPrint=false")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .header("User-Agent", WEB_USER_AGENT)
                .build()

            val respBody = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            } ?: return null

            val root = JsonParser.parseString(respBody).asJsonObject
            val bg = root.getAsJsonObject("bgChallenge") ?: return null
            val interpreterUrl = bg.getAsJsonObject("interpreterUrl")
                ?.get("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue")?.asString

            val scriptBody = if (!interpreterUrl.isNullOrEmpty()) {
                val scriptReq = Request.Builder().url("https:$interpreterUrl").header("User-Agent", WEB_USER_AGENT).build()
                httpClient.newCall(scriptReq).execute().use { it.body?.string() }
            } else null

            val out = JsonObject().apply {
                add("interpreterJavascript", JsonObject().apply {
                    addProperty("privateDoNotAccessOrElseSafeScriptWrappedValue", scriptBody)
                    addProperty("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", interpreterUrl)
                })
                addProperty("interpreterHash", bg.get("interpreterHash")?.asString)
                addProperty("program", bg.get("program")?.asString)
                addProperty("globalName", bg.get("globalName")?.asString)
                addProperty("clientExperimentsStateBlob", bg.get("clientExperimentsStateBlob")?.asString)
            }
            AppLogger.d(TAG, "Fetched BotGuard challenge from /att/get fallback")
            Pair(out.toString(), null)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Legacy /att/get challenge fetch failed: ${e.message}")
            null
        }
    }
}
