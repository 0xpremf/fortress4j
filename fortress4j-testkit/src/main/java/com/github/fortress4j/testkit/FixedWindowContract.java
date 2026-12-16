package com.github.fortress4j.testkit;

import org.junit.jupiter.api.Test;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

public abstract class FixedWindowContract extends AbstractRateLimiterContract {

    /** Choose a window that divides evenly into a day (10s, 1m...) so tests hold whether
     *  your windows are epoch-aligned or start at the first request. */
    protected abstract Duration window();

    @Override
    protected Duration fullResetAfter() { return window(); }

    @Test
    public void staysDeniedUntilWindowEnds() {
        String key = newKey();
        exhaust(key);
        time.advance(window().minusMillis(1));
        assertFalse(limiter.tryAcquire(key).allowed(), "window has not ended yet");
        time.advance(Duration.ofMillis(1));
        assertTrue(limiter.tryAcquire(key).allowed(), "new window must start fresh");
    }

    @Test
    public void burstAcrossWindowBoundaryIsAllowed() {
        String key = newKey();
        assertTrue(limiter.tryAcquire(key).allowed());                  // start of window 1
        time.advance(window().minusMillis(1));
        for (long i = 1; i < CAPACITY; i++) assertTrue(limiter.tryAcquire(key).allowed());
        assertFalse(limiter.tryAcquire(key).allowed());                 // window 1 is full
        time.advance(Duration.ofMillis(1));                             // window 2 begins
        exhaust(key);                                                   // the known fixed-window weakness
    }

    @Test
    public void retryAfterNeverExceedsWindow() {
        String key = newKey();
        exhaust(key);
        assertTrue(limiter.tryAcquire(key).retryAfter() <= window().toMillis());
    }
}