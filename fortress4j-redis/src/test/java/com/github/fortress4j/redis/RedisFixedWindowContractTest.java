package com.github.fortress4j.redis;

import com.github.fortress4j.config.FixedWindowConfig;
import com.github.fortress4j.models.RateLimiter;
import com.github.fortress4j.testkit.FixedWindowContract;
import com.github.fortress4j.time.ManualTime;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;

public class RedisFixedWindowContractTest extends FixedWindowContract {

    private RedisClient client;
    private StatefulRedisConnection<String, String> connection;


    @Override
    protected Duration window() {
        return Duration.ofSeconds(10);
    }

    @Override
    protected RateLimiter<String> create(long capacity, ManualTime time) {
        client = RedisClient.create(RedisURI.create(SharedRedis.host(), SharedRedis.port()));
        connection = client.connect();
        return RedisFixedWindowRateLimiter.withClock(
                new FixedWindowConfig(capacity, window()),
                connection,
                "fortress4j:fw:",
                time.clock());
    }

    @AfterEach
    void closeRedis(){
        if (connection != null) connection.close();
        if (client != null) client.shutdown();
    }
}
