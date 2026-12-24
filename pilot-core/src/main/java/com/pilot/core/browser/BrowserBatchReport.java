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

    static final int MAX_OBSERVATION_TEXT_CHARS = 3200; // 附加视口观测文本最大字符数
    private static final int MAX_DIAGNOSTIC_SECTION_CHARS = 2400; // 单步诊断输出最大保留字符数
    // 这些动作的正文包含诊断/快照内容，成功时要单独收进 diagnostics 区块
    private static final Set<String> DIAGNOSTIC_OPS =
            Set.of("console", "network", "network_detail", "inspect_element", "text", "snapshot", "observe");
    // 命中这些关键词的表单项视作密码/口令，输入值会从轨迹与观测里打码
    private static final List<String> SENSITIVE_FIELD_KEYWORDS =
            List.of("password", "passwd", "pwd", "passcode", "secret", "token", "otp", "cvv", "pin", "密码", "口令", "验证码");
    private static final List<String> SENSITIVE_TARGET_KEYS =
            List.of("label", "selector", "targetText", "ref", "kind"); // 用来判断字段是否敏感的定位键

    private BrowserBatchReport() {
    }

    // 单次批量执行累积下来的轨迹、截图、最新元数据与错误峰值
    @Getter
    @Setter
    static class RunState {
        private final List<String> trace = new ArrayList<>(); // 每一步的单行执行记录
        private final List<String> diagnostics = new ArrayList<>(); // 诊断/观测类步骤的完整摘录
        private final List<String> secrets = new ArrayList<>(); // 预提取的敏感输入值（输出前统一替换成 ***）
        private final List<String> outputPaths = new ArrayList<>(); // 本批次写入工作区的全部截图路径
        private final Map<String, Object> lastMetadata = new LinkedHashMap<>(); // 累积合并后的 sidecar 元数据
        private String lastUrl = ""; // 最近一次观测到的页面 URL
        private String lastTitle = ""; // 最近一次观测到的页面标题
        private String lastTabId = ""; // 最近一次活跃标签页 ID
        private String lastScreenshot = ""; // 最近一次临时截图文件路径
        private String lastOutputPath = ""; // 最近一次写入工作区的截图路径
        private String lastExecutedOp = ""; // 最后成功执行的动作名
        private int peakConsoleErrors; // 全程出现过的控制台错误峰值
        private int peakPageErrors; // 全程出现过的未捕获页面异常峰值
        private int peakFailedRequests; // 全程出现过的失败网络请求峰值
        private int failedSteps; // 失败步骤计数（stopOnError=false 时可能 >0）
    }

    // 记录单步成功结果：合并元数据、脱敏后写入单行轨迹，诊断类动作顺手收进详情区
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

    // 把单步返回的新截图、页面定位字段和错误计数合并进批次状态（错误数取全程峰值，防后续步骤冲掉）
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

        // 覆写最新元数据并提取非空的 url / title / tabId / outputPath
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

        // 刷新三类运行时错误峰值，避免中间一步报错被后面健康步骤清零
        BrowserTool.BrowserRuntimeHealth health =
                BrowserTool.BrowserRuntimeHealth.fromMetadata("batch", state.getLastUrl(), meta, "ok", "", false);
        state.setPeakConsoleErrors(Math.max(state.getPeakConsoleErrors(), health.consoleErrors()));
        state.setPeakPageErrors(Math.max(state.getPeakPageErrors(), health.pageErrors()));
        state.setPeakFailedRequests(Math.max(state.getPeakFailedRequests(), health.failedRequests()));
    }

    // 拼装批量执行结束时对外返回的汇总元数据（含峰值错误计数与全部截图路径）
    static Map<String, Object> buildMergedMetadata(RunState state) {
        // 先以最后一步元数据打底，再回填批次内保留下来的非空定位字段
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

        // 用全程峰值覆盖单步计数，让外层健康检查能看到批次内发生过的异常
        merged.put("consoleErrors", state.getPeakConsoleErrors());
        merged.put("pageErrors", state.getPeakPageErrors());
        merged.put("failedRequests", state.getPeakFailedRequests());
        return Map.copyOf(merged);
    }

    // 排版快速失败时的工具正文：依次展示失败原因、已完成轨迹、已落盘截图、已采集诊断和现场视口
    static String buildFailFastText(RunState state, int stepNo, int total, String op, String reason,
            String observation) {
        // 头部写清卡在第几步及脱敏后的失败原因，紧跟完整执行轨迹
        StringBuilder out = new StringBuilder();
        out.append("ERROR: 批量操作第 ").append(stepNo).append('/').append(total).append(" 步 (").append(op)
                .append(") 失败：").append(reason).append('\n');
        out.append("已完成轨迹：\n").append(String.join("\n", state.getTrace()));

        // 按需追加工作区截图、之前步骤采集到的诊断，以及失败当下补拍的视口观测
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

    // 排版批次跑完后的汇总正文：列出步数、最终 URL、错误峰值、步骤轨迹和观测/诊断附录
    static String buildSuccessText(RunState state, int totalSteps, String freshObservation) {
        // 摘要首行：完成进度 + 最终地址 + 若有错误峰值顺手标红提示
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

        // 中段：逐行轨迹、已保存的工作区截图以及步骤中显式请求的诊断块
        out.append('\n').append(String.join("\n", state.getTrace()));
        if (!state.getOutputPaths().isEmpty()) {
            out.append("\n工作区截图: ").append(String.join(", ", state.getOutputPaths()));
        }
        if (!state.getDiagnostics().isEmpty()) {
            out.append("\n\n[步骤观测与诊断]\n").append(String.join("\n\n", state.getDiagnostics()));
        }

        // 尾段：有最新视口观测就附观测，否则补一份精简诊断摘要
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

    // 把元数据里的控制台/页面/网络/弹窗异常压成最多几行的尾部摘要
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

    // 预扫描批次内所有 fill / type / fill_form 步骤，把疑似密码/口令/验证码的明文收进脱敏表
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

    // 将文本中出现过的全部敏感输入明文替换为 ***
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

    // 每步只在记录里占一行，没回文字时用默认说明
    static String firstLine(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String stripped = raw.strip();
        int nl = stripped.indexOf('\n');
        return nl >= 0 ? stripped.substring(0, nl).strip() : stripped;
    }

    // 超长文本按上限截断并补“已截断”提示，防诊断/观测撑爆上下文
    static String clip(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "\n…（已截断）";
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    // 每类异常最多拼前 5 条展示，避免刷屏
    private static void appendDiagList(List<String> out, String label, Object raw) {
        if (raw instanceof List<?> list && !list.isEmpty()) {
            out.add(label + "(" + list.size() + "): "
                    + list.stream().limit(5).map(String::valueOf).collect(Collectors.joining(" | ")));
        }
    }

    // 记录工作区截图输出路径并去重
    private static void recordOutputPath(RunState state, String outputPath) {
        if (outputPath.isEmpty()) return;
        state.setLastOutputPath(outputPath);
        if (!state.getOutputPaths().contains(outputPath)) state.getOutputPaths().add(outputPath);
    }

    // 遍历 fill_form 的 fields 列表，收集敏感字段值
    private static void collectFormFieldSecrets(List<?> fields, Set<String> seen, List<String> out) {
        for (Object item : fields) {
            if (item instanceof Map<?, ?> field && isSensitiveTarget(field)) {
                addSecret(field.get("value"), seen, out);
            }
        }
    }

    // 检查目标元素的 label / selector / kind 等属性是否命中敏感关键词
    private static boolean isSensitiveTarget(Map<?, ?> target) {
        for (String key : SENSITIVE_TARGET_KEYS) {
            Object raw = target.get(key);
            if (raw == null) continue;
            if (containsSensitiveKeyword(String.valueOf(raw).toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    // 判断小写文本是否包含任一敏感字段关键词
    private static boolean containsSensitiveKeyword(String lower) {
        for (String keyword : SENSITIVE_FIELD_KEYWORDS) {
            if (lower.contains(keyword)) return true;
        }
        return false;
    }

    // 长度不足 3 的极短值不加入脱敏表，避免把普通单字/数字误打码成 ***
    private static void addSecret(Object rawValue, Set<String> seen, List<String> out) {
        if (!(rawValue instanceof String value) || value.length() < 3) {
            return;
        }
        if (seen.add(value)) {
            out.add(value);
        }
    }
}
