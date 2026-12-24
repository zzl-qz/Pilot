package com.pilot.core.block.assembly;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.tool.ToolResults;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 助手工具调用块状态追踪器，负责维护进行中工具块的预览更新、审批态流转与终态定稿
 * <p>
 * 仅由 {@link AssistantBlockAssembler} 在同步临界区内调用。
 */
class AssistantToolBlockTracker {

    private final Map<String, OpenTool> openTools = new LinkedHashMap<>(); // 进行中的工具块表（按 callId 索引）

    /**
     * 分配给新块的唯一标识与顺序号槽位
     */
    @Getter
    static class BlockSlot {

        private final String blockId; // 块唯一标识
        private final int ordinal; // 块在当前运行中的顺序号

        BlockSlot(String blockId, int ordinal) {
            this.blockId = blockId;
            this.ordinal = ordinal;
        }
    }

    /**
     * 进行中的工具块可变状态
     */
    @Getter
    @Setter
    private static class OpenTool {

        private final String blockId; // 块唯一标识
        private final int ordinal; // 块顺序号
        private AssistantBlockToolCall toolCall; // 当前工具调用状态快照
        private int revision; // 块修订号（单调递增）

        // 记录新开工具块的初始状态（首版 revision 从 1 开始）
        OpenTool(String blockId, int ordinal, AssistantBlockToolCall toolCall) {
            this.blockId = blockId;
            this.ordinal = ordinal;
            this.toolCall = toolCall;
            this.revision = 1;
        }

        int nextRevision() {
            return ++revision;
        }
    }

    /**
     * 处理工具开始执行事件：复用已有待审批槽位或分配新块并推送运行中预览
     */
    void onToolStarted(ToolStarted started, Supplier<BlockSlot> slotAllocator, Consumer<SessionEvent> emit) {
        // 等审批时已经有一张卡了，直接改成运行中，别让同一次调用在页面上出现两遍
        OpenTool existing = openTools.get(started.callId());
        if (existing != null) {
            AssistantBlockToolCall previous = existing.getToolCall();
            existing.setToolCall(new AssistantBlockToolCall(started.callId(), started.name(), started.summary(), "run",
                    previous.body(), previous.meta(), started.agentId()));
            emit.accept(AssistantBlockPreview.toolUpdate(existing.getBlockId(), existing.getOrdinal(),
                    existing.nextRevision(), existing.getToolCall()));
            return;
        }

        // 不需要先审批的工具，到真正开始执行时才会第一次出现
        BlockSlot slot = slotAllocator.get();
        AssistantBlockToolCall call = new AssistantBlockToolCall(started.callId(), started.name(), started.summary(),
                "run", null, null, started.agentId());
        OpenTool open = new OpenTool(slot.getBlockId(), slot.getOrdinal(), call);
        openTools.put(started.callId(), open);
        emit.accept(AssistantBlockPreview.toolUpdate(open.getBlockId(), open.getOrdinal(), open.getRevision(),
                open.getToolCall()));
    }

    /**
     * 处理工具挂起审批事件：标记为 wait 状态并推送预览
     */
    void onApprovalRequired(ApprovalRequired approval, Supplier<BlockSlot> slotAllocator, Consumer<SessionEvent> emit) {
        // 用户可能先看到审批请求，工具还没启动。这时先显示一张等待确认的卡片
        OpenTool open = openTools.get(approval.callId());
        if (open == null) {
            BlockSlot slot = slotAllocator.get();
            AssistantBlockToolCall call = new AssistantBlockToolCall(approval.callId(), approval.name(),
                    approval.argsSummary(), "wait", null, null, null);
            open = new OpenTool(slot.getBlockId(), slot.getOrdinal(), call);
            openTools.put(approval.callId(), open);
        } else {
            open.setToolCall(open.getToolCall().withStatus("wait"));
            open.nextRevision();
        }
        emit.accept(AssistantBlockPreview.toolUpdate(open.getBlockId(), open.getOrdinal(), open.getRevision(),
                open.getToolCall()));
    }

    /**
     * 处理审批结果事件：批准切回 run，拒绝切为 error
     */
    void onApprovalResolved(ApprovalResolved resolved, Consumer<SessionEvent> emit) {
        OpenTool open = openTools.get(resolved.callId());
        if (open == null) {
            return;
        }
        String nextStatus = resolved.decision() == ApprovalDecision.APPROVED ? "run" : "error";
        open.setToolCall(open.getToolCall().withStatus(nextStatus));
        emit.accept(AssistantBlockPreview.toolUpdate(open.getBlockId(), open.getOrdinal(), open.nextRevision(),
                open.getToolCall()));
    }

    /**
     * 处理工具完成事件：定稿结果状态与耗时并输出持久化块事件
     */
    void onToolCompleted(ToolCompleted completed, Consumer<AssistantBlock> onSettled, Consumer<SessionEvent> emit) {
        OpenTool open = openTools.remove(completed.callId());
        if (open == null) {
            return;
        }
        String summary = Copies.text(completed.resultSummary());
        String status = ToolResults.isError(summary) ? "error" : "ok";
        String meta = completed.latencyMs() + " ms";
        open.setToolCall(open.getToolCall().completed(status, summary, meta));
        AssistantBlockEvent event = AssistantBlockEvent.settledTool(open.getBlockId(), open.getOrdinal(),
                open.nextRevision(), open.getToolCall());
        onSettled.accept(event.toBlock());
        emit.accept(event);
    }

    /**
     * 运行结束或取消时，把尚未收尾的工具块全部按 interrupted 定稿
     */
    void interruptAll(Consumer<AssistantBlock> onSettled, Consumer<SessionEvent> emit) {
        if (openTools.isEmpty()) {
            return;
        }
        List<OpenTool> remaining = List.copyOf(openTools.values());
        openTools.clear();
        for (OpenTool open : remaining) {
            open.setToolCall(open.getToolCall().withStatus("interrupted"));
            AssistantBlockEvent settled = AssistantBlockEvent.settledTool(open.getBlockId(), open.getOrdinal(),
                    open.nextRevision(), open.getToolCall());
            onSettled.accept(settled.toBlock());
            emit.accept(settled);
        }
    }
}
