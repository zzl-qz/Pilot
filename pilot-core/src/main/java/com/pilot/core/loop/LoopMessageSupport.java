package com.pilot.core.loop;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.pilot.core.ledger.LedgerEntry;
import com.pilot.core.ledger.RunLedger;
import com.pilot.core.ledger.ToolOutcome;
import com.pilot.core.lint.SourceFiles;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.TextChange;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.ToolSupport;

import lombok.extern.slf4j.Slf4j;

/**
 * 循环消息、账本与提醒辅助：统一刷出工具图片、记录账本工具事实、读取质量检查代码快照、
 * 渲染重复/卡住提醒与计算工具调用签名
 */
@Slf4j
final class LoopMessageSupport {

    private LoopMessageSupport() {
    }

    record PendingToolImages(ToolCall call, List<Attachment> images) {
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * tool 消息只能携带文本，图片必须排在整批 tool 结果之后，避免拆开 assistant(tool_calls) 与其工具结果
     */
    static void flushToolImages(List<PendingToolImages> pendingToolImages, List<Message> messages) {
        if (pendingToolImages.isEmpty()) {
            return;
        }
        List<Attachment> images = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        for (PendingToolImages pending : pendingToolImages) {
            images.addAll(pending.images());
            sources.add(pending.call().name() + "(" + pending.call().callId() + ")："
                + pending.images().stream().map(Attachment::name).collect(Collectors.joining(", ")));
        }
        pendingToolImages.clear();
        messages.add(Message.toolImages("以下图片由工具产出，对应上面的调用结果——" + String.join("；", sources), images));
    }

    static void recordLedgerToolFact(RunLedger runLedger, ToolCall call, ToolExecutor.Outcome outcome) {
        if (call == null || outcome == null || ToolResults.isSkipped(outcome.result())) {
            return;
        }
        String callId = call.callId() == null || call.callId().isBlank() ? "call" : call.callId();
        String toolName = call.name() == null || call.name().isBlank() ? "tool" : call.name();
        ToolOutcome fact;
        if (ToolResults.isError(outcome.result())) {
            String snippet = outcome.result() == null ? "Tool failed" : outcome.result().strip();
            String concise = snippet.length() > 240 ? snippet.substring(0, 240) + "…" : snippet;
            fact = new ToolOutcome.FailureOutcome("TOOL_ERROR", concise.isEmpty() ? "Tool failed" : concise, true);
        } else if (!outcome.changedPaths().isEmpty()) {
            fact = new ToolOutcome.EditOutcome(callId, outcome.changedPaths(), List.of());
        } else if (!outcome.checks().isEmpty()) {
            String summary = outcome.checks().getLast();
            int exitCode = VerificationCheck.isFailing(summary) ? 1 : 0;
            fact = new ToolOutcome.CommandOutcome(toolName, ".", exitCode, false, summary, outcome.changedPaths());
        } else {
            return;
        }
        runLedger.appendEntry(new LedgerEntry.ToolFactEntry(callId, toolName, fact, Instant.now()));
    }

    /** 收尾前读取本轮保留的源码变更快照；单个文件不可读时跳过，不中断收尾流程 */
    static Map<String, TextChange> qualityChanges(Set<String> changedFiles, Function<String, String> originalFileText,
        Function<String, String> currentFileText) {
        if (changedFiles.isEmpty() || originalFileText == null) return Map.of();
        Map<String, TextChange> changes = new LinkedHashMap<>();
        for (String path : changedFiles) {
            if (!SourceFiles.isProductionSource(path)) continue;
            TextChange change = readQualityChange(path, originalFileText, currentFileText);
            if (change != null) changes.put(path, change);
        }
        return Map.copyOf(changes);
    }

    private static TextChange readQualityChange(String path, Function<String, String> originalFileText,
        Function<String, String> currentFileText) {
        try {
            String before = originalFileText.apply(path);
            String after = currentFileText == null ? null : currentFileText.apply(path);
            return after == null ? null : new TextChange(before, after);
        } catch (RuntimeException readError) {
            log.debug("跳过不可读源码快照 path={}: {}", path, readError.getMessage());
            return null;
        }
    }

    static boolean isRuntimeContext(Message message) {
        return ("user".equals(message.role()) || "system".equals(message.role()))
            && message.content().contains("[Runtime task context]");
    }

    static void removeMessageByIdentity(List<Message> messages, Message target) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) == target) {
                messages.remove(i);
                return;
            }
        }
    }

    /** 重复调用提醒（模板位于 prompts/loop/repeat-reminder.md） */
    static String repeatReminder(List<ToolCall> calls, int count) {
        String tools = calls.stream().map(ToolCall::name).distinct().collect(Collectors.joining(", "));
        return LoopPromptCatalog.render("loop/repeat-reminder", Map.of("count", String.valueOf(count), "tool", tools))
            .strip();
    }

    /** 后台任务持续无变化时的防卡住提醒 */
    static String stuckReminder(List<ToolCall> calls, int count, String unchangedState) {
        String tools = calls.stream().map(ToolCall::name).distinct().collect(Collectors.joining(", "));
        return LoopPromptCatalog
            .render("loop/stuck-nudge", Map.of("pattern", "重复观察后台工具：" + tools, "repeatCount", String.valueOf(count),
                "unchangedState", unchangedState, "blockedActions", "- 不要立刻用相同参数高频轮询\n- 不要重新启动同一个后台任务"))
            .strip();
    }

    static String signature(List<ToolCall> calls) {
        return calls.stream().map(call -> call.name() + "(" + ToolSupport.argumentSignature(call.args(), "null") + ")")
            .collect(Collectors.joining(";"));
    }
}
