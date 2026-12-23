package com.pilot.server.run;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.pilot.core.event.RunOutcome;
import com.pilot.core.util.WireEnum;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.workspace.HistoryFileChange;

import tools.jackson.databind.ObjectMapper;

/** 独立于压缩后对话记忆的任务契约控制服务，保存目标、边界、验收证据与执行核验状态。 */
@Component
public class TaskControlService {

    private final TaskControlServiceStore store; // 持久化存储、快照与提示词协作者

    public TaskControlService(ObjectMapper mapper, PilotDataDir data) {
        this.store = new TaskControlServiceStore(Checks.isNotNull(mapper, "ObjectMapper 不能为空"),
            Checks.isNotNull(data, "PilotDataDir 不能为空"));
    }

    public record Acceptance(String text, Boolean checked, String evidence) {
        public Acceptance {
            text = Checks.isNotBlank(text, "验收条件不能为空");
            checked = Boolean.TRUE.equals(checked);
            evidence = Copies.trimmed(evidence);
            Checks.isTrue(!checked || !evidence.isBlank(), "勾选已验收的条件必须填写验证证据");
        }
    }

    public record Automation(String scheduleId, boolean fullAccess, boolean requireResearch) {
    }

    public record Requirements(List<String> constraints, List<Acceptance> acceptance, Automation automation) {
        public Requirements(List<String> constraints, List<Acceptance> acceptance) {
            this(constraints, acceptance, null);
        }

        public Requirements {
            constraints = TaskControlServiceTransitions.normalizeConstraints(constraints);
            acceptance = Copies.list(acceptance);
        }
    }

    /** 模型推导的完成条件；required=false 表示建议参考项，不阻塞主目标交付。 */
    public record Criterion(String outcome, String verification, boolean required) {
        public Criterion(String outcome, String verification) {
            this(outcome, verification, true);
        }

        public boolean requiredValue() {
            return required;
        }
    }

    public record Evidence(String id, String tool, String target, String result, String sourceVersion, String check,
        String status, String startVersion, String endVersion, Long observedAtEpochMillis, String operationKey) {
        public Evidence(String id, String tool, String target, String result, String sourceVersion, String check) {
            this(id, tool, target, result, sourceVersion, check, EvidenceStatus.SUCCESS.name(), sourceVersion,
                sourceVersion, System.currentTimeMillis(), "");
        }

        public Evidence(String id, String tool, String target, String result, String sourceVersion, String check,
            String status, String startVersion, String endVersion, Long observedAtEpochMillis) {
            this(id, tool, target, result, sourceVersion, check, status, startVersion, endVersion,
                observedAtEpochMillis, "");
        }

        public Evidence {
            status = Copies.trimmedOr(status, EvidenceStatus.SUCCESS.name());
            startVersion = Copies.text(startVersion);
            endVersion = Copies.text(endVersion);
            observedAtEpochMillis = observedAtEpochMillis == null ? 0L : observedAtEpochMillis;
            operationKey = Copies.text(operationKey);
        }
    }

    public record CacheUsage(Long cachedInputTokens, Long cachedInputAllowance) {
        public static final CacheUsage EMPTY = new CacheUsage(0L, 0L);

        public CacheUsage {
            cachedInputTokens = TaskControlServiceTransitions.nonNeg(cachedInputTokens);
            cachedInputAllowance = TaskControlServiceTransitions.nonNeg(cachedInputAllowance);
        }
    }

