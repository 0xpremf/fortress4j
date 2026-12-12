package com.github.fortress4j.testkit;

import com.github.fortress4j.models.RateLimiter;          // adjust to your package
import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.time.ManualTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public abstract class AbstractRateLimiterContract {

        protected static final long CAPACITY = 5;
        protected static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

        protected ManualTime time;
        protected RateLimiter<String> limiter;

        /** Build a limiter with this capacity that reads time from {@code time}. */
        protected abstract RateLimiter<String> create(long capacity, ManualTime time);

        /** How long until a fully exhausted key is guaranteed to have full capacity again. */
        protected abstract Duration fullResetAfter();

        @BeforeEach
        public void setUpContract() {
                time = ManualTime.startingAt(START);
                limiter = create(CAPACITY, time);
        }

        protected final String newKey() { return "k-" + UUID.randomUUID(); }

        protected final void exhaust(String key) {
                for (long i = 0; i < CAPACITY; i++) {
                        assertTrue(limiter.tryAcquire(key).allowed(), "request " + i + " should pass");
                }
        }

        @Test
        public void allowsUpToCapacityThenDenies() {
                String key = newKey();
                for (long i = 0; i < CAPACITY; i++) {
                        RateLimitResult r = limiter.tryAcquire(key);
                        assertTrue(r.allowed());
                        assertEquals(CAPACITY - 1 - i, r.remainingRequests());
                        assertEquals(0, r.retryAfter(), "allowed requests need no retryAfter");
                }
                RateLimitResult denied = limiter.tryAcquire(key);
                assertFalse(denied.allowed());
                assertEquals(0, denied.remainingRequests());
        }

        @Test
        public void deniedResultHasPositiveRetryAfterMillis() {
                String key = newKey();
                exhaust(key);
                RateLimitResult denied = limiter.tryAcquire(key);
                assertFalse(denied.allowed());
                assertTrue(denied.retryAfter() > 0);
                assertNotNull(denied.resetAt());
                assertTrue(denied.resetAt().isAfter(time.instant()),
                        "resetAt must be in the future relative to the injected clock");
        }

        @Test
        public void requestIsAllowedAfterWaitingRetryAfter() {
                String key = newKey();
                exhaust(key);
                RateLimitResult denied = limiter.tryAcquire(key);
                time.advance(Duration.ofMillis(denied.retryAfter()));
                assertTrue(limiter.tryAcquire(key).allowed(),
                        "retryAfter must be an honest estimate");

        }

        @Test
        public void keysAreIsolated() {
                String a = newKey(), b = newKey();
                exhaust(a);
                assertFalse(limiter.tryAcquire(a).allowed());
                assertTrue(limiter.tryAcquire(b).allowed());
        }

        @Test
        public void fullyRecoversAfterFullReset() {
                String key = newKey();
                exhaust(key);
                time.advance(fullResetAfter());
                exhaust(key);                                   // full capacity again
                assertFalse(limiter.tryAcquire(key).allowed());
        }

        @Test
        public void concurrentCallsNeverAllowMoreThanCapacity() throws Exception {
                String key = newKey();
                int attempts = (int) CAPACITY * 10;
                ExecutorService pool = Executors.newFixedThreadPool(16);
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger allowed = new AtomicInteger();
                List<Future<?>> futures = new ArrayList<>();
                try {
                        for (int i = 0; i < attempts; i++) {
                                futures.add(pool.submit(() -> {
                                        start.await();
                                        if (limiter.tryAcquire(key).allowed()) allowed.incrementAndGet();
                                        return null;
                                }));
                        }
                        start.countDown();
                        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
                } finally {
                        pool.shutdownNow();
                }
                assertEquals(CAPACITY, allowed.get(), "time is frozen, so exactly CAPACITY may pass");
        }
}