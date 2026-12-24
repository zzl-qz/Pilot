package com.pilot.server.agent;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.coordination.CoordinationRequest;
import com.pilot.core.coordination.SessionCoordinationService;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.coordination.CoordinationEventRelay;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.interaction.InteractionHub;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.schedule.ScheduleService;
import com.pilot.server.validation.VerificationPolicyService;

import lombok.extern.slf4j.Slf4j;

/**
 * 聚合 {@link AgentRunService} 的可选外围扩展协作者，通过懒解析避免与反向依赖 {@code RunStarter} 的组件形成循环依赖。
 */
@Component
@Slf4j
public class RunExtensions {

    private final ObjectProvider<GitWorktrees> worktrees; // Git Worktree 管理器
    private final ObjectProvider<CoordinationEventRelay> coordinationEvents; // 跨会话事件中继
    private final ObjectProvider<QuestionBroker> questions; // 用户提问挂起代理
    private final ObjectProvider<InteractionHub> interactionHub; // 全局交互中心
    private final ObjectProvider<BrowserHandoffBroker> browserHandoffs; // 浏览器人工接管代理
    private final ObjectProvider<VerificationPolicyService> verificationPolicies; // 校验策略服务
    private final ObjectProvider<CompletionGateSettings> completionGateSettings; // 完成门配置
    private final ObjectProvider<ScheduleService> scheduleService; // 定时唤醒服务
    private final ObjectProvider<SubagentService> subagents; // 子代理服务
    private final ObjectProvider<SessionCoordinationService> coordination; // 跨会话路径协同服务
    private final ObjectProvider<SessionDelegationOrchestrator> delegationOrchestrator; // 会话委派编排器

    private volatile CompletionGateSettings completionGateOverride; // 运行期/测试覆盖的完成门配置

    @Autowired
    public RunExtensions(BeanFactory beanFactory) {
        BeanFactory checked = Checks.isNotNull(beanFactory, "beanFactory 不能为空");
        this.worktrees = checked.getBeanProvider(GitWorktrees.class);
        this.coordinationEvents = checked.getBeanProvider(CoordinationEventRelay.class);
        this.questions = checked.getBeanProvider(QuestionBroker.class);
        this.interactionHub = checked.getBeanProvider(InteractionHub.class);
        this.browserHandoffs = checked.getBeanProvider(BrowserHandoffBroker.class);
        this.verificationPolicies = checked.getBeanProvider(VerificationPolicyService.class);
        this.completionGateSettings = checked.getBeanProvider(CompletionGateSettings.class);
        this.scheduleService = checked.getBeanProvider(ScheduleService.class);
        this.subagents = checked.getBeanProvider(SubagentService.class);
        this.coordination = checked.getBeanProvider(SessionCoordinationService.class);
        this.delegationOrchestrator = checked.getBeanProvider(SessionDelegationOrchestrator.class);
    }

    private RunExtensions() {
        this.worktrees = null;
        this.coordinationEvents = null;
        this.questions = null;
        this.interactionHub = null;
        this.browserHandoffs = null;
        this.verificationPolicies = null;
        this.completionGateSettings = null;
        this.scheduleService = null;
        this.subagents = null;
        this.coordination = null;
        this.delegationOrchestrator = null;
    }

    public static RunExtensions empty() {
        return new RunExtensions();
    }

    public GitWorktrees worktrees() {
        return resolve(worktrees);
    }

    public VerificationPolicyService verificationPolicies() {
        return resolve(verificationPolicies);
    }

    public CompletionGateSettings completionGateSettings() {
        CompletionGateSettings override = completionGateOverride;
        return override != null ? override : resolve(completionGateSettings);
    }

    public void setCompletionGateSettings(CompletionGateSettings settings) {
        this.completionGateOverride = settings;
    }

    public void registerWakeTool(String sessionId, ToolRegistry tools) {
        ScheduleService service = resolve(scheduleService);
        if (service != null) {
            tools.register(service.wakeTool(sessionId));
        }
    }

    public void cancelSubagents(String runId) {
        SubagentService service = resolve(subagents);
        if (service != null) {
            service.cancelRunAgents(runId);
        }
    }