    public record Usage(Long inputTokens, Long outputTokens, Long reasoningTokens, Long inputAllowance,
        Long outputAllowance, Integer continuationRounds, CacheUsage cache) {
        public Usage(Long inputTokens, Long outputTokens, Long reasoningTokens, Long inputAllowance,
            Long outputAllowance, Integer continuationRounds) {
            this(inputTokens, outputTokens, reasoningTokens, inputAllowance, outputAllowance, continuationRounds, null);
        }

        public Usage {
            inputTokens = TaskControlServiceTransitions.nonNeg(inputTokens);
            outputTokens = TaskControlServiceTransitions.nonNeg(outputTokens);
            reasoningTokens = TaskControlServiceTransitions.nonNeg(reasoningTokens);
            inputAllowance = TaskControlServiceTransitions.nonNeg(inputAllowance);
            outputAllowance = TaskControlServiceTransitions.nonNeg(outputAllowance);
            continuationRounds = continuationRounds == null ? 0 : Math.max(0, continuationRounds);
            cache = cache == null ? CacheUsage.EMPTY : cache;
        }

        public static Usage empty() {
            return new Usage(0L, 0L, 0L, 0L, 0L, 0, CacheUsage.EMPTY);
        }
    }

    public record Execution(String mode, String reason, List<Criterion> criteria, List<String> unknowns, int requests,
        long activeMillis, List<Evidence> evidence, String phase, String gap, int idleReviews, String progress,
        Integer requestAllowance, Long timeAllowanceMillis, Integer assessmentVersion, Usage usage,
        List<String> changedPaths, String nextAction, String expectedObservation, Integer budgetSegments) {
        public Execution(String mode, String reason, List<Criterion> criteria, List<String> unknowns, int requests,
            long activeMillis, List<Evidence> evidence, String phase, String gap, int idleReviews, String progress) {
            this(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap, idleReviews, progress,
                0, 0L, 0, Usage.empty(), List.of(), "", "", 0);
        }

        public Execution(String mode, String reason, List<Criterion> criteria, List<String> unknowns, int requests,
            long activeMillis, List<Evidence> evidence, String phase, String gap, int idleReviews, String progress,
            Integer requestAllowance, Long timeAllowanceMillis) {
            this(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap, idleReviews, progress,
                requestAllowance, timeAllowanceMillis, 0, Usage.empty(), List.of(), "", "", 0);
        }

        public Execution(String mode, String reason, List<Criterion> criteria, List<String> unknowns, int requests,
            long activeMillis, List<Evidence> evidence, String phase, String gap, int idleReviews, String progress,
            Integer requestAllowance, Long timeAllowanceMillis, Integer assessmentVersion) {
            this(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap, idleReviews, progress,
                requestAllowance, timeAllowanceMillis, assessmentVersion, Usage.empty(), List.of(), "", "", 0);
        }

        public Execution(String mode, String reason, List<Criterion> criteria, List<String> unknowns, int requests,
            long activeMillis, List<Evidence> evidence, String phase, String gap, int idleReviews, String progress,
            Integer requestAllowance, Long timeAllowanceMillis, Integer assessmentVersion, Usage usage) {
            this(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap, idleReviews, progress,
                requestAllowance, timeAllowanceMillis, assessmentVersion, usage, List.of(), "", "", 0);
        }

        public Execution {
            criteria = Copies.list(criteria);
            unknowns = Copies.list(unknowns);
            evidence = Copies.list(evidence);
            requestAllowance = requestAllowance == null ? 0 : requestAllowance;
            timeAllowanceMillis = timeAllowanceMillis == null ? 0L : timeAllowanceMillis;
            assessmentVersion = assessmentVersion == null ? 0 : assessmentVersion;
            usage = usage == null ? Usage.empty() : usage;
            changedPaths = TaskControlServiceTransitions.normalizePaths(changedPaths);
            nextAction = Copies.trimmed(nextAction);
            expectedObservation = Copies.trimmed(expectedObservation);
            budgetSegments = budgetSegments == null ? 0 : Math.max(0, budgetSegments);
        }

        public boolean directFinished() {
            return ExecutionMode.DIRECT.is(mode) && ExecutionPhase.directFinished(phase);
        }

        public Execution withMode(String mode, String reason, List<Criterion> criteria, List<String> unknowns) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withPhase(String phase, String gap) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withEvidence(List<Evidence> evidence) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withReview(int idleReviews, String progress, String nextAction, String expectedObservation) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withRequests(int requests) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withUsage(long activeMillis, Usage usage) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }

