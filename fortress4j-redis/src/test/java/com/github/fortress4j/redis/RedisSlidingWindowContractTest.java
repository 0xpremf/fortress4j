package com.github.fortress4j.redis;

import com.github.fortress4j.config.SlidingWindowConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.testkit.SlidingWindowCounterContract;
import com.github.fortress4j.time.ManualTime;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;

public class RedisSlidingWindowContractTest extends SlidingWindowCounterContract {

    private RedisClient client;
    private StatefulRedisConnection<String, String> connection;






    @Override
    protected Duration window() {
        return Duration.ofSeconds(10);
    }

    @Override
    protected RateLimiter<String> create(long capacity, ManualTime time) {
        client = RedisClient.create(RedisURI.create(SharedRedis.host(),SharedRedis.port()));
        connection = client.connect();
        return RedisSlidingWindowRateLimiter.withClock(new SlidingWindowConfig(capacity, window()), connection, "fortress4j:sw", time.clock());
    }

    @AfterEach
    void closeAll(){
        client.shutdown();
        connection.close();
    }
}
