package com.pilot.server.multi;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.ExecutionPolicy;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionTier;
import com.pilot.kit.util.Checks;

/**
 * 子代理工具与多智能体调度共享的事件转发、预算限流、模型路由和结论收口辅助。
 */
final class SubagentSupport {

    static final int MAX_SUMMARY_CHARS = 6_000; // 子代理返回摘要最大字符数

    private SubagentSupport() {
    }

    /**
     * 按显式白名单转发子代理事件到父 sink：
     * 子 run 的 assistant/run/plan/usage 事件不带 agentId，透传会污染父时间线或误判父任务终态。
     */
    static void forwardChildEvent(Consumer<SessionEvent> sink, SessionEvent event, String agentId,
        AtomicReference<RunCompleted> completion, boolean forwardApprovals) {
        // 子任务的结束事件只留给汇总结果时使用，不能让父会话跟着结束。
        if (event instanceof RunCompleted completed) {
            if (completion != null) {
                completion.set(completed);
            }
            return;
        }
        if (event instanceof ToolStarted started) {
            // 标上归属，前端才能把这些操作收进对应的子智能体，而不是混在主智能体的操作里。
            sink.accept(started.forAgent(agentId));
            return;
        }
        switch (event.type()) {
            case TOOL_COMPLETED, SUBAGENT_STARTED, SUBAGENT_FINISHED -> sink.accept(event);
            // 审批请求和处理结果都带上子代理编号，前端才能把两条事件对上。
            case APPROVAL_REQUIRED -> {
                if (forwardApprovals && event instanceof ApprovalRequired req) {
                    sink.accept(enrichApprovalRequired(req, agentId));
                }
            }
            case APPROVAL_RESOLVED -> {
                if (forwardApprovals && event instanceof ApprovalResolved res) {
                    sink.accept(
                        new ApprovalResolved(namespaceCallId(agentId, res.callId()), res.decision(), res.reason()));
                }
            }
            default -> {
            }
        }
    }

    /** 补全子代理归属与安全三层边界元数据，不再让前端仅靠 callId 字符串前缀猜测归属。 */
    static ApprovalRequired enrichApprovalRequired(ApprovalRequired req, String agentId) {
        String existingAgentId = text(req.agentId());
        String fallbackAgentId = text(agentId);
        String effectiveAgentId = existingAgentId;
        if (effectiveAgentId.isEmpty()) {
            effectiveAgentId = fallbackAgentId.isEmpty() ? null : fallbackAgentId;
        }
        PermissionTier resolvedTier = resolveSafetyTier(req);
        String safetyTier = !text(req.safetyTier()).isEmpty() ? text(req.safetyTier()) : resolvedTier.name();
        String reversibilityNote =
            !text(req.reversibilityNote()).isEmpty() ? text(req.reversibilityNote()) : resolvedTier.reversibilityNote();
        return new ApprovalRequired(namespaceCallId(agentId, req.callId()), req.name(), req.argsSummary(), req.args(),
            effectiveAgentId, safetyTier, reversibilityNote);
    }

    /** 审批请求没带可识别的风险级别时，再看工具是否要绕过沙箱或访问工作区外的文件。 */
    private static PermissionTier resolveSafetyTier(ApprovalRequired req) {
        PermissionTier parsed = PermissionTier.parse(req.safetyTier());
        if (parsed != null) {
            return parsed;
        }
        Map<String, Object> args = req.args();
        boolean unsandboxed = args != null
            && (Boolean.TRUE.equals(args.get("unsandboxed")) || "unsandboxed_once".equals(args.get("sandboxMode")));
        boolean outsideWorkspace = args != null && Boolean.TRUE.equals(args.get("outsideWorkspace"));
        return PermissionTier.classify(req.name(), args, true, false, unsandboxed, outsideWorkspace);
    }

    /** 控制台只留一行显示当前步骤，工具没给说明时至少显示工具名。 */
    static String stepSummary(ToolStarted started) {
        if (started == null) {
            return "";
        }
        String name = text(started.name());
        String summary = compactOneLine(started.summary(), 72);
        if (name.isEmpty()) {
            return summary;
        }
        return summary.isEmpty() ? "执行 " + name : "执行 " + name + " · " + summary;
    }

    /** 等待审批时只显示一小段参数，方便区分同一工具发起的多次请求。 */
    static String approvalStepSummary(ApprovalRequired req) {
        if (req == null) {
            return "等待审批";
        }
        String name = text(req.name());
        String summary = compactOneLine(req.argsSummary(), 60);
        if (name.isEmpty()) {
            return "等待审批";
        }
        return summary.isEmpty() ? "等待审批：" + name : "等待审批：" + name + " · " + summary;
    }

    private static String compactOneLine(String raw, int maxChars) {
        String one = raw == null ? "" : raw.replaceAll("\\s+", " ").strip();
        return one.length() <= maxChars ? one : one.substring(0, maxChars - 1) + "…";
    }

    /** 同一编号在登记和转发时都可能经过这里，已经带上本子代理前缀就不再重复加。 */
    static String namespaceCallId(String agentId, String callId) {
        if (agentId == null || agentId.isBlank() || callId == null || callId.startsWith(agentId + ":")) {
            return callId;
        }
        return agentId + ":" + callId;
    }

