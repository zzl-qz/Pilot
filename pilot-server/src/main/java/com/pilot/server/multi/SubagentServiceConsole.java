package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentServiceSettlement.formatCompletedProgress;
import static com.pilot.server.multi.SubagentServiceSettlement.recoveryBlock;
import static com.pilot.server.multi.SubagentServiceSettlement.runtimeResumeHint;
import static com.pilot.server.multi.SubagentServiceWorktrees.worktreeReport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import com.pilot.core.message.Message;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.util.Checks;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;
import com.pilot.server.multi.SubagentLiveState.SubagentOutcome;
import com.pilot.server.multi.SubagentService.ApprovalResolution;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;
import com.pilot.server.multi.SubagentService.RecoveryInfo;
import com.pilot.server.multi.SubagentService.RunContext;
import com.pilot.server.multi.SubagentService.SubagentDetail;
import com.pilot.server.multi.SubagentService.SubagentSummary;

import lombok.extern.slf4j.Slf4j;

/**
 * 子代理等待、状态观测与操控台审批协作者：负责事件驱动的 {@code wait_agents} 聚合等待、
 * 会话子代理列表/详情查询、运行态实时视图合并以及挂起审批的就地裁决。
 */
@Slf4j
class SubagentServiceConsole {

    private static final long WAIT_CANCEL_CHECK_MILLIS = 200L; // 事件等待复检非中断父取消标志的最大切片时长

    private final ConversationRepository conversations; // 可选对话历史仓储
    private final JdbcSubagentStore store; // 子代理元数据存储
    private final SubagentServiceRegistry registry; // 在途子代理与取消信号注册表
    private final SubagentServiceWorktrees worktrees; // Worktree 预览协作者
    private final Supplier<SwarmBoardService> swarmBoardProvider; // 动态读取可选蜂群消息板

    SubagentServiceConsole(ConversationRepository conversations, JdbcSubagentStore store,
        SubagentServiceRegistry registry, SubagentServiceWorktrees worktrees,
        Supplier<SwarmBoardService> swarmBoardProvider) {
        this.conversations = conversations;
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.registry = Checks.isNotNull(registry, "registry 不能为空");
        this.worktrees = Checks.isNotNull(worktrees, "worktrees 不能为空");
        this.swarmBoardProvider = Checks.isNotNull(swarmBoardProvider, "swarmBoardProvider 不能为空");
    }

    /** 等待一个或多个后台子代理完成并汇总返回。 */
    ToolResult waitAgents(RunContext ctx, List<String> requestedIds, int timeoutSeconds, boolean waitAny) {
        int clampedTimeout = timeoutSeconds <= 0 ? 120 : Math.min(timeoutSeconds, 600);
        List<String> targetIds = collectWaitTargetIds(ctx, requestedIds);
        if (targetIds.isEmpty()) {
            return ToolResult.text("当前没有运行中的后台子代理。");
        }

        // 分清还需要等的、已经结束的和找不到的，个别编号填错不影响其他任务。
        Map<String, LiveAgent> tracked = new LinkedHashMap<>();
        List<LiveAgent> activeTargets = new ArrayList<>();
        List<String> unknownIds = new ArrayList<>();
        for (String id : targetIds) {
            classifyWaitTarget(ctx, id, tracked, activeTargets, unknownIds);
        }
        if (!unknownIds.isEmpty() && unknownIds.size() == targetIds.size()) {
            return ToolResult.text("ERROR: 未找到以下子代理：" + String.join("、", unknownIds)
                + registry.availableAgentsHint(ctx.parentSessionId()));
        }

        // 只等还在跑的任务，出报告时再按原顺序把所有结果放回来。
        awaitActiveTargets(ctx, activeTargets, clampedTimeout, waitAny);
        return buildWaitReport(ctx, targetIds, tracked, unknownIds);
    }

    /** 列出父会话下的全部子代理（持久化 + 实时运行状态）。 */
    List<SubagentSummary> list(String parentSessionId) {
        return store.listByParentSession(parentSessionId).stream().map(this::toSummary).toList();
    }

    /** 查询单个子代理详情（支持 full=true 返回全部轮次无截断对话与每条工具调用）。 */
    Optional<SubagentDetail> detail(String parentSessionId, String agentId, boolean full) {
        SubagentRecord record = store.find(agentId).orElse(null);
        if (record == null || !record.parentSessionId().equals(parentSessionId)) {
            return Optional.empty();
        }
        List<Message> messages = loadDetailMessages(record, full);
        GitWorktrees.Preview preview = worktrees.loadPreview(record, agentId);
        SubagentSummary summary = toSummary(record);
        return Optional.of(new SubagentDetail(summary, messages, preview, summary.pendingApprovals(),
            summary.pendingApprovalCount(), summary.currentStep()));
    }

