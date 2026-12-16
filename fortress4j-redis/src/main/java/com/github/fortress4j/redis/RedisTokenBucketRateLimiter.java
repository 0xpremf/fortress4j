package com.github.fortress4j.redis;

import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.models.RateLimiter;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Redis-backed token bucket.
 *
 * <p>The refill and consume decision runs entirely inside
 * {@code token_bucket.lua}, so the bucket stays consistent across threads and
 * across application instances. State is a single hash per key
 * ({@code tokens}, {@code last_refill}); nothing grows with request volume.
 */
public class RedisTokenBucketRateLimiter<K> implements RateLimiter<K> {

    private static final LuaScript SCRIPT = LuaScript.fromResource("/lua/token_bucket.lua");
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long MAX_TTL_MS = 365L * 24 * 60 * 60 * 1000;   // Redis rejects absurd expires

    private final RedisCommands<String, String> commands;
    private final String keyPrefix;
    private final Function<K, String> keyMapper;
    private final Clock clock;
    private final LongSupplier serverTimeOverrideMillis;   // -1 = use Redis TIME

    private final String bucketSizeArg;
    private final String refillAmountArg;
    private final String intervalMsArg;

    public RedisTokenBucketRateLimiter(TokenBucketConfig config,
                                       StatefulRedisConnection<String, String> connection) {
        this(config, connection, "fortress4j:tb:", String::valueOf);
    }

    public RedisTokenBucketRateLimiter(TokenBucketConfig config,
                                       StatefulRedisConnection<String, String> connection,
                                       String keyPrefix,
                                       Function<K, String> keyMapper) {
        this(config, connection, keyPrefix, keyMapper, Clock.systemUTC(), () -> -1L);
    }

    public static <K> RedisTokenBucketRateLimiter<K> withClock(
            TokenBucketConfig config,
            StatefulRedisConnection<String, String> connection,
            String keyPrefix,
            Clock clock) {
        return new RedisTokenBucketRateLimiter<>(
                config, connection, keyPrefix, String::valueOf, clock,
                clock::millis);
    }

    // Package-private: tests inject a fake time source (the Lua script accepts it).
    RedisTokenBucketRateLimiter(TokenBucketConfig config,
                                StatefulRedisConnection<String, String> connection,
                                String keyPrefix,
                                Function<K, String> keyMapper,
                                Clock clock,
                                LongSupplier serverTimeOverrideMillis) {
        Objects.requireNonNull(config);
        this.commands = Objects.requireNonNull(connection).sync();
        this.keyPrefix = Objects.requireNonNull(keyPrefix);
        this.keyMapper = Objects.requireNonNull(keyMapper);
        this.clock = Objects.requireNonNull(clock);
        this.serverTimeOverrideMillis = Objects.requireNonNull(serverTimeOverrideMillis);

        long bucketSize = config.bucketSize();
        long refillAmount = config.refillAmount();
        long intervalMs = getIntervalMs(config);

        // The script sets the key's TTL to (time until full) + 2 intervals. Reject configs where
        // that would exceed what we allow, instead of failing later with a Redis error.
        long intervalsToFill = bucketSize / refillAmount + (bucketSize % refillAmount == 0 ? 0 : 1);
        if (intervalMs > MAX_TTL_MS / (intervalsToFill + 2)) {
            throw new IllegalArgumentException(
                    "Time to refill the bucket is too long for Redis (limit: 365 days)");
        }

        this.bucketSizeArg = String.valueOf(bucketSize);
        // A refill larger than the bucket still just fills it, so capping keeps Lua arithmetic exact.
        this.refillAmountArg = String.valueOf(Math.min(refillAmount, bucketSize));
        this.intervalMsArg = String.valueOf(intervalMs);
    }

    private static long getIntervalMs(TokenBucketConfig config) {
        long intervalNanos = config.refillIntervalNanos();
        if (intervalNanos <= 0 || intervalNanos % NANOS_PER_MILLI != 0) {
            throw new IllegalArgumentException(
                    "Redis limiter needs a positive refill interval in whole milliseconds");
        }
        return intervalNanos / NANOS_PER_MILLI;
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
                        bucketSizeArg,
                        refillAmountArg,
                        intervalMsArg,
                        String.valueOf(serverTimeOverrideMillis.getAsLong())
                });

        boolean allowed = ((Long) r.get(0)) == 1L;
        long remainingTokens = (Long) r.get(1);
        long retryAfterMs = (Long) r.get(2);
        long resetAfterMs = (Long) r.get(3);

        return new RateLimitResult(
                allowed,
                remainingTokens,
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
