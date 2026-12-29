package org.schabi.newpipe.brave.feature.sabr.javascript

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.Localization
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Properties

/**
 * Single source of truth for the yt-dlp EJS challenge solver, shared by the QuickJS-NG
 * interpreter ([DokarQuickJsInterpreter]) and the WebView fallback interpreter
 * ([WebViewJavaScriptInterpreter]).
 *
 * <p>The effective solver is either the newest verified download from yt-dlp/ejs GitHub
 * releases (cached under {@code cache/ejs-agent/<tag>}) or, when no download is available
 * yet or loading it fails, the ES5 copy bundled in the APK assets as the offline seed.
 * Update checks run in the background, throttled by [.EJS_UPDATE_CHECK_INTERVAL_MS], and
 * invoke the caller's callback after a successful download so it can drop its engine
 * instance and pick the new solver up on the next solve.</p>
 */
object EjsSolverSupport {
    private const val TAG = "EjsSolverSupport"

    // Tunables (constants only, no UI):
    const val EJS_UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    const val ASSET_POLYFILLS = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.polyfills.es5.js"
    const val ASSET_LIB = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.lib.es5.min.js"
    const val ASSET_CORE = "/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.core.es5.min.js"

    private const val EJS_AGENT_ROOT = "ejs-agent"
    private const val LAST_CHECK_FILE = "last-check.txt"
    private const val AGENT_META = "meta.properties"
    private const val GLUE_VERSION = "1"
    private const val TAG_BUNDLED = "bundled"
    private const val CORE_FILE = "yt.solver.core.min.js"
    private const val LIB_FILE = "yt.solver.lib.min.js"
    private const val EJS_RELEASES_LATEST_URL =
        "https://api.github.com/repos/yt-dlp/ejs/releases/latest"
    private const val EJS_UPDATE_MIN_CORE_BYTES = 1024
    private const val EJS_UPDATE_MAX_CORE_BYTES = 1024 * 1024
    private const val EJS_UPDATE_MIN_LIB_BYTES = 16 * 1024
    private const val EJS_UPDATE_MAX_LIB_BYTES = 4 * 1024 * 1024
    private const val ASSET_TAG_CHARS = 12
    private const val KEY_LOG_CHARS = 8
    private const val CHUNK_CHARS = 128 * 1024
    private const val HEX_DIGITS = "0123456789abcdef"

    private const val SHIM_END_MARKER = "globalThis.window = globalThis;"
    private const val WRAPPER_START = "\nfunction deobfuscate_n_param(n){"
    private const val PLAYER_PREFIX = "var _yt_player={};(function(g){var window=this;"
    private const val PLAYER_SUFFIX = "})(_yt_player);"

    const val PLAYER_TMP = "globalThis.__ejsPlayer"
    const val PRE_TMP = "globalThis.__ejsPre"

    private const val POLYFILL_GLUE: String =
        "if(!Object.hasOwn){Object.hasOwn=function(o,p){return Object.prototype.hasOwnProperty.call(o,p)};}" +
            "if(!Array.prototype.at){Array.prototype.at=function(i){i=Math.trunc(i)||0;if(i<0)i+=this.length;return this[i]};}" +
            "if(typeof globalThis.structuredClone!=='function'){" +
            "globalThis.structuredClone=function(v){" +
            "if(v===null||typeof v!=='object')return v;" +
            "if(v instanceof RegExp)return new RegExp(v.source,v.flags);" +
            "if(v instanceof Date)return new Date(v.getTime());" +
            "if(Array.isArray(v)){var a=[];for(var i=0;i<v.length;i++)a.push(globalThis.structuredClone(v[i]));return a;}" +
            "var o={};for(var k in v){if(Object.prototype.hasOwnProperty.call(v,k))o[k]=globalThis.structuredClone(v[k]);}return o;};}"

    private const val REQUIRE_GLUE: String =
        "globalThis.require=function(name){" +
            "var L=(globalThis.lib&&globalThis.lib.lib)||globalThis.lib;" +
            "if(name==='meriyah')return L.meriyah;" +
            "if(name==='astring')return L.astring;" +
            "throw new Error('unknown module '+name);};"

