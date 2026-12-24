package com.pilot.server.multi;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.browser.BrowserEvidenceRecorder;
import com.pilot.core.browser.BrowserHandoffBroker;
import com.pilot.core.browser.BrowserTool;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.SubagentFinished;
import com.pilot.core.event.SubagentStarted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.browser.BrowserRuntime;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器子代理运行时执行器：负责并发槽位控制、独立浏览器会话生命周期与子循环驱动。
 */
@Slf4j
class BrowserSubagentRunner {

    private static final PromptLibrary PROMPTS = PromptLibrary.standard();

    private final BrowserBackend backend; // 浏览器后端驱动
    private final String sessionId; // 父会话 ID
    private final String runId; // 父运行 ID
    private final PathValidator paths; // 工作区路径校验器
    private final ModelClient client; // 默认父级模型客户端
    private final PermissionGate permissionGate; // 权限门禁
    private final ApprovalBroker approvals; // 审批协调器
    private final AgentLoop.Config parentConfig; // 父代理循环配置
    private final Consumer<SessionEvent> events; // 父会话事件接收器
    private final BooleanSupplier cancelled; // 父任务取消信号
    private final SpawnAgentTool.UsageSink usageSink; // 子请求用量统计回调
    private final BrowserHandoffBroker handoffs; // 人工接管协调器
    private final BrowserEvidenceRecorder evidenceSink; // 浏览器证据落盘接收器
    private final BrowserSubagentTool.Budget budget; // 步数、派生与并发预算
    private final Semaphore parallelSlots; // 并行执行槽位

    private BiConsumer<String, List<BrowserEvidenceRecord>> hostObservations; // 宿主机观测记录回传口
    private Supplier<String> childRoute = () -> ""; // 浏览器子模型路由名提供器
    private Function<String, ModelClient> routedModels = name -> null; // 按路由名构造模型客户端
    private BooleanSupplier autoApprove = () -> false; // 是否自动放行低风险浏览器交互
    private BooleanSupplier autonomousLocalFence = () -> false; // 本地回环自治围栏开关
    private Consumer<BrowserTool.BrowserRuntimeHealth> runtimeHealthListener; // 浏览器运行健康监听器
    private BiPredicate<String, Map<String, Object>> siteTrust = (action, args) -> false; // 站点信任判定
    private Predicate<String> domainAllowed; // 外网域名白名单校验器

    BrowserSubagentRunner(BrowserSubagentTool.Dependencies dependencies, BrowserSubagentTool.Budget budget) {
        Checks.isNotNull(dependencies, "dependencies 不能为空");
        this.backend = Checks.isNotNull(dependencies.backend(), "backend 不能为空");
        this.sessionId = Copies.trimmedOr(dependencies.sessionId(), "default");
        this.runId = Copies.trimmed(dependencies.runId());
        this.paths = Checks.isNotNull(dependencies.paths(), "paths 不能为空");
        this.client = Checks.isNotNull(dependencies.client(), "client 不能为空");
        this.permissionGate = Checks.isNotNull(dependencies.permissionGate(), "permissionGate 不能为空");
        this.approvals = Checks.isNotNull(dependencies.approvals(), "approvals 不能为空");
        this.parentConfig = Checks.isNotNull(dependencies.config(), "config 不能为空");
        this.events = Checks.isNotNull(dependencies.events(), "events 不能为空");
        this.cancelled = Checks.isNotNull(dependencies.cancelled(), "cancelled 不能为空");
        this.usageSink = dependencies.usageSink() == null ? SpawnAgentTool.UsageSink.none() : dependencies.usageSink();
        this.handoffs = dependencies.handoffs();
        this.evidenceSink = dependencies.evidenceSink() == null ? BrowserEvidenceRecorder.none()
            : dependencies.evidenceSink();
        this.budget = budget == null ? BrowserSubagentTool.Budget.DEFAULT : budget;
        this.parallelSlots = new Semaphore(this.budget.maxConcurrent());
    }

