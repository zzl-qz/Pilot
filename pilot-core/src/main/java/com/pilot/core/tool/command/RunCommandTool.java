package com.pilot.core.tool.command;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.NativeShellResolver;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeShell;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.runtime.ClasspathSelfHeal;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * 在工作区内执行受限命令，用于构建、测试、运行开发服务和查看仓库。
 *
 * <p>安全边界：
 * <ul>
 *   <li>命令名不靠固定名单放行；提权、越界删除、全局发布和会再执行程序的参数仍拒绝；</li>
 *   <li>解析后不交给 shell 二次解释：单条命令直接以参数数组启动，{@code && || ; |} 串联时每个词都重新加单引号，
 *       引号外的重定向、命令替换、子 shell、后台符一律拒绝；</li>
 *   <li>每个命令段独立判定（{@link CommandPolicy}）：查看类命令只读放行，构建/测试/写文件按档位审批，
 *       发布与全局安装直接拒绝；文件类工具的路径参数必须在工作区内；</li>
 *   <li>{@code git} 允许只读子命令与 {@code add}/{@code commit}，其余写操作需人工执行；</li>
 *   <li>强制超时、输出上限；子进程只继承构建所需的环境变量，凭据名不会传进去，输出里再做一次脱敏。</li>
 * </ul>
 *
 * <p>权限按「本次调用」判定（{@link #readOnly(Map)}）：整条命令都是只读查看时，{@code READ_ONLY} 与
 * {@code ASK} 档位直接放行；其余沿用「READ_ONLY 拒绝、ASK/AUTO_EDIT 逐次审批」。
 */
public final class RunCommandTool implements Tool, ProducesCheck {
    private static final Logger LOG = LoggerFactory.getLogger(RunCommandTool.class);
    private static final Pattern EXIT_CODE = Pattern.compile("^退出码: (-?\\d+)", Pattern.MULTILINE);
    /** 运行器自己的失败退出码（沙箱没建立起来，命令根本没跑），与命令自身失败区分。 */
    private static final int SANDBOX_RUNNER_FAILURE = 127;
    private static final String SANDBOX_RUNNER_MARKER = "pilot-sandbox:";

    private static final boolean WINDOWS = HostOs.isWindows();
    /** Windows 上常见的 Unix 文件命令：没有对应的可执行文件，原样重试不会变好。 */
    private static final List<String> UNIX_FILE_COMMANDS = List.of("ls", "cat", "head", "tail", "find", "dir");
    /** 各平台都可能有、但未必安装的搜索命令：缺失时改用 search_text 更可靠。 */
    private static final List<String> SEARCH_COMMANDS = List.of("rg", "grep");
    /** 启动失败里代表「可执行文件不存在」的两种写法（Windows 与 POSIX）。 */
    private static final Pattern MISSING_EXECUTABLE = Pattern.compile("CreateProcess error=2|Cannot run program");
    private static final Pattern DEV_SERVER_COMMAND = Pattern.compile(
        "(?i)(?:\\b(?:npm|pnpm|yarn|bun)(?:\\.cmd)?\\s+(?:run\\s+)?(?:dev|start|serve|preview)(?:[:_-][a-z0-9_-]+)?\\b"
            + "|\\b(?:vite|next\\s+(?:dev|start)|nuxt\\s+dev|nuxi\\s+dev|astro\\s+dev|webpack-dev-server|nodemon|ts-node-dev)\\b"
            + "|\\b(?:uvicorn|gunicorn|hypercorn|flask\\s+run|manage\\.py\\s+runserver)\\b"
            + "|\\b(?:spring-boot:run|bootrun|quarkus:dev|micronaut:run)\\b"
            + "|\\b(?:rails\\s+(?:server|s)|php\\s+artisan\\s+serve|hugo\\s+server|jekyll\\s+serve)\\b"
            + "|\\bnode\\s+\\S*(?:server|app|index|main)\\.[cm]?[jt]s\\b)");
    private static final String DEV_SERVER_MANAGE_HINT =
        "[服务提示] 检测到常驻开发服务命令仍在运行，建议优先改用 manage_service(action=\"start\", ...) 启动与探活" + "（自动端口防冲突、HTTP/TCP 就绪检查与进程树回收）。";
    private static final int BACKGROUND_TAIL_CHARS = 2_000;
    /**
     * Windows PowerShell 5.1 链式脚本里每个管道单元执行后的退出码捕获。必须先置 null 的
     * {@code $global:LASTEXITCODE}：块内赋值不加 {@code global:} 只会建块内局部变量，原生命令写入的值盖不住，
     * 而 5.1 里原生命令非 0 退出时 {@code $?} 仍为 True。置 null 后若仍为空，说明命令没启动（找不到可执行文件），
     * 此时看 {@code $?}。
     */
    private static final String EXIT_CODE_CAPTURE =
        "; $script:pilotCode = if ($null -ne $global:LASTEXITCODE) { $global:LASTEXITCODE }"
            + " elseif ($?) { 0 } else { 1 }";
    /** 连续到第几次同类缺失命令时要求换工具。 */
    private static final int MISSING_COMMAND_ESCALATE_AT = 2;
    /** 连续缺失文件命令导致的启动失败次数；换成其他失败就清零。 */
    private int missingCommandFailures;
    private static final int MAX_TOKENS = 512;
    /** Windows CreateProcess 命令行上限 32,768 字符；超过 28 KiB 改写沙箱临时 .ps1 并用 -File 执行。 */
    private static final int WINDOWS_ENCODED_COMMAND_LIMIT = 28 * 1024;
    private static final String WINDOWS_TEMP_SCRIPT_PLACEHOLDER = "__PILOT_TEMP_PS1__";
    private static final int MAX_OUTPUT_CHARS = 16_000;
    private static final int MAX_SYNC_OUTPUT_BYTES = 1024 * 1024;
    private static final int HEAD_CHARS = 6_000;
    private static final long COMPLETED_INLINE_CHARS = 16_000L;
    private static final int COMPLETED_HEAD_CHARS = 5_000;
    private static final int COMPLETED_TAIL_CHARS = 9_000;
    private static final Set<String> NODE_JS_TOOLS = Set.of("npm", "npx", "pnpm", "yarn", "bun", "corepack", "node");
    private static final long DEFAULT_TIMEOUT_MS = 120_000L;
    private static final long MAX_TIMEOUT_MS = 600_000L;
    /** 测试里改短，生产用 ForegroundPace 的默认值。 */
    long silenceLimitMs = ForegroundPace.SILENCE_LIMIT_MS;
    long holdLimitMs = ForegroundPace.HOLD_LIMIT_MS;
    /** 后台启动测试/构建命令时短等 3 秒：短单测直接同轮返回终态，省去额外 command_status 回合。 */
    long backgroundTestGraceMs = 3_000L;

    private final PathValidator paths;
    private final CommandTaskManager commandTasks;
    private final String sessionId;
    private final CommandChangeTracker changes;
    private ReadGuard reads = ReadGuard.allowAll();
    /** 只读命令在工作区指纹没变、且仍在有效期内时不再执行。测试可改短。 */
    long readOnlyCacheTtlMs = 15_000L;
    private final Map<String, CachedReadOnly> readOnlyAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<String> LIVE_PROBES = Set.of("curl", "lsof", "ss", "netstat", "ps", "tasklist");
    private static final Set<String> FILE_DUMPS =
        Set.of("cat", "nl", "head", "tail", "sed", "bat", "less", "more", "type", "get-content", "gc");

    private record CachedReadOnly(int revision, long at) {
    }

    private static final long PREPARE_CACHE_TTL_NANOS = TimeUnit.MILLISECONDS.toNanos(1_500L);
    private static final int MAX_PREPARE_CACHE_ENTRIES = 32;

    private record PrepCacheKey(CommandArgs args, boolean enforceScope, EffectiveSandbox sandbox,
        boolean nativeAvailable, int readsRevision, int protectedPortsHash, boolean enforceDedicatedTools,
        boolean managedServiceMode) {
    }

    private record CachedPreparation(Preparation preparation, long expiresAtNanos) {
    }

    private final Map<PrepCacheKey, CachedPreparation> prepareCache = new ConcurrentHashMap<>();
    final AtomicInteger prepareComputeCountForTests = new AtomicInteger();

    private boolean enforceDedicatedTools;
    private boolean managedServiceMode;
    private volatile BooleanSupplier sandboxEnabled;
    private volatile java.util.function.Supplier<SandboxMode> sandboxMode;

    public RunCommandTool(PathValidator paths) {
        this(paths, null, null, CommandChangeTracker.none());
    }

    public RunCommandTool(PathValidator paths, CommandChangeTracker changes) {
        this(paths, null, null, changes);
    }

    /** 和读文件共用一份观察记录，文件改过之后只读命令会重新执行。 */
    public RunCommandTool withReads(ReadGuard reads) {
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
        return this;
    }

    /** 绑定按项目/会话动态解析的 OS 沙箱开关；未设置时沿用全局 {@link OsSandbox#isSandboxEnabled()}。 */
    public RunCommandTool withSandboxEnabled(BooleanSupplier sandboxEnabled) {
        this.sandboxEnabled = sandboxEnabled;
        return this;
    }

    /** 绑定按项目/会话解析的沙箱模式；优先于布尔开关。 */
    public RunCommandTool withSandboxMode(java.util.function.Supplier<SandboxMode> sandboxMode) {
        this.sandboxMode = sandboxMode;
        return this;
    }

    /** 启用「专用工具优先」硬拦截：阻止用 cat/head/tail/sed/awk/grep/rg/find 替代专用文件/搜索工具。 */
    public RunCommandTool withDedicatedToolEnforcement(boolean enabled) {
        this.enforceDedicatedTools = enabled;
        return this;
    }

    /** 会话运行使用受托管命令；独立沙箱工具继续使用同步构造器。 */
    public RunCommandTool(PathValidator paths, CommandTaskManager commandTasks, String sessionId) {
        this(paths, commandTasks, sessionId, CommandChangeTracker.none());
    }

    public RunCommandTool(PathValidator paths, CommandTaskManager commandTasks, String sessionId,
        CommandChangeTracker changes) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.commandTasks = commandTasks;
        this.sessionId = commandTasks == null ? null : requireSessionId(sessionId);
        this.changes = changes == null ? CommandChangeTracker.none() : changes;
    }

    /**
     * 把子代理作用域里的命令改由托管登记：worktree 交回/删除前用同一个管理器即可看到子代理仍在运行的命令。
     * 已经登记过的实例保持不变。
     */
    public RunCommandTool useManagedTasks(CommandTaskManager manager, String session) {
        if (commandTasks != null || manager == null) {
            return this;
        }
        return new RunCommandTool(paths, manager, requireSessionId(session), changes)
            .withDedicatedToolEnforcement(enforceDedicatedTools).withSandboxEnabled(sandboxEnabled)
            .withSandboxMode(sandboxMode).withReads(reads);
    }

    /** 已登记的托管会话；未接入 CommandTaskManager 时为空，供测试与诊断核对命令归属。 */
    public Optional<String> managedSessionId() {
        return Optional.ofNullable(sessionId);
    }

    private static String requireSessionId(String session) {
        return Objects.requireNonNull(session, "sessionId must not be null");
    }

    @Override
    public String name() {
        return ToolNames.RUN_COMMAND;
    }

    @Override
    public String description() {
        return PromptLibrary.standard().render("tools/run_command", Map.of("inspection", inspectionList(),
            "development", String.join("/", CommandPolicy.DEVELOPMENT.stream().sorted().toList()), "mutators",
            String.join("/", CommandPolicy.FILE_MUTATORS.stream().sorted().toList()), "gitReadonly",
            String.join("/", CommandPolicy.GIT_READONLY.stream().sorted().toList()), "gitWrite",
            String.join("/", CommandPolicy.GIT_WRITE.stream().sorted().toList()), "backgroundHelp",
            commandTasks == null ? "本运行环境仅支持同步执行。"
                : "构建与测试保持 background=false（前台超 2 分钟或普通命令 60 秒静默会自动转后台并返回任务 ID）；仅常驻服务或 interactive=true 才传 background=true。"
                    + windowsFileCommandNote()))
            .strip();
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new java.util.LinkedHashMap<>();
        properties.put("command", ToolSchemas.string("完整命令，如 \"mvn -q test\""));
        properties.put("workdir", ToolSchemas.string("可选，工作区内相对目录或项目附加目录，默认根目录"));
        properties.put("timeoutSeconds",
            Map.of("type", "integer", "minimum", 0, "maximum", 600, "description", "超时秒数：前台默认 120、后台默认 0，上限 600"));
        properties.put("unsandboxed",
            Map.of("type", "boolean", "default", false, "description", "可选：确需脱离 OS 沙箱（如全局安装）时设 true，经用户确认仅本次生效"));
        properties.put("escalation_reason", ToolSchemas.string("可选：unsandboxed=true 时的简明原因"));
        if (commandTasks != null) {
            properties.put("background", Map.of("type", "boolean", "default", false, "description",
                "仅常驻服务或 interactive=true 时设 true；普通测试与构建保持 false（默认 false，超时自动转后台）"));
            properties.put("interactive", Map.of("type", "boolean", "default", false, "description",
                "保留 stdin 供 command_input 写入（须配 background=true 且单条命令）"));
            properties.put("pty", Map.of("type", "boolean", "default", false, "description",
                "可选：启用 PTY（须 background=true 且 interactive=true；Windows 回退管道）"));
        }
        return ToolSchemas.object(properties, List.of("command"));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    /**
     * 按本次命令判定：整条命令都是查看类（ls/cat/rg/git status/curl localhost …）才算只读。
     * 无法通过校验的命令也放行到执行层——它只会返回具体错误，没有必要让用户为一条必然失败的命令点审批。
     */
    @Override
    public boolean readOnly(Map<String, Object> args) {
        Preparation preparation = prepare(args);
        if (preparation.error() != null) {
            // 仅 Windows 缺少 PowerShell 这类环境问题需要回退静态只读判定；
            // 其余确定被安全策略拒绝的命令直接放行到执行层返回 ERROR，避免先弹审批再报错。
            if (preparation.error().contains("Windows 上执行命令需要 PowerShell")) {
                return !requestedUnsandboxed(args) && staticReadOnly(ToolSupport.stringArg(args, "command"));
            }
            return true;
        }
        // 后台任务会常驻进程、出沙箱命令会直接访问宿主机，哪怕命令本身是查看类也要走审批。
        return !preparation.prepared().background() && !preparation.prepared().unsandboxed()
            && preparation.prepared().readOnly();
    }

    @Override
    public boolean parallelSafe(Map<String, Object> args) {
        return readOnly(args) && !confirm(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return confirmInfo(args) != null;
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        if (confirm(args)) {
            return true;
        }
        Map<String, Object> safe = args == null ? Map.of() : args;
        if (Boolean.TRUE.equals(safe.get("unsandboxed"))) {
            return true;
        }
        Object mode = safe.get("sandboxMode");
        return mode instanceof String value && !value.isBlank() && !"sandboxed".equalsIgnoreCase(value);
    }

    @Override
    public boolean hardBlocked(Map<String, Object> args) {
        Preparation preparation = prepare(args);
        return preparation.error() != null && !preparation.error().contains("Windows 上执行命令需要 PowerShell");
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        ConfirmInfo info = confirmInfo(args);
        if (info == null) {
            return null;
        }
        String raw = ToolSupport.stringArg(args, "command");
        String commandText = raw == null || raw.isBlank() ? "" : redact(raw.strip());
        if (info.unsandboxed()) {
            StringBuilder out = new StringBuilder("申请临时脱离 OS 沙箱在宿主机执行（仅本条命令生效）\n");
            out.append("原因：").append(info.reason());
            if (!commandText.isEmpty()) {
                out.append("\n命令：").append(commandText);
            }
            out.append("\n说明：点击允许后仅本条命令跳过 OS 沙箱在真机运行，后续命令仍自动恢复沙箱隔离；如不信任请拒绝。");
            return out.toString();
        }
        return commandText.isEmpty() ? info.reason() : info.reason() + "（命令：" + commandText + "）";
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        ConfirmInfo info = confirmInfo(args);
        if (info == null) {
            return Map.of();
        }
        Map<String, Object> binding = new java.util.LinkedHashMap<>();
        binding.put("highRisk", true);
        if (info.unsandboxed()) {
            binding.put("unsandboxed", true);
            binding.put("sandboxMode", "unsandboxed_once");
            binding.put("escalationReason", Texts.oneLine(info.reason(), 200));
        }
        return Map.copyOf(binding);
    }

    private record ConfirmInfo(String reason, boolean unsandboxed) {
    }

    private ConfirmInfo confirmInfo(Map<String, Object> args) {
        Preparation preparation = prepare(args, false);
        if (preparation.error() != null) {
            return null;
        }
        Prepared prepared = preparation.prepared();
        if (prepared.unsandboxed()) {
            return new ConfirmInfo(prepared.unsandboxedReason(), true);
        }
        return prepared.confirmReason() == null ? null : new ConfirmInfo(prepared.confirmReason(), false);
    }

    private static boolean requestedUnsandboxed(CommandArgs args) {
        return args != null && Boolean.TRUE.equals(args.unsandboxed());
    }

    private static boolean requestedUnsandboxed(Map<String, Object> args) {
        try {
            return requestedUnsandboxed(CommandArgs.parse(args));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String unsandboxedReason(CommandArgs args, String autoDetectedReason) {
        String custom = args == null ? null : args.escalationReason();
        String cleanedCustom = custom == null || custom.isBlank() ? null : Texts.oneLine(redact(custom.strip()), 200);
        if (autoDetectedReason != null) {
            return cleanedCustom == null ? autoDetectedReason : autoDetectedReason + "（" + cleanedCustom + "）";
        }
        if (requestedUnsandboxed(args)) {
            return cleanedCustom != null ? cleanedCustom : "模型申请临时脱离 OS 沙箱在宿主机执行该命令";
        }
        return null;
    }

    /**
     * 只按命令文本判断只读性。注定被策略拒绝的命令按只读放行，避免用户先审批再看到同一条错误。
     * 名字不在旧名单里的命令会真的执行，因此不再当成只读。
     */
    private boolean staticReadOnly(String raw) {
        if (raw == null || raw.isBlank()) {
            return true;
        }
        CommandChain.Parsed parsed = CommandChain.parse(raw);
        if (parsed.error() != null) {
            return true;
        }
        boolean readOnly = true;
        for (CommandChain.Segment segment : parsed.segments()) {
            CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
            if (prefix.error() != null || prefix.tokens().isEmpty()) {
                return true;
            }
            List<String> tokens = prefix.tokens();
            if (CommandPolicy.blocked(tokens, paths.root(), paths) != null || SelfProtection.check(tokens) != null
                || (!CommandPolicy.confirms(tokens) && CommandPolicy.forbidden(tokens) != null)
                || CommandPolicy.arguments(tokens, paths.root(), paths) != null) {
                return true;
            }
            readOnly &= CommandPolicy.readOnly(tokens);
        }
        return readOnly;
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        CommandArgs commandArgs;
        try {
            commandArgs = CommandArgs.parse(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        Preparation preparation = prepare(commandArgs, true);
        if (preparation.error() != null) {
            return ToolResult.text(preparation.error());
        }
        Prepared prepared = preparation.prepared();
        if (prepared.unsandboxed() && !ToolCallScope.userApproved()) {
            return ToolResult.text(
                "ERROR: 该命令需要临时脱离 OS 沙箱在宿主机执行（" + prepared.unsandboxedReason() + "），必须经过用户逐次明确审批；当前调用未获得用户批准，已拒绝执行。");
        }
        String raw = commandArgs.command();
        String cacheKey = raw + "\n" + prepared.workdir();
        String repeated = repeatedLook(raw);
        if (repeated != null) {
            return ToolResult.text(repeated);
        }
        if (!prepared.readOnly() || prepared.background()) {
            readOnlyAt.clear();
        } else {
            CachedReadOnly cached = readOnlyAt.get(cacheKey);
            long age = cached == null ? Long.MAX_VALUE : System.currentTimeMillis() - cached.at();
            if (cached != null && cached.revision() == reads.revision() && age <= readOnlyCacheTtlMs
                && cachesReadOnlyCommand(raw)) {
                return ToolResult.text("与上次相同，未再执行。命令: " + raw);
            }
        }
        CommandChangeTracker.Handle tracking;
        String trackingWarning = "";
        try {
            tracking = prepared.trackChanges() ? changes.begin(paths.root()) : CommandChangeTracker.Handle.none();
        } catch (RuntimeException e) {
            // 基线是 best-effort 的旁路记录，不是命令执行的前置条件。
            // 建立失败时命令照常执行，只把「本轮改动未纳入追踪」告诉模型和界面；
            // 真正的错误原因保留在警告里，避免只看到一句“命令未执行”。
            tracking = CommandChangeTracker.Handle.none();
            String cause =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            trackingWarning = ToolResults.CHANGE_TRACKING_UNAVAILABLE + "（" + redact(cause) + "）";
        }

        String text;
        boolean terminal;
        List<String> toolHints = prepared.toolHintTokens().isEmpty() ? prepared.command() : prepared.toolHintTokens();
        boolean healsClasspath = BuildToolEnvironment.isBuildTool(toolHints);
        if (healsClasspath) {
            // 先拍照再跑构建：失败编译会删掉模块的 class，快照是运行中服务的最后一道保险。
            ClasspathSelfHeal.ensureSnapshot();
        }
        if (commandTasks == null) {
            text = run(prepared);
            terminal = true;
        } else {
            ManagedRun managed = runManaged(prepared, tracking);
            text = managed.text();
            terminal = managed.terminal();
        }
        if (healsClasspath && terminal && !prepared.background()) {
            int restored = ClasspathSelfHeal.restoreMissing();
            if (restored > 0) {
                text = text + "\n注意：本次构建删掉了 " + restored + " 个运行中的 class 文件，已从启动快照恢复，服务无需重启。";
            }
        }
        if (terminal && sandboxRunnerFailed(text)) {
            // fail-closed 语义：沙箱没建立起来时命令根本没执行，不能当成普通构建失败让模型去读日志。
            text =
                "ERROR: 沙箱未能建立，命令没有执行。运行 scripts/repair-windows-sandbox-acl.ps1 -Path <工作区> " + "修复文件权限后重试。\n" + text;
        }
        // 三平台都在结果尾部标明这次交给谁执行：直接启动、cmd、PowerShell 或 /bin/sh。
        // 必须追加而不是加在开头：结果以 ERROR: 开头是全仓判断失败的口径（succeeded、DocumentIntake 等）。
        if (!prepared.shell().isEmpty() && !text.isEmpty()) {
            text = text + "\nShell: " + prepared.shell();
        }
        if (prepared.readOnly() && !prepared.background() && succeeded(text) && cachesReadOnlyCommand(raw)) {
            readOnlyAt.put(cacheKey, new CachedReadOnly(reads.revision(), System.currentTimeMillis()));
        }
        if (!terminal || !tracking.active()) {
            return ToolResult.text(withTrackingWarning(text, trackingWarning));
        }
        CommandChangeTracker.Result result;
        try {
            result = changes.finish(tracking);
        } catch (RuntimeException e) {
            result = new CommandChangeTracker.Result(List.of(), false, String.valueOf(e.getMessage()));
        }
        if (!result.complete()) {
            text = ToolResults.CHANGE_TRACKING_INCOMPLETE + "；不得据此宣称验证通过：" + result.warning() + "\n" + text;
        } else if (!result.warning().isBlank()) {
            text = text + "\n\n" + ToolResults.CHANGE_TRACKING_PARTIAL + "（" + result.warning() + "）";
        }
        return new ToolResult(withTrackingWarning(text, trackingWarning), result.changedPaths(), List.of());
    }

    /** 整文件已经通过 read_file 完整交付且未变化、未因压缩失效时，不再用 cat/type/Get-Content 重复倾倒同一份全文。 */
    private String repeatedLook(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        for (Path file : dumpedFiles(command)) {
            String stamp = reads.observationStamp(file);
            if (!stamp.isEmpty() && reads.isFullyDelivered(file, stamp)) {
                String ranges = ReadGuard.LineRange.formatAll(reads.deliveredRanges(file, stamp));
                return "文件未变化，沿用刚才通过 read_file 读过的 " + paths.display(file) + "（已交付区间：" + ranges
                    + "）。不要再重复倾倒全文；如需查看特定片段请用 read_file 指定行号，或改看别的文件。";
            }
        }
        return null;
    }

    private List<Path> dumpedFiles(String command) {
        String[] tokens = command.strip().split("\\s+");
        if (tokens.length == 0 || !FILE_DUMPS.contains(CommandPolicy.leaf(tokens[0]).toLowerCase(Locale.ROOT))) {
            return List.of();
        }
        List<Path> found = new ArrayList<>();
        for (int index = 1; index < tokens.length; index++) {
            String token = tokens[index];
            if (token.startsWith("-") || token.contains("|") || token.contains(";") || token.contains("&")
                || token.contains(",") || token.contains("*")) {
                continue;
            }
            String cleaned = token.replace("'", "").replace("\"", "");
            try {
                Path file = paths.resolve(cleaned);
                if (Files.isRegularFile(file)) {
                    found.add(file);
                }
            } catch (RuntimeException ignored) {
                // 不是工作区文件就留给命令自己执行
            }
        }
        return found;
    }

    /** 端口、进程和网络状态不跟着工作区文件走，不能因为文件没变就跳过。 */
    static boolean cachesReadOnlyCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String leaf = CommandPolicy.leaf(command.strip().split("\\s+")[0]);
        return !LIVE_PROBES.contains(leaf);
    }

    /**
     * 运行器自身的失败：退出码 127 且带 {@code pilot-sandbox:} 诊断行，说明命令根本没执行。
     * 和「命令跑了但被沙箱拒绝」「命令跑了但自己失败」分开，模型才知道该修环境还是改代码。
     */
    static boolean sandboxRunnerFailed(String text) {
        if (text == null || !text.contains(SANDBOX_RUNNER_MARKER)) {
            return false;
        }
        Matcher matcher = EXIT_CODE.matcher(text);
        Integer code = null;
        while (matcher.find()) {
            code = Integer.parseInt(matcher.group(1));
        }
        return code != null && code == SANDBOX_RUNNER_FAILURE;
    }

    private static boolean succeeded(String text) {
        if (text == null || text.startsWith("ERROR:")) {
            return false;
        }
        return text.contains("退出码: 0") || text.contains("状态: COMPLETED");
    }

    private static String withTrackingWarning(String text, String warning) {
        if (warning == null || warning.isBlank()) {
            return text;
        }
        return text + "\n\n" + warning;
    }

    private Preparation prepare(Map<String, Object> args) {
        return prepare(args, true);
    }

    private Preparation prepare(Map<String, Object> args, boolean enforceScope) {
        CommandArgs parsed;
        try {
            parsed = CommandArgs.parse(args);
        } catch (IllegalArgumentException e) {
            return Preparation.error("ERROR: " + e.getMessage());
        }
        return prepare(parsed, enforceScope);
    }

    /** 受限直接参数数组启动结果（供 E2E 规格等无 shell 注入路径复用 CommandPolicy 与 OS 沙箱）。 */
    public record DirectArgvLaunch(ProcessBuilder builder, String displayCommand, String error) {
        static DirectArgvLaunch error(String message) {
            return new DirectArgvLaunch(null, "", message);
        }
    }

    private static final Set<String> DIRECT_ARGV_DISALLOWED_BINARIES =
        Set.of("sh", "bash", "zsh", "dash", "fish", "csh", "tcsh", "ksh", "cmd", "cmd.exe", "cmd.com", "powershell",
            "powershell.exe", "pwsh", "pwsh.exe", "env", "env.exe", "sudo", "su", "doas", "pkexec");

    /**
     * 按与 {@code run_command} 相同的 {@link CommandPolicy}、{@link SelfProtection}、{@link PathValidator}
     * 及 OS 沙箱边界校验直接参数数组（无 shell 解释、杜绝命令注入），返回可直接交由 {@link CommandTaskManager} 执行的 {@link ProcessBuilder}。
     */
    public static DirectArgvLaunch prepareDirectArgv(PathValidator paths, Path workingDir, List<String> argv,
        BooleanSupplier sandboxEnabled, java.util.function.Supplier<SandboxMode> sandboxMode) {
        if (paths == null) {
            return DirectArgvLaunch.error("缺少工作区路径校验器");
        }
        String argvError = validateDirectArgv(argv);
        if (argvError != null) {
            return DirectArgvLaunch.error(argvError);
        }
        Path resolvedWorkdir = resolveDirectWorkdir(paths, workingDir);
        if (resolvedWorkdir == null) {
            return DirectArgvLaunch.error("工作目录越界或不存在: " + workingDir);
        }
        RunCommandTool validatorTool = forService(paths, sandboxEnabled, sandboxMode);
        SegmentCheck check =
            validatorTool.checkSegment(new CommandChain.Segment(List.copyOf(argv), true), resolvedWorkdir, true);
        String policyError = directArgvPolicyError(check);
        if (policyError != null) {
            return DirectArgvLaunch.error(policyError);
        }
        List<String> actual = validatorTool.withWrapper(check.tokens(), resolvedWorkdir);
        CommandLaunch launch = validatorTool.launch(actual, resolvedWorkdir, check.env(), false, false);
        if (launch.builder() == null) {
            return DirectArgvLaunch.error(launch.label() == null ? "构造受限进程失败" : launch.label());
        }
        return new DirectArgvLaunch(launch.builder(), String.join(" ", check.tokens()), null);
    }

    private static String validateDirectArgv(List<String> argv) {
        if (argv == null || argv.isEmpty()) {
            return "argv 不能为空";
        }
        for (String arg : argv) {
            if (arg == null || arg.indexOf('\0') >= 0) {
                return "命令参数包含非法 NUL 字符";
            }
        }
        String first = argv.getFirst();
        if (first.isBlank() || first.indexOf('\n') >= 0 || first.indexOf('\r') >= 0) {
            return "非法可执行文件名";
        }
        String leaf = CommandPolicy.leaf(first);
        while (leaf.endsWith(".") || leaf.endsWith(" ")) {
            leaf = leaf.substring(0, leaf.length() - 1);
        }
        if (leaf.isEmpty() || DIRECT_ARGV_DISALLOWED_BINARIES.contains(leaf)) {
            return "为防止 shell 注入，受限命令执行器禁止直接调用 shell/提权程序: " + leaf;
        }
        return null;
    }

    private static Path resolveDirectWorkdir(PathValidator paths, Path workingDir) {
        try {
            Path target = workingDir == null ? paths.root() : workingDir.toAbsolutePath().normalize();
            Path resolved = paths.resolve(target.toString());
            return Files.isDirectory(resolved) ? resolved : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String directArgvPolicyError(SegmentCheck check) {
        if (check.error() != null) {
            return check.error();
        }
        if (check.hostInstallReason() != null) {
            return "受限 E2E 命令不支持脱离沙箱的宿主机安装操作：" + check.hostInstallReason();
        }
        if (check.confirmReason() != null) {
            return "受限 E2E 命令拒绝高危需确认命令：" + check.confirmReason();
        }
        return null;
    }

    /** 仅供同包受管本地服务引擎复用命令安全校验与沙箱启动器，不依赖独立后台任务管理器。 */
    static RunCommandTool forService(PathValidator paths, BooleanSupplier sandboxEnabled,
        java.util.function.Supplier<SandboxMode> sandboxMode) {
        RunCommandTool tool = new RunCommandTool(paths).withSandboxEnabled(sandboxEnabled).withSandboxMode(sandboxMode);
        tool.managedServiceMode = true;
        return tool;
    }

    /** 为受管本地服务准备并校验命令，完整复用 run_command 的词法解析、策略、路径与工作区安全边界。 */
    Preparation prepareForService(String rawCommand, String workdir, boolean enforceScope) {
        CommandArgs commandArgs;
        try {
            Map<String, Object> raw = new java.util.LinkedHashMap<>();
            if (rawCommand != null) {
                raw.put("command", rawCommand);
            }
            if (workdir != null && !workdir.isBlank()) {
                raw.put("workdir", workdir);
            }
            raw.put("background", true);
            raw.put("timeoutSeconds", 0);
            commandArgs = CommandArgs.parse(raw);
        } catch (IllegalArgumentException e) {
            return Preparation.error("ERROR: " + e.getMessage());
        }
        Preparation prep = prepare(commandArgs, enforceScope);
        if (prep.error() != null) {
            return prep;
        }
        if (prep.prepared().unsandboxed()) {
            return Preparation.error(
                "ERROR: manage_service 仅用于启动本地受管服务，不支持需要脱离 OS 沙箱的宿主机安装命令（" + prep.prepared().unsandboxedReason() + "）");
        }
        return prep;
    }

    private record EffectiveSandbox(SandboxMode mode, ShellAstPolicyEvaluator.SandboxTier tier) {
    }

    private SandboxMode resolveConfiguredSandboxMode() {
        java.util.function.Supplier<SandboxMode> modeSupplier = this.sandboxMode;
        SandboxMode mode = modeSupplier != null ? modeSupplier.get() : null;
        if (mode != null) {
            return mode;
        }
        mode = OsSandbox.currentMode();
        BooleanSupplier supplier = this.sandboxEnabled;
        if (supplier != null) {
            mode = supplier.getAsBoolean() ? (mode.sandboxed() ? mode : SandboxMode.WORKSPACE_WRITE)
                : SandboxMode.DANGER_FULL_ACCESS;
        }
        return mode;
    }

    private EffectiveSandbox resolveEffectiveSandbox(boolean unsandboxedRequested) {
        if (unsandboxedRequested) {
            return new EffectiveSandbox(SandboxMode.DANGER_FULL_ACCESS,
                ShellAstPolicyEvaluator.SandboxTier.UNSANDBOXED);
        }
        SandboxMode mode = resolveConfiguredSandboxMode();
        if (!mode.sandboxed() || !OsSandbox.sandboxAvailable()) {
            return new EffectiveSandbox(mode, ShellAstPolicyEvaluator.SandboxTier.UNSANDBOXED);
        }
        ShellAstPolicyEvaluator.SandboxTier tier = "full".equals(OsSandbox.enforcement())
            ? ShellAstPolicyEvaluator.SandboxTier.FULL_SANDBOX : ShellAstPolicyEvaluator.SandboxTier.PARTIAL_SANDBOX;
        return new EffectiveSandbox(mode, tier);
    }

    private Preparation prepare(CommandArgs args, boolean enforceScope) {
        String raw = args.command();
        if (raw == null) {
            return Preparation.error("ERROR: 缺少参数 command");
        }
        EffectiveSandbox effectiveSandbox = resolveEffectiveSandbox(requestedUnsandboxed(args));
        boolean effectiveEnforceScope = enforceScope && paths.scope() != null;
        PrepCacheKey cacheKey = new PrepCacheKey(args, effectiveEnforceScope, effectiveSandbox,
            PilotNativeLibrary.isAvailable(), reads.revision(), OsSandbox.protectedLocalPorts().hashCode(),
            enforceDedicatedTools, managedServiceMode);
        long now = System.nanoTime();
        CachedPreparation cached = prepareCache.get(cacheKey);
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached.preparation();
        }
        prepareComputeCountForTests.incrementAndGet();
        Preparation computed = computePreparation(args, raw, effectiveEnforceScope, effectiveSandbox);
        if (computed.error() == null || !computed.error().contains("不是现有目录")) {
            if (prepareCache.size() >= MAX_PREPARE_CACHE_ENTRIES) {
                prepareCache.clear();
            }
            prepareCache.put(cacheKey, new CachedPreparation(computed, System.nanoTime() + PREPARE_CACHE_TTL_NANOS));
        }
        return computed;
    }

    private Preparation computePreparation(CommandArgs args, String raw, boolean enforceScope,
        EffectiveSandbox effectiveSandbox) {
        if (enforceDedicatedTools) {
            String dedicatedRedirect = DedicatedToolGuard.check(raw);
            if (dedicatedRedirect != null) {
                return Preparation.error(dedicatedRedirect);
            }
        }
        Path workdir = paths.root();
        String directory = args.workdir();
        if (directory != null) {
            try {
                workdir = paths.resolve(directory);
            } catch (RuntimeException e) {
                return Preparation.error("ERROR: workdir 无效：" + e.getMessage());
            }
            if (!Files.isDirectory(workdir)) {
                return Preparation.error("ERROR: workdir 不是现有目录：" + directory);
            }
        }
        boolean interactive = Boolean.TRUE.equals(args.interactive());
        boolean pty = Boolean.TRUE.equals(args.pty());
        if (!interactive && !pty) {
            String dialect = WINDOWS ? PilotNativeShell.SHELL_POWERSHELL : PilotNativeShell.SHELL_BASH;
            Optional<PilotNativeShell.ShellInspection> inspected = PilotNativeShell.inspect(raw, dialect);
            if (inspected.isPresent()) {
                PilotNativeShell.ShellInspection ast = inspected.get();
                if (!canFallbackLiteralSyntaxError(raw, ast)) {
                    return prepareWithAst(args, raw, workdir, enforceScope, effectiveSandbox, ast);
                }
            }
        }
        return prepareFallbackCommandChain(args, raw, workdir, enforceScope);
    }

    /** 仅当单行无危险构造且仅因未加引号的括号/Windows 反斜杠导致 Bash 语法报错时，才允许回退到全字面量转义的 CommandChain。 */
    private static boolean canFallbackLiteralSyntaxError(String raw, PilotNativeShell.ShellInspection ast) {
        if (!ast.parsed() || !ast.hasSyntaxError() || ast.depthExceeded() || ast.hasControlFlow() || ast.hasBackground()
            || ast.hasCommandSubstitution() || ast.hasProcessSubstitution() || ast.hasEvalOrSource()
            || ast.hasUnsafeAnsiCString() || ast.hasUnsafeDotnetCall() || ast.hasDynamicCommandName()
            || raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) {
            return false;
        }
        String lower = " " + raw.toLowerCase(Locale.ROOT) + " ";
        for (String kw : List.of(" if ", " then ", " fi ", " for ", " while ", " until ", " do ", " done ", " case ",
            " esac ", " function ")) {
            if (lower.contains(kw)) {
                return false;
            }
        }
        return CommandChain.parse(raw).error() == null;
    }

    private record AstPlan(Path workdir, boolean background, long timeoutMs, ShellAstPolicyEvaluator.Evaluation eval,
        boolean readOnly, boolean unsandboxed, String unsandboxedReason) {
    }

    private Preparation prepareWithAst(CommandArgs args, String raw, Path workdir, boolean enforceScope,
        EffectiveSandbox sandbox, PilotNativeShell.ShellInspection ast) {
        ShellAstPolicyEvaluator.Evaluation eval = ShellAstPolicyEvaluator.evaluate(ast,
            new ShellAstPolicyEvaluator.Context(workdir, paths, sandbox.tier(), sandbox.mode(), enforceScope));
        if (eval.error() != null) {
            return Preparation.error("ERROR: " + eval.error());
        }
        String unsandboxedReason = unsandboxedReason(args, eval.hostInstallReason());
        boolean unsandboxed = unsandboxedReason != null;
        if (unsandboxed && paths.scope() != null && !paths.scope().writable()) {
            return Preparation.error("ERROR: 只读任务不允许脱离 OS 沙箱执行");
        }
        boolean readOnly = !unsandboxed && eval.readOnly();
        boolean background = Boolean.TRUE.equals(args.background());
        if (background && commandTasks == null && !managedServiceMode) {
            return Preparation.error("ERROR: 当前运行环境不支持后台命令");
        }
        AstPlan plan = new AstPlan(workdir, background, timeout(args.timeoutSeconds(), background), eval, readOnly,
            unsandboxed, unsandboxedReason);

        if (!ast.hasShellFeatures() && ast.commands().size() == 1 && ast.redirects().isEmpty()) {
            return prepareDirectAstCommand(ast.commands().getFirst(), plan);
        }
        return prepareRealShellCommand(raw, plan, enforceScope);
    }

    private Preparation prepareDirectAstCommand(PilotNativeShell.ExtractedCommand only, AstPlan plan) {
        List<String> tokens = new ArrayList<>(only.argv());
        String executable = CommandPolicy.leaf(tokens.getFirst());
        boolean hasSeparator = tokens.getFirst().indexOf('/') >= 0 || tokens.getFirst().indexOf('\\') >= 0;
        boolean wrapper = "mvnw".equals(executable) || "gradlew".equals(executable);
        if (wrapper || (!hasSeparator && !executable.equals(tokens.getFirst()))) {
            tokens.set(0, executable);
        }
        Map<String, String> env = new LinkedHashMap<>();
        for (PilotNativeShell.EnvAssignment assign : only.envAssignments()) {
            if (assign.name() != null && !assign.name().isBlank()) {
                env.put(assign.name(), assign.value());
            }
        }
        List<String> command = withWrapper(tokens, plan.workdir());
        List<String> hints = new ArrayList<>(plan.eval().allCommandNames());
        hints.addAll(command);
        return new Preparation(new Prepared(command, List.copyOf(tokens), plan.workdir(), plan.background(),
            plan.timeoutMs(), plan.eval().trackChanges(), plan.readOnly(), Map.copyOf(env), false, shellLabel(command),
            plan.unsandboxed(), plan.unsandboxedReason(), plan.eval().confirmReason(), false, null, "",
            List.copyOf(hints), null), null);
    }

    private Preparation prepareRealShellCommand(String raw, AstPlan plan, boolean enforceScope) {
        if (WINDOWS) {
            Path shell = NativeShellResolver.resolveWindowsPowerShell().orElse(null);
            if (shell == null) {
                return Preparation.error("ERROR: Windows 上执行命令需要 PowerShell（powershell.exe 或 pwsh.exe），当前都没找到");
            }
            if (isLegacyWindowsPowerShell(shell)) {
                CommandChain.Parsed legacy = CommandChain.parse(raw);
                if (legacy.error() == null
                    && (legacy.operators().contains("&&") || legacy.operators().contains("||"))) {
                    return prepareFallbackCommandChain(new CommandArgs(raw, null, plan.unsandboxed(),
                        plan.unsandboxedReason(), plan.background(), false, false, plan.timeoutMs() / 1000L), raw,
                        plan.workdir(), enforceScope);
                }
            }
            String fullScript = NativeShellResolver.PWSH_UTF8_PREAMBLE + "\n" + raw;
            String encoded = Base64.getEncoder().encodeToString(fullScript.getBytes(StandardCharsets.UTF_16LE));
            List<String> commandLine;
            String pendingScript = null;
            if (encoded.length() <= WINDOWS_ENCODED_COMMAND_LIMIT) {
                commandLine = List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
            } else {
                commandLine = List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-File",
                    WINDOWS_TEMP_SCRIPT_PLACEHOLDER);
                pendingScript = fullScript;
            }
            return new Preparation(new Prepared(commandLine, List.of(raw), plan.workdir(), plan.background(),
                plan.timeoutMs(), plan.eval().trackChanges(), plan.readOnly(), Map.of(), false, shellLabel(commandLine),
                plan.unsandboxed(), plan.unsandboxedReason(), plan.eval().confirmReason(), false, null, "",
                plan.eval().allCommandNames(), pendingScript), null);
        }
        String posixShell = NativeShellResolver.resolvePosixBash();
        List<String> commandLine = List.of(posixShell, "-c", raw);
        return new Preparation(new Prepared(commandLine, List.of(raw), plan.workdir(), plan.background(),
            plan.timeoutMs(), plan.eval().trackChanges(), plan.readOnly(), Map.of(), false,
            shellLabel(List.of(posixShell)), plan.unsandboxed(), plan.unsandboxedReason(), plan.eval().confirmReason(),
            false, null, "", plan.eval().allCommandNames(), null), null);
    }

    private static boolean isLegacyWindowsPowerShell(Path shell) {
        return shell != null && "powershell.exe".equalsIgnoreCase(shell.getFileName().toString());
    }

    private record LeadingCdResult(Path workdir, String error) {
    }

    private record FallbackCheckSummary(List<SegmentCheck> checks, List<Path> segmentWorkdirs, boolean readOnly,
        boolean trackChanges, String hostInstallReason, String confirmReason, boolean redirected, String error) {
    }

    private Preparation prepareFallbackCommandChain(CommandArgs args, String raw, Path initialWorkdir,
        boolean enforceScope) {
        CommandChain.Parsed parsed = CommandChain.parse(raw);
        if (parsed.error() != null) {
            return Preparation.error("ERROR: " + parsed.error());
        }
        List<CommandChain.Segment> segments = new ArrayList<>(parsed.segments());
        List<String> operators = new ArrayList<>(parsed.operators());
        LeadingCdResult cd = stripLeadingCd(segments, operators, initialWorkdir);
        if (cd.error() != null) {
            return Preparation.error(cd.error());
        }
        Path workdir = cd.workdir();
        FallbackCheckSummary summary = checkFallbackSegments(segments, operators, workdir, enforceScope);
        if (summary.error() != null) {
            return Preparation.error(summary.error());
        }
        String unsandboxedReason = unsandboxedReason(args, summary.hostInstallReason());
        boolean unsandboxed = unsandboxedReason != null;
        if (unsandboxed && paths.scope() != null && !paths.scope().writable()) {
            return Preparation.error("ERROR: 只读任务不允许脱离 OS 沙箱执行");
        }
        boolean background = Boolean.TRUE.equals(args.background());
        if (background && commandTasks == null && !managedServiceMode) {
            return Preparation.error("ERROR: 当前运行环境不支持后台命令");
        }
        String stdinText =
            segments.stream().map(CommandChain.Segment::stdinText).filter(Objects::nonNull).findFirst().orElse(null);
        String modeErr =
            validateInteractiveAndPty(args, background, segments.size() > 1, summary.redirected(), stdinText);
        if (modeErr != null) {
            return Preparation.error(modeErr);
        }
        return buildFallbackPrepared(args, segments, operators, summary, workdir, unsandboxedReason);
    }

    private LeadingCdResult stripLeadingCd(List<CommandChain.Segment> segments, List<String> operators, Path workdir) {
        Path current = workdir;
        while (!segments.isEmpty() && segments.getFirst().tokens().getFirst().equals("cd")) {
            List<String> cd = segments.getFirst().tokens();
            int targetIdx = ShellAstPolicyEvaluator.extractCdTargetIndex(cd);
            if (segments.size() == 1 || targetIdx < 0
                || !(operators.getFirst().equals("&&") || operators.getFirst().equals(";"))) {
                return new LeadingCdResult(current,
                    "ERROR: cd 只能写成命令开头的 \"cd 目录 && 命令\"；" + "目录不会保留到下一次调用，请改用 workdir 参数");
            }
            String cdTarget = cd.get(targetIdx);
            try {
                current = paths.resolve(current.resolve(cdTarget).toString());
            } catch (RuntimeException e) {
                return new LeadingCdResult(current, "ERROR: cd 目标无效：" + e.getMessage());
            }
            if (!Files.isDirectory(current)) {
                return new LeadingCdResult(current, "ERROR: cd 目标不是现有目录：" + cdTarget);
            }
            segments.removeFirst();
            operators.removeFirst();
        }
        return new LeadingCdResult(current, null);
    }

    private FallbackCheckSummary checkFallbackSegments(List<CommandChain.Segment> segments, List<String> operators,
        Path workdir, boolean enforceScope) {
        List<SegmentCheck> checks = new ArrayList<>(segments.size());
        List<List<String>> effectiveSegments = new ArrayList<>(segments.size());
        List<Path> segmentWorkdirs = new ArrayList<>(segments.size());
        boolean readOnly = true;
        boolean trackChanges = false;
        String hostInstallReason = null;
        String firstConfirm = null;
        Path activeWorkdir = workdir;
        for (int idx = 0; idx < segments.size(); idx++) {
            CommandChain.Segment segment = segments.get(idx);
            SegmentCheck check;
            if (isStandaloneCdSegment(segment)) {
                check = checkInlineCdSegment(segment, idx, segments.size(), operators, activeWorkdir);
            } else {
                String xargsErr = checkFallbackXargs(segment, activeWorkdir, effectiveSegments);
                check = xargsErr != null ? SegmentCheck.error(xargsErr)
                    : checkSegment(segment, activeWorkdir, enforceScope);
            }
            if (check.error() != null) {
                return new FallbackCheckSummary(List.of(), List.of(), false, false, null, null, false,
                    "ERROR: " + check.error());
            }
            if (check.cdTarget() != null) {
                activeWorkdir = check.cdTarget();
            }
            checks.add(check);
            effectiveSegments.add(check.effectiveTokens());
            segmentWorkdirs.add(activeWorkdir);
            readOnly &= check.readOnly();
            trackChanges |= check.trackChanges();
            hostInstallReason = hostInstallReason != null ? hostInstallReason : check.hostInstallReason();
            firstConfirm = firstConfirm != null ? firstConfirm : check.confirmReason();
        }
        String confirmReason =
            firstConfirm != null ? firstConfirm : CommandRiskGuard.confirmChainReason(effectiveSegments);
        readOnly &= confirmReason == null;
        boolean redirected = checks.stream()
            .anyMatch(c -> c.redirect() != null || c.inputRedirect() != null || c.stderrRedirect() != null)
            || segments.stream()
                .anyMatch(s -> isNullDeviceRedirect(s.redirectTo()) || isNullDeviceRedirect(s.redirectFrom()));
        return new FallbackCheckSummary(checks, segmentWorkdirs, readOnly, trackChanges, hostInstallReason,
            confirmReason, redirected, null);
    }

    private String validateInteractiveAndPty(CommandArgs args, boolean background, boolean chained, boolean redirected,
        String stdinText) {
        boolean interactive = Boolean.TRUE.equals(args.interactive());
        boolean pty = Boolean.TRUE.equals(args.pty());
        if (interactive) {
            if (commandTasks == null) {
                return "ERROR: 当前运行环境不支持交互式命令";
            }
            if (!background) {
                return "ERROR: interactive 只能配 background=true；前台调用等不到输入";
            }
            if (chained || redirected) {
                return "ERROR: interactive 只支持单条命令，不能串联、管道或重定向";
            }
            if (stdinText != null) {
                return "ERROR: heredoc 与 interactive=true 不能混用";
            }
        }
        if (pty) {
            if (commandTasks == null) {
                return "ERROR: 当前运行环境不支持 PTY 伪终端命令";
            }
            if (!background || !interactive) {
                return "ERROR: pty=true 需要同时设置 background=true 与 interactive=true";
            }
            if (chained || redirected) {
                return "ERROR: pty=true 只支持单条命令，不能串联、管道或重定向";
            }
        }
        return null;
    }

    private Preparation buildFallbackPrepared(CommandArgs args, List<CommandChain.Segment> segments,
        List<String> operators, FallbackCheckSummary summary, Path workdir, String unsandboxedReason) {
        boolean unsandboxed = unsandboxedReason != null;
        boolean readOnly = !unsandboxed && summary.readOnly();
        String stdinText = segments.size() == 1 ? segments.getFirst().stdinText() : null;
        boolean background = Boolean.TRUE.equals(args.background());
        long timeoutMs = timeout(args.timeoutSeconds(), background);
        if (segments.size() == 1 && !summary.redirected()) {
            SegmentCheck only = summary.checks().getFirst();
            List<String> command = withWrapper(only.tokens(), workdir);
            String ptyNote = "";
            if (Boolean.TRUE.equals(args.pty())) {
                CommandPty.Wrapped wrapped = CommandPty.wrap(command);
                command = wrapped.command();
                ptyNote = wrapped.note();
            }
            return new Preparation(new Prepared(command, only.tokens(), workdir, background, timeoutMs,
                summary.trackChanges(), readOnly, only.env(), Boolean.TRUE.equals(args.interactive()),
                shellLabel(command), unsandboxed, unsandboxedReason, summary.confirmReason(),
                segments.getFirst().discardStderr(), stdinText, ptyNote, command, null), null);
        }
        List<List<String>> checked = summary.checks().stream().map(SegmentCheck::tokens).toList();
        String display = String.join(" ", segmentsDisplay(checked, operators));
        if (WINDOWS) {
            List<List<String>> resolved = withWrapperSegments(checked, summary.segmentWorkdirs());
            Path shell = NativeShellResolver.resolveWindowsPowerShell().orElse(null);
            if (shell == null) {
                return Preparation.error("ERROR: Windows 上执行命令需要 PowerShell（powershell.exe 或 pwsh.exe），当前都没找到");
            }
            String scriptText = chainScript(resolved, summary.checks(), operators, segments);
            List<String> commandLine =
                List.of(shell.toString(), "-NoProfile", "-NonInteractive", "-Command", scriptText);
            return new Preparation(new Prepared(commandLine, List.of(display), workdir, background, timeoutMs,
                summary.trackChanges(), readOnly, Map.of(), false, shellLabel(commandLine), unsandboxed,
                unsandboxedReason, summary.confirmReason(), false, stdinText, "", commandLine, null), null);
        }
        String scriptText =
            script(withWrapperSegments(checked, summary.segmentWorkdirs()), summary.checks(), operators, segments);
        String posixShell = NativeShellResolver.resolvePosixBash();
        List<String> commandLine = List.of(posixShell, "-c", scriptText);
        return new Preparation(new Prepared(commandLine, List.of(display), workdir, background, timeoutMs,
            summary.trackChanges(), readOnly, Map.of(), false, shellLabel(List.of(posixShell)), unsandboxed,
            unsandboxedReason, summary.confirmReason(), false, stdinText, "", commandLine, null), null);
    }

    private List<List<String>> withWrapperSegments(List<List<String>> checked, List<Path> segmentWorkdirs) {
        List<List<String>> wrapped = new ArrayList<>(checked.size());
        for (int i = 0; i < checked.size(); i++) {
            wrapped.add(withWrapper(checked.get(i), segmentWorkdirs.get(i)));
        }
        return wrapped;
    }

    /**
     * 把多段命令拼成脚本。Windows 上用 PowerShell：每段加 {@code &} 调用操作符并做 PowerShell 单引号转义；
     * 其他平台用 POSIX 单引号。
     */
    private static String script(List<List<String>> resolved, List<SegmentCheck> checks, List<String> operators,
        List<CommandChain.Segment> segments) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < resolved.size(); i++) {
            if (i > 0) {
                out.append(' ').append(operators.get(i - 1)).append(' ');
            }
            out.append(segmentScript(resolved.get(i), checks.get(i), segments.get(i)));
        }
        return out.toString();
    }

    /**
     * PowerShell 5.1 不认 {@code &&}/{@code ||}，而 7 不能从包裹命令的脚本块可靠地返回原生退出码。
     * 两个版本统一按左结合改写成判断上一条执行结果的 if 分支。
     * 跳过不执行的段不会改写 {@code $pilotCode}，所以连续多个连接符仍然是左结合语义（{@code a && b || c}
     * 在 a 失败时会执行 c）。脚本结尾用 {@code exit $pilotCode} 把最后一段的退出码交回去。
     */
    private static String chainScript(List<List<String>> resolved, List<SegmentCheck> checks, List<String> operators,
        List<CommandChain.Segment> segments) {
        List<String> units = new ArrayList<>();
        List<String> gates = new ArrayList<>();
        StringBuilder unit = new StringBuilder(segmentScript(resolved.get(0), checks.get(0), segments.get(0)));
        for (int i = 1; i < resolved.size(); i++) {
            String operator = operators.get(i - 1);
            String text = segmentScript(resolved.get(i), checks.get(i), segments.get(i));
            if (operator.equals("|")) {
                unit.append(" | ").append(text);
                continue;
            }
            units.add(unit.toString());
            gates.add(operator);
            unit = new StringBuilder(text);
        }
        units.add(unit.toString());
        return chainScript(units, gates);
    }

    /** 把已经转义好的段脚本拼成 PowerShell 5.1/7 通用 UTF-8 链式脚本；{@code gates.get(k-1)} 是第 k 段前的连接符。 */
    static String chainScript(List<String> units, List<String> gates) {
        StringBuilder out = new StringBuilder(NativeShellResolver.PWSH_UTF8_PREAMBLE).append("$pilotCode = 0; ");
        for (int i = 0; i < units.size(); i++) {
            String gate = i == 0 ? null : gates.get(i - 1);
            boolean gated = "&&".equals(gate) || "||".equals(gate);
            if (gated) {
                out.append("if ($pilotCode ").append(gate.equals("&&") ? "-eq" : "-ne").append(" 0) { ");
            }
            // 捕获放在管道单元外层：块内的 $? 会恒为 True，而管道里各段并发执行，内层赋值不可靠。
            out.append("& { $global:LASTEXITCODE = $null; ").append(units.get(i)).append(EXIT_CODE_CAPTURE)
                .append(" }");
            if (gated) {
                out.append(" }");
            }
            out.append("; ");
        }
        return out.append("exit $pilotCode").toString();
    }

    /** 单段命令的脚本文本：Windows 用 PowerShell 引号与脚本块，其他平台用 POSIX 引号。 */
    /** PowerShell/POSIX 的独立环境变量赋值段，不能当可执行文件解析。 */
    private static boolean isEnvironmentAssignment(List<String> tokens) {
        if (tokens == null || tokens.size() != 1) {
            return false;
        }
        String token = tokens.getFirst();
        int equals = token.indexOf('=');
        if (equals <= 0) {
            return false;
        }
        String name = token.substring(0, equals);
        return name.matches("\\$env:[A-Za-z_][A-Za-z0-9_]*") || name.matches("[A-Za-z_][A-Za-z0-9_]*");
    }

    private static String environmentAssignmentScript(String token, SegmentCheck check) {
        int equals = token.indexOf('=');
        String name = token.substring(0, equals);
        String value = token.substring(equals + 1);
        StringBuilder out = new StringBuilder();
        if (WINDOWS) {
            String psName = name.startsWith("$env:") ? name : "$env:" + name;
            out.append(psName).append('=').append(psQuote(value)).append("; ");
            check.env().forEach(
                (key, envValue) -> out.append("$env:").append(key).append('=').append(psQuote(envValue)).append("; "));
        } else {
            out.append(name).append('=').append(CommandChain.quote(value)).append(' ');
            check.env().forEach(
                (key, envValue) -> out.append(key).append('=').append(CommandChain.quote(envValue)).append(' '));
        }
        return out.toString().stripTrailing();
    }

    private static String segmentScript(List<String> tokens, SegmentCheck check, CommandChain.Segment segment) {
        if (check.cdTarget() != null) {
            return WINDOWS ? "Set-Location -LiteralPath " + psQuote(check.cdTarget().toString())
                : "cd " + CommandChain.quote(check.cdTarget().toString());
        }
        if (isEnvironmentAssignment(tokens)) {
            return environmentAssignmentScript(tokens.get(0), check);
        }
        StringBuilder out = new StringBuilder();
        boolean inlineHeredoc = segment.stdinText() != null;
        if (WINDOWS) {
            // 脚本块把环境变量限制在这一段，避免前缀泄漏到后面的命令。
            out.append("& { ");
            check.env().forEach(
                (name, value) -> out.append("$env:").append(name).append('=').append(psQuote(value)).append("; "));
            if (inlineHeredoc) {
                String encodedBody =
                    Base64.getEncoder().encodeToString(segment.stdinText().getBytes(StandardCharsets.UTF_8));
                out.append("[System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String('")
                    .append(encodedBody).append("')) | ");
            } else if (check.inputRedirect() != null) {
                out.append("Get-Content -Raw -LiteralPath ").append(psQuote(check.inputRedirect().toString()))
                    .append(" | ");
            } else if (isNullDeviceRedirect(segment.redirectFrom())) {
                out.append("$null | ");
            }
            out.append("& ").append(psQuote(tokens.get(0)));
        } else {
            if (inlineHeredoc) {
                out.append("{ printf '%s' ").append(CommandChain.quote(segment.stdinText())).append(" | ");
            }
            check.env()
                .forEach((name, value) -> out.append(name).append('=').append(CommandChain.quote(value)).append(' '));
            out.append(CommandChain.quote(tokens.get(0)));
        }
        for (int j = 1; j < tokens.size(); j++) {
            out.append(' ').append(WINDOWS ? psQuote(tokens.get(j)) : CommandChain.quote(tokens.get(j)));
        }
        if (!WINDOWS && !inlineHeredoc) {
            if (check.inputRedirect() != null) {
                out.append(" < ").append(CommandChain.quote(check.inputRedirect().toString()));
            } else if (isNullDeviceRedirect(segment.redirectFrom())) {
                out.append(" < /dev/null");
            }
        }
        if (check.redirect() != null) {
            out.append(check.append() ? " >> " : " > ");
            out.append(
                WINDOWS ? psQuote(check.redirect().toString()) : CommandChain.quote(check.redirect().toString()));
        } else if (isNullDeviceRedirect(segment.redirectTo())) {
            out.append(WINDOWS ? " > $null" : " > /dev/null");
        }
        if (segment.mergeStderr()) {
            out.append(" 2>&1");
        } else if (segment.discardStderr()) {
            out.append(WINDOWS ? " 2>$null" : " 2>/dev/null");
        } else if (check.stderrRedirect() != null) {
            out.append(check.stderrAppend() ? " 2>> " : " 2> ");
            out.append(WINDOWS ? psQuote(check.stderrRedirect().toString())
                : CommandChain.quote(check.stderrRedirect().toString()));
        }
        if (WINDOWS) {
            out.append(" }");
        } else if (inlineHeredoc) {
            out.append("; }");
        }
        return out.toString();
    }

    /** PowerShell 单引号字面量；内部的单引号写成两个。 */
    private static String psQuote(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /** 跨平台丢弃输出目标（/dev/null、NUL、$null）不写入工作区外文件，安全放行。 */
    static boolean isNullDeviceRedirect(String target) {
        if (target == null) {
            return false;
        }
        String normalized = target.strip();
        return "/dev/null".equals(normalized) || "nul".equalsIgnoreCase(normalized)
            || "$null".equalsIgnoreCase(normalized);
    }

    private static List<String> segmentsDisplay(List<List<String>> segments, List<String> operators) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) {
                parts.add(operators.get(i - 1));
            }
            parts.add(String.join(" ", segments.get(i)));
        }
        return parts;
    }

    private record SegmentCheck(List<String> tokens, List<String> effectiveTokens, Map<String, String> env,
        boolean readOnly, boolean trackChanges, Path redirect, boolean append, Path inputRedirect, Path stderrRedirect,
        boolean stderrAppend, Path cdTarget, String hostInstallReason, String confirmReason, String error) {
        static SegmentCheck error(String message) {
            return new SegmentCheck(List.of(), List.of(), Map.of(), false, false, null, false, null, null, false, null,
                null, null, message);
        }
    }

    private static boolean isStandaloneCdSegment(CommandChain.Segment segment) {
        return !segment.tokens().isEmpty() && "cd".equals(segment.tokens().getFirst());
    }

    /** 校验链式命令中的非首段 {@code cd <dir>}：目标必须严格落在工作区内且不与管道混用。 */
    private SegmentCheck checkInlineCdSegment(CommandChain.Segment segment, int index, int totalSegments,
        List<String> operators, Path activeWorkdir) {
        List<String> tokens = segment.tokens();
        int targetIdx = ShellAstPolicyEvaluator.extractCdTargetIndex(tokens);
        if (targetIdx < 0 || segment.redirectTo() != null || segment.redirectFrom() != null
            || segment.stderrRedirectTo() != null) {
            return SegmentCheck.error("cd 必须写成 \"cd 目录\"，不能带重定向或多余参数");
        }
        if ((index > 0 && "|".equals(operators.get(index - 1)))
            || (index < operators.size() && "|".equals(operators.get(index)))) {
            return SegmentCheck.error("cd 不能与管道 | 混用，请改用 && 或 ; 连接");
        }
        if (index == totalSegments - 1) {
            return SegmentCheck.error("cd 不能放在命令末尾；目录不会保留到下一次调用");
        }
        String rawTarget = tokens.get(targetIdx);
        if (rawTarget.isBlank() || "-".equals(rawTarget) || rawTarget.startsWith("~")) {
            return SegmentCheck.error("cd 目标必须在工作区内：" + rawTarget);
        }
        Path resolved;
        try {
            resolved = paths.resolve(activeWorkdir.resolve(rawTarget).toString());
        } catch (RuntimeException e) {
            return SegmentCheck.error("cd 目标无效：" + e.getMessage());
        }
        if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
            return SegmentCheck.error("cd 目标不是目录：" + rawTarget);
        }
        return new SegmentCheck(tokens, tokens, Map.of(), true, false, null, false, null, null, false, resolved, null,
            null, null);
    }

    private String checkFallbackXargs(CommandChain.Segment segment, Path workdir, List<List<String>> priorSegments) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
        if (prefix.error() != null || prefix.tokens().isEmpty()) {
            return null;
        }
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(prefix.tokens());
        if (unwrapped.error() != null) {
            return unwrapped.error();
        }
        CommandPolicy.ChdirResolution chdir =
            CommandPolicy.resolveEnvChdirs(unwrapped.chdirs(), workdir, paths, Map.of());
        if (chdir.error() != null) {
            return chdir.error();
        }
        return CommandPolicy.checkXargs(unwrapped, chdir.workdir(), paths, priorSegments);
    }

    /** 单个命令段的全部静态校验；通过后返回规范化的参数与「只读 / 是否需要追踪变更」。 */
    private SegmentCheck checkSegment(CommandChain.Segment segment, Path workdir, boolean enforceScope) {
        CommandPolicy.Prefix prefix = CommandPolicy.prefix(segment.tokens());
        if (prefix.error() != null) {
            return SegmentCheck.error(prefix.error());
        }
        List<String> tokens = prefix.tokens();
        if (tokens.size() > MAX_TOKENS) {
            return SegmentCheck.error("参数过多（上限 " + MAX_TOKENS + " 个）");
        }
        String executable = CommandPolicy.leaf(tokens.get(0));
        if (executable.indexOf('(') >= 0 || executable.indexOf(')') >= 0) {
            return SegmentCheck.error("不支持括号，它会被当成子 shell");
        }
        boolean hasSeparator = tokens.get(0).indexOf('/') >= 0 || tokens.get(0).indexOf('\\') >= 0;
        boolean wrapper = executable.equals("mvnw") || executable.equals("gradlew");
        if (wrapper || !hasSeparator && !executable.equals(tokens.get(0))) {
            tokens = new ArrayList<>(tokens);
            tokens.set(0, executable);
        }
        CommandPolicy.Unwrapped unwrapped = CommandPolicy.unwrapWrappers(tokens);
        if (unwrapped.error() != null) {
            return SegmentCheck.error(unwrapped.error());
        }
        CommandPolicy.ChdirResolution chdir =
            CommandPolicy.resolveEnvChdirs(unwrapped.chdirs(), workdir, paths, Map.of());
        if (chdir.error() != null) {
            return SegmentCheck.error(chdir.error());
        }
        Path effectiveWorkdir = chdir.workdir();
        List<String> effectiveTokens = unwrapped.tokens().isEmpty() ? tokens : unwrapped.tokens();
        String effectiveExecutable = CommandPolicy.leaf(effectiveTokens.getFirst());
        if (Set.of("eval", "source", ".").contains(effectiveExecutable)) {
            return SegmentCheck.error("禁止通过 " + effectiveExecutable + " 动态求值或加载脚本");
        }
        String stdinText = segment.stdinText();

        String blocked = CommandPolicy.blocked(effectiveTokens, effectiveWorkdir, paths, stdinText);
        if (blocked != null) {
            return SegmentCheck.error(blocked);
        }
        String selfProtection = SelfProtection.check(effectiveTokens, stdinText);
        if (selfProtection != null) {
            return SegmentCheck.error(selfProtection);
        }
        String hostInstallReason = CommandPolicy.hostInstallEscalationReason(effectiveTokens);
        String confirmReason = CommandPolicy.confirmReason(effectiveTokens, stdinText);
        if (confirmReason == null && segment.redirectTo() != null
            && SensitiveFileGuard.isSensitivePath(segment.redirectTo())) {
            confirmReason = "高危命令需二次确认：重定向输出目标属于疑似敏感凭据或密钥文件（" + segment.redirectTo() + "）";
        }
        if (confirmReason == null && segment.redirectFrom() != null
            && SensitiveFileGuard.isSensitivePath(segment.redirectFrom())) {
            confirmReason = "高危命令需二次确认：输入重定向源文件属于疑似敏感凭据或密钥文件（" + segment.redirectFrom() + "）";
        }
        if (confirmReason == null && segment.stderrRedirectTo() != null
            && SensitiveFileGuard.isSensitivePath(segment.stderrRedirectTo())) {
            confirmReason = "高危命令需二次确认：标准错误重定向目标属于疑似敏感凭据或密钥文件（" + segment.stderrRedirectTo() + "）";
        }
        if (confirmReason == null) {
            String forbidden = CommandPolicy.forbidden(effectiveTokens);
            if (forbidden != null) {
                return SegmentCheck.error(forbidden);
            }
        }

        AgentScope scope = enforceScope ? paths.scope() : null;
        if (scope != null && !scope.writable()
            && ((segment.redirectTo() != null && !isNullDeviceRedirect(segment.redirectTo()))
                || segment.stderrRedirectTo() != null)) {
            return SegmentCheck.error("只读任务不允许输出重定向写文件");
        }
        if (scope != null && (!scope.allowsCommandArgs(tokens) || !scope.allowsCommandArgs(effectiveTokens))) {
            return SegmentCheck.error(scope.commandHint(String.join(" ", tokens)));
        }
        String selectorProblem = packageDirectoryProblem(effectiveTokens, effectiveWorkdir);
        if (selectorProblem != null) {
            return SegmentCheck.error(selectorProblem);
        }
        String argumentProblem = CommandPolicy.arguments(effectiveTokens, effectiveWorkdir, paths);
        if (argumentProblem != null) {
            return SegmentCheck.error(argumentProblem);
        }

        boolean trackChanges = !(tokens.size() == 2 && CommandPolicy.INSPECTION_FLAGS.contains(tokens.get(1))
            && CommandPolicy.isSafeInspectionFlagCall(tokens.getFirst(), executable, tokens.get(1)));
        if (CommandPolicy.INSPECTION.contains(executable) || "curl".equals(executable)) {
            trackChanges = false;
        }
        if ("git".equals(effectiveExecutable)) {
            int subIndex = CommandRiskGuard.gitSubcommandIndex(effectiveTokens);
            String sub = subIndex > 0 ? effectiveTokens.get(subIndex).toLowerCase(Locale.ROOT) : "";
            if (CommandPolicy.GIT_READONLY.contains(sub)) {
                trackChanges = false;
            } else {
                if (scope != null && !scope.writable()) {
                    return SegmentCheck.error("只读任务不允许 git " + sub + "，改动请通过沙箱写工具提交");
                }
                if (CommandPolicy.GIT_WRITE.contains(sub)) {
                    String problem = checkGitWrite(effectiveTokens, sub, subIndex, effectiveWorkdir, paths);
                    if (problem != null) {
                        return SegmentCheck.error(problem);
                    }
                }
            }
        }
        if (scope != null && !scope.writable() && (CommandPolicy.FILE_MUTATORS.contains(effectiveExecutable)
            || Set.of("rm", "rmdir", "del", "erase", "unlink").contains(effectiveExecutable))) {
            return SegmentCheck.error("只读任务不允许 " + effectiveExecutable + "，改动请通过沙箱写工具提交");
        }
        Path redirect = null;
        if (segment.redirectTo() != null && !isNullDeviceRedirect(segment.redirectTo())) {
            try {
                redirect = paths.resolveWritable(workdir.resolve(segment.redirectTo()).toString());
            } catch (RuntimeException e) {
                return SegmentCheck.error("输出重定向必须写在工作区内：" + segment.redirectTo());
            }
            if (Files.isDirectory(redirect)) {
                return SegmentCheck.error("输出重定向目标不能是目录：" + segment.redirectTo());
            }
            trackChanges = true;
        }
        Path inputRedirect = null;
        if (segment.redirectFrom() != null && !isNullDeviceRedirect(segment.redirectFrom())) {
            String rawInput = segment.redirectFrom();
            if (CurlCommandPolicy.isSafeTempFile(rawInput)) {
                inputRedirect = Path.of(rawInput.strip()).toAbsolutePath().normalize();
            } else {
                try {
                    inputRedirect = paths.resolve(workdir.resolve(rawInput).toString());
                } catch (RuntimeException e) {
                    return SegmentCheck.error("输入重定向源文件必须在工作区或临时目录内：" + rawInput);
                }
            }
            if (Files.isDirectory(inputRedirect)) {
                return SegmentCheck.error("输入重定向源文件不能是目录：" + rawInput);
            }
        }
        Path stderrRedirect = null;
        if (segment.stderrRedirectTo() != null) {
            String rawErr = segment.stderrRedirectTo();
            if (CurlCommandPolicy.isSafeTempFile(rawErr)) {
                stderrRedirect = Path.of(rawErr.strip()).toAbsolutePath().normalize();
            } else {
                try {
                    stderrRedirect = paths.resolveWritable(workdir.resolve(rawErr).toString());
                } catch (RuntimeException e) {
                    return SegmentCheck.error("标准错误重定向目标必须在工作区或临时目录内：" + rawErr);
                }
                trackChanges = true;
            }
            if (Files.isDirectory(stderrRedirect)) {
                return SegmentCheck.error("标准错误重定向目标不能是目录：" + rawErr);
            }
        }
        boolean segmentReadOnly = redirect == null && stderrRedirect == null && confirmReason == null
            && CommandPolicy.readOnly(tokens) && CommandPolicy.readOnly(effectiveTokens);
        if (segmentReadOnly) {
            trackChanges = false;
        }
        return new SegmentCheck(tokens, effectiveTokens, prefix.env(), segmentReadOnly, trackChanges, redirect,
            segment.append(), inputRedirect, stderrRedirect, segment.stderrAppend(), null, hostInstallReason,
            confirmReason, null);
    }

    /** Package-manager directory selectors must stay inside the same workspace boundary as workdir. */
    private String packageDirectoryProblem(List<String> tokens, Path workdir) {
        return checkPackageDirectory(tokens, workdir, paths);
    }

    static String checkPackageDirectory(List<String> tokens, Path workdir, PathValidator paths) {
        if (!Set.of("npm", "pnpm", "yarn", "bun").contains(tokens.getFirst().toLowerCase(Locale.ROOT))) {
            return null;
        }
        for (int index = 1; index < tokens.size(); index++) {
            String token = tokens.get(index);
            String selector = null;
            String value = null;
            if (Set.of("--prefix", "--dir", "--cwd", "-C").contains(token)) {
                selector = token;
                if (++index >= tokens.size()) {
                    return selector + " 缺少目录";
                }
                value = tokens.get(index);
            } else {
                for (String flag : List.of("--prefix=", "--dir=", "--cwd=")) {
                    if (token.startsWith(flag)) {
                        selector = flag.substring(0, flag.length() - 1);
                        value = token.substring(flag.length());
                        break;
                    }
                }
            }
            if (selector == null) {
                continue;
            }
            if (value.isBlank() || value.startsWith("-")) {
                return selector + " 缺少目录";
            }
            try {
                Path selected = paths.resolve(workdir.resolve(value).toString());
                if (!Files.isDirectory(selected)) {
                    return selector + " 不是现有工作区目录：" + value;
                }
            } catch (RuntimeException e) {
                return selector + " 必须指向工作区内的目录：" + value;
            }
        }
        return null;
    }

    /** 提交必须自带消息或使用 --no-edit/--reuse-message（否则会拉起编辑器卡到超时），且路径规范化后必须落在工作区内。 */
    static String checkGitWrite(List<String> tokens, String sub, int subIndex, Path workdir, PathValidator paths) {
        List<String> subArgs = tokens.subList(subIndex + 1, tokens.size());
        boolean hasMessage = subArgs.stream().anyMatch(RunCommandTool::isGitCommitNonInteractiveMessageFlag);
        if ("commit".equals(sub) && !hasMessage) {
            return "git commit 必须带 -m \"提交说明\"（或 --no-edit），否则会打开编辑器并卡住";
        }
        boolean skipNext = false;
        for (String token : subArgs) {
            if (skipNext) {
                skipNext = false;
                continue;
            }
            if (isGitValuedCommitFlag(token)) {
                skipNext = true;
                continue;
            }
            if (token.startsWith("-")) {
                continue;
            }
            boolean absolute = token.startsWith("/") || token.startsWith("\\") || token.matches("^[A-Za-z]:.*");
            if (absolute || token.contains("..")) {
                if (workdir == null || paths == null) {
                    return "git " + sub + " 只允许工作区内的相对路径: " + token;
                }
                try {
                    paths.resolveWritable(workdir.resolve(token).toString());
                } catch (RuntimeException e) {
                    return "git " + sub + " 只允许工作区内的相对路径: " + token;
                }
            }
        }
        return null;
    }

    private static boolean isGitCommitNonInteractiveMessageFlag(String token) {
        return token.equals("-m") || token.equals("--message") || token.startsWith("--message=") || token.equals("-F")
            || token.equals("--file") || token.startsWith("--file=") || token.equals("--no-edit") || token.equals("-C")
            || token.equals("--reuse-message") || token.startsWith("--reuse-message=")
            || (token.startsWith("-") && !token.startsWith("--") && token.length() > 1 && token.indexOf('m', 1) > 0);
    }

    private static boolean isGitValuedCommitFlag(String token) {
        return token.equals("-m") || token.equals("--message") || token.equals("-F") || token.equals("--file")
            || token.equals("-C") || token.equals("--reuse-message") || token.equals("--author")
            || token.equals("--date") || (token.startsWith("-") && !token.startsWith("--") && token.endsWith("m"));
    }

    @Override
    public String checkSummary(ToolCall call, String result) {
        if (result == null) {
            return null;
        }
        if (commandTasks != null) {
            return CommandToolSupport.checkSummary(commandTasks, sessionId, result, paths.root());
        }
        String invocation =
            call == null || call.args() == null ? "" : String.valueOf(call.args().getOrDefault("command", ""));
        String command = CommandToolSupport.summarizeCommand(invocation);
        Path directory = paths.root();
        if (call != null && call.args() != null && call.args().get("workdir") instanceof String dir && !dir.isBlank()) {
            try {
                directory = paths.resolve(dir);
                command = VerificationCheck.scopedCommand(paths.root(), directory, command);
            } catch (RuntimeException invalidDirectory) {
                return null;
            }
        }
        if (ToolResults.isChangeTrackingIncomplete(result)) {
            return command + " → CHANGE_TRACKING_INCOMPLETE";
        }
        Matcher matcher = EXIT_CODE.matcher(result);
        if (matcher.find()) {
            if ("0".equals(matcher.group(1))
                && VerificationCheck.classifyCommand(command, directory) == VerificationCheck.Kind.TEST) {
                return VerifyCoordinator.testCheck(command, 0, result, null, directory, invocation);
            }
            return command + " → exit " + matcher.group(1);
        }
        // 超时、启动失败没有退出码，但同样是「验证没通过」，要留在记录里
        if (ToolResults.isError(result)) {
            return command + " → " + Texts.oneLine(result, 80);
        }
        return null;
    }

    private ManagedRun runManaged(Prepared prepared, CommandChangeTracker.Handle tracking) {
        CommandLaunch launch = launch(prepared.command(), prepared.workdir(), prepared.env(), prepared.unsandboxed(),
            prepared.discardStderr(), prepared.toolHintTokens(), prepared.pendingPowerShellScript());
        if (launch.builder() == null) {
            return new ManagedRun("ERROR: " + launch.label(), true);
        }
        String displayCommand = String.join(" ", prepared.displayTokens());
        CommandTaskManager.Task task;
        try {
            task = commandTasks.start(sessionId, displayCommand, launch.builder(), prepared.background(),
                prepared.timeoutMs(), tracking.active() ? tracking : null, prepared.interactive(),
                prepared.stdinText());
        } catch (RuntimeException e) {
            launch.cleanup();
            return new ManagedRun(
                launchFailure(prepared.command(), prepared.displayTokens(), String.valueOf(e.getMessage())), true);
        }
        launch.cleanupOnExit(task.pid());
        boolean longCommand = ForegroundPace.expectsLong(displayCommand);
        boolean devServer = isDevServerCommand(displayCommand);
        if (prepared.background() && CommandToolSupport.running(task)) {
            ManagedRun bgResult = tryReturnBackgroundTask(task, prepared, displayCommand, longCommand, devServer);
            if (bgResult != null) {
                return bgResult;
            }
            task = commandTasks.get(sessionId, task.taskId());
        }
        ManagedRun handoff = awaitManagedForeground(task, displayCommand, longCommand);
        if (handoff != null) {
            return handoff;
        }
        return renderCompletedManagedRun(task.taskId(), prepared, launch);
    }

    private ManagedRun tryReturnBackgroundTask(CommandTaskManager.Task task, Prepared prepared, String displayCommand,
        boolean longCommand, boolean devServer) {
        long graceMs = !prepared.interactive() && longCommand ? backgroundTestGraceMs
            : (!prepared.interactive() && devServer ? Math.min(250L, backgroundTestGraceMs) : 0L);
        CommandTaskManager.Task current =
            graceMs > 0 ? awaitBackgroundGrace(task.taskId(), task, graceMs, devServer && !longCommand) : task;
        if (!CommandToolSupport.running(current)) {
            return null;
        }
        String renderedBg =
            CommandToolSupport.render(current) + backgroundTailAndDevHint(task.taskId(), displayCommand);
        String ptyNote = prepared.ptyNote();
        return new ManagedRun(ptyNote == null || ptyNote.isBlank() ? renderedBg : ptyNote + "\n" + renderedBg, false);
    }

    private ManagedRun awaitManagedForeground(CommandTaskManager.Task initial, String displayCommand,
        boolean longCommand) {
        CommandTaskManager.Task task = initial;
        String taskId = initial.taskId();
        long heldFrom = System.nanoTime();
        long lastSandboxProbe = heldFrom;
        try {
            while (CommandToolSupport.running(task)) {
                Thread.sleep(50);
                task = commandTasks.get(sessionId, taskId);
                if (!CommandToolSupport.running(task)) {
                    break;
                }
                long now = System.nanoTime();
                long quietMs = commandTasks.quietMillis(sessionId, taskId);
                if (quietMs >= 5_000L && now - lastSandboxProbe >= TimeUnit.SECONDS.toNanos(1)) {
                    lastSandboxProbe = now;
                    String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, task, null);
                    if (!liveHint.isEmpty()) {
                        commandTasks.markBackground(sessionId, taskId);
                        task = commandTasks.get(sessionId, taskId);
                        return new ManagedRun(liveHint + "\n" + handoff(task, ForegroundPace.Release.SILENT), false);
                    }
                }
                ForegroundPace.Release release = ForegroundPace.release(longCommand, quietMs,
                    TimeUnit.NANOSECONDS.toMillis(now - heldFrom), silenceLimitMs, holdLimitMs);
                if (release != ForegroundPace.Release.NONE) {
                    commandTasks.markBackground(sessionId, taskId);
                    task = commandTasks.get(sessionId, taskId);
                    String liveHint = CommandToolSupport.liveNestedSandboxHint(commandTasks, task, null);
                    String body = handoff(task, release) + backgroundTailAndDevHint(taskId, displayCommand);
                    return new ManagedRun(liveHint.isEmpty() ? body : liveHint + "\n" + body, false);
                }
            }
            return null;
        } catch (InterruptedException e) {
            return handleManagedInterrupt(taskId, task);
        }
    }

    private ManagedRun handleManagedInterrupt(String taskId, CommandTaskManager.Task task) {
        commandTasks.stop(sessionId, taskId);
        CommandTaskManager.Task current = task;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (CommandToolSupport.running(current) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(25);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            current = commandTasks.get(sessionId, taskId);
        }
        Thread.currentThread().interrupt();
        return new ManagedRun("ERROR: 命令执行被中断\n" + CommandToolSupport.render(current), true);
    }

    private ManagedRun renderCompletedManagedRun(String taskId, Prepared prepared, CommandLaunch launch) {
        CommandTaskManager.Task task = commandTasks.get(sessionId, taskId);
        if (task == null) {
            return new ManagedRun("ERROR: 命令记录已清理，无法确认最终结果：" + taskId, true);
        }
        boolean compactSuccess =
            !CommandToolSupport.running(task) && CommandTaskStatus.COMPLETED.is(task.status()) && !task.background()
                && Integer.valueOf(0).equals(task.exitCode()) && (task.reason() == null || task.reason().isBlank());
        String completedOutput = formatCompletedOutput(taskId);
        boolean outputCompleteInline = !completedOutput.contains("command_logs");
        String rendered = quickFailure(task)
            + (compactSuccess ? CommandToolSupport.renderCompletedForeground(task, outputCompleteInline)
                : CommandToolSupport.render(task));
        String hintPrefix = managedSandboxHint(task, prepared.unsandboxed());
        if (!hintPrefix.isEmpty()) {
            rendered = hintPrefix + "\n" + rendered;
        }
        rendered += completedOutput;
        String failureDigest = BuildTestFailureDigest.formatForTask(commandTasks, task, null);
        if (!failureDigest.isEmpty()) {
            rendered += failureDigest;
        }
        boolean omitDisabledSandboxLabel =
            compactSuccess && !prepared.unsandboxed() && launch.label() != null && launch.label().startsWith("隔离：已关闭");
        boolean missingBinaryFailure = (task.reason() != null && task.reason().startsWith("命令启动失败："))
            || Integer.valueOf(127).equals(task.exitCode())
            || (Integer.valueOf(71).equals(task.exitCode()) && completedOutput.contains("No such file"));
        if (missingBinaryFailure) {
            String hint = toolNameCommandHint(prepared.command());
            if (!hint.isEmpty()) {
                rendered = hint + "\n" + rendered;
            }
        }
        return new ManagedRun(omitDisabledSandboxLabel ? rendered : launch.label() + "\n" + rendered, true);
    }

    private String managedSandboxHint(CommandTaskManager.Task task, boolean unsandboxed) {
        String sandboxHint = CommandToolSupport.nestedSandboxHint(commandTasks, task);
        if (!sandboxHint.isEmpty()) {
            return sandboxHint;
        }
        return unsandboxed ? CommandToolSupport.unsandboxedDockerUnavailableHint(commandTasks, task)
            : CommandToolSupport.sandboxEscalationHint(commandTasks, task, paths.root());
    }

    /**
     * 已结束命令的首次日志视图：短输出（<= 16,000 字符）原样展示；超过上限时直接同时展示开头与结尾（TypeScript/
     * Maven/Cargo/pytest 的汇总与完整失败栈都在尾部），避免模型为了看结尾栈连续翻多次 command_logs。
     */
    private String formatCompletedOutput(String taskId) {
        long total = commandTasks.logLength(sessionId, taskId);
        if (total <= COMPLETED_INLINE_CHARS) {
            CommandTaskManager.LogChunk chunk = commandTasks.logs(sessionId, taskId, 0, MAX_OUTPUT_CHARS);
            if (chunk == null) {
                return "";
            }
            return "\n输出:\n" + chunk.text()
                + (chunk.truncated() || !chunk.eof() ? "\n… 后续日志使用 command_logs，offset=" + chunk.nextOffset() : "");
        }
        CommandTaskManager.LogChunk head = commandTasks.logs(sessionId, taskId, 0, COMPLETED_HEAD_CHARS);
        long tailOffset = Math.max(COMPLETED_HEAD_CHARS, total - COMPLETED_TAIL_CHARS);
        CommandTaskManager.LogChunk tail = commandTasks.logs(sessionId, taskId, tailOffset, COMPLETED_TAIL_CHARS + 200);
        if (head == null && tail == null) {
            return "";
        }
        String headText = head == null ? "" : head.text().replace("\r\n", "\n").replace('\r', '\n').stripTrailing();
        String tailText = tail == null ? "" : tail.text().replace("\r\n", "\n").replace('\r', '\n').stripLeading();
        long omitted = Math.max(0L, tailOffset - (head == null ? 0L : head.nextOffset()));
        StringBuilder out = new StringBuilder("\n输出（完整日志共 ").append(total).append(" 字符，已展示开头与结尾）:\n");
        out.append("[输出开头]\n").append(headText);
        if (omitted > 0) {
            out.append("\n\n…（中间省略约 ").append(omitted).append(" 字符；如需查看中间日志请用 command_logs，offset=")
                .append(head == null ? COMPLETED_HEAD_CHARS : head.nextOffset()).append("）…\n\n");
        } else {
            out.append('\n');
        }
        out.append("[输出结尾]\n").append(tailText);
        return out.toString();
    }

    static boolean isDevServerCommand(String command) {
        return command != null && !command.isBlank() && DEV_SERVER_COMMAND.matcher(command).find();
    }

    private CommandTaskManager.Task awaitBackgroundGrace(String taskId, CommandTaskManager.Task task, long graceMs,
        boolean stopOnceOutputSeen) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs);
        CommandTaskManager.Task current = task;
        try {
            while (CommandToolSupport.running(current) && System.nanoTime() < deadline) {
                if (stopOnceOutputSeen && commandTasks.logLength(sessionId, taskId) > 0L) {
                    break;
                }
                Thread.sleep(50);
                current = commandTasks.get(sessionId, taskId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return current;
    }

    private String backgroundTailAndDevHint(String taskId, String displayCommand) {
        StringBuilder out = new StringBuilder();
        CommandTaskManager.LogChunk tail = commandTasks.tail(sessionId, taskId, BACKGROUND_TAIL_CHARS, null);
        if (tail != null && tail.text() != null && !tail.text().isBlank()) {
            out.append("\n当前输出尾部:\n").append(tail.text().stripTrailing());
        }
        if (isDevServerCommand(displayCommand)) {
            out.append('\n').append(DEV_SERVER_MANAGE_HINT);
        }
        return out.toString();
    }

    private static String handoff(CommandTaskManager.Task task, ForegroundPace.Release release) {
        String reason = release == ForegroundPace.Release.SILENT
            ? "这条命令已经有一段时间没有新输出，不像测试或构建那种正常变慢。已转到后台，没有杀掉。" + "先用 command_logs 看它停在哪，再用 command_status 确认。不要再启动一条同样的命令。"
            : "前台已经等了 2 分钟，命令还在跑，已转到后台。到设置的时限才会停。" + "用 command_status 看结果，不要再启动一条同样的命令。";
        return reason + "\n" + CommandToolSupport.render(task);
    }

    /** 仅对极快触发的命令/语法/可执行文件错误（exit 2/126/127）给调用方式提示，不误报正常的测试/lint/grep exit 1。 */
    private static String quickFailure(CommandTaskManager.Task task) {
        if (task == null || task.exitCode() == null || task.startedAt() == null || task.finishedAt() == null) {
            return "";
        }
        int code = task.exitCode();
        if (code != 2 && code != 126 && code != 127) {
            return "";
        }
        long took = java.time.Duration.between(task.startedAt(), task.finishedAt()).toMillis();
        if (took < 0 || took > 1_500L) {
            return "";
        }
        return "这条命令很快就失败了，多半是调用方式不对。先根据下面的错误改命令，不要当成还在运行。\n";
    }

    /** 可用命令清单；过滤已被 read_file/search_text/glob_files/list_dir 覆盖的文件命令。 */
    private static String inspectionList() {
        return String.join("/",
            CommandPolicy.INSPECTION.stream()
                .filter(name -> !DedicatedToolGuard.COVERED_INSPECTION_COMMANDS.contains(name))
                .filter(name -> !WINDOWS || !UNIX_FILE_COMMANDS.contains(name)).sorted().toList());
    }

    /** Windows 上没有这些 Unix 文件命令，工具描述里直接给出替代工具。 */
    private static String windowsFileCommandNote() {
        return WINDOWS ? "Windows 上 ls/cat/head/tail/find/dir 没有对应可执行文件，请改用 list_dir / read_file / search_text。"
            + "删除文件不要直接运行 rm；请显式使用 powershell -NoProfile -Command \"Remove-Item -LiteralPath '工作区内路径'\"。" : "";
    }

    /** 取命令的叶子名（去掉目录与 .exe 后缀）。 */
    private static String executableName(String token) {
        int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String name = slash >= 0 ? token.substring(slash + 1) : token;
        return name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
    }

    /** 这次启动失败是不是「Unix 文件命令在当前系统上不存在」。 */
    static boolean missingFileCommand(String executable, String message) {
        boolean fileCommand = UNIX_FILE_COMMANDS.contains(executable) || SEARCH_COMMANDS.contains(executable)
            || (WINDOWS && "rm".equals(executable));
        return fileCommand && MISSING_EXECUTABLE.matcher(message).find();
    }

    /** 缺可执行文件时的纠偏文本；连续第二次起要求换工具，不再原样重试。 */
    static String launchFailureText(String headline, String executable, int consecutiveFailures) {
        String hint = fileToolHint(executable);
        if (consecutiveFailures >= MISSING_COMMAND_ESCALATE_AT) {
            hint += "\n同类错误已经连续出现两次：不要原样重试，" + fileToolEscalation(executable);
        }
        return headline + "\n" + hint;
    }

    /** 按缺失的命令和当前系统给替代方式，三平台都给对应建议。 */
    private static String fileToolHint(String executable) {
        if (SEARCH_COMMANDS.contains(executable)) {
            return "当前环境找不到 " + executable + "，搜内容改用 search_text，找文件用 glob_files，不要再重试这个名字。";
        }
        if (WINDOWS && "rm".equals(executable)) {
            return "Windows 上 rm 不是可执行文件；如确需删除工作区内文件，请显式调用 PowerShell Remove-Item -LiteralPath，"
                + "并只传入已确认的目标路径，不要原样重试 rm。";
        }
        if (WINDOWS) {
            return "Windows 上 ls/cat/head/tail/find/dir 没有对应可执行文件，请改用 list_dir / read_file / search_text，"
                + "不要再把它们当成可用命令。";
        }
        return "当前环境找不到 " + executable + "，请改用 list_dir / read_file / search_text，比依赖系统命令更可靠。";
    }

    /** 连续失败后的升级建议，同样按系统区分 shell 等价命令。 */
    private static String fileToolEscalation(String executable) {
        if (WINDOWS && "rm".equals(executable)) {
            return "不要原样重试；用 PowerShell Remove-Item -LiteralPath，并先确认目标路径在工作区内。";
        }
        if (SEARCH_COMMANDS.contains(executable) || !WINDOWS) {
            return "不再依赖系统命令，直接用 list_dir / read_file / search_text 完成任务。";
        }
        return "换文件工具或 PowerShell 等价命令（Get-ChildItem、Get-Content、Select-String）。";
    }

    /**
     * 启动失败的结果文本。
     *
     * <p>Windows 上没有 ls/cat/head/tail/find/dir 这些 Unix 文件命令，
     * 结果里直接给出替代工具，避免模型拿同一条命令反复重试。
     */
    private static String toolNameCommandHint(List<String> command) {
        if (command == null || command.isEmpty()) {
            return "";
        }
        String executable = executableName(command.get(0));
        if (executable.startsWith("git_") && executable.length() > 4) {
            String sub = executable.substring(4).replace('_', '-');
            return "提示：" + executable + " 是内置工具名，不是 shell 可执行文件；请直接调用 " + executable + " 工具，或改为运行 `git " + sub + "`。";
        }
        return "";
    }

    private String launchFailure(List<String> command, List<String> displayTokens, String message) {
        String headline = "ERROR: 无法启动命令 " + String.join(" ", displayTokens) + "：" + redact(message);
        String executable = command.isEmpty() ? "" : executableName(command.get(0));
        String toolHint = toolNameCommandHint(command);
        if (!toolHint.isEmpty()) {
            missingCommandFailures = 0;
            return headline + "\n" + toolHint;
        }
        if (!missingFileCommand(executable, message)) {
            missingCommandFailures = 0;
            return headline;
        }
        missingCommandFailures++;
        return launchFailureText(headline, executable, missingCommandFailures);
    }

    private String run(Prepared prepared) {
        List<String> command = prepared.command();
        List<String> displayTokens = prepared.displayTokens();
        Path workdir = prepared.workdir();
        long timeoutMs = prepared.timeoutMs();
        boolean unsandboxed = prepared.unsandboxed();
        String stdinText = prepared.stdinText();
        long startedAt = System.nanoTime();
        CommandLaunch launch = launch(command, workdir, prepared.env(), unsandboxed, prepared.discardStderr(),
            prepared.toolHintTokens(), prepared.pendingPowerShellScript());
        if (launch.builder() == null) {
            return "ERROR: " + launch.label();
        }
        ProcessBuilder builder = launch.builder();

        try {
            Process process;
            try {
                process = builder.start();
            } catch (IOException e) {
                return launchFailure(command, displayTokens, String.valueOf(e.getMessage()));
            }
            if (stdinText != null && !stdinText.isEmpty()) {
                byte[] payload = stdinText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                Thread.ofVirtual().start(() -> {
                    try (java.io.OutputStream stdin = process.getOutputStream()) {
                        stdin.write(payload);
                        stdin.flush();
                    } catch (IOException e) {
                        LOG.debug("子进程提前退出，停止写入 stdin：{}", e.getMessage());
                    }
                });
            } else {
                try {
                    process.getOutputStream().close();
                } catch (IOException e) {
                    LOG.debug("关闭子进程 stdin 失败：{}", e.getMessage());
                }
            }

            CompletableFuture<CapturedOutput> output =
                CompletableFuture.supplyAsync(() -> readLimited(process), task -> Thread.ofVirtual().start(task));
            boolean finished;
            try {
                finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ProcessSupport.terminate(process);
                closeQuietly(process.getInputStream());
                return "ERROR: 命令执行被中断";
            }
            if (!finished) {
                ProcessSupport.terminate(process);
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            CapturedOutput captured = await(output, process);
            String text = decode(captured.bytes());
            if (captured.truncated()) {
                text += "\n… 输出已截断（同步执行上限 " + MAX_SYNC_OUTPUT_BYTES + " 字节）…";
            }
            long latencyMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
            String rendered = render(String.join(" ", displayTokens), command, finished ? exitCode(process) : -1,
                latencyMs, text, unsandboxed, paths.root());
            rendered = launch.label() + "\n工作目录: " + workdir + "\n" + rendered;
            return finished ? rendered : "ERROR: 命令超时（" + (timeoutMs / 1000) + " 秒）已被终止\n" + rendered;
        } finally {
            launch.cleanup();
        }
    }

    /**
     * 先丢掉凭据和与构建无关的变量，再把 JDK 指到当前运行时。
     * 子进程不再继承服务进程的整份环境。
     * 仅在用户本次明确批准出沙箱后才跳过 {@link OsSandbox#wrap}，否则一律走系统沙箱。
     */
    private CommandLaunch launch(List<String> command, Path workdir, Map<String, String> extra, boolean unsandboxed,
        boolean discardStderr) {
        return launch(command, workdir, extra, unsandboxed, discardStderr, command, null);
    }

    private CommandLaunch launch(List<String> command, Path workdir, Map<String, String> extra, boolean unsandboxed,
        boolean discardStderr, List<String> toolHintTokens, String pendingPowerShellScript) {
        Path tempScriptFile = null;
        List<String> effectiveCommand = command;
        if (pendingPowerShellScript != null) {
            try {
                tempScriptFile = materializeTempPowerShellScript(pendingPowerShellScript);
                effectiveCommand = replaceTempScriptPlaceholder(command, tempScriptFile);
            } catch (IOException e) {
                return new CommandLaunch(null, "无法写入临时 PowerShell 脚本：" + e.getMessage(), null, null);
            }
        }
        OsSandbox.Launch sandbox = wrapCommandForLaunch(effectiveCommand, workdir, unsandboxed);
        if (sandbox.command().isEmpty()) {
            deleteTempFileQuietly(tempScriptFile);
            return new CommandLaunch(null, sandbox.label(), null, null);
        }
        ProcessBuilder builder = new ProcessBuilder(sandbox.command()).directory(workdir.toFile());
        if (discardStderr) {
            builder.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD);
        } else {
            builder.redirectErrorStream(true);
        }
        applyLaunchEnvironment(builder.environment(), effectiveCommand, sandbox.command(), toolHintTokens, workdir,
            sandbox.enforced(), extra);
        if (sandbox.tempDir() != null) {
            String isolatedTemp = sandbox.tempDir().toString();
            builder.environment().put("TMPDIR", isolatedTemp);
            builder.environment().put("TEMP", isolatedTemp);
            builder.environment().put("TMP", isolatedTemp);
        }
        return new CommandLaunch(builder, sandbox.label(), sandbox.profileFile(), tempScriptFile);
    }

    private OsSandbox.Launch wrapCommandForLaunch(List<String> effectiveCommand, Path workdir, boolean unsandboxed) {
        if (unsandboxed) {
            return new OsSandbox.Launch(effectiveCommand, "隔离：已按用户本次批准临时脱离 OS 沙箱在宿主机执行（仅本条命令生效）", false);
        }
        SandboxMode mode = resolveConfiguredSandboxMode();
        String prepareError = OsSandbox.prepareWindowsWorkspace(paths.root(), paths.roots(), mode);
        if (prepareError != null) {
            return new OsSandbox.Launch(List.of(), prepareError, false);
        }
        return OsSandbox.wrap(effectiveCommand, paths.root(), paths.roots(), mode, workdir);
    }

    private void applyLaunchEnvironment(Map<String, String> env, List<String> effectiveCommand,
        List<String> actualCommand, List<String> toolHintTokens, Path workdir, boolean sandboxEnforced,
        Map<String, String> extra) {
        CommandRuntimeEnvironment.prepareEnvironment(env, paths.root(), workdir, this.managedServiceMode);
        List<String> hintTokens = toolHintTokens == null || toolHintTokens.isEmpty() ? actualCommand : toolHintTokens;
        if (sandboxEnforced && (referencesNodeJsTool(effectiveCommand) || referencesNodeJsTool(hintTokens))) {
            CommandRuntimeEnvironment.applySandboxedNpmUserConfigGuard(env, WINDOWS);
        }
        BuildToolEnvironment.applyTo(env, hintTokens, workdir);
        BuildToolEnvironment.applyMavenIncrementalGuard(env, hintTokens, workdir);
        if (extra == null) {
            return;
        }
        for (Map.Entry<String, String> entry : extra.entrySet()) {
            String key = entry.getKey();
            if (key == null || entry.getValue() == null || CommandPolicy.isBlockedPrefixEnv(key)) {
                continue;
            }
            if ("JAVA_HOME".equalsIgnoreCase(key)) {
                BuildToolEnvironment.applyExplicitJavaHome(env, entry.getValue());
            } else {
                env.put(key, entry.getValue());
            }
        }
    }

    private Path materializeTempPowerShellScript(String scriptText) throws IOException {
        Path root = paths.root().toAbsolutePath().normalize();
        String dirName = "sandbox-" + Integer.toUnsignedString(root.toString().hashCode());
        Path base = PilotTemp.root().toAbsolutePath().normalize();
        Path targetDir = !base.startsWith(root) ? PilotTemp.directory(dirName)
            : Path.of(System.getProperty("java.io.tmpdir", "/tmp")).toAbsolutePath().normalize().resolve(dirName);
        Files.createDirectories(targetDir);
        Path scriptFile = targetDir.resolve("pilot-cmd-" + UUID.randomUUID() + ".ps1");
        Files.writeString(scriptFile, scriptText, StandardCharsets.UTF_8);
        return scriptFile;
    }

    private static List<String> replaceTempScriptPlaceholder(List<String> command, Path scriptFile) {
        List<String> replaced = new ArrayList<>(command.size());
        for (String arg : command) {
            replaced.add(WINDOWS_TEMP_SCRIPT_PLACEHOLDER.equals(arg) ? scriptFile.toString() : arg);
        }
        return List.copyOf(replaced);
    }

    private static void deleteTempFileQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.debug("清理临时 PowerShell 脚本失败：{}", e.getMessage());
        }
    }

    private static boolean referencesNodeJsTool(List<String> command) {
        if (command == null || command.isEmpty()) {
            return false;
        }
        for (String token : command) {
            if (token == null || token.isBlank()) {
                continue;
            }
            if (NODE_JS_TOOLS.contains(CommandPolicy.leaf(token))) {
                return true;
            }
            for (String part : token.split("[^A-Za-z0-9._-]+")) {
                if (NODE_JS_TOOLS.contains(CommandPolicy.leaf(part))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 为受管本地服务构造带 OS 沙箱与受限环境变量的 ProcessBuilder。 */
    CommandLaunch launchForService(Prepared prepared, Map<String, String> extraEnv) {
        return launchForService(prepared, prepared.command(), extraEnv);
    }

    CommandLaunch launchForService(Prepared prepared, List<String> overrideCommand, Map<String, String> extraEnv) {
        Map<String, String> merged = new java.util.LinkedHashMap<>(prepared.env());
        if (extraEnv != null && !extraEnv.isEmpty()) {
            merged.putAll(extraEnv);
        }
        List<String> effective =
            overrideCommand == null || overrideCommand.isEmpty() ? prepared.command() : overrideCommand;
        return launch(effective, prepared.workdir(), merged, false, prepared.discardStderr(), prepared.toolHintTokens(),
            prepared.pendingPowerShellScript());
    }

    record CommandLaunch(ProcessBuilder builder, String label, Path profileFile, Path tempScriptFile) {
        void cleanup() {
            OsSandbox.deleteProfileFile(profileFile);
            deleteTempFileQuietly(tempScriptFile);
        }

        void cleanupOnExit(Long pid) {
            if (profileFile == null && tempScriptFile == null) {
                return;
            }
            if (pid == null) {
                cleanup();
                return;
            }
            ProcessHandle.of(pid).ifPresentOrElse(handle -> handle.onExit().whenComplete((ph, err) -> cleanup()),
                this::cleanup);
        }
    }

    private static String render(String displayCommand, List<String> actual, int exitCode, long latencyMs,
        String output, boolean unsandboxed, Path workspace) {
        StringBuilder out = new StringBuilder();
        if (exitCode != 0) {
            String sandboxHint = CommandToolSupport.nestedSandboxHint(output, exitCode);
            if (!sandboxHint.isEmpty()) {
                out.append(sandboxHint).append('\n');
            } else if (!unsandboxed) {
                String escalationHint =
                    CommandToolSupport.sandboxEscalationHint(displayCommand, output, exitCode, workspace);
                if (!escalationHint.isEmpty()) {
                    out.append(escalationHint).append('\n');
                }
            } else {
                String dockerFallback = CommandToolSupport.unsandboxedDockerUnavailableHint(output, exitCode);
                if (!dockerFallback.isEmpty()) {
                    out.append(dockerFallback).append('\n');
                }
            }
        }
        out.append("命令: ").append(displayCommand).append('\n').append("退出码: ").append(exitCode).append('\n')
            .append("耗时: ").append(latencyMs).append(" ms\n");
        if (!actual.isEmpty() && !displayCommand.equals(String.join(" ", actual))) {
            out.append("实际执行: ").append(String.join(" ", actual)).append('\n');
        }
        String redacted = redact(output);
        out.append("输出:\n").append(truncate(redacted));
        while (!out.isEmpty() && out.charAt(out.length() - 1) == '\n') {
            out.setLength(out.length() - 1);
        }
        if (exitCode != 0) {
            String digest = BuildTestFailureDigest.format(displayCommand, exitCode, redacted);
            if (!digest.isEmpty()) {
                out.append(digest);
            }
        }
        return out.toString();
    }

    /** 优先使用工作区里的构建 wrapper；否则优先在工作区工具链与 PATH 上解析真实可执行文件（Windows 上是 .cmd）。 */
    private List<String> withWrapper(List<String> tokens, Path workdir) {
        return withWrapper(tokens, System.getenv("PATH"), workdir);
    }

    List<String> withWrapper(List<String> tokens, String pathEnv) {
        return withWrapper(tokens, pathEnv, paths.root());
    }

    List<String> withWrapper(List<String> tokens, String pathEnv, Path workdir) {
        if (isEnvironmentAssignment(tokens) || (!tokens.isEmpty() && "cd".equals(tokens.get(0)))) {
            return tokens;
        }
        if (WINDOWS && isPowerShellBuiltin(tokens.get(0))) {
            return withPowershell(tokens);
        }
        String head = tokens.get(0).toLowerCase(Locale.ROOT);
        List<String> command = new ArrayList<>();
        Path wrapper = null;
        String fallbackTool = null;
        // mvnw/gradlew 本身也映射到工作区 wrapper；若调用的是 mvn/gradle 且本地 wrapper 缺失配套 jar、
        // 同时系统 PATH 上已有可用的 mvn/gradle，则保留系统命令避免离线环境因 ClassNotFoundException 崩溃；
        // 若工作区根本不存在 mvnw/gradlew 文件，自动回退到系统 PATH 上的 mvn/gradle，避免无 wrapper 仓库空耗重试。
        if ("mvn".equals(head) || "mvnw".equals(head)) {
            wrapper = resolveBuildWrapper(head, "mvn", "mvnw", pathEnv, workdir);
            fallbackTool = "mvn";
        } else if ("gradle".equals(head) || "gradlew".equals(head)) {
            wrapper = resolveBuildWrapper(head, "gradle", "gradlew", pathEnv, workdir);
            fallbackTool = "gradle";
        }
        if (wrapper != null) {
            // Git 检出或打包可能丢失执行位；只为已识别的构建 wrapper 加解释器，绝不执行 shell -c。
            boolean unix = !HostOs.isWindows();
            if (unix && !Files.isExecutable(wrapper)) {
                command.add("/bin/sh");
            }
            command.add(wrapper.toAbsolutePath().toString());
        } else {
            Path resolved =
                CommandRuntimeEnvironment.resolveOnPath(tokens.get(0), pathEnv, paths.root(), workdir, WINDOWS);
            if (resolved == null && fallbackTool != null && !fallbackTool.equals(head)) {
                resolved =
                    CommandRuntimeEnvironment.resolveOnPath(fallbackTool, pathEnv, paths.root(), workdir, WINDOWS);
            }
            command.add(resolved == null ? tokens.get(0) : resolved.toAbsolutePath().toString());
        }
        command.addAll(tokens.subList(1, tokens.size()));
        return needsShell(command.get(0)) ? withShell(command) : command;
    }

    private Path resolveBuildWrapper(String head, String tool, String wrapperName, String pathEnv, Path workdir) {
        Path wrapper = CommandRuntimeEnvironment.findWrapper(paths.root(), wrapperName, WINDOWS);
        if (tool.equals(head) && CommandRuntimeEnvironment.isWrapperMissingJar(paths.root(), wrapper, wrapperName)
            && CommandRuntimeEnvironment.resolveOnPath(tool, pathEnv, paths.root(), workdir, WINDOWS) != null) {
            return null;
        }
        return wrapper;
    }

    private static boolean needsShell(String executable) {
        String lower = executable.toLowerCase(Locale.ROOT);
        return lower.endsWith(".cmd") || lower.endsWith(".bat");
    }

    private static boolean isPowerShellBuiltin(String executable) {
        String name = executableName(executable).toLowerCase(Locale.ROOT);
        return Set.of("mkdir", "md", "rmdir", "rd", "del", "erase", "copy", "move", "ren", "rename", "echo", "type",
            "set", "cd", "chdir", "cls", "dir", "new-item", "remove-item", "copy-item", "move-item", "get-childitem",
            "test-path").contains(name);
    }

    /** mkdir/rm/echo 等是 PowerShell 内置/别名，PATH 上没有同名 exe，必须交给 PowerShell。 */
    private static List<String> withPowershell(List<String> tokens) {
        Path shell = CommandRuntimeEnvironment.resolveOnPath("pwsh", System.getenv("PATH"), true);
        if (shell == null) {
            shell = CommandRuntimeEnvironment.resolveOnPath("powershell", System.getenv("PATH"), true);
        }
        if (shell == null) {
            return tokens;
        }
        StringBuilder script = new StringBuilder(tokens.get(0));
        for (int i = 1; i < tokens.size(); i++) {
            String token = tokens.get(i);
            script.append(' ').append(token.startsWith("-") ? token : psQuote(token));
        }
        List<String> command = new ArrayList<>();
        command.add(shell.toString());
        command.add("-NoProfile");
        command.add("-NonInteractive");
        command.add("-Command");
        command.add(script.toString());
        return command;
    }

    /**
     * 结果里展示的 shell 标识。直接启动、cmd 包装、PowerShell 与 POSIX sh 四种形态各自可辨，
     * 三平台都能看出这次到底把命令交给了谁——只看「实际执行」里的一串参数看不出这件事。
     */
    private static String shellLabel(List<String> command) {
        if (command.isEmpty()) {
            return "直接执行";
        }
        String head = executableName(command.get(0)).toLowerCase(Locale.ROOT);
        return switch (head) {
            case "cmd" -> "cmd";
            case "pwsh", "powershell" -> HostOs.isWindows() ? "PowerShell" : "pwsh";
            case "sh", "bash", "zsh", "dash" -> "/bin/sh";
            default -> "直接执行";
        };
    }

    private static List<String> withShell(List<String> command) {
        List<String> wrapped = new ArrayList<>(command.size() + 2);
        wrapped.add("cmd.exe");
        wrapped.add("/c");
        wrapped.addAll(command);
        return wrapped;
    }

    private static long timeout(Object value, boolean background) {
        long fallback = background ? 0 : DEFAULT_TIMEOUT_MS / 1000;
        long seconds = fallback;
        if (value instanceof Number number) {
            seconds = number.longValue();
        } else if (value != null) {
            try {
                seconds = Long.parseLong(value.toString().trim());
            } catch (NumberFormatException ignored) {
                seconds = fallback;
            }
        }
        if (seconds <= 0) {
            return background ? 0 : DEFAULT_TIMEOUT_MS;
        }
        return Math.min(seconds, MAX_TIMEOUT_MS / 1000) * 1000L;
    }

    private record CommandArgs(String command, String workdir, Boolean unsandboxed, String escalationReason,
        Boolean background, Boolean interactive, Boolean pty, Object timeoutSeconds) {
        static CommandArgs parse(Map<String, Object> args) {
            Map<String, Object> safe = args == null ? Map.of() : args;
            Object rawCommand = safe.get("command");
            String command = rawCommand == null ? null : rawCommand.toString().strip();
            if (command != null && command.isEmpty()) {
                command = null;
            }
            Object rawWorkdir = safe.get("workdir");
            String workdir = null;
            if (rawWorkdir != null) {
                Checks.isTrue(rawWorkdir instanceof String && !((String)rawWorkdir).isBlank(),
                    () -> new IllegalArgumentException("workdir 必须是工作区内的非空目录路径"));
                workdir = (String)rawWorkdir;
            }
            Object rawEscalation = safe.get("escalation_reason");
            Checks.isTrue(rawEscalation == null || rawEscalation instanceof String,
                () -> new IllegalArgumentException("escalation_reason 必须是字符串"));
            Boolean unsandboxed = booleanValue(safe, "unsandboxed");
            Boolean background = booleanValue(safe, "background");
            Boolean interactive = booleanValue(safe, "interactive");
            Boolean pty = booleanValue(safe, "pty");
            return new CommandArgs(command, workdir, unsandboxed, (String)rawEscalation, background, interactive, pty,
                safe.get("timeoutSeconds"));
        }

        private static Boolean booleanValue(Map<String, Object> args, String key) {
            Object value = args.get(key);
            if (value == null) {
                return null;
            }
            Checks.isTrue(value instanceof Boolean, () -> new IllegalArgumentException(key + " 必须是布尔值"));
            return (Boolean)value;
        }
    }

    record Prepared(List<String> command, List<String> displayTokens, Path workdir, boolean background, long timeoutMs,
        boolean trackChanges, boolean readOnly, Map<String, String> env, boolean interactive, String shell,
        boolean unsandboxed, String unsandboxedReason, String confirmReason, boolean discardStderr, String stdinText,
        String ptyNote, List<String> toolHintTokens, String pendingPowerShellScript) {
    }

    record Preparation(Prepared prepared, String error) {
        static Preparation error(String message) {
            return new Preparation(null, message);
        }
    }

    private record ManagedRun(String text, boolean terminal) {
    }

    private static CapturedOutput readLimited(Process process) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        boolean truncated = false;
        try (InputStream stream = process.getInputStream()) {
            byte[] chunk = new byte[8_192];
            int count;
            while ((count = stream.read(chunk)) != -1) {
                int remaining = MAX_SYNC_OUTPUT_BYTES - output.size();
                if (remaining <= 0) {
                    truncated = true;
                    continue;
                }
                output.write(chunk, 0, Math.min(count, remaining));
                truncated |= count > remaining;
            }
        } catch (IOException ignored) {
            // 流被超时关闭时仍保留已读出的前缀输出，避免丢失已捕获日志
        }
        return new CapturedOutput(output.toByteArray(), truncated);
    }

    private static CapturedOutput await(CompletableFuture<CapturedOutput> future, Process process) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            closeQuietly(process.getInputStream());
            future.cancel(true);
            return new CapturedOutput(new byte[0], false);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 释放超时或异常退出后的管道句柄
        }
    }

    private record CapturedOutput(byte[] bytes, boolean truncated) {
    }

    private static int exitCode(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }

    /** 优先按 UTF-8 严格解码；失败时回退 GBK（Windows 中文控制台常见）。 */
    static String decode(byte[] bytes) {
        return ProcessSupport.decode(bytes);
    }

    static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String result = text;
        for (String value : CommandToolSupport.secretEnvValues(System.getenv(), 8)) {
            if (result.contains(value)) {
                result = result.replace(value, "***");
            }
        }
        return SecretScrubber.scrub(result);
    }

    private static String truncate(String text) {
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return text;
        }
        String head = text.substring(0, HEAD_CHARS);
        String tail = text.substring(text.length() - (MAX_OUTPUT_CHARS - HEAD_CHARS));
        return head + "\n… 输出已截断（共 " + text.length() + " 字符）…\n" + tail;
    }
}