    public void cancelBrowserHandoffs(String sessionId, String reason) {
        if (reason == null) {
            return;
        }
        BrowserHandoffBroker broker = resolve(browserHandoffs);
        if (broker != null) {
            broker.cancelBySession(sessionId, reason);
        }
    }

    public void cancelQuestion(String callId) {
        QuestionBroker broker = resolve(questions);
        if (broker != null && callId != null && !callId.isBlank()) {
            broker.cancel(callId);
        }
    }

    public void releaseCoordinationQuietly(String sessionId) {
        SessionCoordinationService coord = resolve(coordination);
        if (coord == null) {
            return;
        }
        try {
            coord.releaseBySession(sessionId);
        } catch (RuntimeException e) {
            log.debug("清理会话 {} 协作占用失败：{}", sessionId, e.getMessage());
        }
    }

    // 运行结束时释放路径占用，并向等待的并发会话发送非阻塞提醒（绝不在锁内调用 steer）
    public void releaseClaimsAndNotifyPeers(String sessionId, Optional<String> sessionTitle,
        Consumer<PeerNotice> notifier) {
        SessionCoordinationService coord = resolve(coordination);
        if (coord == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            List<String> released = coord.releaseBySession(sessionId);
            if (released.isEmpty()) {
                return;
            }
            var snap = coord.snapshot(sessionId);
            String title = sessionTitle.filter(t -> !t.isBlank()).orElse(sessionId);
            String notice = "[跨会话协作通知] 并发会话「" + title + "」(" + sessionId + ") 已结束本轮并释放了 " + released.size()
                + " 处路径占用；若你的任务与其存在联动，请在收尾前运行完整联调测试验证。";
            snap.requests().stream().filter(req -> req.status().open() && sessionId.equals(req.toSessionId()))
                .map(CoordinationRequest::fromSessionId).distinct()
                .forEach(peerId -> notifier.accept(new PeerNotice(peerId, notice)));
        } catch (RuntimeException e) {
            log.debug("释放会话 {} 协作路径占用失败：{}", sessionId, e.getMessage());
        }
    }

    public void relayCoordinationEvent(String sessionId, String runId, SessionEvent event) {
        CoordinationEventRelay relay = resolve(coordinationEvents);
        if (relay != null) {
            relay.sessionEvent(sessionId, runId, event);
        }
    }

    // 任意被委派会话运行结束/失败/中断/进入待审批时，即时同步委派状态并按需唤醒主会话
    public void onSessionRunSettled(String sessionId) {
        SessionDelegationOrchestrator orchestrator = resolve(delegationOrchestrator);
        if (orchestrator == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            orchestrator.onSessionRunSettled(sessionId);
        } catch (RuntimeException e) {
            log.warn("会话 {} 运行收尾触发委派状态同步失败：{}", sessionId, e.getMessage());
        }
    }

    public void notifyInteractionHub(String sessionId, String runId, SessionEvent delivered) {
        InteractionHub hub = resolve(interactionHub);
        if (hub == null) {
            return;
        }
        if (delivered instanceof ApprovalRequired || delivered instanceof ApprovalResolved
            || (delivered instanceof ToolStarted started && AskUserTool.NAME.equals(started.name()))
            || delivered instanceof ToolCompleted) {
            hub.broadcastSnapshot();
        }
        if (delivered instanceof RunCompleted completed) {
            hub.broadcastSnapshot();
            hub.publishRunAttention(sessionId, runId, "done", "COMPLETED", null, completed.summary());
        } else if (delivered instanceof RunEnded ended) {
            hub.broadcastSnapshot();
            String kind = ended.outcome() == RunOutcome.COMPLETED ? "done" : "attention";
            hub.publishRunAttention(sessionId, runId, kind, ended.outcome().name(), null, ended.summary());
        } else if (delivered instanceof RunFailed failed) {
            hub.broadcastSnapshot();
            if (!RunFailureCode.PAUSED.is(failed.code()) && !RunFailureCode.CANCELLED.is(failed.code())) {
                hub.publishRunAttention(sessionId, runId, "error", failed.code(), null, failed.message());
            }
        } else if (delivered instanceof RunCancelled) {
            hub.broadcastSnapshot();
        }
    }

    private static <T> T resolve(ObjectProvider<T> provider) {
        return provider == null ? null : provider.getIfAvailable();
    }

    public record PeerNotice(String peerSessionId, String message) {
    }
}
