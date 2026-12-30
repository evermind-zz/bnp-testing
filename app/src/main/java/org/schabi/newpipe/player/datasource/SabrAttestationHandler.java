package org.schabi.newpipe.player.datasource;

import android.util.Log;

import androidx.annotation.NonNull;

import com.github.bravepipeproject.sabr.SabrAttestationRetryHandler;
import com.github.bravepipeproject.sabr.SabrSession;
import com.github.bravepipeproject.sabr.exception.SabrAttestationException;

import java.io.IOException;

/**
 * Maintains the PO-token recovery budget for one SABR media acquisition, minting fresh
 * tokens through BravePipe's existing WebView PO-token provider.
 */
final class SabrAttestationHandler implements SabrAttestationRetryHandler {
    private static final String TAG = "SabrAttestation";
    private static final int MAX_RETRIES = 3;

    @NonNull
    private final String videoId;
    private int retriesRemaining = MAX_RETRIES;

    SabrAttestationHandler(@NonNull final String videoId) {
        this.videoId = videoId;
    }

    @Override
    public synchronized void prepareRetry(
            @NonNull final SabrSession session,
            @NonNull final SabrAttestationException rejectedTokenError)
            throws SabrAttestationException, IOException {
        if (retriesRemaining == 0) {
            org.schabi.newpipe.util.potoken.PoTokenProviderImpl.INSTANCE
                    .invalidateWebClientPoToken();
            throw new SabrAttestationException(
                    "SABR PO token was rejected after " + MAX_RETRIES
                            + " attestation recovery retries for video=" + videoId,
                    rejectedTokenError);
        }
        retriesRemaining--;
        session.resetProtocolState();
        org.schabi.newpipe.util.potoken.PoTokenProviderImpl.INSTANCE
                .invalidateWebClientPoToken();
        final byte[] minted = SabrSessionHelper.mintPoToken(videoId);
        if (minted == null || minted.length == 0) {
            throw new SabrAttestationException(
                    "SABR PO token recovery failed for video=" + videoId,
                    rejectedTokenError);
        }
        Log.d(TAG, "Minted fresh SABR PO token for " + videoId);
        session.setPoToken(minted);
    }

    @Override
    public synchronized void onMediaReceived() {
        retriesRemaining = MAX_RETRIES;
    }
}
