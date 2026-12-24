package com.pilot.core.tool.command;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.command.RunCommandTool.Preparation;
import com.pilot.core.tool.command.RunCommandTool.Prepared;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;

/**
 * 命令准备缓存、沙箱模式解析与审批策略判定器：
 * 维护同轮短 TTL 准备缓存，提供只读/硬拦截/高危确认/审批描述与绑定元数据
 */
class RunCommandPlanner {

    private static final long PREPARE_CACHE_TTL_NANOS = TimeUnit.MILLISECONDS.toNanos(1_500L); // 同轮多阶段校验复用缓存 TTL
    private static final int MAX_PREPARE_CACHE_ENTRIES = 32; // 轻量准备缓存容量上限

    @Getter
    static class ConfirmInfo {

        private final String reason; // 需要用户确认的具体原因
        private final boolean unsandboxed; // 是否涉及临时脱离 OS 沙箱

        ConfirmInfo(String reason, boolean unsandboxed) {
            this.reason = reason;
            this.unsandboxed = unsandboxed;
        }
    }

    @Getter
    @EqualsAndHashCode
    private static class EffectiveSandbox {

        private final SandboxMode mode; // 当前生效的沙箱模式
        private final ShellAstPolicyEvaluator.SandboxTier tier; // AST 策略层对应的隔离等级

        private EffectiveSandbox(SandboxMode mode, ShellAstPolicyEvaluator.SandboxTier tier) {
            this.mode = mode;
            this.tier = tier;
        }
    }

    @Getter
    @EqualsAndHashCode
    private static class PrepCacheKey {

        private final RunCommandArgs args;
        private final boolean enforceScope;
        private final EffectiveSandbox sandbox;
        private final boolean nativeAvailable;
        private final int readsRevision;
        private final int protectedPortsHash;
        private final boolean enforceDedicatedTools;
        private final boolean managedServiceMode;

        private PrepCacheKey(RunCommandArgs args, boolean enforceScope, EffectiveSandbox sandbox,
            boolean nativeAvailable, int readsRevision, int protectedPortsHash, boolean enforceDedicatedTools,
            boolean managedServiceMode) {
            this.args = args;
            this.enforceScope = enforceScope;
            this.sandbox = sandbox;
            this.nativeAvailable = nativeAvailable;
            this.readsRevision = readsRevision;
            this.protectedPortsHash = protectedPortsHash;
            this.enforceDedicatedTools = enforceDedicatedTools;
            this.managedServiceMode = managedServiceMode;
        }
    }

    @Getter
    private static class CachedPreparation {

        private final Preparation preparation;
        private final long expiresAtNanos;

        private CachedPreparation(Preparation preparation, long expiresAtNanos) {
            this.preparation = preparation;
            this.expiresAtNanos = expiresAtNanos;
        }
    }

    private final PathValidator paths; // 工作区路径校验器
    private final boolean supportsTasks; // 是否接入托管命令任务管理器
    private final Map<PrepCacheKey, CachedPreparation> prepareCache = new ConcurrentHashMap<>(); // 同轮校验准备缓存
    @Getter
    private final AtomicInteger computeCount = new AtomicInteger(); // 实际执行 prepare 计算次数（供测试断言缓存命中）
    @Getter
    private ReadGuard reads = ReadGuard.allowAll(); // 读文件观察记录（与 read_file 共享）
    @Getter
    @Setter
    private boolean enforceDedicatedTools; // 是否强制拦截用 shell 命令替代专用文件/搜索工具
    @Getter
    @Setter
    private boolean managedServiceMode; // 是否处于受管开发服务启动模式
    @Getter
    @Setter
    private volatile BooleanSupplier sandboxEnabled; // 动态 OS 沙箱开关
    @Getter
    @Setter
    private volatile Supplier<SandboxMode> sandboxMode; // 动态沙箱模式（优先于布尔开关）

    RunCommandPlanner(PathValidator paths, boolean supportsTasks) {
        this.paths = paths;
        this.supportsTasks = supportsTasks;
    }

