package com.pilot.server.multi;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.util.ListenerList;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;
import com.pilot.server.multi.SubagentService.SubagentSummary;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.run.RunStarter;
import com.pilot.server.work.products.WorkProductService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨工作区 Agent 编排总览门面服务：提供跨工作区就地审批、问答、运行中止与变更广播能力，
 * 快照聚合与工作区分组委托给 {@link AgentManagerOverviewAggregator}。
 */
@Service
@Slf4j
public class AgentManagerService {

    private final SessionRepository sessions; // 会话仓储
    private final RunRegistry runs; // 运行与目录锁注册表
    private final ApprovalBroker approvals; // 全局审批代理
    private final QuestionBroker questions; // 全局问答代理
    private final AgentManagerOverviewAggregator aggregator; // 跨工作区总览快照聚合器
    private final ListenerList<Runnable> changeListeners = new ListenerList<>(); // 状态变更订阅者列表
    private final Runnable brokerListener = this::notifyChanged; // 绑定至审批/问答代理的回调引用
    private volatile SubagentService subagents; // 可选子代理管理服务
    private volatile WorkProductService workProducts; // 可选工作成果服务
    private volatile RunStarter runStarter; // 可选运行启停入口

    @Autowired
    public AgentManagerService(SessionRepository sessions, ProjectRepository projects, RunRegistry runs,
        ApprovalBroker approvals, QuestionBroker questions) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        ProjectRepository validProjects = Checks.isNotNull(projects, "projects 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.questions = Checks.isNotNull(questions, "questions 不能为空");
        this.aggregator =
            new AgentManagerOverviewAggregator(this.sessions, validProjects, this.runs, this.approvals, this.questions);
        // 有人答了问题或处理了审批，已经打开的各个管理面板也要跟着刷新。
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.addListener(brokerListener);
        }
        questions.addListener(brokerListener);
    }

    @Autowired(required = false)
    public void setSubagents(SubagentService subagents) {
        this.subagents = subagents;
    }

    @Autowired(required = false)
    public void setWorkProducts(WorkProductService workProducts) {
        this.workProducts = workProducts;
    }

    @Autowired(required = false)
    public void setRunStarter(RunStarter runStarter) {
        this.runStarter = runStarter;
    }

    public void addChangeListener(Runnable listener) {
        changeListeners.add(listener);
    }

    public void removeChangeListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    /** 关服务时解除订阅，别让旧实例继续接收用户操作。 */
    @PreDestroy
    public void shutdown() {
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.removeListener(brokerListener);
        }
        questions.removeListener(brokerListener);
    }

    /** 汇总全部项目与所有非侧边、未归档会话的编排态势、待办收件箱与最新产物。 */
    public Overview overview() {
        return aggregator.buildOverview(subagents, workProducts);
    }

    /** 就地人工批准或拒绝跨工作区待审批调用（单次显式确认，绝不写入任何自动放行记忆）。 */
    public ApprovalResolution resolveApproval(String callId, boolean approved, String reason) {
        return resolveApproval(callId, approved, reason, false);
    }

    /** 就地处理待审批调用，并强制校验 {@link PermissionTier#OUT_OF_SANDBOX_IRREVERSIBLE} 永不允许自动放行绕过。 */
    public ApprovalResolution resolveApproval(String callId, boolean approved, String reason, boolean autoAllow) {
        String cleanCallId = Checks.isNotBlank(callId, "callId 不能为空");
        PendingApproval brokerItem = approvals.find(cleanCallId).orElse(null);
        SubagentTarget subTarget = findSubagentTarget(cleanCallId, brokerItem);
        PermissionTier tier = resolveTierForItem(brokerItem, subTarget);
        // 管理面板也要守住逐次确认的限制，不能把不可逆操作夹在批量同意里。
        Checks.isTrue(!(autoAllow && approved && tier == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE),
            "安全等级 OUT_OF_SANDBOX_IRREVERSIBLE 禁止自动放行或批量绕过，必须逐次人工确认");

        String sessionId = brokerItem != null ? Copies.trimmed(brokerItem.sessionId()) : "";
        if (sessionId.isEmpty() && subTarget != null) {
            sessionId = subTarget.getParentSessionId();
        }
        String agentId = subTarget != null ? subTarget.getAgentId()
            : AgentManagerOverviewAggregator.extractAgentId(cleanCallId, brokerItem == null ? null : brokerItem.args());
        // 只有这次确实处理了请求才广播，超时或重复点击不再通知。
        boolean resolved = delegateApprovalResolution(cleanCallId, subTarget, approved, reason);
        if (resolved) {
            notifyChanged();
        }
        return new ApprovalResolution(cleanCallId, sessionId, agentId, approved, resolved, tier.name());
    }

    /** 就地回答跨工作区待确认提问，唤醒等待中的 Agent 线程。 */
    public QuestionAnswerResult answerQuestion(String callId, String answer) {
        String cleanCallId = Checks.isNotBlank(callId, "callId 不能为空");
        String cleanAnswer = Checks.isNotBlank(answer, "回答内容不能为空");
        boolean resolved = questions.answer(cleanCallId, cleanAnswer);
        if (resolved) {
            notifyChanged();
        }
        return new QuestionAnswerResult(cleanCallId, cleanAnswer, resolved);
    }

    /** 取消指定会话当前活跃的运行（优先通过 {@link RunStarter}，缺省回退 {@link RunRegistry}）。 */
    public CancelRunResult cancelRun(String sessionId) {
        String cleanSessionId = Checks.isNotBlank(sessionId, "sessionId 不能为空");
        RunStarter starter = this.runStarter;
        Optional<String> active = runs.activeRun(cleanSessionId);
        // 运行记录里没查到时，再向实际启动任务的服务确认一次。
        if (active.isEmpty() && starter != null) {
            active = starter.activeRun(cleanSessionId);
        }
        if (active.isEmpty()) {
            return new CancelRunResult(cleanSessionId, "", false);
        }

        String runId = active.get();
        boolean cancelled;
        // 能找到启动服务就让它停止任务，否则这里只能移除登记的运行记录。
        if (starter != null) {
            cancelled = starter.cancel(runId);
        } else {
            runs.unregister(runId);
            cancelled = true;
        }
        if (cancelled) {
            notifyChanged();
        }
        return new CancelRunResult(cleanSessionId, runId, cancelled);
    }

    private void notifyChanged() {
        changeListeners.broadcast(Runnable::run);
    }

    /** 子代理自己可能还在等确认，先交给它处理，无法接收时再找公共审批列表。 */
    private boolean delegateApprovalResolution(String callId, SubagentTarget target, boolean approved, String reason) {
        SubagentService service = this.subagents;
        if (service == null || target == null) return approvals.resolve(callId, approved, reason);
        try {
            if (service.resolveApproval(target.getParentSessionId(), target.getAgentId(), callId, approved, reason)
                .resolved()) {
                return true;
            }
        } catch (NoSuchElementException notLive) {
            log.debug("子代理审批项 {} 不在活跃列表，回落至 ApprovalBroker：{}", callId, notLive.getMessage());
        }
        return approvals.resolve(callId, approved, reason);
    }

    /** 用调用编号找出正在等待的子代理，不能仅凭会话 ID 决定交给谁。 */
    private SubagentTarget findSubagentTarget(String callId, PendingApproval brokerItem) {
        SubagentService service = this.subagents;
        if (service == null) return null;
        // 优先检索 ApprovalBroker 提示的会话，再扫描其余活跃主会话
        String hint = brokerItem == null ? "" : Copies.trimmed(brokerItem.sessionId());
        List<String> sessionIds = new ArrayList<>();
        if (!hint.isEmpty()) sessionIds.add(hint);
        sessions.list().stream().filter(s -> !s.isSide() && !s.archived() && !s.id().equals(hint)).map(Session::id)
            .forEach(sessionIds::add);
        for (String sid : sessionIds) {
            SubagentTarget found = findTargetInSession(service, sid, callId);
            if (found != null) return found;
        }
        return null;
    }

    private SubagentTarget findTargetInSession(SubagentService service, String sid, String callId) {
        for (SubagentSummary sub : aggregator.listSubagentsSafely(service, sid)) {
            PendingSubagentApproval match = sub.pendingApprovals().stream()
                .filter(item -> callId.equals(item.callId())).findFirst().orElse(null);
            if (match != null) return new SubagentTarget(sid, sub.agentId(), match);
        }
        return null;
    }

    /** 两处都记下了这次审批时，先用公共记录里更完整的参数判断风险。 */
    private static PermissionTier resolveTierForItem(PendingApproval brokerItem, SubagentTarget target) {
        if (brokerItem != null) {
            return AgentManagerOverviewAggregator.resolveTier(
                AgentManagerOverviewAggregator.extractString(brokerItem.args(), "safetyTier"), brokerItem.toolName(),
                brokerItem.args());
        }
        return target == null ? PermissionTier.IN_SANDBOX
            : AgentManagerOverviewAggregator.resolveTier(target.getItem().safetyTier(), target.getItem().toolName(),
                null);
    }

    @Getter
    private static class SubagentTarget {
        private final String parentSessionId; // 父会话主键
        private final String agentId; // 目标子代理主键
        private final PendingSubagentApproval item; // 匹配到的子代理待审批条目

        SubagentTarget(String parentSessionId, String agentId, PendingSubagentApproval item) {
            this.parentSessionId = parentSessionId;
            this.agentId = agentId;
            this.item = item;
        }
    }

    public record Summary(int totalWorkspaces, int activeRuns, int activeSubagents, int pendingApprovals,
        int pendingQuestions, int recentArtifacts) {
    }

    public record Overview(Summary summary, List<WorkspaceGroup> workspaces,
        List<PendingApprovalItem> allPendingApprovals, List<PendingQuestionItem> allPendingQuestions,
        Instant generatedAt) {
    }

    public record WorkspaceGroup(String projectId, String projectName, String workspacePath,
        List<ManagedSessionView> sessions) {
    }

    public record ManagedSessionView(String sessionId, String title, String workspace, String projectId,
        boolean scratch, boolean running, String runId, String mode, int activeSubagents,
        List<PendingApprovalItem> pendingApprovals, List<PendingQuestionItem> pendingQuestions,
        List<ArtifactPreview> recentArtifacts, Instant updatedAt) {
    }

    public record PendingApprovalItem(String callId, String sessionId, String sessionTitle, String agentId,
        String toolName, String argsSummary, String safetyTier, String reversibilityNote, Instant requestedAt) {
    }

    public record PendingQuestionItem(String callId, String sessionId, String sessionTitle, String question,
        List<String> options, Integer recommendedIndex, String stepHint, Instant requestedAt) {
    }

    public record ArtifactPreview(String id, String title, String kind, String status, Instant updatedAt) {
    }

    public record ApprovalResolution(String callId, String sessionId, String agentId, boolean approved,
        boolean resolved, String safetyTier) {
    }

    public record QuestionAnswerResult(String callId, String answer, boolean resolved) {
    }

    public record CancelRunResult(String sessionId, String runId, boolean cancelled) {
    }
}
