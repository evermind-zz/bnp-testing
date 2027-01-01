package us.shandian.giga.get;

import java.io.IOException;

/** Classified SABR download failure (mirrors PipePipe's SabrDownloadException). */
public final class SabrDownloadException extends IOException {

    public enum Reason {
        FORMAT,
        INITIALIZATION,
        PROTECTED,
        STALLED,
        NETWORK,
        MUXING,
        STORAGE,
        PROTOCOL
    }

    public final Reason reason;

    public SabrDownloadException(final Reason reason, final String message) {
        super(message);
        this.reason = reason;
    }

    public SabrDownloadException(final Reason reason, final String message,
                                  final Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }
}
