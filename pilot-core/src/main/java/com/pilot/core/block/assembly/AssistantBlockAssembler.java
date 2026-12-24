package com.pilot.core.block.assembly;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.assembly.AssistantToolBlockTracker.BlockSlot;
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
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * 助手消息块装配器（唯一真源）
 * <p>
 * 在生成侧把推理、正文、工具调用与重试/截断续写边界确定性地装配成有序类型化块，
 * 输出 {@link AssistantBlockPreview} 与 {@link AssistantBlockEvent}。
 * 同一 {@code runId} 下每个活跃块的 {@code blockId = runId + ":" + attempt + ":" + ordinal}，
 * 活跃块（未作废）的 {@code ordinal} 从 0 连续递增、不跳号不重叠。
 */
public class AssistantBlockAssembler {

    private final String runId; // 当前运行标识，用于拼装全局唯一 blockId
    private final AssistantToolBlockTracker toolTracker = new AssistantToolBlockTracker(); // 进行中工具块追踪器
    private final List<AssistantBlock> settledBlocks = new ArrayList<>(); // 已定稿的助手块列表

    private int attempt; // 尝试代次，用于避免作废块与新块复用同名 blockId
    private int nextOrdinal; // 下一个可分配的顺序号
    private DraftText activeReasoning; // 当前未定稿的推理草稿块
    private DraftText activeText; // 当前未定稿的正文草稿块
    private boolean reasoningSettledThisTurn; // 本轮是否已经定稿过推理块
    private boolean continuingLength; // 当前是否处于输出截断后的续写状态
    private int abortedCount; // 累计已作废草稿块计数
    private String lastSettledFinalText = ""; // 最近一次定稿的最终正文内容

    /**
     * 流式推理或正文草稿状态
     */
    @Getter
    @Setter
    private static class DraftText {

        private final String blockId; // 块唯一标识
        private final int ordinal; // 块顺序号
        private final AssistantBlockKind kind; // 块类型（REASONING 或 TEXT）
        private final StringBuilder text = new StringBuilder(); // 当前累计草稿文本
        private String committedPrefix = ""; // 长度续写场景下已提交的稳定前缀
        private int revision; // 块修订号（单调递增）
        private boolean emittedPreview; // 是否已对外推送过预览帧

        DraftText(String blockId, int ordinal, AssistantBlockKind kind) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.kind = kind;
        }

