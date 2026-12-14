package com.pilot.server.multi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.browser.BrowserCommand;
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
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.server.browser.BrowserRuntime;

import lombok.extern.slf4j.Slf4j;

/**
 * {@code browser_agent}：独立隔离的浏览器子代理工具。
 *
 * <p>每个子代理拥有干净独立的浏览器上下文（{@code sessionId::browser::agentId}）与独立对话历史，
 * 只暴露禁用了任意脚本 {@code evaluate} 的结构化 {@code browser} 工具，
 * 执行完毕后仅将简洁结论与宿主机核验摘要 {@code <browser_host_facts>} 回传给主代理
 * （不把原始页面截图、完整 HTML 或 DOM 树塞进主对话上下文）。
 */
@Slf4j
@ToolMeta(name = ToolNames.BROWSER_AGENT, parallelSafe = true)
public final class BrowserSubagentTool extends BoundTool.ParallelReadOnly<BrowserSubagentTool.Args> {
    public record Args(@Param(desc = "要由浏览器子代理完成的页面任务、验证步骤或验收要求") String task,
        @Param(desc = "可选起始 URL（本机回环地址或外网公开 HTTPS）", required = false) String url,
        @Param(desc = "完成任务所需的必要背景信息（子代理不继承主对话历史，可在此补充前置条件、测试账号或接口预期）", required = false) String background,
        @Param(desc = "起始页面属于外网公开 HTTPS 时设为 true", required = false) Boolean external,
        @Param(desc = "外网浏览或交互的目的说明，便于用户审批与记录", required = false) String purpose,
        @Param(desc = "复用已有浏览器子代理（填入上次返回的 agent_id），继续其原页面与上下文", required = false) String resume_agent_id,
        @Param(desc = "在界面浏览器泳道显示的简短名称，例如「移动端回归」", required = false) String label) {
    }

