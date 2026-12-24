package com.pilot.core.browser;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.pilot.kit.util.Copies;

/**
 * 浏览器操作的结构化宿主机证据，用于任务结果追踪、证据回看与截图反馈定位。
 */
public record BrowserEvidenceRecord(String id, String sessionId, String browserSessionId, String runId, String agentId,
    Instant timestamp, String action, String status, String url, String title, String summary, String screenshotPath,
    String downloadPath, String downloadName, String downloadMime, long downloadBytes, List<String> blockedOrigins,
    int consoleErrors, int failedRequests, String gateKind, String recordingPath, String tabId,
    @JsonSetter(nulls = Nulls.AS_EMPTY) int pageErrors, Boolean layoutPass,
    @JsonSetter(nulls = Nulls.AS_EMPTY) boolean inspected, @JsonSetter(nulls = Nulls.AS_EMPTY) String outputPath) {

    /** 已执行的操作和未完成的追加观察分开结算，后续只需补观察。 */
    public static final String OBSERVATION_FAILED = "动作已执行，追加观察失败。请单独 observe 核对结果，不要重放原动作。";

    // 兼容旧调用方：省略工作区 outputPath（默认空串）
    public BrowserEvidenceRecord(String id, String sessionId, String browserSessionId, String runId, String agentId,
        Instant timestamp, String action, String status, String url, String title, String summary,
        String screenshotPath, String downloadPath, String downloadName, String downloadMime, long downloadBytes,
        List<String> blockedOrigins, int consoleErrors, int failedRequests, String gateKind, String recordingPath,
        String tabId, int pageErrors, Boolean layoutPass, boolean inspected) {
        this(id, sessionId, browserSessionId, runId, agentId, timestamp, action, status, url, title, summary,
            screenshotPath, downloadPath, downloadName, downloadMime, downloadBytes, blockedOrigins, consoleErrors,
            failedRequests, gateKind, recordingPath, tabId, pageErrors, layoutPass, inspected, "");
    }

    // 兼容旧调用方：不含 pageErrors / layoutPass / inspected / outputPath
    public BrowserEvidenceRecord(String id, String sessionId, String browserSessionId, String runId, String agentId,
        Instant timestamp, String action, String status, String url, String title, String summary,
        String screenshotPath, String downloadPath, String downloadName, String downloadMime, long downloadBytes,
        List<String> blockedOrigins, int consoleErrors, int failedRequests, String gateKind, String recordingPath,
        String tabId) {
        this(id, sessionId, browserSessionId, runId, agentId, timestamp, action, status, url, title, summary,
            screenshotPath, downloadPath, downloadName, downloadMime, downloadBytes, blockedOrigins, consoleErrors,
            failedRequests, gateKind, recordingPath, tabId, 0, null, false, "");
    }

    // 兼容旧调用方：不含 tabId 及后续健康诊断字段
    public BrowserEvidenceRecord(String id, String sessionId, String browserSessionId, String runId, String agentId,
        Instant timestamp, String action, String status, String url, String title, String summary,
        String screenshotPath, String downloadPath, String downloadName, String downloadMime, long downloadBytes,
        List<String> blockedOrigins, int consoleErrors, int failedRequests, String gateKind, String recordingPath) {
        this(id, sessionId, browserSessionId, runId, agentId, timestamp, action, status, url, title, summary,
            screenshotPath, downloadPath, downloadName, downloadMime, downloadBytes, blockedOrigins, consoleErrors,
            failedRequests, gateKind, recordingPath, "", 0, null, false, "");
    }

    // 兼容最早版本构造：省略录像路径、标签 ID 与健康字段
    public BrowserEvidenceRecord(String id, String sessionId, String browserSessionId, String runId, String agentId,
        Instant timestamp, String action, String status, String url, String title, String summary,
        String screenshotPath, String downloadPath, String downloadName, String downloadMime, long downloadBytes,
        List<String> blockedOrigins, int consoleErrors, int failedRequests, String gateKind) {
        this(id, sessionId, browserSessionId, runId, agentId, timestamp, action, status, url, title, summary,
            screenshotPath, downloadPath, downloadName, downloadMime, downloadBytes, blockedOrigins, consoleErrors,
            failedRequests, gateKind, "", "", 0, null, false, "");
    }

    // 不同浏览器给的字段不一定齐，缺失的时间用当前时间，负数不能当作文件大小或错误数
    public BrowserEvidenceRecord {
        // 清理会话与执行标识字段
        id = Copies.trimmed(id);
        sessionId = Copies.trimmed(sessionId);
        browserSessionId = Copies.trimmed(browserSessionId);
        runId = Copies.trimmed(runId);
        agentId = Copies.trimmed(agentId);
        timestamp = timestamp == null ? Instant.now() : timestamp;

        // 清理动作、页面与附件路径字段
        action = Copies.trimmed(action);
        status = Copies.trimmed(status);
        url = Copies.trimmed(url);
        title = Copies.trimmed(title);
        summary = Copies.trimmed(summary);
        screenshotPath = Copies.trimmed(screenshotPath);
        downloadPath = Copies.trimmed(downloadPath);
        downloadName = Copies.trimmed(downloadName);
        downloadMime = Copies.trimmed(downloadMime);

        // 计数归零保底、集合做不可变拷贝，避免下游判空或出现负数
        downloadBytes = Math.max(0L, downloadBytes);
        blockedOrigins = Copies.list(blockedOrigins);
        consoleErrors = Math.max(0, consoleErrors);
        failedRequests = Math.max(0, failedRequests);
        gateKind = Copies.trimmed(gateKind);
        recordingPath = Copies.trimmed(recordingPath);
        tabId = Copies.trimmed(tabId);
        pageErrors = Math.max(0, pageErrors);
        outputPath = Copies.trimmed(outputPath);
    }

    /** 转换为规范化的浏览器运行态健康快照。 */
    public BrowserTool.BrowserRuntimeHealth runtimeHealth() {
        return new BrowserTool.BrowserRuntimeHealth(action, url, consoleErrors, pageErrors, failedRequests, layoutPass,
            inspected, OBSERVATION_FAILED.equals(summary), status, summary, timestamp);
    }
}
