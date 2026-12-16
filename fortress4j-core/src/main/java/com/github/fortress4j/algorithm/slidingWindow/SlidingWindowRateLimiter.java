package com.github.fortress4j.algorithm.slidingWindow;

import com.github.fortress4j.config.SlidingWindowConfig;
import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.states.SlidingWindowState;
import com.github.fortress4j.storage.InMemoryStorage;
import com.github.fortress4j.storage.Storage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class SlidingWindowRateLimiter<K> implements RateLimiter<K> {

    private static final class Decision {
        boolean allowed; long remaining; long retryAfter; Instant resetAt;
    }

    private final long limit;
    private final long windowMs;
    private final InMemoryStorage<K, SlidingWindowState> storage;   // interface, not InMemoryStorage
    private final Clock clock;

    public SlidingWindowRateLimiter(SlidingWindowConfig config, InMemoryStorage<K, SlidingWindowState> storage) {
        this(config, storage, Clock.systemUTC());
    }

    public SlidingWindowRateLimiter(SlidingWindowConfig config, InMemoryStorage<K, SlidingWindowState> storage, Clock clock) {
        Objects.requireNonNull(config, "config cannot be null");
        this.limit = config.limit();
        this.windowMs = config.windowSize().toMillis();
        this.storage = Objects.requireNonNull(storage, "storage cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    @Override
    public RateLimitResult tryAcquire(K key) {
        Objects.requireNonNull(key, "key cannot be null");
        long nowMs = clock.millis();                       // whole ms, same precision as Redis
        Decision d = new Decision();

        storage.compute(key, (k, state) -> {
            Instant now = Instant.ofEpochMilli(nowMs);
            if (state == null) state = new SlidingWindowState(now);

            long elapsed = Math.max(0, nowMs - state.getCurrentWindowStartTime().toEpochMilli());
            long passed = elapsed / windowMs;
            if (passed == 1) {
                state.setPrevWindowCount(state.getCurrentWindowCount());
                state.setCurrentWindowCount(0);
                state.setCurrentWindowStartTime(state.getCurrentWindowStartTime().plusMillis(windowMs));
            } else if (passed > 1) {                       // idle 2+ windows: start over from now
                state.setPrevWindowCount(0);
                state.setCurrentWindowCount(0);
                state.setCurrentWindowStartTime(now);
            }

            long start  = state.getCurrentWindowStartTime().toEpochMilli();
            long inside = Math.max(0, nowMs - start);       // 0 .. windowMs-1
            long prev   = state.getPrevWindowCount();
            long cur    = state.getCurrentWindowCount();
            long capacity = limit * windowMs;
            long used   = prev * (windowMs - inside) + cur * windowMs;

            if (used + windowMs <= capacity) {
                state.setCurrentWindowCount((int) (cur + 1));
                cur++;
                used += windowMs;
                d.allowed = true;
                d.retryAfter = 0;
            } else {
                d.allowed = false;
                d.retryAfter = retryAfterMillis(prev, cur, inside);
            }
            d.remaining = Math.max(0, capacity - used) / windowMs;

            long windowEnd = start + windowMs;
            d.resetAt = Instant.ofEpochMilli(cur > 0 ? windowEnd + windowMs : windowEnd);
            return state;
        });

        return new RateLimitResult(d.allowed, d.remaining, d.retryAfter, d.resetAt);
    }

    /** Earliest wait (ms) after which a request fits, given a denied state. */
    private long retryAfterMillis(long prev, long cur, long inside) {
        if (cur < limit) {
            // Denied only because prev still weighs too much (so prev > 0).
            // Need prev * (W - e) <= (limit - cur - 1) * W, the smallest such e.
            long slack = (limit - cur - 1) * windowMs;
            long earliest = windowMs - slack / prev;
            return Math.max(1, earliest - inside);         // earliest == W means "at the next roll"
        }
        // cur == limit: wait for the roll, where prev' = cur, then for it to decay.
        long untilRoll = windowMs - inside;
        long slack = (limit - 1) * windowMs;
        return untilRoll + (windowMs - slack / cur);
    }
}
