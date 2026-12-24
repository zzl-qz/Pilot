package com.pilot.core.tool.command;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.runtime.ClasspathSelfHeal;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.command.RunCommandExecutor.ManagedRun;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 工作区受限命令执行工具：用于构建、测试、运行开发服务与查看仓库。
 * 按命令级策略判定只读/确认/硬拦截与 OS 沙箱边界，并协调变更追踪、只读防抖缓存与前台转后台执行
 */
public class RunCommandTool implements Tool, ProducesCheck {

    /**
     * 受限直接参数数组启动结果（跨包公共契约，供 E2E 规格等无 shell 注入路径复用安全边界与 OS 沙箱）
     */
    public record DirectArgvLaunch(ProcessBuilder builder, String displayCommand, String error) {

        static DirectArgvLaunch error(String message) {
            return new DirectArgvLaunch(null, "", message);
        }
    }

    /**
     * 通过全部校验后的可执行命令计划（同包受管服务引擎共享契约）
     */
    record Prepared(List<String> command, List<String> displayTokens, Path workdir, boolean background, long timeoutMs,
        boolean trackChanges, boolean readOnly, Map<String, String> env, boolean interactive, String shell,
        boolean unsandboxed, String unsandboxedReason, String confirmReason, boolean discardStderr, String stdinText,
        String ptyNote, List<String> toolHintTokens, String pendingPowerShellScript) {
    }

    /**
     * 命令准备阶段结果（同包受管服务引擎共享契约）
     */
    record Preparation(Prepared prepared, String error) {

        static Preparation error(String message) {
            return new Preparation(null, message);
        }
    }

    /**
     * 已装配 OS 沙箱与受限环境的进程启动句柄（同包受管服务引擎共享契约）
     */
    record CommandLaunch(ProcessBuilder builder, String label, Path profileFile, Path tempScriptFile) {

        void cleanup() {
            OsSandbox.deleteProfileFile(profileFile);
            RunCommandLauncher.deleteTempFileQuietly(tempScriptFile);
        }

        // 进程退出后自动删掉沙箱 profile 和临时脚本，避免留在系统临时目录里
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

    @Getter
    private static class CachedReadOnly {

        private final int revision; // 缓存写入时的工作区读版本
        private final long at; // 缓存写入时的毫秒时间戳

        private CachedReadOnly(int revision, long at) {
            this.revision = revision;
            this.at = at;
        }
    }

    long silenceLimitMs = ForegroundPace.SILENCE_LIMIT_MS; // 普通前台命令静默转后台阈值（测试可覆盖）
    long holdLimitMs = ForegroundPace.HOLD_LIMIT_MS; // 前台命令单轮最长等待阈值（测试可覆盖）
    long backgroundTestGraceMs = 3_000L; // 后台启动测试/构建命令短等宽限，短单测直接同轮返回终态
    long readOnlyCacheTtlMs = 15_000L; // 只读命令在工作区指纹未变时的去重有效期（测试可改短）
    final AtomicInteger prepareComputeCountForTests; // 暴露给同包测试核对 prepare 缓存命中

    private final PathValidator paths; // 工作区路径校验器
    private final CommandTaskManager commandTasks; // 托管命令任务管理器（同步模式为 null）
    private final String sessionId; // 托管会话标识
    private final CommandChangeTracker changes; // 命令前后工作区文件变更追踪器
    private final RunCommandPlanner planner; // 命令解析、策略与审批计划器
    private final RunCommandExecutor executor; // 同步与托管执行器
    private final Map<String, CachedReadOnly> readOnlyAt = new ConcurrentHashMap<>(); // 只读命令防抖缓存

    public RunCommandTool(PathValidator paths) {
        this(paths, null, null, CommandChangeTracker.none());
    }

    public RunCommandTool(PathValidator paths, CommandChangeTracker changes) {
        this(paths, null, null, changes);
    }

    public RunCommandTool(PathValidator paths, CommandTaskManager commandTasks, String sessionId) {
        this(paths, commandTasks, sessionId, CommandChangeTracker.none());
    }