        int nextRevision() {
            return ++revision;
        }
    }

    // 构造装配器，后续所有块 ID 都会挂在这个 runId 下面
    public AssistantBlockAssembler(String runId) {
        Checks.isNotBlank(runId, "运行标识 runId 不能为空");
        this.runId = runId;
    }

    public String runId() {
        return runId;
    }

    // 收到推理流式增量时，没有草稿块就先开一块，再往前端推 delta 预览
    public synchronized void onReasoningDelta(String delta, Consumer<SessionEvent> emit) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        if (activeReasoning == null) {
            activeReasoning = openDraft(AssistantBlockKind.REASONING);
        }
        activeReasoning.getText().append(delta);
        activeReasoning.setEmittedPreview(true);
        emit.accept(AssistantBlockPreview.reasoningDelta(activeReasoning.getBlockId(), activeReasoning.getOrdinal(),
                activeReasoning.nextRevision(), delta));
    }

    // 收到正文增量时先把前面未收口的推理块定稿（保证展示顺序不乱），再追加正文预览
    public synchronized void onTextDelta(String delta, Consumer<SessionEvent> emit) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        settleActiveReasoningIfPresent(null, emit);
        if (activeText == null) {
            activeText = openDraft(AssistantBlockKind.TEXT);
        }
        activeText.getText().append(delta);
        activeText.setEmittedPreview(true);
        emit.accept(AssistantBlockPreview.textDelta(activeText.getBlockId(), activeText.getOrdinal(),
                activeText.nextRevision(), delta, null));
    }

    /**
     * 每次真正发出模型请求前调用：长度续写时保留当前正文块，其余情况作废遗留草稿
     */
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

    /**
     * 流式复读中止、瞬时网络重试、畸形工具重试或故障转移时调用
     */
    public synchronized void onRetryOrAbort(Consumer<SessionEvent> emit) {
        reasoningSettledThisTurn = false;

        // 推理草稿没法续写，重试或中止时直接作废
        boolean hadReasoning = activeReasoning != null;
        if (hadReasoning) {
            abortDraft(activeReasoning, emit);
            activeReasoning = null;
        }

        // 如果正文已经提交过“长度续写前缀”，不要整块作废，而是回退到安全前缀继续往下接
        if (activeText != null && !activeText.getCommittedPrefix().isEmpty()) {
            rewindTextToCommittedPrefix(emit);
            continuingLength = true;
            attempt++;
            return;
        }

        // 普通正文草稿还没定稿，直接作废并推进 attempt 防止复用已作废的 blockId
        boolean hadText = activeText != null;
        if (hadText) {
            abortDraft(activeText, emit);
            activeText = null;
        }
        if (hadReasoning || hadText) {
            attempt++;
        }
    }

    /**
     * 完成门 / 审查 / Stop 钩子拒绝当前纯文本轮次并打回续跑时调用
     */
    public synchronized void onTurnRejectedForContinuation(Consumer<SessionEvent> emit) {
        abortActiveDrafts(emit, true);
    }

    /**
     * 输出因长度上限截断时调用：保留当前正文块并提交已生成前缀，便于下一轮无缝续写同一块
     */
    public synchronized void onOutputLengthContinuation(String content, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        String safe = Copies.text(content);
        if (safe.isEmpty() && activeText == null) return;
        if (activeText == null) activeText = openDraft(AssistantBlockKind.TEXT);
        String expected = activeText.getCommittedPrefix() + safe;
        syncDraftText(activeText, expected, emit);
        activeText.setCommittedPrefix(expected);
        continuingLength = true;
    }

    /**
     * 带工具调用的中间轮响应：定稿推理块与过程说明（commentary）正文块
     */
    public synchronized void onIntermediateResponse(String content, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        settleTextBlock(content, AssistantBlockPhase.COMMENTARY, emit);
    }

    /**
     * 响应返回后已被用户纠正打断：保留该轮已产出的推理与过程说明块，不丢弃可见内容
     */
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

    /**
     * 最终答复定稿：返回实际定稿文本（长度续写时会包含已提交前缀）
     */
    public synchronized String settleFinalText(String finalText, String reasoning, Consumer<SessionEvent> emit) {
        settleActiveReasoningIfPresent(reasoning, emit);
        String settled = settleTextBlock(finalText, AssistantBlockPhase.FINAL, emit);
        continuingLength = false;
        if (!settled.isEmpty()) {
            lastSettledFinalText = settled;
        }
        return settled;
    }

    /**
     * 观察运行事件（工具生命周期与终态），产出对应的工具块与收尾块
     */
    public synchronized void onSessionEvent(SessionEvent event, Consumer<SessionEvent> emit) {
        if (event instanceof ToolStarted started) {
            onToolStarted(started, emit);
        } else if (event instanceof ApprovalRequired approval) {
            toolTracker.onApprovalRequired(approval, this::allocateSlot, emit);
        } else if (event instanceof ApprovalResolved resolved) {
            toolTracker.onApprovalResolved(resolved, emit);
        } else if (event instanceof ToolCompleted completed) {
            toolTracker.onToolCompleted(completed, settledBlocks::add, emit);
        } else if (event instanceof RunCompleted || event instanceof RunEnded || event instanceof RunFailed
                || event instanceof RunCancelled) {
            onRunTerminal(event, emit);
        }
    }

    // 返回按序号排好序的已定稿块列表，供落盘与重连恢复使用
    public synchronized List<AssistantBlock> settledBlocks() {
        return settledBlocks.stream()
                .sorted(Comparator.comparingInt(AssistantBlock::ordinal).thenComparing(AssistantBlock::blockId))
                .toList();
    }

    public synchronized int abortedCount() {
        return abortedCount;
    }

    public synchronized String lastSettledFinalText() {
        return lastSettledFinalText;
    }

    // 工具调用开始时，必须先把前面挂着的推理和过程说明收口，避免工具卡片插到正文中间
    private void onToolStarted(ToolStarted started, Consumer<SessionEvent> emit) {
        // 1. 工具启动前先收口未定稿的推理与过程说明草稿
        settleActiveReasoningIfPresent(null, emit);
        settleOrDropActiveTextBeforeTool(emit);

        // 2. 更新或新建工具调用预览块
        toolTracker.onToolStarted(started, this::allocateSlot, emit);
    }

    // 工具启动前处理残留正文草稿：有内容就按过程说明定稿，纯空白则安静回收序号
    private void settleOrDropActiveTextBeforeTool(Consumer<SessionEvent> emit) {
        if (activeText == null) return;
        String draft = activeText.getText().toString();
        if (!draft.isBlank()) {
            settleTextBlock(draft, AssistantBlockPhase.COMMENTARY, emit);
            return;
        }
        dropBlankDraft(activeText);
        activeText = null;
    }

    // 运行进入终态（完成/失败/取消）时统一收尾草稿并把未结束的工具块标成 interrupted
    private void onRunTerminal(SessionEvent event, Consumer<SessionEvent> emit) {
        if (event instanceof RunCancelled) {
            abortActiveDrafts(emit, false);
        } else {
            settleActiveReasoningIfPresent(null, emit);
            discardActiveTextOnTerminal(emit);
        }
        toolTracker.interruptAll(settledBlocks::add, emit);
        continuingLength = false;
    }

    // 非取消终态下，未走完的正文草稿不能当成最终答复留下，直接丢弃或发作废事件
    private void discardActiveTextOnTerminal(Consumer<SessionEvent> emit) {
        if (activeText == null) return;
        if (activeText.getText().toString().isBlank()) {
            dropBlankDraft(activeText);
        } else {
            abortDraft(activeText, emit);
        }
        activeText = null;
    }

    // 把当前推理草稿（或响应里补回的完整推理）定稿落盘，同一轮只定稿一次防重复
    private void settleActiveReasoningIfPresent(String rawReasoning, Consumer<SessionEvent> emit) {
        if (activeReasoning == null && reasoningSettledThisTurn) {
            return;
        }

        // 优先用响应包里整理好的可见推理文本，拿不到再回退到流式攒下的草稿
        String display = ReasoningEnvelope.displayText(rawReasoning);
        String chosen = !display.isBlank() ? display
                : activeReasoning == null ? "" : activeReasoning.getText().toString();
        if (chosen.isBlank()) {
            if (activeReasoning != null) {
                dropBlankDraft(activeReasoning);
                activeReasoning = null;
            }
            return;
        }

        // 有些服务会一次发回完整结果，之前没有逐字显示过，也得给它安排一个位置
        DraftText target = activeReasoning != null ? activeReasoning : openDraft(AssistantBlockKind.REASONING);
        AssistantBlockEvent settled = AssistantBlockEvent.settledReasoning(target.getBlockId(), target.getOrdinal(),
                target.nextRevision(), chosen);
        settledBlocks.add(settled.toBlock());
        activeReasoning = null;
        reasoningSettledThisTurn = true;
        emit.accept(settled);
    }

    // 把当前正文按指定阶段（过程说明或最终答复）定稿，返回实际落盘的正文内容
    private String settleTextBlock(String incomingText, AssistantBlockPhase phase, Consumer<SessionEvent> emit) {
        String safe = Copies.text(incomingText);
        String resolved = resolveFinalText(safe);
        if (resolved.isBlank()) {
            if (activeText != null) {
                dropBlankDraft(activeText);
                activeText = null;
            }
            return "";
        }

        // 沿用现有正文草稿的 blockId/ordinal 定稿，避免前端出现预览块和定稿块叠成两份
        DraftText target = activeText != null ? activeText : openDraft(AssistantBlockKind.TEXT);
        AssistantBlockEvent settled = AssistantBlockEvent.settledText(target.getBlockId(), target.getOrdinal(),
                target.nextRevision(), resolved, phase);
        settledBlocks.add(settled.toBlock());
        activeText = null;
        emit.accept(settled);
        return resolved;
    }

    // 长度续写收口时把已提交前缀和本轮新文本拼完整，避免重复拼前缀
    private String resolveFinalText(String incoming) {
        if (activeText == null || activeText.getCommittedPrefix().isEmpty()) {
            return incoming;
        }
        String prefix = activeText.getCommittedPrefix();
        if (incoming.startsWith(prefix)) {
            return incoming;
        }
        return prefix + incoming;
    }

    // 把前端草稿内容对齐到期望文本：纯追加就只发增量尾巴，内容变了就重置整块重发
    private void syncDraftText(DraftText draft, String expected, Consumer<SessionEvent> emit) {
        String current = draft.getText().toString();
        if (current.equals(expected)) {
            return;
        }

        // 只是比已推送内容多了一截尾巴时，补发增量即可，画面不会闪
        if (expected.startsWith(current)) {
            String suffix = expected.substring(current.length());
            draft.getText().append(suffix);
            draft.setEmittedPreview(true);
            emit.accept(AssistantBlockPreview.textDelta(draft.getBlockId(), draft.getOrdinal(), draft.nextRevision(),
                    suffix, null));
            return;
        }

        // 前缀对不上了，发重置帧再用期望全文覆盖
        replaceDraftPreview(draft, expected, true, emit);
    }

    // 续写中途失败重试时，把多吐出的半截尾巴回滚回上一个稳定前缀
    private void rewindTextToCommittedPrefix(Consumer<SessionEvent> emit) {
        if (activeText == null) {
            return;
        }
        String committed = activeText.getCommittedPrefix();
        if (activeText.getText().toString().equals(committed)) {
            return;
        }
        replaceDraftPreview(activeText, committed, false, emit);
    }

    // 先重置再重发整段预览，让前端画面回到指定文本状态
    private void replaceDraftPreview(DraftText draft, String targetText, boolean markEmittedPreview,
            Consumer<SessionEvent> emit) {
        draft.getText().setLength(0);
        draft.getText().append(targetText);
        emit.accept(AssistantBlockPreview.resetBlock(draft.getBlockId(), draft.getOrdinal(), draft.getKind(),
                draft.nextRevision()));
        if (targetText.isEmpty()) return;
        if (markEmittedPreview) draft.setEmittedPreview(true);
        emit.accept(AssistantBlockPreview.textDelta(draft.getBlockId(), draft.getOrdinal(), draft.nextRevision(),
                targetText, null));
    }

    // 作废当前挂着的全部草稿，并视情况递增 attempt 防止新块撞上作废黑名单
    private void abortActiveDrafts(Consumer<SessionEvent> emit, boolean bumpAttempt) {
        boolean emittedAborted = false;
        boolean hadAny = activeText != null || activeReasoning != null;

        // 按 ordinal 从高到低作废，确保 reclaimTailOrdinal 能连续回收尾部序号而不留空洞
        DraftText first = activeText;
        DraftText second = activeReasoning;
        if (first != null && second != null && second.getOrdinal() > first.getOrdinal()) {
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

        // 只要真正发出了 aborted 事件（blockId 已进入接收端作废黑名单），就必须递增 attempt 防止复用同名 blockId
        if (emittedAborted || (hadAny && bumpAttempt)) {
            attempt++;
        }
    }

    // 作废单个草稿：如果还没发过预览且为空就安静回收序号，否则发重置+作废事件通知前端撤回
    private boolean abortDraft(DraftText draft, Consumer<SessionEvent> emit) {
        if (draft == null) return false;
        if (!draft.isEmittedPreview() && draft.getText().isEmpty()) {
            reclaimTailOrdinal(draft.getOrdinal());
            return false;
        }
        emit.accept(AssistantBlockPreview.resetBlock(draft.getBlockId(), draft.getOrdinal(), draft.getKind(),
                draft.nextRevision()));
        abortedCount++;
        emit.accept(AssistantBlockEvent.aborted(draft.getBlockId(), draft.getOrdinal(), draft.getKind(),
                draft.nextRevision()));
        reclaimTailOrdinal(draft.getOrdinal());
        return true;
    }

    private void dropBlankDraft(DraftText draft) {
        reclaimTailOrdinal(draft.getOrdinal());
    }

    // 只有刚好是最后一个刚分配的序号才能回收，避免中间产生乱序或重号
    private void reclaimTailOrdinal(int ordinal) {
        if (ordinal == nextOrdinal - 1) {
            nextOrdinal = ordinal;
        }
    }

    private DraftText openDraft(AssistantBlockKind kind) {
        BlockSlot slot = allocateSlot();
        return new DraftText(slot.getBlockId(), slot.getOrdinal(), kind);
    }

    private BlockSlot allocateSlot() {
        int ordinal = nextOrdinal++;
        return new BlockSlot(runId + ":" + attempt + ":" + ordinal, ordinal);
    }
}