    /** 就地批准或拒绝指定子代理挂起中的待审批工具调用，唤醒阻塞线程并清理挂起状态。 */
    ApprovalResolution resolveApproval(String parentSessionId, String rawAgentId, String rawCallId, boolean approved,
        String reason) {
        String agentId = SubagentSupport.text(rawAgentId);
        String callId = SubagentSupport.text(rawCallId);
        // 记录和正在等审批的任务都得属于当前父会话。
        SubagentRecord record = store.find(agentId).filter(item -> parentSessionId.equals(item.parentSessionId()))
            .orElseThrow(
                () -> new NoSuchElementException("没有找到子代理：" + agentId + registry.availableAgentsHint(parentSessionId)));
        LiveAgent live = registry.findLive(agentId);
        if (live == null || !parentSessionId.equals(live.parentSessionId)) {
            throw new NoSuchElementException("子代理 " + agentId + " 当前没有待审批项：" + callId);
        }
        // 不同子代理可能给工具调用起相同的编号，补上子代理前缀再回复。
        String namespacedCallId = SubagentSupport.namespaceCallId(agentId, callId);
        boolean resolved = live.resolveApproval(namespacedCallId, approved, reason);
        if (!resolved) {
            throw new NoSuchElementException("没有找到待审批项：" + callId + "（可能已超时或已处理）");
        }
        return new ApprovalResolution(namespacedCallId, true, toSummary(record));
    }

    /** 数据库里保存上次写入的结果，运行状态、待审批项和当前步骤从正在执行的任务取。 */
    SubagentSummary toSummary(SubagentRecord record) {
        LiveAgent live = registry.findLive(record.agentId());
        boolean isLive = live != null && !live.completion.isDone();
        boolean hasUnmerged = !record.worktreePath().isEmpty() && Files.isDirectory(Path.of(record.worktreePath()));
        String status = isLive ? "running" : record.status();
        List<PendingSubagentApproval> pending = isLive ? live.pendingApprovalsSnapshot() : List.of();
        String step = isLive ? live.currentStep : "";
        return new SubagentSummary(record.agentId(), record.parentSessionId(), record.childSessionId(), record.name(),
            record.role(), record.mode(), record.isolation(), record.workspace(), record.worktreePath(),
            record.worktreeBranch(), record.task(), status, record.stopReason(), record.summary(),
            record.changedFiles(), record.checks(), record.background(), isLive, hasUnmerged, record.createdAt(),
            record.updatedAt(), record.finishedAt(), record.ownedPaths(), pending, pending.size(), step);
    }

    /** 先记住当前运行的任务，内存中找不到的再查历史，区分已结束和编号不存在。 */
    private void classifyWaitTarget(RunContext ctx, String id, Map<String, LiveAgent> tracked,
        List<LiveAgent> activeTargets, List<String> unknownIds) {
        LiveAgent live = registry.findLive(id);
        if (live != null && ctx.parentSessionId().equals(live.parentSessionId)) {
            tracked.put(id, live);
            if (!live.completion.isDone()) activeTargets.add(live);
            return;
        }
        Optional<SubagentRecord> stored =
            store.find(id).filter(record -> ctx.parentSessionId().equals(record.parentSessionId()));
        if (stored.isEmpty()) unknownIds.add(id);
    }

    /** 没指定子代理时，默认只等这个父会话下还没完成的任务。 */
    private List<String> collectWaitTargetIds(RunContext ctx, List<String> requestedIds) {
        if (requestedIds != null && !requestedIds.isEmpty()) return dedupeRequestedIds(requestedIds);
        List<String> targetIds = new ArrayList<>();
        for (LiveAgent live : registry.liveAgents()) {
            if (ctx.parentSessionId().equals(live.parentSessionId) && !live.completion.isDone()) {
                targetIds.add(live.agentId);
            }
        }
        return targetIds;
    }

    private static List<String> dedupeRequestedIds(List<String> requestedIds) {
        List<String> targetIds = new ArrayList<>();
        for (String raw : requestedIds) {
            String id = SubagentSupport.text(raw);
            if (!id.isEmpty() && !targetIds.contains(id)) targetIds.add(id);
        }
        return targetIds;
    }