    // 组装命令执行工具并初始化计划器与执行器（有托管任务管理器时必须传 sessionId）
    public RunCommandTool(PathValidator paths, CommandTaskManager commandTasks, String sessionId,
        CommandChangeTracker changes) {
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.commandTasks = commandTasks;
        this.sessionId = commandTasks == null ? null : Checks.isNotNull(sessionId, "会话 ID 不能为空");
        this.changes = changes == null ? CommandChangeTracker.none() : changes;
        this.planner = new RunCommandPlanner(this.paths, this.commandTasks != null);
        this.prepareComputeCountForTests = this.planner.getComputeCount();
        this.executor = new RunCommandExecutor(this.paths, this.commandTasks, this.sessionId, this.planner);
    }

    /**
     * 绑定与 read_file 共享的文件观察记录，文件变化后只读命令自动重新执行
     */
    public RunCommandTool withReads(ReadGuard reads) {
        planner.setReads(reads);
        return this;
    }

    /**
     * 绑定按项目/会话动态解析的 OS 沙箱布尔开关
     */
    public RunCommandTool withSandboxEnabled(BooleanSupplier sandboxEnabled) {
        planner.setSandboxEnabled(sandboxEnabled);
        return this;
    }

    /**
     * 绑定按项目/会话解析的沙箱模式（优先于布尔开关）
     */
    public RunCommandTool withSandboxMode(Supplier<SandboxMode> sandboxMode) {
        planner.setSandboxMode(sandboxMode);
        return this;
    }

    /**
     * 启用专用工具优先硬拦截，阻止用 cat/head/tail/sed/awk/grep/rg/find 替代专用文件或搜索工具
     */
    public RunCommandTool withDedicatedToolEnforcement(boolean enabled) {
        planner.setEnforceDedicatedTools(enabled);
        return this;
    }

    /**
     * 将尚未接入托管任务管理器的实例升级为托管登记版本，便于子代理 worktree 回收前统一清理后台命令
     */
    public RunCommandTool useManagedTasks(CommandTaskManager manager, String session) {
        if (commandTasks != null || manager == null) {
            return this;
        }
        return new RunCommandTool(paths, manager, Checks.isNotNull(session, "会话 ID 不能为空"), changes)
            .withDedicatedToolEnforcement(planner.isEnforceDedicatedTools())
            .withSandboxEnabled(planner.getSandboxEnabled()).withSandboxMode(planner.getSandboxMode())
            .withReads(planner.getReads());
    }

    /**
     * 返回已登记的托管会话 ID；同步模式返回空
     */
    public Optional<String> managedSessionId() {
        return Optional.ofNullable(sessionId);
    }

    @Override
    public String name() {
        return ToolNames.RUN_COMMAND;
    }

    @Override
    public String description() {
        return RunCommandArgs.buildDescription(commandTasks != null);
    }

    @Override
    public Map<String, Object> parameters() {
        return RunCommandArgs.buildSchema(commandTasks != null);
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return planner.readOnly(args);
    }

