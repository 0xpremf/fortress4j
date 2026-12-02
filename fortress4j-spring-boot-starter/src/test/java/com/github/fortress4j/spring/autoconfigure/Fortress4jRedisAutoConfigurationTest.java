package com.github.fortress4j.spring.autoconfigure;


import com.github.fortress4j.spring.RateLimiterRegistry;
import com.redis.testcontainers.RedisContainer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
public class Fortress4jRedisAutoConfigurationTest {

    @Container
    static final RedisContainer redisContainer = new RedisContainer("redis:8.8.4-alpine");


    static RedisClient client;
    static StatefulRedisConnection<String, String> redisConnection;

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(Fortress4jAutoConfiguration.class));

    private String redisURI(){
        return redisContainer.getRedisURI();
    }

    @BeforeAll
    static void connect(){
        client = RedisClient.create(redisContainer.getRedisURI());
        redisConnection = client.connect();
    }

    @AfterAll
    static void disconnect(){
        redisConnection.close();
        client.shutdown();
    }

    @BeforeEach
    void flush(){
        redisConnection.sync().flushall();
    }

    @Test
    void wiresARealRedisConnectionAndBuildsTheRegistry() {
        runner.withPropertyValues(
                "fortress4j.backend=redis",
                "fortress4j.redis.uri=" + redisURI(),
                "fortress4j.limiters.login.algorithm=fixed-window",
                "fortress4j.limiters.login.limit=3",
                "fortress4j.limiters.login.window=10s"
        ).run(context -> {
            assertFalse(context.getBeansOfType(StatefulRedisConnection.class).isEmpty());

            var registry = context.getBean(RateLimiterRegistry.class);
            var entry = registry.get("login");

            var accepted = 0;
            var rejected = 0;

            // Drive the real limiter through a real Redis container.
            assertTrue(entry.limiter().tryAcquire("x").allowed());
            accepted++;
            assertTrue(entry.limiter().tryAcquire("x").allowed());
            accepted++;
            assertTrue(entry.limiter().tryAcquire("x").allowed());
            accepted++;
            assertFalse(entry.limiter().tryAcquire("x").allowed());
            rejected++;
            // 4th exceeds limit=3

            System.out.println("Accepted:"+ accepted);
            System.out.println("rejected:"+rejected);
        });

    }

    @Test
    void sharesOneBucketAcrossTwoSeparatelyBuiltContexts() {
        // Simulates two app instances pointed at the same Redis.
        String[] props = {
                "fortress4j.backend=redis",
                "fortress4j.redis.uri=" + redisURI(),
                "fortress4j.redis.key-prefix=shared-test",
                "fortress4j.limiters.login.algorithm=fixed-window",
                "fortress4j.limiters.login.limit=2",
                "fortress4j.limiters.login.window=10s"
        };

        runner.withPropertyValues(props).run(ctxA ->
                runner.withPropertyValues(props).run(ctxB -> {
                    var limiterA = ctxA.getBean(RateLimiterRegistry.class).get("login").limiter();
                    var limiterB = ctxB.getBean(RateLimiterRegistry.class).get("login").limiter();

                    assertTrue(limiterA.tryAcquire("shared-key").allowed());
                    assertTrue(limiterB.tryAcquire("shared-key").allowed());
                    assertFalse(limiterA.tryAcquire("shared-key").allowed());   // 2 total, across both contexts
                })
        );
    }

    @Test
    void failsClearlyWhenRedisClassesAreMissing() {
        // Without fortress4j-redis / lettuce on the classpath, backend=redis should fail loudly, not silently fall back.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(Fortress4jAutoConfiguration.class))
                .withClassLoader(new org.springframework.boot.test.context.FilteredClassLoader(
                        io.lettuce.core.RedisClient.class))
                .withPropertyValues(
                        "fortress4j.backend=redis",
                        "fortress4j.redis.uri=" + redisURI(),
                        "fortress4j.limiters.login.algorithm=fixed-window",
                        "fortress4j.limiters.login.limit=3",
                        "fortress4j.limiters.login.window=10s"
                )
                .run(context -> assertNotNull(context.getStartupFailure()));
    }









}