    void setReads(ReadGuard reads) {
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    // 合并动态沙箱模式、布尔开关与全局默认模式，显式 sandboxMode 优先级最高
    static SandboxMode resolveConfiguredSandboxMode(BooleanSupplier sandboxEnabled, Supplier<SandboxMode> sandboxMode) {
        SandboxMode mode = sandboxMode != null ? sandboxMode.get() : null;
        if (mode != null) {
            return mode;
        }
        mode = OsSandbox.currentMode();
        if (sandboxEnabled != null) {
            mode = sandboxEnabled.getAsBoolean() ? (mode.sandboxed() ? mode : SandboxMode.WORKSPACE_WRITE)
                : SandboxMode.DANGER_FULL_ACCESS;
        }
        return mode;
    }

    SandboxMode resolveConfiguredSandboxMode() {
        return resolveConfiguredSandboxMode(sandboxEnabled, sandboxMode);
    }

    // 判断本次命令能否按只读免审批放行
    boolean readOnly(Map<String, Object> args) {
        Preparation preparation = prepare(args, true);
        if (preparation.error() == null) {
            // 后台常驻进程与出沙箱命令一律不能视为只读放行
            return !preparation.prepared().background() && !preparation.prepared().unsandboxed()
                && preparation.prepared().readOnly();
        }
        // 仅 Windows 缺 PowerShell 等环境问题回退静态只读判定；策略已明确拒绝的命令放行到执行层直接报错
        if (preparation.error().contains("Windows 上执行命令需要 PowerShell")) {
            return !RunCommandArgs.requestedUnsandboxed(args)
                && RunCommandArgChecks.staticReadOnly(paths, ToolSupport.stringArg(args, "command"));
        }
        return true;
    }

    // 判断命令是否已被策略硬拦截（无需再弹窗审批，直接交给执行层返回错误）
    boolean hardBlocked(Map<String, Object> args) {
        Preparation preparation = prepare(args, true);
        return preparation.error() != null && !preparation.error().contains("Windows 上执行命令需要 PowerShell");
    }

    boolean confirm(Map<String, Object> args) {
        return confirmInfo(args) != null;
    }

    // 判断即使在自动审批模式下也必须弹窗请用户确认（高危命令或显式申请脱离沙箱）
    boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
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

    // 生成展示给用户的审批提示文案，命令内容先做脱敏，出沙箱场景额外说明“仅本条命令生效”
    String approvalDescription(Map<String, Object> args) {
        ConfirmInfo info = confirmInfo(args);
        if (info == null) {
            return null;
        }

        // 先脱敏原始命令，避免把命令里的 token/密钥原样印在审批弹窗里
        String raw = ToolSupport.stringArg(args, "command");
        String commandText = raw == null || raw.isBlank() ? "" : RunCommandOutputFormatter.redact(raw.strip());
        if (!info.isUnsandboxed()) {
            return commandText.isEmpty() ? info.getReason() : info.getReason() + "（命令：" + commandText + "）";
        }

        // 申请临时出沙箱时写明影响范围，提醒用户批准后也仅对这一条命令放开隔离
        StringBuilder out = new StringBuilder("申请临时脱离 OS 沙箱在宿主机执行（仅本条命令生效）\n");
        out.append("原因：").append(info.getReason());
        if (!commandText.isEmpty()) out.append("\n命令：").append(commandText);
        out.append("\n说明：点击允许后仅本条命令跳过 OS 沙箱在真机运行，后续命令仍自动恢复沙箱隔离；如不信任请拒绝。");
        return out.toString();
    }

    // 构造附带在审批记录里的结构化绑定元数据，供权限层精确核对“同意的就是这一条”
    Map<String, Object> approvalBinding(Map<String, Object> args) {
        ConfirmInfo info = confirmInfo(args);
        if (info == null) {
            return Map.of();
        }
        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("highRisk", true);
        if (info.isUnsandboxed()) {
            binding.put("unsandboxed", true);
            binding.put("sandboxMode", "unsandboxed_once");
            binding.put("escalationReason", Texts.oneLine(info.getReason(), 200));
        }
        return Map.copyOf(binding);
    }

    // 先解析原始工具参数再执行准备与校验
    Preparation prepare(Map<String, Object> args, boolean enforceScope) {
        RunCommandArgs parsed;
        try {
            parsed = RunCommandArgs.parse(args);
        } catch (IllegalArgumentException e) {
            return Preparation.error("ERROR: " + e.getMessage());
        }
        return prepare(parsed, enforceScope);
    }

    // 构建或复用同轮短 TTL 准备结果：同一次工具调用会被 readOnly/confirm/execute 连续查询，缓存能省掉重复解析 AST
    Preparation prepare(RunCommandArgs args, boolean enforceScope) {
        String raw = args.getCommand();
        if (raw == null) {
            return Preparation.error("ERROR: 缺少参数 command");
        }

        // 把参数、沙箱状态、读保护版本号和受保护端口哈希拼进缓存键，任一上下文变了就自动失效
        EffectiveSandbox effectiveSandbox = resolveEffectiveSandbox(RunCommandArgs.requestedUnsandboxed(args));
        boolean effectiveEnforceScope = enforceScope && paths.scope() != null;
        PrepCacheKey cacheKey = new PrepCacheKey(args, effectiveEnforceScope, effectiveSandbox,
            PilotNativeLibrary.isAvailable(), reads.revision(), OsSandbox.protectedLocalPorts().hashCode(),
            enforceDedicatedTools, managedServiceMode);
        long now = System.nanoTime();
        CachedPreparation cached = prepareCache.get(cacheKey);
        if (cached != null && now < cached.getExpiresAtNanos()) {
            return cached.getPreparation();
        }

        // 缓存未命中时重新计算；目录不存在这种瞬态错误不缓存，避免目录刚创建好就被旧缓存误杀
        computeCount.incrementAndGet();
        Preparation computed = RunCommandPlanBuilder.build(paths, supportsTasks, enforceDedicatedTools,
            managedServiceMode, args, raw, effectiveEnforceScope, effectiveSandbox.getMode(),
            effectiveSandbox.getTier());
        if (computed.error() != null && computed.error().contains("不是现有目录")) return computed;
        if (prepareCache.size() >= MAX_PREPARE_CACHE_ENTRIES) prepareCache.clear();
        prepareCache.put(cacheKey, new CachedPreparation(computed, System.nanoTime() + PREPARE_CACHE_TTL_NANOS));
        return computed;
    }

    /**
     * 为受管本地服务准备并校验命令，完整复用词法解析、策略、路径与工作区安全边界
     */
    Preparation prepareForService(String rawCommand, String workdir, boolean enforceScope) {
        // 先按受管服务规则组装后台命令参数，再复用完整准备与安全策略链路
        RunCommandArgs commandArgs;
        try {
            commandArgs = RunCommandArgs.forService(rawCommand, workdir);
        } catch (IllegalArgumentException e) {
            return Preparation.error("ERROR: " + e.getMessage());
        }
        Preparation prep = prepare(commandArgs, enforceScope);
        if (prep.error() != null) {
            return prep;
        }

        // manage_service 只负责起本地常驻服务，禁止借它偷偷跑需要出沙箱的宿主机安装命令
        if (prep.prepared().unsandboxed()) {
            return Preparation.error(
                "ERROR: manage_service 仅用于启动本地受管服务，不支持需要脱离 OS 沙箱的宿主机安装命令（" + prep.prepared().unsandboxedReason() + "）");
        }
        return prep;
    }

    // 提取需要用户确认的原因，出沙箱原因优先于普通高危确认原因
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

    // 综合单次出沙箱申请、用户沙箱配置与本机 OS 沙箱可用性，算出本次命令真正生效的隔离级别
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
}
