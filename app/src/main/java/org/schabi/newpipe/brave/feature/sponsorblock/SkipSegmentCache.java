package org.schabi.newpipe.brave.feature.sponsorblock;

import androidx.collection.LruCache;

import com.github.bravepipeproject.skipproviders.segments.cache.SegmentCache;
import com.github.bravepipeproject.skipproviders.segments.SegmentFetchResult;

/**
 * Bounded in-memory {@link SegmentCache} for BravePipe.
 *
 * <p>The library owns cache keys, TTL selection and request orchestration
 * (including in-flight coalescing); this class only stores successful
 * {@link SegmentFetchResult}s with their expiry time in a thread-safe LRU.
 * Entry TTL is enforced on read; the size is bounded to {@link #MAX_ENTRIES}.</p>
 */
public final class SkipSegmentCache implements SegmentCache {

    private static final int MAX_ENTRIES = 64;

    /** Clock seam for expiry tests; production uses wall-clock time. */
    interface Clock {
        long currentTimeMillis();
    }

    private final LruCache<String, CacheEntry> entries = new LruCache<>(MAX_ENTRIES);
    private final Clock clock;

    public SkipSegmentCache() {
        this(System::currentTimeMillis);
    }

    SkipSegmentCache(final Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized SegmentFetchResult get(final String key) {
        final CacheEntry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expiresAtMillis <= clock.currentTimeMillis()) {
            entries.remove(key);
            return null;
        }
        return entry.result;
    }

    @Override
    public synchronized void put(final String key, final SegmentFetchResult result,
                                 final long ttlMillis) {
        if (result == null || ttlMillis <= 0L) {
            return;
        }
        entries.put(key, new CacheEntry(result, clock.currentTimeMillis() + ttlMillis));
    }

    @Override
    public synchronized void clear() {
        entries.evictAll();
    }

    private static final class CacheEntry {
        final SegmentFetchResult result;
        final long expiresAtMillis;

        CacheEntry(final SegmentFetchResult result, final long expiresAtMillis) {
            this.result = result;
            this.expiresAtMillis = expiresAtMillis;
        }
    }
}
