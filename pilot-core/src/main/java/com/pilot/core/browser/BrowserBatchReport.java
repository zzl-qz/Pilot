package com.pilot.core.browser;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 浏览器批量执行的状态汇总、轨迹排版与敏感输入脱敏助手
 */
final class BrowserBatchReport {

    static final int MAX_OBSERVATION_TEXT_CHARS = 3200;
    private static final int MAX_DIAGNOSTIC_SECTION_CHARS = 2400;
    private static final Set<String> DIAGNOSTIC_OPS =
            Set.of("console", "network", "network_detail", "inspect_element", "text", "snapshot", "observe");
    private static final List<String> SENSITIVE_FIELD_KEYWORDS =
            List.of("password", "passwd", "pwd", "passcode", "secret", "token", "otp", "cvv", "pin", "密码", "口令", "验证码");
    private static final List<String> SENSITIVE_TARGET_KEYS =
            List.of("label", "selector", "targetText", "ref", "kind");

    private BrowserBatchReport() {
    }

    @Getter
    @Setter
    static class RunState {
        private final List<String> trace = new ArrayList<>();
        private final List<String> diagnostics = new ArrayList<>();
        private final List<String> secrets = new ArrayList<>();
        private final List<String> outputPaths = new ArrayList<>();
        private final Map<String, Object> lastMetadata = new LinkedHashMap<>();
        private String lastUrl = "";
        private String lastTitle = "";
        private String lastTabId = "";
        private String lastScreenshot = "";
        private String lastOutputPath = "";
        private String lastExecutedOp = "";
        private int peakConsoleErrors;
        private int peakPageErrors;
        private int peakFailedRequests;
        private int failedSteps;
    }

    static void recordStepSuccess(RunState state, int stepNo, String op, BrowserBackend.Reply reply) {
        state.setLastExecutedOp(op);
        mergeMetadata(state, reply);
        String maskedReply = maskSecrets(reply == null || reply.text() == null ? op : reply.text(), state.getSecrets());
        state.getTrace().add(stepNo + ". [OK] " + op + " -> " + firstLine(maskedReply, op));
        if (DIAGNOSTIC_OPS.contains(op) && !maskedReply.isBlank()) {
            state.getDiagnostics()
                    .add("### 第 " + stepNo + " 步 " + op + "\n" + clip(maskedReply, MAX_DIAGNOSTIC_SECTION_CHARS));
        }
    }

    static void mergeMetadata(RunState state, BrowserBackend.Reply reply) {
        if (reply == null) {
            return;
        }
        if (reply.screenshot() != null && !reply.screenshot().isBlank()) {
            state.setLastScreenshot(reply.screenshot());
        }
        Map<String, Object> meta = reply.metadata();
        if (meta == null || meta.isEmpty()) {
            return;
        }
        state.getLastMetadata().putAll(meta);
        String url = str(meta.get("url"));
        if (!url.isEmpty()) {
            state.setLastUrl(url);
        }
        String title = str(meta.get("title"));
        if (!title.isEmpty()) {
            state.setLastTitle(title);
        }
        String tabId = Copies.firstNonBlank(str(meta.get("tabId")), str(meta.get("activeTabId")));
        if (!tabId.isEmpty()) {
            state.setLastTabId(tabId);
        }
        recordOutputPath(state, str(meta.get("outputPath")));
        BrowserTool.BrowserRuntimeHealth health =
                BrowserTool.BrowserRuntimeHealth.fromMetadata("batch", state.getLastUrl(), meta, "ok", "", false);
        state.setPeakConsoleErrors(Math.max(state.getPeakConsoleErrors(), health.consoleErrors()));
        state.setPeakPageErrors(Math.max(state.getPeakPageErrors(), health.pageErrors()));
        state.setPeakFailedRequests(Math.max(state.getPeakFailedRequests(), health.failedRequests()));
    }

    static Map<String, Object> buildMergedMetadata(RunState state) {
        Map<String, Object> merged = new LinkedHashMap<>(state.getLastMetadata());
        if (!state.getLastUrl().isEmpty()) {
            merged.put("url", state.getLastUrl());
        }
        if (!state.getLastTitle().isEmpty()) {
            merged.put("title", state.getLastTitle());
        }
        if (!state.getLastTabId().isEmpty()) {
            merged.put("tabId", state.getLastTabId());
        }
        if (!state.getLastOutputPath().isEmpty()) {
            merged.put("outputPath", state.getLastOutputPath());
            merged.put("outputPaths", List.copyOf(state.getOutputPaths()));
        }
        merged.put("consoleErrors", state.getPeakConsoleErrors());
        merged.put("pageErrors", state.getPeakPageErrors());
        merged.put("failedRequests", state.getPeakFailedRequests());
        return Map.copyOf(merged);
    }

