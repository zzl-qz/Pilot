package com.pilot.kit.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ChecksTest {
    @Test
    void isTrueIsLazyAndSupportsCheckedExceptions() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        Checks.isTrue(true, () -> {
            calls.incrementAndGet();
            return new IOException("unused");
        });
        assertEquals(0, calls.get());

        IOException failure = assertThrows(IOException.class, () -> Checks.isTrue(false, () -> {
            calls.incrementAndGet();
            return new IOException("invalid");
        }));
        assertEquals("invalid", failure.getMessage());
        assertEquals(1, calls.get());
    }

    @Test
    void isNotNullReturnsValueAndThrowsCallerException() throws IOException {
        Object token = new Object();
        assertSame(token, Checks.isNotNull(token, () -> new IllegalStateException("unused")));

        assertEquals("missing", assertThrows(IllegalArgumentException.class,
            () -> Checks.isNotNull(null, () -> new IllegalArgumentException("missing"))).getMessage());
        assertEquals("io null",
            assertThrows(IOException.class, () -> Checks.isNotNull(null, () -> new IOException("io null")))
                .getMessage());
    }

    @Test
    void isNotBlankReturnsStrippedValueAndThrowsCallerException() {
        assertEquals("pilot", Checks.isNotBlank("  pilot \t", () -> new IllegalStateException("unused")));
        assertEquals("pilot", Checks.isNotBlank("　pilot　", () -> new IllegalStateException("unused")));

        assertEquals("blank", assertThrows(IllegalArgumentException.class,
            () -> Checks.isNotBlank("   ", () -> new IllegalArgumentException("blank"))).getMessage());
        assertEquals("null", assertThrows(IllegalArgumentException.class,
            () -> Checks.isNotBlank(null, () -> new IllegalArgumentException("null"))).getMessage());
    }

    @Test
    void messageOverloadsThrowIllegalArgumentException() {
        Checks.isTrue(true, "unused");
        assertEquals("bad cond", assertThrows(IllegalArgumentException.class,
            () -> Checks.isTrue(false, "bad cond")).getMessage());

        assertEquals("ok", Checks.isNotNull("ok", "unused"));
        assertEquals("null val", assertThrows(IllegalArgumentException.class,
            () -> Checks.isNotNull(null, "null val")).getMessage());

        assertEquals("trimmed", Checks.isNotBlank(" trimmed ", "unused"));
        assertEquals("blank val", assertThrows(IllegalArgumentException.class,
            () -> Checks.isNotBlank("  ", "blank val")).getMessage());
    }
}
