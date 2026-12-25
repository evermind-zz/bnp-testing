package org.schabi.newpipe.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;

import androidx.preference.PreferenceManager;

import com.github.bravepipeproject.skipproviders.segments.SegmentFetchResult;
import com.github.bravepipeproject.skipproviders.segments.provider.SkipProviders;
import com.github.bravepipeproject.skipproviders.segments.SegmentApiSettings;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;

import org.schabi.newpipe.brave.feature.sponsorblock.SkipSegmentFetcher;
import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.player.playqueue.PlayQueueItem;
import org.schabi.newpipe.views.MarkableSeekBar;
import org.schabi.newpipe.views.SeekBarMarker;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;

public final class SponsorBlockUtils {

    private SponsorBlockUtils() {
    }

    /**
     * Fetches segments for the stream's service through whichever provider
     * serves it (SponsorBlock for YouTube, MuxCut for Rumble), hiding the
     * per-service branching from callers.
     *
     * @param context    context for preferences and the segment fetcher
     * @param streamInfo the stream to fetch segments for
     * @return usable SKIP segments for the stream, or {@code null} when
     *         SponsorBlock is disabled or fetching failed
     */
    public static VideoSegment[] getVideoSegments(final Context context,
                                                  final StreamInfo streamInfo)
            throws UnsupportedEncodingException {
        if (streamInfo.getServiceId() == ServiceList.Rumble.getServiceId()) {
            return getRumbleVideoSegments(context, streamInfo);
        }
        return getYouTubeVideoSegments(context, streamInfo);
    }

    @SuppressWarnings("CheckStyle")
    public static VideoSegment[] getRumbleVideoSegments(final Context context,
                                                        final StreamInfo streamInfo) {
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        final boolean isSponsorBlockEnabled = prefs.getBoolean(context
                .getString(R.string.sponsor_block_enable_key), false);
        if (!isSponsorBlockEnabled) {
            return null;
        }

        final String url = streamInfo.getUrl();
        if (url == null || !url.contains("rumble.com")) {
            return null;
        }

        try {
            // MuxCut has no category filter parameter; fetch the complete
            // set like the download dialog does.
            final SegmentApiSettings settings = new SegmentApiSettings();
            settings.apiUrl = prefs.getString(context.getString(R.string.muxcut_api_url_key), null);
            settings.includeSponsorCategory = true;
            settings.includeIntroCategory = true;
            settings.includeOutroCategory = true;
            settings.includeInteractionCategory = true;
            settings.includeHighlightCategory = true;
            settings.includeSelfPromoCategory = true;
            settings.includeMusicCategory = true;
            settings.includePreviewCategory = true;
            settings.includeFillerCategory = true;
            settings.includeHookCategory = true;

            final SegmentFetchResult result = SkipProviders.getSegmentsResult(
                    ServiceList.Rumble.getServiceId(), streamInfo.getId(), settings,
                    new SkipSegmentFetcher());
            if (!result.isSuccess()) {
                return null;
            }

            final ArrayList<VideoSegment> segments = new ArrayList<>(result.segments.length);
            for (final VideoSegment segment : result.segments) {
                if (segment.endTime <= segment.startTime) {
                    continue;
                }
                segments.add(new VideoSegment(
                        Math.round(segment.startTime),
                        Math.round(segment.endTime),
                        segment.category.getApiName()));
            }
            return segments.toArray(new VideoSegment[0]);
        } catch (final Exception e) {
            return null;
        }
    }

    public static VideoSegment[] getYouTubeVideoSegments(final Context context,
                                                         final StreamInfo streamInfo)
            throws UnsupportedEncodingException {
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);

        final boolean isSponsorBlockEnabled = prefs.getBoolean(context
                .getString(R.string.sponsor_block_enable_key), false);

        if (!isSponsorBlockEnabled) {
            return null;
        }

        if (streamInfo.getServiceId() != ServiceList.YouTube.getServiceId()) {
            return null;
        }

