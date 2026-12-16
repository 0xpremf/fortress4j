import com.github.fortress4j.algorithm.fixedwindow.FixedWindowRateLimiter;
import com.github.fortress4j.config.FixedWindowConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.states.FixedWindowState;
import com.github.fortress4j.storage.InMemoryStorage;
import com.github.fortress4j.testkit.FixedWindowContract;
import com.github.fortress4j.time.ManualTime;

import java.time.Duration;

public class InMemoryFixedWindowContractTest extends FixedWindowContract {
    @Override
    protected Duration window() {
        return Duration.ofSeconds(10);
    }

    @Override
    protected RateLimiter<String> create(long capacity, ManualTime time) {
        return new FixedWindowRateLimiter<>(
                new FixedWindowConfig(capacity, window()),   // check the real argument order
                new InMemoryStorage<>(),
                time.clock());
        }

}
