package org.schabi.newpipe.brave.feature.sabr.javascript;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.schabi.newpipe.extractor.utils.JavaScriptInterpreter;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link JavaScriptInterpreter} for the extractor's throttling-parameter deobfuscation,
 * executed in a hidden WebView using the yt-dlp EJS solver (the same approach as
 * PipePipe's local decoder): the raw player code is uploaded to the page and the EJS
 * solver extracts and runs only the needed {@code n} function, instead of executing the
 * whole player (whose obfuscated dispatcher misbehaves under Rhino and the QuickJS
 * Android binding). Solver scripts and updates are shared with the QuickJS interpreter
 * via {@link EjsSolverSupport}. Other extractor JS (signatures) delegates to Rhino.
 */
public final class WebViewJavaScriptInterpreter implements JavaScriptInterpreter {
    private static final String TAG = "WebViewJsInterpreter";
    private static final long EVAL_TIMEOUT_MS = 60_000L;
    private static final String N_FUNCTION_NAME = "deobfuscate_n_param";

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile WebView webView;
    private volatile String loadedSolverFingerprint;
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
        EjsSolverSupport.maybeStartUpdateCheck(appContext, () -> {
            synchronized (WebViewJavaScriptInterpreter.this) {
                loadedSolverFingerprint = null;
                loadedPlayerKey = null;
            }
        });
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
        final String playerCode = EjsSolverSupport.extractPlayerCode(helperScript);
        final String playerKey = EjsSolverSupport.playerKey(playerCode);
        final WebView view = ensureWebView();
        ensureSolverReady(view);
        if (!playerKey.equals(loadedPlayerKey)) {
            uploadPlayer(view, playerCode);
            evaluateRaw(view, EjsSolverSupport.coldPreprocessScript(playerKey));
            evaluateRaw(view, "globalThis.__ejsPre=null;true");
            loadedPlayerKey = playerKey;
        }
        final String result = evaluateRaw(view,
                EjsSolverSupport.solveScript(playerKey, "n", nValue));
        if (result == null || result.isEmpty()) {
            throw new IllegalStateException("EJS throttling returned empty");
        }
        return result;
    }

    private void uploadPlayer(final WebView view, final String playerCode) throws Exception {
        evaluateRaw(view, EjsSolverSupport.PLAYER_TMP + "=''");
        for (final String chunk : EjsSolverSupport.uploadChunks(playerCode)) {
            evaluateRaw(view, EjsSolverSupport.PLAYER_TMP + "+=" + chunk);
        }
        evaluateRaw(view, "if(" + EjsSolverSupport.PLAYER_TMP + ".length!=="
                + playerCode.length() + "){throw new Error("
                + EjsSolverSupport.PLAYER_TMP + ".length)}");
    }

    private void ensureSolverReady(final WebView view) throws Exception {
        EjsSolverSupport.SolverChoice choice =
                EjsSolverSupport.pickSolver(appContext, true, null);
        synchronized (this) {
            if (choice.fingerprint.equals(loadedSolverFingerprint)) {
                return;
            }
            try {
                loadSolverScripts(view, choice);
            } catch (final Exception e) {
                if (!choice.isDownloaded) {
                    throw e;
                }
                Log.w(TAG, "downloaded EJS solver tag=" + choice.tag
                        + " failed to load in WebView, using bundled seed", e);
                choice = EjsSolverSupport.pickSolver(appContext, false, null);
                loadSolverScripts(view, choice);
            }
            loadedSolverFingerprint = choice.fingerprint;
            loadedPlayerKey = null;
            Log.i(TAG, "loaded EJS solver tag=" + choice.tag
                    + " fingerprint=" + choice.fingerprint);
        }
    }

    private void loadSolverScripts(final WebView view,
                                   final EjsSolverSupport.SolverChoice choice)
            throws Exception {
        // Ancient WebViews have no globalThis binding; define it before any shared
        // solver script references it.
        evaluateRaw(view, "window.globalThis=window;window.self=window;true");
        final List<String> scripts = EjsSolverSupport.solverLoadScripts(appContext, choice);
        for (int i = 0; i < scripts.size(); i++) {
            final String value = evaluateRaw(view, scripts.get(i));
            if (i == scripts.size() - 1 && !"true".equals(value)) {
                throw new IllegalStateException("EJS core check failed: " + value);
            }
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
