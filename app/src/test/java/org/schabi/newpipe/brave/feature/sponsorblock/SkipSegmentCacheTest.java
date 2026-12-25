package org.schabi.newpipe.brave.feature.sponsorblock;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.github.bravepipeproject.skipproviders.segments.SegmentFetchResult;
import com.github.bravepipeproject.skipproviders.segments.VideoSegment;

import org.junit.Test;

public class SkipSegmentCacheTest {

    private static final class FakeClock implements SkipSegmentCache.Clock {
        long nowMillis;

        @Override
        public long currentTimeMillis() {
            return nowMillis;
        }
    }

    private static SegmentFetchResult result() {
        return SegmentFetchResult.success(new VideoSegment[0]);
    }

    @Test
    public void putGetAndClear() {
        final SkipSegmentCache cache = new SkipSegmentCache(new FakeClock());
        cache.put("key", result(), 1000L);
        assertNotNull(cache.get("key"));
        cache.clear();
        assertNull(cache.get("key"));
    }

    @Test
    public void entryExpiresAfterTtl() {
        final FakeClock clock = new FakeClock();
        final SkipSegmentCache cache = new SkipSegmentCache(clock);
        cache.put("key", result(), 500L);
        clock.nowMillis = 499L;
        assertNotNull(cache.get("key"));
        clock.nowMillis = 500L;
        assertNull(cache.get("key"));
    }

    @Test
    public void ignoresNonPositiveTtlAndNullResult() {
        final SkipSegmentCache cache = new SkipSegmentCache(new FakeClock());
        cache.put("zero", result(), 0L);
        cache.put("negative", result(), -1L);
        cache.put("null", null, 1000L);
        assertNull(cache.get("zero"));
        assertNull(cache.get("negative"));
        assertNull(cache.get("null"));
    }

    @Test
    public void evictsOldestEntryBeyondBound() {
        final SkipSegmentCache cache = new SkipSegmentCache(new FakeClock());
        for (int i = 0; i < 65; i++) {
            cache.put("k" + i, result(), 1000L);
        }
        assertNull(cache.get("k0"));
        assertNotNull(cache.get("k1"));
        assertNotNull(cache.get("k64"));
    }
}
