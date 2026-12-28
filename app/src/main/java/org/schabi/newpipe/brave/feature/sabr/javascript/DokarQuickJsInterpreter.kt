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
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * [JavaScriptInterpreter] backed by QuickJS-NG (dokar3 binding).
 *
 * <p>For throttling-parameter deobfuscation it runs the yt-dlp EJS solver inside a hot
 * QuickJS instance (AST-extracting the {@code n} function from the player code, like
 * PipePipe's local decoder), because executing the whole player code fails on Android
 * runtimes (its obfuscated dispatcher misbehaves outside desktop engines). The
 * preprocessed player solver is cached on disk (LRU) so restarts skip the Meriyah parse
 * and let QuickJS's native parser compile the cached source directly. Other extractor JS
 * uses plain QuickJS evaluation.</p>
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
    private var configLogged = false

    override fun run(code: String, functionName: String, vararg parameters: String): String {
        if (functionName == N_FUNCTION_NAME) {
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
        val playerCode = extractPlayerCode(helperScript)
        val playerKey = sha256Hex(playerCode)
        val keyLog = playerKey.substring(0, KEY_LOG_CHARS)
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
    }

    private suspend fun coldLoadAndCache(
        quickJs: QuickJs,
        playerKey: String,
        keyLog: String,
        playerCode: String,
        totalStart: Long
    ) {
        uploadString(quickJs, PLAYER_TMP, playerCode)
        val preprocessStart = SystemClock.elapsedRealtime()
        val coldScript = "(function(key){" +
            "var r=jsc({type:'player',player:" + PLAYER_TMP + ",requests:[],output_preprocessed:true});" +
            PLAYER_TMP + "=null;" +
            "var pre=r.preprocessed_player;" +
            "if(!pre){throw new Error('EJS produced no preprocessed player')}" +
            "var s={};Function('_result',pre)(s);" +
            "if(typeof s.n!=='function'){throw new Error('Failed to extract n function')}" +
            "globalThis.__ejsSolvers[key]=s;" +
            "globalThis.__ejsPre=pre;" +
            "return String(pre.length);" +
            "})(" + JSONObject.quote(playerKey) + ")"
        val preLen = quickJs.evaluate<String>(coldScript).toInt()
        val preprocessMs = SystemClock.elapsedRealtime() - preprocessStart
        registerHot(quickJs, playerKey)

        var cacheWritten = false
        var entries = cacheEntries()
        if (EJS_DISK_CACHE_ENTRIES > 0) {
            try {
                val preprocessed = downloadString(quickJs, PRE_TMP)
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
        uploadString(quickJs, PRE_TMP, preprocessed)
        val script = "(function(key){" +
            "var s={};" +
            "try{Function('_result'," + PRE_TMP + ")(s)}finally{" + PRE_TMP + "=null}" +
            "if(typeof s.n!=='function'){throw new Error('Failed to extract n function')}" +
            "globalThis.__ejsSolvers[key]=s;" +
            "return Object.keys(s).join(',');" +
            "})(" + JSONObject.quote(playerKey) + ")"
        quickJs.evaluate<String>(script)
    }

    private suspend fun solveChallenge(
        quickJs: QuickJs,
        playerKey: String,
        type: String,
        challenge: String
    ): String {
        val script = "(function(key,type,challenge){" +
            "var s=globalThis.__ejsSolvers[key];" +
            "if(!s){throw new Error('No solver for player')}" +
            "var f=s[type];" +
            "if(typeof f!=='function'){throw new Error('Failed to extract '+type+' function')}" +
            "var r=f(challenge);" +
            "if(r===null||r===undefined){throw new Error('Empty '+type+' result')}" +
            "return String(r);" +
            "})(" +
            JSONObject.quote(playerKey) + "," +
            JSONObject.quote(type) + "," +
            JSONObject.quote(challenge) + ")"
        val result = quickJs.evaluate<String>(script)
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
        val created = QuickJs.create(qjsDispatcher)
        quickJs = created
        try {
            created.evaluate<Any>(
                "globalThis.window = globalThis; globalThis.self = globalThis; " +
                    loadAsset(ASSET_POLYFILLS) +
                    loadAsset(ASSET_LIB) +
                    ";var meriyah=lib.meriyah,astring=lib.astring;true"
            )
            val coreCheck = created.evaluate<Any>(
                loadAsset(ASSET_CORE) + ";typeof jsc==='function'"
            )
            check(coreCheck.toString() == "true") { "EJS core check failed: $coreCheck" }
            created.evaluate<Any>("globalThis.__ejsSolvers={};true")
            libsReady = true
        } catch (e: Throwable) {
            resetQuickJsLocked()
            throw e
        }
        ensureCacheDir()
        return created
    }

    private suspend fun uploadString(quickJs: QuickJs, target: String, value: String) {
        val script = StringBuilder()
        script.append(target).append("='';")
        var start = 0
        while (start < value.length) {
            var end = minOf(start + CHUNK_CHARS, value.length)
            if (end < value.length && end > start && Character.isHighSurrogate(value[end - 1])) {
                end -= 1
            }
            if (end <= start) {
                end = minOf(start + CHUNK_CHARS, value.length)
            }
            script.append(target).append("+=")
                .append(JSONObject.quote(value.substring(start, end)))
                .append(';')
            start = end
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
        cacheDir?.let { return it }
        val tag = sha256Hex(
            loadAsset(ASSET_POLYFILLS) + loadAsset(ASSET_LIB) + loadAsset(ASSET_CORE)
        ).substring(0, ASSET_TAG_CHARS)
        val root = File(appContext.cacheDir, CACHE_ROOT_DIR)
        val dir = File(root, "v1-$tag")
        try {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            root.listFiles()?.forEach { other ->
                if (other.isDirectory && other != dir) {
                    other.deleteRecursively()
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not prepare cache dir ${dir.absolutePath}", e)
        }
        cacheDir = dir
        if (!configLogged) {
            configLogged = true
            Log.i(
                TAG,
                "EJS cache ready dir=${dir.absolutePath} tag=$tag " +
                    "diskEntries=$EJS_DISK_CACHE_ENTRIES hotPlayers=$EJS_HOT_PLAYERS"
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

    private fun extractPlayerCode(helperScript: String): String {
        val shimEnd = helperScript.indexOf(SHIM_END_MARKER)
        require(shimEnd >= 0) { "shim end not found" }
        val shimLineEnd = helperScript.indexOf('\n', shimEnd)
        val braceLineEnd = if (shimLineEnd < 0) -1 else helperScript.indexOf('\n', shimLineEnd + 1)
        require(braceLineEnd >= 0) { "player start not found" }
        val playerStart = braceLineEnd + 1
        val wrapperStart = helperScript.indexOf(WRAPPER_START, playerStart)
        require(wrapperStart >= 0) { "wrapper start not found" }
        val stripped = helperScript.substring(playerStart, wrapperStart)
        return PLAYER_PREFIX + stripped + PLAYER_SUFFIX
    }

    private fun loadAsset(path: String): String =
        DokarQuickJsInterpreter::class.java.getResourceAsStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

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
        private const val SHIM_END_MARKER = "globalThis.window = globalThis;"
        private const val WRAPPER_START = "\nfunction deobfuscate_n_param(n){"
        private const val PLAYER_PREFIX = "var _yt_player={};(function(g){var window=this;"
        private const val PLAYER_SUFFIX = "})(_yt_player);"

        // Tunables (constants only, no UI):
        private const val EJS_DISK_CACHE_ENTRIES = 3
        private const val EJS_HOT_PLAYERS = 1

        private const val CACHE_ROOT_DIR = "ejs-solvers"
        private const val ASSET_POLYFILLS = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.polyfills.es5.js"
        private const val ASSET_LIB = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.lib.es5.min.js"
        private const val ASSET_CORE = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.core.es5.min.js"
        private const val ASSET_TAG_CHARS = 12
        private const val KEY_LOG_CHARS = 8
        private const val CHUNK_CHARS = 128 * 1024
        private const val MAX_CACHE_CHARS = 32 * 1024 * 1024
        private const val PLAYER_TMP = "globalThis.__ejsPlayer"
        private const val PRE_TMP = "globalThis.__ejsPre"
        private const val HEX_DIGITS = "0123456789abcdef"

        private fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
            val builder = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                builder.append(HEX_DIGITS[value ushr 4])
                builder.append(HEX_DIGITS[value and 0x0F])
            }
            return builder.toString()
        }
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
