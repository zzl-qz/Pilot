package com.pilot.core.loop;

import java.util.Set;

import com.pilot.core.message.ToolNames;

/**
 * 超长工具输出的首次定型器：在归档或溢出落盘成功后将超预算输出定型为可恢复首尾视图并规范化换行符，
 * 避免后续轮次回头截断历史破坏前缀缓存；高信号诊断行筛选委托给 {@link ToolOutputHighlights}
 */
final class ToolOutputPresenter {

    static final int COMPACT_TRIGGER_CHARS = 16_000; // 命令输出触发首次定型的字符阈值
    static final int MAX_PRESENTED_CHARS = 16_500; // 命令输出首次定型后的最大呈现字符数
    static final int COMMAND_LOGS_TRIGGER_CHARS = 16_000; // 命令日志触发首次定型的字符阈值
    static final int GENERAL_COMPACT_TRIGGER_CHARS = 8_000; // 通用检索工具触发首次定型的字符阈值
    static final int GENERAL_MAX_PRESENTED_CHARS = 7_800; // 通用检索工具首次定型上限（低于 8192 二次截断阈值）
    static final int READ_FILE_COMPACT_TRIGGER_CHARS = 24_000; // 文件读取触发首次定型的字符阈值
    static final int READ_FILE_MAX_PRESENTED_CHARS = 23_500; // 文件读取首次定型后的最大呈现字符数