    @Volatile
    private var updateCheckStarted = false

    private var bundledFingerprintCache: String? = null

    /** Effective EJS solver scripts: a verified download, or the bundled seed. */
    class SolverChoice(
        @JvmField val tag: String,
        @JvmField val isDownloaded: Boolean,
        @JvmField val coreText: String?,
        @JvmField val libText: String?,
        @JvmField val fingerprint: String
    )

    private class DownloadedAgent(
        val tag: String,
        val dir: File,
        val coreText: String,
        val libText: String,
        val fetchedAt: Long
    )

    @JvmStatic
    fun pickSolver(context: Context, preferDownloaded: Boolean, rejectedTag: String?): SolverChoice {
        if (preferDownloaded) {
            findDownloadedAgent(context, rejectedTag)?.let { agent ->
                return SolverChoice(
                    tag = agent.tag,
                    isDownloaded = true,
                    coreText = agent.coreText,
                    libText = agent.libText,
                    fingerprint = sha256Hex(agent.coreText + agent.libText + GLUE_VERSION)
                        .substring(0, ASSET_TAG_CHARS)
                )
            }
        }
        return SolverChoice(
            tag = TAG_BUNDLED,
            isDownloaded = false,
            coreText = null,
            libText = null,
            fingerprint = bundledFingerprint(context)
        )
    }

    @JvmStatic
    fun bundledFingerprint(context: Context): String {
        bundledFingerprintCache?.let { return it }
        val fingerprint = sha256Hex(
            loadAssetText(context, ASSET_POLYFILLS) +
                loadAssetText(context, ASSET_LIB) +
                loadAssetText(context, ASSET_CORE)
        ).substring(0, ASSET_TAG_CHARS)
        bundledFingerprintCache = fingerprint
        return fingerprint
    }

