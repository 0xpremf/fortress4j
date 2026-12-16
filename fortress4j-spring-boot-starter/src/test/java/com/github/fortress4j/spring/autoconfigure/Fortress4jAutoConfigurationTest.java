package com.github.fortress4j.spring.autoconfigure;

import com.github.fortress4j.spring.RateLimiterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

class Fortress4jAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(Fortress4jAutoConfiguration.class));

    @Test
    void buildsNamedLimitersFromProperties() {
        runner.withPropertyValues(
                "fortress4j.limiters.login.algorithm=fixed-window",
                "fortress4j.limiters.login.limit=5",
                "fortress4j.limiters.login.window=1m",
                "fortress4j.limiters.api.algorithm=token-bucket",
                "fortress4j.limiters.api.capacity=10",
                "fortress4j.limiters.api.refill-amount=2",
                "fortress4j.limiters.api.refill-interval=1s",
                "fortress4j.limiters.burst.algorithm=sliding-window",
                "fortress4j.limiters.burst.limit=3",
                "fortress4j.limiters.burst.window=10s"
        ).run(context -> {
            var registry = context.getBean(RateLimiterRegistry.class);
            assertEquals(3, registry.names().size());
            assertEquals(5, registry.get("login").limit());
            assertEquals(10, registry.get("api").limit());
            assertEquals(3, registry.get("burst").limit());
        });
    }

    @Test
    void worksWithNoLimitersConfigured() {
        runner.run(context -> assertTrue(context.getBean(RateLimiterRegistry.class).names().isEmpty()));
    }

    @Test
    void backsOffWhenDisabled() {
        runner.withPropertyValues("fortress4j.enabled=false")
                .run(context -> assertTrue(context.getBeansOfType(RateLimiterRegistry.class).isEmpty()));
    }

    @Test
    void missingRequiredPropertyFailsStartupWithAClearMessage() {
        runner.withPropertyValues(
                "fortress4j.limiters.bad.algorithm=token-bucket",
                "fortress4j.limiters.bad.capacity=10"            // refill-amount and refill-interval missing
        ).run(context -> {
            assertNotNull(context.getStartupFailure());
            assertTrue(rootMessage(context.getStartupFailure()).contains("fortress4j.limiters.bad.refill-amount"));
        });
    }

    @Test
    void userDefinedRegistryWins() {
        runner.withBean(RateLimiterRegistry.class, () -> new RateLimiterRegistry(java.util.Map.of()))
                .withPropertyValues(
                        "fortress4j.limiters.login.algorithm=fixed-window",
                        "fortress4j.limiters.login.limit=5",
                        "fortress4j.limiters.login.window=1m")
                .run(context -> assertTrue(context.getBean(RateLimiterRegistry.class).names().isEmpty()));
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage());
    }
}