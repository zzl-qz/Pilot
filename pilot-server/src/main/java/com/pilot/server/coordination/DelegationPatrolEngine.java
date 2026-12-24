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
 * 巡检时把委派记录和实际执行情况对一遍。没进展先催办，中断后按上限重试，有结果再叫主会话回来。
 * 派发、纠正和唤醒都经 {@link #deliverPrompt}，在这里判断消息该立即送达还是排队。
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
        private final Supplier<RunStarter> runStarter; // 查任务是否还在运行，给它发催办消息或重新启动任务
        private final Supplier<ConversationRepository> conversations; // 事件没有留下结果时，从对话里查最后一条回复
        private final Supplier<RunStateTracker> runStates; // 用最新的检查点判断任务是否还在推进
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

    /** 批量检查执行会话，同一个主会话即使有多项结果也只需要唤醒一次。 */
    PatrolSummary patrolBatch(List<SessionDelegation> candidates, Duration stallTimeout, boolean autoWakeMaster,
        boolean evaluateStall) {
        int checked = 0;
        int nudges = 0;
        int retries = 0;
        Set<String> mastersToWake = new LinkedHashSet<>();
        Set<String> workspaces = new LinkedHashSet<>();
        List<String> notes = new ArrayList<>();

        for (SessionDelegation item : candidates) {
            // 取完列表到这里之间可能刚好有人取消委派，动手前再读一遍。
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

        // 上一次通知可能没送到，检查有没有还在等主会话处理的结果。
        collectPendingAttentionMasters(evaluateStall, mastersToWake);

        int wakeups = autoWakeMaster ? wakeAffectedMasters(mastersToWake, notes) : 0;
        return new PatrolSummary(checked, nudges, retries, wakeups, List.copyOf(workspaces), List.copyOf(notes));
    }

    /** 之前通知失败的委派可能早已结束，补发时不能只看仍在执行的那一批。 */
    private void collectPendingAttentionMasters(boolean evaluateStall, Set<String> mastersToWake) {
        if (!evaluateStall) return;
        for (SessionDelegation item : deps.getDelegations().listAll()) {
            if (DelegationPromptSupport.requiresMasterAttention(item.status())) {
                mastersToWake.add(item.masterSessionId());
            }
        }
    }

    /** 既要能把纠正发给正在工作的会话，也要能在它空闲时启动新一轮。 */
    DeliveryMode deliverPrompt(String sessionId, String prompt, String skill, String modelProfileId,
        boolean preferSteerIfActive, boolean collaborative) {
        RunStarter runs = requireRunStarter();
        // 需要马上看到的消息先试着插入当前运行，没送进去再作为下一条消息排队。
        if (preferSteerIfActive && runs.activeRun(sessionId).isPresent() && runs.steer(sessionId, prompt)) {
            return DeliveryMode.STEERED;
        }
        RunStarter.QueuedMessage queued = new RunStarter.QueuedMessage(prompt, List.of(), List.of(), null, null,
            skill.isEmpty() ? null : skill, null, modelProfileId.isEmpty() ? null : modelProfileId, false);
        if (runs.activeRun(sessionId).isPresent() && runs.followup(sessionId, queued)) {
            return DeliveryMode.QUEUED;
        }
        // 会话空闲还不够，拿到工作区的使用权后才能开始。
        Optional<String> claimed = runs.claimRun(sessionId, "act", collaborative);
        if (claimed.isPresent()) {
            startWithOptions(runs, sessionId, claimed.get(), prompt, skill, modelProfileId, collaborative);
            return DeliveryMode.STARTED;
        }
        if (runs.enqueueWaitingForWorkspace(sessionId, queued) || runs.followup(sessionId, queued)) {
            return DeliveryMode.QUEUED;
        }
        // 忙的时候没占到位置，到排队时对方又恰好结束了，再试一次直接启动。
        Optional<String> retryClaim = runs.claimRun(sessionId, "act", collaborative);
        if (retryClaim.isPresent()) {
            startWithOptions(runs, sessionId, retryClaim.get(), prompt, skill, modelProfileId, collaborative);
            return DeliveryMode.STARTED;
        }
        throw new IllegalStateException("目标会话或工作区正忙，无法投递任务：" + sessionId);
    }

    /** 查清执行会话是还在排队、等待批准、正在工作，还是已经结束。 */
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

        // 新任务还没出队时，页面上可能仍是上一轮的完成状态，别提前收尾。
        if (!runningInMemory && current.status() == SessionDelegationStatus.DISPATCHED && runs != null
            && !runs.queued(worker.id()).isEmpty()) {
            return EvalOutcome.QUIET;
        }
        // 等用户批准时不能催办或重试，交给主会话跟进。
        if (realStatus == SessionStatus.WAITING_APPROVAL) {
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.WAITING_APPROVAL,
                realStatus.name(), snap.getLastActivityAt(), snap.getResultSummary(), snap.getErrorDetail());
            return new EvalOutcome(0, 0, true, current.id() + " 等待审批");
        }
        // 会话状态写入可能落后一步，内存里还在执行就先按运行中处理。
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
        // 中断、失败和暂停是否再试，取决于委派时约定的重试策略。
        if (realStatus == SessionStatus.INTERRUPTED || realStatus == SessionStatus.FAILED
            || realStatus == SessionStatus.PAUSED) {
            return handleInterruptedOrFailedWorker(current, worker, snap, now);
        }
        return EvalOutcome.QUIET;
    }

    /** 长时间没有进度先提醒，催办次数用完仍没回应才标为停滞。 */
    private EvalOutcome handleRunningWorker(SessionDelegation current, WorkerSnapshot snap, Duration stallTimeout,
        boolean evaluateStall, Instant now) {
        if (current.status() == SessionDelegationStatus.STALLED) {
            // 只有看到比标记停滞更晚的活动，才能认定执行会话又开始工作了。
            if (snap.getLastActivityAt() != null && snap.getLastActivityAt().isAfter(current.updatedAt())) {
                deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                    snap.getLastActivityAt(), snap.getResultSummary(), "");
                return EvalOutcome.QUIET;
            }
            return new EvalOutcome(0, 0, true, "");
        }
        SessionDelegation synced = deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING,
            "RUNNING", snap.getLastActivityAt(), snap.getResultSummary(), null);
        // 收到会话事件时只同步进度，定时巡检才判断是否等得太久。
        if (!evaluateStall || synced.status() != SessionDelegationStatus.RUNNING) {
            return EvalOutcome.QUIET;
        }
        Instant lastActivity = synced.lastActivityAt();
        if (lastActivity == null || lastActivity.plus(stallTimeout).isAfter(now)) {
            return EvalOutcome.QUIET;
        }
        if (synced.nudgeCount() < synced.maxNudges()) {
            // 先检查上次催办距今多久并记下本次次数，避免短时间反复提醒。
            Optional<SessionDelegation> nudged =
                deps.getDelegations().tryRecordNudge(synced.id(), deps.getNudgeCooldown());
            if (nudged.isPresent()) {
                sendWatchdogNudge(nudged.get(), stallTimeout);
                return new EvalOutcome(1, 0, false,
                    synced.id() + " 停滞催办 " + nudged.get().nudgeCount() + "/" + nudged.get().maxNudges());
            }
            return EvalOutcome.QUIET;
        }
        // 最后一次催办也得留出完整的响应时间，不能下一次检查就判定停滞。
        Instant graceAnchor = synced.lastNudgedAt();
        if (graceAnchor != null && graceAnchor.plus(stallTimeout).isAfter(now)) {
            return EvalOutcome.QUIET;
        }
        String reason = "执行会话连续超过 " + stallTimeout.toSeconds() + " 秒无进展"
            + (synced.nudgeCount() > 0 ? "（已催办 " + synced.nudgeCount() + " 次仍未恢复）" : "");
        deps.getDelegations().markStalled(synced.id(), reason);
        return new EvalOutcome(0, 0, true, synced.id() + " 标记停滞");
    }

    /** 先看委派是否允许自动重试，再检查还剩几次机会。 */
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
        // 额度用完时保留最后一次出错的原因，供主会话决定怎么处理。
        if (current.retryCount() >= current.maxRetries()) {
            String exhausted = "已达自动重试上限（" + current.maxRetries() + " 次）：" + baseError;
            deps.getDelegations().syncWorkerState(current.id(), SessionDelegationStatus.FAILED, realStatus.name(),
                snap.getLastActivityAt(), snap.getResultSummary(), exhausted);
            return new EvalOutcome(0, 0, true, current.id() + " 重试耗尽转 FAILED");
        }
        SessionDelegation retryReady = deps.getDelegations().syncWorkerState(current.id(),
            SessionDelegationStatus.INTERRUPTED, realStatus.name(), snap.getLastActivityAt(), snap.getResultSummary(),
            baseError);
        // 先尝试登记这次重试，距离上一次太近就等下轮巡检。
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
            // 重启本身也失败时记下原因，通知主会话介入。
            String msg = "自动重试启动失败：" + DelegationPromptSupport.safeMessage(failure);
            log.warn("委派 {} 自动重试失败：{}", retried.get().id(), msg);
            deps.getDelegations().syncWorkerState(retried.get().id(), SessionDelegationStatus.FAILED, "FAILED", now,
                snap.getResultSummary(), msg);
            return new EvalOutcome(0, 0, true, retried.get().id() + " 重试启动失败");
        }
    }

    /** 尽量在原执行会话里续跑，让它能接着使用上次的进度。 */
    private void resumeWorkerSession(SessionDelegation retried) {
        RunStarter runs = requireRunStarter();
        String workerId = retried.workerSessionId();
        // 共用工作区时按协作方式申请，独立工作树不需要与主会话共写目录。
        boolean collaborative = !retried.worktreeIsolated();
        Optional<String> claimed = runs.claimRun(workerId, "act", collaborative);
        if (claimed.isPresent()) {
            RunSubmissionService.resume(deps.getSessions(), runs, workerId, claimed.get());
            deps.getDelegations().markDispatched(retried.id(), "RUNNING");
            return;
        }
        // 占不到位置就把带有委派编号的继续请求排队，不能把已排队写成运行中。
        String fallbackPrompt = "继续完成上一次被中断的委派任务（" + retried.id() + "：" + retried.title() + "）。";
        boolean queued = runs.enqueueWaitingForWorkspace(workerId,
            new RunStarter.QueuedMessage(fallbackPrompt, List.of(), List.of()))
            || runs.followup(workerId, fallbackPrompt);
        Checks.isTrue(queued, () -> new IllegalStateException("执行会话或工作区忙，无法排入重试任务"));
        deps.getDelegations().markDispatched(retried.id(), "QUEUED");
    }

    /** 催办只针对当前这轮，刚好结束了就算了，不能因此又开启一轮。 */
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

    /** 通知主会话回来收结果，已经成功通知过的同一批进度不再重复发送。 */
    private int wakeAffectedMasters(Set<String> masterIds, List<String> notes) {
        int wakeups = 0;
        for (String masterId : masterIds) {
            // 已归档、已取消或正等人审批的会话先别打扰。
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
            // 用全部委派的当前状态判断有没有新变化，和上次通知相同就跳过。
            String digest = deps.getDelegations().computeMasterDigest(masterId);
            if (!deps.getDelegations().canAcquireMasterWakeup(masterId, digest)) {
                continue;
            }
            String summary = DelegationPromptSupport.buildMasterWakeupMessage(master, all, deps.getSessions());
            try {
                deliverPrompt(masterId, summary, "", "", true, true);
                // 消息送出或排好队之后才记已通知，投递失败还能下次补发。
                deps.getDelegations().tryAcquireMasterWakeup(masterId, digest);
                wakeups++;
                notes.add("唤醒主会话 " + masterId);
            } catch (RuntimeException e) {
                log.warn("自动唤醒主会话 {} 失败，保留未通知状态待下次巡检补发：{}", masterId, DelegationPromptSupport.safeMessage(e));
            }
        }
        return wakeups;
    }

    /** 直接启动也要带上主会话选定的技能和模型，不能因为没排队就丢掉选项。 */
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
