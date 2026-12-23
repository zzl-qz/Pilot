package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;

import tools.jackson.databind.ObjectMapper;

/** {@link BrowserPerfAndExportService} 与 {@link BrowserPerfController} 单元测试。 */
class BrowserPerfAndExportTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsFramesFromReplayJsonSkippingLeadingBlankFrame(@TempDir Path temp) throws Exception {
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp, mapper);
        BrowserPerfAndExportService service = new BrowserPerfAndExportService(mock(BrowserControlService.class),
            evidence, temp.resolve("exports"), mapper, unavailableFfmpeg());

        String jpg1 = encodeSampleImage("jpg", Color.BLUE);
        String png2 = encodeSampleImage("png", Color.GREEN);
        Path replayFile = temp.resolve("sample.replay.json");
        Map<String,
            Object> payload = Map.of("version", 1, "viewport", Map.of("width", 64, "height", 48), "frames",
                List.of(Map.of("offsetMs", 0, "url", "about:blank", "w", 64, "h", 48, "data", jpg1),
                    Map.of("offsetMs", 150, "url", "http://localhost:5173/a", "w", 64, "h", 48, "data", jpg1),
                    Map.of("offsetMs", 450, "url", "http://localhost:5173/b", "w", 64, "h", 48, "data",
                        "data:image/png;base64," + png2),
                    Map.of("offsetMs", 600, "url", "http://localhost:5173/c", "data", "%%%not-base64%%%")));
        mapper.writeValue(replayFile.toFile(), payload);

        BrowserPerfAndExportService.ReplayData parsed = service.parseReplayFrames(replayFile);
        assertEquals(64, parsed.getWidth());
        assertEquals(48, parsed.getHeight());
        assertEquals(2, parsed.getFrames().size());
        assertEquals("jpg", parsed.getFrames().get(0).getExt());
        assertEquals(150L, parsed.getFrames().get(0).getOffsetMs());
        assertEquals("png", parsed.getFrames().get(1).getExt());
        assertEquals(450L, parsed.getFrames().get(1).getOffsetMs());
    }

    @Test
    void fallsBackGracefullyWhenFfmpegUnavailable(@TempDir Path temp) throws Exception {
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp, mapper);
        Path replay = writeTwoFrameReplay(temp.resolve("rec-1.replay.json"));
        recordEvidence(evidence, "s1", "rec-1", replay);

        BrowserPerfAndExportService service = new BrowserPerfAndExportService(mock(BrowserControlService.class),
            evidence, temp.resolve("exports"), mapper, unavailableFfmpeg());

        Map<String, Object> res = service.exportRecording("s1", "rec-1", "mp4");
        assertEquals(false, res.get("ok"));
        assertEquals("mp4", res.get("format"));
        assertTrue(String.valueOf(res.get("fallbackReason")).contains("ffmpeg"));
        assertFalse(String.valueOf(res.get("installHint")).isBlank());
        assertEquals("/api/sessions/s1/browser/evidence/rec-1/recording", res.get("replayUrl"));

        // 真实探测不存在的可执行文件时也不抛异常
        assertFalse(BrowserPerfAndExportService.systemFfmpeg("nonexistent-ffmpeg-binary-xyz-999").isAvailable());
    }

    @Test
    void exportsVideoWithRealFfmpegWhenInstalledOrMockRunner(@TempDir Path temp) throws Exception {
        BrowserEvidenceService evidence = new BrowserEvidenceService(temp, mapper);
        Path replay = writeTwoFrameReplay(temp.resolve("rec-real.replay.json"));
        recordEvidence(evidence, "s1", "rec-real", replay);

        BrowserPerfAndExportService.FfmpegRunner systemRunner =
            BrowserPerfAndExportService.systemFfmpeg(BrowserPerfAndExportService.ffmpegBinaryName());
        boolean hasRealFfmpeg = systemRunner.isAvailable();
        BrowserPerfAndExportService.FfmpegRunner runner = hasRealFfmpeg ? systemRunner : fakeSuccessFfmpeg();

        BrowserPerfAndExportService service = new BrowserPerfAndExportService(mock(BrowserControlService.class),
            evidence, temp.resolve("exports"), mapper, runner);

        Map<String, Object> res = service.exportRecording("s1", "latest", "mp4");
        assertEquals(true, res.get("ok"), () -> "导出失败: " + res);
        assertEquals("mp4", res.get("format"));
        assertEquals(2, res.get("frameCount"));
        assertTrue(((Number)res.get("sizeBytes")).longValue() > 0L);
        String filename = String.valueOf(res.get("filename"));
        assertTrue(filename.endsWith(".mp4"));
        assertEquals("/api/sessions/s1/browser/exports/" + filename, res.get("downloadUrl"));
        assertTrue(Files.isRegularFile(Path.of(String.valueOf(res.get("path")))));
    }

    @Test
    void rejectsFilenameTraversalAndServesValidExports(@TempDir Path temp) throws Exception {
        SessionService sessions = mock(SessionService.class);
        when(sessions.find("s1")).thenReturn(Optional.of(mock(Session.class)));
        Path exportsRoot = temp.resolve("exports");
        BrowserPerfAndExportService service = new BrowserPerfAndExportService(mock(BrowserControlService.class),
            new BrowserEvidenceService(temp, mapper), exportsRoot, mapper, unavailableFfmpeg());
        BrowserPerfController controller = new BrowserPerfController(sessions, service);

        for (String bad : List.of("../secret.mp4", "..", "a/b.mp4", "a\\b.mp4", "evil.sh", ".dot.mp4", "x..y.mp4")) {
            assertFalse(service.isSafeExportFilename(bad), "应拒绝非法文件名: " + bad);
            ResponseEntity<FileSystemResource> resp = controller.downloadExport("s1", bad);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        }
        assertEquals(HttpStatus.NOT_FOUND, controller.downloadExport("s1", "missing.mp4").getStatusCode());

        Path sessionDir = Files.createDirectories(exportsRoot.resolve("s1"));
        Files.writeString(sessionDir.resolve("demo.mp4"), "fake-mp4-data");
        Files.writeString(sessionDir.resolve("heap-1.heapsnapshot"), "{\"snapshot\":{}}");

        ResponseEntity<FileSystemResource> mp4 = controller.downloadExport("s1", "demo.mp4");
        assertEquals(HttpStatus.OK, mp4.getStatusCode());
        assertEquals(MediaType.parseMediaType("video/mp4"), mp4.getHeaders().getContentType());
        assertNotNull(mp4.getBody());

        ResponseEntity<FileSystemResource> heap = controller.downloadExport("s1", "heap-1.heapsnapshot");
        assertEquals(HttpStatus.OK, heap.getStatusCode());
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, heap.getHeaders().getContentType());
    }

    @Test
    void proxiesPerfLighthouseHeapAndThrottleEndpointsCleanly(@TempDir Path temp) {
        SessionService sessions = mock(SessionService.class);
        when(sessions.find("s1")).thenReturn(Optional.of(mock(Session.class)));
        BrowserControlService control = mock(BrowserControlService.class);
        BrowserPerfAndExportService service = new BrowserPerfAndExportService(control,
            new BrowserEvidenceService(temp, mapper), temp.resolve("exports"), mapper, unavailableFfmpeg());
        BrowserPerfController controller = new BrowserPerfController(sessions, service);

        when(control.userAction(eq("s1"), eq(""), eq("perf_audit"), anyMap())).thenReturn(Map.of("ok", true, "text",
            "{\"ok\":true,\"metrics\":{\"lcpMs\":1200},\"ratings\":{\"lcp\":\"good\"},\"trace\":{\"filename\":\"trace-1.json\"}}"));
        Map<String, Object> perf = controller.perfAudit("s1", Map.of("trace", true, "traceDurationMs", 500));
        assertEquals(true, perf.get("ok"));
        assertTrue(perf.get("trace") instanceof Map<?, ?>);
        assertEquals("/api/sessions/s1/browser/exports/trace-1.json",
            ((Map<?, ?>)perf.get("trace")).get("downloadUrl"));

        when(control.userAction(eq("s1"), eq(""), eq("lighthouse_audit"), anyMap())).thenReturn(Map.of("ok", true,
            "text", "{\"ok\":true,\"engine\":\"builtin-cdp-audit\",\"scores\":{\"performance\":92}}"));
        Map<String, Object> lh = controller.lighthouse("s1", Map.of("forceBuiltin", true));
        assertEquals("builtin-cdp-audit", lh.get("engine"));

        when(control.userAction(eq("s1"), eq(""), eq("heap_snapshot"), anyMap())).thenReturn(Map.of("ok", true, "text",
            "{\"ok\":true,\"filename\":\"heap-99.heapsnapshot\",\"sizeBytes\":2048,\"truncated\":false}"));
        Map<String, Object> heap = controller.heapSnapshot("s1", Map.of("maxBytes", 4096));
        assertEquals("/api/sessions/s1/browser/exports/heap-99.heapsnapshot", heap.get("downloadUrl"));

        when(control.userAction(eq("s1"), eq(""), eq("emulate_throttle"), anyMap()))
            .thenReturn(Map.of("ok", true, "text", "{\"ok\":true,\"cpuRate\":20,\"networkPreset\":\"slow-3g\"}"));
        Map<String, Object> throttle = controller.throttle("s1", Map.of("cpuRate", 50, "networkPreset", "SLOW-3G"));
        assertEquals(true, throttle.get("ok"));
        verify(control).userAction("s1", "", "emulate_throttle", Map.of("cpuRate", 20.0, "networkPreset", "slow-3g"));

        // 非法节流预设与非法导出格式直接拦截
        BrowserControlService unused = mock(BrowserControlService.class);
        BrowserPerfController strict = new BrowserPerfController(sessions, new BrowserPerfAndExportService(unused,
            new BrowserEvidenceService(temp, mapper), temp.resolve("exports"), mapper, unavailableFfmpeg()));
        assertEquals(false, strict.throttle("s1", Map.of("networkPreset", "warp-9")).get("ok"));
        assertEquals(false, strict.exportRecording("s1", "rec-1", Map.of("format", "avi")).get("ok"));
        verifyNoInteractions(unused);
    }

    private Path writeTwoFrameReplay(Path file) throws Exception {
        String f1 = encodeSampleImage("jpg", Color.RED);
        String f2 = encodeSampleImage("jpg", Color.BLUE);
        Map<String,
            Object> replay = Map.of("version", 1, "viewport", Map.of("width", 64, "height", 48), "frames",
                List.of(Map.of("offsetMs", 0, "url", "http://localhost:5173/", "w", 64, "h", 48, "data", f1),
                    Map.of("offsetMs", 300, "url", "http://localhost:5173/next", "w", 64, "h", 48, "data", f2)));
        mapper.writeValue(file.toFile(), replay);
        return file;
    }

    private static void recordEvidence(BrowserEvidenceService evidence, String sessionId, String id, Path replayPath) {
        evidence.record(new BrowserEvidenceRecord(id, sessionId, sessionId, "run-1", "", Instant.now(), "record", "ok",
            "http://localhost:5173/", "Demo", "recorded", "", "", "", "", 0L, List.of(), 0, 0, "",
            replayPath.toString()));
    }

    private static String encodeSampleImage(String format, Color color) throws Exception {
        BufferedImage img = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, 64, 48);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, format, out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static BrowserPerfAndExportService.FfmpegRunner unavailableFfmpeg() {
        return new BrowserPerfAndExportService.FfmpegRunner() {
            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public String transcode(Path concatList, Path outputFile, String format, int width, int height) {
                return "unavailable";
            }
        };
    }

    private static BrowserPerfAndExportService.FfmpegRunner fakeSuccessFfmpeg() {
        return new BrowserPerfAndExportService.FfmpegRunner() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String transcode(Path concatList, Path outputFile, String format, int width, int height) {
                try {
                    Files.write(outputFile, new byte[] {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p'});
                    return null;
                } catch (Exception e) {
                    return e.getMessage();
                }
            }
        };
    }
}
