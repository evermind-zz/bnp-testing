package org.schabi.newpipe.brave.feature.sponsorblock;

import com.github.bravepipeproject.skipproviders.common.Fetcher;

import org.schabi.newpipe.DownloaderImpl;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

import java.io.IOException;
import java.util.Collections;

/**
 * {@link Fetcher} backed by the app's {@link DownloaderImpl}, mirroring
 * {@code BraveHlsPreProcessor.FetchWithDownloaderImpl}: plain GET/POST via
 * the shared downloader (interceptors, cookies, TLS), with the response
 * checked and unwrapped to its body string. The header overloads are not
 * overridden: the providers BravePipe registers (SponsorBlock server,
 * MuxCut) need no custom headers, and the library defaults now fail loudly
 * if a future provider ever does.
 */
public final class SkipSegmentFetcher implements Fetcher {

    private static final int HTTP_OK_MIN = 200;
    private static final int HTTP_OK_MAX = 299;

    @Override
    public String get(final String url) throws IOException {
        try {
            final Response response = DownloaderImpl.getInstance().get(url);
            return requireSuccessfulBody(url, response);
        } catch (final ReCaptchaException e) {
            throw new IOException("Request failed: " + url, e);
        }
    }

    @Override
    public String post(final String url) throws IOException {
        try {
            final Response response = DownloaderImpl.getInstance()
                    .post(url, Collections.emptyMap(), new byte[0]);
            return requireSuccessfulBody(url, response);
        } catch (final ReCaptchaException e) {
            throw new IOException("Request failed: " + url, e);
        }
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
