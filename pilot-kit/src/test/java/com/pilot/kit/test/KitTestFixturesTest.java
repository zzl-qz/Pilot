package com.pilot.kit.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KitTestFixturesTest {
    @TempDir
    Path tempDir;

    @Test
    void fixedClockAdvancesAndResetsDeterministically() {
        FixedClock clock = FixedClock.utc("2026-06-01T12:00:00Z");
        assertEquals(Instant.parse("2026-06-01T12:00:00Z"), clock.instant());
        clock.advanceSeconds(15);
        clock.advanceMillis(250);
        assertEquals(Instant.parse("2026-06-01T12:00:15.250Z"), clock.instant());
        clock.set(FixedClock.DEFAULT_EPOCH);
        assertEquals(FixedClock.DEFAULT_EPOCH, clock.instant());
    }

    @Test
    void sseFixtureRecorderAndServerRoundTripOffline() throws Exception {
        SseFixtureRecorder.RecordedResponse recorded =
            new SseFixtureRecorder.RecordedResponse(200, "text/event-stream; charset=utf-8",
                Map.of("X-Test-Header", "ok"), "data: {\"delta\":\"hello\"}\n\ndata: [DONE]\n\n");
        Path file = tempDir.resolve("sample.sse");
        SseFixtureRecorder.writeTo(file, recorded);
        SseFixtureRecorder.RecordedResponse loaded = SseFixtureRecorder.loadFrom(file);
        assertEquals(200, loaded.status());
        assertEquals("ok", loaded.headers().get("X-Test-Header"));
        assertTrue(loaded.body().contains("[DONE]"));

        try (SseFixtureServer server = SseFixtureServer.start()) {
            server.enqueue(loaded);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(server.url("/v1/chat/completions")))
                    .header("Authorization", "Bearer test")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"demo\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("ok", response.headers().firstValue("X-Test-Header").orElse(""));
            assertTrue(response.body().contains("hello"));
            assertEquals("Bearer test", server.lastRequest().firstHeader("Authorization"));
            assertTrue(server.lastRequest().body().contains("demo"));
        }
    }
}
