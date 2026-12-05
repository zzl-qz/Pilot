package com.pilot.kit.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.pilot.kit.schema.Param;

class ArgsBinderTest {
    record DiffArgs(@Param(required = false, desc = "是否暂存") boolean staged,
        @Param(required = false, desc = "相对路径") String path,
        @Param(required = false, name = "stat_only", desc = "只看统计") boolean statOnly,
        @Param(required = false, name = "max_lines", min = 20, max = 800, clamp = true) Integer maxLines) {
    }

    record StrictBooleanArgs(@Param(strict = true) boolean flag) {
    }

    record StrictArgs(@Param(required = true, desc = "关键字") String query,
        @Param(required = false, min = 1, max = 10) Integer limit, @Param(required = false, enumValues = {
            "fast", "deep"}) String mode,
        @Param(required = false) List<String> tags, @Param(required = false) Optional<String> scope){
    }

    @Test
    void strictBooleanRejectsLooseStrings() {
        assertTrue(ArgsBinder.bind(StrictBooleanArgs.class, Map.of("flag", true)).flag());
        assertFalse(ArgsBinder.bind(StrictBooleanArgs.class, Map.of("flag", false)).flag());
        assertThrows(ArgsBindingException.class,
            () -> ArgsBinder.bind(StrictBooleanArgs.class, Map.of("flag", "true")));
        assertThrows(ArgsBindingException.class, () -> ArgsBinder.bind(StrictBooleanArgs.class, Map.of("flag", "1")));
    }

    @Test
    void bindsDefaultsCoercionsAndClampedBounds() {
        DiffArgs defaults = ArgsBinder.bind(DiffArgs.class, Map.of());
        assertFalse(defaults.staged());
        assertNull(defaults.path());
        assertFalse(defaults.statOnly());
        assertNull(defaults.maxLines());

        DiffArgs coerced = ArgsBinder.bind(DiffArgs.class,
            Map.of("staged", "true", "path", " src/App.java ", "stat_only", true, "max_lines", "9999"));
        assertTrue(coerced.staged());
        assertEquals("src/App.java", coerced.path());
        assertTrue(coerced.statOnly());
        assertEquals(800, coerced.maxLines());

        DiffArgs low = ArgsBinder.bind(DiffArgs.class, Map.of("max_lines", 5));
        assertEquals(20, low.maxLines());
    }

    @Test
    void validatesRequiredStrictRangeAndEnumValues() {
        assertThrows(ArgsBindingException.class, () -> ArgsBinder.bind(StrictArgs.class, Map.of()));
        assertThrows(ArgsBindingException.class, () -> ArgsBinder.bind(StrictArgs.class, Map.of("query", "   ")));
        assertThrows(ArgsBindingException.class,
            () -> ArgsBinder.bind(StrictArgs.class, Map.of("query", "ok", "limit", 99)));
        assertThrows(ArgsBindingException.class,
            () -> ArgsBinder.bind(StrictArgs.class, Map.of("query", "ok", "mode", "invalid")));

        StrictArgs bound = ArgsBinder.bind(StrictArgs.class,
            Map.of("query", "hello", "limit", 5, "mode", "deep", "tags", List.of("a", "b"), "scope", "repo"));
        assertEquals("hello", bound.query());
        assertEquals(5, bound.limit());
        assertEquals("deep", bound.mode());
        assertEquals(List.of("a", "b"), bound.tags());
        assertEquals(Optional.of("repo"), bound.scope());
    }
}
