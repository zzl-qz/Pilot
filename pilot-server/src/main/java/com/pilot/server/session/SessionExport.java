package com.pilot.server.session;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.assembly.AssistantBlockReducer;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.message.Message;
import com.pilot.core.session.Session;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;

/**
 * 把一次会话整理成可以转发的 Markdown。复查的人不用打开 Pilot，也能看到失败、工具和按块排列的对话。
 */
public final class SessionExport {
    private static final int RESULT_CHARS = 500;

    private SessionExport() {
    }

    public static String fileName(String title, LocalDate date) {
        String raw = title == null ? "" : title;
        String safe = raw.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}\\s]+", "-").replaceAll("^-+|-+$", "");
        if (safe.length() > 40) {
            safe = safe.substring(0, 40).replaceAll("-+$", "");
        }
        if (safe.isBlank()) {
            safe = "对话";
        }
        LocalDate day = date == null ? LocalDate.now(ZoneOffset.UTC) : date;
        return "pilot-" + safe + "-" + day + ".md";
    }

    public static String markdown(Session session, List<Message> messages, List<EventEnvelope> events,
        Instant exportedAt) {
        List<EventEnvelope> safeEvents = events == null ? List.of() : events;
        StringBuilder out = new StringBuilder();
        appendHeader(out, session, exportedAt);
        SummaryParts summary = collectSummary(safeEvents);
        appendReviewSummary(out, summary);
        out.append("\n## 对话\n\n");
        int shown = hasSettledBlocks(safeEvents) ? appendBlockConversation(out, safeEvents)
            : appendLegacyConversation(out, messages);
        if (shown == 0) {
            out.append("这次会话还没有消息。\n\n");
        }
        appendToolsAndOutcomes(out, summary);
        return SecretScrubber.scrub(out.toString());
    }

    private record SummaryParts(List<String> failures, Map<String, Integer> continued, List<String> toolLines,
        List<String> outcomes) {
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
        if (summary.failures().isEmpty()) {
            out.append("这次记录里没有运行失败。\n");
        } else {
            out.append("失败：\n");
            for (String failure : summary.failures()) {
                out.append("- ").append(failure).append("\n");
            }
        }
        if (!summary.continued().isEmpty()) {
            out.append("\n自动处理：\n");
            summary.continued().forEach(
                (reason, count) -> out.append("- ").append(clip(reason)).append(" × ").append(count).append("\n"));
        }
    }

    private static boolean hasSettledBlocks(List<EventEnvelope> events) {
        return events.stream()
            .anyMatch(e -> e.payload() instanceof AssistantBlockEvent block && block.settled() && !block.isAborted());
    }

    private static int appendBlockConversation(StringBuilder out, List<EventEnvelope> events) {
        int shown = 0;
        Map<String, List<EventEnvelope>> pendingByRun = new LinkedHashMap<>();
        List<EventEnvelope> ordered =
            events.stream().sorted(Comparator.comparingLong(EventEnvelope::sequence)).toList();
        for (EventEnvelope event : ordered) {
            if (event.payload() instanceof RunStarted started) {
                shown += flushAssistantRuns(out, pendingByRun);
                if (started.input() != null && !started.input().isBlank()) {
                    shown++;
                    out.append("### 你\n\n").append(safeBody(started.input(), 4000)).append("\n\n");
                }
            } else if (event.payload() instanceof RunSteered steered) {
                shown += flushAssistantRuns(out, pendingByRun);
                if (steered.input() != null && !steered.input().isBlank()) {
                    shown++;
                    out.append("### 你\n\n").append(safeBody(steered.input(), 4000)).append("\n\n");
                }
            } else {
                String key = event.runId() == null ? "" : event.runId();
                pendingByRun.computeIfAbsent(key, ignored -> new ArrayList<>()).add(event);
            }
        }
        shown += flushAssistantRuns(out, pendingByRun);
        return shown;
    }

    private static int flushAssistantRuns(StringBuilder out, Map<String, List<EventEnvelope>> pendingByRun) {
        if (pendingByRun.isEmpty()) {
            return 0;
        }
        int shown = 0;
        for (Map.Entry<String, List<EventEnvelope>> entry : pendingByRun.entrySet()) {
            List<AssistantBlock> blocks = AssistantBlockReducer.reconstructFromEvents(entry.getKey(), entry.getValue());
            List<String> toolSummaries = new ArrayList<>();
            for (AssistantBlock block : blocks) {
                if (block.kind() == AssistantBlockKind.TOOL && block.toolCall() != null) {
                    String agentId = block.toolCall().agentId();
                    if (agentId != null && !agentId.isBlank()) {
                        continue;
                    }
                    String args = block.toolCall().args();
                    toolSummaries
                        .add(block.toolCall().name() + (args == null || args.isBlank() ? "" : " " + clip(args)));
                } else if (block.kind() == AssistantBlockKind.TEXT && block.text() != null && !block.text().isBlank()) {
                    shown += flushToolMarker(out, toolSummaries);
                    shown++;
                    out.append("### Pilot\n\n").append(safeBody(block.text(), 4000)).append("\n\n");
                }
            }
            shown += flushToolMarker(out, toolSummaries);
        }
        pendingByRun.clear();
        return shown;
    }

    private static int flushToolMarker(StringBuilder out, List<String> toolSummaries) {
        if (toolSummaries.isEmpty()) {
            return 0;
        }
        out.append("> 工具调用：").append(String.join("；", toolSummaries)).append("\n\n");
        toolSummaries.clear();
        return 1;
    }

    private static int appendLegacyConversation(StringBuilder out, List<Message> messages) {
        int shown = 0;
        for (Message message : messages == null ? List.<Message>of() : messages) {
            if ("system".equals(message.role()) || message.content().contains("[Runtime task context]")) {
                continue;
            }
            if ("user".equals(message.role())) {
                shown++;
                out.append("### 你\n\n").append(safeBody(message.content(), 4000)).append("\n\n");
            } else if ("assistant".equals(message.role()) && !message.content().isBlank()) {
                shown++;
                out.append("### Pilot\n\n").append(safeBody(message.content(), 4000)).append("\n\n");
            }
        }
        return shown;
    }

    private static void appendToolsAndOutcomes(StringBuilder out, SummaryParts summary) {
        out.append("## 工具\n\n");
        if (summary.toolLines().isEmpty()) {
            out.append("没有工具调用。\n\n");
        } else {
            for (String line : summary.toolLines()) {
                out.append(line).append("\n");
            }
            out.append("\n");
        }
        out.append("## 运行结果\n\n");
        if (summary.outcomes().isEmpty()) {
            out.append("没有单独的完成或结束记录。\n");
        } else {
            for (String outcome : summary.outcomes()) {
                out.append(outcome).append("\n");
            }
        }
    }

    static String redact(String text) {
        return SecretScrubber.scrub(text);
    }

    private static String safeBody(String text, int limit) {
        return closeFence(clipBlock(text, limit));
    }

    private static String closeFence(String text) {
        char fence = 0;
        int fenceLength = 0;
        for (String line : text.split("\\R", -1)) {
            String trimmed = line.stripLeading();
            if (fence == 0) {
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    char marker = trimmed.charAt(0);
                    int length = countLeading(trimmed, marker);
                    String info = trimmed.substring(length);
                    if (marker == '`' && info.indexOf('`') >= 0) {
                        continue;
                    }
                    fence = marker;
                    fenceLength = length;
                }
            } else {
                int closingLength = countLeading(trimmed, fence);
                if (closingLength >= fenceLength && trimmed.substring(closingLength).isBlank()) {
                    fence = 0;
                    fenceLength = 0;
                }
            }
        }
        return fence == 0 ? text : text + "\n" + String.valueOf(fence).repeat(fenceLength);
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
}
