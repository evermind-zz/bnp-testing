package org.schabi.newpipe.brave.feature.sponsorblock;

import com.github.bravepipeproject.skipproviders.common.Fetcher;

import org.schabi.newpipe.BraveTimeoutInterceptor;
import org.schabi.newpipe.DownloaderImpl;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

import java.io.IOException;
import java.util.Collections;

import okhttp3.Interceptor;

/**
 * {@link Fetcher} backed by the app's {@link DownloaderImpl}, mirroring
 * {@code BraveHlsPreProcessor.FetchWithDownloaderImpl}: plain GET/POST via
 * the shared downloader (interceptors, cookies, TLS), with the response
 * checked and unwrapped to its body string.
 *
 * <p>The library providers pass a per-service timeout hint to the timeout
 * overloads; when the app's {@link BraveTimeoutInterceptor} is installed
 * (it is toggled by the SponsorBlock / ReturnYouTubeDislike preference),
 * requests go through its custom-timeout wrapper with that hint. If the
 * interceptor is not installed, plain DownloaderImpl calls are used so the
 * internal timeout header never leaks to the server. The header overloads
 * are not overridden: the providers BravePipe registers need no custom
 * headers, and the library defaults fail loudly if a future provider does.</p>
 */
public final class SkipSegmentFetcher implements Fetcher {

    private static final int HTTP_OK_MIN = 200;
    private static final int HTTP_OK_MAX = 299;

    @Override
    public String get(final String url) throws IOException {
        return get(url, 0);
    }

    @Override
    public String get(final String url, final int timeoutSeconds) throws IOException {
        try {
            final Response response = useTimeoutInterceptor(timeoutSeconds)
                    ? BraveTimeoutInterceptor.get(url, timeoutSeconds)
                    : DownloaderImpl.getInstance().get(url);
            return requireSuccessfulBody(url, response);
        } catch (final ReCaptchaException e) {
            throw new IOException("Request failed: " + url, e);
        }
    }

    @Override
    public String post(final String url) throws IOException {
        return post(url, 0);
    }

    @Override
    public String post(final String url, final int timeoutSeconds) throws IOException {
        try {
            final Response response = useTimeoutInterceptor(timeoutSeconds)
                    ? BraveTimeoutInterceptor.post(url, timeoutSeconds)
                    : DownloaderImpl.getInstance().post(url,
                            Collections.emptyMap(), new byte[0]);
            return requireSuccessfulBody(url, response);
        } catch (final ReCaptchaException e) {
            throw new IOException("Request failed: " + url, e);
        }
    }

    private static boolean useTimeoutInterceptor(final int timeoutSeconds) {
        if (timeoutSeconds <= 0) {
            return false;
        }
        for (final Interceptor interceptor
                : DownloaderImpl.getInstance().getClient().interceptors()) {
            if (interceptor instanceof BraveTimeoutInterceptor) {
                return true;
            }
        }
        return false;
    }

    private static String requireSuccessfulBody(final String url, final Response response)
            throws IOException {
        final int responseCode = response.responseCode();
        if (responseCode < HTTP_OK_MIN || responseCode > HTTP_OK_MAX) {
            throw new IOException("HTTP " + responseCode + " while fetching " + url);
        }
        final String body = response.responseBody();
        if (body == null) {
            throw new IOException("Empty response body while fetching " + url);
        }
        return body;
    }
}
