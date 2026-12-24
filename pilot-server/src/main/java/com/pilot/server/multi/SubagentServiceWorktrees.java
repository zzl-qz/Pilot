package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentPolicySupport.buildScope;
import static com.pilot.server.multi.SubagentPolicySupport.isRecoverableNonWorktreeError;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.ExecutionPlan;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentService.MergeResult;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.tool.WorkspaceToolFactory;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 子代理 Git Worktree 生命周期与三方合入协作者：负责派生/续跑时的工作区分配与降级、
 * 执行收口时的空分支回收与差异预览报告、三方合入范围守卫以及显式丢弃清理。
 */
@Slf4j
class SubagentServiceWorktrees {

    private static final int MAX_WORKTREE_PREVIEW_CHARS = 4_000; // 反馈给父代理的 Worktree Diff 预览最大字符数

    private final SessionService sessions; // 可选会话服务（同步更新子会话工作区目录）
    private final JdbcSubagentStore store; // 子代理持久化存储
    private final WorkspaceToolFactory toolFactory; // 工作区路径规范化解析器
    private final SubagentServiceRegistry registry; // 在途状态与共享写锁注册表
    private volatile GitWorktrees worktrees; // 可选 Git Worktree 管理器

    SubagentServiceWorktrees(SessionService sessions, JdbcSubagentStore store, WorkspaceToolFactory toolFactory,
        SubagentServiceRegistry registry, GitWorktrees worktrees) {
        this.sessions = sessions;
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.worktrees = worktrees;
    }

    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    /** 为新派生子代理准备写隔离工作区：优先创建独立 Worktree，不可用时按规则降级并申请共享写锁。 */
    WorkspaceAllocation allocateForSpawn(RunContext ctx, String mode, String initialIsolation, String agentId,
        List<String> ownedPaths) {
        if (!"write".equals(mode) || !"worktree".equals(initialIsolation)) {
            return finishWriteAllocation(ctx, mode, initialIsolation, agentId, ownedPaths, null, "", "");
        }
        Path base = toolFactory.resolve(ctx.workspace());
        if (worktrees == null || !worktrees.isGitRepository(base)) {
            return finishWriteAllocation(ctx, mode, "none", agentId, ownedPaths, null, "",
                "当前目录不是 Git 仓库，已自动降级为主工作区安全写入模式（受快照与路径范围保护）。");
        }
        return createSpawnWorktree(ctx, mode, agentId, ownedPaths, base);
    }

