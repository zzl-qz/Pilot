package com.pilot.core.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class JsonlTraceRecorderTest {
    private static final ObjectMapper MAPPER = Jsons.mapper();

    @TempDir
    Path tempDir;

    @Test
    void recordsTimestampSessionIdRunIdAndIncrementingStep() throws Exception {
        Path traceFile = tempDir.resolve("traces/ses-trace.jsonl");
        JsonlTraceRecorder recorder = new JsonlTraceRecorder(traceFile, MAPPER, "ses-trace", "run-42");

        recorder.record(new ToolCall("c1", "read_file", Map.of("path", "pom.xml")), "ok content", 12L);
        recorder.record(new ToolCall("c2", "run_command", Map.of("command", "mvn test")), "ERROR: failed", 340L);

        List<String> lines = Files.readAllLines(traceFile);
        assertEquals(2, lines.size());

        JsonNode first = MAPPER.readTree(lines.get(0));
        assertFalse(first.path("timestamp").asString("").isBlank());
        Instant.parse(first.path("timestamp").asString(""));
        assertEquals("ses-trace", first.path("sessionId").asString(""));
        assertEquals("run-42", first.path("runId").asString(""));
        assertEquals(1, first.path("step").asInt());
        assertEquals("c1", first.path("callId").asString(""));
        assertEquals("EXECUTED", first.path("decision").asString(""));

        JsonNode second = MAPPER.readTree(lines.get(1));
        assertEquals("ses-trace", second.path("sessionId").asString(""));
        assertEquals("run-42", second.path("runId").asString(""));
        assertEquals(2, second.path("step").asInt());
        assertEquals("FAILED", second.path("decision").asString(""));
        assertTrue(second.path("latencyMs").asLong() == 340L);
    }
}
