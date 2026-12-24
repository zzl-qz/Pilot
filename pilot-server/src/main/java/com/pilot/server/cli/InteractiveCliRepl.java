package com.pilot.server.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.Cancellation;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.util.HostOs;
import com.pilot.server.cli.CliReplTerminal.TerminalIo;
import com.pilot.server.cli.CliReplTerminal.TurnRenderer;

import lombok.extern.slf4j.Slf4j;

/**
 * 交互式可恢复多轮 CLI REPL：支持断点续聊（{@code --resume}）、会话列表（{@code --list-sessions}）、
 * 实时流式输出、终端交互审批以及斜杠命令。单轮默认 100 步，整个会话不设总时长上限。
 */
@Slf4j
public final class InteractiveCliRepl {

    static final int DEFAULT_REPL_MAX_STEPS = 100; // 交互 REPL 单轮默认最大执行步数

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
        CliReplSession.Options options;
        try {
            options = CliReplSession.parseOptions(args, safeEnv);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return HeadlessCli.EXIT_INVALID_ARGS;
        }
        if (options.isHelp()) {
            HeadlessCli.printUsage(out);
            return HeadlessCli.EXIT_OK;
        }
        if (!Files.isDirectory(options.getWorkspace())) {
            err.println("参数错误：工作区目录不存在：" + options.getWorkspace());
            return HeadlessCli.EXIT_INVALID_ARGS;
        }

        CliSessionStore store = CliSessionStore.forWorkspace(options.getWorkspace());
        if (options.isListSessions()) {
            return CliReplTerminal.printSessionList(store, options.getWorkspace(), null, out, err);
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

    private static int startSessionLoop(CliReplSession.Options options, CliSessionStore store, ModelClient client,
        TerminalIo io) {
        CliReplSession state = CliReplSession.initialize(options, store, client, io);
        if (state == null) {
            return options.getResumeTarget() != null && CliReplSession.isInvalidSessionId(options.getResumeTarget())
                ? HeadlessCli.EXIT_INVALID_ARGS : HeadlessCli.EXIT_ERROR;
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread shutdownHook = new Thread(() -> cancelled.set(true), "pilot-repl-shutdown");
        boolean hookRegistered = registerShutdownHook(shutdownHook);
        try {
            CliReplTerminal.printBanner(io, options.getWorkspace(), state.getSession(), state.getPermissionMode(),
                options.getMaxSteps(), options.getResumeTarget() != null);
            if (!options.getInitialPrompt().isBlank()) {
                executeTurn(state, options.getInitialPrompt(), cancelled::get);
            }
            runReadEvalLoop(state, cancelled);
            return HeadlessCli.EXIT_OK;
        } finally {
            unregisterShutdownHook(hookRegistered, shutdownHook);
            state.saveSilently();
            io.getOut().println("恢复命令：pilot --resume " + state.getSession().sessionId());
            io.getOut().flush();
        }
    }

    private static void runReadEvalLoop(CliReplSession state, AtomicBoolean cancelled) {
        while (!cancelled.get()) {
            state.getIo().getOut().print("\n" + state.getIo().style(CliReplTerminal.ANSI_CYAN,
                "pilot [" + CliReplTerminal.modeLabel(state.getPermissionMode()) + "] > "));
            state.getIo().getOut().flush();
            String line;
            try {
                line = state.getIo().getReader().readLine();
            } catch (IOException e) {
                state.getIo().getErr().println("读取输入失败：" + e.getMessage());
                break;
            }
            if (line == null) {
                state.getIo().getOut().println();
                break;
            }
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            if (!dispatchInputLine(state, trimmed, cancelled)) break;
        }
    }

    private static boolean dispatchInputLine(CliReplSession state, String trimmed, AtomicBoolean cancelled) {
        if (trimmed.startsWith("/")) return CliReplCommands.handle(state, trimmed);
        executeTurn(state, trimmed, cancelled::get);
        return true;
    }

    private static void executeTurn(CliReplSession state, String prompt, Cancellation cancellation) {
        Path workspace = state.getOptions().getWorkspace();
        String systemPrompt = buildInteractiveSystemPrompt(workspace, state.getTools().names());
        AgentLoop.Config config = new AgentLoop.Config(state.getOptions().getMaxSteps(), 0, 3, systemPrompt, List::of,
            120_000, state.getOptions().isCompletionChecks());
        AgentLoop loop = new AgentLoop(state.getClient(), state.getTools(),
            new PolicyPermissionGate(state.getPermissionMode()), state.getBroker(), config, cancellation)
            .withSelfReview(false).withQualityWorkspace(workspace)
            .withReadOnlySession(state.getPermissionMode() == PermissionMode.READ_ONLY).withLintGate(
                state.getOptions().isCompletionChecks() ? LintGate.enabled().withShallowChecks(false)
                    : LintGate.disabled());
        TurnRenderer renderer = new TurnRenderer(state.getIo());
        List<Message> historySnapshot = List.copyOf(state.getHistory());

        AgentLoop.Result result;
        try {
            result = ModelRequestScope.withReasoningEffort(state.getReasoningEffort(),
                () -> loop.run(prompt, historySnapshot, renderer::onEvent));
        } catch (RuntimeException e) {
            renderer.finishLine();
            state.getIo().getErr()
                .println("本轮执行异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        String finalText = result.finalText() == null ? "" : result.finalText();
        renderer.finishWithFallback(finalText);
        if (result.failed()) {
            state.getIo().getErr().println("本轮未完成（" + result.failureCode() + "）");
            return;
        }

        // 仅在轮次成功后更新内存历史并落盘会话记录
        state.replaceHistory(result.conversation());
        try {
            state.setSession(state.getStore().appendTurn(state.getSession(), prompt, finalText, result.changedFiles()));
        } catch (IOException e) {
            state.getIo().getErr().println("保存会话失败：" + e.getMessage());
        }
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
}
