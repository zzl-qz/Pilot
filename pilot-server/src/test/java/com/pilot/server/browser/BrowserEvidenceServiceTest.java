package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.browser.BrowserEvidenceRecord;

import tools.jackson.databind.ObjectMapper;

class BrowserEvidenceServiceTest {
    @Test
    void summaryCountsOnlyRetrievableScreenshotsAfterPruning(@TempDir Path temp) throws Exception {
        var service = new BrowserEvidenceService(temp, new ObjectMapper());
        Path shot = Files.write(temp.resolve("shot.jpg"), new byte[] {1, 2, 3});
        service.record(new BrowserEvidenceRecord("ev_1", "main", "browser", "run", "", Instant.now(), "inspect",
            "error", "", "", "水平溢出", shot.toString(), "", "", "", 0L, List.of(), 0, 0, ""));
        assertEquals(1, service.summary("main", "run").get("screenshots"));
        assertTrue(service.resolveScreenshot("main", "ev_1").isPresent());
        Files.delete(shot);
        assertTrue(service.resolveScreenshot("main", "ev_1").isEmpty());
        assertEquals(0, service.summary("main", "run").get("screenshots"));
        assertEquals(1, service.summary("main", "run").get("errors"));
        assertEquals("水平溢出", service.find("main", "ev_1").orElseThrow().summary());
    }

    @Test
    void stripedLocksPreserveConcurrentUpdatesAndBoundLockStorage(@TempDir Path temp) throws Exception {
        BrowserEvidenceService service = new BrowserEvidenceService(temp, new ObjectMapper());
        int sessions = 300;
        var pool = Executors.newFixedThreadPool(16);
        try {
            for (int i = 0; i < sessions; i++) {
                String sessionId = "session-" + i;
                pool.submit(() -> service.record(record(sessionId, "one")));
                pool.submit(() -> service.record(record(sessionId, "two")));
            }
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        }
        for (int i = 0; i < sessions; i++) {
            assertEquals(2, service.list("session-" + i, null, 0).size());
        }
    }

    private static BrowserEvidenceRecord record(String sessionId, String id) {
        return new BrowserEvidenceRecord(id, sessionId, sessionId, "run", "", Instant.now(), "test", "ok", "", "", "",
            "", "", "", "", 0L, List.of(), 0, 0, "");
    }
}