    private static final int HEAD_CHARS = 4_000; // 命令输出头部保留预算
    private static final int TAIL_CHARS = 6_000; // 命令输出尾部保留预算
    private static final int GENERAL_HEAD_CHARS = 4_500; // 通用输出头部保留预算
    private static final int GENERAL_TAIL_CHARS = 2_200; // 通用输出尾部保留预算
    private static final int READ_FILE_HEAD_CHARS = 15_000; // 文件读取头部保留预算
    private static final int READ_FILE_TAIL_CHARS = 7_500; // 文件读取尾部保留预算
    private static final int LINE_SNAP_WINDOW = 260; // 首尾截断对齐整行边界的回溯窗口
    private static final int ERROR_SUMMARY_CHARS = 5_500; // 命令输出关键错误摘要区预算
    private static final int MAX_HEADER_CHARS = 1_000; // 命令元信息头最大保留字符数
    private static final Set<String> COMMAND_STYLE_TOOLS =
        Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS, ToolNames.RUN_E2E_SPEC, ToolNames.MANAGE_SERVICE);

    private ToolOutputPresenter() {
    }

    /**
     * 判断输出是否已完成首次首尾定型，避免高水位压缩阶段二次原地改写破坏热前缀缓存
     */
    static boolean isAlreadyCompacted(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        return content.contains("输出（已按首尾+摘要定型，共 ") || content.contains("…（输出已按首尾定型，共 ")
            || content.contains("…（已收紧至定型上限）…");
    }

    /**
     * 判断工具输出是否超过首次定型阈值；分页回读与技能正文永久豁免
     */
    static boolean shouldCompact(String toolName, String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        return raw.length() > compactTriggerFor(toolName);
    }

    static int compactTriggerFor(String toolName) {
        if (ToolNames.READ_TOOL_OUTPUT.equals(toolName) || ToolNames.USE_SKILL.equals(toolName)) {
            return Integer.MAX_VALUE;
        }
        if (ToolNames.READ_FILE.equals(toolName)) {
            return READ_FILE_COMPACT_TRIGGER_CHARS;
        }
        if (COMMAND_STYLE_TOOLS.contains(toolName)) {
            return COMPACT_TRIGGER_CHARS;
        }
        if (ToolNames.COMMAND_LOGS.equals(toolName)) {
            return COMMAND_LOGS_TRIGGER_CHARS;
        }
        return GENERAL_COMPACT_TRIGGER_CHARS;
    }

    /**
     * 按工具类型执行首次首尾定型并保留后置钩子反馈、溢出句柄与归档引用（归档引用严格置尾）
     */
    static String present(String toolName, String raw, String postHookSection, String spilloverHandle,
        String archiveRef) {
        String safeRaw = raw == null ? "" : raw;
        String safeArchive = archiveRef == null ? "" : archiveRef;
        if (!shouldCompact(toolName, safeRaw)) {
            return safeRaw + safeArchive;
        }

        String spilloverLine =
            spilloverHandle == null || spilloverHandle.isBlank() ? "" : "\n" + spilloverHandle.strip();
        String hookLine = postHookSection == null || postHookSection.isBlank() ? "" : postHookSection;
        boolean commandStyle = COMMAND_STYLE_TOOLS.contains(toolName) || ToolNames.COMMAND_LOGS.equals(toolName);
        boolean readFile = ToolNames.READ_FILE.equals(toolName);

        String base = commandStyle ? compactCommandOutput(safeRaw, "")
            : (readFile ? compactBoundedOutput(safeRaw, "", READ_FILE_COMPACT_TRIGGER_CHARS,
                READ_FILE_MAX_PRESENTED_CHARS, READ_FILE_HEAD_CHARS, READ_FILE_TAIL_CHARS)
                : compactGeneralOutput(safeRaw, ""));
        String preservedHook = !hookLine.isBlank() && !base.contains(hookLine.strip()) ? hookLine : "";
        String tailSuffix = preservedHook + spilloverLine + safeArchive;
        int maxPresented = commandStyle ? MAX_PRESENTED_CHARS
            : (readFile ? READ_FILE_MAX_PRESENTED_CHARS : GENERAL_MAX_PRESENTED_CHARS);
        if (base.length() + tailSuffix.length() > maxPresented) {
            int bodyBudget = Math.max(200, maxPresented - tailSuffix.length());
            base = tightenToBudget(base, bodyBudget);
        }
        return base + tailSuffix;
    }

    static String compactGeneralOutput(String raw, String suffix) {
        return compactBoundedOutput(raw, suffix, GENERAL_COMPACT_TRIGGER_CHARS, GENERAL_MAX_PRESENTED_CHARS,
            GENERAL_HEAD_CHARS, GENERAL_TAIL_CHARS);
    }

    static String compactCommandOutput(String raw, String archiveRef) {
        if (raw == null || raw.length() <= COMPACT_TRIGGER_CHARS) {
            return raw == null ? "" : raw + archiveRef;
        }
        String normalized = normalizeLineEndings(raw);
        String header = "";
        String body = normalized;
        int outputMarker = normalized.indexOf("\n输出:\n");
        if (outputMarker >= 0) {
            header = clip(normalized.substring(0, outputMarker).stripTrailing(), MAX_HEADER_CHARS);
            body = normalized.substring(outputMarker + "\n输出:\n".length());
        }

        boolean failed = ToolOutputHighlights.looksFailed(header, body);
        String highlights = ToolOutputHighlights.extract(body, failed, ERROR_SUMMARY_CHARS);
        int omitted = Math.max(0, body.length() - HEAD_CHARS - TAIL_CHARS);
        String head = body.length() <= HEAD_CHARS ? body : body.substring(0, HEAD_CHARS).stripTrailing();
        String tail = body.length() <= HEAD_CHARS ? ""
            : body.substring(Math.max(HEAD_CHARS, body.length() - TAIL_CHARS)).stripLeading();

        StringBuilder out = new StringBuilder();
        if (!header.isEmpty()) {
            out.append(header).append("\n输出（已按首尾+摘要定型，共 ").append(body.length()).append(" 字符）:\n");
        }
        if (!highlights.isEmpty()) {
            out.append("[关键摘要/错误行]\n").append(highlights).append("\n\n");
        }
        out.append("[输出开头]\n").append(head);
        if (omitted > 0) {
            out.append("\n\n…（中间已省略约 ").append(omitted).append(" 字符，完整原文见下方存档引用）…\n\n");
        } else if (!tail.isEmpty()) {
            out.append('\n');
        }
        if (!tail.isEmpty()) {
            out.append("[输出结尾]\n").append(tail);
        }

        String suffix = archiveRef == null ? "" : archiveRef;
        int bodyBudget = Math.max(200, MAX_PRESENTED_CHARS - suffix.length());
        String result = out.toString();
        if (result.length() > bodyBudget) {
            result = tightenCommandSections(header, highlights, body.length(), head, tail, bodyBudget);
        }
        return result + suffix;
    }

    static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    static String extractHighlights(String body, boolean failed, int maxChars) {
        return ToolOutputHighlights.extract(body, failed, maxChars);
    }

    static String firstDiagnosticLine(String body) {
        return ToolOutputHighlights.firstDiagnosticLine(body);
    }

    private static String compactBoundedOutput(String raw, String suffix, int triggerChars, int maxPresentedChars,
        int headChars, int tailChars) {
        if (raw == null || raw.length() <= triggerChars) {
            return raw == null ? "" : raw + (suffix == null ? "" : suffix);
        }
        String normalized = normalizeLineEndings(raw);
        int headEnd = snapHeadToLineBoundary(normalized, Math.min(normalized.length(), headChars));
        int tailStart = snapTailToLineBoundary(normalized, Math.max(headEnd, normalized.length() - tailChars));
        String head = normalized.substring(0, headEnd).stripTrailing();
        String tail = tailStart >= normalized.length() ? "" : normalized.substring(tailStart).stripLeading();
        int omittedChars = Math.max(0, tailStart - headEnd);
        int totalLines = countLines(normalized, 0, normalized.length());
        int omittedLines = tailStart > headEnd ? countNewlines(normalized, headEnd, tailStart) : 0;

        StringBuilder out = new StringBuilder(maxPresentedChars);
        out.append(head);
        if (omittedChars > 0) {
            out.append("\n\n…（输出已按首尾定型，共 ").append(normalized.length()).append(" 字符 / ").append(totalLines)
                .append(" 行；中间已省略约 ").append(omittedChars).append(" 字符");
            if (omittedLines > 0) {
                out.append(" / ").append(omittedLines).append(" 行");
            }
            out.append("，完整原文见下方溢出路径或存档引用）…\n\n");
        } else if (!tail.isEmpty()) {
            out.append('\n');
        }
        if (!tail.isEmpty()) {
            out.append(tail);
        }

        String safeSuffix = suffix == null ? "" : suffix;
        int bodyBudget = Math.max(200, maxPresentedChars - safeSuffix.length());
        String result = out.toString();
        if (result.length() > bodyBudget) {
            result = tightenToBudget(result, bodyBudget);
        }
        return result + safeSuffix;
    }

    /**
     * 收紧命令视图时优先保住关键错误摘要与输出结尾，避免长异常签名被拦腰截断
     */
    private static String tightenCommandSections(String header, String highlights, int bodyLength, String head,
        String tail, int bodyBudget) {
        StringBuilder prefix = new StringBuilder();
        if (!header.isEmpty()) {
            prefix.append(header).append("\n输出（已按首尾+摘要定型，共 ").append(bodyLength).append(" 字符）:\n");
        }
        if (!highlights.isEmpty()) {
            prefix.append("[关键摘要/错误行]\n").append(highlights).append("\n\n");
        }
        String marker = "\n…（已收紧至定型上限）…\n";
        int maxPrefix = Math.max(120, bodyBudget - marker.length() - 320);
        String keptPrefix =
            prefix.length() > maxPrefix ? prefix.substring(0, maxPrefix).stripTrailing() : prefix.toString();
        int remaining = Math.max(0, bodyBudget - keptPrefix.length() - marker.length());
        int keepTail = Math.min(tail.length(), Math.max(remaining * 2 / 3, Math.min(remaining, 600)));
        int keepHead = Math.min(head.length(), Math.max(0, remaining - keepTail));

        StringBuilder out = new StringBuilder(bodyBudget);
        out.append(keptPrefix);
        if (keepHead > 0) {
            out.append(head, 0, keepHead).append(marker);
        } else if (!keptPrefix.isEmpty()) {
            out.append(marker);
        }
        if (keepTail > 0) {
            out.append(tail, tail.length() - keepTail, tail.length());
        }
        String tightened = out.toString();
        return tightened.length() <= bodyBudget ? tightened : tightened.substring(0, bodyBudget);
    }

    private static int snapHeadToLineBoundary(String text, int target) {
        if (target >= text.length()) {
            return text.length();
        }
        int lastNewline = text.lastIndexOf('\n', target);
        return lastNewline > 0 && target - lastNewline <= LINE_SNAP_WINDOW ? lastNewline : target;
    }

    private static int snapTailToLineBoundary(String text, int target) {
        if (target <= 0) {
            return 0;
        }
        int nextNewline = text.indexOf('\n', target);
        return nextNewline >= 0 && nextNewline - target <= LINE_SNAP_WINDOW && nextNewline + 1 < text.length()
            ? nextNewline + 1 : target;
    }

    private static int countLines(String text, int from, int to) {
        if (to <= from) {
            return 0;
        }
        return countNewlines(text, from, to) + 1;
    }

    private static int countNewlines(String text, int from, int to) {
        int count = 0;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private static String tightenToBudget(String text, int budget) {
        if (text.length() <= budget) {
            return text;
        }
        String marker = "\n…（已收紧至定型上限）…\n";
        if (budget <= marker.length() + 40) {
            return text.substring(0, Math.max(0, budget));
        }
        int available = budget - marker.length();
        int keepHead = Math.max(20, (available * 2) / 3);
        int keepTail = Math.max(20, available - keepHead);
        String head = text.substring(0, Math.min(text.length(), keepHead)).stripTrailing();
        String tail = text.substring(Math.max(head.length(), text.length() - keepTail)).stripLeading();
        String tightened = head + marker + tail;
        return tightened.length() <= budget ? tightened : tightened.substring(0, budget);
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
