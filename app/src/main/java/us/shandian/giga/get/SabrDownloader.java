package us.shandian.giga.get;

import android.util.Log;

import org.schabi.newpipe.extractor.services.youtube.PoTokenResult;
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamExtractor;
import org.schabi.newpipe.extractor.services.youtube.sabr.DownloaderSabrTransport;
import org.schabi.newpipe.streams.io.SharpStream;
import org.schabi.newpipe.util.potoken.PoTokenProviderImpl;
import com.github.bravepipeproject.sabr.Base64Url;
import com.github.bravepipeproject.sabr.SabrAttestationRetryHandler;
import com.github.bravepipeproject.sabr.SabrFormat;
import com.github.bravepipeproject.sabr.SabrFormatTimeline;
import com.github.bravepipeproject.sabr.SabrInfoReloader;
import com.github.bravepipeproject.sabr.SabrRequest;
import com.github.bravepipeproject.sabr.SabrRequestCoordinator;
import com.github.bravepipeproject.sabr.SabrSession;
import com.github.bravepipeproject.sabr.SabrStreamInfo;
import com.github.bravepipeproject.sabr.exception.SabrAttestationException;
import com.github.bravepipeproject.sabr.exception.SabrProtocolException;
import com.github.bravepipeproject.sabr.media.SabrMediaSegment;
import com.github.bravepipeproject.sabr.media.SabrSelfInitializingSegment;
import com.github.bravepipeproject.sabr.protocol.SabrStreamingResponseReader;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Session-driven SABR downloader, modelled on PipePipeClient's {@code SabrDownloader}:
 * one {@link SabrSession} for all resources, preparation then playback requests, segments
 * written to per-resource temp files with a persisted per-resource checkpoint (in
 * {@link SabrMissionState}, carried by {@code mission.braveArbitraryData}), then copied into
 * the mission storage so the mission's normal post-processing (muxing) applies.
 *
 * <p>Runs as the mission's init thread (see {@code DownloadMission.start()}), replacing the
 * range-request initializer/workers for SABR resources only.</p>
 */
final class SabrDownloader implements Runnable {
    private static final String TAG = "SabrDownloader";
    private static final int MAX_INITIALIZATION_BYTES = 4 * 1024 * 1024;
    private static final int MAX_NO_PROGRESS_RESPONSES = 12;
    private static final long IDLE_POLL_MS = 250L;
    private static final int MAX_NETWORK_RETRIES = 3;
    private static final int MAX_PENDING_SEGMENTS = 64;

    private final DownloadMission mission;
    private SabrMissionState state;
    private List<Target> targets;
    private boolean postLive;

    SabrDownloader(@NonNull final DownloadMission mission) {
        this.mission = mission;
    }

    @Override
    public void run() {
        try {
            download();
        } catch (final InterruptedIOException | InterruptedException e) {
            Log.d(TAG, "SABR download stopped for " + mission.storage.getName());
        } catch (final Exception e) {
            Log.e(TAG, "SABR download failed", e);
            if (mission.running) {
                mission.notifyError(e);
            }
        }
    }

    private void download() throws Exception {
        ensureRunning();
        final MissionRecoveryInfo[] recoveries = validateRecoveryInfo();
        final SabrStreamInfo info = resolveInfo(recoveries);
        postLive = info.isPostLive();
        state = getOrCreateState(info);

        targets = buildTargets(info, recoveries);
        final long expectedLength = expectedLength(targets);
        prepareMission(expectedLength);
        restoreTargets(targets);

        final SabrSession session = new SabrSession(info,
                DownloaderSabrTransport.fromNewPipeDownloader(), spoolDir());
        byte[] token = info.getPoToken();
        if (token == null || token.length == 0) {
            token = mintPoToken(info.getVideoId());
        }
        if (token == null || token.length == 0) {
            throw new SabrDownloadException(SabrDownloadException.Reason.PROTECTED,
                    "SABR download failed: SABR info has no player PO token");
        }
        session.setPoToken(token);
        session.setInfoReloader(new SabrInfoReloader() {
            @Nullable
            @Override
            public SabrStreamInfo reload(@NonNull final String videoId,
                                         @NonNull final String reloadToken) {
                try {
                    return YoutubeStreamExtractor.fetchSabrInfoForReload(videoId, reloadToken);
                } catch (final Exception e) {
                    return null;
                }
            }
        });
        final SabrRequestCoordinator coordinator = new SabrRequestCoordinator(session,
                new AttestationHandler(info.getVideoId()), null);

        try {
            prepareInitializations(coordinator, session);
            downloadSegments(coordinator);
        } finally {
            closeTargets();
        }

        finishMission();
    }

