package com.pilot.server.permission;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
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
import com.pilot.kit.util.Checks;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelSettings;

/**
 * 服务端 Guardian 审批装配服务：按 Opt-in 配置将轻量只读模型、工具硬红线守卫与审计事件接入会话审批链路。
 */
public class GuardianApprovalService {

    private static final int MAX_AUDIT_HISTORY = 200; // 内存中保留的近期审计事件上限
    private static final int MAX_PARENT_STEPS = 6; // 传给审查模型的父会话近期消息条数上限
    private static final int MAX_STEP_CHARS = 240; // 单条摘要消息截断字符数上限

    private final GuardianApprovalProperties properties; // Guardian 审批配置
    private final ModelClient modelClient; // 模型客户端或按运行模型路由的提供者
    private final ModelSettings modelSettings; // 运行时模型配置（用于回落 childModel）
    private final Deque<GuardianAuditEvent> auditHistory = new ArrayDeque<>(); // 近期审计事件环形队列

    /** 会话级 Guardian 包装上下文：汇聚会话 ID、工具注册表、父会话历史与事件输出。 */
    public record WrapContext(String sessionId, ToolRegistry tools, Supplier<List<Message>> historySupplier,
        Consumer<SessionEvent> eventSink) {
        public WrapContext {
            sessionId = sessionId == null ? "" : sessionId.strip();
        }
    }

    public GuardianApprovalService(GuardianApprovalProperties properties, ModelClient modelClient,
        ModelSettings modelSettings) {
        this.properties = properties == null ? GuardianApprovalProperties.disabled() : properties;
        this.modelClient = modelClient;
        this.modelSettings = modelSettings;
    }

    /** 判断当前实例是否具备启用条件（显式开启且可用模型客户端非空）。 */
    public boolean isActive() {
        return properties.isEnabled() && modelClient != null;
    }

    /** 按配置决定是否用 Guardian 装饰会话级审批代理；关闭时直接原样透传零开销。 */
    public ApprovalBroker wrap(ApprovalBroker delegate, WrapContext context) {
        Checks.isNotNull(delegate, "delegate 不能为空");
        // 未启用自动审查时，直接走原来的审批流程。
        if (!isActive()) {
            return delegate;
        }
        WrapContext safe = context == null ? new WrapContext("", null, List::of, null) : context;
        ModelClient reviewClient = resolveReviewClient();
        // 先把工具本身禁止的操作告诉审查方，模型的判断不能取代这道检查。
        Function<GuardianApprovalReviewer.ReviewRequest, String> hardRedlineChecker =
            buildHardRedlineChecker(safe.tools());
        GuardianApprovalReviewer reviewer = new GuardianApprovalReviewer(reviewClient, properties.effectiveTimeout(),
            properties.maxAllowRiskScore(), hardRedlineChecker);
        // 等真正发生审批再取最近几步，不能只看刚开始运行时的对话。
        GuardianApprovalBroker.Options options = new GuardianApprovalBroker.Options(safe.sessionId(),
            ignored -> summarizeRecentSteps(safe.historySupplier() == null ? List.of() : safe.historySupplier().get()),
            event -> recordAndEmitAudit(event, safe.eventSink()), null);
        return new GuardianApprovalBroker(delegate, reviewer, options);
    }

    /** 返回近期记录的 Guardian 审计事件快照（按时间升序）。 */
    public synchronized List<GuardianAuditEvent> recentAuditEvents() {
        return List.copyOf(auditHistory);
    }

    /** 先用专门指定的审查模型，没配时依次看子任务模型和当前运行模型。 */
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

    /** 按这次调用的具体参数询问工具，有些操作连自动批准都不允许。 */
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

    /** 每次判断都留记录，转给用户确认的请求不用再发一遍自动处理通知。 */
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

    /** 从最新消息往前取够最近几步，再按原来的时间顺序交给审查模型。 */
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
        Collections.reverse(steps);
        return steps;
    }

    /** 系统提示不当作操作记录，其他消息先去掉敏感信息再限制长度。 */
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
