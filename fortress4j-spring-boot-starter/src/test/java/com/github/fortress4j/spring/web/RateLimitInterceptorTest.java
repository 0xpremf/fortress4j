package com.github.fortress4j.spring.web;


import com.github.fortress4j.algorithm.tokenBucket.TokenBucketRateLimiter;
import com.github.fortress4j.config.TokenBucketConfig;
import com.github.fortress4j.spring.RateLimit;
import com.github.fortress4j.spring.RateLimiterRegistry;
import com.github.fortress4j.spring.autoconfigure.Fortress4jProperties.OnError;
import com.github.fortress4j.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RateLimitInterceptorTest {

    @RestController
    static class Controller {
        @RateLimit("two")
        @GetMapping("/by-ip")
        String byIp() { return "ok"; }

        @RateLimit(value = "two", key = "header('X-Key')")
        @GetMapping("/by-header")
        String byHeader() { return "ok"; }

        @GetMapping("/open")
        String open() { return "ok"; }
    }

    private static RateLimiterRegistry registry() {
        // Capacity 2, refill once per hour: the third request in a test is always denied.
        var config = new TokenBucketConfig(2, 1, Duration.ofHours(1).toNanos());
        var limiter = new TokenBucketRateLimiter<String>(config, new InMemoryStorage<>());
        return new RateLimiterRegistry(Map.of("two", new RateLimiterRegistry.Entry(limiter, 2)));
    }

    private static MockMvc mvc(RateLimiterRegistry registry, boolean headers, OnError onError) {
        return MockMvcBuilders.standaloneSetup(new Controller())
                .addInterceptors(new RateLimitInterceptor(registry, new SpELKeyResolver(), headers, onError))
                .build();
    }

    private static RequestPostProcessor ip(String address) {
        return request -> { request.setRemoteAddr(address); return request; };
    }

    @Test
    void allowsUpToTheLimitThenReturns429WithRetryAfter() throws Exception {
        MockMvc mvc = mvc(registry(), true, OnError.ALLOW);

        mvc.perform(get("/by-ip").with(ip("1.1.1.1"))).andExpect(status().isOk());
        mvc.perform(get("/by-ip").with(ip("1.1.1.1"))).andExpect(status().isOk());
        mvc.perform(get("/by-ip").with(ip("1.1.1.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void addsRateLimitHeadersWhenEnabled() throws Exception {
        mvc(registry(), true, OnError.ALLOW).perform(get("/by-ip").with(ip("2.2.2.2")))
                .andExpect(status().isOk())
                .andExpect(header().string("RateLimit-Limit", "2"))
                .andExpect(header().string("RateLimit-Request-Remaining-x", "1"))
                .andExpect(header().exists("RateLimit-Reset"));
    }

    @Test
    void omitsRateLimitHeadersWhenDisabled() throws Exception {
        mvc(registry(), false, OnError.ALLOW).perform(get("/by-ip").with(ip("3.3.3.3")))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("RateLimit-Limit"));
    }

    @Test
    void differentClientsHaveSeparateBuckets() throws Exception {
        MockMvc mvc = mvc(registry(), true, OnError.ALLOW);
        for (int i = 0; i < 2; i++) mvc.perform(get("/by-ip").with(ip("4.4.4.4")));

        mvc.perform(get("/by-ip").with(ip("4.4.4.4"))).andExpect(status().isTooManyRequests());
        mvc.perform(get("/by-ip").with(ip("5.5.5.5"))).andExpect(status().isOk());
    }

    @Test
    void keyExpressionSelectsTheBucket() throws Exception {
        MockMvc mvc = mvc(registry(), true, OnError.ALLOW);
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/by-header").header("X-Key", "alice").with(ip("6.6.6.6")));
        }

        mvc.perform(get("/by-header").header("X-Key", "alice").with(ip("7.7.7.7")))
                .andExpect(status().isTooManyRequests());          // same key, different IP
        mvc.perform(get("/by-header").header("X-Key", "bob").with(ip("6.6.6.6")))
                .andExpect(status().isOk());                       // different key, same IP
    }

    @Test
    void missingKeyFallsBackToIpSoTheLimitCannotBeBypassed() throws Exception {
        MockMvc mvc = mvc(registry(), true, OnError.ALLOW);
        for (int i = 0; i < 2; i++) mvc.perform(get("/by-header").with(ip("8.8.8.8")));

        mvc.perform(get("/by-header").with(ip("8.8.8.8"))).andExpect(status().isTooManyRequests());
    }

    @Test
    void unannotatedEndpointsAreNeverLimited() throws Exception {
        MockMvc mvc = mvc(registry(), true, OnError.ALLOW);
        for (int i = 0; i < 10; i++) {
            mvc.perform(get("/open").with(ip("9.9.9.9"))).andExpect(status().isOk());
        }
    }

    @Test
    void limiterFailureAllowsOrDeniesAccordingToOnError() throws Exception {
        var broken = new RateLimiterRegistry(Map.of("two", new RateLimiterRegistry.Entry(key -> {
            throw new IllegalStateException("redis down");
        }, 2)));

        mvc(broken, true, OnError.ALLOW).perform(get("/by-ip")).andExpect(status().isOk());
        mvc(broken, true, OnError.DENY).perform(get("/by-ip")).andExpect(status().isTooManyRequests());
    }
}
