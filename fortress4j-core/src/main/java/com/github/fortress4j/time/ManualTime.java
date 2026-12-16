package com.github.fortress4j.time;

import java.time.*;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

public final class ManualTime extends Clock {

    private static final long NANOS_PER_MILLI = 1_000_000L;

    private final AtomicLong nanosSinceEpoch;
    private final ZoneId zone;

    public ManualTime(AtomicLong nanosSinceEpoch, ZoneId zone){
        this.nanosSinceEpoch=nanosSinceEpoch;
        this.zone= Objects.requireNonNull(zone,"zone cannot be null");
    }

    public static ManualTime startingAt(String isoInstant) {
        return startingAt(Instant.parse(isoInstant));
    }

    public static ManualTime startingAt(Instant start) {
        Objects.requireNonNull(start, "start cannot be null");
        return new ManualTime(new AtomicLong(toNanos(start)), ZoneOffset.UTC);
    }

    /** The same source, as a {@link Clock}. */
    public Clock clock() {
        return this;
    }

    /** The same source, as a nanosecond ticker. */
    public LongSupplier ticker() {
        return nanosSinceEpoch::get;
    }

    public long nanos() {
        return nanosSinceEpoch.get();
    }

    public long millis() {
        return Math.floorDiv(nanosSinceEpoch.get(), NANOS_PER_MILLI);
    }

    public void advance(Duration amount) {
        Objects.requireNonNull(amount, "amount cannot be null");
        if(amount.isNegative()){
            throw new IllegalArgumentException("time cannot move backward");
        }
        nanosSinceEpoch.addAndGet(amount.toNanos());
    }

    public void advanceTo(Instant target) {
        Objects.requireNonNull(target, "target cannot be null");
        long targetNanos = toNanos(target);
        nanosSinceEpoch.updateAndGet(current -> {
            if (targetNanos < current) {
                throw new IllegalArgumentException(
                        "time cannot move backward: " + Instant.ofEpochSecond(0, current) + " -> " + target);
            }
            return targetNanos;
        });
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochSecond(0, nanosSinceEpoch.get());
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new ManualTime(nanosSinceEpoch, newZone);   // shares the same source
    }

    private static long toNanos(Instant instant) {
        return Math.addExact(
                Math.multiplyExact(instant.getEpochSecond(), 1_000_000_000L),
                instant.getNano());
    }



    @Override
    public String toString() { return "ManualTime[" + instant() + ", " + zone + "]"; }

}
