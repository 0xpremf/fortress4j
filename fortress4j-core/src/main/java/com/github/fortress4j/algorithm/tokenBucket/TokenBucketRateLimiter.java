
package com.github.fortress4j.algorithm.tokenBucket;

import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.models.RateLimitResult;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.states.TokenBucketState;
import com.github.fortress4j.storage.InMemoryStorage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

public class TokenBucketRateLimiter<K> implements RateLimiter<K> {

    private final TokenBucketConfig config;
    private final InMemoryStorage<K, TokenBucketState> storage;
    private final Clock clock;
    private final LongSupplier ticker;

    public TokenBucketRateLimiter(
            TokenBucketConfig config,
            InMemoryStorage<K,TokenBucketState> storage
    ){
        this(config,storage,Clock.systemUTC(),()->1L);
    }


    public TokenBucketRateLimiter(
            TokenBucketConfig config,
            InMemoryStorage<K, TokenBucketState> storage,
            LongSupplier ticker
    ) {
        this(config, storage, Clock.systemUTC(), ticker);
    }

    // For testing only
    public TokenBucketRateLimiter(
            long capacity,
            long refillAmount,
            Duration refillInterval,
            InMemoryStorage<K, TokenBucketState> storage,
            Clock clock,
            LongSupplier ticker
    ) {
        this(
                new TokenBucketConfig(
                        capacity,
                        refillAmount,
                        refillInterval.toNanos()
                ),
                storage,
                clock,
                ticker
        );
    }

    public TokenBucketRateLimiter(
            TokenBucketConfig config,
            InMemoryStorage<K, TokenBucketState> storage,
            Clock clock,
            LongSupplier ticker
    ) {
        this.config = Objects.requireNonNull(config, "config cannot be null");
        this.storage = Objects.requireNonNull(storage, "storage cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.ticker = Objects.requireNonNull(ticker, "ticker cannot be null");

        if (config.bucketSize() <= 0
                || config.refillAmount() <= 0
                || config.refillIntervalNanos() <= 0) {
            throw new IllegalArgumentException(
                    "Bucket size, refill amount, and refill interval must be positive"
            );
        }
    }

    @Override
    public RateLimitResult tryAcquire(K key) {

        Objects.requireNonNull(key, "key cannot be null");

        AtomicReference<RateLimitResult> result = new AtomicReference<>();

        storage.compute(key, (k, existingState) -> {

            final long nowNanos = ticker.getAsLong();
            final Instant now = clock.instant();

            TokenBucketState state = existingState;

            if (state == null) {
                state = new TokenBucketState(
                        config.bucketSize(),
                        nowNanos
                );
            }

            long currentTokens = state.getCurrentTokens();
            long lastRefillTime = state.getLastRefillTime();

            // Prevent time from moving backwards relative to stored state.
            long effectiveNow = Math.max(nowNanos, lastRefillTime);

            long elapsedNanos = effectiveNow - lastRefillTime;

            long refillIntervalNanos = config.refillIntervalNanos();
            long refillAmount = config.refillAmount();
            long bucketSize = config.bucketSize();

            long intervalElapsed = elapsedNanos / refillIntervalNanos;

            long tokenNeeded = bucketSize - currentTokens;

            long intervalsNeeded =
                    tokenNeeded / refillAmount
                            + (tokenNeeded % refillAmount == 0 ? 0 : 1);

            long updatedLastRefillTime;
            long refilledTokens;

            if (tokenNeeded == 0 || intervalElapsed >= intervalsNeeded) {

                refilledTokens = bucketSize;
                updatedLastRefillTime = effectiveNow;

            } else {

                long tokensToAdd = intervalElapsed * refillAmount;

                updatedLastRefillTime =
                        lastRefillTime + intervalElapsed * refillIntervalNanos;

                refilledTokens = tokensToAdd + currentTokens;
            }

            boolean allowed = refilledTokens > 0;

            long remainingTokens = allowed
                    ? refilledTokens - 1
                    : 0;

            TokenBucketState updatedState = new TokenBucketState(
                    remainingTokens,
                    updatedLastRefillTime
            );

            // Calculate retryAfter.
            long retryAfterMs = 0L;

            if (!allowed) {

                long elapsedSinceBoundary =
                        effectiveNow - updatedLastRefillTime;

                long nanosUntilNextRefill =
                        refillIntervalNanos
                                - (elapsedSinceBoundary % refillIntervalNanos);

                retryAfterMs = Math.max(
                        1L,
                        nanosUntilNextRefill / 1_000_000L
                                + (nanosUntilNextRefill % 1_000_000L == 0 ? 0 : 1)
                );
            }

            // Estimate when the bucket will become completely full again.
            long missingTokens = bucketSize - remainingTokens;

            long intervalsUntilFull =
                    missingTokens / refillAmount
                            + (missingTokens % refillAmount == 0 ? 0 : 1);

            long nanosUntilFull;

            if (intervalsUntilFull == 0) {

                nanosUntilFull = 0;

            } else if (intervalsUntilFull > Long.MAX_VALUE / refillIntervalNanos) {

                nanosUntilFull = Long.MAX_VALUE;

            } else {

                long totalRefillNanos =
                        intervalsUntilFull * refillIntervalNanos;

                long elapsedSinceBoundary =
                        effectiveNow - updatedLastRefillTime;

                nanosUntilFull = Math.max(
                        0L,
                        totalRefillNanos - elapsedSinceBoundary
                );
            }

            Instant resetAt;

            try {
                resetAt = now.plusNanos(nanosUntilFull);
            } catch (RuntimeException ex) {
                resetAt = Instant.MAX;
            }

            result.set(new RateLimitResult(
                    allowed,
                    remainingTokens,
                    retryAfterMs,
                    resetAt
            ));

            return updatedState;
        });

        return result.get();
    }
}