    @JvmStatic
    fun loadAssetText(context: Context, path: String): String {
        return EjsSolverSupport::class.java.getResourceAsStream(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    /**
     * Scripts that load the chosen solver into an engine's global scope, in order. The
     * last script initializes the solver map and evaluates to `"true"` on success.
     */
    @JvmStatic
    fun solverLoadScripts(context: Context, choice: SolverChoice): List<String> {
        return if (choice.isDownloaded) {
            val coreText = choice.coreText ?: throw IllegalStateException("downloaded core missing")
            val libText = choice.libText ?: throw IllegalStateException("downloaded lib missing")
            listOf(
                "globalThis.window = globalThis; globalThis.self = globalThis; " +
                    POLYFILL_GLUE +
                    libText +
                    ";var _ejsLib=(globalThis.lib&&globalThis.lib.lib)||globalThis.lib;" +
                    "globalThis.meriyah=_ejsLib.meriyah;globalThis.astring=_ejsLib.astring;true",
                REQUIRE_GLUE + coreText,
                readyCheckScript()
            )
        } else {
            listOf(
                "globalThis.window = globalThis; globalThis.self = globalThis; " +
                    loadAssetText(context, ASSET_POLYFILLS) +
                    loadAssetText(context, ASSET_LIB) +
                    ";var meriyah=lib.meriyah,astring=lib.astring;true",
                loadAssetText(context, ASSET_CORE),
                readyCheckScript()
            )
        }
    }

    @JvmStatic
    fun readyCheckScript(): String {
        return "globalThis.__ejsSolvers={};" +
            "globalThis.jsc=(globalThis.jsc&&globalThis.jsc.default)||globalThis.jsc;" +
            "typeof jsc==='function'"
    }

    /** Extract the raw player code from the extractor's helper script. */
    @JvmStatic
    fun extractPlayerCode(helperScript: String): String {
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

    @JvmStatic
    fun playerKey(playerCode: String): String {
        return sha256Hex(playerCode)
    }

    /** Split [value] into quoted JS string-literal chunks that rebuild it when concatenated. */
    @JvmStatic
    fun uploadChunks(value: String): List<String> {
        val chunks = ArrayList<String>()
        var start = 0
        while (start < value.length) {
            var end = minOf(start + CHUNK_CHARS, value.length)
            if (end < value.length && end > start &&
                Character.isHighSurrogate(value[end - 1])
            ) {
                end -= 1
            }
            if (end <= start) {
                end = minOf(start + CHUNK_CHARS, value.length)
            }
            chunks.add(JSONObject.quote(value.substring(start, end)))
            start = end
        }
        return chunks
    }

    /** Cold-preprocess the uploaded player ([PLAYER_TMP]) into the solver map. */
    @JvmStatic
    fun coldPreprocessScript(playerKey: String): String {
        return "(function(key){" +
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
    }

    /** Compile a cached preprocessed player ([PRE_TMP]) into the solver map. */
    @JvmStatic
    fun compileCachedScript(playerKey: String): String {
        return "(function(key){" +
            "var s={};" +
            "try{Function('_result'," + PRE_TMP + ")(s)}finally{" + PRE_TMP + "=null}" +
            "if(typeof s.n!=='function'){throw new Error('Failed to extract n function')}" +
            "globalThis.__ejsSolvers[key]=s;" +
            "return Object.keys(s).join(',');" +
            "})(" + JSONObject.quote(playerKey) + ")"
    }

    /** Run one challenge (`type` is `"n"` or `"sig"`) through the player's solver. */
    @JvmStatic
    fun solveScript(playerKey: String, type: String, challenge: String): String {
        return "(function(key,type,challenge){" +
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
    }

    @JvmStatic
    fun sha256Hex(text: String): String {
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

    // ---------------------------------------------------------------------------
    // On-demand updates from yt-dlp/ejs GitHub releases
    // ---------------------------------------------------------------------------

    @JvmStatic
    fun maybeStartUpdateCheck(context: Context, onUpdated: Runnable?) {
        synchronized(this) {
            if (updateCheckStarted) {
                return
            }
            updateCheckStarted = true
        }
        val appContext = context.applicationContext
        try {
            val last = lastUpdateCheckAt(appContext)
            val now = System.currentTimeMillis()
            if (last > 0 && now - last < EJS_UPDATE_CHECK_INTERVAL_MS) {
                Log.d(TAG, "EJS update check skipped, last check ${now - last} ms ago")
                return
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not read EJS update check state", e)
        }
        Thread {
            runUpdateCheck(appContext, onUpdated)
        }.apply {
            name = "EjsUpdate"
            isDaemon = true
        }.start()
    }

    private fun lastUpdateCheckAt(context: Context): Long {
        val file = File(context.cacheDir, EJS_AGENT_ROOT + "/" + LAST_CHECK_FILE)
        if (!file.isFile) {
            return 0L
        }
        return file.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L
    }

    private fun recordUpdateCheckAttempt(context: Context) {
        try {
            val root = File(context.cacheDir, EJS_AGENT_ROOT)
            if (!root.exists()) {
                root.mkdirs()
            }
            File(root, LAST_CHECK_FILE).writeText(System.currentTimeMillis().toString())
        } catch (e: Throwable) {
            Log.w(TAG, "could not record EJS update check attempt", e)
        }
    }

    private fun runUpdateCheck(context: Context, onUpdated: Runnable?) {
        recordUpdateCheckAttempt(context)
        try {
            Log.i(TAG, "EJS update check started url=$EJS_RELEASES_LATEST_URL")
            val latest = fetchJson(EJS_RELEASES_LATEST_URL)
            val tag = sanitizeTag(latest.optString("tag_name", ""))
            if (tag.isEmpty()) {
                Log.w(TAG, "EJS update check: latest release has no tag")
                return
            }
            val currentTag = findDownloadedAgent(context, null)?.tag
            if (currentTag != null && compareTags(currentTag, tag) >= 0) {
                Log.i(TAG, "EJS solver up to date tag=$currentTag")
                return
            }
            val assets = latest.optJSONArray("assets")
                ?: throw IllegalStateException("latest release has no assets")
            val coreAsset = findAsset(assets, CORE_FILE)
            val libAsset = findAsset(assets, LIB_FILE)
            val coreText = downloadVerified(coreAsset, assetUrl(coreAsset), CORE_FILE)
            val libText = downloadVerified(libAsset, assetUrl(libAsset), LIB_FILE)
            if (!coreText.contains("jsc", ignoreCase = true)) {
                throw IllegalStateException("downloaded core does not look like EJS core")
            }
            if (!libText.contains("meriyah", ignoreCase = true)) {
                throw IllegalStateException("downloaded lib does not look like EJS lib")
            }
            if (!saveAgent(context, tag, coreText, libText)) {
                Log.w(TAG, "could not save downloaded EJS solver tag=$tag")
                return
            }
            Log.i(
                TAG,
                "downloaded new EJS solver tag=$tag coreBytes=${coreText.length} " +
                    "libBytes=${libText.length} sha256(core)=${sha256Hex(coreText).substring(0, KEY_LOG_CHARS)}"
            )
            onUpdated?.run()
        } catch (e: Throwable) {
            Log.w(TAG, "EJS update check failed: $e")
        }
    }

    private fun fetchJson(url: String): JSONObject {
        val headers = HashMap<String, List<String>>()
        headers["Accept"] = listOf("application/vnd.github+json")
        headers["User-Agent"] = listOf("BravePipe-EJS-Updater")
        val body = NewPipe.getDownloader()
            .get(url, headers, Localization("en", "US")).responseBody()
        return JSONObject(body)
    }

    private fun findAsset(assets: org.json.JSONArray, name: String): JSONObject {
        for (index in 0 until assets.length()) {
            val asset = assets.getJSONObject(index)
            if (asset.optString("name") == name) {
                return asset
            }
        }
        throw IllegalStateException("release asset not found: $name")
    }

    private fun assetUrl(asset: JSONObject): String {
        val url = asset.optString("browser_download_url", "")
        if (url.isEmpty()) {
            throw IllegalStateException("release asset has no download url")
        }
        return url
    }

    private fun downloadVerified(asset: JSONObject, url: String, label: String): String {
        val body = NewPipe.getDownloader()
            .get(url, Localization("en", "US")).responseBody()
        val bytes = body.toByteArray(Charsets.UTF_8)
        val expectedSize = asset.optLong("size", -1L)
        if (expectedSize > 0 && bytes.size.toLong() != expectedSize) {
            throw IllegalStateException(
                "$label size mismatch: got ${bytes.size}, expected $expectedSize"
            )
        }
        val expectedDigest = asset.optString("digest", "")
        val sha = sha256Hex(body)
        if (expectedDigest.startsWith("sha256:")) {
            val expected = expectedDigest.removePrefix("sha256:")
            if (sha != expected) {
                throw IllegalStateException("$label sha256 mismatch")
            }
        }
        Log.d(TAG, "verified EJS $label bytes=${bytes.size} sha256=${sha.substring(0, KEY_LOG_CHARS)}")
        return body
    }

    private fun saveAgent(context: Context, tag: String, coreText: String, libText: String): Boolean {
        val root = File(context.cacheDir, EJS_AGENT_ROOT)
        val tmpDir = File(root, "$tag.tmp")
        val finalDir = File(root, tag)
        return try {
            if (!root.exists()) {
                root.mkdirs()
            }
            if (tmpDir.exists()) {
                tmpDir.deleteRecursively()
            }
            if (!tmpDir.mkdirs()) {
                Log.w(TAG, "could not create temporary EJS agent dir for tag=$tag")
                return false
            }
            File(tmpDir, CORE_FILE).writeText(coreText, Charsets.UTF_8)
            File(tmpDir, LIB_FILE).writeText(libText, Charsets.UTF_8)
            val props = Properties()
            props.setProperty("tag", tag)
            props.setProperty("fetchedAt", System.currentTimeMillis().toString())
            props.setProperty("coreSha256", sha256Hex(coreText))
            props.setProperty("libSha256", sha256Hex(libText))
            props.setProperty("coreBytes", coreText.toByteArray(Charsets.UTF_8).size.toString())
            props.setProperty("libBytes", libText.toByteArray(Charsets.UTF_8).size.toString())
            FileOutputStream(File(tmpDir, AGENT_META)).use { output ->
                props.store(output, null)
            }
            if (finalDir.exists()) {
                finalDir.deleteRecursively()
            }
            if (!tmpDir.renameTo(finalDir)) {
                Log.w(TAG, "could not finalize EJS agent dir for tag=$tag")
                tmpDir.deleteRecursively()
                return false
            }
            pruneAgentDirs(root, tag)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "could not save EJS agent tag=$tag", e)
            tmpDir.deleteRecursively()
            false
        }
    }

    private fun pruneAgentDirs(root: File, keepTag: String) {
        try {
            root.listFiles { file -> file.isDirectory }?.forEach { dir ->
                if (dir.name != keepTag) {
                    dir.deleteRecursively()
                    Log.i(TAG, "evicted old EJS agent ${dir.name}")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "could not prune EJS agent dirs", e)
        }
    }

    private fun findDownloadedAgent(context: Context, rejectedTag: String?): DownloadedAgent? {
        val root = File(context.cacheDir, EJS_AGENT_ROOT)
        val dirs = try {
            root.listFiles { file -> file.isDirectory }?.toList() ?: return null
        } catch (e: Throwable) {
            return null
        }
        val candidates = dirs.mapNotNull { dir -> readAgentDir(dir, rejectedTag) }
            .sortedByDescending { it.fetchedAt }
        return candidates.firstOrNull()
    }

    private fun readAgentDir(dir: File, rejectedTag: String?): DownloadedAgent? {
        return try {
            val metaFile = File(dir, AGENT_META)
            if (!metaFile.isFile) {
                return null
            }
            val props = Properties()
            metaFile.inputStream().use { props.load(it) }
            val tag = props.getProperty("tag") ?: return null
            if (tag.isBlank() || rejectedTag == tag) {
                return null
            }
            val coreFile = File(dir, CORE_FILE)
            val libFile = File(dir, LIB_FILE)
            if (!coreFile.isFile || !libFile.isFile) {
                return null
            }
            val coreBytes = coreFile.length()
            val libBytes = libFile.length()
            if (coreBytes < EJS_UPDATE_MIN_CORE_BYTES ||
                coreBytes > EJS_UPDATE_MAX_CORE_BYTES ||
                libBytes < EJS_UPDATE_MIN_LIB_BYTES ||
                libBytes > EJS_UPDATE_MAX_LIB_BYTES
            ) {
                Log.w(TAG, "downloaded EJS solver tag=$tag has invalid sizes")
                return null
            }
            val coreText = coreFile.readText(Charsets.UTF_8)
            val libText = libFile.readText(Charsets.UTF_8)
            val expectedCoreSha = props.getProperty("coreSha256")
            val expectedLibSha = props.getProperty("libSha256")
            if (expectedCoreSha != null && sha256Hex(coreText) != expectedCoreSha) {
                Log.w(TAG, "downloaded EJS solver tag=$tag core hash mismatch")
                return null
            }
            if (expectedLibSha != null && sha256Hex(libText) != expectedLibSha) {
                Log.w(TAG, "downloaded EJS solver tag=$tag lib hash mismatch")
                return null
            }
            val fetchedAt = props.getProperty("fetchedAt")?.toLongOrNull() ?: 0L
            DownloadedAgent(tag, dir, coreText, libText, fetchedAt)
        } catch (e: Throwable) {
            Log.w(TAG, "could not read downloaded EJS solver in ${dir.name}", e)
            null
        }
    }

    private fun sanitizeTag(tag: String): String {
        val builder = StringBuilder()
        for (ch in tag.trim()) {
            if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') {
                builder.append(ch)
            } else {
                builder.append('_')
            }
        }
        return builder.toString()
    }

    private fun compareTags(left: String, right: String): Int {
        val leftParts = left.split('.')
        val rightParts = right.split('.')
        val length = maxOf(leftParts.size, rightParts.size)
        for (index in 0 until length) {
            val leftValue = leftParts.getOrNull(index)?.toIntOrNull() ?: 0
            val rightValue = rightParts.getOrNull(index)?.toIntOrNull() ?: 0
            if (leftValue != rightValue) {
                return leftValue.compareTo(rightValue)
            }
        }
        return left.compareTo(right)
    }
}
