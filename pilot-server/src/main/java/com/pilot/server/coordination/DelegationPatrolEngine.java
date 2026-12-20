package com.pilot.server.coordination;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.exec.ProcessSupport;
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

import lombok.extern.slf4j.Slf4j;

/**
 * 多会话委派的主动看门狗巡检与投递执行引擎（包内协作者）。
 *
 * <p>负责单批活跃委派的状态同步、停滞催办与升停滞、崩溃/中断有界重试自愈、
 * 主会话去重自动唤醒以及安全的运行投递（空闲直跑、运行中 steer 或安全入队）。
 */
@Slf4j
final class DelegationPatrolEngine {

    enum DeliveryMode {
        STARTED, STEERED, QUEUED
    }

    record Dependencies(SessionDelegationService delegations, SessionService sessions, Supplier<RunStarter> runStarter,
        Supplier<ConversationRepository> conversations, Supplier<RunStateTracker> runStates, Clock clock,
        Duration nudgeCooldown, Duration retryCooldown) {
    }

    private record EvalOutcome(int nudgesSent, int retriesTriggered, boolean notifyMaster, String note) {
        static final EvalOutcome QUIET = new EvalOutcome(0, 0, false, "");
    }

    private final Dependencies deps;

    DelegationPatrolEngine(Dependencies deps) {
        this.deps = deps;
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
            SessionDelegation current = deps.delegations().find(item.id()).orElse(null);
            if (current == null || !current.status().active()) {
                continue;
            }
            checked++;
            if (!current.workspace().isBlank()) {
                workspaces.add(current.workspace());
            }
            EvalOutcome outcome = evaluateDelegation(current, stallTimeout, evaluateStall);
            nudges += outcome.nudgesSent();
            retries += outcome.retriesTriggered();
            if (outcome.notifyMaster()) {
                mastersToWake.add(current.masterSessionId());
            }
            if (!outcome.note().isEmpty()) {
                notes.add(outcome.note());
            }
        }

        if (evaluateStall) {
            for (SessionDelegation item : deps.delegations().listAll()) {
                if (DelegationPromptSupport.requiresMasterAttention(item.status())) {
                    mastersToWake.add(item.masterSessionId());
                }
            }
        }

