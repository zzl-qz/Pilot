package com.pilot.kit.test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** 可控测试时钟：默认固定在指定 UTC 时刻，支持测试中按步推进或直接跳转。 */
public final class FixedClock extends Clock {
    public static final Instant DEFAULT_EPOCH = Instant.parse("2026-01-01T00:00:00Z");

    private final AtomicReference<Instant> current;
    private final ZoneId zone;

    public FixedClock(Instant initial, ZoneId zone) {
        this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public static FixedClock utc() {
        return new FixedClock(DEFAULT_EPOCH, ZoneOffset.UTC);
    }

    public static FixedClock utc(Instant initial) {
        return new FixedClock(initial, ZoneOffset.UTC);
    }

    public static FixedClock utc(String isoInstant) {
        return new FixedClock(Instant.parse(isoInstant), ZoneOffset.UTC);
    }

    public Instant advance(Duration delta) {
        Objects.requireNonNull(delta, "delta");
        return current.updateAndGet(now -> now.plus(delta));
    }

    public Instant advanceSeconds(long seconds) {
        return advance(Duration.ofSeconds(seconds));
    }

    public Instant advanceMillis(long millis) {
        return advance(Duration.ofMillis(millis));
    }

    public void set(Instant instant) {
        current.set(Objects.requireNonNull(instant, "instant"));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId nextZone) {
        return new FixedClock(current.get(), nextZone);
    }

    @Override
    public Instant instant() {
        return current.get();
    }
}
