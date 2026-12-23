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

    boolean readOnly(Map<String, Object> args) {
        Preparation preparation = prepare(args, true);
        if (preparation.error() != null) {
            // 仅 Windows 缺 PowerShell 等环境问题回退静态只读判定；策略已明确拒绝的命令放行到执行层直接报错
            if (preparation.error().contains("Windows 上执行命令需要 PowerShell")) {
                return !RunCommandArgs.requestedUnsandboxed(args)
                    && RunCommandArgChecks.staticReadOnly(paths, ToolSupport.stringArg(args, "command"));
            }
            return true;
        }
        // 后台常驻进程与出沙箱命令一律不能视为只读放行
        return !preparation.prepared().background() && !preparation.prepared().unsandboxed()
            && preparation.prepared().readOnly();
    }

    boolean hardBlocked(Map<String, Object> args) {
        Preparation preparation = prepare(args, true);
        return preparation.error() != null && !preparation.error().contains("Windows 上执行命令需要 PowerShell");
    }

    boolean confirm(Map<String, Object> args) {
        return confirmInfo(args) != null;
    }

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

    String approvalDescription(Map<String, Object> args) {
        ConfirmInfo info = confirmInfo(args);
        if (info == null) {
            return null;
        }
        String raw = ToolSupport.stringArg(args, "command");
        String commandText = raw == null || raw.isBlank() ? "" : RunCommandOutputFormatter.redact(raw.strip());
        if (info.isUnsandboxed()) {
            StringBuilder out = new StringBuilder("申请临时脱离 OS 沙箱在宿主机执行（仅本条命令生效）\n");
            out.append("原因：").append(info.getReason());
            if (!commandText.isEmpty()) {
                out.append("\n命令：").append(commandText);
            }
            out.append("\n说明：点击允许后仅本条命令跳过 OS 沙箱在真机运行，后续命令仍自动恢复沙箱隔离；如不信任请拒绝。");
            return out.toString();
        }
        return commandText.isEmpty() ? info.getReason() : info.getReason() + "（命令：" + commandText + "）";
    }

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

    Preparation prepare(Map<String, Object> args, boolean enforceScope) {
        RunCommandArgs parsed;
        try {
            parsed = RunCommandArgs.parse(args);
        } catch (IllegalArgumentException e) {
            return Preparation.error("ERROR: " + e.getMessage());
        }
        return prepare(parsed, enforceScope);
    }

    Preparation prepare(RunCommandArgs args, boolean enforceScope) {
        String raw = args.getCommand();
        if (raw == null) {
            return Preparation.error("ERROR: 缺少参数 command");
        }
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

        computeCount.incrementAndGet();
        Preparation computed = RunCommandPlanBuilder.build(paths, supportsTasks, enforceDedicatedTools,
            managedServiceMode, args, raw, effectiveEnforceScope, effectiveSandbox.getMode(),
            effectiveSandbox.getTier());
        if (computed.error() == null || !computed.error().contains("不是现有目录")) {
            if (prepareCache.size() >= MAX_PREPARE_CACHE_ENTRIES) {
                prepareCache.clear();
            }
            prepareCache.put(cacheKey, new CachedPreparation(computed, System.nanoTime() + PREPARE_CACHE_TTL_NANOS));
        }
        return computed;
    }

    /**
     * 为受管本地服务准备并校验命令，完整复用词法解析、策略、路径与工作区安全边界
     */
    Preparation prepareForService(String rawCommand, String workdir, boolean enforceScope) {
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
        if (prep.prepared().unsandboxed()) {
            return Preparation.error(
                "ERROR: manage_service 仅用于启动本地受管服务，不支持需要脱离 OS 沙箱的宿主机安装命令（" + prep.prepared().unsandboxedReason() + "）");
        }
        return prep;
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
