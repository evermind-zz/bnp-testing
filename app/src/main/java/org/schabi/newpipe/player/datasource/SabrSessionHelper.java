package org.schabi.newpipe.player.datasource;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.services.youtube.sabr.DownloaderSabrTransport;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.util.potoken.PoTokenProviderImpl;
import com.github.bravepipeproject.sabr.Base64Url;
import com.github.bravepipeproject.sabr.exception.SabrException;
import com.github.bravepipeproject.sabr.SabrFormat;
import com.github.bravepipeproject.sabr.SabrSession;
import com.github.bravepipeproject.sabr.SabrStreamInfo;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Selects SABR formats and creates protocol sessions (BravePipe adaptation). */
public final class SabrSessionHelper {
    private static final String TAG = "SabrSessionHelper";

    private SabrSessionHelper() {
    }

    /**
     * Build a {@link SabrSourceSpec} for playback: pick the preferred video format (by itag,
     * else highest resolution) and the best audio format of the preferred codec group (highest
     * bitrate, preferring the audio stream the resolver selected when given).
     */
    @NonNull
    public static SabrSourceSpec createSourceSpec(@NonNull final String videoId,
                                                  final int preferredVideoItag,
                                                  @NonNull final List<AudioStream> audioStreams,
                                                  @Nullable final SabrStreamInfo extractorInfo)
            throws IOException, ExtractionException {
        if (!isUsableExtractorInfo(extractorInfo, videoId)) {
            throw new IOException("SABR extractor info is missing for " + videoId);
        }
        final SabrStreamInfo info = Objects.requireNonNull(extractorInfo);

        SabrFormat preferredVideo = null;
        for (final SabrFormat format : info.getFormats()) {
            if (!format.isVideo()) {
                continue;
            }
            if (format.getItag() == preferredVideoItag) {
                preferredVideo = format;
                break;
            }
        }
        if (preferredVideo == null) {
            preferredVideo = pickBestVideo(info);
        }
        final SabrFormat bootstrapAudio = pickBootstrapAudio(info, audioStreams);
        if (preferredVideo == null || bootstrapAudio == null) {
            throw new IOException("Could not select SABR formats for " + videoId);
        }

        // Audio codec group of the bootstrap format (same mime type): selectable tracks.
        final List<SabrFormat> audioFormats = new ArrayList<>();
        for (final SabrFormat format : info.getFormats()) {
            if (format.isAudio() && sameCodecGroup(format, bootstrapAudio)) {
                audioFormats.add(format);
            }
        }
        return new SabrSourceSpec(videoId, info,
                bootstrapAudio, audioFormats, Collections.singletonList(preferredVideo),
                preferredVideo, null, null, null, null, Collections.<com.github.bravepipeproject.sabr.media.SabrMediaSegment>emptyList());
    }

    @NonNull
    static SabrSession getOrCreateSession(@NonNull final Context context,
                                          @NonNull final SabrSourceSpec spec)
            throws IOException, SabrException {
        final File spool = new File(context.getCacheDir(),
                "sabr-segments/" + spec.getVideoId() + '-' + System.nanoTime());
        final SabrSession created = new SabrSession(spec.getInfo(),
                DownloaderSabrTransport.fromNewPipeDownloader(), spool);
        byte[] resolvedToken = spec.getInfo().getPoToken();
        if (resolvedToken == null || resolvedToken.length == 0) {
            resolvedToken = mintPoToken(spec.getVideoId());
        }
        if (resolvedToken == null || resolvedToken.length == 0) {
            throw new SabrLogicException("SABR PO token provider returned no token for video="
                    + spec.getVideoId());
        }
        created.setPoToken(resolvedToken);
        created.setInfoReloader(SabrPlayerReloader.INSTANCE);
        return created;
    }

    @Nullable
    static byte[] mintPoToken(@NonNull final String videoId) {
        try {
            final org.schabi.newpipe.extractor.services.youtube.PoTokenResult result =
                    PoTokenProviderImpl.INSTANCE.getWebClientPoToken(videoId);
            if (result == null || result.playerRequestPoToken == null
                    || result.playerRequestPoToken.isEmpty()) {
                return null;
            }
            return Base64Url.decode(result.playerRequestPoToken);
        } catch (final Exception e) {
            Log.w(TAG, "Could not mint SABR PO token for " + videoId, e);
            return null;
        }
    }

    private static boolean isUsableExtractorInfo(@Nullable final SabrStreamInfo info,
                                                 @NonNull final String videoId) {
        return info != null && videoId.equals(info.getVideoId())
                && info.getServerAbrStreamingUrl() != null
                && !info.getServerAbrStreamingUrl().isEmpty() && !info.getFormats().isEmpty();
    }

    @Nullable
    private static SabrFormat pickBestVideo(@NonNull final SabrStreamInfo info) {
        SabrFormat best = null;
        for (final SabrFormat format : info.getFormats()) {
            if (!format.isVideo()) {
                continue;
            }
            if (best == null
                    || format.getHeight() < best.getHeight()
                    || (format.getHeight() == best.getHeight()
                    && format.getBitrate() < best.getBitrate())) {
                best = format;
            }
        }
        return best;
    }

    @Nullable
    private static SabrFormat pickBootstrapAudio(@NonNull final SabrStreamInfo info,
                                                 @NonNull final List<AudioStream> audioStreams) {
        // Prefer the audio itag of the resolver-selected stream when it carries one.
        for (final AudioStream stream : audioStreams) {
            if (stream.getItagItem() == null) {
                continue;
            }
            final boolean streamDrc = stream.getItagItem().isDrc() != null
                    && stream.getItagItem().isDrc();
            for (final SabrFormat format : info.getFormats()) {
                if (format.isAudio() && format.getItag() == stream.getItagItem().id
                        && format.isDrc() == streamDrc
                        && (format.getAudioTrackId() == null
                        || format.getAudioTrackId().equals(stream.getAudioTrackId()))) {
                    return format;
                }
            }
        }
        SabrFormat best = null;
        for (final SabrFormat format : info.getFormats()) {
            if (format.isAudio() && !format.isDrc()
                    && (best == null || format.getBitrate() > best.getBitrate())) {
                best = format;
            }
        }
        if (best == null) {
            for (final SabrFormat format : info.getFormats()) {
                if (format.isAudio()
                        && (best == null || format.getBitrate() > best.getBitrate())) {
                    best = format;
                }
            }
        }
        return best;
    }

    private static boolean sameCodecGroup(@NonNull final SabrFormat a,
                                          @NonNull final SabrFormat b) {
        return Objects.equals(codecOf(a), codecOf(b));
    }

    /** Codec token from {@code codecs="..."} (e.g. opus, mp4a.40.2), else container prefix. */
    @Nullable
    private static String codecOf(@NonNull final SabrFormat format) {
        final String mime = format.getMimeType();
        if (mime != null) {
            final int start = mime.indexOf("codecs=\"");
            if (start >= 0) {
                final int end = mime.indexOf('"', start + 8);
                if (end > start + 8) {
                    return mime.substring(start + 8, end);
                }
            }
            final int semi = mime.indexOf(';');
            return (semi < 0 ? mime : mime.substring(0, semi)).trim();
        }
        if (format.getCodec() != null && !format.getCodec().isEmpty()) {
            return format.getCodec();
        }
        return null;
    }
}
