package com.pilot.server.pipeline;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.PipelineUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.kit.util.Checks;
import com.pilot.server.pipeline.PipelineRunner.ExecutionRequest;
import com.pilot.server.pipeline.PipelineRunner.RunSnapshot;
import com.pilot.server.pipeline.PipelineRunner.StepSnapshot;

import lombok.Getter;

/**
 * 页面连着时靠事件追踪进度，重新连接时靠这里保留的步骤列表补上错过的变化。
 */
class PipelineLiveState {

    private static final int MAX_RECENT_RUNS = 64; // 内存最多保留的近期流水线运行快照数

    private final ConcurrentMap<String, RunSnapshot> recentRuns = new ConcurrentHashMap<>(); // pipelineId -> 最新快照

    @Getter
    static class RunContext {
        private final String pipelineId; // 本次运行的唯一流水线实例 ID
        private final PipelineDefinition definition; // 流水线静态定义
        private final String sessionId; // 所属会话 ID
        private final String runId; // 所属主运行 ID
        private final Path workspace; // 工作区路径
        private final ApprovalBroker approvals; // 审批通道（可为空）
        private final Consumer<SessionEvent> events; // 事件发布回调
        private final long startedAtMs; // 启动时间戳（毫秒）
        private final List<StepSnapshot> steps; // 各步骤实时快照列表

        /** 建立这一次执行独有的步骤列表，避免重跑同一模板时沿用上次的进度。 */
        RunContext(String pipelineId, ExecutionRequest req, ApprovalBroker approvals, Consumer<SessionEvent> events) {
            this.pipelineId = Checks.isNotBlank(pipelineId, "pipelineId 不能为空");
            ExecutionRequest checkedReq = Checks.isNotNull(req, "ExecutionRequest 不能为空");
            this.definition = Checks.isNotNull(checkedReq.definition(), "PipelineDefinition 不能为空");
            this.sessionId = checkedReq.sessionId() == null ? "" : checkedReq.sessionId().strip();
            this.runId = checkedReq.runId() == null ? "" : checkedReq.runId().strip();
            this.workspace = checkedReq.workspace();
            this.approvals = approvals;
            this.events = Checks.isNotNull(events, "events 不能为空");
            this.startedAtMs = System.currentTimeMillis();
            this.steps = new ArrayList<>(definition.steps().size());
            // 提前填满待执行的步骤，页面从第一条进度消息开始就能画出完整顺序。
            for (int i = 0; i < definition.steps().size(); i++) {
                PipelineDefinition.Step step = definition.steps().get(i);
                this.steps.add(new StepSnapshot(i + 1, step.id(), step.displayName(), step.kind(),
                    PipelineRunner.STATUS_PENDING, 0, 0L, "", ""));
            }
        }

        PipelineUpdated pipelineEvent(String status, int stepIndex, String stepName, String stepType, long durationMs,
            String summary, String callId) {
            return new PipelineUpdated(pipelineId, definition.name(), status, stepIndex, definition.steps().size(),
                stepName, stepType, status, 0, durationMs, summary, callId);
        }

        PipelineUpdated stepEvent(String status, int stepIndex, PipelineDefinition.Step step, String stepStatus,
            int attempt, long durationMs, String summary) {
            return new PipelineUpdated(pipelineId, definition.name(), status, stepIndex, definition.steps().size(),
                step.displayName(), step.kind(), stepStatus, attempt, durationMs, summary, "");
        }
    }

    /** 先列仍在执行或等待批准的流水线，同一组里最近更新的排在前面。 */
    List<RunSnapshot> filterRuns(String sessionId, boolean activeOnly) {
        String cleanSession = sessionId == null ? "" : sessionId.strip();
        return recentRuns.values().stream()
            .filter(run -> cleanSession.isEmpty() || cleanSession.equals(run.sessionId()))
            .filter(run -> !activeOnly || isActiveStatus(run.status()))
            .sorted(Comparator.comparing((RunSnapshot r) -> !isActiveStatus(r.status()))
                .thenComparing(Comparator.comparingLong(RunSnapshot::updatedAtEpochMs).reversed()))
            .toList();
    }

    /** 更新可查询的进度，再通知订阅方，收到消息后立即重查也能看到这次变化。 */
    void publishUpdate(RunContext ctx, PipelineUpdated event, boolean updateStep) {
        List<StepSnapshot> stepsCopy;
        List<StepSnapshot> stepList = ctx.getSteps();
        synchronized (stepList) {
            // 整体开始或结束时只更新流水线状态，不能把具体步骤的结论覆盖掉。
            if (updateStep && event.stepIndex() >= 1 && event.stepIndex() <= stepList.size()) {
                StepSnapshot prev = stepList.get(event.stepIndex() - 1);
                stepList.set(event.stepIndex() - 1,
                    new StepSnapshot(event.stepIndex(), prev.stepId(), event.stepName(), event.stepType(),
                        event.stepStatus(), event.attempt(), event.durationMs(), event.summary(),
                        event.waitingApprovalCallId()));
            }
            // 更新和复制放在同一把锁里，避免下一次进度写进这份快照。
            stepsCopy = List.copyOf(stepList);
        }
        long now = System.currentTimeMillis();
        recentRuns.put(ctx.getPipelineId(),
            new RunSnapshot(ctx.getPipelineId(), ctx.getDefinition().name(), ctx.getSessionId(), ctx.getRunId(),
                event.status(), event.stepIndex(), event.totalSteps(), ctx.getStartedAtMs(), now,
                Math.max(0L, now - ctx.getStartedAtMs()), event.summary(), event.waitingApprovalCallId(), stepsCopy));
        evictOldRuns();
        ctx.getEvents().accept(event);
    }

    /** 只从已结束的记录里淘汰最旧的，仍在执行的即使超出上限也保留。 */
    private void evictOldRuns() {
        if (recentRuns.size() <= MAX_RECENT_RUNS) {
            return;
        }
        recentRuns.values().stream().filter(run -> !isActiveStatus(run.status()))
            .sorted(Comparator.comparingLong(RunSnapshot::updatedAtEpochMs))
            .limit(Math.max(0, recentRuns.size() - MAX_RECENT_RUNS))
            .forEach(run -> recentRuns.remove(run.pipelineId(), run));
    }

    static boolean isActiveStatus(String status) {
        return PipelineRunner.STATUS_RUNNING.equals(status) || PipelineRunner.STATUS_WAITING_APPROVAL.equals(status);
    }
}
