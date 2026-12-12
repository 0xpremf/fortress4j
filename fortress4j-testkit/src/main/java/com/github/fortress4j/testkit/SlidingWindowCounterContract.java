package com.github.fortress4j.testkit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public abstract class SlidingWindowCounterContract extends SlidingWindowContract {

    @Test
    public void capacityDecaysGraduallyAfterTheBoundary() {
        String key = newKey();
        exhaust(key);                                              // 5 at t=0
        time.advance(window().plus(window().dividedBy(2)));        // 1.5 windows: prev weight is 0.5
        int allowed = 0;
        for (long i = 0; i < CAPACITY; i++) if (limiter.tryAcquire(key).allowed()) allowed++;
        assertEquals(2, allowed);                                  // used = 2.5, so only 2 more fit under 5
    }
}