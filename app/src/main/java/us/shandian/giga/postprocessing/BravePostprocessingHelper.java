package us.shandian.giga.postprocessing;

import org.schabi.newpipe.streams.io.SharpStream;
import org.schabi.newpipe.streams.io.StoredFileHelper;

import java.io.IOException;

/**
 * BravePipe additions to the {@link Postprocessing} pipeline, kept out of
 * the upstream class so upstream merges stay minimal.
 */
public final class BravePostprocessingHelper {

    private static final int SOURCE_OPEN_ATTEMPTS = 10;
    private static final long SOURCE_OPEN_RETRY_DELAY_MS = 1500;

    private BravePostprocessingHelper() {
    }

    /**
     * Opens the mission storage stream, retrying transient SAF failures
     * (the external storage provider occasionally hands out a null
     * descriptor right after a download finishes).
     *
     * @param storage the mission storage to open
     * @return an open stream over the stored file
     * @throws IOException when every attempt fails
     */
    public static SharpStream openStorageStream(final StoredFileHelper storage)
            throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < SOURCE_OPEN_ATTEMPTS; attempt++) {
            try {
                return storage.getStream();
            } catch (final IOException | RuntimeException e) {
                failure = e instanceof IOException
                        ? (IOException) e
                        : new IOException(e);
            }
            if (attempt + 1 < SOURCE_OPEN_ATTEMPTS) {
                try {
                    Thread.sleep(SOURCE_OPEN_RETRY_DELAY_MS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted opening storage stream", e);
                }
            }
        }
        throw failure;
    }
}