    static String buildFailFastText(RunState state, int stepNo, int total, String op, String reason,
            String observation) {
        StringBuilder out = new StringBuilder();
        out.append("ERROR: 批量操作第 ").append(stepNo).append('/').append(total).append(" 步 (").append(op)
                .append(") 失败：").append(reason).append('\n');
        out.append("已完成轨迹：\n").append(String.join("\n", state.getTrace()));
        if (!state.getOutputPaths().isEmpty()) {
            out.append("\n工作区截图: ").append(String.join(", ", state.getOutputPaths()));
        }
        if (!state.getDiagnostics().isEmpty()) {
            out.append("\n\n[已采集诊断]\n").append(String.join("\n\n", state.getDiagnostics()));
        }
        if (!observation.isBlank()) {
            out.append("\n\n[最新视口观测]\n").append(observation);
        }
        return out.toString();
    }

    static String buildSuccessText(RunState state, int totalSteps, String freshObservation) {
        StringBuilder out = new StringBuilder();
        out.append("已完成批量操作 ").append(state.getTrace().size()).append('/').append(totalSteps).append(" 步");
        if (!state.getLastUrl().isEmpty()) {
            out.append("（").append(state.getLastUrl()).append("）");
        }
        if (state.getPeakConsoleErrors() > 0 || state.getPeakPageErrors() > 0 || state.getPeakFailedRequests() > 0) {
            out.append(" [consoleErrors=").append(state.getPeakConsoleErrors()).append(", pageErrors=")
                    .append(state.getPeakPageErrors()).append(", failedRequests=")
                    .append(state.getPeakFailedRequests()).append(']');
        }
        out.append('\n').append(String.join("\n", state.getTrace()));
        if (!state.getOutputPaths().isEmpty()) {
            out.append("\n工作区截图: ").append(String.join(", ", state.getOutputPaths()));
        }
        if (!state.getDiagnostics().isEmpty()) {
            out.append("\n\n[步骤观测与诊断]\n").append(String.join("\n\n", state.getDiagnostics()));
        }
        if (!freshObservation.isBlank()) {
            out.append("\n\n[最新视口观测]\n").append(freshObservation);
        } else {
            String diagTail = formatDiagnosticsTail(state.getLastMetadata());
            if (!diagTail.isEmpty()) {
                out.append(diagTail);
            }
        }
        return out.toString();
    }

    static String formatDiagnosticsTail(Map<String, Object> meta) {
        if (meta == null || !(meta.get("diagnostics") instanceof Map<?, ?> diag)) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        appendDiagList(parts, "控制台错误", diag.get("consoleErrors"));
        appendDiagList(parts, "页面异常", diag.get("pageErrors"));
        appendDiagList(parts, "失败请求", diag.get("failedRequests"));
        appendDiagList(parts, "最近弹窗", diag.get("recentDialogs"));
        return parts.isEmpty() ? "" : "\n[诊断摘要]\n- " + String.join("\n- ", parts);
    }

    static void collectSensitiveValues(List<Map<String, Object>> steps, List<String> out) {
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> step : steps) {
            String op = str(step.get("op")).toLowerCase(Locale.ROOT);
            if (("fill".equals(op) || "type".equals(op)) && isSensitiveTarget(step)) {
                addSecret(step.get("text"), seen, out);
            } else if ("fill_form".equals(op) && step.get("fields") instanceof List<?> fields) {
                collectFormFieldSecrets(fields, seen, out);
            }
        }
    }

    static String maskSecrets(String text, List<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text == null ? "" : text;
        }
        String masked = text;
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty() && masked.contains(secret)) {
                masked = masked.replace(secret, "***");
            }
        }
        return masked;
    }

    static String firstLine(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String stripped = raw.strip();
        int nl = stripped.indexOf('\n');
        return nl >= 0 ? stripped.substring(0, nl).strip() : stripped;
    }

    static String clip(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "\n…（已截断）";
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static void appendDiagList(List<String> out, String label, Object raw) {
        if (raw instanceof List<?> list && !list.isEmpty()) {
            out.add(label + "(" + list.size() + "): "
                    + list.stream().limit(5).map(String::valueOf).collect(Collectors.joining(" | ")));
        }
    }

    private static void recordOutputPath(RunState state, String outputPath) {
        if (outputPath.isEmpty()) return;
        state.setLastOutputPath(outputPath);
        if (!state.getOutputPaths().contains(outputPath)) state.getOutputPaths().add(outputPath);
    }

    private static void collectFormFieldSecrets(List<?> fields, Set<String> seen, List<String> out) {
        for (Object item : fields) {
            if (item instanceof Map<?, ?> field && isSensitiveTarget(field)) {
                addSecret(field.get("value"), seen, out);
            }
        }
    }

    private static boolean isSensitiveTarget(Map<?, ?> target) {
        for (String key : SENSITIVE_TARGET_KEYS) {
            Object raw = target.get(key);
            if (raw == null) continue;
            if (containsSensitiveKeyword(String.valueOf(raw).toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean containsSensitiveKeyword(String lower) {
        for (String keyword : SENSITIVE_FIELD_KEYWORDS) {
            if (lower.contains(keyword)) return true;
        }
        return false;
    }

    private static void addSecret(Object rawValue, Set<String> seen, List<String> out) {
        if (!(rawValue instanceof String value) || value.length() < 3) {
            return;
        }
        if (seen.add(value)) {
            out.add(value);
        }
    }
}
