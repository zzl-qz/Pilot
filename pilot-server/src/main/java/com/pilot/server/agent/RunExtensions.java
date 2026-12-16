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
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.coordination.CoordinationEventRelay;
import com.pilot.server.coordination.SessionDelegationOrchestrator;
import com.pilot.server.desktop.DesktopViewportReset;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.interaction.InteractionHub;
import com.pilot.server.multi.SubagentService;
import com.pilot.server.schedule.ScheduleService;
import com.pilot.server.validation.VerificationPolicyService;

import lombok.extern.slf4j.Slf4j;

/**
 * 聚合 {@link AgentRunService} 的全部可选外围扩展协作者（工作树、跨会话协调、交互中心、浏览器接管、
 * 验证策略、完成门设置、定时唤醒、桌面视口复位与子代理取消），将 11 组零散 {@code @Autowired(required=false)}
 * 收敛为单一受控扩展面。
 *
 * <p>通过 {@link BeanFactory#getBeanProvider(Class)} 按需懒解析，避免与 {@link ScheduleService}
 * 等反向依赖 {@code RunStarter} 的组件产生循环依赖；轻量单元测试可通过 {@link #empty()} 创建空实现。
 */
@Component
@Slf4j
public class RunExtensions {
    private final ObjectProvider<GitWorktrees> worktrees;
    private final ObjectProvider<CoordinationEventRelay> coordinationEvents;
    private final ObjectProvider<QuestionBroker> questions;
    private final ObjectProvider<InteractionHub> interactionHub;
    private final ObjectProvider<BrowserHandoffBroker> browserHandoffs;
    private final ObjectProvider<VerificationPolicyService> verificationPolicies;
    private final ObjectProvider<CompletionGateSettings> completionGateSettings;
    private final ObjectProvider<ScheduleService> scheduleService;
    private final ObjectProvider<DesktopViewportReset> viewportReset;
    private final ObjectProvider<SubagentService> subagents;
    private final ObjectProvider<SessionCoordinationService> coordination;
    private final ObjectProvider<SessionDelegationOrchestrator> delegationOrchestrator;

    private volatile CompletionGateSettings completionGateOverride;

    @Autowired
    public RunExtensions(BeanFactory beanFactory) {
        this.worktrees = beanFactory.getBeanProvider(GitWorktrees.class);
        this.coordinationEvents = beanFactory.getBeanProvider(CoordinationEventRelay.class);
        this.questions = beanFactory.getBeanProvider(QuestionBroker.class);
        this.interactionHub = beanFactory.getBeanProvider(InteractionHub.class);
        this.browserHandoffs = beanFactory.getBeanProvider(BrowserHandoffBroker.class);
        this.verificationPolicies = beanFactory.getBeanProvider(VerificationPolicyService.class);
        this.completionGateSettings = beanFactory.getBeanProvider(CompletionGateSettings.class);
        this.scheduleService = beanFactory.getBeanProvider(ScheduleService.class);
        this.viewportReset = beanFactory.getBeanProvider(DesktopViewportReset.class);
        this.subagents = beanFactory.getBeanProvider(SubagentService.class);
        this.coordination = beanFactory.getBeanProvider(SessionCoordinationService.class);
        this.delegationOrchestrator = beanFactory.getBeanProvider(SessionDelegationOrchestrator.class);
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
        this.viewportReset = null;
        this.subagents = null;
        this.coordination = null;
        this.delegationOrchestrator = null;
    }

    /** 轻量单元测试使用的无外部协作者空实现。 */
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

    public void resetViewport(String sessionId) {
        DesktopViewportReset reset = resolve(viewportReset);
        if (reset != null) {
            reset.clear(sessionId);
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

    /** 运行结束时释放路径占用，并向等待的并发会话发送非阻塞提醒（绝不在锁内调用 steer）。 */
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

    /** 任意被委派会话运行结束/失败/中断/进入待审批时即时同步委派状态并按需唤醒主会话。 */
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