        public Execution withTracking(int assessmentVersion, List<String> changedPaths) {
            return new Execution(mode, reason, criteria, unknowns, requests, activeMillis, evidence, phase, gap,
                idleReviews, progress, requestAllowance, timeAllowanceMillis, assessmentVersion, usage, changedPaths,
                nextAction, expectedObservation, budgetSegments);
        }
    }

    public record TaskContract(String taskId, String originalGoal, List<String> constraints,
        List<Acceptance> acceptance, List<String> corrections, String status, Execution execution,
        Automation automation) {
        public TaskContract(String id, String goal, List<String> constraints, List<Acceptance> acceptance,
            List<String> corrections, String status, Execution execution) {
            this(id, goal, constraints, acceptance, corrections, status, execution, null);
        }

        public TaskContract(String id, String goal, List<String> constraints, List<Acceptance> acceptance,
            List<String> corrections, String status) {
            this(id, goal, constraints, acceptance, corrections, status, null);
        }

        public TaskContract {
            Checks.isNotBlank(taskId, "任务 ID 不能为空");
            Checks.isNotBlank(originalGoal, "原始目标不能为空");
            constraints = TaskControlServiceTransitions.normalizeConstraints(constraints);
            acceptance = Copies.list(acceptance);
            corrections = Copies.list(corrections);
            // 合法状态以 TaskControlStatus 为准，不再另外维护字符串清单
            Checks.isTrue(WireEnum.parse(TaskControlStatus.class, status).isPresent(), "未知任务状态: " + status);
        }
    }

    /** 新的独立任务才建立新目标；续跑应沿用 load 读取的记录。 */
    public synchronized TaskContract start(String sessionId, String originalGoal, List<String> constraints,
        List<Acceptance> acceptance) {
        TaskContract task = new TaskContract("task_" + UUID.randomUUID(), originalGoal, constraints, acceptance,
            List.of(), TaskControlStatus.ACTIVE.name());
        store.save(sessionId, task);
        return task;
    }

    public synchronized void configureAutomation(String sessionId, Automation automation) {
        TaskContract task = requireTask(sessionId);
        store.save(sessionId, new TaskContract(task.taskId(), task.originalGoal(), task.constraints(),
            task.acceptance(), task.corrections(), task.status(), task.execution(), automation));
    }

    public synchronized TaskContract load(String sessionId) {
        return store.load(sessionId);
    }

    /** 更新边界和验收条件，同时保留原始目标、任务 ID 和纠正记录。 */
    public synchronized TaskContract update(String sessionId, List<String> constraints, List<Acceptance> acceptance) {
        TaskContract updated = TaskControlServiceTransitions.applyUpdate(requireTask(sessionId), constraints, acceptance);
        store.save(sessionId, updated);
        return updated;
    }

    public synchronized TaskContract status(String sessionId, TaskControlStatus status) {
        return status(sessionId, Checks.isNotNull(status, "任务状态不能为空").name());
    }

    public synchronized TaskContract status(String sessionId, String status) {
        TaskContract task = store.load(sessionId);
        if (task == null) {
            return null;
        }
        TaskContract updated = TaskControlServiceTransitions.withStatus(task, status);
        store.save(sessionId, updated);
        return updated;
    }

    /** 收到非 completed 的运行终态时收敛 Direct 阶段，避免任务已结束但 execution 仍显示 EXECUTING。 */
    public synchronized void settleDirectRun(String sessionId, RunOutcome outcome, String detail) {
        TaskContract task = store.load(sessionId);
        Execution settled = TaskControlServiceTransitions.settleDirectRun(task, outcome, detail);
        if (settled != null) {
            execution(sessionId, task, settled);
        }
    }

    /** 模型运行完成与用户验收完成分别记录；未勾选的验收条件不会自动通过。 */
    public synchronized TaskContract finish(String sessionId) {
        TaskContract finished = TaskControlServiceTransitions.finish(store.load(sessionId));
        if (finished == null) {
            return null;
        }
        store.save(sessionId, finished);
        return finished;
    }

    /** 校验证据过期后撤销人工验收勾选，保留原验收文字和证据供回看；无勾选或无任务时返回 0 且不写盘。 */
    public synchronized int revokeAcceptanceForStaleEvidence(String sessionId) {
        TaskControlServiceTransitions.RevokeResult result =
            TaskControlServiceTransitions.revokeStaleAcceptance(store.load(sessionId));
        if (result.getRevokedCount() == 0) {
            return 0;
        }
        store.save(sessionId, result.getUpdated());
        return result.getRevokedCount();
    }

    public synchronized TaskContract correct(String sessionId, String text) {
        TaskContract updated = TaskControlServiceTransitions.applyCorrection(requireTask(sessionId), text);
        store.save(sessionId, updated);
        return updated;
    }

    public synchronized void extendBudget(String sessionId) {
        TaskContract task = requireTask(sessionId);
        Execution extended = TaskControlServiceTransitions.extendBudget(task);
        if (extended != null) {
            execution(sessionId, task, extended);
        }
    }

    public synchronized void reassess(String sessionId) {
        TaskContract task = requireTask(sessionId);
        execution(sessionId, task, TaskControlServiceTransitions.invalidate(task.execution()));
    }

    public synchronized boolean executionForRequirements(String sessionId, TaskContract expected, Execution execution) {
        TaskContract current = requireTask(sessionId);
        if (!TaskControlServiceTransitions.matchesRequirements(current, expected)) {
            return false;
        }
        return execution(sessionId, current, execution);
    }

    public synchronized boolean execution(String sessionId, TaskContract expected, Execution execution) {
        TaskContract current = requireTask(sessionId);
        if (!current.equals(expected)) {
            return false;
        }
        store.save(sessionId, new TaskContract(current.taskId(), current.originalGoal(), current.constraints(),
            current.acceptance(), current.corrections(), current.status(), execution, current.automation()));
        return true;
    }

    /** 每次开始/续跑注入，并在安全步骤刷新，避免上下文压缩或暂停丢失目标。 */
    public synchronized String prompt(String sessionId) {
        return store.prompt(store.load(sessionId));
    }

    /** 稳定任务上下文：只含用户目标/约束/验收/纠正，不含每步变化的运行状态以维持前缀缓存命中。 */
    public synchronized String stablePrompt(String sessionId) {
        return store.stablePrompt(store.load(sessionId));
    }

    public synchronized void snapshot(String sessionId, String runId) {
        store.snapshot(sessionId, runId);
    }

    /** 收尾快照与运行前检查点分开保存，避免后续任务覆盖历史核验和调研结果。 */
    public synchronized void snapshotResult(String sessionId, String runId) {
        store.snapshotResult(sessionId, runId);
    }

    public synchronized TaskContract result(String runId) {
        return store.result(runId);
    }

    /** 检查点按 runId 归档；从对话分支引用原运行时也可恢复到对应状态。 */
    public synchronized void restoreTo(String sessionId, String runId) {
        store.restoreTo(sessionId, runId);
    }

    public synchronized HistoryFileChange historyChange(String sessionId, String runId) {
        return store.historyChange(sessionId, runId);
    }

    public synchronized void restore(String sessionId, String runId) {
        store.restoreTo(sessionId, runId);
    }

    public synchronized void copy(String sourceSessionId, String targetSessionId) {
        store.copy(sourceSessionId, targetSessionId);
    }

    public synchronized void delete(String sessionId) {
        store.delete(sessionId);
    }

    private TaskContract requireTask(String sessionId) {
        return Checks.isNotNull(store.load(sessionId), () -> new IllegalStateException("该会话还没有任务目标，请先发送任务"));
    }
}
