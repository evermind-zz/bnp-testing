package org.schabi.newpipe.brave.feature.sabr.javascript

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.schabi.newpipe.extractor.utils.JavaScriptInterpreter
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * [JavaScriptInterpreter] backed by QuickJS-NG (dokar3 binding).
 *
 * <p>For throttling-parameter deobfuscation it runs the yt-dlp EJS solver inside a hot
 * QuickJS instance (AST-extracting the {@code n} function from the player code, like
 * PipePipe's local decoder), because executing the whole player code fails on Android
 * runtimes (its obfuscated dispatcher misbehaves outside desktop engines). Solver
 * scripts, player extraction and on-demand solver updates are shared with the WebView
 * fallback interpreter via [EjsSolverSupport]; the preprocessed player solver is cached
 * on disk (LRU) so restarts skip the Meriyah parse. Other extractor JS uses plain
 * QuickJS evaluation.</p>
 */
class DokarQuickJsInterpreter(private val appContext: Context) : JavaScriptInterpreter {

    private val stateLock = Any()
    private val qjsDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DokarQuickJs").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private var quickJs: QuickJs? = null
    private var libsReady = false
    private val hotPlayers = LinkedHashSet<String>()
    private var cacheDir: File? = null
    private var cacheDirFingerprint: String? = null
    private var configLogged = false
    private var activeSolverTag: String? = null
    private var activeSolverFingerprint: String? = null

    @Volatile
    private var rejectedAgentTag: String? = null

    override fun run(code: String, functionName: String, vararg parameters: String): String {
        if (functionName == N_FUNCTION_NAME) {
            EjsSolverSupport.maybeStartUpdateCheck(appContext) {
                synchronized(stateLock) {
                    runBlocking(qjsDispatcher) {
                        if (quickJs != null) {
                            resetQuickJsLocked()
                        }
                    }
                }
                Log.i(TAG, "EJS solver updated, hot instance reset")
            }
            try {
                return runThrottlingViaEjs(code, parameters[0])
            } catch (e: Throwable) {
                Log.w(TAG, "QuickJS-NG EJS failed, falling back to WebView", e)
                resetQuickJs()
                return WebViewJavaScriptInterpreterFallback.run(code, functionName, *parameters)
            }
        }
        try {
            return runPlain(code, functionName, parameters)
        } catch (e: Throwable) {
            Log.w(TAG, "QuickJS-NG failed, falling back to WebView", e)
            return WebViewJavaScriptInterpreterFallback.run(code, functionName, *parameters)
        }
    }

    private fun runPlain(code: String, functionName: String, parameters: Array<out String>): String {
        val script = buildString {
            append(code)
            append("\n;(").append(functionName).append("(")
            parameters.forEachIndexed { index, param ->
                if (index > 0) append(", ")
                append(JSONObject.quote(param))
            }
            append("));")
        }
        return runBlocking(Dispatchers.IO) {
            QuickJs.create(Dispatchers.IO).use { quickJs ->
                quickJs.evaluate<String>("globalThis.window = globalThis; globalThis.self = globalThis; " + script)
            }
        }
    }

    private fun runThrottlingViaEjs(helperScript: String, nValue: String): String {
        val playerCode = EjsSolverSupport.extractPlayerCode(helperScript)
        val playerKey = EjsSolverSupport.playerKey(playerCode)
        val keyLog = playerKey.substring(0, KEY_LOG_CHARS)
        var attempt = 0
        while (true) {
            try {
                synchronized(stateLock) {
                    return runBlocking(qjsDispatcher) {
                val totalStart = SystemClock.elapsedRealtime()
                val inMemory = hotPlayers.contains(playerKey)
                if (!inMemory) {
                    ensureQuickJs()
                    var loaded = false
                    val cached = readCache(playerKey)
                    if (cached != null) {
                        val compileStart = SystemClock.elapsedRealtime()
                        try {
                            compileCached(ensureQuickJs(), playerKey, cached)
                            touchCache(playerKey)
                            registerHot(ensureQuickJs(), playerKey)
                            loaded = true
                            Log.i(
                                TAG,
                                "disk hit player $keyLog bytes=${cached.length} " +
                                    "compileMs=${SystemClock.elapsedRealtime() - compileStart} " +
                                    memorySummary(ensureQuickJs())
                            )
                        } catch (e: Throwable) {
                            Log.w(TAG, "cached player $keyLog failed to compile, rebuilding", e)
                            deleteCacheFile(playerKey)
                            resetQuickJsLocked()
                        }
                    }
                    if (!loaded) {
                        coldLoadAndCache(ensureQuickJs(), playerKey, keyLog, playerCode, totalStart)
                    }
                }
                val solveStart = SystemClock.elapsedRealtime()
                val result = solveChallenge(ensureQuickJs(), playerKey, "n", nValue)
                Log.d(
                    TAG,
                    "solve type=n player=$keyLog len=${nValue.length} " +
                        "ms=${SystemClock.elapsedRealtime() - solveStart}"
                )
                result
                    }
                }
            } catch (e: InterruptedException) {
                attempt++
                if (attempt >= MAX_SOLVE_ATTEMPTS) throw e
                Log.w(TAG, "EJS solve interrupted (attempt $attempt), retrying")
                Thread.interrupted()
                resetQuickJs()
            }
        }
    }

    private suspend fun coldLoadAndCache(
        quickJs: QuickJs,
        playerKey: String,
        keyLog: String,
        playerCode: String,
        totalStart: Long
    ) {
        uploadString(quickJs, EjsSolverSupport.PLAYER_TMP, playerCode)
        val preprocessStart = SystemClock.elapsedRealtime()
        val preLen = quickJs
            .evaluate<String>(EjsSolverSupport.coldPreprocessScript(playerKey)).toInt()
        val preprocessMs = SystemClock.elapsedRealtime() - preprocessStart
        registerHot(quickJs, playerKey)

        var cacheWritten = false
        var entries = cacheEntries()
        if (EJS_DISK_CACHE_ENTRIES > 0) {
            try {
                val preprocessed = downloadString(quickJs, EjsSolverSupport.PRE_TMP)
                cacheWritten = writeCache(playerKey, preprocessed)
                entries = cacheEntries()
            } catch (e: Throwable) {
                Log.w(TAG, "could not save cached player $keyLog", e)
            }
        }
        quickJs.evaluate<Any>("globalThis.__ejsPre=null;true")
        val totalMs = SystemClock.elapsedRealtime() - totalStart
        val mem = memorySummary(quickJs)
        if (cacheWritten) {
            Log.i(
                TAG,
                "cached new player $keyLog bytes=$preLen preprocessMs=$preprocessMs " +
                    "totalMs=$totalMs entries=$entries $mem"
            )
        } else {
            Log.i(
                TAG,
                "preprocessed new player $keyLog bytes=$preLen preprocessMs=$preprocessMs " +
                    "totalMs=$totalMs $mem"
            )
        }
    }

    private suspend fun compileCached(quickJs: QuickJs, playerKey: String, preprocessed: String) {
        uploadString(quickJs, EjsSolverSupport.PRE_TMP, preprocessed)
        quickJs.evaluate<String>(EjsSolverSupport.compileCachedScript(playerKey))
    }

    private suspend fun solveChallenge(
        quickJs: QuickJs,
        playerKey: String,
        type: String,
        challenge: String
    ): String {
        val result = quickJs.evaluate<String>(
            EjsSolverSupport.solveScript(playerKey, type, challenge)
        )
        check(result.isNotEmpty()) { "Empty $type result" }
        return result
    }

    private suspend fun registerHot(quickJs: QuickJs, playerKey: String) {
        if (hotPlayers.contains(playerKey)) {
            hotPlayers.remove(playerKey)
            hotPlayers.add(playerKey)
            return
        }
        val cap = EJS_HOT_PLAYERS.coerceAtLeast(1)
        while (hotPlayers.size >= cap) {
            val oldest = hotPlayers.iterator().next()
            hotPlayers.remove(oldest)
            quickJs.evaluate<Any>(
                "delete globalThis.__ejsSolvers[${JSONObject.quote(oldest)}]; true"
            )
            Log.d(TAG, "hot evict player ${oldest.substring(0, KEY_LOG_CHARS)}")
        }
        hotPlayers.add(playerKey)
    }

    private suspend fun ensureQuickJs(): QuickJs {
        val existing = quickJs
        if (existing != null && !existing.isClosed && libsReady) {
            return existing
        }
        existing?.let { closeQuietly(it) }
        quickJs = null
        libsReady = false
        hotPlayers.clear()

        val choice = EjsSolverSupport.pickSolver(appContext, true, rejectedAgentTag)
        val created = QuickJs.create(qjsDispatcher)
        quickJs = created
        try {
            loadSolver(created, choice)
            libsReady = true
            onSolverLoaded(choice)
        } catch (e: Throwable) {
            if (choice.isDownloaded) {
                Log.w(TAG, "downloaded EJS solver tag=${choice.tag} failed to load, using bundled seed", e)
                rejectedAgentTag = choice.tag
                resetQuickJsLocked()
                val bundled = EjsSolverSupport.pickSolver(appContext, false, null)
                val fallback = QuickJs.create(qjsDispatcher)
                quickJs = fallback
                loadSolver(fallback, bundled)
                libsReady = true
                onSolverLoaded(bundled)
            } else {
                resetQuickJsLocked()
                throw e
            }
        }
        return ensureQuickJsInstance()
    }

    private fun ensureQuickJsInstance(): QuickJs {
        return quickJs ?: throw IllegalStateException("QuickJS instance not created")
    }

    private fun onSolverLoaded(choice: EjsSolverSupport.SolverChoice) {
        activeSolverTag = choice.tag
        activeSolverFingerprint = choice.fingerprint
        ensureCacheDir()
        Log.i(
            TAG,
            "loaded EJS solver tag=${choice.tag} fingerprint=${choice.fingerprint} " +
                "source=${if (choice.isDownloaded) "downloaded" else "bundled"}"
        )
    }

    private suspend fun loadSolver(quickJs: QuickJs, choice: EjsSolverSupport.SolverChoice) {
        val scripts = EjsSolverSupport.solverLoadScripts(appContext, choice)
        scripts.forEachIndexed { index, script ->
            val result = quickJs.evaluate<Any>(script)
            if (index == scripts.lastIndex) {
                check(result.toString() == "true") {
                    "EJS core check failed: $result"
                }
            }
        }
    }

    private suspend fun uploadString(quickJs: QuickJs, target: String, value: String) {
        val script = StringBuilder()
        script.append(target).append("='';")
        for (chunk in EjsSolverSupport.uploadChunks(value)) {
            script.append(target).append("+=").append(chunk).append(';')
        }
        script.append("if(").append(target).append(".length!==").append(value.length)
            .append("){throw new Error('upload failed: '+").append(target).append(".length)}")
        quickJs.evaluate<Any>(script.toString())
    }

    private suspend fun downloadString(quickJs: QuickJs, expression: String): String {
        val length = quickJs.evaluate<String>("String($expression.length)").toInt()
        val builder = StringBuilder(length)
        var position = 0
        while (position < length) {
            val end = minOf(position + CHUNK_CHARS, length)
            var take = end - position
            val probeEnd = minOf(end + 1, length)
            val chunk = quickJs.evaluate<String>("$expression.substring($position,$probeEnd)")
            if (probeEnd > end && chunk.length > take &&
                Character.isHighSurrogate(chunk[take - 1])
            ) {
                take -= 1
            }
            if (take <= 0) {
                take = end - position
            }
            builder.append(chunk, 0, minOf(take, chunk.length))
            position += take
        }
        return builder.toString()
    }

    private fun memorySummary(quickJs: QuickJs): String {
        return try {
            val usage = quickJs.memoryUsage
            "malloc=${usage.mallocSize} used=${usage.memoryUsedSize}"
        } catch (e: Throwable) {
            "mem=unknown"
        }
    }

    private fun ensureCacheDir(): File {
        val fingerprint = activeSolverFingerprint
            ?: EjsSolverSupport.bundledFingerprint(appContext)
        val existingDir = cacheDir
        if (existingDir != null && cacheDirFingerprint == fingerprint) {
            return existingDir
        }
        val root = File(appContext.cacheDir, CACHE_ROOT_DIR)
        val dir = File(root, "v1-$fingerprint")
        try {
            if (!dir.exists()) {
                dir.mkdirs()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not prepare cache dir ${dir.absolutePath}", e)
        }
        cacheDir = dir
        cacheDirFingerprint = fingerprint
        if (!configLogged) {
            configLogged = true
            Log.i(
                TAG,
                "EJS cache ready dir=${dir.absolutePath} fingerprint=$fingerprint " +
                    "diskEntries=$EJS_DISK_CACHE_ENTRIES hotPlayers=$EJS_HOT_PLAYERS " +
                    "updateIntervalMs=${EjsSolverSupport.EJS_UPDATE_CHECK_INTERVAL_MS}"
            )
        }
        return dir
    }

    private fun readCache(playerKey: String): String? {
        if (EJS_DISK_CACHE_ENTRIES <= 0) {
            return null
        }
        val file = File(ensureCacheDir(), "$playerKey.js")
        if (!file.isFile) {
            return null
        }
        return try {
            val text = file.readText(Charsets.UTF_8)
            if (text.isEmpty() || text.length > MAX_CACHE_CHARS) {
                Log.w(TAG, "invalid cached player ${playerKey.substring(0, KEY_LOG_CHARS)}")
                file.delete()
                null
            } else {
                text
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not read cached player ${playerKey.substring(0, KEY_LOG_CHARS)}", e)
            file.delete()
            null
        }
    }

    private fun touchCache(playerKey: String) {
        try {
            File(ensureCacheDir(), "$playerKey.js").setLastModified(System.currentTimeMillis())
        } catch (e: Throwable) {
            // best effort LRU update
        }
    }

    private fun deleteCacheFile(playerKey: String) {
        try {
            File(ensureCacheDir(), "$playerKey.js").delete()
        } catch (e: Throwable) {
            Log.w(TAG, "could not delete cached player", e)
        }
    }

    private fun writeCache(playerKey: String, preprocessed: String): Boolean {
        if (EJS_DISK_CACHE_ENTRIES <= 0) {
            return false
        }
        val dir = ensureCacheDir()
        val file = File(dir, "$playerKey.js")
        val tmp = File(dir, "$playerKey.js.tmp")
        return try {
            FileOutputStream(tmp).use { output ->
                output.write(preprocessed.toByteArray(Charsets.UTF_8))
            }
            if (file.exists()) {
                file.delete()
            }
            if (!tmp.renameTo(file)) {
                Log.w(TAG, "could not rename cached player ${playerKey.substring(0, KEY_LOG_CHARS)}")
                tmp.delete()
                false
            } else {
                pruneCache(dir)
                true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not write cached player ${playerKey.substring(0, KEY_LOG_CHARS)}", e)
            tmp.delete()
            false
        }
    }

    private fun cacheEntries(): Int {
        if (EJS_DISK_CACHE_ENTRIES <= 0) {
            return 0
        }
        return try {
            ensureCacheDir().listFiles { file -> file.isFile && file.name.endsWith(".js") }
                ?.size ?: 0
        } catch (e: Throwable) {
            0
        }
    }

    private fun pruneCache(dir: File) {
        val cap = EJS_DISK_CACHE_ENTRIES.coerceAtLeast(1)
        try {
            val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".js") }
                ?.sortedBy { it.lastModified() }
                ?.toMutableList() ?: return
            while (files.size > cap) {
                val victim = files.removeAt(0)
                if (victim.delete()) {
                    Log.i(
                        TAG,
                        "evicted cached player ${victim.name.substring(0, KEY_LOG_CHARS)} " +
                            "entries=${files.size}"
                    )
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not prune cache", e)
        }
    }

    private fun resetQuickJs() {
        synchronized(stateLock) {
            try {
                runBlocking(qjsDispatcher) { resetQuickJsLocked() }
            } catch (e: Throwable) {
                Log.w(TAG, "could not reset QuickJS instance", e)
                quickJs = null
                libsReady = false
                hotPlayers.clear()
            }
        }
    }

    private fun resetQuickJsLocked() {
        quickJs?.let { closeQuietly(it) }
        quickJs = null
        libsReady = false
        hotPlayers.clear()
    }

    private fun closeQuietly(quickJs: QuickJs) {
        try {
            if (!quickJs.isClosed) {
                quickJs.close()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "error closing QuickJS instance", e)
        }
    }

    companion object {
        private const val TAG = "DokarQuickJs"
        private const val N_FUNCTION_NAME = "deobfuscate_n_param"

        // Tunables (constants only, no UI):
        private const val EJS_DISK_CACHE_ENTRIES = 3
        private const val EJS_HOT_PLAYERS = 1

        private const val CACHE_ROOT_DIR = "ejs-solvers"
        private const val KEY_LOG_CHARS = 8
        private const val CHUNK_CHARS = 128 * 1024
        private const val MAX_CACHE_CHARS = 32 * 1024 * 1024
        private const val MAX_SOLVE_ATTEMPTS = 3
    }

    /** Delegation target kept separate so this class stays free of WebView types in its
     * signature; implemented below via a lazy holder initialized from App. */
    object WebViewJavaScriptInterpreterFallback {
        @Volatile
        var delegate: JavaScriptInterpreter? = null

        fun run(code: String, functionName: String, vararg parameters: String): String {
            val d = delegate
            if (d != null) {
                return d.run(code, functionName, *parameters)
            }
            throw IllegalStateException("No fallback interpreter registered")
        }
    }
}
