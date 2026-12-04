package com.pilot.kit.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ChecksTest {
    @Test
    void thatAndRejectIfAreLazyOnHappyPathAndSupportCheckedExceptions() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        Checks.that(true, () -> {
            calls.incrementAndGet();
            return new IOException("should not run");
        });
        Checks.rejectIf(false, () -> {
            calls.incrementAndGet();
            return new IOException("should not run");
        });
        assertEquals(0, calls.get());

        IOException fromThat = assertThrows(IOException.class, () -> Checks.that(false, () -> {
            calls.incrementAndGet();
            return new IOException("invalid url");
        }));
        assertEquals("invalid url", fromThat.getMessage());
        assertEquals(1, calls.get());

        IOException fromReject = assertThrows(IOException.class, () -> Checks.rejectIf(true, () -> {
            calls.incrementAndGet();
            return new IOException("blocked host");
        }));
        assertEquals("blocked host", fromReject.getMessage());
        assertEquals(2, calls.get());
    }

    @Test
    void argAndStateSupportEagerAndLazyMessages() {
        AtomicInteger calls = new AtomicInteger();
        Checks.arg(true, "ok");
        Checks.arg(true, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        Checks.state(true, "ok");
        Checks.state(true, () -> {
            calls.incrementAndGet();
            return "unused";
        });
        assertEquals(0, calls.get());

        assertEquals("bad arg",
            assertThrows(IllegalArgumentException.class, () -> Checks.arg(false, "bad arg")).getMessage());
        assertEquals("lazy arg", assertThrows(IllegalArgumentException.class, () -> Checks.arg(false, () -> {
            calls.incrementAndGet();
            return "lazy arg";
        })).getMessage());
        assertEquals("bad state",
            assertThrows(IllegalStateException.class, () -> Checks.state(false, "bad state")).getMessage());
        assertEquals("lazy state", assertThrows(IllegalStateException.class, () -> Checks.state(false, () -> {
            calls.incrementAndGet();
            return "lazy state";
        })).getMessage());
        assertEquals(2, calls.get());
    }

    @Test
    void notNullAndNotBlankReturnCleanValuesAndThrowOnViolation() throws IOException {
        Object token = new Object();
        assertSame(token, Checks.notNull(token, "required"));
        assertSame(token, Checks.notNull(token, () -> new IOException("unused")));
        assertEquals("pilot", Checks.notBlank("  pilot \t", "blank"));
        assertEquals("pilot", Checks.notBlank("\u3000pilot\u3000", () -> new IOException("unused")));

        Object missing = null;
        assertEquals("missing",
            assertThrows(IllegalArgumentException.class, () -> Checks.notNull(missing, "missing")).getMessage());
        assertEquals("io null",
            assertThrows(IOException.class, () -> Checks.notNull(missing, () -> new IOException("io null")))
                .getMessage());
        assertEquals("blank",
            assertThrows(IllegalArgumentException.class, () -> Checks.notBlank("   ", "blank")).getMessage());
        assertEquals("io blank",
            assertThrows(IOException.class, () -> Checks.notBlank(null, () -> new IOException("io blank")))
                .getMessage());
    }

    @Test
    void foundUnwrapsValueOrOptionalAndThrowsNoSuchElement() {
        assertEquals("hit", Checks.found("hit", "not found"));
        assertEquals("opt", Checks.found(Optional.of("opt"), "not found"));

        String absent = null;
        assertEquals("资源缺失",
            assertThrows(NoSuchElementException.class, () -> Checks.found(absent, "资源缺失")).getMessage());
        assertEquals("请求的资源不存在",
            assertThrows(NoSuchElementException.class, () -> Checks.found(Optional.empty(), "  ")).getMessage());
        Optional<String> nullOpt = null;
        assertEquals("空可选",
            assertThrows(NoSuchElementException.class, () -> Checks.found(nullOpt, "空可选")).getMessage());
    }

    @Test
    void inRangeValidatesInclusiveBounds() {
        assertEquals(1, Checks.inRange(1, 1, 10, "oob"));
        assertEquals(10, Checks.inRange(10, 1, 10, "oob"));
        assertEquals(5L, Checks.inRange(5L, 1L, 10L, "oob"));

        assertEquals("int oob",
            assertThrows(IllegalArgumentException.class, () -> Checks.inRange(0, 1, 10, "int oob")).getMessage());
        assertEquals("long oob",
            assertThrows(IllegalArgumentException.class, () -> Checks.inRange(11L, 1L, 10L, "long oob")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> Checks.inRange(5, 10, 1, "bad bounds"));
        assertThrows(IllegalArgumentException.class, () -> Checks.inRange(5L, 10L, 1L, "bad bounds"));
    }

    @Test
    void nullSupplierOrNullThrownIsRejectedExplicitly() {
        assertThrows(NullPointerException.class, () -> Checks.that(false, null));
        assertThrows(IllegalStateException.class, () -> Checks.that(false, () -> null));
    }
}
