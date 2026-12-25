package org.schabi.newpipe.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

import com.github.bravepipeproject.skipproviders.segments.SegmentFetchResult;
import com.github.bravepipeproject.skipproviders.segments.provider.SkipProviders;
import com.github.bravepipeproject.skipproviders.segments.skip.SkipDecision;
import com.github.bravepipeproject.skipproviders.segments.skip.SkipDecider;
import com.github.bravepipeproject.skipproviders.segments.SegmentApiSettings;
import com.github.bravepipeproject.skipproviders.segments.SegmentCategory;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;
import com.google.android.exoplayer2.SeekParameters;
import com.google.android.exoplayer2.ExoPlayer;

import org.schabi.newpipe.brave.feature.sponsorblock.SkipSegmentFetcher;
import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.player.playqueue.PlayQueueItem;
import org.schabi.newpipe.views.MarkableSeekBar;
import org.schabi.newpipe.views.SeekBarMarker;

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
                                                         final StreamInfo streamInfo) {
        final SegmentFetchResult result = fetchSegments(context, streamInfo);
        if (!result.isSuccess()) {
            return null;
        }
        return filterUsableSegments(result.segments);
    }

    /**
     * Fetches segments for the stream's service through the library facade
     * (which routes by serviceId to SponsorBlock/MuxCut). App-side policy
     * is limited to reading prefs and building the settings object.
     *
     * @param context    context for preferences and the segment fetcher
     * @param streamInfo the stream to fetch segments for
     * @return the fetch result, disabled when SponsorBlock is off
     */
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
        settings.includeHookCategory = isRumble || prefs.getBoolean(context
                .getString(R.string.sponsor_block_category_hook_key), false);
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

    /**
     * Applies a SponsorBlock skip for the current playback position using
     * the library SkipDecider: sets EXACT seek parameters, seeks (clamped
     * to the duration), restores parameters, shows the category toast when
     * enabled, and returns the new last-skip target (-1 when there is no
     * matching segment; unchanged target when it would loop).
     *
     * @param context         context for toast messages
     * @param prefs           preferences gating the skip toast
     * @param player          player to seek, may be {@code null}
     * @param segments        segments to consider for skipping
     * @param currentProgress current playback position in milliseconds
     * @param isRewind        whether playback is rewinding
     * @param lastSkipTarget  last performed skip target in milliseconds
     * @return the new last-skip target, or -1 when nothing matched
     */
    public static int applySkipIfNeeded(final Context context,
                                        final SharedPreferences prefs,
                                        final ExoPlayer player,
                                        final VideoSegment[] segments,
                                        final int currentProgress,
                                        final boolean isRewind,
                                        final int lastSkipTarget) {
        final SkipDecision decision = SkipDecider.decide(segments, currentProgress, isRewind);
        if (!decision.hasSegment()) {
            return -1;
        }
        final int skipTarget = decision.targetMillis;
        if (skipTarget == lastSkipTarget || player == null) {
            return lastSkipTarget;
        }
        final SeekParameters seekParams = player.getSeekParameters();
        player.setSeekParameters(SeekParameters.EXACT);
        final long duration = player.getDuration();
        long target = skipTarget;
        if (duration > 0 && target > duration) {
            target = duration;
        }
        player.seekTo(Math.max(target, 0));
        player.setSeekParameters(seekParams);
        if (prefs.getBoolean(context.getString(
                R.string.sponsor_block_notifications_key), false)) {
            Toast.makeText(context,
                    getSkipToastText(context, decision.segment.category),
                    Toast.LENGTH_SHORT).show();
        }
        return skipTarget;
    }

    static Integer parseSegmentCategory(
            final SegmentCategory category,
            final Context context,
            final SharedPreferences prefs
    ) {
        if (category == null) {
            return null;
        }
        String key;
        final String colorStr;
        switch (category) {
            case SPONSOR:
                key = context.getString(R.string.sponsor_block_category_sponsor_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_sponsor_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.sponsor_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case INTRO:
                key = context.getString(R.string.sponsor_block_category_intro_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_intro_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.intro_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case OUTRO:
                key = context.getString(R.string.sponsor_block_category_outro_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_outro_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.outro_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case INTERACTION:
                key = context.getString(R.string.sponsor_block_category_interaction_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_interaction_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.interaction_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case SELF_PROMO:
                key = context.getString(R.string.sponsor_block_category_self_promo_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_self_promo_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.self_promo_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case NON_MUSIC:
                key = context.getString(R.string.sponsor_block_category_non_music_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_non_music_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.non_music_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case PREVIEW:
                key = context.getString(R.string.sponsor_block_category_preview_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_preview_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.preview_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case FILLER:
                key = context.getString(R.string.sponsor_block_category_filler_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_filler_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.filler_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            case HOOK:
                key = context.getString(R.string.sponsor_block_category_hook_key);
                if (prefs.getBoolean(key, false)) {
                    key = context.getString(R.string.sponsor_block_category_hook_color_key);
                    colorStr = prefs.getString(key, null);
                    return colorStr == null
                            ? context.getResources().getColor(R.color.hook_segment)
                            : Color.parseColor(colorStr);
                }
                break;
            default:
                return null;
        }
        return null;
    }

    public static String getSkipToastText(final Context context,
                                          final SegmentCategory category) {
        if (category == null) {
            return "";
        }
        switch (category) {
            case SPONSOR:
                return context.getString(R.string.sponsor_block_skip_sponsor_toast);
            case INTRO:
                return context.getString(R.string.sponsor_block_skip_intro_toast);
            case OUTRO:
                return context.getString(R.string.sponsor_block_skip_outro_toast);
            case INTERACTION:
                return context.getString(R.string.sponsor_block_skip_interaction_toast);
            case SELF_PROMO:
                return context.getString(R.string.sponsor_block_skip_self_promo_toast);
            case NON_MUSIC:
                return context.getString(R.string.sponsor_block_skip_non_music_toast);
            case PREVIEW:
                return context.getString(R.string.sponsor_block_skip_preview_toast);
            case FILLER:
                return context.getString(R.string.sponsor_block_skip_filler_toast);
            case HOOK:
                return context.getString(R.string.sponsor_block_skip_hook_toast);
            default:
                return "";
        }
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

            // For Rumble (no server-side category filter), fall back to the
            // sponsor color if the parsed category is not enabled so fetched
            // segments remain visible on the seekbar.
            if (color == null
                    && currentItem.getServiceId() == ServiceList.Rumble.getServiceId()) {
                color = parseSegmentCategory(SegmentCategory.SPONSOR, context, prefs);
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
