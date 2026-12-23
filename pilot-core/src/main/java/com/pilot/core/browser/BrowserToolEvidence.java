package com.pilot.core.browser;

import com.pilot.core.browser.BrowserTool.BrowserRuntimeHealth;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 浏览器操作证据记录与运行态健康信号分发协作者
 */
@Slf4j
class BrowserToolEvidence {

    private final String sessionId; // 当前浏览器会话标识
    @Getter
    private String parentSessionId; // 父级对话会话标识
    private String runId = ""; // 当前运行轮次标识
    @Getter
    private String agentId = ""; // 当前子代理标识
    private BrowserEvidenceRecorder evidenceRecorder; // 结构化证据落盘回调
    private Consumer<BrowserRuntimeHealth> runtimeHealthListener; // 运行态健康信号订阅者
    private volatile BrowserRuntimeHealth lastRuntimeHealth; // 最近一次操作提取的运行态健康快照

    BrowserToolEvidence(String sessionId) {
        this.sessionId = sessionId;
        this.parentSessionId = sessionId;
    }

    void setRunContext(String parentSessionId, String runId, String agentId) {
        if (parentSessionId != null && !parentSessionId.isBlank()) {
            this.parentSessionId = parentSessionId.strip();
        }
        this.runId = Copies.trimmed(runId);
        this.agentId = Copies.trimmed(agentId);
    }

    void setEvidenceRecorder(BrowserEvidenceRecorder recorder) {
        this.evidenceRecorder = recorder;
    }

    void setRuntimeHealthListener(Consumer<BrowserRuntimeHealth> listener) {
        this.runtimeHealthListener = listener;
    }

    Optional<BrowserRuntimeHealth> lastRuntimeHealth() {
        return Optional.ofNullable(lastRuntimeHealth);
    }

    String record(Source source, String status, String summary, String screenshotPath) {
        return record(source, status, summary, screenshotPath,
                BrowserToolSchema.str(source.getMetadata().get("outputPath")));
    }

    String record(Source source, String status, String summary, String screenshotPath, String outputPath) {
        Map<String, Object> meta = source.getMetadata();
        boolean inspected =
                "inspect".equals(source.getAction()) && !"error".equals(status) && !"blocked".equals(status);
        String shortSummary = Copies.trimmed(summary);
        if (shortSummary.length() > 360) {
            shortSummary = shortSummary.substring(0, 360) + "…";
        }

        // 1. 构造并广播结构化运行态健康快照
        BrowserRuntimeHealth health = BrowserRuntimeHealth.fromMetadata(source.getAction(), source.getUrl(), meta,
                status, shortSummary, inspected);
        lastRuntimeHealth = health;
        Consumer<BrowserRuntimeHealth> listener = runtimeHealthListener;
        if (listener != null) {
            try {
                listener.accept(health);
            } catch (RuntimeException e) {
                log.debug("浏览器运行态健康回调执行失败", e);
            }
        }
        if (evidenceRecorder == null) {
            return "";
        }

        // 2. 提取下载、录像与标签元数据并持久化宿主机证据记录
        try {
            String dlPath = "";
            String dlName = "";
            String dlMime = "";
            long dlBytes = 0L;
            if (meta.get("download") instanceof Map<?, ?> dl) {
                dlPath = BrowserToolSchema.str(dl.get("path"));
                dlName = BrowserToolSchema.str(dl.get("name"));
                dlMime = BrowserToolSchema.str(dl.get("mimeType"));
                if (dl.get("sizeBytes") instanceof Number n) {
                    dlBytes = n.longValue();
                }
            }
            List<String> blocked = meta.get("blockedOrigins") instanceof List<?> list
                    ? list.stream().map(String::valueOf).toList() : List.of();
            String recPath = "";
            if (meta.get("recording") instanceof Map<?, ?> rec) {
                recPath = BrowserToolSchema.str(rec.get("path"));
            }
            String tabId = BrowserToolSchema.str(meta.get("tabId"));
            if (tabId.isEmpty()) {
                tabId = BrowserToolSchema.str(meta.get("activeTabId"));
            }
            String evidenceId = "ev_" + UUID.randomUUID().toString().substring(0, 12);
            evidenceRecorder.record(new BrowserEvidenceRecord(evidenceId, parentSessionId, sessionId, runId, agentId,
                    health.timestamp(), source.getAction(), status, source.getUrl(), source.getTitle(), shortSummary,
                    screenshotPath, dlPath, dlName, dlMime, dlBytes, blocked, health.consoleErrors(),
                    health.failedRequests(), source.getGateKind(), recPath, tabId, health.pageErrors(),
                    health.layoutPass(), health.inspected(), outputPath));
            return evidenceId;
        } catch (RuntimeException ignored) {
            // 证据记录异常不阻断工具主执行
            return "";
        }
    }

    /**
     * 单次浏览器操作产生证据所需的上下文快照
     */
    @Getter
    static class Source {

        private final String action; // 触发证据的浏览器动作名
        private final String url; // 动作对应页面 URL
        private final String title; // 动作对应页面标题
        private final Map<String, Object> metadata; // sidecar 返回的结构化元数据
        private final String gateKind; // 门控类型（payment / auth / sensitive / manual 等）

        Source(String action, String url, String title, Map<String, Object> metadata, String gateKind) {
            this.action = action;
            this.url = url;
            this.title = title;
            this.metadata = metadata == null ? Map.of() : metadata;
            this.gateKind = gateKind;
        }
    }
}
