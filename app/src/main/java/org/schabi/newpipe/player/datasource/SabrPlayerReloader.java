package org.schabi.newpipe.player.datasource;

import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor;
import org.bravepipe.sabr.SabrInfoReloader;
import org.bravepipe.sabr.SabrStreamInfo;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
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
    public SabrStreamInfo reload(@Nonnull final String videoId,
                                 @Nonnull final String reloadToken)
            throws IOException {
        try {
            return YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, reloadToken);
        } catch (final Exception e) {
            return null;
        }
    }
}
