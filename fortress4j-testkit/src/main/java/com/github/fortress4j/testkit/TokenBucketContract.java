package com.github.fortress4j.testkit;

import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.time.ManualTime;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


import java.time.Duration;

public abstract class  TokenBucketContract extends AbstractRateLimiterContract{

    protected abstract long refillAmount();
    protected abstract Duration refillInterval();


    protected boolean continuousRefill(){return false;}

    @Override
    protected Duration fullResetAfter() {
        long steps = (CAPACITY + refillAmount() -1)/refillAmount();
        return refillInterval().multipliedBy(steps);
    }

    @Test
    void refillExactlyRefillAmountPerInterval(){
        String key = newKey();
        exhaust(key);
        time.advance(refillInterval());
        long expected = Math.min(refillAmount(), CAPACITY);
        for (long i = 0;i<expected;i++ ){
            assertTrue(limiter.tryAcquire(key).allowed());
        }
        assertFalse(limiter.tryAcquire(key).allowed());
    }


    @Test
    public void neverOverfillsAfterLongIdle() {
        String key = newKey();
        time.advance(fullResetAfter().multipliedBy(100));
        exhaust(key);
        assertFalse(limiter.tryAcquire(key).allowed(), "tokens must be capped at capacity");
    }

    @Test
    public void partialIntervalDoesNotGrantTokens() {
        Assumptions.assumeFalse(continuousRefill(), "only applies to discrete refill");
        String key = newKey();
        exhaust(key);
        time.advance(refillInterval().dividedBy(2));
        assertFalse(limiter.tryAcquire(key).allowed());
    }

    @Test
    public void retryAfterNeverExceedsOneInterval() {
        String key = newKey();
        exhaust(key);
        assertTrue(limiter.tryAcquire(key).retryAfter() <= refillInterval().toMillis());
    }

    @Test
    public void remainingRequestsReflectsRefill() {
        String key = newKey();
        exhaust(key);
        time.advance(refillInterval());
        long granted = Math.min(refillAmount(), CAPACITY);
        assertEquals(granted - 1, limiter.tryAcquire(key).remainingRequests());
    }

    @Test
    public void partialIntervalIsNotLostWhenTokensAreConsumed() {
        Assumptions.assumeFalse(continuousRefill(), "discrete refill only");
        String key = newKey();
        exhaust(key);
        time.advance(refillInterval().plus(refillInterval().dividedBy(2)));      // 1.5 intervals
        long granted = Math.min(refillAmount(), CAPACITY);
        for (long i = 0; i < granted; i++) assertTrue(limiter.tryAcquire(key).allowed());

        RateLimitResult denied = limiter.tryAcquire(key);
        assertFalse(denied.allowed());
        long half = refillInterval().dividedBy(2).toMillis();
        assertEquals(half, denied.retryAfter());                                 // the leftover half interval

        time.advance(Duration.ofMillis(half - 1));
        assertFalse(limiter.tryAcquire(key).allowed());                          // not a millisecond early
        time.advance(Duration.ofMillis(1));
        assertTrue(limiter.tryAcquire(key).allowed());
    }
}
