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
 * 派发前准备好接任务的会话，收回时核对产出，独立工作树完成后还可以合并回主目录。
 * 要查派发失败时哪些资源会被删掉，先看 {@link #cleanupUnusedWorker}。
 */
@Slf4j
class DelegationLifecycleSupport {

    /** 记住接任务的是谁，哪些资源是刚建的，派发失败时只清理新建的部分。 */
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
    private final Supplier<RunStarter> runStarter; // 合并前确认执行会话已经停下
    private final Supplier<ConversationRepository> conversations; // 事件缺摘要时从对话补一份
    private final Supplier<RunStateTracker> runStates; // 查最近一次有进展的时间
    private final Supplier<GitWorktrees> worktrees; // 按需创建或清理独立工作树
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

    /** 发起方必须是存在的正式会话，侧边对话不能再向外派任务。 */
    Session requireNonSideMaster(String masterSessionId) {
        Session master = sessions.find(masterSessionId)
            .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null, null,
                "没有这个主会话：" + masterSessionId));
        Checks.isTrue(!master.isSide(), () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED,
            master.id(), null, "侧边对话不能作为主会话派发多会话任务"));
        return master;
    }

    /** 找到承接工作的会话，同时记下这次是否新建了会话和工作目录。 */
    WorkerTarget resolveOrCreateWorker(Session master, DispatchRequest request) {
        // 点名已有会话就沿用它的工作区，不额外创建隔离目录。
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

        // 先检查委派层数和还在执行的数量，超过上限就别再创建空会话。
        Checks.isTrue(delegations.delegationDepth(master.id()) < SessionDelegationService.MAX_DELEGATION_DEPTH,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "已达到最大委派层级上限（" + SessionDelegationService.MAX_DELEGATION_DEPTH + "），禁止继续向下委派"));
        long activeCount = delegations.listByMaster(master.id()).stream().filter(d -> d.status().active()).count();
        Checks.isTrue(activeCount < SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER,
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "主会话活跃委派数已达上限（" + SessionDelegationService.MAX_ACTIVE_DELEGATIONS_PER_MASTER + "）"));

        // 要隔离改动时先建工作树，新会话从创建起就指向独立目录。
        GitWorktrees.Created created = request.isolatedWorktree() ? createIsolatedWorktree(master) : null;
        boolean isolated = created != null;
        String targetWorkspace = isolated ? created.path() : master.workspace();
        Path createdWorktree = isolated ? Path.of(created.path()) : null;
        String workerTitle = DelegationPromptSupport.deriveSessionTitle(request.title(), request.objective());
        Session worker = sessions.createSession(workerTitle, targetWorkspace, master.projectId(), false, null);
        return new WorkerTarget(worker, Copies.trimmed(targetWorkspace), isolated, true, createdWorktree);
    }

    /** 独立工作树从主仓库当前提交开始，主目录里没提交的修改不会自动带过去。 */
    private GitWorktrees.Created createIsolatedWorktree(Session master) {
        GitWorktrees wt = worktrees.get();
        Checks.isTrue(wt != null && master.workspace() != null && !master.workspace().isBlank(),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "无法启用隔离 worktree：主会话未绑定工作区或工作树服务不可用"));
        Path repoPath = Path.of(master.workspace());
        Checks.isTrue(wt.isGitRepository(repoPath),
            () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, master.id(), null,
                "当前工作区不是 Git 仓库，无法启用隔离 worktree：" + master.workspace()));
        return wt.create(repoPath, "HEAD");
    }

    /** 执行会话准备好了才登记委派关系，登记不成就清理这次新增的资源。 */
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

    /** 指定编号时只取那一项，省略编号则收集当前主会话派出的全部任务。 */
    CollectResult collect(String masterSessionId, String delegationIdOrNull) {
        Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        List<SessionDelegation> targets;
        if (delegationIdOrNull != null && !delegationIdOrNull.isBlank()) {
            SessionDelegation found = delegations.find(delegationIdOrNull.strip())
                .orElseThrow(() -> new CoordinationRefusedException(CoordinationRefusedException.NOT_FOUND, null,
                    delegationIdOrNull, "没有这个委派记录：" + delegationIdOrNull));
            // 知道委派编号也不能跨主会话读取别人的报告。
            Checks.isTrue(masterSessionId.equals(found.masterSessionId()),
                () -> new CoordinationRefusedException(CoordinationRefusedException.DENIED, found.masterSessionId(),
                    found.id(), "只有主会话可以查看该委派详情：" + found.masterSessionId()));
            targets = List.of(found);
        } else {
            targets = delegations.listByMaster(masterSessionId);
        }
        // 逐项补上最新产出和验证情况，不能只看派发时保存的记录。
        List<DelegationReport> reports = new ArrayList<>(targets.size());
        for (SessionDelegation item : targets) {
            reports.add(buildReport(item));
        }
        return new CollectResult(masterSessionId, List.copyOf(reports));
    }

    /** 把已完成的隔离分支合回主工作区，防止两次请求把同一份改动重复合并。 */
    MergeResult merge(String masterSessionId, String delegationId, WorkspaceEventPublisher publisher) {
        String cleanMaster = Checks.isNotBlank(masterSessionId, "masterSessionId 不能为空");
        String cleanDelegation = Checks.isNotBlank(delegationId, "delegationId 不能为空");
        // 先拿锁再读状态，前一个请求可能刚刚合并完。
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

            // 委派显示完成时执行会话可能还在收尾，再确认它已经退出。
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
            // Git 确实合并成功才写回已合并，冲突时保留记录供后续处理。
            SessionDelegation latest = outcome.isMerged() ? delegations.markMerged(cleanMaster, current.id())
                : delegations.find(current.id()).orElse(current);
            publishMergeAuditEvent(publisher, latest, outcome);
            return new MergeResult(outcome.isMerged(), outcome.getBranch(), outcome.getTargetBranch(),
                outcome.getSummary(), outcome.getConflictFiles(), toView(latest));
        } finally {
            mergeLock.unlock();
        }
    }

    /** 展示时现查两个会话的标题，改过名字也能在委派列表里看见。 */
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

    /** 派发没成功时只删除这次新建的资源，用户指定的已有会话必须保留。 */
    private void cleanupUnusedWorker(WorkerTarget target) {
        if (!target.isNewlyCreated()) {
            return;
        }
        try {
            sessions.delete(target.getWorker().id());
        } catch (RuntimeException e) {
            log.debug("回滚未生效的委派会话 {} 失败：{}", target.getWorker().id(), e.getMessage());
        }
        // 清理会话失败也继续尝试清理单独建的工作树。
        GitWorktrees wt = worktrees.get();
        if (target.getCreatedWorktree() == null || wt == null) return;
        try {
            wt.remove(target.getCreatedWorktree(), true);
        } catch (RuntimeException e) {
            log.debug("回滚未生效的隔离 worktree {} 失败：{}", target.getCreatedWorktree(), e.getMessage());
        }
    }

    /** 从实际执行情况补全报告，执行会话已删除时至少保留原有摘要。 */
    private DelegationReport buildReport(SessionDelegation item) {
        Session worker = sessions.find(item.workerSessionId()).orElse(null);
        if (worker == null) {
            return new DelegationReport(toView(item), "DELETED", item.resultSummary(), 0, List.of(), "failed",
                List.of());
        }
        WorkerSnapshot snap =
            DelegationPromptSupport.extractWorkerSnapshot(worker, item, sessions, conversations.get(), runStates.get());
        SessionDelegation latest = item;
        // 收集结果可能早于下一次巡检，只给仍在执行的委派补记新状态。
        if (item.status().active()) {
            SessionDelegationStatus mapped = mapPassiveStatus(item.status(), worker.status());
            latest = delegations.syncWorkerState(item.id(), mapped, worker.status().name(), snap.getLastActivityAt(),
                snap.getResultSummary().isEmpty() ? null : snap.getResultSummary(),
                snap.getErrorDetail().isEmpty() ? null : snap.getErrorDetail());
        }
        // 新一轮暂时没有摘要时，仍然可以查看之前记录的产出。
        String summary = snap.getResultSummary().isEmpty() ? latest.resultSummary() : snap.getResultSummary();
        return new DelegationReport(toView(latest), worker.status().name(), summary, snap.getChangedFiles().size(),
            snap.getChangedFiles(), snap.getVerificationStatus(), snap.getChecks());
    }

    /** 无论合并成功还是遇到冲突，都让主会话能追溯这次操作。 */
    private void publishMergeAuditEvent(WorkspaceEventPublisher publisher, SessionDelegation delegation,
        WorktreeMergeOutcome outcome) {
        if (publisher == null) {
            return;
        }
        String action = outcome.isMerged() ? "merged" : "merge_conflict";
        String subject = outcome.isMerged() ? "合并委派分支 " + outcome.getBranch() + " → " + outcome.getTargetBranch()
            : "合并委派分支冲突并已回滚 " + outcome.getBranch() + " → " + outcome.getTargetBranch();
        // 通知里只带分支方向和冲突数量，完整文件清单随合并结果返回。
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

    /** 看到会话仍在运行不代表它已经恢复进展，是否解除停滞交给巡检判断。 */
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
