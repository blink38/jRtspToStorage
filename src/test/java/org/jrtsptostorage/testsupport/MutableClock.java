package org.jrtsptostorage.testsupport;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;
import org.jrtsptostorage.util.ClockConfiguration;

/** Thread-safe clock controlled by the test (Europe/Paris). */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> now;
    private final ZoneId zone;

    public MutableClock(Instant start) {
        this(new AtomicReference<>(start), ClockConfiguration.ZONE);
    }

    private MutableClock(AtomicReference<Instant> now, ZoneId zone) {
        this.now = now;
        this.zone = zone;
    }

    /** Clock at the given Europe/Paris local date-time ({@code 2026-11-29T18:45:00}). */
    public static MutableClock at(String isoLocal) {
        return new MutableClock(LocalDateTime.parse(isoLocal).atZone(ClockConfiguration.ZONE).toInstant());
    }

    public void advance(Duration d) {
        now.updateAndGet(i -> i.plus(d));
    }

    public void set(Instant instant) {
        now.set(instant);
    }

    public void setLocal(String isoLocal) {
        now.set(LocalDateTime.parse(isoLocal).atZone(zone).toInstant());
    }

    public LocalDateTime localNow() {
        return LocalDateTime.ofInstant(now.get(), zone);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new MutableClock(now, zone);
    }

    @Override
    public Instant instant() {
        return now.get();
    }
}
