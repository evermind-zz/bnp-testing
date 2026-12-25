package org.schabi.newpipe.util;

import com.github.bravepipeproject.skipproviders.segments.SegmentCategory;

import java.io.Serializable;

public class VideoSegment implements Serializable {
    public double startTime;
    public double endTime;
    public SegmentCategory category;

    public VideoSegment(final double startTime, final double endTime,
                        final SegmentCategory category) {
        this.startTime = startTime;
        this.endTime = endTime;
        this.category = category;
    }
}
