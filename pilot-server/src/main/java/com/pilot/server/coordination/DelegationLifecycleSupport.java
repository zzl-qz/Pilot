package com.pilot.server.coordination;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import com.pilot.core.coordination.CoordinationRefusedException;
import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationService;
import com.pilot.core.coordination.SessionDelegationService.CreateCommand;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.coordination.WorkspaceEventType;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.coordination.DelegationPromptSupport.WorkerSnapshot;
import com.pilot.server.coordination.DelegationWorktreeMerger.WorktreeMergeOutcome;
import com.pilot.server.coordination.SessionDelegationOrchestrator.CollectResult;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationReport;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DelegationView;
import com.pilot.server.coordination.SessionDelegationOrchestrator.DispatchRequest;
import com.pilot.server.coordination.SessionDelegationOrchestrator.MergeResult;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunStateTracker;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 多会话委派的执行会话准备、结果收集组装与 worktree 合并编排协作者（包内专用）。
 */
@Slf4j
class DelegationLifecycleSupport {

    /** 派发目标会话与新建 worktree 回滚上下文。 */
    @Getter
    static class WorkerTarget {
        private final Session worker; // 执行子会话
        private final String workspace; // 执行工作区路径
        private final boolean worktreeIsolated; // 是否启用独立隔离 worktree
        private final boolean newlyCreated; // 是否为本次派发新建的会话
        private final Path createdWorktree; // 本次新建的 worktree 路径（失败时回滚）

        WorkerTarget(Session worker, String workspace, boolean worktreeIsolated, boolean newlyCreated,
            Path createdWorktree) {
            this.worker = worker;
            this.workspace = workspace;
            this.worktreeIsolated = worktreeIsolated;
            this.newlyCreated = newlyCreated;
            this.createdWorktree = createdWorktree;
        }
    }

    private final SessionDelegationService delegations; // 委派状态领域服务
    private final SessionService sessions; // 会话服务
    private final Supplier<RunStarter> runStarter; // 运行启停服务供给器
    private final Supplier<ConversationRepository> conversations; // 对话仓储供给器
    private final Supplier<RunStateTracker> runStates; // 运行检查点追踪供给器
    private final Supplier<GitWorktrees> worktrees; // Git worktree 服务供给器
    private final ReentrantLock mergeLock = new ReentrantLock(); // worktree 合并互斥锁

    DelegationLifecycleSupport(SessionDelegationService delegations, SessionService sessions,
        Supplier<RunStarter> runStarter, Supplier<ConversationRepository> conversations,
        Supplier<RunStateTracker> runStates, Supplier<GitWorktrees> worktrees) {
        this.delegations = Checks.isNotNull(delegations, "delegations 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
        this.runStates = Checks.isNotNull(runStates, "runStates 不能为空");
        this.worktrees = Checks.isNotNull(worktrees, "worktrees 不能为空");
    }

    Session requireNonSideMaster(String masterSessionId) {
        Session master = sessions.find(masterSessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个主会话：" + masterSessionId));
        Checks.isTrue(!master.isSide(), () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED,
            master.id(), null, "侧边对话不能作为主会话派发多会话任务"));
        return master;
    }

    WorkerTarget resolveOrCreateWorker(Session master, DispatchRequest request) {
        if (!request.workerSessionId().isEmpty()) {
            Session existing = sessions.find(request.workerSessionId())
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                    "没有这个目标执行会话：" + request.workerSessionId()));
            Checks.isTrue(!existing.isSide(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, existing.id(), null,
                    "不能向侧边对话派发多会话任务"));
            String workspace = Copies.firstNonBlank(existing.workspace(), master.workspace());
            return new WorkerTarget(existing, workspace, false, false, null);
        }

