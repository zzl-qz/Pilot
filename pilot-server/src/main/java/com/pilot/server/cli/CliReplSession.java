package com.pilot.server.cli;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.kit.util.Checks;
import com.pilot.server.cli.CliReplTerminal.TerminalIo;
import com.pilot.server.cli.CliSessionStore.CliSessionRecord;
import com.pilot.server.tool.CoreWorkspaceTools;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 交互式 REPL 运行期会话状态与启动参数解析协作者。
 * 统一维护当前会话记录、内存对话历史、权限模式、推理强度及终端审批状态。
 */
@Slf4j
@Getter
@Setter
class CliReplSession {

    private static final int MAX_REPL_STEPS = 500; // 交互单轮最大步数上限
    private static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 300; // 单次模型请求默认超时（秒）
    private static final int MAX_REQUEST_TIMEOUT_SECONDS = 3600; // 单次模型请求超时上限（秒）
    private static final Set<String> VALID_EFFORTS = Set.of("off", "low", "medium", "high", "max"); // 支持的推理强度值
    private static final Set<String> VALUE_FLAGS = Set.of("-C", "--workspace", "--model", "--endpoint", "--api-key",
        "--protocol", "--permission-mode", "--effort", "--reasoning-effort", "--max-steps", "--timeout-seconds"); // 带值启动选项集合

    private final Options options; // REPL 启动选项
    private final CliSessionStore store; // 会话持久化仓库
    private final ModelClient client; // 模型调用客户端
    private final TerminalIo io; // 终端输入输出句柄
    private final InteractiveCliApprovalBroker broker; // 终端交互审批代理
    private final List<Message> history; // 当前内存对话历史
    private ToolRegistry tools; // 工作区工具注册表
    private CliSessionRecord session; // 当前活跃的持久化会话记录
    private PermissionMode permissionMode; // 当前生效的权限档位
    private String reasoningEffort; // 当前生效的模型推理强度

