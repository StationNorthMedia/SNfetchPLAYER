package net.sn.fetchplayer.extractor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.sn.fetchplayer.util.AppLogger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local YouTube n-parameter and signatureCipher JS solver modeled after SmartTube's
 * V8ChallengeProvider (yt-dlp ejs + meriyah + astring), running inside Android's native
 * V8 WebView engine without requiring extra native J2V8 binaries.
 */
object SmartTubeJsSolver {

    private const val TAG = "SmartTubeJsSolver"
    private const val JS_INTERFACE = "SNJsSolverBridge"
    private const val FAILURE_COOLDOWN_MS = 120_000L
    @Volatile
    private var lastFailureMs: Long = 0L

    private const val SOLVE_FUNCTION_SCRIPT = """
        self.webSolverFactory = null;
        self.webSolveLoaded = function (requests) {
            if (!self.webSolverFactory) {
                return { type: 'error', error: 'webSolverFactory not initialized' };
            }
            var solvers = { n: null, sig: null };
            self.webSolverFactory(solvers);
            var responses = requests.map(function (request) {
                if (request.type !== 'n' && request.type !== 'sig') {
                    return { type: 'error', error: 'Unknown request type: ' + request.type };
                }
                var solver = solvers[request.type];
                if (!solver) {
                    return { type: 'error', error: 'Failed to extract ' + request.type + ' function' };
                }
                try {
                    var data = {};
                    for (var i = 0; i < request.challenges.length; i++) {
                        data[request.challenges[i]] = solver(request.challenges[i]);
                    }
                    return { type: 'result', data: data };
                } catch (error) {
                    return { type: 'error', error: error instanceof Error ? error.message : String(error) };
                }
            });
            return { type: 'result', responses: responses };
        };
    """

    data class SolveResult(
        val nMap: Map<String, String>,
        val sigMap: Map<String, String>
    )

    private var appContext: Context? = null
    private val solverMutex = Mutex()
    private var webView: WebView? = null
    private var loadedPlayerUrl: String? = null

    @Volatile
    private var currentPlayerSource: String = ""

    @Volatile
    private var currentPreprocessed: String = ""

