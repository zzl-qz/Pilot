// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.permission;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.GuardianApprovalBroker;
import com.pilot.core.approval.GuardianApprovalReviewer;
import com.pilot.core.approval.GuardianAuditEvent;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.SecretScrubber;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelSettings;

/**
 * 服务端 Guardian 审批装配服务：按 Opt-in 配置将轻量只读模型、工具硬红线守卫与审计事件接入会话审批链路。
 *
 * <p>示例：{@code ApprovalBroker wrapped = guardianService.wrap(sessionApprovals, tools, () -> history, sink);}
 */
public final class GuardianApprovalService {
    private static final int MAX_AUDIT_HISTORY = 200;
    private static final int MAX_PARENT_STEPS = 6;
    private static final int MAX_STEP_CHARS = 240;

    private final GuardianApprovalProperties properties;
    private final ModelClient modelClient;
    private final ModelSettings modelSettings;
    private final Deque<GuardianAuditEvent> auditHistory = new ArrayDeque<>();

    /** 构造 Guardian 审批装配服务。示例：{@code new GuardianApprovalService(props, modelClient, modelSettings);} */
    public GuardianApprovalService(GuardianApprovalProperties properties, ModelClient modelClient,
        ModelSettings modelSettings) {
        this.properties = properties == null ? GuardianApprovalProperties.disabled() : properties;
        this.modelClient = modelClient;
        this.modelSettings = modelSettings;
    }

    /** 判断当前实例是否具备启用条件（显式开启且可用模型客户端非空）。示例：{@code if (service.isActive()) { ... }} */
    public boolean isActive() {
        return properties.isEnabled() && modelClient != null;
    }

    /** 会话级 Guardian 包装上下文：汇聚会话 ID、工具注册表、父会话历史与事件输出。 */
    public record WrapContext(String sessionId, ToolRegistry tools, Supplier<List<Message>> historySupplier,
        Consumer<SessionEvent> eventSink) {
        public WrapContext {
            sessionId = sessionId == null ? "" : sessionId.strip();
        }
    }

    /**
     * 按配置决定是否用 Guardian 装饰会话级审批代理；关闭时直接原样透传零开销。
     *
     * <p>示例：{@code ApprovalBroker broker = service.wrap(base, new WrapContext("s1", tools, () -> history, sink));}
     */
    public ApprovalBroker wrap(ApprovalBroker delegate, WrapContext context) {
        Objects.requireNonNull(delegate, "delegate must not be null");
        if (!isActive()) {
            return delegate;
        }
        WrapContext safe = context == null ? new WrapContext("", null, List::of, null) : context;
        ModelClient reviewClient = resolveReviewClient();
        Function<GuardianApprovalReviewer.ReviewRequest, String> hardRedlineChecker =
            buildHardRedlineChecker(safe.tools());
        GuardianApprovalReviewer reviewer = new GuardianApprovalReviewer(reviewClient, properties.effectiveTimeout(),
            properties.maxAllowRiskScore(), hardRedlineChecker);
        GuardianApprovalBroker.Options options = new GuardianApprovalBroker.Options(safe.sessionId(),
            ignored -> summarizeRecentSteps(safe.historySupplier() == null ? List.of() : safe.historySupplier().get()),
            event -> recordAndEmitAudit(event, safe.eventSink()), null);
        return new GuardianApprovalBroker(delegate, reviewer, options);
    }

    /** 返回近期记录的 Guardian 审计事件快照（按时间升序）。示例：{@code List<GuardianAuditEvent> logs = service.recentAuditEvents();} */
    public synchronized List<GuardianAuditEvent> recentAuditEvents() {
        return List.copyOf(auditHistory);
    }

    private ModelClient resolveReviewClient() {
        if (!(modelClient instanceof ModelClientProvider provider)) {
            return modelClient;
        }
        if (!properties.model().isBlank()) {
            return provider.forRunModel(properties.model());
        }
        if (modelSettings != null && !modelSettings.snapshot().childModel().isBlank()) {
            return provider.forRunModel(modelSettings.snapshot().childModel());
        }
        return provider.forRun();
    }

    private static Function<GuardianApprovalReviewer.ReviewRequest, String>
        buildHardRedlineChecker(ToolRegistry tools) {
        if (tools == null) {
            return ignored -> "";
        }
        return request -> {
            Tool target = tools.find(request.toolName()).orElse(null);
            if (target != null && target.hardBlocked(request.structuredArgs())) {
                return "工具 " + request.toolName() + " 命中硬红线守卫（CommandRiskGuard / hardBlocked）";
            }
            return "";
        };
    }

    private synchronized void recordAndEmitAudit(GuardianAuditEvent event, Consumer<SessionEvent> eventSink) {
        auditHistory.addLast(event);
        while (auditHistory.size() > MAX_AUDIT_HISTORY) {
            auditHistory.removeFirst();
        }
        if (eventSink == null || event.decision() == GuardianApprovalReviewer.Decision.ESCALATE_TO_USER) {
            return;
        }
        String action = event.decision() == GuardianApprovalReviewer.Decision.ALLOW ? "自动放行" : "安全拦截";
        String notice = "[Guardian 审批" + action + "] tool=" + event.toolName() + " riskScore=" + event.riskScore()
            + " reason=" + event.reason();
        eventSink.accept(new RunContinued(1, 1, notice));
    }

    static List<String> summarizeRecentSteps(List<Message> history) {
        if (history == null || history.isEmpty()) {
            return List.of();
        }
        List<String> steps = new ArrayList<>();
        for (int i = history.size() - 1; i >= 0 && steps.size() < MAX_PARENT_STEPS; i--) {
            String formatted = formatStep(history.get(i));
            if (!formatted.isEmpty()) {
                steps.add(formatted);
            }
        }
        List<String> chronological = new ArrayList<>(steps.size());
        for (int i = steps.size() - 1; i >= 0; i--) {
            chronological.add(steps.get(i));
        }
        return chronological;
    }

    private static String formatStep(Message message) {
        if (message == null || "system".equals(message.role())) {
            return "";
        }
        String content = message.content() == null ? "" : message.content().strip();
        if (content.isEmpty()) {
            return "";
        }
        String scrubbed = SecretScrubber.scrub(content.replace('\n', ' ').replace('\r', ' '));
        if (scrubbed.length() > MAX_STEP_CHARS) {
            scrubbed = scrubbed.substring(0, MAX_STEP_CHARS) + "...";
        }
        return message.role() + ": " + scrubbed;
    }
}
