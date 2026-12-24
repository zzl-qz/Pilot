package com.pilot.server.coordination;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.coordination.DelegationPromptSupport.WorkerSnapshot;
import com.pilot.server.coordination.SessionDelegationOrchestrator.PatrolSummary;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;
import com.pilot.server.run.RunSubmissionService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 多会话委派的主动看门狗巡检与运行投递引擎（包内协作者）。
 *
 * <p>负责单批活跃委派的状态同步、停滞催办与升停滞、崩溃/中断有界重试自愈、
 * 主会话去重自动唤醒以及安全的运行投递（空闲直跑、运行中 steer 或安全入队）。
 */
@Slf4j
class DelegationPatrolEngine {

    enum DeliveryMode {
        STARTED, STEERED, QUEUED
    }

    /** 巡检引擎运行依赖集合。 */
    @Getter
    static class Dependencies {
        private final SessionDelegationService delegations; // 委派状态领域服务
        private final SessionService sessions; // 会话服务
        private final Supplier<RunStarter> runStarter; // 运行启停服务供给器
        private final Supplier<ConversationRepository> conversations; // 对话仓储供给器
        private final Supplier<RunStateTracker> runStates; // 运行检查点追踪供给器
        private final Clock clock; // 时钟来源
        private final Duration nudgeCooldown; // 停滞催办冷却时长
        private final Duration retryCooldown; // 自动重试冷却时长

        Dependencies(SessionDelegationService delegations, SessionService sessions, Supplier<RunStarter> runStarter,
            Supplier<ConversationRepository> conversations, Supplier<RunStateTracker> runStates, Clock clock,
            Duration nudgeCooldown, Duration retryCooldown) {
            this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
            this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
            this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
            this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
            this.runStates = Checks.isNotNull(runStates, "runStates 不能为空");
            this.clock = Checks.isNotNull(clock, "clock 不能为空");
            this.nudgeCooldown = Checks.isNotNull(nudgeCooldown, "nudgeCooldown 不能为空");
            this.retryCooldown = Checks.isNotNull(retryCooldown, "retryCooldown 不能为空");
        }
    }

    private final Dependencies deps; // 巡检引擎依赖集合

    DelegationPatrolEngine(Dependencies deps) {
        this.deps = Checks.isNotNull(deps, "deps 不能为空");
    }

    PatrolSummary patrolBatch(List<SessionDelegation> candidates, Duration stallTimeout, boolean autoWakeMaster,
        boolean evaluateStall) {
        int checked = 0;
        int nudges = 0;
        int retries = 0;
        Set<String> mastersToWake = new LinkedHashSet<>();
        Set<String> workspaces = new LinkedHashSet<>();
        List<String> notes = new ArrayList<>();

        for (SessionDelegation item : candidates) {
            SessionDelegation current = deps.getDelegations().find(item.id()).orElse(null);
            if (current == null || !current.status().active()) {
                continue;
            }
            checked++;
            if (!current.workspace().isBlank()) {
                workspaces.add(current.workspace());
            }
            EvalOutcome outcome = evaluateDelegation(current, stallTimeout, evaluateStall);
            nudges += outcome.getNudgesSent();
            retries += outcome.getRetriesTriggered();
            if (outcome.isNotifyMaster()) {
                mastersToWake.add(current.masterSessionId());
            }
            if (!outcome.getNote().isEmpty()) {
                notes.add(outcome.getNote());
            }
        }

        // 定时巡检时兜底补扫历史上仍需主会话关注但尚未成功唤醒的委派
        collectPendingAttentionMasters(evaluateStall, mastersToWake);

        int wakeups = autoWakeMaster ? wakeAffectedMasters(mastersToWake, notes) : 0;
        return new PatrolSummary(checked, nudges, retries, wakeups, List.copyOf(workspaces), List.copyOf(notes));
    }

    private void collectPendingAttentionMasters(boolean evaluateStall, Set<String> mastersToWake) {
        if (!evaluateStall) return;
        for (SessionDelegation item : deps.getDelegations().listAll()) {
            if (DelegationPromptSupport.requiresMasterAttention(item.status())) {
                mastersToWake.add(item.masterSessionId());
            }
        }
    }

