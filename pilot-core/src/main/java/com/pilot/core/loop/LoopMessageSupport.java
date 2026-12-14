package com.pilot.core.loop;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

/**
 * {@link AgentLoop} 消息、账本与提醒辅助：工具图片统一刷出、账本工具事实记录、质量检查快照读取、
 * 重复/卡住提醒渲染与消息签名工具。
 */
final class LoopMessageSupport {
    private static final Logger LOG = LoggerFactory.getLogger(LoopMessageSupport.class);

    private LoopMessageSupport() {
    }

    record PendingToolImages(ToolCall call, List<Attachment> images) {
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * tool 消息只能是文本，图片必须排在整批 tool 结果之后，否则会拆开
     * assistant(tool_calls) 与它的 tool 结果，被模型协议拒绝。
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

    /** 收尾前读取本轮仍保留的代码文本。读取失败的文件不加入结果，避免一次快照异常阻断任务。 */
    static Map<String, TextChange> qualityChanges(Set<String> changedFiles, Function<String, String> originalFileText,
        Function<String, String> currentFileText) {
        if (changedFiles.isEmpty() || originalFileText == null) {
            return Map.of();
        }
        Map<String, TextChange> changes = new LinkedHashMap<>();
        for (String path : changedFiles) {
            if (!SourceFiles.isProductionSource(path)) {
                continue;
            }
            try {
                String before = originalFileText.apply(path);
                String after = currentFileText == null ? null : currentFileText.apply(path);
                if (after != null) {
                    changes.put(path, new TextChange(before, after));
                }
            } catch (RuntimeException readError) {
                // 单个文件不可读时继续检查其余文件，不因此中断收尾。
                LOG.debug("跳过不可读源码快照 path={}: {}", path, readError.getMessage());
            }
        }
        return Map.copyOf(changes);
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

    /** 重复调用提醒：模板在 {@code prompts/loop/repeat-reminder.md}。 */
    static String repeatReminder(List<ToolCall> calls, int count) {
        String tools = calls.stream().map(ToolCall::name).distinct().collect(Collectors.joining(", "));
        return LoopPromptCatalog.render("loop/repeat-reminder", Map.of("count", String.valueOf(count), "tool", tools))
            .strip();
    }

    /** 动态任务仍在运行但观察没有变化时，要求模型换成有意义的等待/替代动作。 */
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