    String sessionId() {
        return sessionId;
    }

    BrowserSubagentTool.Budget budget() {
        return budget;
    }

    Availability availability() {
        return backend.availability();
    }

    BrowserSubagentSessionPool sessionPool() {
        return BrowserSubagentTool.sessionPoolFor(sessionId);
    }

    void setChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        this.childRoute = route == null ? () -> "" : route;
        this.routedModels = models == null ? name -> null : models;
    }

    void setHostObservations(BiConsumer<String, List<BrowserEvidenceRecord>> sink) {
        this.hostObservations = sink;
    }

    void setAutoApprove(BooleanSupplier autoApprove) {
        this.autoApprove = autoApprove == null ? () -> false : autoApprove;
    }

    void setAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        this.autonomousLocalFence = autonomousLocalFence == null ? () -> false : autonomousLocalFence;
    }

    void setRuntimeHealthListener(Consumer<BrowserTool.BrowserRuntimeHealth> listener) {
        this.runtimeHealthListener = listener;
    }

    void setSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        this.siteTrust = trust == null ? (action, args) -> false : trust;
    }

    void setDomainAllowlist(Predicate<String> allowed) {
        this.domainAllowed = allowed;
    }

    ToolResult run(BrowserSubagentTool.Invocation invocation) {
        String task = invocation.getTask();
        String agentId = invocation.getAgentId();
        String browserSessionId = invocation.getBrowserSessionId();
        String label = invocation.getLabel();
        List<Message> priorHistory = invocation.getPriorHistory();

        // 子循环会绑定自己的调用编号，必须在进入前取得父调用编号
        String parentCallId = ToolCallScope.callId();
        registerChildSession(browserSessionId, agentId, label);
        events.accept(new SubagentStarted(agentId, task, label));

        CopyOnWriteArrayList<BrowserEvidenceRecord> captured = new CopyOnWriteArrayList<>();
        BrowserEvidenceRecorder localRecorder = record -> {
            if (record != null) {
                captured.add(record);
                evidenceSink.record(record);
            }
        };

        boolean slotHeld = false;
        boolean recordingStarted = false;
        boolean retainedForResume = false;
        String routedModelName = "";
        try {
            slotHeld = acquireParallelSlot();
            if (!slotHeld) {
                forgetIfNotHandedOff(agentId, captured);
                return finishCancelledSlotWait(agentId);
            }
            recordingStarted = BrowserSubagentRecording.shouldStart(backend, invocation)
                && BrowserSubagentRecording.start(backend, browserSessionId);
            ToolRegistry childTools = isolatedChildTools(browserSessionId, agentId, localRecorder);
            AgentLoop.Config childConfig = buildChildConfig();
            String requestedModel = childRoute.get();
            ModelClient childClient = SubagentSupport.resolveRoutedClient(client, requestedModel, routedModels);
            routedModelName = childClient == client ? "default" : requestedModel.strip();
            ApprovalBroker childApprovals = SubagentSupport.namespacedApprovals(approvals, agentId);
            AgentLoop loop = new AgentLoop(boundedClient(childClient), childTools, permissionGate, childApprovals,
                childConfig, cancelled::getAsBoolean);
            String prompt = BrowserSubagentTool.buildPrompt(task, invocation.getUrl(), invocation.getBackground(),
                invocation.isExternal(), invocation.getPurpose(), invocation.getResumed() != null);
            AgentLoop.Result result = ModelRequestScope.within("browser", null, false, () -> loop.run(prompt,
                priorHistory, event -> SubagentSupport.forwardChildEvent(events, event, agentId, null, true)));
            if (recordingStarted) {
                BrowserSubagentRecording.stop(backend, sessionId, runId, browserSessionId, agentId, localRecorder,
                    !captured.isEmpty());
                recordingStarted = false;
            }
            if (!result.failed() && !cancelled.getAsBoolean()) {
                retainedForResume = rememberContext(agentId, browserSessionId, label, result);
            } else {
                forgetIfNotHandedOff(agentId, captured);
            }
            ToolResult completed = completeSubagent(result, invocation, routedModelName, captured);
            if (hostObservations != null && !parentCallId.isBlank() && !result.failed() && !cancelled.getAsBoolean()) {
                hostObservations.accept(parentCallId, List.copyOf(captured));
            }
            return completed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            forgetIfNotHandedOff(agentId, captured);
            String report = "ERROR: 浏览器子代理等待执行槽位时被中断";
            events.accept(new SubagentFinished(agentId, report, false, "INTERRUPTED", false));
            return ToolResult.text(report);
        } catch (RuntimeException e) {
            if (recordingStarted) {
                BrowserSubagentRecording.stop(backend, sessionId, runId, browserSessionId, agentId, localRecorder,
                    !captured.isEmpty());
                recordingStarted = false;
            }
            forgetIfNotHandedOff(agentId, captured);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            BrowserSubagentHostFacts.Report facts = BrowserSubagentHostFacts.buildReport(agentId, browserSessionId,
                routedModelName, captured);
            String report = "ERROR: 浏览器子代理异常：" + message + facts.getScreenshotSummary() + facts.getHostFacts()
                + "\nagent_id: " + agentId;
            events.accept(new SubagentFinished(agentId, report, false, "RUNTIME_ERROR", false));
            return ToolResult.text(report);
        } finally {
            if (recordingStarted) {
                BrowserSubagentRecording.stop(backend, sessionId, runId, browserSessionId, agentId, localRecorder,
                    false);
            }
            try {
                backend.releaseTurnControl(browserSessionId);
            } catch (RuntimeException releaseError) {
                log.debug("释放浏览器子代理控制态失败（可能已关闭）: session={}", browserSessionId, releaseError);
            }
            if (!retainedForResume && !needsUserHandoff(captured)) {
                closeSubagentSession(browserSessionId);
            }
            if (slotHeld) {
                parallelSlots.release();
            }
        }
    }

    private boolean acquireParallelSlot() throws InterruptedException {
        while (!cancelled.getAsBoolean()) {
            if (parallelSlots.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }

    private ToolResult finishCancelledSlotWait(String agentId) {
        String report = "ERROR: 浏览器子代理等待执行槽位时已取消";
        events.accept(new SubagentFinished(agentId, report, false, "CANCELLED", false));
        return ToolResult.text(report);
    }

    private AgentLoop.Config buildChildConfig() {
        AgentLoop.Config baseChildConfig = SubagentSupport.subagentConfig(parentConfig, budget.maxSteps(),
            PROMPTS.get("subagent/browser").strip());
        int browserRepeatRemind =
            baseChildConfig.repeatRemindAt() > 0 ? Math.min(baseChildConfig.repeatRemindAt(), 2) : 2;
        int browserRepeatAbort = baseChildConfig.repeatAbortAt() > 0 ? Math.min(baseChildConfig.repeatAbortAt(), 4) : 4;
        return new AgentLoop.Config(baseChildConfig.maxSteps(), browserRepeatRemind,
            Math.max(browserRepeatRemind + 1, browserRepeatAbort), baseChildConfig.systemPrompt(), List::of,
            baseChildConfig.contextLimit(), false);
    }

    private ToolResult completeSubagent(AgentLoop.Result result, BrowserSubagentTool.Invocation invocation,
        String routedModelName, List<BrowserEvidenceRecord> captured) {
        String agentId = invocation.getAgentId();
        BrowserSubagentHostFacts.Report facts = BrowserSubagentHostFacts.buildReport(agentId,
            invocation.getBrowserSessionId(), routedModelName, captured);
        String screenshotSummary = facts.getScreenshotSummary();
        String hostFacts = facts.getHostFacts();
        String closing = SubagentSupport.truncateSummary(BrowserSubagentTool.sanitizeConclusion(result.finalText()));
        if (result.failed()) {
            String code = result.failureCode() == null ? "UNKNOWN" : result.failureCode();
            boolean authored = SubagentSupport.hasAuthoredConclusion(closing, code);
            String report = authored ? "[浏览器子代理阶段结算：" + code + "]\n\n" + closing + screenshotSummary + hostFacts
                : "ERROR: 浏览器子代理未完成：" + code + screenshotSummary + hostFacts;
            events.accept(new SubagentFinished(agentId, report, false, code, authored));
            return ToolResult.text(report + "\nagent_id: " + agentId);
        }
        String body = closing.isBlank() ? "浏览器子代理已完成操作。" : closing;
        String report = body + screenshotSummary + hostFacts + "\nagent_id: " + agentId;
        events.accept(new SubagentFinished(agentId, report, true, "COMPLETED", false));
        return ToolResult.text(report);
    }

    private void registerChildSession(String browserSessionId, String agentId, String label) {
        BrowserRuntime runtime = BrowserRuntime.unwrap(backend);
        if (runtime != null) {
            runtime.registerChildSession(sessionId, browserSessionId, agentId, label);
        }
    }

    private void closeSubagentSession(String browserSessionId) {
        try {
            BrowserRuntime runtime = BrowserRuntime.unwrap(backend);
            if (runtime != null) {
                runtime.unregisterChildSession(browserSessionId);
            }
            backend.closeSession(browserSessionId);
        } catch (RuntimeException closeError) {
            log.debug("清理浏览器子代理页面/空间失败: session={}", browserSessionId, closeError);
        }
    }

    private ToolRegistry isolatedChildTools(String browserSessionId, String agentId, BrowserEvidenceRecorder recorder) {
        ToolRegistry registry = new ToolRegistry();
        BrowserTool browserTool = new BrowserTool(backend, browserSessionId, paths)
            .withRunContext(sessionId, runId, agentId).withAllowEvaluate(false).withAutoApprove(autoApprove)
            .withAutonomousLocalFence(autonomousLocalFence).withRuntimeHealthListener(runtimeHealthListener)
            .withSiteTrust(siteTrust).withHandoffBroker(handoffs).withEvidenceRecorder(recorder);
        if (domainAllowed != null) {
            browserTool.withDomainAllowlist(domainAllowed);
        }
        registry.register(browserTool);
        registry.enable(List.of(ToolNames.BROWSER));
        return registry;
    }

    private ModelClient boundedClient(ModelClient delegate) {
        int maxRequests = budget.maxSteps() + 1;
        ModelClient bounded = SubagentSupport.boundedClient(delegate, maxRequests,
            "浏览器子代理已达到模型请求上限 " + maxRequests + "，返回已核实证据。", null, 0, "", usageSink);
        return BrowserSubagentHostFacts.withScreenshotWindow(bounded, BrowserSubagentTool.MAX_RETAINED_SCREENSHOTS);
    }

    private void forgetIfNotHandedOff(String agentId, List<BrowserEvidenceRecord> captured) {
        if (!needsUserHandoff(captured)) {
            sessionPool().remove(agentId);
        }
    }

    private boolean rememberContext(String agentId, String browserSessionId, String label, AgentLoop.Result result) {
        if (result == null || result.conversation() == null || result.conversation().isEmpty()) {
            return false;
        }
        List<BrowserSubagentSessionPool.SubagentContext> evicted =
            sessionPool().remember(new BrowserSubagentSessionPool.SubagentContext(agentId, browserSessionId, label,
                List.copyOf(result.conversation()), () -> closeSubagentSession(browserSessionId)));
        for (BrowserSubagentSessionPool.SubagentContext removed : evicted) {
            removed.closeSessionQuietly();
        }
        return true;
    }

    private static boolean needsUserHandoff(List<BrowserEvidenceRecord> captured) {
        if (captured == null || captured.isEmpty()) {
            return false;
        }
        BrowserEvidenceRecord last = captured.getLast();
        return "handoff".equals(last.status()) || ("blocked".equals(last.status()) && !last.gateKind().isBlank());
    }
}