    /** 恢复时从旧会话取历史，显式传入的权限和推理强度优先。 */
    CliReplSession(Options options, CliSessionStore store, ModelClient client, TerminalIo io,
        CliSessionRecord session) {
        this.options = Checks.isNotNull(options, "options 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.client = Checks.isNotNull(client, "client 不能为空");
        this.io = Checks.isNotNull(io, "io 不能为空");
        this.session = Checks.isNotNull(session, "session 不能为空");
        this.broker = new InteractiveCliApprovalBroker(io.getReader(), io.getOut(), io.isAnsi());
        this.tools = CoreWorkspaceTools.headless(options.getWorkspace());
        this.history = new ArrayList<>(CliSessionStore.toConversationMessages(session));
        // 要看用户有没有传这个选项，默认值不能盖掉上次的选择。
        this.permissionMode = !options.isPermissionModeExplicit() && !session.permissionMode().isBlank()
            ? safeParsePermissionMode(session.permissionMode(), options.getPermissionMode())
            : options.getPermissionMode();
        this.reasoningEffort = !options.isEffortExplicit() && !session.reasoningEffort().isBlank()
            ? session.reasoningEffort() : options.getReasoningEffort();
    }

    /** 按启动选项创建新会话或恢复指定历史会话。 */
    static CliReplSession initialize(Options options, CliSessionStore store, ModelClient client, TerminalIo io) {
        try {
            CliSessionRecord session = resolveInitialSession(options, store, io);
            return session == null ? null : new CliReplSession(options, store, client, io, session);
        } catch (IllegalArgumentException | IOException e) {
            io.getErr().println("初始化会话失败：" + e.getMessage());
            return null;
        }
    }

    /** 指定了要恢复的会话却找不到时提示退出，避免误开新会话。 */
    private static CliSessionRecord resolveInitialSession(Options options, CliSessionStore store, TerminalIo io)
        throws IOException {
        if (options.getResumeTarget() == null) {
            return store.create(options.getWorkspace(), options.getModel(), options.getPermissionMode(),
                options.getReasoningEffort());
        }
        Optional<CliSessionRecord> loaded = loadTargetSession(store, options.getResumeTarget());
        if (loaded.isEmpty()) {
            io.getErr().println("未找到可恢复的 CLI 会话：" + options.getResumeTarget());
            return null;
        }
        return loaded.get();
    }

    /** 交互模式下，选项以外的文字会作为进来后的第一个问题。 */
    static Options parseOptions(String[] args, Map<String, String> env) {
        Options opts = new Options(env);
        int start = args.length > 0 && ("repl".equals(args[0]) || "chat".equals(args[0])) ? 1 : 0;
        List<String> positionals = new ArrayList<>();
        for (int i = start; i < args.length; i++) {
            String arg = args[i];
            if (applyBooleanFlag(opts, arg)) {
                continue;
            }
            // 恢复命令可以不带 ID，别把后面的另一个选项吃掉。
            if ("--resume".equals(arg)) {
                opts.setResumeTarget((i + 1 < args.length && !args[i + 1].startsWith("-")) ? args[++i] : "latest");
                continue;
            }
            if (arg.startsWith("--resume=")) {
                String value = arg.substring("--resume=".length()).strip();
                opts.setResumeTarget(value.isEmpty() ? "latest" : value);
                continue;
            }
            int eq = arg.indexOf('=');
            String flagName = eq > 0 ? arg.substring(0, eq) : arg;
            if (VALUE_FLAGS.contains(flagName)) {
                String value = eq > 0 ? arg.substring(eq + 1) : CliOptionParser.nextValue(args, ++i, flagName);
                applyValueFlag(opts, flagName, value);
                continue;
            }
            // 未知开关不能被悄悄拼到用户问题里。
            Checks.isTrue(!arg.startsWith("-"), () -> new IllegalArgumentException("不支持的参数：" + arg));
            positionals.add(arg);
        }
        opts.setInitialPrompt(String.join(" ", positionals).strip());
        return opts;
    }

    static Optional<CliSessionRecord> loadTargetSession(CliSessionStore store, String target) throws IOException {
        return "latest".equalsIgnoreCase(target.strip()) ? store.loadLatest() : store.load(target);
    }

    /** 历史记录中的权限名称可能已过时，解析失败时沿用当前值。 */
    static PermissionMode safeParsePermissionMode(String raw, PermissionMode fallback) {
        try {
            return CliOptionParser.parsePermissionMode(raw);
        } catch (IllegalArgumentException e) {
            log.debug("忽略无法解析的历史权限模式 {}：{}", raw, e.getMessage());
            return fallback;
        }
    }

    static boolean isInvalidSessionId(String target) {
        return !"latest".equalsIgnoreCase(target.strip()) && !CliSessionStore.isValidSessionId(target);
    }

    static boolean isValidEffort(String effort) {
        return VALID_EFFORTS.contains(effort);
    }

    void saveSilently() {
        try {
            this.session = store.save(session);
        } catch (IOException e) {
            io.getErr().println("退出保存会话失败：" + e.getMessage());
        }
    }

    void replaceHistory(List<Message> nextHistory) {
        history.clear();
        history.addAll(nextHistory);
    }

    void reloadHistoryFromSession() {
        replaceHistory(CliSessionStore.toConversationMessages(session));
    }

    /** 先拿走不需要参数的开关，剩下的再按带值选项或问题正文处理。 */
    private static boolean applyBooleanFlag(Options opts, String arg) {
        return switch (arg) {
            case "-h", "--help" -> {
                opts.setHelp(true);
                yield true;
            }
            // 已经进了交互模式，认出这个开关即可，不用再改设置。
            case "--repl" -> true;
            case "--list-sessions" -> {
                opts.setListSessions(true);
                yield true;
            }
            case "--completion-checks" -> {
                opts.setCompletionChecks(true);
                yield true;
            }
            case "--no-completion-checks" -> {
                opts.setCompletionChecks(false);
                yield true;
            }
            default -> false;
        };
    }

    /** 记下命令行传了哪些设置，后面恢复历史时要用。 */
    private static void applyValueFlag(Options opts, String flag, String value) {
        switch (flag) {
            case "-C", "--workspace" -> opts.setWorkspace(Path.of(value).toAbsolutePath().normalize());
            case "--model" -> opts.setModel(value);
            case "--endpoint" -> opts.setEndpoint(value);
            case "--api-key" -> opts.setApiKey(value);
            case "--protocol" -> opts.setProtocol(value);
            // 即使用户明确选了默认档位，也要覆盖历史会话里的不同设置。
            case "--permission-mode" -> {
                opts.setPermissionMode(CliOptionParser.parsePermissionMode(value));
                opts.setPermissionModeExplicit(true);
            }
            case "--effort", "--reasoning-effort" -> {
                String normalized = value.strip().toLowerCase(Locale.ROOT);
                Checks.isTrue(VALID_EFFORTS.contains(normalized),
                    () -> new IllegalArgumentException("未知的推理强度：" + value + "（支持 off / low / medium / high / max）"));
                opts.setReasoningEffort(normalized);
                opts.setEffortExplicit(true);
            }
            case "--max-steps" ->
                opts.setMaxSteps(CliOptionParser.parseBoundedInt(value, 1, MAX_REPL_STEPS, "--max-steps"));
            case "--timeout-seconds" -> opts.setTimeoutSeconds(
                CliOptionParser.parseBoundedInt(value, 5, MAX_REQUEST_TIMEOUT_SECONDS, "--timeout-seconds"));
            default -> throw new IllegalArgumentException("不支持的参数：" + flag);
        }
    }

    /** 交互式 REPL 启动配置参数。 */
    @Getter
    @Setter
    static class Options {

        private Path workspace = Path.of("").toAbsolutePath().normalize(); // 工作区根目录
        private String model; // 模型名称
        private String endpoint; // 模型端点 URL
        private String apiKey; // 模型访问密钥
        private String protocol; // 模型协议类型
        private PermissionMode permissionMode = PermissionMode.ASK; // 默认权限模式
        private boolean permissionModeExplicit; // 命令行是否显式指定权限模式
        private String reasoningEffort = ""; // 推理强度
        private boolean effortExplicit; // 命令行是否显式指定推理强度
        private int maxSteps = InteractiveCliRepl.DEFAULT_REPL_MAX_STEPS; // 单轮最大步数
        private int timeoutSeconds = DEFAULT_REQUEST_TIMEOUT_SECONDS; // 单次模型请求超时（秒）
        private boolean completionChecks; // 是否开启严格收尾门禁
        private String resumeTarget; // 待恢复的会话 ID 或 latest
        private boolean listSessions; // 是否仅列出会话
        private String initialPrompt = ""; // 启动后立即执行的首轮提示词
        private boolean help; // 是否显示帮助

        /** 未传模型选项时依次读取 Pilot 和各家兼容的环境变量。 */
        Options(Map<String, String> env) {
            this.model = CliOptionParser.firstNonBlank(env.get("PILOT_MODEL"), env.get("OPENAI_MODEL"),
                env.get("ANTHROPIC_MODEL"));
            this.endpoint = CliOptionParser.firstNonBlank(env.get("PILOT_MODEL_ENDPOINT"), env.get("OPENAI_BASE_URL"),
                env.get("ANTHROPIC_BASE_URL"));
            this.apiKey = CliOptionParser.firstNonBlank(env.get("PILOT_MODEL_API_KEY"), env.get("OPENAI_API_KEY"),
                env.get("ANTHROPIC_API_KEY"));
            this.protocol = CliOptionParser.firstNonBlank(env.get("PILOT_MODEL_PROTOCOL"), "auto");
        }

        HeadlessCli.Options toHeadlessOptions() {
            return new HeadlessCli.Options(initialPrompt, workspace, model, endpoint, apiKey, protocol, permissionMode,
                maxSteps, timeoutSeconds, HeadlessCli.OutputFormat.TEXT, null, completionChecks, help);
        }
    }
}