    public static final int DEFAULT_MAX_STEPS = 20;
    public static final int DEFAULT_MAX_SPAWNS_PER_RUN = 4;
    public static final int DEFAULT_MAX_CONCURRENT = 3;
    private static final int MAX_RETAINED_CONTEXTS = 3;
    private static final int MAX_CACHED_SESSIONS = 64;
    /** 有界 LRU 会话上下文池：未主动清理历史会话时按最久未用自动淘汰，防止长期运行内存无界增长。 */
    private static final Map<String, SessionPool> SESSION_POOLS = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, SessionPool> eldest) {
            return size() > MAX_CACHED_SESSIONS;
        }
    };
    private static final PromptLibrary PROMPTS = PromptLibrary.standard();
    private static final Pattern RAW_HTML_DOC =
        Pattern.compile("(?is)<!doctype\\s+html[^>]*>[\\s\\S]*|<html\\b[^>]*>[\\s\\S]*?</html>");
    private static final Pattern RAW_DATA_IMAGE =
        Pattern.compile("data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\\r\\n]{64,}");

    public record Budget(int maxSteps, int maxSpawnsPerRun, int maxConcurrent) {
        public static final Budget DEFAULT =
            new Budget(DEFAULT_MAX_STEPS, DEFAULT_MAX_SPAWNS_PER_RUN, DEFAULT_MAX_CONCURRENT);

        public Budget {
            maxSteps = maxSteps < 2 ? DEFAULT_MAX_STEPS : Math.min(maxSteps, 60);
            maxSpawnsPerRun = maxSpawnsPerRun < 1 ? DEFAULT_MAX_SPAWNS_PER_RUN : Math.min(maxSpawnsPerRun, 16);
            maxConcurrent = maxConcurrent < 1 ? DEFAULT_MAX_CONCURRENT : Math.min(maxConcurrent, 8);
        }
    }

    private record SubagentContext(String agentId, String browserSessionId, String label, List<Message> messages) {
    }

    private static final class SessionPool {
        private final Map<String, SubagentContext> contexts = new LinkedHashMap<>();
        private final Deque<String> order = new ArrayDeque<>();
    }

    /** 会话删除或重置时释放跨轮保留的浏览器子代理上下文缓存。 */
    public static void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        synchronized (SESSION_POOLS) {
            SESSION_POOLS.remove(sessionId.strip());
        }
    }

    static int cachedSessionCount() {
        synchronized (SESSION_POOLS) {
            return SESSION_POOLS.size();
        }
    }

    static SessionPool sessionPoolFor(String sessionId) {
        synchronized (SESSION_POOLS) {
            return SESSION_POOLS.computeIfAbsent(sessionId, ignored -> new SessionPool());
        }
    }

    public record Dependencies(BrowserBackend backend, String sessionId, String runId, PathValidator paths,
        ModelClient client, PermissionGate permissionGate, ApprovalBroker approvals, AgentLoop.Config config,
        Consumer<SessionEvent> events, BooleanSupplier cancelled, SpawnAgentTool.UsageSink usageSink,
        BrowserHandoffBroker handoffs, BrowserEvidenceRecorder evidenceSink) {
    }

    private final BrowserBackend backend;
    private final String sessionId;
    private final String runId;
    private final PathValidator paths;
    private final ModelClient client;
    private final PermissionGate permissionGate;
    private final ApprovalBroker approvals;
    private final AgentLoop.Config parentConfig;
    private final Consumer<SessionEvent> events;
    private final BooleanSupplier cancelled;
    private final SpawnAgentTool.UsageSink usageSink;
    private final BrowserHandoffBroker handoffs;
    private final BrowserEvidenceRecorder evidenceSink;
    private BiConsumer<String, List<BrowserEvidenceRecord>> hostObservations;
    private final Budget budget;
    private final Semaphore parallelSlots;
    private Supplier<String> childRoute = () -> "";
    private Function<String, ModelClient> routedModels = name -> null;
    private BooleanSupplier autoApprove = () -> false;
    private BiPredicate<String, Map<String, Object>> siteTrust = (action, args) -> false;
    private Predicate<String> domainAllowed;
    private final AtomicInteger runSpawns = new AtomicInteger();

    private SessionPool sessionPool() {
        return sessionPoolFor(sessionId);
    }

    public BrowserSubagentTool(Dependencies dependencies) {
        this(dependencies, Budget.DEFAULT);
    }

    public BrowserSubagentTool(Dependencies dependencies, Budget budget) {
        super(Args.class);
        BrowserBackend backend = dependencies.backend();
        String sessionId = dependencies.sessionId();
        String runId = dependencies.runId();
        PathValidator paths = dependencies.paths();
        ModelClient client = dependencies.client();
        PermissionGate permissionGate = dependencies.permissionGate();
        ApprovalBroker approvals = dependencies.approvals();
        AgentLoop.Config config = dependencies.config();
        Consumer<SessionEvent> events = dependencies.events();
        BooleanSupplier cancelled = dependencies.cancelled();
        SpawnAgentTool.UsageSink usageSink = dependencies.usageSink();
        BrowserHandoffBroker handoffs = dependencies.handoffs();
        BrowserEvidenceRecorder evidenceSink = dependencies.evidenceSink();
        this.backend = Objects.requireNonNull(backend, "backend must not be null");
        this.sessionId = sessionId == null || sessionId.isBlank() ? "default" : sessionId.strip();
        this.runId = runId == null ? "" : runId.strip();
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.permissionGate = Objects.requireNonNull(permissionGate, "permissionGate must not be null");
        this.approvals = Objects.requireNonNull(approvals, "approvals must not be null");
        this.parentConfig = Objects.requireNonNull(config, "config must not be null");
        this.events = Objects.requireNonNull(events, "events must not be null");
        this.cancelled = Objects.requireNonNull(cancelled, "cancelled must not be null");
        this.usageSink = usageSink == null ? SpawnAgentTool.UsageSink.none() : usageSink;
        this.handoffs = handoffs;
        this.evidenceSink = evidenceSink == null ? BrowserEvidenceRecorder.none() : evidenceSink;
        this.budget = budget == null ? Budget.DEFAULT : budget;
        this.parallelSlots = new Semaphore(this.budget.maxConcurrent());
    }

    public BrowserSubagentTool withChildRoute(Supplier<String> route, Function<String, ModelClient> models) {
        childRoute = route == null ? () -> "" : route;
        routedModels = models == null ? name -> null : models;
        return this;
    }

    public BrowserSubagentTool withHostObservations(BiConsumer<String, List<BrowserEvidenceRecord>> sink) {
        this.hostObservations = sink;
        return this;
    }

    public BrowserSubagentTool withAutoApprove(BooleanSupplier autoApprove) {
        this.autoApprove = autoApprove == null ? () -> false : autoApprove;
        return this;
    }

    public BrowserSubagentTool withSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        this.siteTrust = trust == null ? (action, args) -> false : trust;
        return this;
    }

    public BrowserSubagentTool withDomainAllowlist(Predicate<String> allowed) {
        this.domainAllowed = allowed;
        return this;
    }

    /** 子代理内部每步仍受 PermissionGate 与 ApprovalBroker 保护，工具委派本身不阻塞 READ_ONLY/ASK 规划。 */
    @Override
    public Availability availability() {
        return backend.availability();
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Args args) {
        Invocation invocation = invocation(args);
        if (invocation.error() != null) {
            return ToolResult.text(invocation.error());
        }
        return runSubagent(invocation);
    }

    private ToolResult runSubagent(Invocation invocation) {
        String task = invocation.task();
        String url = invocation.url();
        boolean external = invocation.external();
        String purpose = invocation.purpose();
        SubagentContext resumed = invocation.resumed();
        String agentId = invocation.agentId();
        String browserSessionId = invocation.browserSessionId();
        String label = invocation.label();
        List<Message> priorHistory = invocation.priorHistory();
        // 子循环绑定自己的调用编号，必须在进入前取得父调用的编号。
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
        String routedModelName = "";
        try {
            slotHeld = acquireParallelSlot();
            if (!slotHeld) {
                return finishCancelledSlotWait(agentId);
            }
            recordingStarted = startProcessRecording(browserSessionId);
            ToolRegistry childTools = isolatedChildTools(browserSessionId, agentId, localRecorder);
            AgentLoop.Config childConfig = buildChildConfig();
            String requestedModel = childRoute.get();
            ModelClient childClient = SubagentSupport.resolveRoutedClient(client, requestedModel, routedModels);
            routedModelName = childClient == client ? "default" : requestedModel.strip();
            ApprovalBroker childApprovals = SubagentSupport.namespacedApprovals(approvals, agentId);
            AgentLoop loop = new AgentLoop(boundedClient(childClient), childTools, permissionGate, childApprovals,
                childConfig, cancelled::getAsBoolean);
            String prompt = buildPrompt(task, url, invocation.background(), external, purpose, resumed != null);
            AgentLoop.Result result = ModelRequestScope.within("browser", null, false, () -> loop.run(prompt,
                priorHistory, event -> SubagentSupport.forwardChildEvent(events, event, agentId, null, true)));
            ToolResult completed =
                completeSubagent(result, invocation, routedModelName, captured, localRecorder, recordingStarted);
            if (hostObservations != null && !parentCallId.isBlank() && !result.failed() && !cancelled.getAsBoolean()) {
                hostObservations.accept(parentCallId, List.copyOf(captured));
            }
            return completed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String report = "ERROR: 浏览器子代理等待执行槽位时被中断";
            events.accept(new SubagentFinished(agentId, report, false, "INTERRUPTED", false));
            return ToolResult.text(report);
        } catch (RuntimeException e) {
            if (recordingStarted) {
                stopProcessRecording(browserSessionId, agentId, localRecorder, !captured.isEmpty());
                recordingStarted = false;
            }
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            String report = "ERROR: 浏览器子代理异常：" + message
                + buildHostFacts(agentId, browserSessionId, routedModelName, captured) + "\nagent_id: " + agentId;
            events.accept(new SubagentFinished(agentId, report, false, "RUNTIME_ERROR", false));
            return ToolResult.text(report);
        } finally {
            if (recordingStarted) {
                stopProcessRecording(browserSessionId, agentId, localRecorder, false);
            }
            try {
                backend.setAgentControl(browserSessionId, false, "", false);
            } catch (RuntimeException releaseError) {
                log.debug("释放浏览器子代理控制态失败（可能已关闭）: session={}", browserSessionId, releaseError);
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
        AgentLoop.Config baseChildConfig =
            SubagentSupport.subagentConfig(parentConfig, budget.maxSteps(), PROMPTS.get("subagent/browser").strip());
        int browserRepeatRemind =
            baseChildConfig.repeatRemindAt() > 0 ? Math.min(baseChildConfig.repeatRemindAt(), 2) : 2;
        int browserRepeatAbort = baseChildConfig.repeatAbortAt() > 0 ? Math.min(baseChildConfig.repeatAbortAt(), 4) : 4;
        return new AgentLoop.Config(baseChildConfig.maxSteps(), browserRepeatRemind,
            Math.max(browserRepeatRemind + 1, browserRepeatAbort), baseChildConfig.systemPrompt(), List::of,
            baseChildConfig.contextLimit(), false);
    }

    private ToolResult completeSubagent(AgentLoop.Result result, Invocation invocation, String routedModelName,
        List<BrowserEvidenceRecord> captured, BrowserEvidenceRecorder recorder, boolean recordingStarted) {
        String agentId = invocation.agentId();
        String browserSessionId = invocation.browserSessionId();
        rememberContext(agentId, browserSessionId, invocation.label(), result);
        if (recordingStarted) {
            stopProcessRecording(browserSessionId, agentId, recorder, !captured.isEmpty());
        }
        String hostFacts = buildHostFacts(agentId, browserSessionId, routedModelName, captured);
        String closing = SubagentSupport.truncateSummary(sanitizeConclusion(result.finalText()));
        if (result.failed()) {
            String code = result.failureCode() == null ? "UNKNOWN" : result.failureCode();
            boolean authored = SubagentSupport.hasAuthoredConclusion(closing, code);
            String report = authored ? "[浏览器子代理阶段结算：" + code + "]\n\n" + closing + hostFacts
                : "ERROR: 浏览器子代理未完成：" + code + hostFacts;
            events.accept(new SubagentFinished(agentId, report, false, code, authored));
            return ToolResult.text(report + "\nagent_id: " + agentId);
        }
        String body = closing.isBlank() ? "浏览器子代理已完成操作。" : closing;
        String report = body + hostFacts + "\nagent_id: " + agentId;
        events.accept(new SubagentFinished(agentId, report, true, "COMPLETED", false));
        return ToolResult.text(report);
    }

    private record Invocation(String task, String url, String background, boolean external, String purpose,
        SubagentContext resumed, String agentId, String browserSessionId, String label, List<Message> priorHistory,
        String error) {
    }

    private Invocation invocation(Args args) {
        String task = args == null ? "" : args.task();
        if (task.isBlank()) {
            return new Invocation(task, "", "", false, "", null, "", "", "", List.of(), "ERROR: task 不能为空");
        }
        String resumeId = args == null || args.resume_agent_id() == null ? "" : args.resume_agent_id();
        SubagentContext resumed = null;
        if (!resumeId.isBlank()) {
            SessionPool pool = sessionPool();
            synchronized (pool) {
                resumed = pool.contexts.get(resumeId);
            }
            if (resumed == null) {
                return new Invocation(task, "", "", false, "", null, "", "", "", List.of(),
                    "ERROR: 没有找到浏览器子代理 " + resumeId + " 的已有上下文，无法续跑");
            }
        } else if (runSpawns.incrementAndGet() > budget.maxSpawnsPerRun()) {
            return new Invocation(task, "", "", false, "", null, "", "", "", List.of(), "ERROR: 本轮浏览器子代理创建次数已达上限 "
                + budget.maxSpawnsPerRun() + " 次；请基于现有结果汇总交付，或传入 resume_agent_id 复用已有浏览器子代理。");
        }
        String agentId = resumed != null ? resumed.agentId() : "bagent_" + UUID.randomUUID().toString().substring(0, 8);
        String browserSessionId = resumed != null ? resumed.browserSessionId() : sessionId + "::browser::" + agentId;
        String requestedLabel = args == null || args.label() == null ? "" : args.label();
        String label = !requestedLabel.isBlank() ? requestedLabel : resumed != null && !resumed.label().isBlank()
            ? resumed.label() : task.length() > 16 ? task.substring(0, 16) + "…" : task;
        String requestedUrl = args == null || args.url() == null ? "" : args.url().strip();
        boolean isExternal =
            (args != null && Boolean.TRUE.equals(args.external())) || BrowserCommand.isExternalUrl(requestedUrl);
        String requestedPurpose = args == null || args.purpose() == null ? "" : args.purpose().strip();
        String effectivePurpose = !requestedPurpose.isBlank() ? requestedPurpose : (isExternal ? task.strip() : "");
        return new Invocation(task, requestedUrl, args == null || args.background() == null ? "" : args.background(),
            isExternal, effectivePurpose, resumed, agentId, browserSessionId, label,
            resumed == null ? List.of() : resumed.messages(), null);
    }

    private void registerChildSession(String browserSessionId, String agentId, String label) {
        if (backend instanceof BrowserRuntime runtime) {
            runtime.registerChildSession(sessionId, browserSessionId, agentId, label);
        }
    }

    private ToolRegistry isolatedChildTools(String browserSessionId, String agentId, BrowserEvidenceRecorder recorder) {
        ToolRegistry registry = new ToolRegistry();
        BrowserTool browserTool = new BrowserTool(backend, browserSessionId, paths)
            .withRunContext(sessionId, runId, agentId).withAllowEvaluate(false).withAutoApprove(autoApprove)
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
        return SubagentSupport.boundedClient(delegate, maxRequests, "浏览器子代理已达到模型请求上限 " + maxRequests + "，返回已核实证据。",
            null, 0, "", usageSink);
    }

    private void rememberContext(String agentId, String browserSessionId, String label, AgentLoop.Result result) {
        if (result == null || result.conversation() == null || result.conversation().isEmpty()) {
            return;
        }
        List<SubagentContext> evicted = new ArrayList<>();
        SessionPool pool = sessionPool();
        synchronized (pool) {
            pool.order.remove(agentId);
            pool.order.addLast(agentId);
            pool.contexts.put(agentId,
                new SubagentContext(agentId, browserSessionId, label, List.copyOf(result.conversation())));
            while (pool.order.size() > MAX_RETAINED_CONTEXTS) {
                String oldestId = pool.order.pollFirst();
                if (oldestId != null && !oldestId.equals(agentId)) {
                    SubagentContext removed = pool.contexts.remove(oldestId);
                    if (removed != null) {
                        evicted.add(removed);
                    }
                }
            }
        }
        for (SubagentContext removed : evicted) {
            if (backend instanceof BrowserRuntime runtime) {
                runtime.unregisterChildSession(removed.browserSessionId());
            }
            backend.closeSession(removed.browserSessionId());
        }
    }

    private static String buildPrompt(String task, String url, String background, boolean external, String purpose,
        boolean resuming) {
        StringBuilder sb = new StringBuilder();
        if (resuming) {
            sb.append("继续同一浏览器子代理任务（保留原页面与登录状态；先 observe 视觉确认当前状态再按需继续）。\n");
        }
        sb.append("任务目标：").append(task);
        if (background != null && !background.isBlank()) {
            sb.append("\n必要背景：").append(background.strip());
        }
        if (!url.isBlank()) {
            sb.append("\n起始地址：").append(url);
            if (external) {
                sb.append("（external=true）");
            }
            sb.append("\n建议首步直接调用 browser(action=\"navigate\", url=..., observeAfter=true) 一次拿到带元素编号角标的视口截图与交互清单。");
        }
        if (!purpose.isBlank()) {
            sb.append("\n目的说明：").append(purpose);
        }
        return sb.toString();
    }

    static String buildHostFacts(String agentId, String browserSessionId, List<BrowserEvidenceRecord> records) {
        return buildHostFacts(agentId, browserSessionId, "", records);
    }

    static String buildHostFacts(String agentId, String browserSessionId, String routedModel,
        List<BrowserEvidenceRecord> records) {
        Set<String> visitedOrigins = new LinkedHashSet<>();
        Set<String> blockedOrigins = new LinkedHashSet<>();
        List<String> downloads = new ArrayList<>();
        List<String> handoffs = new ArrayList<>();
        Deque<String> recentSteps = new ArrayDeque<>();
        int consoleErrors = 0;
        int failedRequests = 0;
        int screenshotCount = 0;
        String latestScreenshot = "";
        String screenshotEvidence = "";
        String latestRecording = "";
        for (BrowserEvidenceRecord rec : records) {
            String tab = rec.tabId().isBlank() ? "?" : rec.tabId();
            if (!"record".equals(rec.action())) {
                recentSteps.addLast(tab + "/" + rec.action() + "=" + rec.status());
                if (recentSteps.size() > 8) {
                    recentSteps.removeFirst();
                }
            }
            if (!rec.url().isBlank()) {
                String origin = BrowserCommand.originOf(rec.url());
                if (origin != null && !origin.isBlank()) {
                    visitedOrigins.add(origin);
                }
            }
            blockedOrigins.addAll(rec.blockedOrigins());
            consoleErrors = Math.max(consoleErrors, rec.consoleErrors());
            failedRequests = Math.max(failedRequests, rec.failedRequests());
            if (!rec.downloadName().isBlank() || !rec.downloadPath().isBlank()) {
                String dlLabel = rec.downloadName().isBlank() ? rec.downloadPath() : rec.downloadName();
                downloads.add(dlLabel + " (" + rec.downloadBytes() + " bytes, status=" + rec.status() + ")");
            }
            if ("handoff".equals(rec.action()) || !rec.gateKind().isBlank()) {
                handoffs.add((rec.gateKind().isBlank() ? rec.action() : rec.gateKind()) + ":" + rec.status());
            }
            if (!rec.screenshotPath().isBlank() && Files.isRegularFile(Path.of(rec.screenshotPath()))) {
                screenshotCount++;
                latestScreenshot = rec.screenshotPath();
                screenshotEvidence = rec.id() + " run=" + rec.runId() + " tab=" + tab + " at=" + rec.timestamp()
                    + " action=" + rec.action() + (rec.gateKind().isBlank() ? "" : " gate=" + rec.gateKind());
            }
            if (!rec.recordingPath().isBlank() && Files.isRegularFile(Path.of(rec.recordingPath()))) {
                latestRecording = rec.recordingPath();
            }
        }
        String modelLabel = routedModel == null || routedModel.isBlank() ? "default" : routedModel.strip();
        String scope = recentSteps.isEmpty() ? "本轮没有浏览器操作证据，不能据此确认页面表现。"
            : "ok 仅表示动作已执行。业务结果须核对同一标签的页面变化和相关响应。错误数是各次页面观测的峰值，含预期失败。";
        return "\n\n<browser_host_facts>\n" + "agent_id: " + agentId + "\n" + "browser_session_id: " + browserSessionId
            + "\n" + "model: " + modelLabel + "\n" + "steps_recorded: " + records.size() + "\n" + "recent_steps: "
            + recentSteps + "\n" + "evidence_scope: " + scope + "\n" + "screenshots_saved_in_evidence: "
            + screenshotCount + "\n" + "latest_screenshot_path: " + latestScreenshot + "\n"
            + "latest_screenshot_evidence: " + screenshotEvidence + "\n" + "visited_origins: " + visitedOrigins + "\n"
            + "blocked_origins: " + blockedOrigins + "\n" + "console_errors: " + consoleErrors + "\n"
            + "failed_requests: " + failedRequests + "\n" + "downloads: " + downloads + "\n" + "handoffs: " + handoffs
            + "\n" + "recording_path: " + latestRecording + "\n" + "</browser_host_facts>";
    }

    /** 防止子代理把整页原始 HTML 或 base64 图片直接粘贴进最终结论，污染主代理对话上下文。 */
    static String sanitizeConclusion(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = RAW_HTML_DOC.matcher(raw).replaceAll("[已省略原始 HTML 文档]");
        cleaned = RAW_DATA_IMAGE.matcher(cleaned).replaceAll("[已省略原始图片数据]");
        return cleaned.strip();
    }

    private boolean startProcessRecording(String browserSessionId) {
        if (!backend.supportsProcessRecording()) {
            return false;
        }
        try {
            backend.execute(browserSessionId, Map.of("op", "record", "mode", "start"), Duration.ofSeconds(5));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void stopProcessRecording(String browserSessionId, String agentId, BrowserEvidenceRecorder recorder,
        boolean saveEvidence) {
        try {
            Path target = BrowserTool.nextRecordingFile(browserSessionId);
            BrowserBackend.Reply reply = backend.execute(browserSessionId,
                Map.of("op", "record", "mode", "stop", "path", target.toString()), Duration.ofSeconds(10));
            if (!saveEvidence) {
                Files.deleteIfExists(target);
                return;
            }
            Map<String, Object> meta = reply.metadata();
            String recPath = "";
            if (meta.get("recording") instanceof Map<?, ?> rec) {
                recPath = SubagentSupport.text(rec.get("path"));
            }
            if (!recPath.isBlank()) {
                recorder.record(new BrowserEvidenceRecord("ev_" + UUID.randomUUID().toString().substring(0, 12),
                    sessionId, browserSessionId, runId, agentId, Instant.now(), "record", "ok",
                    SubagentSupport.text(meta.get("url")), SubagentSupport.text(meta.get("title")), reply.text(), "",
                    "", "", "", 0L, List.of(), meta.get("consoleErrors") instanceof Number n ? n.intValue() : 0,
                    meta.get("failedRequests") instanceof Number n ? n.intValue() : 0, "", recPath));
            }
        } catch (RuntimeException | IOException ignored) {
            // 录屏保存失败不影响子代理主结论交付
        }
    }
}