    //region Mission setup

    @NonNull
    private MissionRecoveryInfo[] validateRecoveryInfo() throws SabrDownloadException {
        final MissionRecoveryInfo[] recoveries = mission.recoveryInfo;
        if (recoveries == null || recoveries.length != mission.urls.length) {
            throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                    "SABR download failed: missing or mismatched recovery info");
        }
        for (final MissionRecoveryInfo recovery : recoveries) {
            if (recovery == null || !recovery.isSabr()) {
                throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                        "SABR download failed: mixed SABR/non-SABR resources are not supported");
            }
        }
        return recoveries;
    }

    @NonNull
    private SabrStreamInfo resolveInfo(@NonNull final MissionRecoveryInfo[] recoveries)
            throws SabrDownloadException {
        for (final MissionRecoveryInfo recovery : recoveries) {
            if (recovery.getDeliveryMethodInfo() instanceof SabrStreamInfo) {
                return (SabrStreamInfo) recovery.getDeliveryMethodInfo();
            }
        }
        throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                "SABR download failed: missing SABR info in recovery info");
    }

    @NonNull
    private SabrMissionState getOrCreateState(@NonNull final SabrStreamInfo info) {
        SabrMissionState existing = null;
        if (mission.braveArbitraryData instanceof SabrMissionState) {
            existing = (SabrMissionState) mission.braveArbitraryData;
        }
        if (existing == null) {
            existing = new SabrMissionState();
            existing.info = info;
            existing.workDirPath = workDirectory().getAbsolutePath();
            mission.braveArbitraryData = existing;
        } else {
            existing.info = info;
        }
        return existing;
    }

    @NonNull
    private List<Target> buildTargets(@NonNull final SabrStreamInfo info,
                                      @NonNull final MissionRecoveryInfo[] recoveries)
            throws SabrDownloadException {
        final File workDir = workDirectory();
        if (!workDir.exists() && !workDir.mkdirs()) {
            throw new SabrDownloadException(SabrDownloadException.Reason.STORAGE,
                    "SABR download failed: could not create temporary directory");
        }
        final List<Target> result = new ArrayList<Target>();
        for (int i = 0; i < recoveries.length; i++) {
            final MissionRecoveryInfo recovery = recoveries[i];
            final SabrFormat format;
            if (recovery.getKind() == 'a') {
                format = findAudioFormat(info, recovery);
            } else if (recovery.getKind() == 'v') {
                format = findVideoFormat(info, recovery);
            } else {
                throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                        "SABR download failed: unsupported resource kind " + recovery.getKind());
            }
            result.add(new Target(i, format, new File(workDir, "input-" + i + ".media")));
        }
        return result;
    }

    @NonNull
    private SabrFormat findAudioFormat(@NonNull final SabrStreamInfo info,
                                       @NonNull final MissionRecoveryInfo recovery)
            throws SabrDownloadException {
        for (final SabrFormat format : info.getFormats()) {
            if (format.isAudio() && format.isDrc() == recovery.isDrc()
                    && (recovery.getItag() <= 0 || format.getItag() == recovery.getItag())
                    && (recovery.getAudioTrackId() == null
                    || recovery.getAudioTrackId().equals(format.getAudioTrackId()))) {
                return format;
            }
        }
        throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                "SABR download failed: could not resolve audio itag " + recovery.getItag());
    }

    @NonNull
    private SabrFormat findVideoFormat(@NonNull final SabrStreamInfo info,
                                       @NonNull final MissionRecoveryInfo recovery)
            throws SabrDownloadException {
        for (final SabrFormat format : info.getFormats()) {
            if (format.isVideo()
                    && (recovery.getItag() <= 0 || format.getItag() == recovery.getItag())) {
                return format;
            }
        }
        throw new SabrDownloadException(SabrDownloadException.Reason.FORMAT,
                "SABR download failed: could not resolve video itag " + recovery.getItag());
    }

    private long expectedLength(@NonNull final List<Target> targets) {
        long total = 0;
        for (final Target target : targets) {
            if (target.format.getContentLength() <= 0) {
                return 0;
            }
            total += target.format.getContentLength();
        }
        return total;
    }

    private void prepareMission(final long expectedLength) {
        mission.done = restoredProgress();
        if (expectedLength > mission.nearLength) {
            mission.nearLength = expectedLength;
        }
        mission.unknownLength = mission.nearLength <= 0;
        state.started = true;
        if (mission.nearLength > 0) {
            mission.length = Math.max(Math.max(mission.length, mission.nearLength), mission.done);
        }
        mission.current = 0;
        mission.writeThisToFile();
    }

    private long restoredProgress() {
        long total = 0;
        for (final SabrMissionState.Resource resource : state.resources) {
            final File file = resource.tempPath == null ? null : new File(resource.tempPath);
            if (file != null && file.exists() && file.length() >= resource.bytesWritten) {
                total += resource.bytesWritten;
            }
        }
        return total;
    }

    private void restoreTargets(@NonNull final List<Target> targets)
            throws SabrDownloadException {
        for (final Target target : targets) {
            SabrMissionState.Resource checkpoint = null;
            for (final SabrMissionState.Resource resource : state.resources) {
                if (resource.index == target.index
                        && resource.itag == target.format.getItag()
                        && Objects.equals(resource.xtags, target.format.getXtags())
                        && Objects.equals(resource.tempPath, target.file.getAbsolutePath())
                        && resource.nextSequence > 0
                        && resource.lastModified == target.format.getLastModified()
                        && resource.bytesWritten >= resource.initializationBytes
                        && resource.initializationBytes >= 0
                        && resource.initializationBytes <= MAX_INITIALIZATION_BYTES
                        && target.file.exists()
                        && target.file.length() >= resource.bytesWritten) {
                    checkpoint = resource;
                    break;
                }
            }
            if (checkpoint == null) {
                if (target.file.exists() && !target.file.delete()) {
                    throw new SabrDownloadException(SabrDownloadException.Reason.STORAGE,
                            "SABR download failed: could not reset " + target.file);
                }
                continue;
            }
            try (RandomAccessFile file = new RandomAccessFile(target.file, "rw")) {
                file.setLength(checkpoint.bytesWritten);
                if (checkpoint.initializationBytes > 0) {
                    final byte[] initialization =
                            new byte[checkpoint.initializationBytes];
                    file.seek(0);
                    file.readFully(initialization);
                    target.initializationData = initialization;
                    target.initializationWritten = true;
                }
            } catch (final IOException e) {
                throw new SabrDownloadException(SabrDownloadException.Reason.STORAGE,
                        "SABR download failed: could not restore temporary media", e);
            }
            target.nextWriteSequence = checkpoint.nextSequence;
            target.resumed = true;
        }
        for (final Target target : targets) {
            target.output();
        }
    }

    //endregion

    //region Segment download

    private void prepareInitializations(@NonNull final SabrRequestCoordinator coordinator,
                                        @NonNull final SabrSession session) throws Exception {
        if (!postLive) {
            boolean allWritten = true;
            for (final Target target : targets) {
                if (!target.initializationWritten) {
                    allWritten = false;
                    break;
                }
            }
            if (allWritten) {
                observeInitializations();
                return;
            }
        }
        final List<SabrFormat> formats = new ArrayList<SabrFormat>();
        for (final Target target : targets) {
            formats.add(target.format);
        }
        requestWithNetworkRetry(coordinator, SabrRequest.preparation(0L, formats),
                () -> {
                    if (postLive) {
                        return installPostLiveTimelines(session)
                                && allInitialized();
                    }
                    observeInitializations();
                    return allInitialized();
                });
        observeInitializations();
        if (postLive) {
            if (!installPostLiveTimelines(session)) {
                throw new SabrDownloadException(SabrDownloadException.Reason.STALLED,
                        "SABR download stalled: post-live window was not returned");
            }
        }
    }

    private boolean allInitialized() {
        for (final Target target : targets) {
            if (!target.initializationWritten) {
                return false;
            }
        }
        return true;
    }

    private void observeInitializations() {
        for (final Target target : targets) {
            if (target.initializationData != null && target.timeline == null && !postLive) {
                try {
                    target.timeline = SabrFormatTimeline.parse(target.format,
                            target.initializationData);
                } catch (final Exception e) {
                    // Timeline is parsed again (and fails loudly) when actually needed.
                }
            }
        }
    }

    private boolean installPostLiveTimelines(@NonNull final SabrSession session) {
        boolean ok = true;
        for (final Target target : targets) {
            if (target.timeline != null) {
                continue;
            }
            final SabrFormatTimeline timeline =
                    SabrFormatTimeline.fromLiveMetadata(session, target.format);
            if (timeline == null) {
                ok = false;
                continue;
            }
            target.timeline = timeline;
            if (!target.resumed) {
                target.nextWriteSequence = timeline.getStartSequence();
            } else {
                target.nextWriteSequence =
                        Math.max(target.nextWriteSequence, timeline.getStartSequence());
            }
            while (!target.pending.isEmpty()
                    && target.pending.firstKey() < target.nextWriteSequence) {
                target.pending.pollFirstEntry();
            }
            try {
                flushPending(target);
            } catch (final IOException e) {
                ok = false;
            }
        }
        return ok;
    }

    private void downloadSegments(@NonNull final SabrRequestCoordinator coordinator)
            throws Exception {
        observeInitializations();
        int noProgressResponses = 0;
        while (true) {
            ensureRunning();
            if (isDownloadComplete()) {
                break;
            }
            final long playerTimeMs = downloadPlayerTimeMs();
            final List<SabrRequest.Track> tracks = new ArrayList<SabrRequest.Track>();
            for (final Target target : targets) {
                tracks.add(SabrRequest.Track.of(target.format, target.timeline,
                        target.nextWriteSequence - 1));
            }
            final int[] sequencesBefore = new int[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                sequencesBefore[i] = targets.get(i).nextWriteSequence;
            }
            requestWithNetworkRetry(coordinator,
                    SabrRequest.playback(playerTimeMs, 1.0f, tracks), null);
            if (isDownloadComplete()) {
                break;
            }
            boolean progress = false;
            for (int i = 0; i < targets.size(); i++) {
                if (targets.get(i).nextWriteSequence > sequencesBefore[i]) {
                    progress = true;
                    break;
                }
            }
            if (progress) {
                noProgressResponses = 0;
            } else if (++noProgressResponses >= MAX_NO_PROGRESS_RESPONSES) {
                throw new SabrDownloadException(SabrDownloadException.Reason.STALLED,
                        "SABR download stalled: no sequence advanced after "
                                + MAX_NO_PROGRESS_RESPONSES + " responses");
            } else {
                Thread.sleep(IDLE_POLL_MS);
            }
        }
    }

    private boolean isDownloadComplete() {
        for (final Target target : targets) {
            if (target.timeline == null
                    || target.nextWriteSequence <= target.timeline.getEndSequence()) {
                return false;
            }
        }
        return true;
    }

    private long downloadPlayerTimeMs() {
        long playerTime = Long.MAX_VALUE;
        for (final Target target : targets) {
            if (target.timeline != null
                    && target.nextWriteSequence <= target.timeline.getEndSequence()) {
                playerTime = Math.min(playerTime,
                        target.timeline.getStartMs(target.nextWriteSequence));
            }
        }
        return playerTime == Long.MAX_VALUE ? 0 : playerTime;
    }

    private void requestWithNetworkRetry(@NonNull final SabrRequestCoordinator coordinator,
                                         @NonNull final SabrRequest request,
                                         @Nullable final java.util.function.BooleanSupplier progress)
            throws Exception {
        int attempts = 0;
        while (true) {
            try {
                if (progress != null) {
                    coordinator.request(request, this::acceptSegment, progress);
                } else {
                    coordinator.request(request, this::acceptSegment);
                }
                return;
            } catch (final SabrAttestationException e) {
                throw new SabrDownloadException(SabrDownloadException.Reason.PROTECTED,
                        "SABR download failed: attestation rejected", e);
            } catch (final SabrProtocolException e) {
                throw new SabrDownloadException(SabrDownloadException.Reason.PROTOCOL,
                        "SABR download failed: " + e.getMessage(), e);
            } catch (final IOException e) {
                if (isRetryableNetworkError(e) && ++attempts <= MAX_NETWORK_RETRIES) {
                    ensureRunning();
                    Thread.sleep(1000L * attempts);
                    continue;
                }
                if (e.getMessage() != null && e.getMessage().contains("no-progress")) {
                    throw new SabrDownloadException(SabrDownloadException.Reason.STALLED,
                            "SABR download stalled: " + e.getMessage(), e);
                }
                throw e;
            }
        }
    }

    private static boolean isRetryableNetworkError(@NonNull final IOException error) {
        return error instanceof UnknownHostException
                || error instanceof ConnectException
                || error instanceof SocketTimeoutException
                || error instanceof SocketException;
    }

    //endregion

    //region Segment writer

    private void acceptSegment(@NonNull final SabrMediaSegment segment)
            throws SabrProtocolException {
        final Target target = targetFor(segment);
        if (target == null) {
            segment.delete();
            return;
        }
        try {
            if (segment.getHeader().isInitSegment()) {
                writeInitialization(target, segment.getData());
                return;
            }
            SabrMediaSegment media = segment;
            if (postLive && media.isComplete()) {
                final byte[] data = media.getData();
                final int initEnd = SabrSelfInitializingSegment.initializationEnd(data);
                if (initEnd > 0) {
                    if (!target.initializationWritten) {
                        writeInitializationDirect(target,
                                Arrays.copyOfRange(data, 0, initEnd));
                    }
                    media = SabrMediaSegment.InternalAccess.fromBytes(media.getHeader(),
                            Arrays.copyOfRange(data, initEnd, data.length));
                    segment.delete();
                }
            }
            final int sequence = media.getHeader().getSequenceNumber();
            if (sequence < target.nextWriteSequence) {
                media.delete();
                return;
            }
            if (target.pending.size() > MAX_PENDING_SEGMENTS) {
                throw new SabrProtocolException("SABR download pending segments exceeded cap");
            }
            final SabrMediaSegment previous = target.pending.put(sequence, media);
            if (previous != null && previous != media) {
                previous.delete();
            }
            flushPending(target);
        } catch (final IOException e) {
            throw new SabrProtocolException("SABR download write failed", e);
        } finally {
            if (segment.getHeader().isInitSegment()) {
                segment.delete();
            }
        }
    }

    @Nullable
    private Target targetFor(@NonNull final SabrMediaSegment segment) {
        for (final Target target : targets) {
            if (target.format.getItag() == segment.getHeader().getItag()
                    && (target.format.getXtags() == null
                    || segment.getHeader().getXtags() == null
                    || target.format.getXtags().equals(segment.getHeader().getXtags()))) {
                return target;
            }
        }
        return null;
    }

    private void writeInitialization(@NonNull final Target target, @NonNull final byte[] data)
            throws IOException, SabrProtocolException {
        if (target.initializationWritten) {
            return;
        }
        target.output().write(data);
        target.output().flush();
        target.initializationWritten = true;
        target.initializationData = data;
        if (!postLive) {
            try {
                target.timeline = SabrFormatTimeline.parse(target.format, data);
            } catch (final SabrProtocolException e) {
                throw new SabrDownloadException(SabrDownloadException.Reason.INITIALIZATION,
                        "SABR download failed: could not parse initialization for itag="
                                + target.format.getItag(), e);
            }
        }
        reportBytes(target, data.length);
        flushPending(target);
    }

    private void writeInitializationDirect(@NonNull final Target target,
                                           @NonNull final byte[] data) throws IOException {
        target.output().write(data);
        target.output().flush();
        target.initializationWritten = true;
        target.initializationData = data;
        reportBytes(target, data.length);
    }

    private void flushPending(@NonNull final Target target) throws IOException {
        if (!target.initializationWritten || target.timeline == null) {
            return;
        }
        SabrMediaSegment segment;
        while ((segment = target.pending.remove(target.nextWriteSequence)) != null) {
            try (java.io.InputStream in = segment.openStream()) {
                final byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (!mission.running) {
                        throw new InterruptedIOException("SABR download paused");
                    }
                    target.output().write(buffer, 0, read);
                    reportBytes(target, read);
                }
                target.output().flush();
            } finally {
                segment.delete();
            }
            target.nextWriteSequence++;
            // Checkpoint only at segment boundaries: bytesWritten then matches
            // nextWriteSequence exactly, so a resume re-fetches at most one segment.
            updateCheckpoint(target);
        }
    }

    private void reportBytes(@NonNull final Target target, final long delta) {
        if (delta <= 0) {
            return;
        }
        if (mission.nearLength > 0) {
            mission.length = Math.max(Math.max(mission.length, mission.nearLength),
                    mission.done + delta);
            mission.unknownLength = false;
        }
        mission.notifyProgress(delta);
    }

    private void updateCheckpoint(@NonNull final Target target) {
        // Publish a fresh list copy (never mutate in place): the mission file may be
        // serialized concurrently by notifyProgress/writeThisToFileAsync.
        final java.util.List<SabrMissionState.Resource> updated =
                new java.util.ArrayList<SabrMissionState.Resource>();
        for (final SabrMissionState.Resource existing : state.resources) {
            if (existing.index == target.index) {
                final SabrMissionState.Resource copy = new SabrMissionState.Resource();
                copy.index = existing.index;
                copy.itag = existing.itag;
                copy.xtags = existing.xtags;
                copy.tempPath = existing.tempPath;
                copy.lastModified = existing.lastModified;
                copy.nextSequence = target.nextWriteSequence;
                copy.bytesWritten = target.file.length();
                copy.initializationBytes = target.initializationWritten
                                && target.initializationData != null
                        ? target.initializationData.length : existing.initializationBytes;
                updated.add(copy);
            } else {
                updated.add(existing);
            }
        }
        boolean found = false;
        for (final SabrMissionState.Resource resource : updated) {
            if (resource.index == target.index) {
                found = true;
                break;
            }
        }
        if (!found) {
            final SabrMissionState.Resource created = new SabrMissionState.Resource();
            created.index = target.index;
            created.itag = target.format.getItag();
            created.xtags = target.format.getXtags();
            created.tempPath = target.file.getAbsolutePath();
            created.lastModified = target.format.getLastModified();
            created.nextSequence = target.nextWriteSequence;
            created.bytesWritten = target.file.length();
            created.initializationBytes = target.initializationWritten
                            && target.initializationData != null
                    ? target.initializationData.length : 0;
            updated.add(created);
        }
        state.resources = updated;
    }

    //endregion

    //region Finish / copy

    private void finishMission() throws Exception {
        ensureRunning();
        long totalBytes = 0;
        mission.offsets = new long[targets.size()];
        for (int i = 0; i < targets.size(); i++) {
            mission.offsets[i] = totalBytes;
            totalBytes += targets.get(i).file.length();
        }
        mission.storage.truncate();
        try (SharpStream out = mission.storage.getStream()) {
            for (final Target target : targets) {
                out.seek(mission.offsets[target.index]);
                try (FileInputStream in = new FileInputStream(target.file)) {
                    final byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        } catch (final IOException e) {
            throw new SabrDownloadException(SabrDownloadException.Reason.STORAGE,
                    "SABR download failed: could not copy media to storage", e);
        }

        if (totalBytes > 0) {
            mission.done = totalBytes;
            mission.length = totalBytes;
        }
        mission.unknownLength = false;
        state.resources.clear();
        state.started = false;
        mission.braveArbitraryData = state;
        // Work directory is deleted by DownloadMission when the mission fully finishes
        // (after post-processing), so a muxer failure can still be retried from temps.
        mission.current = mission.urls.length - 1;
        mission.notifyFinished();
    }

    private void closeTargets() {
        if (targets == null) {
            return;
        }
        for (final Target target : targets) {
            try {
                target.output().flush();
                target.output.close();
            } catch (final Exception ignored) {
            }
            for (final SabrMediaSegment pending : target.pending.values()) {
                pending.delete();
            }
            target.pending.clear();
        }
    }

    private void ensureRunning() throws InterruptedException {
        if (!mission.running || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("SABR download paused");
        }
    }

    @NonNull
    private String workDirectoryPath() {
        if (state != null && state.workDirPath != null) {
            return state.workDirPath;
        }
        final String computed = workDirectory().getAbsolutePath();
        if (state != null) {
            state.workDirPath = computed;
        }
        return computed;
    }

    @NonNull
    private File workDirectory() {
        if (state != null && state.workDirPath != null) {
            return new File(state.workDirPath);
        }
        final File base;
        if (mission.metadata != null && mission.metadata.getParentFile() != null) {
            base = mission.metadata.getParentFile();
        } else {
            base = new File(System.getProperty("java.io.tmpdir", "."));
        }
        final String missionId = mission.timestamp > 0
                ? String.valueOf(mission.timestamp)
                : String.valueOf(mission.storage.getName().hashCode());
        return new File(base, "sabr-downloader/" + missionId);
    }

    @NonNull
    private File spoolDir() {
        return new File(workDirectory(), "spool");
    }

    /** Delete the SABR work directory (temp media + spool) for a mission state path. */
    static void cleanupWorkDir(@Nullable final String workDirPath) {
        if (workDirPath == null) {
            return;
        }
        deleteRecursively(new File(workDirPath));
    }

    private static void deleteRecursively(@NonNull final File file) {
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (final File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        file.delete();
    }

    @Nullable
    static byte[] mintPoToken(@NonNull final String videoId) {
        try {
            final PoTokenResult result =
                    PoTokenProviderImpl.INSTANCE.getWebClientPoToken(videoId);
            if (result == null || result.playerRequestPoToken == null
                    || result.playerRequestPoToken.isEmpty()) {
                return null;
            }
            return Base64Url.decode(result.playerRequestPoToken);
        } catch (final Exception e) {
            Log.w(TAG, "Could not mint SABR PO token", e);
            return null;
        }
    }

    private static final class AttestationHandler implements SabrAttestationRetryHandler {
        @NonNull
        private final String videoId;
        private int retriesRemaining = 3;

        AttestationHandler(@NonNull final String videoId) {
            this.videoId = videoId;
        }

        @Override
        public synchronized void prepareRetry(
                @NonNull final SabrSession session,
                @NonNull final SabrAttestationException rejectedTokenError)
                throws SabrAttestationException {
            if (retriesRemaining == 0) {
                PoTokenProviderImpl.INSTANCE.invalidateWebClientPoToken();
                throw new SabrAttestationException(
                        "SABR PO token rejected after 3 attestation retries", rejectedTokenError);
            }
            retriesRemaining--;
            session.resetProtocolState();
            PoTokenProviderImpl.INSTANCE.invalidateWebClientPoToken();
            final byte[] minted = mintPoToken(videoId);
            if (minted == null || minted.length == 0) {
                throw new SabrAttestationException("Could not mint fresh SABR PO token",
                        rejectedTokenError);
            }
            session.setPoToken(minted);
        }

        @Override
        public synchronized void onMediaReceived() {
            retriesRemaining = 3;
        }
    }

    private final class Target {
        @NonNull
        private final int index;
        @NonNull
        private final SabrFormat format;
        @NonNull
        private final File file;
        @Nullable
        private FileOutputStream output;
        @NonNull
        private final TreeMap<Integer, SabrMediaSegment> pending =
                new TreeMap<Integer, SabrMediaSegment>();
        private int nextWriteSequence = 1;
        private boolean resumed;
        private boolean initializationWritten;
        @Nullable
        private byte[] initializationData;
        @Nullable
        private SabrFormatTimeline timeline;

        Target(final int index, @NonNull final SabrFormat format, @NonNull final File file)
                throws SabrDownloadException {
            this.index = index;
            this.format = format;
            this.file = file;
        }

        @NonNull
        FileOutputStream output() throws SabrDownloadException {
            if (output == null) {
                try {
                    output = new FileOutputStream(file, true);
                } catch (final IOException e) {
                    throw new SabrDownloadException(SabrDownloadException.Reason.STORAGE,
                            "SABR download failed: could not open temporary media", e);
                }
            }
            return output;
        }
    }
}