        final SegmentApiSettings settings = new SegmentApiSettings();
        settings.apiUrl = prefs.getString(
                context.getString(R.string.sponsor_block_api_url_key), null);
        settings.includeSponsorCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_sponsor_key), false);
        settings.includeIntroCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_intro_key), false);
        settings.includeOutroCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_outro_key), false);
        settings.includeInteractionCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_interaction_key), false);
        settings.includeSelfPromoCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_self_promo_key), false);
        settings.includeMusicCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_non_music_key), false);
        settings.includePreviewCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_preview_key), false);
        settings.includeFillerCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_filler_key), false);
        settings.includeHookCategory = prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_hook_key), false);

        final SegmentFetchResult result = SkipProviders.getSegmentsResult(
                streamInfo.getServiceId(), streamInfo.getId(), settings,
                new SkipSegmentFetcher());
        if (!result.isSuccess()) {
            return null;
        }

        final ArrayList<VideoSegment> segments = new ArrayList<>(result.segments.length);
        for (final VideoSegment segment : result.segments) {
            segments.add(new VideoSegment(
                    segment.startTime, segment.endTime, segment.category.getApiName()));
        }
        return segments.toArray(new VideoSegment[0]);
    }

    static Integer parseSegmentCategory(
            final String category,
            final Context context,
            final SharedPreferences prefs
    ) {
        String key;
        final String colorStr;
        switch (category) {
            case "sponsor":
                key = context.getString(R.string.sponsor_block_category_sponsor_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_sponsor_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.sponsor_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "intro":
                key = context.getString(R.string.sponsor_block_category_intro_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_intro_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.intro_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "outro":
                key = context.getString(R.string.sponsor_block_category_outro_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_outro_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.outro_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "interaction":
                key = context.getString(R.string.sponsor_block_category_interaction_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_interaction_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.interaction_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "selfpromo":
                key = context.getString(R.string.sponsor_block_category_self_promo_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_self_promo_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.self_promo_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "music_offtopic":
                key = context.getString(R.string.sponsor_block_category_non_music_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_non_music_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.non_music_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "preview":
                key = context.getString(R.string.sponsor_block_category_preview_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_preview_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.preview_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "filler":
                key = context.getString(R.string.sponsor_block_category_filler_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_filler_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.filler_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case "hook":
                key = context.getString(R.string.sponsor_block_category_hook_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_hook_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.hook_segment)
                            : Color.parseColor(colorStr);
                }
                break;
        }

        return null;
    }

    public static SegmentFetchResult fetchSegments(final Context context,
                                                   final StreamInfo streamInfo) {
        final SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (!prefs.getBoolean(context.getString(R.string.sponsor_block_enable_key), false)) {
            return SegmentFetchResult.disabled();
        }
        final SegmentApiSettings settings =
                buildSettings(context, prefs, streamInfo.getServiceId());
        return SkipProviders.getSegmentsResult(
                streamInfo.getServiceId(), streamInfo.getId(), settings,
                new SkipSegmentFetcher());
    }

    private static SegmentApiSettings buildSettings(final Context context,
                                                         final SharedPreferences prefs,
                                                         final int serviceId) {
        final boolean isRumble = serviceId == ServiceList.Rumble.getServiceId();
        final SegmentApiSettings settings = new SegmentApiSettings();
        settings.apiUrl = prefs.getString(context.getString(
                isRumble ? R.string.muxcut_api_url_key
                        : R.string.sponsor_block_api_url_key), null);
        // MuxCut has no server-side category filter, so request all categories;
        // playback/download policy decides what to show or cut.
        settings.includeSponsorCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_sponsor_key), false);
        settings.includeIntroCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_intro_key), false);
        settings.includeOutroCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_outro_key), false);
        settings.includeInteractionCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_interaction_key), false);
        settings.includeHighlightCategory = isRumble;
        settings.includeSelfPromoCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_self_promo_key), false);
        settings.includeMusicCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_non_music_key), false);
        settings.includePreviewCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_preview_key), false);
        settings.includeFillerCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_filler_key), false);
        return settings;
    }

    /**
     * @return segments with a positive duration (drops malformed rows)
     */
    public static VideoSegment[] filterUsableSegments(
            final VideoSegment[] segments) {
        final ArrayList<VideoSegment> usable = new ArrayList<>(segments.length);
        for (final VideoSegment segment : segments) {
            if (segment.endTime > segment.startTime) {
                usable.add(segment);
            }
        }
        return usable.toArray(new VideoSegment[0]);
    }

    public static void markSegments(
            final PlayQueueItem currentItem,
            final MarkableSeekBar seekBar,
            final Context context,
            final SharedPreferences prefs
    ) {
        seekBar.clearMarkers();

        if (currentItem == null) {
            return;
        }

        final VideoSegment[] segments = currentItem.getVideoSegments();

        if (segments == null || segments.length == 0) {
            return;
        }

        for (final VideoSegment segment : segments) {
            Integer color = parseSegmentCategory(segment.category, context, prefs);

            // MuxCut categories are not guaranteed to match SponsorBlock's names.
            // For Rumble, fall back to the sponsor category so fetched segments
            // remain visible on the seekbar.
            if (color == null && currentItem.getUrl() != null
                    && currentItem.getUrl().contains("rumble.com")) {
                color = parseSegmentCategory("sponsor", context, prefs);
            }

            // if null, then this category should not be marked
            if (color == null) {
                continue;
            }

            // Duration is in seconds, we need millis
            final int length = (int) currentItem.getDuration() * 1000;

            final SeekBarMarker seekBarMarker =
                    new SeekBarMarker(segment.startTime, segment.endTime,
                            length, color);
            seekBar.seekBarMarkers.add(seekBarMarker);
        }

        seekBar.drawMarkers();
    }
}