        Checks.isTrue(delegations.delegationDepth(master.id()) < SessionDelegationService.MAX_DELEGATION_DEPTH,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "已达到最大委派层级上限（" + SessionDelegationService.MAX_DELEGATION_DEPTH + "），禁止继续向下委派"));
        long activeCount = delegations.listByMaster(master.id()).stream().filter(d -> d.status().active()).count();
        Checks.isTrue(activeCount < SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "主会话活跃委派数已达上限（" + SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER + "）"));

        String targetWorkspace = master.workspace();
        Path createdWorktree = null;
        boolean isolated = false;
        if (request.isolatedWorktree()) {
            GitWorktrees wt = worktrees.get();
            Checks.isTrue(wt != null && master.workspace() != null && !master.workspace().isBlank(),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                    "无法启用隔离 worktree：主会话未绑定工作区或工作树服务不可用"));
            Path repoPath = Path.of(master.workspace());
            Checks.isTrue(wt.isGitRepository(repoPath),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                    "当前工作区不是 Git 仓库，无法启用隔离 worktree：" + master.workspace()));
            GitWorktrees.Created created = wt.create(repoPath, "HEAD");
            targetWorkspace = created.path();
            createdWorktree = Path.of(created.path());
            isolated = true;
        }
        String workerTitle = DelegationPromptSupport.deriveSessionTitle(request.title(), request.objective());
        Session worker = sessions.createSession(workerTitle, targetWorkspace, master.projectId(), false, null);
        return new WorkerTarget(worker, Copies.trimmed(targetWorkspace), isolated, true, createdWorktree);
    }

    SessionDelegation createDelegationSafely(Session master, WorkerTarget target, DispatchRequest request) {
        try {
            CreateCommand cmd = new CreateCommand(master.id(), target.getWorker().id(), request.title(),
                request.objective(), request.acceptanceCriteria(), target.getWorkspace(), target.isWorktreeIsolated(),
                request.autoRetry(), request.resolvedMaxRetries(), request.resolvedMaxNudges());
            return delegations.createDelegation(cmd);
        } catch (RuntimeException failure) {
            cleanupUnusedWorker(target);
            throw failure;
        }
    }

    CollectResult collect(String masterSessionId, String delegationIdOrNull) {
        Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        List<SessionDelegation> targets;
        if (delegationIdOrNull != null && !delegationIdOrNull.isBlank()) {
            SessionDelegation found = delegations.find(delegationIdOrNull.strip())
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                    delegationIdOrNull, "没有这个委派记录：" + delegationIdOrNull));
            Checks.isTrue(masterSessionId.equals(found.masterSessionId()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, found.masterSessionId(),
                    found.id(), "只有主会话可以查看该委派详情：" + found.masterSessionId()));
            targets = List.of(found);
        } else {
            targets = delegations.listByMaster(masterSessionId);
        }
        List<DelegationReport> reports = new ArrayList<>(targets.size());
        for (SessionDelegation item : targets) {
            reports.add(buildReport(item));
        }
        return new CollectResult(masterSessionId, List.copyOf(reports));
    }

    MergeResult merge(String masterSessionId, String delegationId, WorkspaceEventPublisher publisher) {
        String cleanMaster = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        String cleanDelegation = Checks.isNotBlank(delegationId, "delegationId 不能为空");
        mergeLock.lock();
        try {
            SessionDelegation current = delegations.find(cleanDelegation)
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                    cleanDelegation, "没有这个委派记录：" + cleanDelegation));
            Checks.isTrue(cleanMaster.equals(current.masterSessionId()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, current.masterSessionId(),
                    current.id(), "只有主会话可以合并该委派分支：" + current.masterSessionId()));
            Checks.isTrue(current.worktreeIsolated(),
                () -> new IllegalArgumentException("该委派未启用独立 worktree 隔离，无法执行分支合并"));
            Checks.isTrue(!current.worktreeMerged(), () -> new IllegalStateException("该委派分支已合并，无需重复操作"));
            Checks.isTrue(current.status() == SessionDelegationStatus.COMPLETED,
                () -> new IllegalStateException("只有已完成（COMPLETED）的委派才允许合并分支，当前状态：" + current.status()));

            RunStarter runs = runStarter.get();
            Checks.isTrue(runs == null || runs.activeRun(current.workerSessionId()).isEmpty(),
                () -> new IllegalStateException("子会话仍在运行中，请等待结束后再合并分支"));

            Session master = sessions.find(cleanMaster)
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                    "没有这个主会话：" + cleanMaster));
            Checks.isTrue(master.workspace() != null && !master.workspace().isBlank(),
                () -> new IllegalArgumentException("主会话未绑定工作区，无法执行分支合并"));
            Checks.isTrue(current.workspace() != null && !current.workspace().isBlank(),
                () -> new IllegalArgumentException("委派记录缺少有效 worktree 工作区路径"));

            WorktreeMergeOutcome outcome = DelegationWorktreeMerger.mergeWorktreeBranch(Path.of(master.workspace()),
                Path.of(current.workspace()), current.id());
            SessionDelegation latest = outcome.isMerged() ? delegations.markMerged(cleanMaster, current.id())
                : delegations.find(current.id()).orElse(current);
            publishMergeAuditEvent(publisher, latest, outcome);
            return new MergeResult(outcome.isMerged(), outcome.getBranch(), outcome.getTargetBranch(),
                outcome.getSummary(), outcome.getConflictFiles(), toView(latest));
        } finally {
            mergeLock.unlock();
        }
    }

    DelegationView toView(SessionDelegation item) {
        String masterTitle = sessions.find(item.masterSessionId()).map(Session::title).orElse(null);
        String workerTitle = sessions.find(item.workerSessionId()).map(Session::title).orElse(null);
        return new DelegationView(item.id(), item.masterSessionId(), masterTitle, item.workerSessionId(), workerTitle,
            item.title(), item.objective(), blankToNull(item.acceptanceCriteria()), item.workspace(),
            item.worktreeIsolated(), item.worktreeMerged(), formatInstant(item.mergedAt()), item.status(),
            item.autoRetry(), item.retryCount(), item.maxRetries(), item.nudgeCount(), item.maxNudges(),
            blankToNull(item.resultSummary()), blankToNull(item.errorDetail()), formatInstant(item.lastActivityAt()),
            formatInstant(item.createdAt()), formatInstant(item.updatedAt()), formatInstant(item.completedAt()));
    }

    private void cleanupUnusedWorker(WorkerTarget target) {
        if (!target.isNewlyCreated()) {
            return;
        }
        try {
            sessions.delete(target.getWorker().id());
        } catch (RuntimeException e) {
            log.debug("回滚未生效的委派会话 {} 失败：{}", target.getWorker().id(), e.getMessage());
        }
        GitWorktrees wt = worktrees.get();
        if (target.getCreatedWorktree() != null && wt != null) {
            try {
                wt.remove(target.getCreatedWorktree(), true);
            } catch (RuntimeException e) {
                log.debug("回滚未生效的隔离 worktree {} 失败：{}", target.getCreatedWorktree(), e.getMessage());
            }
        }
    }

    private DelegationReport buildReport(SessionDelegation item) {
        Session worker = sessions.find(item.workerSessionId()).orElse(null);
        if (worker == null) {
            return new DelegationReport(toView(item), "DELETED", item.resultSummary(), 0, List.of(), "failed",
                List.of());
        }
        WorkerSnapshot snap =
            DelegationPromptSupport.extractWorkerSnapshot(worker, item, sessions, conversations.get(), runStates.get());
        SessionDelegation latest = item;
        if (item.status().active()) {
            SessionDelegationStatus mapped = mapPassiveStatus(item.status(), worker.status());
            latest = delegations.syncWorkerState(item.id(), mapped, worker.status().name(), snap.getLastActivityAt(),
                snap.getResultSummary().isEmpty() ? null : snap.getResultSummary(),
                snap.getErrorDetail().isEmpty() ? null : snap.getErrorDetail());
        }
        String summary = snap.getResultSummary().isEmpty() ? latest.resultSummary() : snap.getResultSummary();
        return new DelegationReport(toView(latest), worker.status().name(), summary, snap.getChangedFiles().size(),
            snap.getChangedFiles(), snap.getVerificationStatus(), snap.getChecks());
    }

    private void publishMergeAuditEvent(WorkspaceEventPublisher publisher, SessionDelegation delegation,
        WorktreeMergeOutcome outcome) {
        if (publisher == null) {
            return;
        }
        String action = outcome.isMerged() ? "merged" : "merge_conflict";
        String subject = outcome.isMerged() ? "合并委派分支 " + outcome.getBranch() + " → " + outcome.getTargetBranch()
            : "合并委派分支冲突并已回滚 " + outcome.getBranch() + " → " + outcome.getTargetBranch();
        Map<String, String> details = Map.of("delegationId", delegation.id(), "workerSessionId",
            delegation.workerSessionId(), "action", action, "branch", outcome.getBranch(), "targetBranch",
            outcome.getTargetBranch(), "conflictCount", Integer.toString(outcome.getConflictFiles().size()));
        try {
            publisher.publish(new WorkspaceEventDraft(WorkspaceEventType.DELEGATION_UPDATED, delegation.projectId(),
                delegation.masterSessionId(), delegation.workspace(), subject, details));
        } catch (RuntimeException e) {
            log.debug("发布委派分支合并审计事件失败：{}", e.getMessage());
        }
    }

    private static SessionDelegationStatus mapPassiveStatus(SessionDelegationStatus current, SessionStatus worker) {
        return switch (worker) {
            case COMPLETED -> SessionDelegationStatus.COMPLETED;
            case CANCELLED -> SessionDelegationStatus.CANCELLED;
            case WAITING_APPROVAL -> SessionDelegationStatus.WAITING_APPROVAL;
            case RUNNING -> current == SessionDelegationStatus.STALLED ? current : SessionDelegationStatus.RUNNING;
            default -> current;
        };
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text;
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
