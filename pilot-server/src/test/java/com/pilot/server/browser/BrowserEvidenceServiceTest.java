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

    @Test
    void deserializesLegacyJsonWithoutOutputPathAndPreservesNewOutputPath(@TempDir Path temp) throws Exception {
        String legacyJson = """
            [
              {
                "id": "ev_legacy",
                "sessionId": "ses_legacy",
                "browserSessionId": "ses_legacy",
                "runId": "r1",
                "agentId": "",
                "timestamp": "2026-01-01T00:00:00Z",
                "action": "screenshot",
                "status": "ok",
                "url": "http://127.0.0.1:5173/",
                "title": "Demo",
                "summary": "ok",
                "screenshotPath": "",
                "downloadPath": "",
                "downloadName": "",
                "downloadMime": "",
                "downloadBytes": 0,
                "blockedOrigins": [],
                "consoleErrors": 0,
                "failedRequests": 0,
                "gateKind": "",
                "recordingPath": "",
                "tabId": "tab-1",
                "pageErrors": 0,
                "layoutPass": null,
                "inspected": false
              }
            ]
            """;
        Files.writeString(temp.resolve("ses_legacy.json"), legacyJson);
        BrowserEvidenceService service = new BrowserEvidenceService(temp, new ObjectMapper());
        List<BrowserEvidenceRecord> loaded = service.list("ses_legacy", null, 10);
        assertEquals(1, loaded.size());
        assertEquals("", loaded.getFirst().outputPath(), "旧 JSON 缺 outputPath 时应反序列化为空串");

        service.record(new BrowserEvidenceRecord("ev_out", "ses_legacy", "ses_legacy", "r2", "", Instant.now(),
            "screenshot", "ok", "http://127.0.0.1:5173/", "Demo", "ok", "", "", "", "", 0L, List.of(), 0, 0, "", "",
            "tab-1", 0, null, false, "artifacts/final.png"));
        assertEquals("artifacts/final.png", service.find("ses_legacy", "ev_out").orElseThrow().outputPath());
    }

    @Test
    void summaryCountsRecordsWithPageErrorsEvenWhenStatusIsOk(@TempDir Path temp) {
        BrowserEvidenceService service = new BrowserEvidenceService(temp, new ObjectMapper());
        service.record(new BrowserEvidenceRecord("ev_pe", "ses_pe", "ses_pe", "r1", "", Instant.now(), "observe", "ok",
            "http://127.0.0.1:5173/", "Demo", "ok", "", "", "", "", 0L, List.of(), 0, 0, "", "", "tab-1", 2, null,
            false, ""));
        assertEquals(1, service.summary("ses_pe", "r1").get("errors"), "pageErrors > 0 必须计入错误摘要");
    }

    private static BrowserEvidenceRecord record(String sessionId, String id) {
        return new BrowserEvidenceRecord(id, sessionId, sessionId, "run", "", Instant.now(), "test", "ok", "", "", "",
            "", "", "", "", 0L, List.of(), 0, 0, "");
    }
}
