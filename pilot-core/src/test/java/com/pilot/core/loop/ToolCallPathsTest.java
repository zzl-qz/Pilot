package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.Tool;

class ToolCallPathsTest {
    private static ToolCall call(String name, Map<String, Object> args) {
        return new ToolCall("call-1", name, args);
    }

    @Test
    void describesThePathOrTheMoveEndpoints() {
        assertEquals("read_file a.txt", ToolCallPaths.describe(call("read_file", Map.of("path", "a.txt"))));
        assertEquals("move_file a.txt -> b.txt",
            ToolCallPaths.describe(call("move_file", Map.of("source", "a.txt", "destination", "b.txt"))));
    }

    @Test
    void describesPatchTargetsFromTheUnifiedDiff() {
        String patch = "*** Update File: src/A.java\n*** Add File: src/B.java\n";

        assertEquals("apply_patch src/A.java, src/B.java",
            ToolCallPaths.describe(call("apply_patch", Map.of("patch", patch))));
    }

    @Test
    void fallsBackToPatternThenCommand() {
        assertEquals("search needle", ToolCallPaths.describe(call("search", Map.of("pattern", "needle"))));
        assertEquals("run_command mvn test",
            ToolCallPaths.describe(call("run_command", Map.of("command", "mvn test"))));
        assertEquals("read_file", ToolCallPaths.describe(call("read_file", Map.of())));
    }

    @Test
    void classifiesReadAndWritePaths() {
        Set<String> read = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();

        ToolCallPaths.collectTouched(call("read_file", Map.of("path", "a.txt")), read, modified);
        ToolCallPaths.collectTouched(call("edit_file", Map.of("path", "b.txt")), read, modified);
        ToolCallPaths.collectTouched(call("move_file", Map.of("source", "c.txt", "destination", "d.txt")), read,
            modified);
        ToolCallPaths.collectTouched(call("apply_patch", Map.of("patch", "*** Delete File: e.txt\n")), read, modified);

        assertEquals(List.of("a.txt"), List.copyOf(read));
        assertEquals(List.of("b.txt", "c.txt", "d.txt", "e.txt"), List.copyOf(modified));
    }

    @Test
    void prefersTheToolsOwnResourceDeclaration() {
        Set<String> read = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();

        ToolCallPaths.collectTouched(call("read_file", Map.of("path", "ignored.txt")), read, modified,
            name -> toolWith(List.of("declared.txt"), List.of("written.txt")));

        assertEquals(List.of("declared.txt"), List.copyOf(read));
        assertEquals(List.of("written.txt"), List.copyOf(modified));
    }

    @Test
    void fallsBackToTheGenericParsingWhenTheToolDeclaresNothing() {
        Set<String> read = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();

        ToolCallPaths.collectTouched(call("read_file", Map.of("path", "a.txt")), read, modified,
            name -> toolWith(List.of(), List.of()));

        assertEquals(List.of("a.txt"), List.copyOf(read));
        assertTrue(modified.isEmpty());
    }

    private static Tool toolWith(List<String> reads, List<String> writes) {
        return new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of();
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "";
            }

            @Override
            public List<String> readPaths(Map<String, Object> args) {
                return reads;
            }

            @Override
            public List<String> writtenPaths(Map<String, Object> args) {
                return writes;
            }
        };
    }

    @Test
    void ignoresUnrecognizedToolsAndUnsafePathText() {
        Set<String> read = new LinkedHashSet<>();
        Set<String> modified = new LinkedHashSet<>();

        ToolCallPaths.collectTouched(call("web_fetch", Map.of("url", "https://example.com")), read, modified);
        ToolCallPaths.collectTouched(call("read_file", Map.of("path", "<script>")), read, modified);

        assertTrue(read.isEmpty());
        assertTrue(modified.isEmpty());
    }

    @Test
    void validatesTheTrackedPathShape() {
        assertTrue(ToolCallPaths.validTrackedPath("src/A.java"));
        assertFalse(ToolCallPaths.validTrackedPath(" "));
        assertFalse(ToolCallPaths.validTrackedPath("a\nb"));
        assertFalse(ToolCallPaths.validTrackedPath("<x>"));
        assertFalse(ToolCallPaths.validTrackedPath("a".repeat(301)));
    }
}
