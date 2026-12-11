package com.pilot.server.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.cli.CliReplTerminal.TerminalIo;
import com.pilot.server.cli.CliReplTerminal.TurnRenderer;
import com.pilot.server.cli.CliSessionStore.CliSessionRecord;
import com.pilot.server.tool.CoreWorkspaceTools;

/**
 * 交互式可恢复多轮 CLI REPL：支持断点续聊（{@code --resume}）、会话列表（{@code --list-sessions}）、
 * 实时流式输出、终端交互审批以及斜杠命令。单轮默认 100 步，整个会话不设总时长上限。
 */
public final class InteractiveCliRepl {
    private static final Logger log = LoggerFactory.getLogger(InteractiveCliRepl.class);

    static final int DEFAULT_REPL_MAX_STEPS = 100;
    private static final int MAX_REPL_STEPS = 500;
    private static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 300;
    private static final int MAX_REQUEST_TIMEOUT_SECONDS = 3600;
    private static final int COMPACT_KEEP_RECENT_TURNS = 2;
    private static final Set<String> VALID_EFFORTS = Set.of("off", "low", "medium", "high", "max");
    private static final Set<String> VALUE_FLAGS = Set.of("-C", "--workspace", "--model", "--endpoint", "--api-key",
        "--protocol", "--permission-mode", "--effort", "--reasoning-effort", "--max-steps", "--timeout-seconds");

    private InteractiveCliRepl() {
    }

    /** 判断参数是否命中交互式 REPL / 恢复会话 / 列出会话入口。 */
    public static boolean matches(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        if ("repl".equals(args[0]) || "chat".equals(args[0])) {
            return true;
        }
        for (String arg : args) {
            if ("--repl".equals(arg) || "--resume".equals(arg) || arg.startsWith("--resume=")
                || "--list-sessions".equals(arg)) {
                return true;
            }
        }
        return false;
    }

