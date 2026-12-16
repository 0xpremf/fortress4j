package com.github.fortress4j.redis;

import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.models.RateLimitResult;
import com.redis.testcontainers.RedisContainer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class RedisTokenBucketRateLimiterTest {

    private static final long START_MS = 1_200_000L;
    private static final long SEC = 1_000L;
    private static final long INTERVAL_MS = 1_000L;
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Container
    static final RedisContainer REDIS = new RedisContainer("redis:8.8.4-alpine");

    static RedisClient client;
    static StatefulRedisConnection<String, String> connection;

    private final AtomicLong timeMs = new AtomicLong(START_MS);

    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(timeMs.get());
        }
    };

    @BeforeAll
    static void connect() {
        client = RedisClient.create(REDIS.getRedisURI());
        connection = client.connect();
    }

    @AfterAll
    static void disconnect() {
        connection.close();
        client.shutdown();
    }

    @BeforeEach
    void flush() {
        connection.sync().flushall();
    }

    /** Limiter driven by the fake clock (Lua uses the override instead of Redis TIME). */
    private RedisTokenBucketRateLimiter<String> limiter(long bucket, long refill, long intervalMs) {
        var config = new TokenBucketConfig(bucket, refill, intervalMs * 1_000_000L);
        return new RedisTokenBucketRateLimiter<>(
                config, connection, "test:", String::valueOf,
                clock, timeMs::get);
    }

    private void advance(long ms) {
        timeMs.addAndGet(ms);
    }

    private static void drain(RedisTokenBucketRateLimiter<String> rl, int count) {
        for (int i = 0; i < count; i++) {
            rl.tryAcquire("a");
        }
    }

    // ---------------------------------------------------------------- basic rate limiting

    @Test
    void allowsExactlyBucketSizeThenDenies() {
        var rl = limiter(3, 1, SEC);

        assertEquals(2, rl.tryAcquire("a").remainingRequests());
        assertEquals(1, rl.tryAcquire("a").remainingRequests());
        assertEquals(0, rl.tryAcquire("a").remainingRequests());

        RateLimitResult denied = rl.tryAcquire("a");
        assertFalse(denied.allowed());
        assertEquals(0, denied.remainingRequests());
        assertEquals(SEC, denied.retryAfter());
    }

    @Test
    void refillsTokensAfterInterval() {
        var rl = limiter(3, 1, SEC);
        drain(rl, 3);
        assertFalse(rl.tryAcquire("a").allowed());

        advance(SEC);
        RateLimitResult result = rl.tryAcquire("a");
        assertTrue(result.allowed());
        assertEquals(0, result.remainingRequests());
    }

    // ---------------------------------------------------------------- stored state

    @Test
    void storesTokensAndLastRefillInAHash() {
        var rl = limiter(3, 1, SEC);

        rl.tryAcquire("a");

        assertEquals("2", connection.sync().hget("test:a", "tokens"));
        assertEquals(String.valueOf(START_MS), connection.sync().hget("test:a", "last_refill"));
    }

    @Test
    void partialProgressIsStoredAsTheLastBoundary() {
        var rl = limiter(3, 1, SEC);
        drain(rl, 3);

        advance(1_500);
        assertTrue(rl.tryAcquire("a").allowed());

        // The boundary moved by one whole interval (1.0 s), not to "now" (1.5 s).
        assertEquals(String.valueOf(START_MS + 1_000), connection.sync().hget("test:a", "last_refill"));
        assertEquals("0", connection.sync().hget("test:a", "tokens"));
    }

    @Test
    void longIdleResetsLastRefillToNow() {
        var rl = limiter(3, 1, SEC);
        rl.tryAcquire("a");

        advance(3_600_000);
        rl.tryAcquire("a");

        assertEquals(String.valueOf(timeMs.get()), connection.sync().hget("test:a", "last_refill"));
        assertEquals("2", connection.sync().hget("test:a", "tokens"));
    }

    @Test
    void deniedRequestsDoNotWriteOrRefreshTheTtl() {
        var rl = limiter(1, 1, SEC);
        assertTrue(rl.tryAcquire("a").allowed());

        String tokensBefore = connection.sync().hget("test:a", "tokens");
        String refillBefore = connection.sync().hget("test:a", "last_refill");
        long ttlBefore = connection.sync().pttl("test:a");

        assertFalse(rl.tryAcquire("a").allowed());

        assertEquals(tokensBefore, connection.sync().hget("test:a", "tokens"));
        assertEquals(refillBefore, connection.sync().hget("test:a", "last_refill"));
        assertTrue(connection.sync().pttl("test:a") <= ttlBefore, "a denied request must not extend the key's life");
    }

    // ---------------------------------------------------------------- TTL

    @Test
    void ttlCoversTimeUntilFullPlusTwoIntervals() {
        var rl = limiter(10, 1, SEC);
        drain(rl, 10);                    // empty: 10 intervals until full, so TTL = 10 s + 2 s

        long pttl = connection.sync().pttl("test:a");

        assertTrue(pttl > 10 * SEC && pttl <= 12 * SEC, "pttl was " + pttl);
    }

    @Test
    void ttlHasAOneSecondFloor() {
        var rl = limiter(1, 1, 1);        // 1 ms interval: formula gives 3 ms, the floor wins
        rl.tryAcquire("a");

        long pttl = connection.sync().pttl("test:a");

        assertTrue(pttl > 0 && pttl <= SEC, "pttl was " + pttl);
    }

    @Test
    void idleKeyExpiresAndExpiryLosesNothing() throws Exception {
        var rl = limiter(1, 1, 1);
        assertTrue(rl.tryAcquire("a").allowed());           // bucket of 1 is now empty

        assertTrue(waitUntilGone("test:a", 3_000), "key should expire (TTL floor is 1 s)");

        // An expired bucket is indistinguishable from a brand new, full one.
        assertTrue(rl.tryAcquire("a").allowed());
    }

    // ---------------------------------------------------------------- clocks

    @Test
    void serverClockSteppingBackDoesNotThrowAndDoesNotRefill() {
        var rl = limiter(1, 1, SEC);
        assertTrue(rl.tryAcquire("a").allowed());           // empty at START_MS

        advance(-5_000);                                    // clock jumps backwards
        RateLimitResult denied = rl.tryAcquire("a");

        assertFalse(denied.allowed());
        assertEquals(1_000L, denied.retryAfter());          // clamped: no time has passed

        advance(6_000);                                     // back to START_MS + 1 s
        assertTrue(rl.tryAcquire("a").allowed());
    }

    @Test
    void usesTheRedisServerClockWhenThereIsNoOverride() {
        var config = new TokenBucketConfig(2, 1, Duration.ofHours(1).toNanos());
        var rl = new RedisTokenBucketRateLimiter<String>(config, connection);

        RateLimitResult first = rl.tryAcquire("a");
        assertTrue(first.allowed());
        assertTrue(first.resetAt().isAfter(Instant.now()));

        assertTrue(rl.tryAcquire("a").allowed());

        RateLimitResult denied = rl.tryAcquire("a");
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfter() > 0 && denied.retryAfter() <= Duration.ofHours(1).toMillis(),
                "retryAfter was " + denied.retryAfter());
    }

    // ---------------------------------------------------------------- keys and sharing

    @Test
    void keysAreIndependent() {
        var rl = limiter(1, 1, SEC);
        assertTrue(rl.tryAcquire("a").allowed());
        assertFalse(rl.tryAcquire("a").allowed());
        assertTrue(rl.tryAcquire("b").allowed());
    }

    @Test
    void usesTheConfiguredKeyPrefixAndMapper() {
        var config = new TokenBucketConfig(3, 1, SEC * 1_000_000L);
        var rl = new RedisTokenBucketRateLimiter<Integer>(
                config, connection, "app:rl:", id -> "user-" + id);

        rl.tryAcquire(42);

        assertEquals(1L, connection.sync().exists("app:rl:user-42"));
    }

    @Test
    void twoLimiterInstancesShareOneBucket() {
        // Simulates two application servers pointing at the same Redis.
        var serverA = limiter(3, 1, SEC);
        var serverB = limiter(3, 1, SEC);

        assertTrue(serverA.tryAcquire("a").allowed());
        assertTrue(serverB.tryAcquire("a").allowed());
        assertTrue(serverA.tryAcquire("a").allowed());
        assertFalse(serverB.tryAcquire("a").allowed());     // 3 total, across both
    }

    // ---------------------------------------------------------------- failure recovery

    @Test
    void survivesScriptCacheFlush() {
        var rl = limiter(3, 1, SEC);
        assertTrue(rl.tryAcquire("a").allowed());

        connection.sync().scriptFlush();                    // simulates Redis restart or failover

        assertTrue(rl.tryAcquire("a").allowed());           // NOSCRIPT -> reload -> retry
    }

    // ---------------------------------------------------------------- config validation

    @Test
    void rejectsNonPositiveValues() {
        assertThrows(IllegalArgumentException.class, () -> limiter(0, 1, SEC));
        assertThrows(IllegalArgumentException.class, () -> limiter(1, 0, SEC));
        assertThrows(IllegalArgumentException.class, () -> limiter(1, 1, 0));
    }

    @Test
    void rejectsSubMillisecondIntervals() {
        var config = new TokenBucketConfig(3, 1, 1_500_000L);          // 1.5 ms
        assertThrows(IllegalArgumentException.class,
                () -> new RedisTokenBucketRateLimiter<String>(config, connection));
    }

    @Test
    void rejectsBucketsLargerThanIntegerMax() {
        assertThrows(IllegalArgumentException.class, () -> limiter(Integer.MAX_VALUE + 1L, 1, SEC));
    }

    @Test
    void rejectsConfigsWhoseKeyTtlWouldBeAbsurd() {
        // 1,000,000 intervals of one day each is far beyond the 365-day limit.
        var absurd = new TokenBucketConfig(1_000_000, 1, Duration.ofDays(1).toNanos());
        assertThrows(IllegalArgumentException.class,
                () -> new RedisTokenBucketRateLimiter<String>(absurd, connection));
    }

    @Test
    void acceptsLargeButRealisticConfigs() {
        assertDoesNotThrow(() -> limiter(1_000_000, 1_000, SEC));
    }

    @Test
    void aRefillLargerThanTheBucketJustFillsIt() {
        var rl = limiter(3, 1_000_000_000L, SEC);
        drain(rl, 3);

        advance(1_000);

        assertEquals(2, rl.tryAcquire("a").remainingRequests());   // full (3), minus 1
    }

    // ---------------------------------------------------------------- atomicity

    @Test
    void concurrentCallsNeverExceedBucketSize_fakeClock() throws Exception {
        int limit = 100, threads = 16, calls = 2_000;
        var rl = limiter(limit, 1, 3_600_000);                // time frozen: no refill

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < calls; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (rl.tryAcquire("shared-fake").allowed()) {
                    allowed.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(limit, allowed.get());
    }

    @Test
    void concurrentCallsNeverExceedBucketSize_realRedisClock() throws Exception {
        int limit = 100, threads = 16, calls = 2_000;
        var config = new TokenBucketConfig(limit, 1, Duration.ofHours(1).toNanos());
        var rl = new RedisTokenBucketRateLimiter<String>(config, connection);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < calls; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (rl.tryAcquire("shared-real").allowed()) {
                    allowed.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(limit, allowed.get());
    }

    // ---------------------------------------------------------------- helpers

    private static boolean waitUntilGone(String key, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (connection.sync().exists(key) == 0) return true;
            Thread.sleep(50);
        }
        return false;
    }
}
