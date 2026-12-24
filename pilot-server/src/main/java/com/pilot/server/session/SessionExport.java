package com.pilot.server.session;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.assembly.AssistantBlockReducer;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 会话导出工具：把一次会话整理成可转发的脱敏 Markdown，便于脱离 Pilot 复查失败、工具调用与按块排列的对话。
 */
public final class SessionExport {

    private static final int RESULT_CHARS = 500; // 工具摘要与结果单行截断长度
    private static final int MAX_BODY_CHARS = 4000; // 对话正文单块截断长度
    private static final int MAX_FILENAME_STEM_CHARS = 40; // 导出文件名标题段最大长度
    private static final Pattern UNSAFE_FILE_CHARS = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}\\s]+"); // 文件名非法字符
    private static final Pattern EDGE_DASHES = Pattern.compile("^-+|-+$"); // 首尾连字符
    private static final Pattern TRAILING_DASHES = Pattern.compile("-+$"); // 尾部连字符
    private static final Pattern LINE_BREAK = Pattern.compile("\\R"); // 跨平台换行切分

    private SessionExport() {
    }

    public static String fileName(String title, LocalDate date) {
        String raw = title == null ? "" : title;
        String safe = EDGE_DASHES.matcher(UNSAFE_FILE_CHARS.matcher(raw).replaceAll("-")).replaceAll("");
        if (safe.length() > MAX_FILENAME_STEM_CHARS) {
            safe = TRAILING_DASHES.matcher(safe.substring(0, MAX_FILENAME_STEM_CHARS)).replaceAll("");
        }
        if (safe.isBlank()) {
            safe = "对话";
        }
        LocalDate day = date == null ? LocalDate.now(ZoneOffset.UTC) : date;
        return "pilot-" + safe + "-" + day + ".md";
    }

    public static String markdown(Session session, List<EventEnvelope> events, Instant exportedAt) {
        Checks.isNotNull(session, "session 不能为空");
        List<EventEnvelope> safeEvents = events == null ? List.of() : events;
        StringBuilder out = new StringBuilder();
        appendHeader(out, session, exportedAt);
        SummaryParts summary = collectSummary(safeEvents);
        appendReviewSummary(out, summary);
        out.append("\n## 对话\n\n");
        int shown = appendBlockConversation(out, safeEvents);
        if (shown == 0) {
            out.append("这次会话还没有消息。\n\n");
        }
        appendToolsAndOutcomes(out, summary);
        return SecretScrubber.scrub(out.toString());
    }

    static String redact(String text) {
        return SecretScrubber.scrub(text);
    }

    private static void appendHeader(StringBuilder out, Session session, Instant exportedAt) {
        String title = session.title() == null || session.title().isBlank() ? "未命名对话" : session.title();
        out.append("# ").append(title).append("\n\n");
        out.append("- 会话 ID：`").append(session.id()).append("`\n");
        out.append("- 状态：").append(session.status()).append("\n");
        if (session.workspace() != null && !session.workspace().isBlank()) {
            out.append("- 工作区：`").append(session.workspace()).append("`\n");
        }
        if (exportedAt != null) {
            out.append("- 导出时间：").append(exportedAt).append("\n");
        }
    }

    private static SummaryParts collectSummary(List<EventEnvelope> events) {
        List<String> failures = new ArrayList<>();
        Map<String, Integer> continued = new LinkedHashMap<>();
        Map<String, ToolStarted> tools = new LinkedHashMap<>();
        List<String> toolLines = new ArrayList<>();
        List<String> outcomes = new ArrayList<>();
        for (EventEnvelope event : events) {
            if (event.payload() instanceof RunFailed failed) {
                failures.add(clip(failed.code() + "：" + failed.message()));
            } else if (event.payload() instanceof RunContinued again) {
                continued.merge(again.reason(), 1, Integer::sum);
            } else if (event.payload() instanceof ToolStarted started) {
                tools.put(started.callId(), started);
            } else if (event.payload() instanceof ToolCompleted completed) {
                ToolStarted started = tools.get(completed.callId());
                String name = started == null ? completed.callId() : started.name();
                String summary = started == null ? "" : started.summary();
                toolLines.add("- " + name + (summary == null || summary.isBlank() ? "" : "：" + clip(summary)) + "（"
                    + completed.latencyMs() + " ms）\n  结果：" + clip(completed.resultSummary()));
            } else if (event.payload() instanceof RunCompleted completed) {
                outcomes.add("- 完成：" + clip(completed.summary()));
            } else if (event.payload() instanceof RunEnded ended) {
                outcomes.add("- 结束 " + ended.outcome() + "：" + clip(ended.summary()));
            }
        }
        return new SummaryParts(failures, continued, toolLines, outcomes);
    }

    private static void appendReviewSummary(StringBuilder out, SummaryParts summary) {
        out.append("\n## 复查摘要\n\n");
        if (summary.getFailures().isEmpty()) {
            out.append("这次记录里没有运行失败。\n");
        } else {
            out.append("失败：\n");
            for (String failure : summary.getFailures()) {
                out.append("- ").append(failure).append("\n");
            }
        }
        if (!summary.getContinued().isEmpty()) {
            out.append("\n自动处理：\n");
            summary.getContinued().forEach(
                (reason, count) -> out.append("- ").append(clip(reason)).append(" × ").append(count).append("\n"));
        }
    }

    private static int appendBlockConversation(StringBuilder out, List<EventEnvelope> events) {
        int shown = 0;
        Map<String, List<EventEnvelope>> pendingByRun = new LinkedHashMap<>();
        List<EventEnvelope> ordered =
            events.stream().sorted(Comparator.comparingLong(EventEnvelope::sequence)).toList();
        for (EventEnvelope event : ordered) {
            if (event.payload() instanceof RunStarted started) {
                shown += flushAssistantRuns(out, pendingByRun);
                shown += appendUserInput(out, started.input());
            } else if (event.payload() instanceof RunSteered steered) {
                shown += flushAssistantRuns(out, pendingByRun);
                shown += appendUserInput(out, steered.input());
            } else {
                String key = event.runId() == null ? "" : event.runId();
                pendingByRun.computeIfAbsent(key, ignored -> new ArrayList<>()).add(event);
            }
        }
        shown += flushAssistantRuns(out, pendingByRun);
        return shown;
    }

    private static int appendUserInput(StringBuilder out, String input) {
        if (input == null || input.isBlank()) return 0;
        out.append("### 你\n\n").append(safeBody(input, MAX_BODY_CHARS)).append("\n\n");
        return 1;
    }

    private static int flushAssistantRuns(StringBuilder out, Map<String, List<EventEnvelope>> pendingByRun) {
        if (pendingByRun.isEmpty()) return 0;
        int shown = 0;
        for (Map.Entry<String, List<EventEnvelope>> entry : pendingByRun.entrySet()) {
            shown += appendRunBlocks(out, entry.getKey(), entry.getValue());
        }
        pendingByRun.clear();
        return shown;
    }

    private static int appendRunBlocks(StringBuilder out, String runId, List<EventEnvelope> runEvents) {
        List<AssistantBlock> blocks = AssistantBlockReducer.reconstructFromEvents(runId, runEvents);
        List<String> toolSummaries = new ArrayList<>();
        int shown = 0;
        for (AssistantBlock block : blocks) {
            if (block.kind() == AssistantBlockKind.TOOL && block.toolCall() != null) {
                recordToolSummary(block, toolSummaries);
            } else if (block.kind() == AssistantBlockKind.TEXT && block.text() != null && !block.text().isBlank()) {
                shown += flushToolMarker(out, toolSummaries);
                shown++;
                out.append("### Pilot\n\n").append(safeBody(block.text(), MAX_BODY_CHARS)).append("\n\n");
            }
        }
        return shown + flushToolMarker(out, toolSummaries);
    }

    private static void recordToolSummary(AssistantBlock block, List<String> toolSummaries) {
        String agentId = block.toolCall().agentId();
        if (agentId != null && !agentId.isBlank()) return;
        String args = block.toolCall().args();
        toolSummaries.add(block.toolCall().name() + (args == null || args.isBlank() ? "" : " " + clip(args)));
    }

    private static int flushToolMarker(StringBuilder out, List<String> toolSummaries) {
        if (toolSummaries.isEmpty()) {
            return 0;
        }
        out.append("> 工具调用：").append(String.join("；", toolSummaries)).append("\n\n");
        toolSummaries.clear();
        return 1;
    }

    private static void appendToolsAndOutcomes(StringBuilder out, SummaryParts summary) {
        out.append("## 工具\n\n");
        if (summary.getToolLines().isEmpty()) {
            out.append("没有工具调用。\n\n");
        } else {
            for (String line : summary.getToolLines()) {
                out.append(line).append("\n");
            }
            out.append("\n");
        }
        out.append("## 运行结果\n\n");
        if (summary.getOutcomes().isEmpty()) {
            out.append("没有单独的完成或结束记录。\n");
        } else {
            for (String outcome : summary.getOutcomes()) {
                out.append(outcome).append("\n");
            }
        }
    }

    private static String safeBody(String text, int limit) {
        return closeFence(clipBlock(text, limit));
    }

    private static String closeFence(String text) {
        char fence = 0;
        int fenceLength = 0;
        for (String line : LINE_BREAK.split(text, -1)) {
            String trimmed = line.stripLeading();
            if (fence != 0 && isClosingFence(trimmed, fence, fenceLength)) {
                fence = 0;
                fenceLength = 0;
                continue;
            }
            int opening = fence == 0 ? openingFenceLength(trimmed) : 0;
            if (opening == 0) continue;
            fence = trimmed.charAt(0);
            fenceLength = opening;
        }
        return fence == 0 ? text : text + "\n" + String.valueOf(fence).repeat(fenceLength);
    }

    private static int openingFenceLength(String trimmed) {
        if (!trimmed.startsWith("```") && !trimmed.startsWith("~~~")) return 0;
        char marker = trimmed.charAt(0);
        int length = countLeading(trimmed, marker);
        String info = trimmed.substring(length);
        if (marker == '`' && info.indexOf('`') >= 0) return 0;
        return length;
    }

    private static boolean isClosingFence(String trimmed, char fence, int fenceLength) {
        int closingLength = countLeading(trimmed, fence);
        return closingLength >= fenceLength && trimmed.substring(closingLength).isBlank();
    }

    private static int countLeading(String text, char target) {
        int count = 0;
        while (count < text.length() && text.charAt(count) == target) {
            count++;
        }
        return count;
    }

    private static String clip(String text) {
        return Texts.oneLine(text, RESULT_CHARS);
    }

    private static String clipBlock(String text, int limit) {
        String value = text == null ? "" : text.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (value.length() <= limit) {
            return value;
        }
        return value.substring(0, limit) + "…";
    }

    @Getter
    private static class SummaryParts {

        private final List<String> failures; // 运行失败摘要列表
        private final Map<String, Integer> continued; // 自动续跑原因及次数
        private final List<String> toolLines; // 工具调用耗时与结果列表
        private final List<String> outcomes; // 运行完成与结束摘要列表

        private SummaryParts(List<String> failures, Map<String, Integer> continued, List<String> toolLines,
            List<String> outcomes) {
            this.failures = failures;
            this.continued = continued;
            this.toolLines = toolLines;
            this.outcomes = outcomes;
        }
    }
}
