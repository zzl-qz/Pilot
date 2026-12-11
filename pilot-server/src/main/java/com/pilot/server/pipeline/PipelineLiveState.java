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

/**
 * 流水线实时运行态快照账本与事件发射辅助：负责维护活动/近期流水线快照并限制内存缓存规模。
 */
final class PipelineLiveState {
    private static final int MAX_RECENT_RUNS = 64;

    private final ConcurrentMap<String, PipelineRunner.RunSnapshot> recentRuns = new ConcurrentHashMap<>();

    static final class RunContext {
        final String pipelineId;
        final PipelineDefinition definition;
        final String sessionId;
        final String runId;
        final Path workspace;
        final ApprovalBroker approvals;
        final Consumer<SessionEvent> events;
        final long startedAtMs;
        final List<PipelineRunner.StepSnapshot> steps;

        RunContext(String pipelineId, PipelineRunner.ExecutionRequest req, ApprovalBroker approvals,
            Consumer<SessionEvent> events) {
            this.pipelineId = pipelineId;
            this.definition = req.definition();
            this.sessionId = req.sessionId() == null ? "" : req.sessionId().strip();
            this.runId = req.runId() == null ? "" : req.runId().strip();
            this.workspace = req.workspace();
            this.approvals = approvals;
            this.events = events;
            this.startedAtMs = System.currentTimeMillis();
            this.steps = new ArrayList<>(definition.steps().size());
            for (int i = 0; i < definition.steps().size(); i++) {
                PipelineDefinition.Step step = definition.steps().get(i);
                this.steps.add(new PipelineRunner.StepSnapshot(i + 1, step.id(), step.displayName(), step.kind(),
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

    List<PipelineRunner.RunSnapshot> filterRuns(String sessionId, boolean activeOnly) {
        String cleanSession = sessionId == null ? "" : sessionId.strip();
        return recentRuns.values().stream()
            .filter(run -> cleanSession.isEmpty() || cleanSession.equals(run.sessionId()))
            .filter(run -> !activeOnly || isActiveStatus(run.status()))
            .sorted(Comparator.comparing((PipelineRunner.RunSnapshot r) -> !isActiveStatus(r.status()))
                .thenComparing(Comparator.comparingLong(PipelineRunner.RunSnapshot::updatedAtEpochMs).reversed()))
            .toList();
    }

    void publishUpdate(RunContext ctx, PipelineUpdated event, boolean updateStep) {
        List<PipelineRunner.StepSnapshot> stepsCopy;
        synchronized (ctx.steps) {
            if (updateStep && event.stepIndex() >= 1 && event.stepIndex() <= ctx.steps.size()) {
                PipelineRunner.StepSnapshot prev = ctx.steps.get(event.stepIndex() - 1);
                ctx.steps.set(event.stepIndex() - 1,
                    new PipelineRunner.StepSnapshot(event.stepIndex(), prev.stepId(), event.stepName(),
                        event.stepType(), event.stepStatus(), event.attempt(), event.durationMs(), event.summary(),
                        event.waitingApprovalCallId()));
            }
            stepsCopy = List.copyOf(ctx.steps);
        }
        long now = System.currentTimeMillis();
        recentRuns.put(ctx.pipelineId,
            new PipelineRunner.RunSnapshot(ctx.pipelineId, ctx.definition.name(), ctx.sessionId, ctx.runId,
                event.status(), event.stepIndex(), event.totalSteps(), ctx.startedAtMs, now,
                Math.max(0L, now - ctx.startedAtMs), event.summary(), event.waitingApprovalCallId(), stepsCopy));
        evictOldRuns();
        ctx.events.accept(event);
    }

    private void evictOldRuns() {
        if (recentRuns.size() <= MAX_RECENT_RUNS) {
            return;
        }
        recentRuns.values().stream().filter(run -> !isActiveStatus(run.status()))
            .sorted(Comparator.comparingLong(PipelineRunner.RunSnapshot::updatedAtEpochMs))
            .limit(Math.max(0, recentRuns.size() - MAX_RECENT_RUNS))
            .forEach(run -> recentRuns.remove(run.pipelineId(), run));
    }

    static boolean isActiveStatus(String status) {
        return PipelineRunner.STATUS_RUNNING.equals(status) || PipelineRunner.STATUS_WAITING_APPROVAL.equals(status);
    }
}
