package com.github.fortress4j.testkit;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;


public abstract class SlidingWindowContract extends AbstractRateLimiterContract{

    protected abstract Duration window();


    @Override
    protected Duration fullResetAfter() {
        return window().multipliedBy(2);
    }

    @Test
    public void boundaryBurstIsNotFullyAllowed() {
        String key = newKey();
        assertTrue(limiter.tryAcquire(key).allowed());                      // 1 request at t=0
        time.advance(window().minusMillis(1));
        for (long i = 1; i < CAPACITY; i++) {
            assertTrue(limiter.tryAcquire(key).allowed());                  // 4 more at t=window-1ms
        }
        time.advance(Duration.ofMillis(1));                                 // just past the fixed boundary

        int allowedNow = 0;
        for (long i = 0; i < CAPACITY; i++) {
            if (limiter.tryAcquire(key).allowed()) allowedNow++;
        }
        assertTrue(allowedNow < CAPACITY,
                "a sliding window must not allow a full burst right after the boundary");
    }

    @Test
    public void staysDeniedWithinTheSameWindow() {
        String key = newKey();
        exhaust(key);
        time.advance(window().dividedBy(2));
        assertFalse(limiter.tryAcquire(key).allowed());
    }

    @Test
    public void retryAfterNeverExceedsTwoWindows() {
        String key = newKey();
        exhaust(key);
        assertTrue(limiter.tryAcquire(key).retryAfter() <= window().multipliedBy(2).toMillis());
    }
}
