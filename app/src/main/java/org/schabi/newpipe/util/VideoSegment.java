package org.schabi.newpipe.util;

import com.github.bravepipeproject.skipproviders.segments.SegmentAction;
import com.github.bravepipeproject.skipproviders.segments.SegmentCategory;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;

/**
 * App-side segment type used by the players and download JSON; extends the
 * library model so the same enum categories/actions and pure SkipDecider
 * work without conversion.
 */
public class VideoSegment extends VideoSegment {

    public VideoSegment(final double startTime, final double endTime,
                        final SegmentCategory category) {
        super("", startTime, endTime, category,
                category == SegmentCategory.HIGHLIGHT
                        ? SegmentAction.POI : SegmentAction.SKIP,
                0);
    }

    public VideoSegment(final VideoSegment segment) {
        super(segment.uuid, segment.startTime, segment.endTime,
                segment.category, segment.action, segment.serviceId);
    }
}
