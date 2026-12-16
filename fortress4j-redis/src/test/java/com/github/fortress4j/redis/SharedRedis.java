package com.github.fortress4j.redis;

import com.redis.testcontainers.RedisContainer;

public final class SharedRedis {

    static final RedisContainer REDIS_CONTAINER = new RedisContainer("redis:8.8-alpine");
    private static synchronized RedisContainer redis() {
        if (!REDIS_CONTAINER.isRunning()) {
            REDIS_CONTAINER.start();
        }
        return REDIS_CONTAINER;
    }

    static String host() { return redis().getHost(); }
    static int port()    { return redis().getMappedPort(6379); }

    private SharedRedis() {}

}