        int wakeups = autoWakeMaster ? wakeAffectedMasters(mastersToWake, notes) : 0;
        return new PatrolSummary(checked, nudges, retries, wakeups, List.copyOf(workspaces), List.copyOf(notes));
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
        Optional<Session> workerOpt = deps.sessions().find(current.workerSessionId());
        Instant now = deps.clock().instant();
        if (workerOpt.isEmpty()) {
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.FAILED, "DELETED", now, null,
                "执行会话已被删除");
            return new EvalOutcome(0, 0, true, current.id() + " 执行会话已删除");
        }
        Session worker = workerOpt.get();
        WorkerSnapshot snap = DelegationPromptSupport.extractWorkerSnapshot(worker, current, deps.sessions(),
            deps.conversations().get(), deps.runStates().get());
        RunStarter runs = deps.runStarter().get();
        boolean runningInMemory = runs != null && runs.activeRun(worker.id()).isPresent();
        SessionStatus realStatus = worker.status();

        if (!runningInMemory && current.status() == SessionDelegationStatus.DISPATCHED && runs != null
            && !runs.queued(worker.id()).isEmpty()) {
            return EvalOutcome.QUIET;
        }
        if (realStatus == SessionStatus.WAITING_APPROVAL) {
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.WAITING_APPROVAL,
                realStatus.name(), snap.lastActivityAt(), snap.resultSummary(), snap.errorDetail());
            return new EvalOutcome(0, 0, true, current.id() + " 等待审批");
        }
        if (runningInMemory || realStatus == SessionStatus.RUNNING) {
            return handleRunningWorker(current, snap, stallTimeout, evaluateStall, now);
        }
        if (realStatus == SessionStatus.COMPLETED) {
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.COMPLETED, realStatus.name(),
                snap.lastActivityAt(), snap.resultSummary(), "");
            return new EvalOutcome(0, 0, true, current.id() + " 已完成");
        }
        if (realStatus == SessionStatus.CANCELLED) {
            String reason = snap.errorDetail().isEmpty() ? "执行会话已取消" : snap.errorDetail();
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.CANCELLED, realStatus.name(),
                snap.lastActivityAt(), snap.resultSummary(), reason);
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
            if (snap.lastActivityAt() != null && snap.lastActivityAt().isAfter(current.updatedAt())) {
                deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING, "RUNNING",
                    snap.lastActivityAt(), snap.resultSummary(), "");
                return EvalOutcome.QUIET;
            }
            return new EvalOutcome(0, 0, true, "");
        }
        SessionDelegation synced = deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.RUNNING,
            "RUNNING", snap.lastActivityAt(), snap.resultSummary(), null);
        if (!evaluateStall || synced.status() != SessionDelegationStatus.RUNNING) {
            return EvalOutcome.QUIET;
        }
        Instant lastActivity = synced.lastActivityAt();
        if (lastActivity == null || lastActivity.plus(stallTimeout).isAfter(now)) {
            return EvalOutcome.QUIET;
        }
        if (synced.nudgeCount() < synced.maxNudges()) {
            Optional<SessionDelegation> nudged = deps.delegations().tryRecordNudge(synced.id(), deps.nudgeCooldown());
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
        deps.delegations().markStalled(synced.id(), reason);
        return new EvalOutcome(0, 0, true, synced.id() + " 标记停滞");
    }

    private EvalOutcome handleInterruptedOrFailedWorker(SessionDelegation current, Session worker, WorkerSnapshot snap,
        Instant now) {
        SessionStatus realStatus = worker.status();
        String baseError = snap.errorDetail().isEmpty() ? "执行会话状态异常：" + realStatus.name() : snap.errorDetail();
        if (!current.autoRetry()) {
            SessionDelegationStatus targetStatus = realStatus == SessionStatus.FAILED ? SessionDelegationStatus.FAILED
                : SessionDelegationStatus.INTERRUPTED;
            deps.delegations().syncWorkerState(current.id(), targetStatus, realStatus.name(), snap.lastActivityAt(),
                snap.resultSummary(), baseError);
            return new EvalOutcome(0, 0, true, current.id() + " " + targetStatus.name());
        }
        if (current.retryCount() >= current.maxRetries()) {
            String exhausted = "已达自动重试上限（" + current.maxRetries() + " 次）：" + baseError;
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.FAILED, realStatus.name(),
                snap.lastActivityAt(), snap.resultSummary(), exhausted);
            return new EvalOutcome(0, 0, true, current.id() + " 重试耗尽转 FAILED");
        }
        SessionDelegation retryReady =
            deps.delegations().syncWorkerState(current.id(), SessionDelegationStatus.INTERRUPTED, realStatus.name(),
                snap.lastActivityAt(), snap.resultSummary(), baseError);
        Optional<SessionDelegation> retried = deps.delegations().tryRecordRetry(retryReady.id(), deps.retryCooldown());
        if (retried.isEmpty()) {
            return EvalOutcome.QUIET;
        }
        try {
            resumeWorkerSession(retried.get());
            return new EvalOutcome(0, 1, false,
                retried.get().id() + " 自动重试 " + retried.get().retryCount() + "/" + retried.get().maxRetries());
        } catch (RuntimeException failure) {
            String msg = "自动重试启动失败：" + safeMessage(failure);
            log.warn("委派 {} 自动重试失败：{}", retried.get().id(), msg);
            deps.delegations().syncWorkerState(retried.get().id(), SessionDelegationStatus.FAILED, "FAILED", now,
                snap.resultSummary(), msg);
            return new EvalOutcome(0, 0, true, retried.get().id() + " 重试启动失败");
        }
    }

    private void resumeWorkerSession(SessionDelegation retried) {
        RunStarter runs = requireRunStarter();
        String workerId = retried.workerSessionId();
        boolean collaborative = !retried.worktreeIsolated();
        Optional<String> claimed = runs.claimRun(workerId, "act", collaborative);
        if (claimed.isPresent()) {
            RunSubmissionService.resume(deps.sessions(), runs, workerId, claimed.get());
            deps.delegations().markDispatched(retried.id(), "RUNNING");
            return;
        }
        String fallbackPrompt = "继续完成上一次被中断的委派任务（" + retried.id() + "：" + retried.title() + "）。";
        boolean queued = runs.enqueueWaitingForWorkspace(workerId,
            new RunStarter.QueuedMessage(fallbackPrompt, List.of(), List.of()))
            || runs.followup(workerId, fallbackPrompt);
        Checks.isTrue(queued, () -> new IllegalStateException("执行会话或工作区忙，无法排入重试任务"));
        deps.delegations().markDispatched(retried.id(), "QUEUED");
    }

    private void sendWatchdogNudge(SessionDelegation nudged, Duration stallTimeout) {
        RunStarter runs = deps.runStarter().get();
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
            Session master = deps.sessions().find(masterId).orElse(null);
            if (master == null || master.archived() || master.status() == SessionStatus.CANCELLED
                || master.status() == SessionStatus.WAITING_APPROVAL) {
                continue;
            }
            List<SessionDelegation> all = deps.delegations().listByMaster(masterId);
            boolean hasNotifiable =
                all.stream().anyMatch(d -> DelegationPromptSupport.requiresMasterAttention(d.status()));
            if (!hasNotifiable) {
                continue;
            }
            String digest = deps.delegations().computeMasterDigest(masterId);
            if (!deps.delegations().canAcquireMasterWakeup(masterId, digest)) {
                continue;
            }
            String summary = DelegationPromptSupport.buildMasterWakeupMessage(master, all, deps.sessions());
            try {
                deliverPrompt(masterId, summary, "", "", true, true);
                deps.delegations().tryAcquireMasterWakeup(masterId, digest);
                wakeups++;
                notes.add("唤醒主会话 " + masterId);
            } catch (RuntimeException e) {
                log.warn("自动唤醒主会话 {} 失败，保留未通知状态待下次巡检补发：{}", masterId, safeMessage(e));
            }
        }
        return wakeups;
    }

    private void startWithOptions(RunStarter runs, String sessionId, String runId, String prompt, String skill,
        String modelProfileId, boolean collaborative) {
        RunStarter.StartOptions opts =
            new RunStarter.StartOptions(List.of(), List.of(), null, skill.isEmpty() ? null : skill, "act",
                collaborative, null, modelProfileId.isEmpty() ? null : modelProfileId, false);
        RunSubmissionService.start(deps.sessions(), runs, sessionId, runId, prompt, opts);
    }

    private RunStarter requireRunStarter() {
        RunStarter runs = deps.runStarter().get();
        Checks.isTrue(runs != null, () -> new IllegalStateException("运行调度服务不可用"));
        return runs;
    }

    static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName()
            : error.getMessage();
    }

    private static final Duration GIT_MERGE_TIMEOUT = Duration.ofSeconds(30);
    private static final int GIT_MAX_OUTPUT_BYTES = 1024 * 1024;
    private static final Map<String, String> GIT_NON_INTERACTIVE_ENV = Map.of("GIT_TERMINAL_PROMPT", "0");

    record WorktreeMergeOutcome(boolean merged, String branch, String targetBranch, String summary,
        List<String> conflictFiles) {
    }

    private record GitExec(int exitCode, String output) {
    }

    static WorktreeMergeOutcome mergeWorktreeBranch(Path masterWorkspace, Path workerWorkspace, String delegationId) {
        Path masterTop = resolveGitTopLevel(masterWorkspace, "主工作区");
        Path workerTop = resolveGitTopLevel(workerWorkspace, "子会话工作区");
        Checks.isTrue(!workerTop.equals(masterTop), () -> new IllegalArgumentException("子会话工作区与主工作区相同，不是独立 worktree"));
        Path workerGitFile = workerTop.resolve(".git");
        Checks.isTrue(Files.isRegularFile(workerGitFile, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("子会话工作区缺少有效的 Git worktree 指针文件"));
        Path masterCommon = resolveGitCommonDir(masterTop);
        Path workerCommon = resolveGitCommonDir(workerTop);
        Checks.isTrue(masterCommon.equals(workerCommon), () -> new IllegalArgumentException("子会话工作区不属于主工作区关联的 Git 仓库"));

        String workerBranch = requireNamedBranch(workerTop, "子会话 worktree");
        String targetBranch = requireNamedBranch(masterTop, "主工作区");
        Checks.isTrue(!workerBranch.equals(targetBranch),
            () -> new IllegalStateException("子会话分支与主工作区目标分支相同（" + targetBranch + "），无需合并"));
        ensureWorkerCleanForMerge(workerTop);
        ensureMasterCleanForMerge(masterTop, workerBranch);

        List<String> mergeCmd = buildMergeCommand(masterTop, delegationId, workerBranch, targetBranch);
        GitExec mergeRes = runGit(masterTop, mergeCmd);
        if (mergeRes.exitCode() == 0) {
            String summary = summarizeSuccessfulMerge(masterTop, workerBranch, targetBranch, mergeRes.output());
            return new WorktreeMergeOutcome(true, workerBranch, targetBranch, summary, List.of());
        }
        List<String> conflictFiles = collectUnmergedFiles(masterTop);
        boolean mergeInProgress =
            runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).exitCode() == 0;
        if (mergeInProgress || !conflictFiles.isEmpty()) {
            abortMergeCleanly(masterTop);
            String summary = "合并分支 " + workerBranch + " 至 " + targetBranch + " 存在 " + conflictFiles.size()
                + " 个冲突文件，已自动执行 git merge --abort 恢复主工作区干净状态";
            return new WorktreeMergeOutcome(false, workerBranch, targetBranch, summary, conflictFiles);
        }
        throw new IllegalStateException("合并分支失败：" + firstGitError(mergeRes.output(), "git merge 失败"));
    }

    private static Path resolveGitTopLevel(Path dir, String label) {
        Checks.isTrue(dir != null && Files.isDirectory(dir), () -> new IllegalArgumentException(label + "目录不存在"));
        GitExec res = runGit(dir, List.of("rev-parse", "--show-toplevel"));
        Checks.isTrue(res.exitCode() == 0 && !res.output().isBlank(),
            () -> new IllegalArgumentException(label + "不是有效的 Git 仓库"));
        return normalizeRealPath(Path.of(res.output().strip()));
    }

    private static Path resolveGitCommonDir(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("rev-parse", "--git-common-dir"));
        Checks.isTrue(res.exitCode() == 0 && !res.output().isBlank(),
            () -> new IllegalArgumentException("无法解析 Git 仓库共享元数据目录"));
        Path raw = Path.of(res.output().strip());
        return normalizeRealPath(raw.isAbsolute() ? raw : repoTop.resolve(raw));
    }

    private static String requireNamedBranch(Path repoTop, String label) {
        GitExec sym = runGit(repoTop, List.of("symbolic-ref", "--short", "-q", "HEAD"));
        String branch = sym.exitCode() == 0 ? sym.output().strip() : "";
        Checks.isTrue(
            !branch.isEmpty() && !branch.startsWith("-")
                && runGit(repoTop, List.of("check-ref-format", "--branch", branch)).exitCode() == 0,
            () -> new IllegalStateException(label + "当前未位于有效具名分支（可能是游离 HEAD），无法合并"));
        return branch;
    }

    private static void ensureWorkerCleanForMerge(Path workerTop) {
        GitExec tracked = runGit(workerTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.exitCode() == 0 && tracked.output().isBlank(),
            () -> new IllegalStateException("子会话工作树存在未提交改动，请先提交后再合并分支"));
        List<String> untracked = listNonPilotUntracked(workerTop);
        Checks.isTrue(untracked.isEmpty(),
            () -> new IllegalStateException("子会话工作树存在未跟踪文件（" + String.join(", ", untracked) + "），请先提交或清理后再合并"));
    }

    private static void ensureMasterCleanForMerge(Path masterTop, String workerBranch) {
        Checks.isTrue(runGit(masterTop, List.of("rev-parse", "--verify", "-q", "MERGE_HEAD")).exitCode() != 0,
            () -> new IllegalStateException("主工作区存在未完成的合并操作，请先处理后再合并"));
        GitExec tracked = runGit(masterTop, List.of("status", "--porcelain", "--untracked-files=no"));
        Checks.isTrue(tracked.exitCode() == 0 && tracked.output().isBlank(),
            () -> new IllegalStateException("主工作区存在未提交改动，请先提交或暂存后再合并子会话分支"));
        List<String> untracked = listNonPilotUntracked(masterTop);
        if (untracked.isEmpty()) {
            return;
        }
        GitExec incoming = runGit(masterTop, List.of("diff", "--name-only", "-z", "HEAD..." + workerBranch));
        if (incoming.exitCode() != 0 || incoming.output().isBlank()) {
            return;
        }
        Set<String> incomingFiles =
            new LinkedHashSet<>(Arrays.stream(incoming.output().split("\u0000")).filter(s -> !s.isEmpty()).toList());
        List<String> colliding = untracked.stream().filter(incomingFiles::contains).toList();
        Checks.isTrue(colliding.isEmpty(),
            () -> new IllegalStateException("主工作区存在与子会话分支冲突的未跟踪文件（" + String.join(", ", colliding) + "），请先清理后再合并"));
    }

    private static List<String> listNonPilotUntracked(Path repoTop) {
        GitExec res = runGit(repoTop, List.of("ls-files", "--others", "--exclude-standard", "-z"));
        if (res.exitCode() != 0 || res.output().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(res.output().split("\u0000"))
            .filter(p -> !p.isEmpty() && !p.equals(".pilot") && !p.startsWith(".pilot/")).toList();
    }

    private static List<String> buildMergeCommand(Path masterTop, String delegationId, String workerBranch,
        String targetBranch) {
        List<String> cmd = new ArrayList<>();
        if (runGit(masterTop, List.of("config", "--get", "user.name")).output().isBlank()) {
            String fallbackName = resolveFallbackAuthor(masterTop, "%an", System.getProperty("user.name", "local"));
            cmd.addAll(List.of("-c", "user.name=" + fallbackName));
        }
        if (runGit(masterTop, List.of("config", "--get", "user.email")).output().isBlank()) {
            String osUser = System.getProperty("user.name", "local").replaceAll("\\s+", "");
            String fallbackEmail =
                resolveFallbackAuthor(masterTop, "%ae", (osUser.isBlank() ? "local" : osUser) + "@localhost");
            cmd.addAll(List.of("-c", "user.email=" + fallbackEmail));
        }
        cmd.addAll(List.of("merge", "--no-ff", "-m",
            "Merge delegation " + delegationId + " (" + workerBranch + ") into " + targetBranch, "--", workerBranch));
        return cmd;
    }

    private static String resolveFallbackAuthor(Path repoTop, String format, String defaultValue) {
        GitExec head = runGit(repoTop, List.of("log", "-1", "--format=" + format));
        if (head.exitCode() == 0 && !head.output().isBlank()) {
            return head.output().strip();
        }
        return defaultValue.isBlank() ? "local" : defaultValue.strip();
    }

    private static String summarizeSuccessfulMerge(Path masterTop, String workerBranch, String targetBranch,
        String output) {
        if (output.contains("Already up to date") || output.contains("Already up-to-date")) {
            return "分支 " + workerBranch + " 已全部包含在 " + targetBranch + " 中，无需新增合并提交";
        }
        String shortSha = runGit(masterTop, List.of("rev-parse", "--short", "HEAD")).output().strip();
        GitExec changed = runGit(masterTop, List.of("diff", "--name-only", "-z", "HEAD^1", "HEAD"));
        long count = changed.exitCode() == 0 && !changed.output().isEmpty()
            ? Arrays.stream(changed.output().split("\u0000")).filter(s -> !s.isEmpty()).count() : 0L;
        return "已将分支 " + workerBranch + " 安全合并至 " + targetBranch + "（提交 " + shortSha + "，变更 " + count + " 个文件）";
    }

    private static List<String> collectUnmergedFiles(Path masterTop) {
        GitExec diff = runGit(masterTop, List.of("diff", "--name-only", "--diff-filter=U", "-z"));
        if (diff.exitCode() != 0 || diff.output().isEmpty()) {
            return List.of();
        }
        return Arrays.stream(diff.output().split("\u0000")).filter(s -> !s.isEmpty()).distinct().sorted().toList();
    }

    private static void abortMergeCleanly(Path masterTop) {
        GitExec aborted = runGit(masterTop, List.of("merge", "--abort"));
        if (aborted.exitCode() != 0) {
            log.warn("git merge --abort 返回非零退出码 {}，尝试 git reset --merge 兜底恢复：{}", aborted.exitCode(),
                aborted.output().strip());
            runGit(masterTop, List.of("reset", "--merge"));
        }
    }

    private static Path normalizeRealPath(Path path) {
        try {
            return path.toAbsolutePath().normalize().toRealPath();
        } catch (IOException e) {
            log.debug("解析路径真实地址失败，回退标准化路径：{}", e.getMessage());
            return path.toAbsolutePath().normalize();
        }
    }

    private static String firstGitError(String output, String fallback) {
        if (output == null || output.isBlank()) {
            return fallback;
        }
        List<String> lines = output.lines().map(String::strip).filter(l -> !l.isEmpty()).limit(3).toList();
        return lines.isEmpty() ? fallback : String.join("；", lines);
    }

    private static GitExec runGit(Path workingDir, List<String> gitArgs) {
        List<String> cmd = new ArrayList<>(gitArgs.size() + 3);
        cmd.add("git");
        cmd.add("-c");
        cmd.add("core.quotePath=false");
        cmd.addAll(gitArgs);
        ProcessBuilder builder = new ProcessBuilder(cmd).directory(workingDir.toFile());
        builder.environment().putAll(GIT_NON_INTERACTIVE_ENV);
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureUtf8(builder, GIT_MERGE_TIMEOUT, GIT_MAX_OUTPUT_BYTES);
            return new GitExec(captured.exitCode(), captured.output());
        } catch (TimeoutException e) {
            return new GitExec(-1, "git 操作超时");
        } catch (IOException e) {
            return new GitExec(-1, safeMessage(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GitExec(-1, "git 操作被中断");
        }
    }
}
