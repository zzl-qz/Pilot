package com.pilot.core.block.assembly;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.model.ReasoningEnvelope;
import com.pilot.core.tool.ToolResults;
import com.pilot.kit.util.Checks;

/**
 * 助手消息块装配器（唯一真源）：在生成侧把推理、正文、工具调用与重试/截断续写边界
 * 确定性地装配成有序类型化块，输出 {@link AssistantBlockPreview} 与 {@link AssistantBlockEvent}。
 *
 * <p>同一 {@code runId} 下每个活跃块的 {@code blockId = runId + ":" + attempt + ":" + ordinal}，
 * 活跃块（未作废）的 {@code ordinal} 从 0 连续递增、不跳号不重叠。
 */
public final class AssistantBlockAssembler {
    private static final class DraftText {
        final String blockId;
        final int ordinal;
        final AssistantBlockKind kind;
        final StringBuilder text = new StringBuilder();
        String committedPrefix = "";
        int revision;
        boolean emittedPreview;

        DraftText(String blockId, int ordinal, AssistantBlockKind kind) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
        }
    }

    private static final class OpenTool {
        final String blockId;
        final int ordinal;
        AssistantBlockToolCall toolCall;
        int revision;

        OpenTool(String blockId, int ordinal, AssistantBlockToolCall toolCall) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.toolCall = toolCall;
            this.revision = 1;
        }
    }

    private final String runId;
    private final Map<String, OpenTool> openTools = new LinkedHashMap<>();
    private final List<AssistantBlock> settledBlocks = new ArrayList<>();
    private int attempt;
    private int nextOrdinal;
    private DraftText activeReasoning;
    private DraftText activeText;
    private boolean reasoningSettledThisTurn;
    private boolean continuingLength;
    private int abortedCount;
    private String lastSettledFinalText = "";

    public AssistantBlockAssembler(String runId) {
        Checks.isTrue(!(runId == null || runId.isBlank()),
            () -> new IllegalArgumentException("runId must not be blank"));
        this.runId = runId;
    }

    public String runId() {
        return runId;
    }

    public synchronized void onReasoningDelta(String delta, Consumer<SessionEvent> emit) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        if (activeReasoning == null) {
            int ordinal = nextOrdinal++;
            activeReasoning = new DraftText(blockIdFor(attempt, ordinal), ordinal, AssistantBlockKind.REASONING);
        }
        activeReasoning.text.append(delta);
        activeReasoning.revision++;
        activeReasoning.emittedPreview = true;
        emit.accept(AssistantBlockPreview.reasoningDelta(activeReasoning.blockId, activeReasoning.ordinal,
            activeReasoning.revision, delta));
    }

    public synchronized void onTextDelta(String delta, Consumer<SessionEvent> emit) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        settleActiveReasoningIfPresent(null, emit);
        if (activeText == null) {
            int ordinal = nextOrdinal++;
            activeText = new DraftText(blockIdFor(attempt, ordinal), ordinal, AssistantBlockKind.TEXT);
        }
        activeText.text.append(delta);
        activeText.revision++;
        activeText.emittedPreview = true;
        emit.accept(
            AssistantBlockPreview.textDelta(activeText.blockId, activeText.ordinal, activeText.revision, delta, null));
    }

    /** 每次真正发出模型请求前调用：长度续写时保留当前正文块，其余情况作废遗留草稿。 */
    public synchronized void onBeforeModelCall(Consumer<SessionEvent> emit) {
        reasoningSettledThisTurn = false;
        if (continuingLength) {
            continuingLength = false;
            boolean emitted = abortDraft(activeReasoning, emit);
            activeReasoning = null;
            if (emitted) {
                attempt++;
            }
            return;
        }
        abortActiveDrafts(emit, false);
    }

    /** 流式复读中止、瞬时网络重试、畸形工具重试或故障转移时调用。 */
    public synchronized void onRetryOrAbort(Consumer<SessionEvent> emit) {
        reasoningSettledThisTurn = false;
        boolean hadReasoning = activeReasoning != null;
        if (hadReasoning) {
            abortDraft(activeReasoning, emit);
            activeReasoning = null;
        }
        if (activeText != null && !activeText.committedPrefix.isEmpty()) {
            rewindTextToCommittedPrefix(emit);
            continuingLength = true;
            attempt++;
            return;
        }
        boolean hadText = activeText != null;
        if (hadText) {
            abortDraft(activeText, emit);
            activeText = null;
        }
        if (hadReasoning || hadText) {
            attempt++;
        }
    }

    /** 完成门 / 审查 / Stop 钩子拒绝当前纯文本轮次并打回续跑时调用。 */
    public synchronized void onTurnRejectedForContinuation(Consumer<SessionEvent> emit) {
        abortActiveDrafts(emit, true);
    }

    /** {@code FinishReason.LENGTH}：保留当前正文块，提交已生成前缀以便下一轮无缝续写同一块。 */
    public synchronized void onOutputLengthContinuation(String content, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        String safe = content == null ? "" : content;
        if (!safe.isEmpty() || activeText != null) {
            if (activeText == null) {
                int ordinal = nextOrdinal++;
                activeText = new DraftText(blockIdFor(attempt, ordinal), ordinal, AssistantBlockKind.TEXT);
            }
            String expected = activeText.committedPrefix + safe;
            syncDraftText(activeText, expected, emit);
            activeText.committedPrefix = expected;
            continuingLength = true;
        }
    }

    /** 带工具调用的中间轮响应：定稿推理块与过程说明（commentary）正文块。 */
    public synchronized void onIntermediateResponse(String content, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        settleTextBlock(content, AssistantBlockPhase.COMMENTARY, emit);
    }

    /** 响应返回后已被用户纠正打断：保留该轮已产出的推理/过程说明块，不丢弃可见内容。 */
    public synchronized void onPostResponseSteering(String content, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        if (content != null && !content.isBlank()) {
            settleTextBlock(content, AssistantBlockPhase.COMMENTARY, emit);
        } else {
            abortDraft(activeText, emit);
            activeText = null;
        }
        continuingLength = false;
    }

    /** 最终答复定稿：返回实际定稿文本（长度续写时会包含已提交前缀）。 */
    public synchronized String settleFinalText(String finalText, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        String settled = settleTextBlock(finalText, AssistantBlockPhase.FINAL, emit);
        continuingLength = false;
        if (!settled.isEmpty()) {
            lastSettledFinalText = settled;
        }
        return settled;
    }

    /** 观察运行事件（工具生命周期与终态），产出对应的工具块与收尾块。 */
    public synchronized void onSessionEvent(SessionEvent event, Consumer<SessionEvent> emit) {
        if (event instanceof ToolStarted started) {
            onToolStarted(started, emit);
        } else if (event instanceof ApprovalRequired approval) {
            onApprovalRequired(approval, emit);
        } else if (event instanceof ApprovalResolved resolved) {
            onApprovalResolved(resolved, emit);
        } else if (event instanceof ToolCompleted completed) {
            onToolCompleted(completed, emit);
        } else if (event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunFailed
            || event instanceof RunCancelled) {
            onRunTerminal(event, emit);
        }
    }

    public synchronized List<AssistantBlock> settledBlocks() {
        return settledBlocks.stream()
            .sorted(Comparator.comparingInt(AssistantBlock::ordinal).thenComparing(AssistantBlock::blockId)).toList();
    }

    public synchronized int abortedCount() {
        return abortedCount;
    }

    public synchronized String lastSettledFinalText() {
        return lastSettledFinalText;
    }

    private void onToolStarted(ToolStarted started, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(null, emit);
        if (activeText != null) {
            String draft = activeText.text.toString();
            if (!draft.isBlank()) {
                settleTextBlock(draft, AssistantBlockPhase.COMMENTARY, emit);
            } else {
                dropBlankDraft(activeText);
                activeText = null;
            }
        }
        OpenTool existing = openTools.get(started.callId());
        if (existing != null) {
            existing.toolCall = new AssistantBlockToolCall(started.callId(), started.name(), started.summary(), "run",
                existing.toolCall.body(), existing.toolCall.meta(), started.agentId());
            existing.revision++;
            emit.accept(AssistantBlockPreview.toolUpdate(existing.blockId, existing.ordinal, existing.revision,
                existing.toolCall));
            return;
        }
        int ordinal = nextOrdinal++;
        AssistantBlockToolCall call = new AssistantBlockToolCall(started.callId(), started.name(), started.summary(),
            "run", null, null, started.agentId());
        OpenTool open = new OpenTool(blockIdFor(attempt, ordinal), ordinal, call);
        openTools.put(started.callId(), open);
        emit.accept(AssistantBlockPreview.toolUpdate(open.blockId, open.ordinal, open.revision, open.toolCall));
    }

    private void onApprovalRequired(ApprovalRequired approval, Consumer<SessionEvent> emit) {
        OpenTool open = openTools.get(approval.callId());
        if (open == null) {
            int ordinal = nextOrdinal++;
            AssistantBlockToolCall call = new AssistantBlockToolCall(approval.callId(), approval.name(),
                approval.argsSummary(), "wait", null, null, null);
            open = new OpenTool(blockIdFor(attempt, ordinal), ordinal, call);
            openTools.put(approval.callId(), open);
        } else {
            open.toolCall = open.toolCall.withStatus("wait");
            open.revision++;
        }
        emit.accept(AssistantBlockPreview.toolUpdate(open.blockId, open.ordinal, open.revision, open.toolCall));
    }

    private void onApprovalResolved(ApprovalResolved resolved, Consumer<SessionEvent> emit) {
        OpenTool open = openTools.get(resolved.callId());
        if (open == null) {
            return;
        }
        String nextStatus = resolved.decision() == ApprovalDecision.APPROVED ? "run" : "error";
        open.toolCall = open.toolCall.withStatus(nextStatus);
        open.revision++;
        emit.accept(AssistantBlockPreview.toolUpdate(open.blockId, open.ordinal, open.revision, open.toolCall));
    }

    private void onToolCompleted(ToolCompleted completed, Consumer<SessionEvent> emit) {
        OpenTool open = openTools.remove(completed.callId());
        if (open == null) {
            return;
        }
        String summary = completed.resultSummary() == null ? "" : completed.resultSummary();
        String status = ToolResults.isError(summary) ? "error" : "ok";
        String meta = completed.latencyMs() + " ms";
        open.toolCall = open.toolCall.completed(status, summary, meta);
        open.revision++;
        AssistantBlockEvent event =
            AssistantBlockEvent.settledTool(open.blockId, open.ordinal, open.revision, open.toolCall);
        settledBlocks.add(event.toBlock());
        emit.accept(event);
    }

    private void onRunTerminal(SessionEvent event, Consumer<SessionEvent> emit) {
        if (event instanceof RunCancelled) {
            abortActiveDrafts(emit, false);
        } else {
            settleActiveReasoningIfPresent(null, emit);
            if (activeText != null) {
                if (activeText.text.toString().isBlank()) {
                    dropBlankDraft(activeText);
                    activeText = null;
                } else {
                    abortDraft(activeText, emit);
                    activeText = null;
                }
            }
        }
        if (!openTools.isEmpty()) {
            List<OpenTool> remaining = List.copyOf(openTools.values());
            openTools.clear();
            for (OpenTool open : remaining) {
                open.toolCall = open.toolCall.withStatus("interrupted");
                open.revision++;
                AssistantBlockEvent settled =
                    AssistantBlockEvent.settledTool(open.blockId, open.ordinal, open.revision, open.toolCall);
                settledBlocks.add(settled.toBlock());
                emit.accept(settled);
            }
        }
        continuingLength = false;
    }

    private void settleActiveReasoningIfPresent(String rawReasoning, Consumer<SessionEvent> emit) {
        if (activeReasoning == null && reasoningSettledThisTurn) {
            return;
        }
        String display = ReasoningEnvelope.displayText(rawReasoning);
        String chosen = !display.isBlank() ? display : activeReasoning == null ? "" : activeReasoning.text.toString();
        if (chosen.isBlank()) {
            if (activeReasoning != null) {
                dropBlankDraft(activeReasoning);
                activeReasoning = null;
            }
            return;
        }
        DraftText target = activeReasoning;
        if (target == null) {
            int ordinal = nextOrdinal++;
            target = new DraftText(blockIdFor(attempt, ordinal), ordinal, AssistantBlockKind.REASONING);
        }
        target.revision++;
        AssistantBlockEvent settled =
            AssistantBlockEvent.settledReasoning(target.blockId, target.ordinal, target.revision, chosen);
        settledBlocks.add(settled.toBlock());
        activeReasoning = null;
        reasoningSettledThisTurn = true;
        emit.accept(settled);
    }

    private String settleTextBlock(String incomingText, AssistantBlockPhase phase, Consumer<SessionEvent> emit) {
        String safe = incomingText == null ? "" : incomingText;
        String resolved = resolveFinalText(safe);
        if (resolved.isBlank()) {
            if (activeText != null) {
                dropBlankDraft(activeText);
                activeText = null;
            }
            return "";
        }
        DraftText target = activeText;
        if (target == null) {
            int ordinal = nextOrdinal++;
            target = new DraftText(blockIdFor(attempt, ordinal), ordinal, AssistantBlockKind.TEXT);
        }
        target.revision++;
        AssistantBlockEvent settled =
            AssistantBlockEvent.settledText(target.blockId, target.ordinal, target.revision, resolved, phase);
        settledBlocks.add(settled.toBlock());
        activeText = null;
        emit.accept(settled);
        return resolved;
    }

    private String resolveFinalText(String incoming) {
        if (activeText == null || activeText.committedPrefix.isEmpty()) {
            return incoming;
        }
        if (incoming.startsWith(activeText.committedPrefix)) {
            return incoming;
        }
        return activeText.committedPrefix + incoming;
    }

    private void syncDraftText(DraftText draft, String expected, Consumer<SessionEvent> emit) {
        String current = draft.text.toString();
        if (current.equals(expected)) {
            return;
        }
        if (expected.startsWith(current)) {
            String suffix = expected.substring(current.length());
            draft.text.append(suffix);
            draft.revision++;
            draft.emittedPreview = true;
            emit.accept(AssistantBlockPreview.textDelta(draft.blockId, draft.ordinal, draft.revision, suffix, null));
            return;
        }
        draft.text.setLength(0);
        draft.text.append(expected);
        draft.revision++;
        emit.accept(AssistantBlockPreview.resetBlock(draft.blockId, draft.ordinal, draft.kind, draft.revision));
        if (!expected.isEmpty()) {
            draft.revision++;
            draft.emittedPreview = true;
            emit.accept(AssistantBlockPreview.textDelta(draft.blockId, draft.ordinal, draft.revision, expected, null));
        }
    }

    private void rewindTextToCommittedPrefix(Consumer<SessionEvent> emit) {
        if (activeText == null) {
            return;
        }
        String current = activeText.text.toString();
        if (current.equals(activeText.committedPrefix)) {
            return;
        }
        activeText.text.setLength(0);
        activeText.text.append(activeText.committedPrefix);
        activeText.revision++;
        emit.accept(AssistantBlockPreview.resetBlock(activeText.blockId, activeText.ordinal, activeText.kind,
            activeText.revision));
        if (!activeText.committedPrefix.isEmpty()) {
            activeText.revision++;
            emit.accept(AssistantBlockPreview.textDelta(activeText.blockId, activeText.ordinal, activeText.revision,
                activeText.committedPrefix, null));
        }
    }

    private void abortActiveDrafts(Consumer<SessionEvent> emit, boolean bumpAttempt) {
        boolean emittedAborted = false;
        boolean hadAny = activeText != null || activeReasoning != null;
        // 按 ordinal 从高到低作废，确保 reclaimTailOrdinal 能连续回收尾部序号而不留空洞。
        DraftText first = activeText;
        DraftText second = activeReasoning;
        if (first != null && second != null && second.ordinal > first.ordinal) {
            first = activeReasoning;
            second = activeText;
        }
        if (first != null) {
            emittedAborted |= abortDraft(first, emit);
        }
        if (second != null) {
            emittedAborted |= abortDraft(second, emit);
        }
        activeText = null;
        activeReasoning = null;
        continuingLength = false;
        // 只要真正发出了 aborted 事件（blockId 已进入接收端作废黑名单），就必须递增 attempt 防止复用同名 blockId。
        if (emittedAborted || (hadAny && bumpAttempt)) {
            attempt++;
        }
    }

    private boolean abortDraft(DraftText draft, Consumer<SessionEvent> emit) {
        if (draft == null) {
            return false;
        }
        boolean emitted = false;
        if (draft.emittedPreview || !draft.text.isEmpty()) {
            draft.revision++;
            emit.accept(AssistantBlockPreview.resetBlock(draft.blockId, draft.ordinal, draft.kind, draft.revision));
            draft.revision++;
            abortedCount++;
            emit.accept(AssistantBlockEvent.aborted(draft.blockId, draft.ordinal, draft.kind, draft.revision));
            emitted = true;
        }
        reclaimTailOrdinal(draft.ordinal);
        return emitted;
    }

    private void dropBlankDraft(DraftText draft) {
        reclaimTailOrdinal(draft.ordinal);
    }

    private void reclaimTailOrdinal(int ordinal) {
        if (ordinal == nextOrdinal - 1) {
            nextOrdinal = ordinal;
        }
    }

    private String blockIdFor(int currentAttempt, int ordinal) {
        return Objects.requireNonNull(runId) + ":" + currentAttempt + ":" + ordinal;
    }
}