    public static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return run(args, in, out, err, System.getenv(), HeadlessCli::defaultModelClient);
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err, Map<String, String> env,
        Function<HeadlessCli.Options, ModelClient> clientFactory) {
        Map<String, String> safeEnv = env == null ? Map.of() : env;
        ReplOptions options;
        try {
            options = parseOptions(args, safeEnv);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return HeadlessCli.EXIT_INVALID_ARGS;
        }
        if (options.help) {
            HeadlessCli.printUsage(out);
            return HeadlessCli.EXIT_OK;
        }
        if (!Files.isDirectory(options.workspace)) {
            err.println("参数错误：工作区目录不存在：" + options.workspace);
            return HeadlessCli.EXIT_INVALID_ARGS;
        }
        CliSessionStore store = CliSessionStore.forWorkspace(options.workspace);
        if (options.listSessions) {
            return CliReplTerminal.printSessionList(store, options.workspace, null, out, err);
        }
        ModelClient client;
        try {
            client = clientFactory.apply(options.toHeadlessOptions());
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.println("模型配置无效：" + e.getMessage());
            return HeadlessCli.EXIT_INVALID_ARGS;
        }
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(in == null ? InputStream.nullInputStream() : in, StandardCharsets.UTF_8));
        TerminalIo io = new TerminalIo(reader, out, err, supportsAnsi(safeEnv, HostOs.name()));
        return startSessionLoop(options, store, client, io);
    }

    static boolean supportsAnsi(Map<String, String> env, String osName) {
        return CliReplTerminal.supportsAnsi(env, osName);
    }

    private static int startSessionLoop(ReplOptions options, CliSessionStore store, ModelClient client, TerminalIo io) {
        ReplState state = initializeState(options, store, client, io);
        if (state == null) {
            return options.resumeTarget != null && isInvalidSessionId(options.resumeTarget)
                ? HeadlessCli.EXIT_INVALID_ARGS : HeadlessCli.EXIT_ERROR;
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread shutdownHook = new Thread(() -> cancelled.set(true), "pilot-repl-shutdown");
        boolean hookRegistered = registerShutdownHook(shutdownHook);
        try {
            CliReplTerminal.printBanner(io, options.workspace, state.session, state.permissionMode, options.maxSteps,
                options.resumeTarget != null);
            if (!options.initialPrompt.isBlank()) {
                executeTurn(state, options.initialPrompt, cancelled::get);
            }
            runReadEvalLoop(state, cancelled);
            return HeadlessCli.EXIT_OK;
        } finally {
            unregisterShutdownHook(hookRegistered, shutdownHook);
            saveSilently(state);
            io.out().println("恢复命令：pilot --resume " + state.session.sessionId());
            io.out().flush();
        }
    }

    private static ReplState initializeState(ReplOptions options, CliSessionStore store, ModelClient client,
        TerminalIo io) {
        try {
            CliSessionRecord session;
            if (options.resumeTarget != null) {
                Optional<CliSessionRecord> loaded = loadTargetSession(store, options.resumeTarget);
                if (loaded.isEmpty()) {
                    io.err().println("未找到可恢复的 CLI 会话：" + options.resumeTarget);
                    return null;
                }
                session = loaded.get();
            } else {
                session =
                    store.create(options.workspace, options.model, options.permissionMode, options.reasoningEffort);
            }
            return new ReplState(options, store, client, io, session);
        } catch (IllegalArgumentException | IOException e) {
            io.err().println("初始化会话失败：" + e.getMessage());
            return null;
        }
    }

    private static void runReadEvalLoop(ReplState state, AtomicBoolean cancelled) {
        while (!cancelled.get()) {
            state.io.out().print("\n" + state.io.style(CliReplTerminal.ANSI_CYAN,
                "pilot [" + CliReplTerminal.modeLabel(state.permissionMode) + "] > "));
            state.io.out().flush();
            String line;
            try {
                line = state.io.reader().readLine();
            } catch (IOException e) {
                state.io.err().println("读取输入失败：" + e.getMessage());
                break;
            }
            if (line == null) {
                state.io.out().println();
                break;
            }
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("/")) {
                if (!handleSlashCommand(state, trimmed)) {
                    break;
                }
                continue;
            }
            executeTurn(state, trimmed, cancelled::get);
        }
    }

    private static void executeTurn(ReplState state, String prompt, Cancellation cancellation) {
        String systemPrompt = buildInteractiveSystemPrompt(state.options.workspace, state.tools.names());
        AgentLoop.Config config = new AgentLoop.Config(state.options.maxSteps, 0, 3, systemPrompt, List::of, 120_000,
            state.options.completionChecks);
        AgentLoop loop = new AgentLoop(state.client, state.tools, new PolicyPermissionGate(state.permissionMode),
            state.broker, config, cancellation).withSelfReview(false).withQualityWorkspace(state.options.workspace)
            .withReadOnlySession(state.permissionMode == PermissionMode.READ_ONLY).withLintGate(
                state.options.completionChecks ? LintGate.enabled().withShallowChecks(false) : LintGate.disabled());
        TurnRenderer renderer = new TurnRenderer(state.io);
        List<Message> historySnapshot = List.copyOf(state.history);
        AgentLoop.Result result;
        try {
            result = ModelRequestScope.withReasoningEffort(state.reasoningEffort,
                () -> loop.run(prompt, historySnapshot, renderer::onEvent));
        } catch (RuntimeException e) {
            renderer.finishLine();
            state.io.err()
                .println("本轮执行异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        String finalText = result.finalText() == null ? "" : result.finalText();
        renderer.finishWithFallback(finalText);
        if (result.failed()) {
            state.io.err().println("本轮未完成（" + result.failureCode() + "）");
            return;
        }
        state.history.clear();
        state.history.addAll(result.conversation());
        try {
            state.session = state.store.appendTurn(state.session, prompt, finalText, result.changedFiles());
        } catch (IOException e) {
            state.io.err().println("保存会话失败：" + e.getMessage());
        }
    }

    private static boolean handleSlashCommand(ReplState state, String input) {
        String[] parts = input.split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].strip() : "";
        if ("/exit".equals(cmd) || "/quit".equals(cmd)) {
            return false;
        }
        switch (cmd) {
            case "/help" -> CliReplTerminal.printSlashHelp(state.io.out());
            case "/sessions" -> CliReplTerminal.printSessionList(state.store, state.options.workspace,
                state.session.sessionId(), state.io.out(), state.io.err());
            case "/resume" -> handleResumeCommand(state, arg);
            case "/rewind" -> handleRewindCommand(state, arg);
            case "/diff" -> CliReplTerminal.printGitDiff(state.options.workspace, state.io.out());
            case "/mode" -> handleModeCommand(state, arg);
            case "/effort" -> handleEffortCommand(state, arg);
            case "/compact" -> handleCompactCommand(state);
            case "/clear" -> handleClearCommand(state);
            default -> state.io.out().println("未知命令：" + cmd + "，输入 /help 查看所有可用命令。");
        }
        return true;
    }

    private static void handleResumeCommand(ReplState state, String arg) {
        String target = arg.isBlank() ? "latest" : arg;
        try {
            Optional<CliSessionRecord> loaded = loadTargetSession(state.store, target);
            if (loaded.isEmpty()) {
                state.io.out().println("未找到会话：" + target);
                return;
            }
            saveSilently(state);
            CliSessionRecord next = loaded.get();
            state.session = next;
            state.history.clear();
            state.history.addAll(CliSessionStore.toConversationMessages(next));
            if (!next.permissionMode().isBlank()) {
                state.permissionMode = safeParsePermissionMode(next.permissionMode(), state.permissionMode);
            }
            if (!next.reasoningEffort().isBlank()) {
                state.reasoningEffort = next.reasoningEffort();
            }
            state.broker.clearSessionApprovals();
            state.io.out().println(state.io.style(CliReplTerminal.ANSI_GREEN,
                "已切换并恢复会话：" + next.sessionId() + "（历史 " + next.turns().size() + " 轮）"));
        } catch (IllegalArgumentException | IOException e) {
            state.io.err().println("恢复会话失败：" + e.getMessage());
        }
    }

    private static void handleRewindCommand(ReplState state, String arg) {
        int turns = 1;
        if (!arg.isBlank()) {
            try {
                turns = Integer.parseInt(arg);
                Checks.isTrue(turns >= 1, () -> new IllegalArgumentException("回退轮数必须大于等于 1"));
            } catch (IllegalArgumentException e) {
                state.io.out().println("用法：/rewind [轮数]，例如 /rewind 1");
                return;
            }
        }
        int before = state.session.turns().size();
        if (before == 0) {
            state.io.out().println("当前会话暂无可回退的轮次。");
            return;
        }
        try {
            state.session = state.store.rewind(state.session, turns);
            state.history.clear();
            state.history.addAll(CliSessionStore.toConversationMessages(state.session));
            int dropped = before - state.session.turns().size();
            state.io.out().println(state.io.style(CliReplTerminal.ANSI_YELLOW,
                "已回退 " + dropped + " 轮对话，当前保留 " + state.session.turns().size() + " 轮。"));
        } catch (IOException e) {
            state.io.err().println("回退会话失败：" + e.getMessage());
        }
    }

    private static void handleModeCommand(ReplState state, String arg) {
        if (arg.isBlank()) {
            state.io.out().println("当前权限模式：" + CliReplTerminal.modeLabel(state.permissionMode)
                + "（可选：read_only | ask | auto_edit | full_auto）");
            return;
        }
        try {
            state.permissionMode = HeadlessCli.parsePermissionMode(arg);
            state.session = state.store.save(state.session.withSettings(state.permissionMode, state.reasoningEffort));
            state.io.out().println(state.io.style(CliReplTerminal.ANSI_GREEN,
                "已切换权限模式为：" + CliReplTerminal.modeLabel(state.permissionMode)));
        } catch (IllegalArgumentException | IOException e) {
            state.io.out().println("切换模式失败：" + e.getMessage());
        }
    }

    private static void handleEffortCommand(ReplState state, String arg) {
        if (arg.isBlank()) {
            String shown = state.reasoningEffort.isBlank() ? "默认" : state.reasoningEffort;
            state.io.out().println("当前推理强度：" + shown + "（可选：off | low | medium | high | max）");
            return;
        }
        String normalized = arg.toLowerCase(Locale.ROOT);
        if (!VALID_EFFORTS.contains(normalized)) {
            state.io.out().println("无效的推理强度：" + arg + "（可选：off | low | medium | high | max）");
            return;
        }
        state.reasoningEffort = normalized;
        try {
            state.session = state.store.save(state.session.withSettings(state.permissionMode, state.reasoningEffort));
            state.io.out().println(state.io.style(CliReplTerminal.ANSI_GREEN, "已切换推理强度为：" + normalized));
        } catch (IOException e) {
            state.io.err().println("保存推理强度失败：" + e.getMessage());
        }
    }

    private static void handleCompactCommand(ReplState state) {
        CliSessionStore.Compaction result =
            CliSessionStore.compactConversation(state.history, COMPACT_KEEP_RECENT_TURNS);
        if (!result.compacted()) {
            state.io.out().println("当前上下文较精简，无需压缩（共 " + result.beforeCount() + " 条消息）。");
            return;
        }
        state.history.clear();
        state.history.addAll(result.messages());
        state.io.out().println(state.io.style(CliReplTerminal.ANSI_GREEN, "已压缩上下文：" + result.beforeCount() + " -> "
            + result.afterCount() + " 条消息（约 " + result.beforeChars() + " -> " + result.afterChars() + " 字符）。"));
    }

    private static void handleClearCommand(ReplState state) {
        saveSilently(state);
        try {
            state.session = state.store.create(state.options.workspace, state.options.model, state.permissionMode,
                state.reasoningEffort);
            state.history.clear();
            state.broker.clearSessionApprovals();
            state.tools = CoreWorkspaceTools.headless(state.options.workspace);
            state.io.out().println(state.io.style(CliReplTerminal.ANSI_GREEN, "已开启全新会话：" + state.session.sessionId()));
        } catch (IOException e) {
            state.io.err().println("创建新会话失败：" + e.getMessage());
        }
    }

    private static Optional<CliSessionRecord> loadTargetSession(CliSessionStore store, String target)
        throws IOException {
        return "latest".equalsIgnoreCase(target.strip()) ? store.loadLatest() : store.load(target);
    }

    private static String buildInteractiveSystemPrompt(Path workspace, Set<String> toolNames) {
        Map<String, String> vars = new LinkedHashMap<>(PromptLibrary.environment(workspace.toString()));
        vars.put("skills", "");
        StringBuilder out = new StringBuilder(PromptLibrary.standard().system(vars, toolNames));
        out.append("\n\n[交互式 CLI 会话模式]\n").append("当前运行在可恢复的多轮终端会话（工作区：").append(workspace)
            .append("）。\n请结合历史上下文持续协作，输出保持清晰简洁。");
        String rules = HeadlessCli.readProjectRulesSection(workspace);
        if (!rules.isEmpty()) {
            out.append(rules);
        }
        return out.toString();
    }

    private static ReplOptions parseOptions(String[] args, Map<String, String> env) {
        ReplOptions opts = new ReplOptions(env);
        int start = args.length > 0 && ("repl".equals(args[0]) || "chat".equals(args[0])) ? 1 : 0;
        List<String> positionals = new ArrayList<>();
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if (applyBooleanFlag(opts, arg)) {
                continue;
            }
            if ("--resume".equals(arg)) {
                opts.resumeTarget = (i + 1 < args.length && !args[i + 1].startsWith("-")) ? args[++i] : "latest";
                continue;
            }
            if (arg.startsWith("--resume=")) {
                String value = arg.substring("--resume=".length()).strip();
                opts.resumeTarget = value.isEmpty() ? "latest" : value;
                continue;
            }
            int eq = arg.indexOf('=');
            String flagName = eq > 0 ? arg.substring(0, eq) : arg;
            if (VALUE_FLAGS.contains(flagName)) {
                String value = eq > 0 ? arg.substring(eq + 1) : HeadlessCli.nextValue(args, ++i, flagName);
                applyValueFlag(opts, flagName, value);
                continue;
            }
            Checks.isTrue(!arg.startsWith("-"), () -> new IllegalArgumentException("不支持的参数：" + arg));
            positionals.add(arg);
        }
        opts.initialPrompt = String.join(" ", positionals).strip();
        return opts;
    }

    private static boolean applyBooleanFlag(ReplOptions opts, String arg) {
        return switch (arg) {
            case "-h", "--help" -> {
                opts.help = true;
                yield true;
            }
            case "--repl" -> true;
            case "--list-sessions" -> {
                opts.listSessions = true;
                yield true;
            }
            case "--completion-checks" -> {
                opts.completionChecks = true;
                yield true;
            }
            case "--no-completion-checks" -> {
                opts.completionChecks = false;
                yield true;
            }
            default -> false;
        };
    }

    private static void applyValueFlag(ReplOptions opts, String flag, String value) {
        switch (flag) {
            case "-C", "--workspace" -> opts.workspace = Path.of(value).toAbsolutePath().normalize();
            case "--model" -> opts.model = value;
            case "--endpoint" -> opts.endpoint = value;
            case "--api-key" -> opts.apiKey = value;
            case "--protocol" -> opts.protocol = value;
            case "--permission-mode" -> {
                opts.permissionMode = HeadlessCli.parsePermissionMode(value);
                opts.permissionModeExplicit = true;
            }
            case "--effort", "--reasoning-effort" -> {
                String normalized = value.strip().toLowerCase(Locale.ROOT);
                Checks.isTrue(VALID_EFFORTS.contains(normalized),
                    () -> new IllegalArgumentException("未知的推理强度：" + value + "（支持 off / low / medium / high / max）"));
                opts.reasoningEffort = normalized;
                opts.effortExplicit = true;
            }
            case "--max-steps" -> opts.maxSteps = HeadlessCli.parseBoundedInt(value, 1, MAX_REPL_STEPS, "--max-steps");
            case "--timeout-seconds" -> opts.timeoutSeconds =
                HeadlessCli.parseBoundedInt(value, 5, MAX_REQUEST_TIMEOUT_SECONDS, "--timeout-seconds");
            default -> throw new IllegalArgumentException("不支持的参数：" + flag);
        }
    }

    private static PermissionMode safeParsePermissionMode(String raw, PermissionMode fallback) {
        try {
            return HeadlessCli.parsePermissionMode(raw);
        } catch (IllegalArgumentException e) {
            log.debug("忽略无法解析的历史权限模式 {}：{}", raw, e.getMessage());
            return fallback;
        }
    }

    private static boolean isInvalidSessionId(String target) {
        return !"latest".equalsIgnoreCase(target.strip()) && !CliSessionStore.isValidSessionId(target);
    }

    private static boolean registerShutdownHook(Thread hook) {
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            return true;
        } catch (IllegalStateException e) {
            log.debug("JVM 正在退出，跳过 REPL shutdownHook 注册：{}", e.getMessage());
            return false;
        }
    }

    private static void unregisterShutdownHook(boolean registered, Thread hook) {
        if (!registered) {
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            log.debug("JVM 已进入退出流程，忽略移除 shutdownHook：{}", e.getMessage());
        }
    }

    private static void saveSilently(ReplState state) {
        try {
            state.session = state.store.save(state.session);
        } catch (IOException e) {
            state.io.err().println("退出保存会话失败：" + e.getMessage());
        }
    }

    private static final class ReplOptions {
        Path workspace = Path.of("").toAbsolutePath().normalize();
        String model;
        String endpoint;
        String apiKey;
        String protocol;
        PermissionMode permissionMode = PermissionMode.ASK;
        boolean permissionModeExplicit;
        String reasoningEffort = "";
        boolean effortExplicit;
        int maxSteps = DEFAULT_REPL_MAX_STEPS;
        int timeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS;
        boolean completionChecks;
        String resumeTarget;
        boolean listSessions;
        String initialPrompt = "";
        boolean help;

        ReplOptions(Map<String, String> env) {
            this.model =
                HeadlessCli.firstNonBlank(env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"), env.get("ANTHROPIC_MODEL"));
            this.endpoint = HeadlessCli.firstNonBlank(env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"),
                env.get("ANTHROPIC_BASE_URL"));
            this.apiKey = HeadlessCli.firstNonBlank(env.get("PILOT_MODEL_API_KEY"), env.get("OPENAI_API_KEY"),
                env.get("ANTHROPIC_API_KEY"));
            this.protocol = HeadlessCli.firstNonBlank(env.get("PILOT_MODEL_PROTOCOL"), "auto");
        }

        HeadlessCli.Options toHeadlessOptions() {
            return new HeadlessCli.Options(initialPrompt, workspace, model, endpoint, apiKey, protocol, permissionMode,
                maxSteps, timeoutSeconds, HeadlessCli.OutputFormat.TEXT, null, completionChecks, help);
        }
    }

    private static final class ReplState {
        final ReplOptions options;
        final CliSessionStore store;
        final ModelClient client;
        final TerminalIo io;
        final InteractiveCliApprovalBroker broker;
        final List<Message> history;
        ToolRegistry tools;
        CliSessionRecord session;
        PermissionMode permissionMode;
        String reasoningEffort;

        ReplState(ReplOptions options, CliSessionStore store, ModelClient client, TerminalIo io,
            CliSessionRecord session) {
            this.options = options;
            this.store = store;
            this.client = client;
            this.io = io;
            this.broker = new InteractiveCliApprovalBroker(io.reader(), io.out(), io.ansi());
            this.tools = CoreWorkspaceTools.headless(options.workspace);
            this.session = session;
            this.history = new ArrayList<>(CliSessionStore.toConversationMessages(session));
            this.permissionMode = !options.permissionModeExplicit && !session.permissionMode().isBlank()
                ? safeParsePermissionMode(session.permissionMode(), options.permissionMode) : options.permissionMode;
            this.reasoningEffort = !options.effortExplicit && !session.reasoningEffort().isBlank()
                ? session.reasoningEffort() : options.reasoningEffort;
        }
    }
}
