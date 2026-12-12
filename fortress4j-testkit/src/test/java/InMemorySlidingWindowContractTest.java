import com.github.fortress4j.algorithm.slidingWindow.SlidingWindowRateLimiter;
import com.github.fortress4j.config.SlidingWindowConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.storage.InMemoryStorage;
import com.github.fortress4j.testkit.SlidingWindowCounterContract;
import com.github.fortress4j.time.ManualTime;

import java.time.Duration;

public class InMemorySlidingWindowContractTest extends SlidingWindowCounterContract {

    @Override
    protected Duration window() {
        return Duration.ofSeconds(10);
    }

    @Override
    protected RateLimiter<String> create(long capacity, ManualTime time) {
        return new SlidingWindowRateLimiter<>(
                new SlidingWindowConfig(
                        capacity,
                        window()),
                new InMemoryStorage<>(),
                time.clock()
        );
    }
}