    /** 新工作树带上父目录未提交的改动，让子代理从当前代码开始。 */
    private WorkspaceAllocation createSpawnWorktree(RunContext ctx, String mode, String agentId,
        List<String> ownedPaths, Path base) {
        try {
            GitWorktrees.Created created = worktrees.create(base, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
            return finishWriteAllocation(ctx, mode, "worktree", agentId, ownedPaths, Path.of(created.path()),
                created.worktreeBranch(), "");
        } catch (RuntimeException failure) {
            String reason = failure.getMessage() == null ? "无法创建独立 Worktree" : failure.getMessage();
            // 只对仓库尚未初始化等已知情况改用主目录，其他创建失败直接报错。
            if (!isRecoverableNonWorktreeError(reason)) return WorkspaceAllocation.error(reason + "。未修改父工作区。");
            return finishWriteAllocation(ctx, mode, "none", agentId, ownedPaths, null, "",
                "当前仓库暂无法创建 Worktree（" + reason + "），已自动降级为主工作区安全写入模式。");
        }
    }

    /** 为续跑子代理复用或重建 Worktree；非隔离写模式重新获取主工作区共享写锁。 */
    WorkspaceAllocation allocateForResume(RunContext ctx, SubagentRecord existing, String agentId) {
        if (!"write".equals(existing.mode()) || !"worktree".equals(existing.isolation())) {
            return finishWriteAllocation(ctx, existing.mode(), existing.isolation(), agentId, existing.ownedPaths(),
                null, existing.worktreeBranch(), "");
        }
        // 原目录里可能还有没合入的改动，能接着用就别新建。
        if (!existing.worktreePath().isEmpty() && Files.isDirectory(Path.of(existing.worktreePath()))) {
            return finishWriteAllocation(ctx, existing.mode(), existing.isolation(), agentId, existing.ownedPaths(),
                Path.of(existing.worktreePath()), existing.worktreeBranch(), "");
        }
        // 旧目录已被清理，重新看父工作区是否还能创建工作树。
        Path base = toolFactory.resolve(ctx.workspace());
        if (worktrees == null || !worktrees.isGitRepository(base)) {
            return finishWriteAllocation(ctx, existing.mode(), "none", agentId, existing.ownedPaths(), null, "",
                "当前目录不是 Git 仓库，续跑已自动降级为主工作区安全写入模式。");
        }
        return recreateResumeWorktree(ctx, existing, agentId, base);
    }

    /** 重建目录后一起更新子会话的工作路径，避免后续消息仍指向已删除的目录。 */
    private WorkspaceAllocation recreateResumeWorktree(RunContext ctx, SubagentRecord existing, String agentId,
        Path base) {
        try {
            GitWorktrees.Created created = worktrees.create(base, "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
            Path worktreePath = Path.of(created.path());
            if (sessions != null && !existing.childSessionId().isEmpty()) {
                sessions.moveToWorkspace(existing.childSessionId(), worktreePath.toString());
            }
            return finishWriteAllocation(ctx, existing.mode(), existing.isolation(), agentId, existing.ownedPaths(),
                worktreePath, created.worktreeBranch(), "");
        } catch (RuntimeException failure) {
            return WorkspaceAllocation.error("无法重建 Worktree：" + failure.getMessage());
        }
    }

    /** 预览读不到时返回空值，让调用方区分无法核实和确实没有改动。 */
    GitWorktrees.Preview loadPreview(SubagentRecord record, String agentId) {
        if (worktrees == null || record.worktreePath().isEmpty()
            || !Files.isDirectory(Path.of(record.worktreePath()))) {
            return null;
        }
        try {
            return worktrees.preview(Path.of(record.worktreePath()));
        } catch (RuntimeException e) {
            log.debug("读取子代理 {} Worktree 预览失败：{}", agentId, e.getMessage());
            return null;
        }
    }

    /** 子代理执行结束后的 Worktree 收口：无改动自动回收分支，有改动保留分支并生成审阅差异报告。 */
    WorktreeFinalization finalizeAfterRun(RunContext ctx, RunSession runSession, ExecutionPlan plan,
        List<String> toolChanged) {
        // 直接在主工作区写入的任务沿用工具报告的文件列表。
        if (plan.worktreePath() == null || worktrees == null) {
            String note = plan.downgradeNote().isEmpty() ? "" : "\n\n[说明] " + plan.downgradeNote();
            return new WorktreeFinalization("", "", toolChanged, note);
        }
        Path wt = plan.worktreePath();
        if (!Files.isDirectory(wt)) {
            return new WorktreeFinalization("", "", toolChanged, "");
        }
        try {
            // 命令也可能改文件，独立目录以 Git 当前看到的差异为准。
            GitWorktrees.Preview preview = worktrees.preview(wt);
            if (preview.files().isEmpty()) return cleanupEmptyWorktree(ctx, plan, wt);
            return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), preview.files(),
                worktreeReport(runSession, plan.initialRecord(), preview));
        } catch (RuntimeException e) {
            // 看不清实际差异时先保留目录，不能把检查失败当成没有改动。
            log.warn("检查子代理 Worktree {} 变更失败：{}", wt, e.getMessage());
            return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), toolChanged,
                "\n\n[Worktree] 无法核实当前差异，文件清单仅来自工具记录。独立检出保留在 " + wt + "。");
        }
    }

    private WorktreeFinalization cleanupEmptyWorktree(RunContext ctx, ExecutionPlan plan, Path wt) {
        // Worktree 无任何文件改动时自动回收目录与临时分支，避免残留空分支
        try {
            worktrees.remove(wt, true);
            // 清理后把子会话指回父目录，以便后续还能继续派发任务。
            if (sessions != null && !plan.childSessionId().isEmpty()) {
                sessions.moveToWorkspace(plan.childSessionId(), ctx.workspace());
            }
            return new WorktreeFinalization("", "", List.of(),
                "\n\n[Worktree] 本次未产生文件改动，已自动清理临时分支 " + plan.worktreeBranch() + "。");
        } catch (RuntimeException cleanupError) {
            log.debug("自动清理空 Worktree {} 失败：{}", wt, cleanupError.getMessage());
            return new WorktreeFinalization(wt.toString(), plan.worktreeBranch(), List.of(),
                "\n\n[Worktree] 未产生文件改动，自动清理失败，请检查 " + wt + "。");
        }
    }

    /** 给父任务看差异的同时记住这次版本，合入前还会核对文件是否变过。 */
    static String worktreeReport(RunSession runSession, SubagentRecord record, GitWorktrees.Preview preview) {
        runSession.reviewedRevisions.put(record.agentId(), preview.revision());
        StringBuilder note = new StringBuilder("\n\n<worktree>\n");
        note.append("worktree_branch: ").append(record.worktreeBranch()).append('\n');
        note.append("worktree_path: ").append(preview.path()).append('\n');
        note.append("base_commit: ").append(preview.commit()).append('\n');
        note.append("preview_revision: ").append(preview.revision()).append('\n');
        note.append("changed_files: ").append(preview.files()).append('\n');
        note.append(
            "status: preserved_for_review（独立工作区改动尚未合入。审阅后调用 merge_agent_worktree 并传入 expected_revision，合入后在主工作区重新验证。）\n");
        // 过长的差异只截正文，前面的版本号和文件清单要完整保留。
        if (preview.diff() == null || preview.diff().isBlank()) return note.append("</worktree>").toString();
        String diff = preview.diff().strip();
        if (diff.length() > MAX_WORKTREE_PREVIEW_CHARS) {
            diff = diff.substring(0, MAX_WORKTREE_PREVIEW_CHARS) + "\n…（Diff 预览已截断）";
        }
        return note.append("diff_preview:\n").append(diff).append("\n</worktree>").toString();
    }

    /** 关闭子代理时按选择丢弃或自动清理空 Worktree，返回面向调用方的中文说明。 */
    String closeWorktree(SubagentRecord record, boolean discardWorktree) {
        if (record.worktreePath().isEmpty() || worktrees == null) {
            return "";
        }
        Path wt = Path.of(record.worktreePath());
        // 只有明确要求丢弃时才跳过差异检查，单纯停任务不能删掉未合入的改动。
        if (discardWorktree) {
            return removeAndClear(record, wt, "已丢弃 Worktree 分支 " + record.worktreeBranch());
        }
        if (!Files.isDirectory(wt)) {
            return "";
        }
        try {
            // 没要求丢弃就先确认没有改动，预览失败也保留现场。
            GitWorktrees.Preview preview = worktrees.preview(wt);
            if (preview.files().isEmpty()) {
                return removeAndClear(record, wt, "Worktree 无改动已自动清理");
            }
            return "Worktree 分支 " + record.worktreeBranch() + " 包含 " + preview.files().size()
                + " 个未合入改动已保留，供用户审阅后合入或丢弃。";
        } catch (RuntimeException e) {
            return "保留 Worktree 目录：" + record.worktreePath();
        }
    }

    /** 启动钩子拦住新任务时，清掉还没用过的工作树，并恢复子会话的工作目录。 */
    void cleanupVetoedWorktree(ExecutionPlan plan, RunContext ctx) {
        if (plan.worktreePath() == null || worktrees == null) {
            return;
        }
        try {
            worktrees.remove(plan.worktreePath(), true);
            if (sessions != null && !plan.childSessionId().isEmpty()) {
                sessions.moveToWorkspace(plan.childSessionId(), ctx.workspace());
            }
        } catch (RuntimeException cleanupError) {
            log.debug("SubagentStart 否决后清理 Worktree 失败 {}: {}", plan.worktreePath(), cleanupError.getMessage());
        }
    }

    /** 把子代理独立 Worktree 分支改动三方合入主工作区，校验审阅修订、路径归属与父运行取消状态。 */
    MergeResult mergeWorktree(String parentSessionId, String agentId, boolean allowConflicts, boolean deleteBranch,
        String parentRunId, String expectedRevision, RunContext ctx) {
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(
                () -> new NoSuchElementException("没有找到子代理：" + agentId + registry.availableAgentsHint(parentSessionId)));
        // 运行中的任务还可能继续写文件，已中止的任务则要先由用户审阅或恢复核实。
        LiveAgent live = registry.findLive(agentId);
        Checks.isTrue(live == null || live.completion.isDone(),
            () -> new IllegalStateException("子代理仍在运行，请先等待完成或中止后再合入"));
        Checks.isTrue(ctx == null || !"stopped".equals(record.status()),
            () -> new IllegalStateException("子代理已中止，请先恢复任务核实遗留改动，或由用户在界面审阅处理"));
        Checks.isTrue(worktrees != null && !record.worktreePath().isEmpty(),
            () -> new IllegalStateException("该子代理没有可合入的独立 Worktree 分支"));
        Path wt = Path.of(record.worktreePath());
        Checks.isTrue(Files.isDirectory(wt),
            () -> new IllegalStateException("子代理 Worktree 目录已不存在：" + record.worktreePath()));
        // 预览后分支和文件都可能变化，合入时再读一次。
        GitWorktrees.Preview preview = worktrees.preview(wt);
        String reviewed = expectedRevision;
        // 工具没直接传版本号，就查这轮父任务上次看到的版本。
        if (ctx != null && reviewed == null) {
            reviewed = registry.sessionFor(parentRunId).reviewedRevisions.get(agentId);
            Checks.isTrue(reviewed != null, () -> new IllegalStateException("本轮未收到该子代理的差异，请先用 wait_agents 重新预览"));
        }
        Checks.isTrue(reviewed == null || reviewed.equals(preview.revision()),
            () -> new IllegalStateException("预览后目标分支或文件已变化，请重新预览再合入"));
        Checks.isTrue(!preview.files().isEmpty(), () -> new IllegalStateException("独立工作区没有可合入的实际改动"));
        // 先检查每个目标文件，再确认父任务没有取消，最后才把改动交给 Git 合入。
        checkMergeTargets(record, preview, ctx);
        Checks.isTrue(ctx == null || (!ctx.parentCancelled().getAsBoolean() && !Thread.currentThread().isInterrupted()),
            () -> new IllegalStateException("父任务已取消，未合入子代理改动"));
        GitWorktrees.Handoff handed = worktrees.handoff(wt,
            new GitWorktrees.HandoffOptions(preview.revision(), parentRunId, true, allowConflicts, true, deleteBranch));
        recordMergedWorktree(record, handed);
        return new MergeResult(agentId, handed.base(), handed.files(), handed.note(), handed.threeWay(),
            handed.conflictedFiles(), handed.worktreeBranch(), handed.cleaned(), preview.files());
    }

    /** 工作树还留着时可能有冲突待解决，确认清理成功才清空子会话的分支信息。 */
    private void recordMergedWorktree(SubagentRecord record, GitWorktrees.Handoff handed) {
        if (!handed.cleaned()) return;
        if (sessions != null && !record.childSessionId().isEmpty()) {
            sessions.moveToWorkspace(record.childSessionId(), handed.base());
        }
        store.save(record.withWorktreeCleared(handed.base(), "[已三方合入主工作区] " + handed.note()));
    }

    /** 丢弃子代理独立 Worktree 与临时分支，返回清理后的持久化记录。 */
    SubagentRecord discardWorktree(String parentSessionId, String agentId) {
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(
                () -> new NoSuchElementException("没有找到子代理：" + agentId + registry.availableAgentsHint(parentSessionId)));
        LiveAgent live = registry.findLive(agentId);
        Checks.isTrue(live == null || live.completion.isDone(),
            () -> new IllegalStateException("子代理仍在运行，请先中止后再丢弃 Worktree"));
        Checks.isTrue(worktrees != null && !record.worktreePath().isEmpty(),
            () -> new IllegalStateException("该子代理没有关联的独立 Worktree"));
        Path wt = Path.of(record.worktreePath());
        removeAndClear(record, wt, "[已丢弃独立 Worktree 分支 " + record.worktreeBranch() + "]");
        return store.find(agentId).orElse(record);
    }

    /** 直接写主工作区时，要和同一个根会话下的其他写任务核对负责路径。 */
    private WorkspaceAllocation finishWriteAllocation(RunContext ctx, String mode, String isolation, String agentId,
        List<String> ownedPaths, Path worktreePath, String worktreeBranch, String downgradeNote) {
        if (!"write".equals(mode) || !"none".equals(isolation)) {
            return new WorkspaceAllocation(isolation, worktreePath, worktreeBranch, downgradeNote, false, null);
        }
        String lockRoot = ctx.nesting().effectiveRootSessionId(ctx.parentSessionId());
        String conflict = registry.acquireSharedWriter(lockRoot, agentId, ownedPaths);
        if (conflict != null) return WorkspaceAllocation.error(conflict);
        return new WorkspaceAllocation(isolation, worktreePath, worktreeBranch, downgradeNote, true, null);
    }

    /** 整批改动都通过范围检查才能合入，避免先写了一部分才发现越界文件。 */
    private void checkMergeTargets(SubagentRecord record, GitWorktrees.Preview preview, RunContext ctx) {
        String workspace = sessions == null ? preview.base() : sessions.find(record.parentSessionId())
            .map(Session::workspace).orElseThrow(() -> new IllegalStateException("父会话已失效，未合入改动"));
        AgentProfile profile =
            ctx == null || record.role().isEmpty() ? null : ctx.profiles().find(record.role()).orElse(null);
        AgentScope scope = buildScope(record.mode(), profile, record.ownedPaths());
        try {
            // 父会话可能切换过目录，按真实路径确认它仍在原仓库下。
            Path base = Path.of(preview.base()).toRealPath();
            Path parent = Path.of(workspace).toRealPath();
            Checks.isTrue(parent.startsWith(base), () -> new IllegalStateException("父会话工作区已变化，未合入改动"));
            // 父工作区可能只是仓库的子目录，文件还得同时落在子代理负责的范围内。
            for (String file : preview.files()) {
                Path target = base.resolve(file).normalize();
                Checks.isTrue(target.startsWith(parent) && scope.allowsWritePath(file),
                    () -> new IllegalStateException("改动超出子代理负责范围，未合入任何文件：" + file));
            }
            verifyWriteGuard(ctx, base, preview.files());
        } catch (IOException | WorkspaceViolationException e) {
            throw new IllegalStateException("无法确认主工作区写入范围，未合入改动：" + e.getMessage(), e);
        }
    }

    /** 合入也会改主工作区，逐个文件执行父任务平时写文件时的检查。 */
    private static void verifyWriteGuard(RunContext ctx, Path base, List<String> files) {
        if (ctx == null || ctx.writeGuard() == null) return;
        for (String file : files) {
            ctx.writeGuard().checkWrite(base.resolve(file).normalize());
        }
    }

    /** 先查清原工作区再删独立目录，清理失败时保留记录以便重试。 */
    private String removeAndClear(SubagentRecord record, Path wt, String note) {
        String targetWorkspace = record.workspace();
        try {
            Optional<GitWorktrees.Meta> meta = worktrees.findByPath(wt);
            if (meta.isPresent()) {
                targetWorkspace = meta.get().base();
            }
            // 目录可能已被手动删除，这时仍需清掉 Git 中残留的登记。
            if (Files.exists(wt) || meta.isPresent()) {
                worktrees.remove(wt, true);
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("清理 Worktree 失败：" + e.getMessage(), e);
        }
        // 确认清理完成后再改会话路径和任务记录。
        if (sessions != null && !record.childSessionId().isEmpty()) {
            sessions.moveToWorkspace(record.childSessionId(), targetWorkspace);
        }
        store.save(record.withWorktreeCleared(targetWorkspace, note));
        return note;
    }

    @Getter
    static class WorkspaceAllocation {

        private final String isolation; // 最终生效隔离策略（none / worktree）
        private final Path worktreePath; // 独立 Worktree 目录（未隔离时为 null）
        private final String worktreeBranch; // 独立 Worktree 分支名
        private final String downgradeNote; // 自动降级说明（无降级为空串）
        private final boolean sharedWriterAcquired; // 是否已获取非隔离主工作区写锁
        private final String error; // 分配失败原因（成功时为 null）

        WorkspaceAllocation(String isolation, Path worktreePath, String worktreeBranch, String downgradeNote,
            boolean sharedWriterAcquired, String error) {
            this.isolation = isolation;
            this.worktreePath = worktreePath;
            this.worktreeBranch = worktreeBranch;
            this.downgradeNote = downgradeNote;
            this.sharedWriterAcquired = sharedWriterAcquired;
            this.error = error;
        }

        static WorkspaceAllocation error(String reason) {
            return new WorkspaceAllocation("none", null, "", "", false, reason);
        }
    }

    @Getter
    static class WorktreeFinalization {

        private final String worktreePath; // 收口后保留的 Worktree 目录（已清理为空串）
        private final String worktreeBranch; // 收口后保留的 Worktree 分支名
        private final List<String> changedFiles; // 真实改动文件清单
        private final String note; // 附带给父代理的 Worktree 报告或说明

        WorktreeFinalization(String worktreePath, String worktreeBranch, List<String> changedFiles, String note) {
            this.worktreePath = worktreePath;
            this.worktreeBranch = worktreeBranch;
            this.changedFiles = changedFiles;
            this.note = note;
        }
    }
}
