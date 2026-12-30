package org.schabi.newpipe.player.datasource;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.bravepipeproject.sabr.SabrFormat;
import com.github.bravepipeproject.sabr.SabrFormatTimeline;
import com.github.bravepipeproject.sabr.SabrStreamInfo;
import com.github.bravepipeproject.sabr.media.SabrMediaSegment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Source metadata for one selected video format and one Media3-selectable audio codec group. */
public final class SabrSourceSpec {
    @NonNull private final String videoId;
    @NonNull private final SabrStreamInfo info;
    @NonNull private final SabrFormat bootstrapAudioFormat;
    @NonNull private final List<SabrFormat> audioFormats;
    @NonNull private final List<SabrFormat> videoFormats;
    @NonNull private final SabrFormat bootstrapVideoFormat;
    @NonNull private final Map<String, SabrFormat> formatsByKey;
    @NonNull private final Map<SabrFormat, String> keysByFormat;
    @NonNull private final AtomicReference<byte[]> audioInitializationData =
            new AtomicReference<>();
    @NonNull private final AtomicReference<byte[]> videoInitializationData =
            new AtomicReference<>();
    @NonNull private final AtomicReference<List<SabrMediaSegment>> bootstrapMediaSegments;

    SabrSourceSpec(@NonNull final String videoId,
                   @NonNull final SabrStreamInfo info,
                   @NonNull final SabrFormat bootstrapAudioFormat,
                   @NonNull final List<SabrFormat> audioFormats,
                   @NonNull final List<SabrFormat> videoFormats,
                   @NonNull final SabrFormat bootstrapVideoFormat,
                   @Nullable final byte[] audioInitializationData,
                   @Nullable final byte[] videoInitializationData,
                   @Nullable final SabrFormatTimeline audioTimeline,
                   @Nullable final SabrFormatTimeline videoTimeline,
                   @NonNull final List<SabrMediaSegment> bootstrapMediaSegments) {
        if (audioFormats.isEmpty() || !audioFormats.contains(bootstrapAudioFormat)) {
            throw new IllegalArgumentException("SABR audio codec group is empty");
        }
        this.videoId = videoId;
        this.info = info;
        this.bootstrapAudioFormat = bootstrapAudioFormat;
        this.audioFormats = Collections.unmodifiableList(new ArrayList<>(audioFormats));
        if (videoFormats.isEmpty() || !videoFormats.contains(bootstrapVideoFormat)) {
            throw new IllegalArgumentException("SABR video codec group is empty");
        }
        this.videoFormats = Collections.unmodifiableList(new ArrayList<>(videoFormats));
        this.bootstrapVideoFormat = bootstrapVideoFormat;
        final Map<String, SabrFormat> byKey = new LinkedHashMap<>();
        final Map<SabrFormat, String> byFormat = new ConcurrentHashMap<>();
        for (int i = 0; i < videoFormats.size(); i++) {
            final String key = "v" + i;
            byKey.put(key, videoFormats.get(i));
            byFormat.put(videoFormats.get(i), key);
        }
        for (int i = 0; i < audioFormats.size(); i++) {
            final String key = "a" + i;
            byKey.put(key, audioFormats.get(i));
            byFormat.put(audioFormats.get(i), key);
        }
        formatsByKey = Collections.unmodifiableMap(byKey);
        keysByFormat = Collections.unmodifiableMap(byFormat);
        this.bootstrapMediaSegments = new AtomicReference<>(bootstrapMediaSegments);
        if (audioInitializationData != null) putInitializationData(bootstrapAudioFormat,
                audioInitializationData);
        if (videoInitializationData != null) putInitializationData(bootstrapVideoFormat,
                videoInitializationData);
    }

    SabrSourceSpec(@NonNull final String videoId, @NonNull final SabrStreamInfo info,
                   @NonNull final SabrFormat audio,
                   @NonNull final List<SabrFormat> audios,
                   @NonNull final SabrFormat video,
                   @Nullable final byte[] audioInit, @Nullable final byte[] videoInit,
                   @Nullable final SabrFormatTimeline audioTimeline,
                   @Nullable final SabrFormatTimeline videoTimeline,
                   @NonNull final List<SabrMediaSegment> segments) {
        this(videoId, info, audio, audios, Collections.singletonList(video), video,
                audioInit, videoInit, audioTimeline, videoTimeline, segments);
    }

    @NonNull public String getVideoId() { return videoId; }
    @NonNull public SabrStreamInfo getInfo() { return info; }
    @NonNull
    public SabrFormat getBootstrapAudioFormat() {
        return bootstrapAudioFormat;
    }
    @NonNull public List<SabrFormat> getAudioFormats() { return audioFormats; }
    @NonNull public List<SabrFormat> getVideoFormats() { return videoFormats; }
    @NonNull public SabrFormat getBootstrapVideoFormat() { return bootstrapVideoFormat; }
    /** Compatibility accessor; callers needing a group must use getVideoFormats(). */
    @NonNull public SabrFormat getVideoFormat() { return bootstrapVideoFormat; }
    public boolean isPostLive() { return info.isPostLive(); }

    @Nullable SabrFormat getFormat(@NonNull final String key) {
        return formatsByKey.get(key);
    }

    @NonNull String getFormatKey(@NonNull final SabrFormat format) {
        final String key = keysByFormat.get(format);
        if (key == null) throw new IllegalArgumentException("Unknown SABR format");
        return key;
    }

    @Nullable
    byte[] getInitializationData(@NonNull final SabrFormat format) {
        final byte[] data;
        if (format.isAudio()) {
            data = audioInitializationData.get();
        } else if (format.isVideo()) {
            data = videoInitializationData.get();
        } else {
            return null;
        }
        return data == null ? null : data.clone();
    }

    void putInitializationData(@NonNull final SabrFormat format,
                               @NonNull final byte[] data) {
        if (format.isAudio()) {
            audioInitializationData.compareAndSet(null, data.clone());
        } else if (format.isVideo()) {
            videoInitializationData.compareAndSet(null, data.clone());
        } else {
            throw new IllegalArgumentException("SABR format has no track type");
        }
    }

    long getDurationMs() {
        return Math.max(bootstrapAudioFormat.getApproxDurationMs(),
                bootstrapVideoFormat.getApproxDurationMs());
    }

    @NonNull
    List<SabrMediaSegment> takeBootstrapMediaSegments() {
        return bootstrapMediaSegments.getAndSet(Collections.emptyList());
    }
}