    DeliveryMode deliverPrompt(String sessionId, String prompt, String skill, String modelProfileId,
        boolean preferSteerIfActive, boolean collaborative) {
        RunStarter runs = requireRunStarter();
        if (preferSteerIfActive && runs.activeRun(sessionId).isPresent() && runs.steer(sessionId, prompt)) {
            return DeliveryMode.STEERED;
        }
        RunStarter.QueuedMessage queued = new RunStarter.QueuedMessage(prompt, List.of(), List.of(), null, null,
            skill.isEmpty() ? null : skill, null, modelProfileId.isEmpty() ? null : modelProfileId, false);
        if (runs.activeRun(sessionId).isPresent() && runs.followup(sessionId, queued)) {
            return DeliveryMode.QUEUED;
        }
        Optional<String> claimed = runs.claimRun(sessionId, "act", collaborative);
        if (claimed.isPresent()) {
            startWithOptions(runs, sessionId, claimed.get(), prompt, skill, modelProfileId, collaborative);
            return DeliveryMode.STARTED;
        }
        if (runs.enqueueWaitingForWorkspace(sessionId, queued) || runs.followup(sessionId, queued)) {
            return DeliveryMode.QUEUED;
        }
        Optional<String> retryClaim = runs.claimRun(sessionId, "act", collaborative);
        if (retryClaim.isPresent()) {
            startWithOptions(runs, sessionId, retryClaim.get(), prompt, skill, modelProfileId, collaborative);
            return DeliveryMode.STARTED;
        }
        throw new IllegalStateException("目标会话或工作区正忙，无法投递任务：" + sessionId);
    }

    private EvalOutcome evaluateDelegation(SessionDelegation current, Duration stallTimeout, boolean evaluateStall) {
        Optional<Session> workerOpt = deps.getSessions().find(current.workerSessionId());
        Instant now = deps.getClock().instant();
        if (workerOpt.isEmpty()) {
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.FAILED, "DELETED", now, null,
                "执行会话已被删除");
            return new EvalOutcome(0, 0, true, current.id() + " 执行会话已删除");
        }
        Session worker = workerOpt.get();
        WorkerSnapshot snap = DelegationPromptSupport.extractWorkerSnapshot(worker, current, deps.getSessions(),
            deps.getConversations().get(), deps.getRunStates().get());
        RunStarter runs = deps.getRunStarter().get();
        boolean runningInMemory = runs != null && runs.activeRun(worker.id()).isPresent();
        SessionStatus realStatus = worker.status();

