package com.github.fortress4j.redis;

import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.testkit.TokenBucketContract;
import com.github.fortress4j.time.ManualTime;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;

public class RedisTokenBucketContractTest extends TokenBucketContract {

    private  RedisClient client;
    private StatefulRedisConnection<String,String> connection;

    @Override
    protected long refillAmount() {
        return 2;
    }

    @Override
    protected Duration refillInterval() {
        return Duration.ofSeconds(1);
    }

    @Override
    protected RateLimiter<String> create(long capacity, ManualTime time) {
        client = RedisClient.create(RedisURI.create(SharedRedis.host(),SharedRedis.port()));
        connection = client.connect();
        return RedisTokenBucketRateLimiter.withClock(
                new TokenBucketConfig(capacity, refillAmount(),refillInterval().toNanos()),
                connection,
                "tb",
                time.clock()
                );
    }

    @AfterEach
    void closeAll(){
        client.shutdown();
        connection.close();
    }
}
