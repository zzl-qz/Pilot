package com.pilot.server.acp;

import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.assembly.AssistantBlockAssembler;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResults;
import com.pilot.kit.util.Checks;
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
 * 真实 ACP {@code session/prompt} 执行器：通过 {@code pilot-core}（{@link AgentLoop}、{@link ToolRegistry}）
 * 与非 {@code agent} 服务端组件（{@link ModelSettings}、{@link ModelClientProvider}、{@link WorkspaceToolFactory}）
 * 执行多轮编码代理循环，并将流式正文、工具生命周期和双向权限请求桥接到 ACP 协议。
 */
public final class AcpAgentPromptExecutor implements AcpSessionBridge.PromptExecutor, AutoCloseable {
    private static final int DEFAULT_MAX_STEPS = 80;
    private static final int DEFAULT_CONTEXT_LIMIT = 120_000;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private static final Set<String> READ_TOOLS = Set.of("read_file", "list_dir", "glob_files", "search_text",
        "read_symbol", "code_symbol", "impact_radius", "code_diagnostics", "git_status", "git_diff", "git_log",
        "read_attachment", "read_memory", "read_tool_output");
    private static final Set<String> EDIT_TOOLS = Set.of("edit_file", "create_file", "delete_file", "move_file",
        "apply_patch", "anchored_edit", "office", "remember");
    private static final Set<String> EXECUTE_TOOLS = Set.of("run_command", "git_commit", "git_branch", "git_stash",
        "prepare_runtime", "command_input", "hook_command");
    private static final Set<String> FETCH_TOOLS = Set.of("web_search", "web_fetch");

