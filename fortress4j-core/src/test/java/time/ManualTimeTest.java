package time;


import com.github.fortress4j.time.ManualTime;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ManualTimeTest {
    @Test
    void clockAndTickerAdvanceTogether(){
        var time = ManualTime.startingAt("2026-01-01T00:00:00Z");
        long before = time.ticker().getAsLong();

        time.advance(Duration.ofMillis(1_500));

        assertEquals(Instant.parse("2026-01-01T00:00:01.500Z"), time.clock().instant());
        assertEquals(before+1_500_000_000L, time.ticker().getAsLong());
    }

    @Test
    void millisAgreesWithNow() {
        var time = ManualTime.startingAt("2026-01-01T00:00:00Z");
        time.advance(Duration.ofMillis(2_345));
        assertEquals(time.instant().toEpochMilli(), time.millis());
    }

    @Test
    void advanceToJumpsExactly() {
        var time = ManualTime.startingAt("2026-01-01T00:00:00Z");
        time.advanceTo(Instant.parse("2026-01-01T00:01:00Z"));
        assertEquals(60_000L, time.millis() - Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
    }

    @Test
    void withZoneSharesTheSameSource() {
        var time = ManualTime.startingAt("2026-01-01T00:00:00Z");
        var other = time.withZone(java.time.ZoneId.of("Asia/Kolkata"));
        time.advance(Duration.ofSeconds(5));
        assertEquals(time.instant(), other.instant());
    }

    @Test
    void rejectNegativeTime(){
        var time = ManualTime.startingAt("2026-01-01T00:00:00Z");
        var other = time.withZone(java.time.ZoneId.of("Asia/Kolkata"));


        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                ()-> time.advance(Duration.ofSeconds(-5))
        );

        assertEquals("time cannot move backward",exception.getMessage());



    }
}