    /** 基于 CompletableFuture.anyOf/allOf 与父取消信号事件驱动等待，消除忙等轮询延迟。 */
    private void awaitActiveTargets(RunContext ctx, List<LiveAgent> activeTargets, int clampedTimeout,
        boolean waitAny) {
        if (activeTargets.isEmpty()) {
            return;
        }
        // 一次等一组任务，共用一个截止时间，避免每个任务各等一轮超时。
        CompletableFuture<?>[] futures =
            activeTargets.stream().map(agent -> agent.completion).toArray(CompletableFuture[]::new);
        CompletableFuture<?> barrier = futures.length == 1 ? futures[0]
            : (waitAny ? CompletableFuture.anyOf(futures) : CompletableFuture.allOf(futures));
        // 父任务取消也要能立刻唤醒等待方，不用等子代理先完成。
        CompletableFuture<Void> cancelSignal = registry.cancelSignalFor(ctx.parentRunId());
        CompletableFuture<?> gate = CompletableFuture.anyOf(barrier, cancelSignal);
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(clampedTimeout);
        while (!barrier.isDone() && !cancelSignal.isDone()) {
            if (ctx.parentCancelled().getAsBoolean() || Thread.currentThread().isInterrupted()) {
                break;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            // 即使没人发取消信号，也定期回来检查父任务的取消标志。
            long sliceMillis =
                Math.max(1L, Math.min(TimeUnit.NANOSECONDS.toMillis(remainingNanos), WAIT_CANCEL_CHECK_MILLIS));
            try {
                gate.get(sliceMillis, TimeUnit.MILLISECONDS);
                break;
            } catch (TimeoutException timeout) {
                log.trace("wait_agents 切片到期，复检父取消标志与剩余超时");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException executionError) {
                log.debug("wait_agents 等待子代理完成捕获异常终态：{}", executionError.getMessage());
                break;
            }
        }
    }

    /** 允许只等到一个子代理完成，报告里也要交代其余任务还在忙还是根本没找到。 */
    private ToolResult buildWaitReport(RunContext ctx, List<String> targetIds, Map<String, LiveAgent> tracked,
        List<String> unknownIds) {
        StringBuilder report = new StringBuilder();
        StringBuilder indexSummary = new StringBuilder();
        RunSession runSession = registry.sessionFor(ctx.parentRunId());
        LinkedHashSet<String> allChanged = new LinkedHashSet<>();
        LinkedHashSet<String> allChecks = new LinkedHashSet<>();
        int pendingCount = 0;

        for (String id : targetIds) {
            if (unknownIds.contains(id)) {
                indexSummary.append("- ").append(id).append(" [missing]\n");
                report.append("### ").append(id).append("（不存在）")
                    .append(registry.availableAgentsHint(ctx.parentSessionId())).append("\n\n");
                continue;
            }
            // 开始等待时记住的任务可能已经从运行列表移除，优先用当时那份引用。
            LiveAgent live = tracked.getOrDefault(id, registry.findLive(id));
            if (live != null && !live.completion.isDone()) {
                pendingCount++;
                indexSummary.append("- ").append(id).append(" [running]\n");
                report.append("### ").append(id)
                    .append("（仍在运行）\n- 状态：running（等待超时或提前返回，可稍后再次 wait_agents 或 close_agent）\n\n");
                continue;
            }
            // 能直接拿到本轮的结果就用它，否则根据已保存的记录补回详情。
            if (appendCompletedLiveEntry(ctx, runSession, id, live, indexSummary, report, allChanged, allChecks)) {
                continue;
            }
            appendStoredWaitEntry(ctx, runSession, id, indexSummary, report, allChanged, allChecks);
        }

        String header = pendingCount == 0 ? "已回收 " + targetIds.size() + " 个子代理结果：\n\n"
            : "子代理等待返回（仍有 " + pendingCount + " 个在运行）：\n\n";
        // 回收含 worktree 预览或多子代理时，将状态与 preview_revision 置顶，避免长 Diff 截断导致合入校验丢失 revision
        boolean showIndex =
            !indexSummary.isEmpty() && (targetIds.size() > 1 || indexSummary.indexOf("preview_revision=") >= 0);
        String summaryBlock = showIndex ? "子代理总览：\n" + indexSummary + "\n" : "";
        SwarmBoardService swarmBoard = swarmBoardProvider.get();
        String boardSummary = swarmBoard == null ? ""
            : swarmBoard.summaryLine(ctx.nesting().effectiveRootSessionId(ctx.parentSessionId()));
        String footer = boardSummary.isEmpty() ? "" : "\n\n" + boardSummary;
        return new ToolResult(header + summaryBlock + report.toString().strip() + footer, List.copyOf(allChanged),
            List.copyOf(allChecks));
    }

    /** 汇总这轮收到的改动，只有同一次父任务里成功完成的检查才算数。 */
    private boolean appendCompletedLiveEntry(RunContext ctx, RunSession runSession, String id, LiveAgent live,
        StringBuilder indexSummary, StringBuilder report, LinkedHashSet<String> allChanged,
        LinkedHashSet<String> allChecks) {
        if (live == null || !live.completion.isDone()) return false;
        SubagentOutcome outcome = live.completion.getNow(null);
        if (outcome == null) return false;
        allChanged.addAll(outcome.toolResult().changedPaths());
        if (canForwardChecks(ctx, live.parentRunId, outcome.status())) allChecks.addAll(outcome.toolResult().checks());
        appendAgentIndexLine(indexSummary, id, store.find(id).orElse(null), outcome.status(),
            runSession.reviewedRevisions.get(id));
        report.append("### ").append(id).append("（").append(outcome.status()).append("）\n")
            .append(outcome.toolResult().text()).append("\n\n");
        return true;
    }

    /** 已经退出的子代理也可以再次查看，按历史记录补回总结和当前工作树差异。 */
    private void appendStoredWaitEntry(RunContext ctx, RunSession runSession, String id, StringBuilder indexSummary,
        StringBuilder report, LinkedHashSet<String> allChanged, LinkedHashSet<String> allChecks) {
        SubagentRecord record = store.find(id).orElse(null);
        if (record == null) return;
        collectStoredArtifacts(ctx, record, allChanged, allChecks);
        report.append("### ").append(id).append("（").append(record.status()).append("）\n")
            .append(record.summary().isBlank() ? "（无文本摘要）" : record.summary());
        appendStoredWorktreeSection(runSession, record, id, report);
        // 有些旧记录没带续跑提示，遇到未完成的任务就用已有改动和检查结果补一份。
        if (!"done".equals(record.status()) && !"running".equals(record.status())
            && !record.summary().contains("<subagent_recovery>")) {
            String progress = formatCompletedProgress(List.of(), 0, record.changedFiles(), record.checks());
            report.append(recoveryBlock(
                new RecoveryInfo(id, record.status(), record.stopReason(), record.changedFiles(), record.checks(),
                    progress),
                record.worktreeBranch(), runtimeResumeHint(id)));
        }
        appendAgentIndexLine(indexSummary, id, record, record.status(), runSession.reviewedRevisions.get(id));
        report.append("\n\n");
    }

    /** 独立工作树里的改动还不能算到主工作区，里面跑的检查也只能留作参考。 */
    private void collectStoredArtifacts(RunContext ctx, SubagentRecord record, LinkedHashSet<String> allChanged,
        LinkedHashSet<String> allChecks) {
        boolean isolated = "worktree".equals(record.isolation()) || !record.worktreePath().isEmpty();
        if (isolated) return;
        allChanged.addAll(record.changedFiles());
        if (canForwardChecks(ctx, record.parentRunId(), record.status())) allChecks.addAll(record.checks());
    }

    /** 再次等待时重新读取差异，预览失败就保留分支名供人工核对。 */
    private void appendStoredWorktreeSection(RunSession runSession, SubagentRecord record, String id,
        StringBuilder report) {
        if (record.worktreeBranch().isEmpty()) return;
        GitWorktrees.Preview preview = worktrees.loadPreview(record, id);
        if (preview == null) {
            report.append("\nworktree_branch: ").append(record.worktreeBranch())
                .append("\n无法核实当前差异，请检查独立工作区后重新预览。");
            return;
        }
        report.append(worktreeReport(runSession, record, preview));
    }

    /** 运行中的消息可能还没来得及保存，在内存和历史记录中取较完整的一份。 */
    private List<Message> loadDetailMessages(SubagentRecord record, boolean full) {
        List<Message> persisted = conversations == null || record.childSessionId().isEmpty() ? List.of()
            : conversations.load(record.childSessionId());
        LiveAgent live = registry.findLive(record.agentId());
        List<Message> liveMessages = live == null ? List.of() : live.latestMessagesSnapshot();
        List<Message> effective = liveMessages.size() > persisted.size() ? liveMessages : persisted;
        return full ? List.copyOf(effective) : effective;
    }

    private static void appendAgentIndexLine(StringBuilder out, String agentId, SubagentRecord record, String status,
        String previewRevision) {
        out.append("- ").append(agentId);
        if (record != null && !record.name().isBlank()) {
            out.append(" (").append(record.name()).append(')');
        }
        out.append(" [").append(status).append(']');
        if (record != null && !record.changedFiles().isEmpty()) {
            out.append(" files=").append(record.changedFiles());
        }
        if (previewRevision != null && !previewRevision.isBlank()) {
            out.append(" preview_revision=").append(previewRevision);
        }
        out.append('\n');
    }

    /** 旧运行和未成功结束的检查仅保留在子代理历史，不能作为当前主工作区的验收证据。 */
    private static boolean canForwardChecks(RunContext ctx, String parentRunId, String status) {
        return "done".equals(status) && parentRunId != null && !parentRunId.isBlank()
            && parentRunId.equals(ctx.parentRunId());
    }
}
