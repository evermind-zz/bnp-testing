package org.schabi.newpipe.player.datasource;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.bravepipeproject.sabr.SabrFormat;
import com.github.bravepipeproject.sabr.exception.SabrException;
import com.github.bravepipeproject.sabr.SabrFormatTimeline;
import com.github.bravepipeproject.sabr.SabrStreamInfo;
import com.github.bravepipeproject.sabr.SabrRequest;
import com.github.bravepipeproject.sabr.SabrSession;
import com.github.bravepipeproject.sabr.media.SabrMediaSegment;
import com.github.bravepipeproject.sabr.media.SabrSelfInitializingSegment;
import com.github.bravepipeproject.sabr.SabrRequestCoordinator;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** Bridges Media3's segment demand to serialized SABR requests. */
final class SabrMediaBridge {
    private static final String TAG = "SabrMediaBridge";
    private static final int MAX_AHEAD_SEGMENTS = 64;

    private final Context appContext;
    private final SabrSourceSpec spec;
    private final SabrSession session;
    private final boolean postLive;
    private volatile long postLiveDurationMs = -1;
    private final SabrRequestCoordinator requestCoordinator;
    private final ReentrantLock transactionLock = new ReentrantLock(true);
    private final Map<SabrSegmentKey, SabrMediaSegment> ahead = new LinkedHashMap<>();
    private final Map<SabrFormat, Integer> nextSequences =
            new ConcurrentHashMap<>();

    private volatile Selection selection;
    @Nullable private volatile SabrFormatTimeline audioTimeline;
    @Nullable private volatile SabrFormatTimeline videoTimeline;
    private volatile boolean stopped;

    SabrMediaBridge(@NonNull final Context context,
                    @NonNull final SabrSession session,
                    @NonNull final SabrSourceSpec spec) {
        appContext = context.getApplicationContext();
        this.spec = spec;
        this.session = session;
        postLive = spec.isPostLive();
        requestCoordinator = new SabrRequestCoordinator(
                session,
                new SabrAttestationHandler(spec.getVideoId()),
                this::publishBackoff);
        selection = new Selection(spec.getBootstrapAudioFormat(),
                spec.getBootstrapVideoFormat(), true, true);
    }

    void setSelection(@Nullable final SabrFormat audio,
                      @Nullable final SabrFormat video,
                      final boolean audioActive,
                      final boolean videoActive) {
        final Selection previous = selection;
        selection = new Selection(audio,
                video == null ? previous.video : video,
                audioActive, videoActive);
    }

    @NonNull
    SabrFormatTimeline getTimeline(@NonNull final SabrFormat format) {
        final SabrFormatTimeline timeline = format.isAudio()
                ? audioTimeline : videoTimeline;
        if (timeline == null) {
            throw new IllegalStateException("SABR timeline is not ready: itag="
                    + format.getItag());
        }
        return timeline;
    }

    boolean hasTimelines() {
        return audioTimeline != null && videoTimeline != null;
    }

    @Nullable
    SabrFormatTimeline getAudioTimeline() {
        return audioTimeline;
    }

    @Nullable
    SabrFormatTimeline getVideoTimeline() {
        return videoTimeline;
    }

    /**
     * Hands the timelines of a previous preparation to a freshly created bridge.
     *
     * <p>The generated DASH manifest describes exactly the segment timeline the manifest was built
     * from, so a source that is prepared again has to serve that same timeline instead of asking
     * for a new preparation response.
     */
    void restoreTimelines(@Nullable final SabrFormatTimeline audio,
                          @Nullable final SabrFormatTimeline video) {
        if (audioTimeline == null) {
            audioTimeline = audio;
        }
        if (videoTimeline == null) {
            videoTimeline = video;
        }
    }

