package org.schabi.newpipe.brave.feature.sabr.javascript;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;
import org.schabi.newpipe.extractor.utils.JavaScriptInterpreter;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link JavaScriptInterpreter} for the extractor's throttling-parameter deobfuscation,
 * executed in a hidden WebView using the yt-dlp EJS solver (the same approach as
 * PipePipe's local decoder): the raw player code is uploaded to the page and the EJS
 * solver extracts and runs only the needed {@code n} function, instead of executing the
 * whole player (whose obfuscated dispatcher misbehaves under Rhino and the QuickJS
 * Android binding). Other extractor JS (signatures) delegates to Rhino.
 */
public final class WebViewJavaScriptInterpreter implements JavaScriptInterpreter {
    private static final String TAG = "WebViewJsInterpreter";
    private static final long EVAL_TIMEOUT_MS = 60_000L;
    private static final int UPLOAD_CHUNK_CHARS = 128 * 1024;
    private static final String N_FUNCTION_NAME = "deobfuscate_n_param";
    private static final String SHIM_END_MARKER = "globalThis.window = globalThis;";
    private static final String WRAPPER_START = "\nfunction deobfuscate_n_param(n){";
    private static final String PLAYER_PREFIX = "var _yt_player={};(function(g){var window=this;";
    private static final String PLAYER_SUFFIX = "})(_yt_player);";


    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile WebView webView;
    private volatile boolean solverReady;
    private volatile String loadedPlayerKey;

    public WebViewJavaScriptInterpreter(final Context context) {
        this.appContext = context.getApplicationContext();
    }

    @Override
    public String run(final String code, final String functionName,
                      final String... parameters) {
        if (!N_FUNCTION_NAME.equals(functionName)) {
            return runInRhino(code, functionName, parameters);
        }
        // Throttling deobfuscation does not fall back to Rhino: it returns wrong
        // results for the current player on Android runtimes.
        try {
            final String result = runThrottlingInWebView(code, parameters[0]);
            if (result != null && !result.isEmpty()) {
                return result;
            }
            throw new IllegalStateException("EJS throttling returned empty");
        } catch (final Exception e) {
            Log.w(TAG, "EJS throttling failed", e);
            throw new IllegalStateException("EJS throttling failed", e);
        }
    }

    private String runThrottlingInWebView(final String helperScript,
                                          final String nValue) throws Exception {
        final String playerCode = extractPlayerCode(helperScript);
        final String playerKey = playerCode.length() + ":" + playerCode.hashCode();
        final WebView view = ensureWebView();
        ensureSolverReady(view);
        if (!playerKey.equals(loadedPlayerKey)) {
            uploadPlayer(view, playerCode);
            loadedPlayerKey = playerKey;
        }
        final JSONObject request = new JSONObject();
        request.put("playerId", playerKey);
        final JSONArray requests = new JSONArray();
        final JSONObject challenge = new JSONObject();
        challenge.put("type", "n");
        challenge.put("challenges", new JSONArray().put(nValue));
        requests.put(challenge);
        request.put("requests", requests);
        final String script = "(function(i){try{var cold=window.__ejsPlayerId!==i.playerId;"
                + "if(cold){var r=jsc({type:'player',player:window.__ejsPlayer,"
                + "requests:i.requests,output_preprocessed:true});"
                + "window.__ejsSolvers={};Function('_result',r.preprocessed_player)"
                + "(window.__ejsSolvers);window.__ejsPlayerId=i.playerId;"
                + "window.__ejsPlayer=null;delete r.preprocessed_player}"
                + "else{r={type:'result',responses:i.requests.map(function(q){"
                + "var f=window.__ejsSolvers[q.type];"
                + "if(!f)return{type:'error',error:'Failed to extract '+q.type+' function'};"
                + "try{var d={};q.challenges.forEach(function(v){d[v]=f(v)});"
                + "return{type:'result',data:d}}"
                + "catch(e){return{type:'error',error:e instanceof Error?"
                + "e.message+'\\n'+e.stack:String(e)}}})}}"
                + "return JSON.stringify({ok:true,cold:cold,result:r})}"
                + "catch(e){return JSON.stringify({ok:false,error:String(e),"
                + "stack:e&&e.stack})}})(" + request + ")";
        final String value = evaluateRaw(view, script);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("EJS returned null");
        }
        final JSONObject wrapper = new JSONObject(value);
        if (!wrapper.optBoolean("ok")) {
            throw new IllegalStateException("EJS error: " + wrapper.optString("error"));
        }
        final JSONObject result = wrapper.getJSONObject("result");
        final JSONObject data = result.getJSONArray("responses")
                .getJSONObject(0).getJSONObject("data");
        return data.getString(nValue);
    }

    private static String extractPlayerCode(final String helperScript) {
        final int shimEnd = helperScript.indexOf(SHIM_END_MARKER);
        if (shimEnd < 0) {
            throw new IllegalArgumentException("shim end not found");
        }
        int shimLineEnd = helperScript.indexOf(10, shimEnd);
        int braceLineEnd = shimLineEnd < 0 ? -1 : helperScript.indexOf(10, shimLineEnd + 1);
        if (braceLineEnd < 0) {
            throw new IllegalArgumentException("player start not found");
        }
        int playerStart = braceLineEnd + 1;
        final int wrapperStart = helperScript.indexOf(WRAPPER_START, playerStart);
        if (wrapperStart < 0) {
            throw new IllegalArgumentException("wrapper start not found");
        }
        final String stripped = helperScript.substring(playerStart, wrapperStart);
        return PLAYER_PREFIX + stripped + PLAYER_SUFFIX;
    }

    private void uploadPlayer(final WebView view, final String playerCode) throws Exception {
        evaluateRaw(view, "window.__ejsPlayer=''");
        for (int start = 0; start < playerCode.length(); start += UPLOAD_CHUNK_CHARS) {
            final int end = Math.min(start + UPLOAD_CHUNK_CHARS, playerCode.length());
            evaluateRaw(view, "window.__ejsPlayer+="
                    + JSONObject.quote(playerCode.substring(start, end)));
        }
        evaluateRaw(view, "if(window.__ejsPlayer.length!==" + playerCode.length()
                + "){throw new Error(window.__ejsPlayer.length)}");
    }

    private void ensureSolverReady(final WebView view) throws Exception {
        if (solverReady) {
            return;
        }
        synchronized (this) {
            if (solverReady) {
                return;
            }
            evaluateRaw(view, "window.globalThis=window;"
                    + "if(!Object.hasOwn){Object.hasOwn=function(o,p){"
                    + "return Object.prototype.hasOwnProperty.call(o,p)}};"
                    + "if(!Array.prototype.at){Array.prototype.at=function(i){"
                    + "i=Math.trunc(i)||0;if(i<0)i+=this.length;return this[i]}};");
            evaluateRaw(view, loadAsset("/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.polyfills.es5.js")
                    + loadAsset("/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.lib.es5.min.js")
                    + ";var meriyah=lib.meriyah,astring=lib.astring;true");
            final String value = evaluateRaw(view,
                    loadAsset("/org/schabi/newpipe/brave/feature/sabr/javascript/seed/yt.solver.core.es5.min.js")
                            + ";typeof jsc==='function'");
            if (!"true".equals(value)) {
                throw new IllegalStateException("EJS core check failed: " + value);
            }
            solverReady = true;
        }
    }

    private String loadAsset(final String path) throws Exception {
        try (InputStream in = WebViewJavaScriptInterpreter.class.getResourceAsStream(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            final byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private String evaluateRaw(final WebView view, final String script) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> resultRef = new AtomicReference<>();
        final AtomicReference<Throwable> errorRef = new AtomicReference<>();
        mainHandler.post(() -> {
            try {
                view.evaluateJavascript(script, value -> {
                    try {
                        if (value == null || "null".equals(value)) {
                            resultRef.set(null);
                        } else {
                            resultRef.set(
                                    new org.json.JSONTokener(value).nextValue().toString());
                        }
                    } catch (final Exception e) {
                        resultRef.set("ERROR:" + e);
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (final Throwable e) {
                errorRef.set(e);
                latch.countDown();
            }
        });
        if (!latch.await(EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("WebView JS evaluation timed out");
        }
        if (errorRef.get() != null) {
            throw new IllegalStateException("WebView JS evaluation failed", errorRef.get());
        }
        return resultRef.get();
    }

    private WebView ensureWebView() throws Exception {
        if (webView != null) {
            return webView;
        }
        synchronized (this) {
            if (webView != null) {
                return webView;
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<WebView> created = new AtomicReference<>();
            mainHandler.post(() -> {
                final WebView view = new WebView(appContext);
                final WebSettings settings = view.getSettings();
                settings.setJavaScriptEnabled(true);
                settings.setBlockNetworkLoads(true);
                view.setWebChromeClient(new WebChromeClient());
                view.setWebViewClient(new WebViewClient() {
                    @Override
                    public void onPageFinished(final WebView v, final String url) {
                        latch.countDown();
                    }
                });
                created.set(view);
                view.loadDataWithBaseURL("https://www.youtube.com",
                        "<html><head></head><body></body></html>",
                        "text/html", "utf-8", null);
            });
            if (!latch.await(15, TimeUnit.SECONDS)) {
                Log.w(TAG, "WebView page load timed out, proceeding anyway");
            }
            webView = created.get();
            if (webView == null) {
                throw new IllegalStateException("Could not create WebView");
            }
            return webView;
        }
    }

    private static String runInRhino(final String code, final String functionName,
                                     final String... parameters) {
        try (org.mozilla.javascript.Context context =
                     org.mozilla.javascript.Context.enter()) {
            context.setInterpretedMode(true);
            final org.mozilla.javascript.ScriptableObject scope =
                    context.initSafeStandardObjects();
            context.evaluateString(scope, code, functionName, 1, null);
            final org.mozilla.javascript.Function jsFunction =
                    (org.mozilla.javascript.Function) scope.get(functionName, scope);
            final Object result = jsFunction.call(context, scope, scope, parameters);
            return result == null ? null : result.toString();
        }
    }
}