    private final ModelClient modelClient;
    private final WorkspaceToolFactory toolFactory;
    private final boolean ownsToolFactory;
    private final HttpClient ownedHttpClient;
    private final PermissionMode permissionMode;
    private final boolean completionChecks;
    private final int maxSteps;
    private final PrintStream err;
    private final ConcurrentMap<String, List<Message>> sessionHistories = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Set<String>> sessionApprovedTools = new ConcurrentHashMap<>();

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
        this.modelClient = Objects.requireNonNull(modelClient, "modelClient must not be null");
        this.toolFactory = Objects.requireNonNull(toolFactory, "toolFactory must not be null");
        this.permissionMode = permissionMode == null ? PermissionMode.AUTO : permissionMode;
        this.completionChecks = completionChecks;
        this.maxSteps = DEFAULT_MAX_STEPS;
        this.err = err;
        this.ownsToolFactory = ownsToolFactory;
        this.ownedHttpClient = ownedHttpClient;
    }

    /** 基于 {@link ModelSettings} 与 {@link ModelRuntimeSettings} 构建带动态代理与协议识别的执行器。 */
    public static AcpAgentPromptExecutor fromSettings(ModelSettings settings, ModelRuntimeSettings runtime,
        Path defaultWorkspace, PermissionMode permissionMode, PrintStream err) {
        Objects.requireNonNull(settings, "settings must not be null");
        Objects.requireNonNull(runtime, "runtime must not be null");
        ObjectMapper mapper = AcpProtocol.createMapper();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        ModelClientProvider provider = ModelClientConfiguration.createProvider(settings, runtime, mapper, httpClient);
        WorkspaceToolFactory factory = createDefaultToolFactory(defaultWorkspace, permissionMode);
        return new AcpAgentPromptExecutor(provider, factory, permissionMode, false, err, true, httpClient);
    }

    @Override
    public AcpSessionBridge.PromptResult execute(AcpSessionBridge.PromptContext context) throws Exception {
        Checks.isNotNull(context,
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Prompt context must not be null"));
        if (context.cancelled() != null && context.cancelled().getAsBoolean()) {
            return new AcpSessionBridge.PromptResult(AcpSessionBridge.STOP_CANCELLED);
        }
        String promptText = Checks.isNotBlank(context.promptText(),
            () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS, "Prompt text must not be blank"));
        Path workspace = Objects.requireNonNull(context.workspace(), "workspace").toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(workspace), () -> new AcpProtocol.RpcException(AcpProtocol.ERR_INVALID_PARAMS,
            "Workspace directory does not exist: " + workspace));

        ToolRegistry tools = buildWorkspaceTools(context.sessionId(), workspace);
        String systemPrompt = buildSystemPrompt(workspace, tools.names());
        AgentLoop.Config config =
            new AgentLoop.Config(maxSteps, 3, 5, systemPrompt, List::of, DEFAULT_CONTEXT_LIMIT, completionChecks);

        AtomicBoolean permissionCancelled = new AtomicBoolean(false);
        Cancellation cancellation =
            () -> (context.cancelled() != null && context.cancelled().getAsBoolean()) || permissionCancelled.get();
        Set<String> sessionAllowed =
            sessionApprovedTools.computeIfAbsent(context.sessionId(), ignored -> ConcurrentHashMap.newKeySet());
        ApprovalBroker approvals = createApprovalBroker(context, sessionAllowed, permissionCancelled);

        ModelClient runClient = modelClient instanceof ModelClientProvider provider ? provider.forRun() : modelClient;
        AgentLoop loop =
            new AgentLoop(runClient, tools, new PolicyPermissionGate(permissionMode, OsSandbox::isSandboxEnabled),
                approvals, config, cancellation).withSelfReview(false).withQualityWorkspace(workspace)
                .withReadOnlySession(permissionMode == PermissionMode.READ_ONLY)
                .withLintGate(completionChecks ? LintGate.enabled().withShallowChecks(false) : LintGate.disabled())
                .withBlockAssembler(new AssistantBlockAssembler("acp-" + UUID.randomUUID().toString().substring(0, 8)));

        List<Message> history = sessionHistories.getOrDefault(context.sessionId(), List.of());
        EventStreamBridge bridge = new EventStreamBridge(context.updates());
        AgentLoop.Result result =
            loop.run(promptText, history, bridge::onEvent, checkpoint -> saveHistory(context.sessionId(), checkpoint));
        if (result.conversation() != null && !result.conversation().isEmpty()) {
            saveHistory(context.sessionId(), result.conversation());
        }
        return finishTurn(result, bridge, context.updates(), cancellation.cancelled());
    }

    private ToolRegistry buildWorkspaceTools(String sessionId, Path workspace) {
        ToolRegistry tools = toolFactory.uncachedRegistryFor(workspace.toString(), List.of());
        for (Tool extra : toolFactory.sessionExtras(sessionId, workspace.toString())) {
            if (tools.find(extra.name()).isEmpty()) {
                tools.register(extra);
            }
        }
        return tools;
    }

    private void saveHistory(String sessionId, List<Message> messages) {
        if (sessionId != null && !sessionId.isBlank() && messages != null) {
            sessionHistories.put(sessionId, List.copyOf(messages));
        }
    }

    private AcpSessionBridge.PromptResult finishTurn(AgentLoop.Result result, EventStreamBridge bridge,
        AcpSessionBridge.UpdateEmitter updates, boolean cancelled) {
        if (cancelled || "CANCELLED".equals(result.failureCode())) {
            return new AcpSessionBridge.PromptResult(AcpSessionBridge.STOP_CANCELLED);
        }
        String finalText = result.finalText() == null ? "" : result.finalText();
        if (!bridge.emittedText() && !finalText.isBlank() && updates != null) {
            updates.messageChunk(finalText);
            bridge.markTextEmitted();
        }
        if ("MAX_STEPS".equals(result.failureCode()) || "BUDGET_EXHAUSTED".equals(result.failureCode())) {
            return new AcpSessionBridge.PromptResult("max_turn_requests");
        }
        if (result.failed() && !bridge.emittedText()) {
            throw new AcpProtocol.RpcException(AcpProtocol.ERR_INTERNAL,
                "Agent execution failed (" + result.failureCode() + ")");
        }
        return new AcpSessionBridge.PromptResult(AcpSessionBridge.STOP_END_TURN);
    }

    private ApprovalBroker createApprovalBroker(AcpSessionBridge.PromptContext context, Set<String> sessionAllowed,
        AtomicBoolean permissionCancelled) {
        Map<String, String> rejectionReasons = new ConcurrentHashMap<>();
        return new ApprovalBroker() {
            @Override
            public CompletableFuture<Boolean> register(String callId, String toolName, String argsSummary,
                Map<String, Object> args) {
                if ((context.cancelled() != null && context.cancelled().getAsBoolean()) || permissionCancelled.get()) {
                    return CompletableFuture.completedFuture(false);
                }
                Map<String, Object> safeArgs = args == null ? Map.of() : args;
                String safeTool = toolName == null || toolName.isBlank() ? "unknown" : toolName.strip();
                boolean irreversible = PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.name()
                    .equalsIgnoreCase(String.valueOf(safeArgs.getOrDefault("safetyTier", "")));
                if (!irreversible && sessionAllowed.contains(safeTool)) {
                    return CompletableFuture.completedFuture(true);
                }
                if (context.permissions() == null) {
                    rejectionReasons.put(callId, "ACP 客户端未提供权限确认通道");
                    return CompletableFuture.completedFuture(false);
                }
                String title =
                    (argsSummary == null || argsSummary.isBlank()) ? safeTool : safeTool + ": " + argsSummary;
                List<AcpSessionBridge.PermissionOption> options = buildPermissionOptions(irreversible);
                AcpSessionBridge.PermissionRequest request =
                    new AcpSessionBridge.PermissionRequest(callId, title, toolKind(safeTool), options);
                return CompletableFuture.supplyAsync(() -> {
                    AcpSessionBridge.PermissionDecision decision = context.permissions().request(request);
                    return applyDecision(callId, safeTool, irreversible, decision, sessionAllowed, rejectionReasons,
                        permissionCancelled);
                }, task -> Thread.ofVirtual().name("pilot-acp-perm-" + callId).start(task));
            }

            @Override
            public String takeRejectionReason(String callId) {
                if (callId == null || callId.isBlank()) {
                    return "";
                }
                String reason = rejectionReasons.remove(callId);
                return reason == null ? "" : reason;
            }
        };
    }

    private static List<AcpSessionBridge.PermissionOption> buildPermissionOptions(boolean irreversible) {
        AcpSessionBridge.PermissionOption allowOnce =
            new AcpSessionBridge.PermissionOption("allow_once", "Allow once", "allow_once");
        AcpSessionBridge.PermissionOption rejectOnce =
            new AcpSessionBridge.PermissionOption("reject_once", "Reject", "reject_once");
        if (irreversible) {
            return List.of(allowOnce, rejectOnce);
        }
        AcpSessionBridge.PermissionOption allowAlways =
            new AcpSessionBridge.PermissionOption("allow_always", "Always allow for session", "allow_always");
        return List.of(allowOnce, allowAlways, rejectOnce);
    }

    private static boolean applyDecision(String callId, String toolName, boolean irreversible,
        AcpSessionBridge.PermissionDecision decision, Set<String> sessionAllowed, Map<String, String> rejectionReasons,
        AtomicBoolean permissionCancelled) {
        if (decision == null || decision.cancelled()) {
            permissionCancelled.set(true);
            rejectionReasons.put(callId, "客户端已取消权限确认");
            return false;
        }
        if (decision.approved()) {
            String optionId = decision.optionId() == null ? "" : decision.optionId().strip().toLowerCase(Locale.ROOT);
            if (!irreversible && ("allow_always".equals(optionId) || optionId.contains("always"))) {
                sessionAllowed.add(toolName);
            }
            return true;
        }
        rejectionReasons.put(callId, "客户端拒绝执行 " + toolName);
        return false;
    }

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

    static String toolKind(String toolName) {
        String name = toolName == null ? "" : toolName.strip().toLowerCase(Locale.ROOT);
        if (READ_TOOLS.contains(name)) {
            return "read";
        }
        if (EDIT_TOOLS.contains(name)) {
            return "edit";
        }
        if (EXECUTE_TOOLS.contains(name)) {
            return "execute";
        }
        if (FETCH_TOOLS.contains(name)) {
            return "fetch";
        }
        return "other";
    }

    private static WorkspaceToolFactory createDefaultToolFactory(Path workspace, PermissionMode mode) {
        Path root = (workspace == null ? Path.of("") : workspace).toAbsolutePath().normalize();
        AgentProperties agentProperties = new AgentProperties(root.toString(),
            mode == null ? PermissionMode.AUTO : mode, DEFAULT_MAX_STEPS, 3, 5, 300, 4, null, false);
        WebSearchProperties webProps = new WebSearchProperties(false, null, null, null);
        return new WorkspaceToolFactory(agentProperties, webProps, SnapshotSink.none(), AcpProtocol.createMapper());
    }

    @Override
    public void close() {
        sessionHistories.clear();
        sessionApprovedTools.clear();
        if (ownsToolFactory) {
            try {
                toolFactory.close();
            } catch (RuntimeException e) {
                logErr("关闭工具工厂失败：" + e.getMessage());
            }
        }
        if (ownedHttpClient != null) {
            try {
                ownedHttpClient.close();
            } catch (RuntimeException e) {
                logErr("关闭 HTTP 客户端失败：" + e.getMessage());
            }
        }
    }

    private void logErr(String message) {
        if (err != null) {
            err.println("[pilot-acp] " + message);
        }
    }

    private static final class EventStreamBridge {
        private final AcpSessionBridge.UpdateEmitter updates;
        private final Set<String> streamedBlocks = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean textEmitted = new AtomicBoolean();

        private EventStreamBridge(AcpSessionBridge.UpdateEmitter updates) {
            this.updates = updates;
        }

        private void onEvent(SessionEvent event) {
            if (updates == null || event == null) {
                return;
            }
            if (event instanceof AssistantBlockPreview preview) {
                onPreview(preview);
            } else if (event instanceof AssistantBlockEvent block) {
                onSettledBlock(block);
            } else if (event instanceof ToolStarted started) {
                String summary = started.summary() == null ? "" : started.summary().strip();
                String title = summary.isEmpty() ? started.name() : started.name() + ": " + summary;
                Map<String, Object> rawInput = summary.isEmpty() ? Map.of() : Map.of("summary", summary);
                updates.toolCall(started.callId(), title, toolKind(started.name()), "in_progress", rawInput);
            } else if (event instanceof ToolCompleted completed) {
                String summary = completed.resultSummary() == null ? "" : completed.resultSummary();
                String status =
                    (ToolResults.isError(summary) || ToolResults.isDenied(summary)) ? "failed" : "completed";
                updates.toolCallUpdate(completed.callId(), status, summary);
            }
        }

        private void onPreview(AssistantBlockPreview preview) {
            if (preview.kind() != AssistantBlockKind.TEXT || preview.isReset() || preview.delta() == null
                || preview.delta().isEmpty()) {
                return;
            }
            updates.messageChunk(preview.delta());
            streamedBlocks.add(preview.blockId());
            textEmitted.set(true);
        }

        private void onSettledBlock(AssistantBlockEvent block) {
            if (!block.settled() || block.isAborted() || block.kind() != AssistantBlockKind.TEXT) {
                return;
            }
            if (!streamedBlocks.contains(block.blockId()) && block.text() != null && !block.text().isEmpty()) {
                updates.messageChunk(block.text());
                textEmitted.set(true);
            }
        }

        private boolean emittedText() {
            return textEmitted.get();
        }

        private void markTextEmitted() {
            textEmitted.set(true);
        }
    }
}