    /** Prepares timelines while retaining media returned around the initial position. */
    void prepareTimelines(final long initialPositionMs) throws IOException, SabrException {
        final List<SabrFormat> formats = new ArrayList<>(2);
        formats.add(spec.getBootstrapAudioFormat());
        formats.add(spec.getBootstrapVideoFormat());
        final SabrRequest request = SabrRequest.preparation(
                Math.max(0, initialPositionMs), formats, 1L);
        // Post-live SABR has no sidx/Cues: the timeline comes from LIVE_METADATA and
        // FORMAT_INITIALIZATION_METADATA, so it can be ready before the initialization data.
        try {
            requestOnce(request, spec.getBootstrapAudioFormat(), postLive
                    ? () -> (installPostLiveTimelines()
                            && spec.getInitializationData(spec.getBootstrapAudioFormat()) != null
                            && spec.getInitializationData(spec.getBootstrapVideoFormat()) != null)
                            || stopped
                    : () -> hasTimelines() || stopped);
        } catch (final InterruptedIOException cancellation) {
            throw cancellation;
        } catch (final IOException error) {
            if (stopped) {
                throw error;
            }
            throw new IOException("SABR preparation failed: "
                    + describePreparation(initialPositionMs), error);
        }
    }

    @NonNull
    private String describePreparation(final long initialPositionMs) {
        return "video=" + spec.getVideoId()
                + ", postLive=" + postLive
                + ", playerMs=" + initialPositionMs
                + ", audioTimeline=" + (audioTimeline != null)
                + ", videoTimeline=" + (videoTimeline != null)
                + ", audioInit=" + (spec.getInitializationData(
                        spec.getBootstrapAudioFormat()) != null)
                + ", videoInit=" + (spec.getInitializationData(
                        spec.getBootstrapVideoFormat()) != null)
                + ", live=" + session.isLive()
                + ", trace=" + session.getDiagnosticTrace();
    }

    private boolean installPostLiveTimelines() {
        final SabrFormatTimeline audio = SabrFormatTimeline.fromLiveMetadata(
                session, spec.getBootstrapAudioFormat());
        final SabrFormatTimeline video = SabrFormatTimeline.fromLiveMetadata(
                session, spec.getBootstrapVideoFormat());
        if (audio == null || video == null) {
            return false;
        }
        audioTimeline = audio;
        videoTimeline = video;
        final long windowStart = Math.max(0, session.getLiveSeekableStartTimeMs());
        final long windowEnd = Math.max(session.getLiveSeekableEndTimeMs(),
                Math.max(session.getLiveHeadTimeMs(), windowStart));
        postLiveDurationMs = Math.max(1, windowEnd - windowStart);
        session.addDiagnosticEvent("post_live_timeline"
                + " startMs=" + windowStart
                + " endMs=" + windowEnd
                + " audio=" + audio.getStartSequence() + '-' + audio.getEndSequence()
                + '/' + audio.getSegmentDurationMs()
                + " video=" + video.getStartSequence() + '-' + video.getEndSequence()
                + '/' + video.getSegmentDurationMs());
        return true;
    }

    long getPostLiveDurationMs() {
        return postLiveDurationMs;
    }

    void seedSegments(@NonNull final List<SabrMediaSegment> segments) {
        for (final SabrMediaSegment segment : segments) {
            acceptSegment(segment, spec.getBootstrapAudioFormat());
        }
    }

    @NonNull
    SabrMediaSegment awaitSegment(@NonNull final SabrSegmentKey key)
            throws IOException, SabrException {
        nextSequences.put(key.getFormat(), key.getSequenceNumber());
        while (true) {
            final SabrMediaSegment cached = cachedSegment(key);
            if (cached != null) return cached;

            if (!transactionLock.tryLock()) {
                final SabrMediaSegment arrived = cachedSegment(key);
                if (arrived != null) return arrived;
                throw new SabrSegmentPendingException("SABR request in progress: itag="
                        + key.getFormat().getItag() + ", seq=" + key.getSequenceNumber());
            }
            try {
                final SabrMediaSegment delivered = cachedSegment(key);
                if (delivered != null) return delivered;
                requestFor(key);
            } finally {
                transactionLock.unlock();
            }
        }
    }

