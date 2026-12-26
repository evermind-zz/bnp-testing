package us.shandian.giga.postprocessing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.github.bravepipeproject.skipproviders.segments.SegmentAction;
import com.github.bravepipeproject.skipproviders.segments.SegmentCategory;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class SponsorCutSegmentConversionTest {
    @Test
    public void highlightPoiSegmentsAreNeverCut() {
        final VideoSegment[] segments = {
                new VideoSegment("skip", 15000.0, 30000.0,
                        SegmentCategory.SPONSOR, SegmentAction.SKIP, 0),
                new VideoSegment("poi", 40000.0, 41000.0,
                        SegmentCategory.HIGHLIGHT, SegmentAction.POI, 0)
        };

        final List<SponsorCutPostprocessing.Interval> cuts =
                SponsorCutPostprocessing.fromVideoSegments(segments);

        assertEquals(1, cuts.size());
        assertEquals(15000L, (long) cuts.get(0).startMs);
        assertEquals(30000L, (long) cuts.get(0).endMs);
    }

    @Test
    public void highlightOnlySegmentsCannotBeEncodedAsCutPayload() {
        final VideoSegment[] segments = {
                new VideoSegment("poi", 40000.0, 41000.0,
                        SegmentCategory.HIGHLIGHT, SegmentAction.POI, 0)
        };

        final List<SponsorCutPostprocessing.Interval> cuts =
                SponsorCutPostprocessing.fromVideoSegments(segments);

        assertTrue(cuts.isEmpty());
        assertFalse(SponsorCutPostprocessing.canEncodePayload(
                "videoId", "both", new ArrayList<>()));
    }

    @Test
    public void videoSegmentMillisecondsAreNotConvertedAgain() {
        final VideoSegment[] segments = {
                new VideoSegment("uuid", 15000.0, 30000.0, SegmentCategory.SPONSOR,
                        SegmentAction.SKIP, 0)
        };

        final List<SponsorCutPostprocessing.Interval> cuts =
                SponsorCutPostprocessing.fromVideoSegments(segments);

        assertEquals(1, cuts.size());
        assertEquals(15000L, (long) cuts.get(0).startMs);
        assertEquals(30000L, (long) cuts.get(0).endMs);
    }

    @Test
    public void muxCutSecondsConvertToMilliseconds() {
        final VideoSegment[] segments = {
                new VideoSegment("uuid1", Math.round(131.0 * 1000.0),
                        Math.round(152.0 * 1000.0), SegmentCategory.SPONSOR,
                        SegmentAction.SKIP, 0),
                new VideoSegment("uuid2", Math.round(641.0 * 1000.0),
                        Math.round(656.0 * 1000.0), SegmentCategory.SPONSOR,
                        SegmentAction.SKIP, 0)
        };

        final List<SponsorCutPostprocessing.Interval> cuts =
                SponsorCutPostprocessing.fromVideoSegments(segments);

        assertEquals(131000L, (long) cuts.get(0).startMs);
        assertEquals(152000L, (long) cuts.get(0).endMs);
        assertEquals(641000L, (long) cuts.get(1).startMs);
        assertEquals(656000L, (long) cuts.get(1).endMs);
    }
}
