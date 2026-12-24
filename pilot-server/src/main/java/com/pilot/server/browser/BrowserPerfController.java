package com.pilot.server.browser;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 浏览器性能审计（CWV / CDP Trace / Lighthouse / 堆快照 / 节流）与过程录像导出端点。
 */
@RestController
@RequestMapping("/api/sessions")
public class BrowserPerfController {

    private static final MediaType VIDEO_MP4 = MediaType.parseMediaType("video/mp4");
    private static final MediaType VIDEO_WEBM = MediaType.parseMediaType("video/webm");

    private final SessionService sessions; // 会话存在性校验服务
    private final BrowserPerfAndExportService perfService; // 性能审计与录像导出服务

    public BrowserPerfController(SessionService sessions, BrowserPerfAndExportService perfService) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.perfService = Checks.isNotNull(perfService, "BrowserPerfAndExportService 不能为空");
    }

    /** 执行页面 CWV 性能审计并可选采集 CDP Trace */
    @PostMapping("/{id}/browser/perf-audit")
    public Map<String, Object> perfAudit(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        boolean trace = body != null && Boolean.TRUE.equals(body.get("trace"));
        Double duration = body == null ? null : toNumber(body.get("traceDurationMs"));
        return perfService.perfAudit(id, browserSessionId(body), trace, duration == null ? null : duration.intValue());
    }

    /** 执行 Lighthouse 或内置性能评分审计 */
    @PostMapping("/{id}/browser/lighthouse")
    public Map<String, Object> lighthouse(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        boolean forceBuiltin = body != null && Boolean.TRUE.equals(body.get("forceBuiltin"));
        return perfService.lighthouseAudit(id, browserSessionId(body), forceBuiltin);
    }

    /** 采集 V8 堆快照 */
    @PostMapping("/{id}/browser/heap-snapshot")
    public Map<String, Object> heapSnapshot(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        Double maxBytes = body == null ? null : toNumber(body.get("maxBytes"));
        return perfService.heapSnapshot(id, browserSessionId(body), maxBytes == null ? null : maxBytes.longValue());
    }

    /** 下发 CPU 与网络节流模拟 */
    @PostMapping("/{id}/browser/throttle")
    public Map<String, Object> throttle(@PathVariable String id,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        Double cpuRate = body == null ? null : toNumber(body.get("cpuRate"));
        String networkPreset =
            body == null || body.get("networkPreset") == null ? "none" : String.valueOf(body.get("networkPreset"));
        return perfService.emulateThrottle(id, browserSessionId(body), cpuRate, networkPreset);
    }

    /** 将过程录像转码导出为 MP4 或 WebM */
    @PostMapping("/{id}/browser/recordings/{recordingId}/export")
    public Map<String, Object> exportRecording(@PathVariable String id, @PathVariable String recordingId,
        @RequestBody(required = false) Map<String, Object> body) {
        SessionLookup.require(sessions, id);
        String format = body == null || body.get("format") == null ? "mp4" : String.valueOf(body.get("format"));
        return perfService.exportRecording(id, recordingId, format);
    }

    /** 下载受控导出目录下的录像、Trace 或堆快照文件 */
    @GetMapping("/{id}/browser/exports/{filename}")
    public ResponseEntity<FileSystemResource> downloadExport(@PathVariable String id, @PathVariable String filename) {
        SessionLookup.require(sessions, id);
        if (!perfService.isSafeExportFilename(filename)) {
            return ResponseEntity.badRequest().build();
        }
        // 文件名不合规和这个会话里没有文件要区分开，后者才返回 404。
        Optional<Path> resolved = perfService.resolveExportFile(id, filename);
        if (resolved.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Path file = resolved.get();
        String name = file.getFileName().toString();
        // 按实际文件名确定下载类型，只允许客户端短暂缓存。
        MediaType type = mediaTypeFor(name.toLowerCase(Locale.ROOT));
        String disposition = ContentDisposition.attachment().filename(name).build().toString();
        return ResponseEntity.ok().contentType(type).header(HttpHeaders.CONTENT_DISPOSITION, disposition)
            .header(HttpHeaders.CACHE_CONTROL, "private, max-age=60").body(new FileSystemResource(file));
    }

    /** 没识别出的扩展名按普通二进制文件下载。 */
    private static MediaType mediaTypeFor(String lowerName) {
        if (lowerName.endsWith(".mp4")) {
            return VIDEO_MP4;
        }
        if (lowerName.endsWith(".webm")) {
            return VIDEO_WEBM;
        }
        if (lowerName.endsWith(".json")) {
            return MediaType.APPLICATION_JSON;
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private static String browserSessionId(Map<String, Object> body) {
        return body == null || body.get("browserSessionId") == null ? ""
            : String.valueOf(body.get("browserSessionId")).strip();
    }

    /** 兼容数字和字符串两种传法，无法解析时按没填处理。 */
    private static Double toNumber(Object raw) {
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(raw).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