    /** 为并行前台子代理隔离审批 callId 命名空间，防止不同子代理发出同名 call_1 时在共享 ApprovalBroker 中冲突。 */
    static ApprovalBroker namespacedApprovals(ApprovalBroker delegate, String agentId) {
        if (delegate == null || agentId == null || agentId.isBlank()) {
            return delegate;
        }
        // 注册、查找和回复要用同一个带前缀的编号，否则审批通过了也唤不醒原来的工具。
        return new ApprovalBroker() {
            @Override
            public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                Map<String, Object> args) {
                return delegate.register(namespaceCallId(agentId, callId), toolName, argsSummary, args);
            }

            @Override
            public CompletableFuture<Boolean> register(String sessionId, String callId, String toolName,
                String argsSummary, Map<String, Object> args) {
                return delegate.register(sessionId, namespaceCallId(agentId, callId), toolName, argsSummary, args);
            }

            @Override
            public boolean resolve(String callId, boolean approved) {
                return delegate.resolve(namespaceCallId(agentId, callId), approved);
            }

            @Override
            public boolean resolve(String callId, boolean approved, String reason) {
                return delegate.resolve(namespaceCallId(agentId, callId), approved, reason);
            }

            @Override
            public String takeRejectionReason(String callId) {
                return delegate.takeRejectionReason(namespaceCallId(agentId, callId));
            }

            // 待审批列表仍由父会话统一提供，查单条记录时才补上子代理前缀。
            @Override
            public List<PendingApproval> pending() {
                return delegate.pending();
            }

            @Override
            public Optional<PendingApproval> find(String callId) {
                return delegate.find(namespaceCallId(agentId, callId));
            }
        };
    }

    /** 父任务可能同时收回多份报告，限制单份总结的长度，给其他任务留出空间。 */
    static String truncateSummary(String raw) {
        String summary = raw == null ? "" : raw.strip();
        if (summary.length() > MAX_SUMMARY_CHARS) {
            return summary.substring(0, MAX_SUMMARY_CHARS) + "…";
        }
        return summary;
    }

    /** 排除 AgentLoop 本地的兜底空模板，只有模型真正写出了阶段结论才按阶段交付结算。 */
    static boolean hasAuthoredConclusion(String closing, String code) {
        return !closing.isBlank() && !closing.startsWith("本轮未能完整结束（" + code + "）：");
    }

    static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /** 子代理提前结束时的结算抬头；步数上限与其它失败码用不同措辞，父代理据此决定补查多少。 */
    static String settlementNote(String code) {
        if (RunFailureCode.MAX_STEPS.is(code)) {
            return "达到探索步数上限（MAX_STEPS），以下为已收集证据的阶段结论；未核实部分由父代理按需补查";
        }
        return "提前结束（" + code + "），以下为已收集证据的阶段结论";
    }

    /** 收集子代理本次运行产生的改动路径与检查名，生产路径与独立单测路径共用同一口径。 */
    static class ArtifactCollector implements ExecutionPolicy {

        private final LinkedHashSet<String> changedPaths = new LinkedHashSet<>(); // 观测到的改动文件集合
        private final ArrayList<String> checks = new ArrayList<>(); // 观测到的已执行验证项列表

        @Override
        public void beforeRequest(List<Message> history) {
        }

        /** 反复改同一文件或跑同一项检查时，按第一次出现的顺序各记一次。 */
        @Override
        public void observed(ToolCall call, ToolExecutor.Outcome outcome) {
            if (outcome == null) {
                return;
            }
            changedPaths.addAll(outcome.changedPaths());
            for (String check : outcome.checks()) {
                if (!checks.contains(check)) {
                    checks.add(check);
                }
            }
        }

        @Override
        public String review(List<Message> history, Set<String> changedFiles, List<String> checks) {
            return null;
        }

        List<String> changedPaths() {
            return List.copyOf(changedPaths);
        }

        List<String> checks() {
            return List.copyOf(checks);
        }
    }

    /** 沿用父任务的系统要求和上下文限制，再追加子任务的职责并单独限制步数。 */
    static AgentLoop.Config subagentConfig(AgentLoop.Config parent, int maxSteps, String promptAddition) {
        int steps = Math.min(Math.max(2, parent.maxSteps()), maxSteps);
        String systemPrompt = parent.systemPrompt() == null || parent.systemPrompt().isBlank() ? promptAddition
            : parent.systemPrompt() + "\n\n" + promptAddition;
        return new AgentLoop.Config(steps, parent.repeatRemindAt(), parent.repeatAbortAt(), systemPrompt, List::of,
            parent.contextLimit(), false);
    }

    /** 没指定子任务模型才沿用父模型，明确选了却创建失败要把原因报出来。 */
    static ModelClient resolveRoutedClient(ModelClient fallback, String route,
        Function<String, ModelClient> routedModels) {
        if (route == null || route.isBlank()) {
            return fallback;
        }
        String name = route.strip();
        ModelClient routed = routedModels == null ? null : routedModels.apply(name);
        Checks.isNotNull(routed, () -> new IllegalStateException("子代理模型 " + name + " 未能创建"));
        return routed;
    }

    /** 每次调用模型前同时检查单个任务和整轮任务的请求次数。 */
    static ModelClient boundedClient(ModelClient delegate, int maxRequests, String childLimitMessage,
        AtomicInteger runRequests, int maxRequestsPerRun, String runLimitMessage, SpawnAgentTool.UsageSink usageSink) {
        AtomicInteger requests = new AtomicInteger();
        return MeteredModelClient.observeUsage(delegate, () -> {
            int count = requests.incrementAndGet();
            Checks.isTrue(count <= maxRequests,
                () -> new ExecutionPolicy.Stop(RunFailureCode.MAX_STEPS, childLimitMessage));
            // 单个任务已经超限时在上面就停下，不再占用其他子代理共用的次数。
            if (runRequests != null) {
                int total = runRequests.incrementAndGet();
                Checks.isTrue(total <= maxRequestsPerRun,
                    () -> new ExecutionPolicy.Stop(RunFailureCode.MAX_STEPS, runLimitMessage));
            }
            usageSink.beforeRequest();
        }, usageSink::afterRequest);
    }
}