    @Override
    public boolean parallelSafe(Map<String, Object> args) {
        return readOnly(args) && !confirm(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return planner.confirm(args);
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return planner.approvalRequiredEvenInAuto(args);
    }

    @Override
    public boolean hardBlocked(Map<String, Object> args) {
        return planner.hardBlocked(args);
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        return planner.approvalDescription(args);
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return planner.approvalBinding(args);
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    // 执行命令总入口：校验参数与审批 -> 只读防抖 -> 建变更基线 -> 同步或托管执行 -> 收尾汇总
    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        // 1. 参数解析、安全策略准备与出沙箱逐次审批硬校验
        RunCommandArgs commandArgs;
        try {
            commandArgs = RunCommandArgs.parse(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        Preparation preparation = planner.prepare(commandArgs, true);
        if (preparation.error() != null) {
            return ToolResult.text(preparation.error());
        }
        Prepared prepared = preparation.prepared();
        if (prepared.unsandboxed() && !ToolCallScope.userApproved()) {
            return ToolResult.text(
                "ERROR: 该命令需要临时脱离 OS 沙箱在宿主机执行（" + prepared.unsandboxedReason() + "），必须经过用户逐次明确审批；当前调用未获得用户批准，已拒绝执行。");
        }

        // 2. 重复倾倒已读全文拦截与只读命令防抖命中
        String raw = commandArgs.getCommand();
        String cacheKey = raw + "\n" + prepared.workdir();
        String repeated = RunCommandOutputFormatter.repeatedLook(paths, planner.getReads(), raw);
        if (repeated != null) {
            return ToolResult.text(repeated);
        }
        if (!prepared.readOnly() || prepared.background()) {
            readOnlyAt.clear();
        } else {
            CachedReadOnly cached = readOnlyAt.get(cacheKey);
            long age = cached == null ? Long.MAX_VALUE : System.currentTimeMillis() - cached.getAt();
            if (cached != null && cached.getRevision() == planner.getReads().revision() && age <= readOnlyCacheTtlMs
                && RunCommandOutputFormatter.cachesReadOnlyCommand(raw)) {
                return ToolResult.text("与上次相同，未再执行。命令: " + raw);
            }
        }

        // 3. 建立变更追踪基线与构建前 classpath 快照（基线异常仅记录警告，不阻塞命令执行）
        CommandChangeTracker.Handle tracking;
        String trackingWarning = "";
        try {
            tracking = prepared.trackChanges() ? changes.begin(paths.root()) : CommandChangeTracker.Handle.none();
        } catch (RuntimeException e) {
            tracking = CommandChangeTracker.Handle.none();
            String cause =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            trackingWarning = ToolResults.CHANGE_TRACKING_UNAVAILABLE + "（" + redact(cause) + "）";
        }

        List<String> toolHints = prepared.toolHintTokens().isEmpty() ? prepared.command() : prepared.toolHintTokens();
        boolean healsClasspath = BuildToolEnvironment.isBuildTool(toolHints);
        if (healsClasspath) {
            ClasspathSelfHeal.ensureSnapshot();
        }

        // 4. 分派同步执行或托管执行
        String text;
        boolean terminal;
        if (commandTasks == null) {
            text = executor.runSync(prepared);
            terminal = true;
        } else {
            ManagedRun managed =
                executor.runManaged(prepared, tracking, silenceLimitMs, holdLimitMs, backgroundTestGraceMs);
            text = managed.getText();
            terminal = managed.isTerminal();
        }

        // 5. 收尾处理：构建 classpath 自愈、沙箱运行器失败标注、Shell 尾注、只读缓存更新与变更追踪结算
        text = finalizeOutputText(text, terminal, healsClasspath, prepared, raw, cacheKey);
        return finalizeChangeTracking(text, trackingWarning, terminal, tracking);
    }

    @Override
    public String checkSummary(ToolCall call, String result) {
        return RunCommandOutputFormatter.checkSummary(paths, commandTasks, sessionId, call, result);
    }

    /**
     * 按与 run_command 相同的安全边界校验直接参数数组（无 shell 解释、杜绝命令注入），返回可直接启动的 ProcessBuilder
     */
    public static DirectArgvLaunch prepareDirectArgv(PathValidator paths, Path workingDir, List<String> argv,
        BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
        return RunCommandLauncher.prepareDirectArgv(paths, workingDir, argv, sandboxEnabled, sandboxMode);
    }

    // 创建供受管服务复用的轻量执行器（开启受管服务模式放宽对应策略）
    static RunCommandTool forService(PathValidator paths, BooleanSupplier sandboxEnabled,
        Supplier<SandboxMode> sandboxMode) {
        RunCommandTool tool = new RunCommandTool(paths).withSandboxEnabled(sandboxEnabled).withSandboxMode(sandboxMode);
        tool.planner.setManagedServiceMode(true);
        return tool;
    }

    Preparation prepareForService(String rawCommand, String workdir, boolean enforceScope) {
        return planner.prepareForService(rawCommand, workdir, enforceScope);
    }

    CommandLaunch launchForService(Prepared prepared, Map<String, String> extraEnv) {
        return launchForService(prepared, prepared.command(), extraEnv);
    }

    CommandLaunch launchForService(Prepared prepared, List<String> overrideCommand, Map<String, String> extraEnv) {
        return RunCommandLauncher.launchForService(paths, planner.resolveConfiguredSandboxMode(), prepared,
            overrideCommand, extraEnv);
    }

    List<String> withWrapper(List<String> tokens, String pathEnv) {
        return withWrapper(tokens, pathEnv, paths.root());
    }

    List<String> withWrapper(List<String> tokens, String pathEnv, Path workdir) {
        return RunCommandScriptBuilder.withWrapper(paths.root(), tokens, pathEnv, workdir);
    }

    static String chainScript(List<String> units, List<String> gates) {
        return RunCommandScriptBuilder.chainScript(units, gates);
    }

    static boolean isNullDeviceRedirect(String target) {
        return RunCommandScriptBuilder.isNullDeviceRedirect(target);
    }

    static String checkPackageDirectory(List<String> tokens, Path workdir, PathValidator paths) {
        return RunCommandArgChecks.checkPackageDirectory(tokens, workdir, paths);
    }

    static String checkGitWrite(List<String> tokens, String sub, int subIndex, Path workdir, PathValidator paths) {
        return RunCommandArgChecks.checkGitWrite(tokens, sub, subIndex, workdir, paths);
    }

    static boolean cachesReadOnlyCommand(String command) {
        return RunCommandOutputFormatter.cachesReadOnlyCommand(command);
    }

    static boolean sandboxRunnerFailed(String text) {
        return RunCommandOutputFormatter.sandboxRunnerFailed(text);
    }

    static boolean isDevServerCommand(String command) {
        return RunCommandOutputFormatter.isDevServerCommand(command);
    }

    static boolean missingFileCommand(String executable, String message) {
        return RunCommandOutputFormatter.missingFileCommand(executable, message);
    }

    static String launchFailureText(String headline, String executable, int consecutiveFailures) {
        return RunCommandOutputFormatter.launchFailureText(headline, executable, consecutiveFailures);
    }

    static String decode(byte[] bytes) {
        return RunCommandOutputFormatter.decode(bytes);
    }

    static String redact(String text) {
        return RunCommandOutputFormatter.redact(text);
    }

    // 统一给命令结果做后处理：补回被构建误删的 class、标清沙箱建立失败、附尾注并刷新只读防抖缓存
    private String finalizeOutputText(String rawText, boolean terminal, boolean healsClasspath, Prepared prepared,
        String rawCommand, String cacheKey) {
        String text = rawText;
        int restored = healsClasspath && terminal && !prepared.background() ? ClasspathSelfHeal.restoreMissing() : 0;
        if (restored > 0) {
            text = text + "\n注意：本次构建删掉了 " + restored + " 个运行中的 class 文件，已从启动快照恢复，服务无需重启。";
        }
        if (terminal && RunCommandOutputFormatter.sandboxRunnerFailed(text)) {
            // fail-closed 语义：沙箱没建立起来时命令根本没执行，明确引导修复权限而非排查业务日志
            text = "ERROR: 沙箱未能建立，命令没有执行。运行 scripts/repair-windows-sandbox-acl.ps1 -Path <工作区> 修复文件权限后重试。\n" + text;
        }
        // Shell 标识必须追加到尾部，不能覆盖结果开头的 ERROR: 失败判定口径
        if (!prepared.shell().isEmpty() && !text.isEmpty()) {
            text = text + "\nShell: " + prepared.shell();
        }
        if (prepared.readOnly() && !prepared.background() && RunCommandOutputFormatter.succeeded(text)
            && RunCommandOutputFormatter.cachesReadOnlyCommand(rawCommand)) {
            readOnlyAt.put(cacheKey, new CachedReadOnly(planner.getReads().revision(), System.currentTimeMillis()));
        }
        return text;
    }

    // 结算命令执行期间的工作区文件变更；如果追踪残缺，在结果头部给出明确提醒防误判通过
    private ToolResult finalizeChangeTracking(String text, String trackingWarning, boolean terminal,
        CommandChangeTracker.Handle tracking) {
        if (!terminal || !tracking.active()) {
            return ToolResult.text(RunCommandOutputFormatter.withTrackingWarning(text, trackingWarning));
        }
        // 收尾扫差异，即使追踪器自身抛错也降级成不完整告警而不是丢掉命令输出
        CommandChangeTracker.Result result;
        try {
            result = changes.finish(tracking);
        } catch (RuntimeException e) {
            result = new CommandChangeTracker.Result(List.of(), false, String.valueOf(e.getMessage()));
        }
        // 根据追踪完整度在首部或尾部补告警，再把捕获到的变动路径列表随结果返回
        String finalText = text;
        if (!result.complete()) {
            finalText = ToolResults.CHANGE_TRACKING_INCOMPLETE + "；不得据此宣称验证通过：" + result.warning() + "\n" + finalText;
        } else if (!result.warning().isBlank()) {
            finalText = finalText + "\n\n" + ToolResults.CHANGE_TRACKING_PARTIAL + "（" + result.warning() + "）";
        }
        return new ToolResult(RunCommandOutputFormatter.withTrackingWarning(finalText, trackingWarning),
            result.changedPaths(), List.of());
    }
}