        if (!runningInMemory && current.status() == SessionDelegationStatus.DISPATCHED && runs != null
            && !runs.queued(worker.id()).isEmpty()) {
            return EvalOutcome.QUIET;
        }
        if (realStatus == SessionStatus.WAITING_APPROVAL) {
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.WAITING_APPROVAL,
                realStatus.name(), snap.getLastActivityAt(), snap.getResultSummary(), snap.getErrorDetail());
            return new EvalOutcome(0, 0, true, current.id() + " 等待审批");
        }
        if (runningInMemory || realStatus == SessionStatus.RUNNING) {
            return handleRunningWorker(current, snap, stallTimeout, evaluateStall, now);
        }
        if (realStatus == SessionStatus.COMPLETED) {
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.COMPLETED, realStatus.name(),
                snap.getLastActivityAt(), snap.getResultSummary(), "");
            return new EvalOutcome(0, 0, true, current.id() + " 已完成");
        }
        if (realStatus == SessionStatus.CANCELLED) {
            String reason = snap.getErrorDetail().isEmpty() ? "执行会话已取消" : snap.getErrorDetail();
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.CANCELLED, realStatus.name(),
                snap.getLastActivityAt(), snap.getResultSummary(), reason);
            return new EvalOutcome(0, 0, true, current.id() + " 已取消");
        }
        if (realStatus == SessionStatus.INTERRUPTED || realStatus == SessionStatus.FAILED
            || realStatus == SessionStatus.PAUSED) {
            return handleInterruptedOrFailedWorker(current, worker, snap, now);
        }
        return EvalOutcome.QUIET;
    }

    private EvalOutcome handleRunningWorker(SessionDelegation current, WorkerSnapshot snap, Duration stallTimeout,
        boolean evaluateStall, Instant now) {
        if (current.status() == SessionDelegationStatus.STALLED) {
            if (snap.getLastActivityAt() != null && snap.getLastActivityAt().isAfter(current.updatedAt())) {
                deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                    snap.getLastActivityAt(), snap.getResultSummary(), "");
                return EvalOutcome.QUIET;
            }
            return new EvalOutcome(0, 0, true, "");
        }
        SessionDelegation synced = deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING,
            "RUNNING", snap.getLastActivityAt(), snap.getResultSummary(), null);
        if (!evaluateStall || synced.status() != SessionDelegationStatus.RUNNING) {
            return EvalOutcome.QUIET;
        }
        Instant lastActivity = synced.lastActivityAt();
        if (lastActivity == null || lastActivity.plus(stallTimeout).isAfter(now)) {
            return EvalOutcome.QUIET;
        }
        if (synced.nudgeCount() < synced.maxNudges()) {
            Optional<SessionDelegation> nudged =
                deps.getDelegations().tryRecordNudge(synced.id(), deps.getNudgeCooldown());
            if (nudged.isPresent()) {
                sendWatchdogNudge(nudged.get(), stallTimeout);
                return new EvalOutcome(1, 0, false,
                    synced.id() + " 停滞催办 " + nudged.get().nudgeCount() + "/" + nudged.get().maxNudges());
            }
            return EvalOutcome.QUIET;
        }
        Instant graceAnchor = synced.lastNudgedAt();
        if (graceAnchor != null && graceAnchor.plus(stallTimeout).isAfter(now)) {
            return EvalOutcome.QUIET;
        }
        String reason = "执行会话连续超过 " + stallTimeout.toSeconds() + " 秒无进展"
            + (synced.nudgeCount() > 0 ? "（已催办 " + synced.nudgeCount() + " 次仍未恢复）" : "");
        deps.getDelegations().markStalled(synced.id(), reason);
        return new EvalOutcome(0, 0, true, synced.id() + " 标记停滞");
    }

    private EvalOutcome handleInterruptedOrFailedWorker(SessionDelegation current, Session worker, WorkerSnapshot snap,
        Instant now) {
        SessionStatus realStatus = worker.status();
        String baseError = snap.getErrorDetail().isEmpty() ? "执行会话状态异常：" + realStatus.name() : snap.getErrorDetail();
        if (!current.autoRetry()) {
            SessionDelegationStatus targetStatus = realStatus == SessionStatus.FAILED ? SessionDelegationStatus.FAILED
                : SessionDelegationStatus.INTERRUPTED;
            deps.getDelegations().syncWorkerState(current.id(), targetStatus, realStatus.name(),
                snap.getLastActivityAt(), snap.getResultSummary(), baseError);
            return new EvalOutcome(0, 0, true, current.id() + " " + targetStatus.name());
        }
        if (current.retryCount() >= current.maxRetries()) {
            String exhausted = "已达自动重试上限（" + current.maxRetries() + " 次）：" + baseError;
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.FAILED, realStatus.name(),
                snap.getLastActivityAt(), snap.getResultSummary(), exhausted);
            return new EvalOutcome(0, 0, true, current.id() + " 重试耗尽转 FAILED");
        }
        SessionDelegation retryReady = deps.getDelegations().syncWorkerState(current.id(),
            SessionDelegationStatus.INTERRUPTED, realStatus.name(), snap.getLastActivityAt(), snap.getResultSummary(),
            baseError);
        Optional<SessionDelegation> retried =
            deps.getDelegations().tryRecordRetry(retryReady.id(), deps.getRetryCooldown());
        if (retried.isEmpty()) {
            return EvalOutcome.QUIET;
        }
        try {
            resumeWorkerSession(retried.get());
            return new EvalOutcome(0, 1, false,
                retried.get().id() + " 自动重试 " + retried.get().retryCount() + "/" + retried.get().maxRetries());
        } catch (RuntimeException failure) {
            String msg = "自动重试启动失败：" + DelegationPromptSupport.safeMessage(failure);
            log.warn("委派 {} 自动重试失败：{}", retried.get().id(), msg);
            deps.getDelegations().syncWorkerState(retried.get().id(), SessionDelegationStatus.FAILED, "FAILED", now,
                snap.getResultSummary(), msg);
            return new EvalOutcome(0, 0, true, retried.get().id() + " 重试启动失败");
        }
    }

    private void resumeWorkerSession(SessionDelegation retried) {
        RunStarter runs = requireRunStarter();
        String workerId = retried.workerSessionId();
        boolean collaborative = !retried.worktreeIsolated();
        Optional<String> claimed = runs.claimRun(workerId, "act", collaborative);
        if (claimed.isPresent()) {
            RunSubmissionService.resume(deps.getSessions(), runs, workerId, claimed.get());
            deps.getDelegations().markDispatched(retried.id(), "RUNNING");
            return;
        }
        String fallbackPrompt = "继续完成上一次被中断的委派任务（" + retried.id() + "：" + retried.title() + "）。";
        boolean queued = runs.enqueueWaitingForWorkspace(workerId,
            new RunStarter.QueuedMessage(fallbackPrompt, List.of(), List.of()))
            || runs.followup(workerId, fallbackPrompt);
        Checks.isTrue(queued, () -> new IllegalStateException("执行会话或工作区忙，无法排入重试任务"));
        deps.getDelegations().markDispatched(retried.id(), "QUEUED");
    }

    private void sendWatchdogNudge(SessionDelegation nudged, Duration stallTimeout) {
        RunStarter runs = deps.getRunStarter().get();
        if (runs == null) {
            return;
        }
        String message = DelegationPromptSupport.buildNudgeMessage(nudged, stallTimeout);
        if (!runs.steer(nudged.workerSessionId(), message)) {
            log.debug("看门狗催办 {} 未命中运行中 steer（可能刚结束）", nudged.workerSessionId());
        }
    }

    private int wakeAffectedMasters(Set<String> masterIds, List<String> notes) {
        int wakeups = 0;
        for (String masterId : masterIds) {
            Session master = deps.getSessions().find(masterId).orElse(null);
            if (master == null || master.archived() || master.status() == SessionStatus.CANCELLED
                || master.status() == SessionStatus.WAITING_APPROVAL) {
                continue;
            }
            List<SessionDelegation> all = deps.getDelegations().listByMaster(masterId);
            boolean hasNotifiable =
                all.stream().anyMatch(d -> DelegationPromptSupport.requiresMasterAttention(d.status()));
            if (!hasNotifiable) {
                continue;
            }
            String digest = deps.getDelegations().computeMasterDigest(masterId);
            if (!deps.getDelegations().canAcquireMasterWakeup(masterId, digest)) {
                continue;
            }
            String summary = DelegationPromptSupport.buildMasterWakeupMessage(master, all, deps.getSessions());
            try {
                deliverPrompt(masterId, summary, "", "", true, true);
                deps.getDelegations().tryAcquireMasterWakeup(masterId, digest);
                wakeups++;
                notes.add("唤醒主会话 " + masterId);
            } catch (RuntimeException e) {
                log.warn("自动唤醒主会话 {} 失败，保留未通知状态待下次巡检补发：{}", masterId, DelegationPromptSupport.safeMessage(e));
            }
        }
        return wakeups;
    }

    private void startWithOptions(RunStarter runs, String sessionId, String runId, String prompt, String skill,
        String modelProfileId, boolean collaborative) {
        RunStarter.StartOptions opts =
            new RunStarter.StartOptions(List.of(), List.of(), null, skill.isEmpty() ? null : skill, "act",
                collaborative, null, modelProfileId.isEmpty() ? null : modelProfileId, false);
        RunSubmissionService.start(deps.getSessions(), runs, sessionId, runId, prompt, opts);
    }

    private RunStarter requireRunStarter() {
        RunStarter runs = deps.getRunStarter().get();
        Checks.isTrue(runs != null, () -> new IllegalStateException("运行调度服务不可用"));
        return runs;
    }

    @Getter
    private static class EvalOutcome {
        static final EvalOutcome QUIET = new EvalOutcome(0, 0, false, "");

        private final int nudgesSent; // 本次发出的催办数
        private final int retriesTriggered; // 本次触发的自动重试数
        private final boolean notifyMaster; // 是否需要唤醒主会话
        private final String note; // 巡检动作简述

        EvalOutcome(int nudgesSent, int retriesTriggered, boolean notifyMaster, String note) {
            this.nudgesSent = nudgesSent;
            this.retriesTriggered = retriesTriggered;
            this.notifyMaster = notifyMaster;
            this.note = note;
        }
    }
}
