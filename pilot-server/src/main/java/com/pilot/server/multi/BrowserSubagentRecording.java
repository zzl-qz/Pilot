package com.pilot.server.multi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserTool;
import com.pilot.server.browser.BrowserRuntime;

/**
 * 浏览器子代理过程录屏触发判定与启停证据保存辅助。
 */
final class BrowserSubagentRecording {

    private BrowserSubagentRecording() {
    }

    /** 明确关闭录屏就尊重设置，没指定时再看任务要求和浏览器是否有窗口。 */
    static boolean shouldStart(BrowserBackend backend, BrowserSubagentTool.Invocation invocation) {
        if (!backend.supportsProcessRecording() || Boolean.FALSE.equals(invocation.getRecord())) {
            return false;
        }
        if (Boolean.TRUE.equals(invocation.getRecord())
            || mentionsRecording(invocation.getTask(), invocation.getLabel(), invocation.getBackground())) {
            return true;
        }
        BrowserRuntime runtime = BrowserRuntime.unwrap(backend);
        return runtime != null && !runtime.headless();
    }

    /** 录屏是可选的，启动失败就继续执行浏览器任务，后面也不用停录。 */
    static boolean start(BrowserBackend backend, String browserSessionId) {
        if (!backend.supportsProcessRecording()) {
            return false;
        }
        try {
            backend.execute(browserSessionId, Map.of("op", "record", "mode", "start"), Duration.ofSeconds(5));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 停录和保存证据分开处理，没有可用操作记录时可以只做清理。 */
    static void stop(BrowserBackend backend, String sessionId, String runId, String browserSessionId, String agentId,
        BrowserEvidenceRecorder recorder, boolean saveEvidence) {
        try {
            Path target = BrowserTool.nextRecordingFile(browserSessionId);
            BrowserBackend.Reply reply = backend.execute(browserSessionId,
                Map.of("op", "record", "mode", "stop", "path", target.toString()), Duration.ofSeconds(10));
            if (!saveEvidence) {
                Files.deleteIfExists(target);
                return;
            }
            // 以后端实际返回的路径为准，申请过文件名不代表录屏已经写好。
            Map<String, Object> meta = reply.metadata();
            String recPath = "";
            if (meta.get("recording") instanceof Map<?, ?> rec) {
                recPath = SubagentSupport.text(rec.get("path"));
            }
            if (recPath.isBlank()) return;
            recorder.record(new BrowserEvidenceRecord("ev_" + UUID.randomUUID().toString().substring(0, 12),
                sessionId, browserSessionId, runId, agentId, Instant.now(), "record", "ok",
                SubagentSupport.text(meta.get("url")), SubagentSupport.text(meta.get("title")), reply.text(), "",
                "", "", "", 0L, List.of(), meta.get("consoleErrors") instanceof Number n ? n.intValue() : 0,
                meta.get("failedRequests") instanceof Number n ? n.intValue() : 0, "", recPath, "",
                meta.get("pageErrors") instanceof Number p ? p.intValue() : 0, null, false, ""));
        } catch (RuntimeException | IOException ignored) {
            // 录屏保存失败不影响子代理主结论交付
        }
    }

    private static boolean mentionsRecording(String... texts) {
        for (String raw : texts) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String lower = raw.toLowerCase(Locale.ROOT);
            if (lower.contains("录屏") || lower.contains("录像") || lower.contains("录制") || lower.contains("record")
                || lower.contains("replay") || lower.contains("video")) {
                return true;
            }
        }
        return false;
    }
}
