import com.github.fortress4j.algorithm.tokenBucket.TokenBucketRateLimiter;
import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.storage.InMemoryStorage;
import com.github.fortress4j.testkit.TokenBucketContract;
import com.github.fortress4j.time.ManualTime;

import java.time.Duration;

class InMemoryTokenBucketContractTest extends TokenBucketContract {
    @Override protected RateLimiter<String> create(long capacity, ManualTime time) {
        return new TokenBucketRateLimiter<>(
                capacity,
                refillAmount(),
                refillInterval(),
                new InMemoryStorage<>(),
                time.clock(),
                time.ticker()
        );
    }
    @Override protected long refillAmount() { return 2; }
    @Override protected Duration refillInterval() { return Duration.ofSeconds(1); }
}
