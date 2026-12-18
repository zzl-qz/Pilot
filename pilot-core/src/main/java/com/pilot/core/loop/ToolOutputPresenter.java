package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.message.ToolNames;

/**
 * 超长工具输出的首次定型器：在溢出落盘或 {@code ToolCallJournal} 归档校验成功后，将超过预算阈值的
 * 命令、日志、文件与检索输出在首次写入对话历史前定型为严格低于 {@code ContextCompactor.TRUNCATE_TRIGGER_CHARS = 8,192}
 * 的可恢复首尾视图，避免后续轮次回头截断改写历史破坏 KV 前缀缓存。
 *
 * <p>统一将 {@code \r\n} / {@code \r} 规范化为 {@code \n}，确保 Windows / macOS / Linux 输出结构一致。
 */
final class ToolOutputPresenter {
    static final int COMPACT_TRIGGER_CHARS = 6_000;
    static final int MAX_PRESENTED_CHARS = 6_500;
    static final int COMMAND_LOGS_TRIGGER_CHARS = 8_192;
    static final int GENERAL_COMPACT_TRIGGER_CHARS = 8_000;
    static final int GENERAL_MAX_PRESENTED_CHARS = 7_800;
    static final int READ_FILE_COMPACT_TRIGGER_CHARS = 24_000;
    static final int READ_FILE_MAX_PRESENTED_CHARS = 23_500;
    private static final int HEAD_CHARS = 1_400;
    private static final int TAIL_CHARS = 1_400;
    private static final int GENERAL_HEAD_CHARS = 4_500;
    private static final int GENERAL_TAIL_CHARS = 2_200;
    private static final int READ_FILE_HEAD_CHARS = 15_000;
    private static final int READ_FILE_TAIL_CHARS = 7_500;
    private static final int LINE_SNAP_WINDOW = 260;
    private static final int ERROR_SUMMARY_CHARS = 2_200;
    private static final int MAX_HIGHLIGHT_LINE_CHARS = 600;
    private static final int MAX_HEADER_CHARS = 700;
    private static final Set<String> COMMAND_STYLE_TOOLS =
        Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS, ToolNames.RUN_E2E_SPEC, ToolNames.MANAGE_SERVICE);

    private ToolOutputPresenter() {
    }

    /** 判断指定工具输出是否超过首次定型阈值；分页回读与技能正文永远豁免。 */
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
     * 按工具类型执行首次首尾定型并保留钩子反馈、溢出路径句柄与存档引用（存档引用严格置尾）。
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
        boolean readFile = ToolNames.READ_FILE.equals(toolName);
        String base = COMMAND_STYLE_TOOLS.contains(toolName) || ToolNames.COMMAND_LOGS.equals(toolName)
            ? compactCommandOutput(safeRaw, "")
            : (readFile ? compactBoundedOutput(safeRaw, "", READ_FILE_COMPACT_TRIGGER_CHARS,
                READ_FILE_MAX_PRESENTED_CHARS, READ_FILE_HEAD_CHARS, READ_FILE_TAIL_CHARS)
                : compactGeneralOutput(safeRaw, ""));
        String preservedHook = !hookLine.isBlank() && !base.contains(hookLine.strip()) ? hookLine : "";
        String tailSuffix = preservedHook + spilloverLine + safeArchive;
        int maxPresented = COMMAND_STYLE_TOOLS.contains(toolName) ? MAX_PRESENTED_CHARS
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
        boolean failed = looksFailed(header, body);
        String highlights = extractHighlights(body, failed, ERROR_SUMMARY_CHARS);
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
            int keepHead = Math.min(head.length(), bodyBudget / 2);
            int keepTail = Math.max(0, bodyBudget - keepHead - 40);
            String trimmedTail = tail.length() > keepTail ? tail.substring(tail.length() - keepTail) : tail;
            result = result.substring(0, Math.min(result.length(), keepHead)) + "\n…（已收紧至定型上限）…\n" + trimmedTail;
            if (result.length() > bodyBudget) {
                result = result.substring(0, bodyBudget);
            }
        }
        return result + suffix;
    }

    static String normalizeLineEndings(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static boolean looksFailed(String header, String body) {
        String combined = header + "\n" + body.substring(0, Math.min(body.length(), 1_200));
        return combined.contains("ERROR:") || combined.contains("状态: FAILED") || combined.contains("退出码: 1")
            || combined.contains("BUILD FAILURE")
            || combined.contains("Failures: ") && !combined.contains("Failures: 0");
    }

    private static String extractHighlights(String body, boolean failed, int maxChars) {
        String[] lines = body.split("\n", -1);
        LinkedHashSet<String> picked = new LinkedHashSet<>();
        int used = 0;
        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty() || line.length() < 4 || !isHighlightLine(line, failed)) {
                continue;
            }
            String clipped =
                line.length() > MAX_HIGHLIGHT_LINE_CHARS ? line.substring(0, MAX_HIGHLIGHT_LINE_CHARS) + "…" : line;
            if (picked.contains(clipped)) {
                continue;
            }
            int add = clipped.length() + (picked.isEmpty() ? 0 : 1);
            if (used + add > maxChars) {
                break;
            }
            picked.add(clipped);
            used += add;
        }
        if (picked.isEmpty()) {
            return "";
        }
        List<String> list = new ArrayList<>(picked);
        return String.join("\n", list);
    }

    private static boolean isHighlightLine(String line, boolean failed) {
        String lower = line.toLowerCase(Locale.ROOT);
        if (line.contains("Tests run:") || line.contains("BUILD SUCCESS") || line.contains("BUILD FAILURE")
            || line.contains("[quality-gate]") || line.contains("<<< FAILURE") || line.contains("<<< ERROR")
            || lower.startsWith("fail ") || lower.startsWith("pass ") || lower.contains("tests passed")
            || lower.contains("tests failed")) {
            return true;
        }
        if (!failed) {
            return false;
        }
        return line.startsWith("[ERROR]") || lower.startsWith("error:") || lower.contains("exception")
            || lower.contains("assertionfailederror") || lower.contains("assertionerror")
            || lower.contains("compilation error") || lower.contains("violation") || lower.contains("expected:");
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
