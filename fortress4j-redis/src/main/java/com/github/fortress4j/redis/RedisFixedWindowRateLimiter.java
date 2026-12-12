package com.github.fortress4j.redis;

import com.github.fortress4j.algorithm.fixedwindow.FixedWindowRateLimiter;
import com.github.fortress4j.config.FixedWindowConfig;
import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.models.RateLimiter;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;

public class RedisFixedWindowRateLimiter<K> implements RateLimiter<K> {

    private static final LuaScript SCRIPT = LuaScript.fromResource("/lua/fixed_window.lua");
    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final RedisCommands<String, String> commands;
    private final String keyPrefix;
    private final Function<K, String> keyMapper;
    private final Clock clock;
    private final LongSupplier serverTimeOverrideMillis;   // -1 = use Redis TIME

    private final String limitArg;
    private final String windowMsArg;

    public RedisFixedWindowRateLimiter(FixedWindowConfig config,
                                       StatefulRedisConnection<String, String> connection) {
        this(config, connection, "fortress4j:fw:", String::valueOf);
    }

    /** For tests: ALL time comes from clock, the Redis server clock is ignored. */
    public static <K> RedisFixedWindowRateLimiter<K> withClock(
            FixedWindowConfig config,
            StatefulRedisConnection<String, String> connection,
            String keyPrefix,
            Clock clock) {
        Objects.requireNonNull(clock, "clock cannot be null");
        return new RedisFixedWindowRateLimiter<>(
                config, connection, keyPrefix, String::valueOf, clock, clock::millis);
    }

    public RedisFixedWindowRateLimiter(FixedWindowConfig config,
                                       StatefulRedisConnection<String, String> connection,
                                       String keyPrefix,
                                       Function<K, String> keyMapper) {
        this(config, connection, keyPrefix, keyMapper, Clock.systemUTC(), () -> -1L);
    }

    RedisFixedWindowRateLimiter(FixedWindowConfig config,
                                StatefulRedisConnection<String, String> connection,
                                String keyPrefix,
                                Function<K, String> keyMapper,
                                Clock clock,
                                LongSupplier serverTimeOverrideMillis) {
        Objects.requireNonNull(config, "config cannot be null");
        this.commands = Objects.requireNonNull(connection, "connection cannot be null").sync();
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix cannot be null");
        this.keyMapper = Objects.requireNonNull(keyMapper, "keyMapper cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.serverTimeOverrideMillis = Objects.requireNonNull(serverTimeOverrideMillis, "serverTimeOverrideMillis cannot be null");

        if (config.limit() <= 0 || config.windowSize().isNegative() || config.windowSize().isZero()) {
            throw new IllegalArgumentException("Limit and window must be positive");
        }
        if (config.windowSize().toNanos() % NANOS_PER_MILLI != 0) {
            throw new IllegalArgumentException(
                    "Redis limiter needs a window in whole milliseconds");
        }

        this.limitArg = String.valueOf(config.limit());
        this.windowMsArg = String.valueOf(config.windowSize().toMillis());
    }

    @Override
    public RateLimitResult tryAcquire(K key) {
        Objects.requireNonNull(key, "key can't be null");
        String redisKey = keyPrefix + keyMapper.apply(key);
        Instant now = clock.instant();

        List<Object> r = SCRIPT.run(
                commands,
                new String[]{redisKey},
                new String[]{
                        limitArg,
                        windowMsArg,
                        windowMsArg,                               // TTL = one window
                        String.valueOf(serverTimeOverrideMillis.getAsLong())
                });

        boolean allowed = ((Long) r.get(0)) == 1L;
        long remaining = (Long) r.get(1);
        long retryAfterMs = (Long) r.get(2);
        long resetAfterMs = (Long) r.get(3);

        return new RateLimitResult(
                allowed,
                remaining,
                retryAfterMs,
                resetAt(now, resetAfterMs));
    }

    private static Instant resetAt(Instant now, long millis) {
        try {
            return now.plusMillis(millis);
        } catch (RuntimeException ex) {
            return Instant.MAX;
        }
    }
}