    private void requestFor(@NonNull final SabrSegmentKey key)
            throws IOException, SabrException {
        final Selection current = selection;
        final SabrFormat audio = key.getFormat().isAudio()
                ? key.getFormat() : current.audio == null
                ? spec.getBootstrapAudioFormat() : current.audio;
        final long playerTimeMs = Math.max(0,
                getTimeline(key.getFormat()).getStartMs(key.getSequenceNumber()));
        final List<SabrRequest.Track> tracks = new ArrayList<>(2);
        if (current.audioActive || key.getFormat().isAudio()) {
            tracks.add(track(audio));
        }
        if (current.videoActive || key.getFormat().isVideo()) {
            tracks.add(track(current.video));
        }
        requestOnce(SabrRequest.playback(playerTimeMs, 1.0f, tracks, 1L), audio);
    }

    @NonNull
    private SabrRequest.Track track(@NonNull final SabrFormat format) {
        final Integer next = nextSequences.get(format);
        final SabrFormatTimeline timeline = getTimeline(format);
        // Anything below the timeline start means nothing is buffered yet.
        final int bufferedThrough = (next == null ? timeline.getStartSequence() : next) - 1;
        return SabrRequest.Track.of(format, timeline, bufferedThrough);
    }

    private void requestOnce(@NonNull final SabrRequest request,
                             @Nullable final SabrFormat requestedAudio)
            throws IOException, SabrException {
        throwIfStopped();
        requestCoordinator.request(request,
                segment -> acceptSegment(segment, requestedAudio));
    }

    private void requestOnce(@NonNull final SabrRequest request,
                             @Nullable final SabrFormat requestedAudio,
                             @NonNull final BooleanSupplier progressChecker)
            throws IOException, SabrException {
        throwIfStopped();
        requestCoordinator.request(request,
                segment -> acceptSegment(segment, requestedAudio),
                progressChecker);
    }

    void discard(@NonNull final SabrSegmentKey key) {
        final SabrMediaSegment segment;
        synchronized (ahead) {
            segment = ahead.remove(key);
        }
        if (segment != null) segment.delete();
    }

    void stop() {
        stopped = true;
        synchronized (ahead) {
            for (final SabrMediaSegment segment : ahead.values()) segment.delete();
            ahead.clear();
        }
    }

    private void publishBackoff(final long remainingMs) {
        if (remainingMs > 0) {
            Log.d(TAG, "SABR backoff " + remainingMs + "ms video=" + spec.getVideoId());
        }
    }

    private void throwIfStopped() throws IOException {
        if (stopped) throw new IOException("SABR bridge is stopped");
    }

    private void acceptSegment(@NonNull final SabrMediaSegment received,
                               @Nullable final SabrFormat requestedAudio) {
        SabrMediaSegment segment = received;
        if (stopped) {
            segment.delete();
            return;
        }
        final SabrFormat format = formatForSegment(segment, requestedAudio);
        if (format == null) {
            segment.delete();
            return;
        }
        if (segment.getHeader().isInitSegment()) {
            acceptInitialization(format, segment);
            return;
        }
        if (postLive) {
            segment = stripPostLiveInitialization(format, segment);
        }
        // Post-live sequences start at 0; VOD sequences start at 1.
        if (segment.getHeader().getSequenceNumber() < (postLive ? 0 : 1)) {
            segment.delete();
            return;
        }
        cacheMedia(format, segment);
    }

