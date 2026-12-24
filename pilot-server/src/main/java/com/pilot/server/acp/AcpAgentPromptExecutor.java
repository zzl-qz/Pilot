package com.pilot.server.acp;

import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.util.Checks;
import com.pilot.server.acp.AcpSessionBridge.PromptContext;
import com.pilot.server.acp.AcpSessionBridge.PromptResult;
import com.pilot.server.acp.AcpSessionBridge.UpdateEmitter;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.model.ModelClientConfiguration;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelRuntimeSettings;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.ProjectRulesFile;

import tools.jackson.databind.ObjectMapper;

/**
 * 真实 ACP session/prompt 执行器。
 * 通过 pilot-core（AgentLoop、ToolRegistry）与服务端模型、工具组件执行多轮编码代理循环，
 * 并将流式正文、工具生命周期与双向权限确认委托给 {@link AcpAgentEventBridge}。
 */
public class AcpAgentPromptExecutor implements AcpSessionBridge.PromptExecutor, AutoCloseable {

    private static final int DEFAULT_MAX_STEPS = 80; // 单轮代理默认最大步数
    private static final int DEFAULT_CONTEXT_LIMIT = 120_000; // 上下文令牌默认上限
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10); // 模型 HTTP 连接超时

    private final ModelClient modelClient; // 模型客户端或动态提供器
    private final WorkspaceToolFactory toolFactory; // 工作区工具工厂
    private final boolean ownsToolFactory; // 关闭时是否需要释放工具工厂
    private final HttpClient ownedHttpClient; // 自建 HTTP 客户端（非空时随执行器关闭）
    private final PermissionMode permissionMode; // 会话权限档位
    private final boolean completionChecks; // 是否开启完成前 Lint 校验
    private final int maxSteps; // 单轮最大执行步数
    private final PrintStream err; // stderr 诊断输出流
    private final ConcurrentMap<String, List<Message>> sessionHistories = new ConcurrentHashMap<>(); // 按会话缓存的多轮对话历史
    private final ConcurrentMap<String, Set<String>> sessionApprovedTools = new ConcurrentHashMap<>(); // 按会话缓存的永久放行工具集

    public AcpAgentPromptExecutor(ModelClient modelClient, PrintStream err) {
        this(modelClient, createDefaultToolFactory(Path.of("").toAbsolutePath().normalize(), PermissionMode.AUTO),
            PermissionMode.AUTO, false, err, true, null);
    }

    public AcpAgentPromptExecutor(ModelClient modelClient, WorkspaceToolFactory toolFactory,
        PermissionMode permissionMode, boolean completionChecks, PrintStream err) {
        this(modelClient, toolFactory, permissionMode, completionChecks, err, false, null);
    }

    private AcpAgentPromptExecutor(ModelClient modelClient, WorkspaceToolFactory toolFactory,
        PermissionMode permissionMode, boolean completionChecks, PrintStream err, boolean ownsToolFactory,
        HttpClient ownedHttpClient) {
        this.modelClient = Checks.isNotNull(modelClient, "modelClient 不能为空");
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.permissionMode = permissionMode == null ? PermissionMode.AUTO : permissionMode;
        this.completionChecks = completionChecks;
        this.maxSteps = DEFAULT_MAX_STEPS;
        this.err = err;
        this.ownsToolFactory = ownsToolFactory;
        this.ownedHttpClient = ownedHttpClient;
    }

    /** 基于 ModelSettings 与 ModelRuntimeSettings 构建带动态代理与协议识别的执行器。 */
    public static AcpAgentPromptExecutor fromSettings(ModelSettings settings, ModelRuntimeSettings runtime,
        Path defaultWorkspace, PermissionMode permissionMode, PrintStream err) {
        Checks.isNotNull(settings, "settings 不能为空");
        Checks.isNotNull(runtime, "runtime 不能为空");
        ObjectMapper mapper = AcpProtocol.createMapper();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        ModelClientProvider provider = ModelClientConfiguration.createProvider(settings, runtime, mapper, httpClient);
        WorkspaceToolFactory factory = createDefaultToolFactory(defaultWorkspace, permissionMode);
        return new AcpAgentPromptExecutor(provider, factory, permissionMode, false, err, true, httpClient);
    }

    /** 同一会话沿用历史和用户准许的工具，每次提问单独计步、处理取消。 */
    @Override
    public PromptResult execute(PromptContext context) throws Exception {
        Checks.isNotNull(context,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Prompt context must not be null"));
        if (context.cancelled() != null && context.cancelled().getAsBoolean()) {
            return new PromptResult(AcpSessionBridge.STOP_CANCELLED);
        }
        String promptText = Checks.isNotBlank(context.promptText(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Prompt text must not be blank"));
        Path workspace = Checks.isNotNull(context.workspace(), "workspace 不能为空").toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(workspace), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Workspace directory does not exist: " + workspace));

        // 装配当前工作区工具表、系统提示词、取消信号与双向权限桥接器
        ToolRegistry tools = buildWorkspaceTools(context.sessionId(), workspace);
        String systemPrompt = buildSystemPrompt(workspace, tools.names());
        AgentLoop.Config config =
            new AgentLoop.Config(maxSteps, 3, 5, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, completionChecks);

        // 用户在确认框里取消，和直接点停止一样，都要结束这一轮。
        AtomicBoolean permissionCancelled = new AtomicBoolean(false);
        Cancellation cancellation =
            () -> (context.cancelled() != null && context.cancelled().getAsBoolean()) || permissionCancelled.get();
        Set<String> sessionAllowed =
            sessionApprovedTools.computeIfAbsent(context.sessionId(), ignored -> ConcurrentHashMap.newKeySet());
        ApprovalBroker approvals =
            AcpAgentEventBridge.createApprovalBroker(context, sessionAllowed, permissionCancelled);

        // 这一轮固定使用刚取到的模型，下一轮才重新取配置。
        ModelClient runClient = modelClient instanceof ModelClientProvider provider ? provider.forRun() : modelClient;
        AgentLoop loop =
            new AgentLoop(runClient, tools, new PolicyPermissionGate(permissionMode, OsSandbox::isSandboxEnabled),
                approvals, config, cancellation).withSelfReview(false).withQualityWorkspace(workspace)
                .withReadOnlySession(permissionMode == PermissionMode.READ_ONLY)
                .withLintGate(completionChecks ? LintGate.enabled().withShallowChecks(false) : LintGate.disabled())
                .withBlockAssembler(new AssistantBlockAssembler("acp-" + UUID.randomUUID().toString().substring(0, 8)));

        // 运行代理循环并持续保存检查点历史，结束后回写最终结果
        List<Message> history = sessionHistories.getOrDefault(context.sessionId(), List.of());
        AcpAgentEventBridge bridge = new AcpAgentEventBridge(context.updates());
        AgentLoop.Result result =
            loop.run(promptText, history, bridge::onEvent, checkpoint -> saveHistory(context.sessionId(), checkpoint));
        if (result.conversation() != null && !result.conversation().isEmpty()) {
            saveHistory(context.sessionId(), result.conversation());
        }
        return finishTurn(result, bridge, context.updates(), cancellation.cancelled());
    }

    /** 清掉会话记录，只关掉自己创建的资源，外面传来的工具工厂可能还在用。 */
    @Override
    public void close() {
        sessionHistories.clear();
        sessionApprovedTools.clear();
        closeToolFactoryQuietly();
        if (ownedHttpClient == null) return;
        try {
            ownedHttpClient.close();
        } catch (RuntimeException e) {
            logErr("关闭 HTTP 客户端失败：" + e.getMessage());
        }
    }

    private void closeToolFactoryQuietly() {
        if (!ownsToolFactory) return;
        try {
            toolFactory.close();
        } catch (RuntimeException e) {
            logErr("关闭工具工厂失败：" + e.getMessage());
        }
    }

    static String toolKind(String toolName) {
        return AcpAgentEventBridge.toolKind(toolName);
    }

    /** 先装工作区自带的工具，再补这个会话独有的，同名时保留前者。 */
    private ToolRegistry buildWorkspaceTools(String sessionId, Path workspace) {
        ToolRegistry tools = toolFactory.uncachedRegistryFor(workspace.toString(), List.of());
        for (Tool extra : toolFactory.sessionExtras(sessionId, workspace.toString())) {
            if (tools.find(extra.name()).isEmpty()) {
                tools.register(extra);
            }
        }
        return tools;
    }

    /** 存一份当时的消息列表，后面继续往原列表追加消息不会改到它。 */
    private void saveHistory(String sessionId, List<Message> messages) {
        if (sessionId != null && !sessionId.isBlank() && messages != null) {
            sessionHistories.put(sessionId, List.copyOf(messages));
        }
    }

    /** 把本轮停下来的原因告诉编辑器。 */
    private PromptResult finishTurn(AgentLoop.Result result, AcpAgentEventBridge bridge, UpdateEmitter updates,
        boolean cancelled) {
        if (cancelled || "CANCELLED".equals(result.failureCode())) {
            return new PromptResult(AcpSessionBridge.STOP_CANCELLED);
        }
        // 有些模型只在最后给出整段答案。前面推过正文就别再发一遍了。
        String finalText = result.finalText() == null ? "" : result.finalText();
        if (!bridge.emittedText() && !finalText.isBlank() && updates != null) {
            updates.messageChunk(finalText);
            bridge.markTextEmitted();
        }
        if ("MAX_STEPS".equals(result.failureCode()) || "BUDGET_EXHAUSTED".equals(result.failureCode())) {
            return new PromptResult("max_turn_requests");
        }
        // 连正文都没收到时，得明确告诉调用方这轮失败了。
        if (result.failed() && !bridge.emittedText()) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL,
                "Agent execution failed (" + result.failureCode() + ")");
        }
        return new PromptResult(AcpSessionBridge.STOP_END_TURN);
    }

    /** 让模型知道编辑器当前打开的是哪个目录，并带上这个项目自己的约定。 */
    private static String buildSystemPrompt(Path workspace, Set<String> toolNames) {
        Map<String, String> vars = new LinkedHashMap<>(PromptLibrary.environment(workspace.toString()));
        vars.put("skills", "");
        StringBuilder out = new StringBuilder(PromptLibrary.standard().system(vars, toolNames));
        out.append("\n\n[ACP 协议模式]\n").append("当前正通过 ACP（Agent Client Protocol）向编辑器客户端提供智能体服务（工作区：").append(workspace)
            .append("）。\n").append("请优先利用工作区工具查阅代码、修改文件与执行验证，并给出清晰准确的结果。");
        String rules = readProjectRules(workspace);
        if (!rules.isEmpty()) {
            out.append(rules);
        }
        return out.toString();
    }

    /** 约定文件可选，读不到不影响提问。只读到一部分时要告诉模型。 */
    private static String readProjectRules(Path workspace) {
        try {
            ProjectRulesFile.Preview preview = ProjectRulesFile.read(ProjectRulesFile.path(workspace));
            String rules = preview.text().strip();
            if (rules.isEmpty()) {
                return "";
            }
            String suffix = preview.truncated() ? "\n…（约定文件过长，已截断）" : "";
            return "\n\n[项目约定 AGENTS.md]\n" + rules + suffix;
        } catch (IOException e) {
            return "";
        }
    }

    /** 没从服务端拿到工具工厂时用这套默认配置，网页搜索默认关闭。 */
    private static WorkspaceToolFactory createDefaultToolFactory(Path workspace, PermissionMode mode) {
        Path root = (workspace == null ? Path.of("") : workspace).toAbsolutePath().normalize();
        AgentProperties agentProperties = new AgentProperties(root.toString(),
            mode == null ? PermissionMode.AUTO : mode, DEFAULT_MAX_STEPS, 3, 5, 300, 4, null, false);
        WebSearchProperties webProps = new WebSearchProperties(false, null, null, null);
        return new WorkspaceToolFactory(agentProperties, webProps, SnapshotSink.none(), AcpProtocol.createMapper());
    }

    private void logErr(String message) {
        if (err != null) {
            err.println("[pilot-acp] " + message);
        }
    }
}
