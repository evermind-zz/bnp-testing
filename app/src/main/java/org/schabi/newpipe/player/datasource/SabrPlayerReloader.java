package org.schabi.newpipe.player.datasource;

import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor;
import com.github.bravepipeproject.sabr.SabrInfoReloader;
import com.github.bravepipeproject.sabr.SabrStreamInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.IOException;

/**
 * Fetches a fresh {@link SabrStreamInfo} when YouTube asks the player to reload (UMP
 * {@code RELOAD_PLAYER_RESPONSE}) by re-running the MWEB player request in the extractor.
 */
final class SabrPlayerReloader implements SabrInfoReloader {

    static final SabrPlayerReloader INSTANCE = new SabrPlayerReloader();

    private SabrPlayerReloader() {
    }

    @Nullable
    @Override
    public SabrStreamInfo reload(@NonNull final String videoId,
                                 @NonNull final String reloadToken)
            throws IOException {
        try {
            return YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, reloadToken);
        } catch (final Exception e) {
            return null;
        }
    }
}