    private var initDeferred: CompletableDeferred<Boolean>? = null
    private val pendingSolves = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private val reqCounter = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson = Gson()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    suspend fun solve(
        playerUrl: String,
        playerSource: String,
        nParams: List<String> = emptyList(),
        sParams: List<String> = emptyList()
    ): SolveResult? {
        if (nParams.isEmpty() && sParams.isEmpty()) return SolveResult(emptyMap(), emptyMap())
        val ctx = appContext ?: return null

        return solverMutex.withLock {
            val ready = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                ensurePlayerLoaded(ctx, playerUrl, playerSource)
            }
            if (!ready) return@withLock null

            val requests = mutableListOf<Map<String, Any>>()
            if (nParams.isNotEmpty()) {
                requests.add(mapOf("type" to "n", "challenges" to nParams.distinct()))
            }
            if (sParams.isNotEmpty()) {
                requests.add(mapOf("type" to "sig", "challenges" to sParams.distinct()))
            }

            val reqId = reqCounter.incrementAndGet().toString()
            val deferred = CompletableDeferred<String?>()
            pendingSolves[reqId] = deferred

            val requestsJson = gson.toJson(requests)
            mainHandler.post {
                val wv = webView
                if (wv == null) {
                    pendingSolves.remove(reqId)?.complete(null)
                    return@post
                }
                wv.evaluateJavascript(
                    """try {
                        if (window.solverWorker) {
                            window.solverWorker.postMessage({ cmd: 'solve', reqId: "$reqId", requests: $requestsJson });
                        } else {
                            $JS_INTERFACE.onSolveError("$reqId", "solverWorker not initialized");
                        }
                    } catch (e) {
                        $JS_INTERFACE.onSolveError("$reqId", String(e));
                    }""".trimIndent(),
                    null
                )
            }

            val rawJson = try {
                withTimeoutOrNull(10_000L) { deferred.await() }
            } finally {
                pendingSolves.remove(reqId)
            } ?: return@withLock null

            parseSolveOutput(rawJson)
        }
    }

    private fun getCacheKey(playerUrl: String): String {
        return playerUrl.replace(Regex("[^a-zA-Z0-9._-]"), "_")
    }

    private fun loadCachedPreprocessed(context: Context, playerUrl: String): String? {
        return try {
            val file = File(context.cacheDir, "nsig_${getCacheKey(playerUrl)}.js")
            if (file.exists() && file.length() > 100) file.readText() else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveCachedPreprocessed(context: Context, playerUrl: String, preprocessed: String) {
        try {
            val file = File(context.cacheDir, "nsig_${getCacheKey(playerUrl)}.js")
            file.writeText(preprocessed)
        } catch (_: Throwable) {
        }
    }

    private suspend fun ensurePlayerLoaded(
        context: Context,
        playerUrl: String,
        playerSource: String
    ): Boolean {
        if (webView != null && loadedPlayerUrl == playerUrl) {
            return true
        }
        val now = System.currentTimeMillis()
        if (lastFailureMs > 0L && (now - lastFailureMs) < FAILURE_COOLDOWN_MS) {
            return false
        }

        destroyWebView()
        val cachedPreprocessed = loadCachedPreprocessed(context, playerUrl)
        currentPreprocessed = cachedPreprocessed ?: ""
        currentPlayerSource = if (cachedPreprocessed == null) playerSource else ""

        val deferred = CompletableDeferred<Boolean>()
        initDeferred = deferred

        return try {
            val workerBaseScript = buildString {
                append(SOLVE_FUNCTION_SCRIPT).append("\n")
                append("""
                    self.onmessage = function(ev) {
                        var msg = ev.data;
                        if (msg.cmd === 'init_cached') {
                            try {
                                self.webSolverFactory = new Function('_result', msg.prep);
                                self.postMessage({ cmd: 'ready', ok: true, err: '' });
                            } catch (e) {
                                self.postMessage({ cmd: 'ready', ok: false, err: String(e) });
                            }
                        } else if (msg.cmd === 'init_cold') {
                            try {
                                var out = jsc({ type: "player", player: msg.src, requests: [], output_preprocessed: true });
                                if (out && out.preprocessed_player) {
                                    self.webSolverFactory = new Function('_result', out.preprocessed_player);
                                    self.postMessage({ cmd: 'ready', ok: true, err: '', prep: out.preprocessed_player });
                                } else {
                                    self.postMessage({ cmd: 'ready', ok: false, err: JSON.stringify(out || "empty output") });
                                }
                            } catch (e) {
                                self.postMessage({ cmd: 'ready', ok: false, err: String(e) });
                            }
                        } else if (msg.cmd === 'solve') {
                            try {
                                var res = self.webSolveLoaded(msg.requests);
                                self.postMessage({ cmd: 'solved', reqId: msg.reqId, json: JSON.stringify(res) });
                            } catch (e) {
                                self.postMessage({ cmd: 'solve_err', reqId: msg.reqId, err: String(e) });
                            }
                        }
                    };
                """.trimIndent())
            }

            val html = """<!DOCTYPE html><html><head><script>
window.startSolverWorker = function(workerCode, initMsg) {
    var blob = new Blob([workerCode], { type: 'application/javascript' });
    var w = new Worker(URL.createObjectURL(blob));
    window.solverWorker = w;
    w.onmessage = function(ev) {
        var m = ev.data;
        if (m.cmd === 'ready') {
            if (m.ok && m.prep) {
                $JS_INTERFACE.savePreprocessed(m.prep);
            }
            $JS_INTERFACE.onPlayerReady(!!m.ok, m.err || '');
        } else if (m.cmd === 'solved') {
            $JS_INTERFACE.onSolveResult(m.reqId, m.json);
        } else if (m.cmd === 'solve_err') {
            $JS_INTERFACE.onSolveError(m.reqId, m.err);
        }
    };
    w.onerror = function(err) {
        $JS_INTERFACE.onPlayerReady(false, 'Worker error: ' + (err.message || err));
    };
    w.postMessage(initMsg);
};
</script></head><body></body></html>"""

            val setupScript = if (cachedPreprocessed != null) {
                android.util.Log.i(TAG, "Loading cached preprocessed EJS player for $playerUrl")
                net.sn.fetchplayer.util.BootStatusTracker.report(
                    "CIPHER LAB",
                    "Warming cached royal JS cipher..."
                )
                val polyfill = context.assets.open("nsigsolver/polyfill.js").bufferedReader().use { it.readText() }
                val workerCode = "$polyfill\n$workerBaseScript"
                """
                    var wc = ${gson.toJson(workerCode)};
                    var prep = $JS_INTERFACE.getCachedPreprocessed();
                    window.startSolverWorker(wc, { cmd: 'init_cached', prep: prep });
                """.trimIndent()
            } else {
                android.util.Log.i(TAG, "Cold-preprocessing EJS player (${playerSource.length} bytes) for $playerUrl...")
                net.sn.fetchplayer.util.BootStatusTracker.report(
                    "CIPHER LAB • FIRST LAUNCH",
                    "Forging the royal JS cipher (one-time setup — patience, darling)..."
                )
                val polyfill = context.assets.open("nsigsolver/polyfill.js").bufferedReader().use { it.readText() }
                val meriyah = context.assets.open("nsigsolver/meriyah-6.1.4.min.js").bufferedReader().use { it.readText() }
                val astring = context.assets.open("nsigsolver/astring-1.9.0.min.js").bufferedReader().use { it.readText() }
                val core = context.assets.open("nsigsolver/yt.solver.core.js").bufferedReader().use { it.readText() }
                val workerCode = "$polyfill\n$meriyah\n$astring\n$core\n$workerBaseScript"
                """
                    var wc = ${gson.toJson(workerCode)};
                    var src = $JS_INTERFACE.getPlayerSource();
                    window.startSolverWorker(wc, { cmd: 'init_cold', src: src });
                """.trimIndent()
            }

            withContext(Dispatchers.Main) {
                setupWebViewAndLoad(context, html, playerUrl, setupScript)
            }

            val timeoutMs = if (cachedPreprocessed != null) 15_000L else 40_000L
            val ok = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
            if (ok) {
                loadedPlayerUrl = playerUrl
                lastFailureMs = 0L
                android.util.Log.i(TAG, "SmartTube EJS solver ready for player: $playerUrl")
            } else {
                lastFailureMs = System.currentTimeMillis()
                android.util.Log.w(TAG, "SmartTube EJS solver failed/timed out after ${timeoutMs}ms for player: $playerUrl")
                net.sn.fetchplayer.util.BootStatusTracker.report(
                    "CIPHER BYPASS",
                    "WebView cipher stalled — pivoting to fallback route...",
                    isWarning = true
                )
                destroyWebView()
            }
            ok
        } catch (e: Throwable) {
            lastFailureMs = System.currentTimeMillis()
            AppLogger.e(TAG, "Failed to initialize SmartTubeJsSolver: ${e.message}")
            destroyWebView()
            false
        } finally {
            currentPlayerSource = ""
            currentPreprocessed = ""
            initDeferred = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViewAndLoad(
        context: Context,
        html: String,
        playerUrl: String,
        setupScript: String
    ) {
        val wv = WebView(context)
        webView = wv
        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.blockNetworkLoads = true
        wv.onResume()
        wv.resumeTimers()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                settings.safeBrowsingEnabled = false
            } catch (_: Throwable) {
            }
        }
        wv.addJavascriptInterface(Bridge(context, playerUrl), JS_INTERFACE)
        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    android.util.Log.e(TAG, "WebView JS error: ${m.message()}")
                }
                return super.onConsoleMessage(m)
            }
        }
        wv.webViewClient = object : WebViewClient() {
            private var triggered = false

            override fun onPageFinished(view: WebView?, url: String?) {
                if (triggered) return
                triggered = true
                android.util.Log.i(TAG, "onPageFinished, running setupScript (len=${setupScript.length})")
                mainHandler.post {
                    wv.evaluateJavascript(setupScript, null)
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                AppLogger.e(TAG, "WebView renderer gone")
                initDeferred?.complete(false)
                destroyWebView()
                return true
            }
        }
        wv.loadDataWithBaseURL("https://localhost/", html, "text/html", "utf-8", null)
    }

    private fun destroyWebView() {
        loadedPlayerUrl = null
        val wv = webView ?: return
        webView = null
        mainHandler.post {
            try {
                wv.stopLoading()
                wv.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    private fun parseSolveOutput(rawJson: String): SolveResult? {
        return try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            if (root.get("type")?.asString != "result") {
                AppLogger.w(TAG, "EJS solve error: ${root.get("error")?.asString}")
                return null
            }
            val responses = root.getAsJsonArray("responses") ?: return null
            val nMap = mutableMapOf<String, String>()
            val sigMap = mutableMapOf<String, String>()

            for (el in responses) {
                val obj = el.asJsonObject
                if (obj.get("type")?.asString != "result") {
                    AppLogger.w(TAG, "EJS sub-solve error: ${obj.get("error")?.asString}")
                    continue
                }
                val data = obj.getAsJsonObject("data") ?: continue
                for ((k, v) in data.entrySet()) {
                    if (v.isJsonPrimitive) {
                        nMap[k] = v.asString
                        sigMap[k] = v.asString
                    }
                }
            }
            SolveResult(nMap, sigMap)
        } catch (e: Throwable) {
            AppLogger.e(TAG, "Failed to parse solve output: ${e.message}")
            null
        }
    }

    private class Bridge(
        private val context: Context,
        private val playerUrl: String
    ) {
        @JavascriptInterface
        fun getPlayerSource(): String = currentPlayerSource

        @JavascriptInterface
        fun getCachedPreprocessed(): String = currentPreprocessed

        @JavascriptInterface
        fun savePreprocessed(preprocessed: String) {
            saveCachedPreprocessed(context, playerUrl, preprocessed)
        }

        @JavascriptInterface
        fun onPlayerReady(ok: Boolean, error: String) {
            if (!ok) {
                AppLogger.e(TAG, "EJS player preprocess error: $error")
            }
            initDeferred?.complete(ok)
        }

        @JavascriptInterface
        fun onSolveResult(reqId: String, json: String) {
            pendingSolves.remove(reqId)?.complete(json)
        }

        @JavascriptInterface
        fun onSolveError(reqId: String, error: String) {
            AppLogger.e(TAG, "EJS solve error [$reqId]: $error")
            pendingSolves.remove(reqId)?.complete(null)
        }
    }
}