    /**
     * Post-live SABR has no separate initialization segment: each self-initializing media segment
     * starts with {@code ftyp}+{@code moov}. Keeps the first copy as the track initialization and
     * returns the segment without it, so cached media starts at its {@code emsg}/{@code moof}.
     */
    @NonNull
    private SabrMediaSegment stripPostLiveInitialization(
            @NonNull final SabrFormat format,
            @NonNull final SabrMediaSegment segment) {
        // Player sessions spool media to disk, so complete disk-backed segments are read back.
        // Only a progressive segment that is still being written cannot be split.
        if (!segment.isComplete()) {
            return segment;
        }
        final byte[] data = segment.getData();
        final int initializationEnd = SabrSelfInitializingSegment.initializationEnd(data);
        if (initializationEnd <= 0) {
            return segment;
        }
        if (spec.getInitializationData(format) == null) {
            spec.putInitializationData(format, Arrays.copyOfRange(data, 0, initializationEnd));
        }
        final SabrMediaSegment media = SabrMediaSegment.InternalAccess.fromBytes(
                segment.getHeader(), Arrays.copyOfRange(data, initializationEnd, data.length));
        segment.delete();
        return media;
    }

    private void acceptInitialization(@NonNull final SabrFormat format,
                                      @NonNull final SabrMediaSegment segment) {
        final byte[] data = segment.getData();
        spec.putInitializationData(format, data);
        if (postLive) {
            // A post-live initialization segment describes the live encoder state, not the DVR
            // segment index. The finite timeline is built from LIVE_METADATA instead.
            segment.delete();
            return;
        }
        try {
            final SabrFormatTimeline timeline =
                    SabrFormatTimeline.parse(format, data);
            if (format.isAudio()) audioTimeline = timeline;
            else videoTimeline = timeline;
        } catch (final SabrException error) {
            throw new IllegalStateException("Invalid SABR initialization: itag="
                    + format.getItag(), error);
        } finally {
            segment.delete();
        }
    }

    private void cacheMedia(@NonNull final SabrFormat format,
                            @NonNull final SabrMediaSegment segment) {
        final SabrSegmentKey key = SabrSegmentKey.media(
                format, segment.getHeader().getSequenceNumber());
        synchronized (ahead) {
            final SabrMediaSegment previous = ahead.get(key);
            if (previous != null) {
                if (previous != segment) segment.delete();
                return;
            }
            if (stopped) {
                segment.delete();
                return;
            }
            ahead.put(key, segment);
            if (ahead.size() > MAX_AHEAD_SEGMENTS) {
                final Iterator<SabrMediaSegment> iterator = ahead.values().iterator();
                final SabrMediaSegment oldest = iterator.next();
                iterator.remove();
                oldest.delete();
            }
        }
    }

    @Nullable
    private SabrMediaSegment cachedSegment(@NonNull final SabrSegmentKey key) {
        synchronized (ahead) {
            return ahead.get(key);
        }
    }

    @Nullable
    private SabrFormat formatForSegment(
            @NonNull final SabrMediaSegment segment,
            @Nullable final SabrFormat requestedAudio) {
        final int itag = segment.getHeader().getItag();
        final String xtags = segment.getHeader().getXtags();
        for (final SabrFormat video : spec.getVideoFormats()) {
            if (video.getItag() == itag
                    && (xtags == null || Objects.equals(video.getXtags(), xtags))) {
                return video;
            }
        }
        if (requestedAudio != null && requestedAudio.getItag() == itag
                && (xtags == null || Objects.equals(requestedAudio.getXtags(), xtags))) {
            return requestedAudio;
        }
        SabrFormat matchingAudio = null;
        int matchingItags = 0;
        for (final SabrFormat audio : spec.getAudioFormats()) {
            if (audio.getItag() == itag && Objects.equals(audio.getXtags(), xtags)) return audio;
            if (audio.getItag() == itag) {
                matchingAudio = audio;
                matchingItags++;
            }
        }
        return xtags == null && matchingItags == 1 ? matchingAudio : null;
    }

    private static final class Selection {
        @Nullable private final SabrFormat audio;
        @NonNull private final SabrFormat video;
        private final boolean audioActive;
        private final boolean videoActive;

        private Selection(@Nullable final SabrFormat audio,
                          @NonNull final SabrFormat video,
                          final boolean audioActive,
                          final boolean videoActive) {
            this.audio = audio;
            this.video = video;
            this.audioActive = audioActive;
            this.videoActive = videoActive;
        }
    }
}
