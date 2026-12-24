package com.pilot.server.agent;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.NativeCapability;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Tool;
import com.pilot.kit.util.Checks;
import com.pilot.server.agent.AgentRunPreparation.ExecutionToolsContext;
import com.pilot.server.browser.BrowserDomainTrustStore;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.permission.SessionPermissionMemory;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.tool.WorkspaceToolFactory;

/**
 * 这次调用能不能做、要不要问用户、在哪种沙箱里跑，要结合会话权限和项目规则判断。
 */
class AgentRunPrepPermissions {

    private final WorkspaceToolFactory toolFactory; // 工作区路径解析工厂
    private final AgentProperties properties; // 全局默认权限配置
    private volatile PermissionSettings permissionSettings; // 在线权限模式与沙箱设置
    private volatile EffectivePermissionResolver effectivePermissions; // 会话与项目安全预设解析器
    private volatile SessionPermissionMemory sessionPermissionMemory; // 会话级临时允许记忆
    private volatile BrowserDomainTrustStore browserDomainTrust; // 会话级浏览器域名白名单

    AgentRunPrepPermissions(WorkspaceToolFactory toolFactory, AgentProperties properties) {
        this.toolFactory = Checks.isNotNull(toolFactory, "toolFactory 不能为空");
        this.properties = properties;
    }

    void setPermissionSettings(PermissionSettings permissionSettings) {
        this.permissionSettings = permissionSettings;
    }

    void setPermissionExtensions(EffectivePermissionResolver effectivePermissions,
        SessionPermissionMemory sessionPermissionMemory) {
        this.effectivePermissions = effectivePermissions;
        this.sessionPermissionMemory = sessionPermissionMemory;
    }

    void setBrowserDomainTrust(BrowserDomainTrustStore browserDomainTrust) {
        this.browserDomainTrust = browserDomainTrust;
    }

    /** 设置页还没接入时，沿用启动配置里的权限。 */
    PermissionMode effectivePermissionMode() {
        PermissionSettings settings = this.permissionSettings;
        return settings != null ? settings.mode() : properties.permissionMode();
    }

    /** 先看当前会话有没有自己的权限设置。 */
    PermissionMode effectivePermissionMode(String sessionId) {
        EffectivePermissionResolver resolver = this.effectivePermissions;
        if (resolver != null && sessionId != null && !sessionId.isBlank()) {
            return resolver.resolveMode(sessionId);
        }
        return effectivePermissionMode();
    }

    /** 等命令真正要跑时再查开关，运行中途切换沙箱也能生效。 */
    BooleanSupplier sandboxEnabledSupplier(String sessionId) {
        return () -> {
            EffectivePermissionResolver resolver = this.effectivePermissions;
            if (resolver != null && sessionId != null && !sessionId.isBlank()) {
                return resolver.resolve(sessionId).sandboxEnabled();
            }
            PermissionSettings settings = this.permissionSettings;
            return settings != null ? settings.sandboxEnabled() : OsSandbox.isSandboxEnabled();
        };
    }

    /** 和沙箱开关一样，每次执行都重新取当前会话的模式。 */
    Supplier<SandboxMode> sandboxModeSupplier(String sessionId) {
        return () -> {
            EffectivePermissionResolver resolver = this.effectivePermissions;
            if (resolver != null && sessionId != null && !sessionId.isBlank()) {
                return resolver.resolve(sessionId).sandboxMode();
            }
            return OsSandbox.currentMode();
        };
    }

    /** 目标验收与浏览器审批沿用本次运行的权限覆盖，普通会话每次按当前设置解析。 */
    PermissionMode executionPermissionMode(ExecutionToolsContext ctx) {
        if (ctx.prepared().planMode() || ctx.prepared().review().active()) {
            return PermissionMode.READ_ONLY;
        }
        var task = ctx.executionTask();
        if (ctx.unattended() && task != null && task.automation() != null && task.automation().fullAccess()) {
            return PermissionMode.AUTO;
        }
        return effectivePermissionMode(ctx.sessionId());
    }

    /** 先确定这次运行的权限，再叠加项目自己的规则。 */
    PermissionGate sessionPermissionGate(String sessionId, boolean planMode, boolean unattendedFullAccess,
        PermissionGate fallbackGate, Path workspace) {
        PermissionGate base;
        EffectivePermissionResolver resolver = this.effectivePermissions;
        // 计划阶段始终只读，即使无人值守任务已经拿到自动执行权限。
        if (resolver != null && sessionId != null && !sessionId.isBlank()) {
            PermissionMode explicitMode =
                planMode ? PermissionMode.READ_ONLY : (unattendedFullAccess ? PermissionMode.AUTO : null);
            base = resolver.gateForSession(sessionId, explicitMode, null);
        } else if (planMode) {
            base = new PolicyPermissionGate(PermissionMode.READ_ONLY);
        } else if (unattendedFullAccess) {
            base = new PolicyPermissionGate(PermissionMode.AUTO);
        } else {
            base = fallbackGate;
        }
        // 不论权限取自哪里，最后都要检查工作区规则。
        return withWorkspaceRules(base, workspace, sessionId);
    }

    /** 工作区可以收紧权限，不能把已经禁止的操作放行。 */
    PermissionGate withWorkspaceRules(PermissionGate base, Path workspace, String sessionId) {
        Supplier<PermissionRules> rules = PermissionRuleStore.cachedRules(workspace);
        SessionPermissionMemory memory = this.sessionPermissionMemory;
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                var baseline = base.check(call, tool);
                if (baseline.decision() == PermissionDecision.DENY) {
                    return baseline;
                }
                var ruled = rules.get().evaluate(call);
                if (ruled != null) {
                    // 工作区宽泛 allow 规则绝不能绕过 SensitiveFileGuard / CommandRiskGuard / 不可逆三层门禁
                    boolean blockedBySafety =
                        ruled.decision() == PermissionDecision.ALLOW && ((tool != null && tool.confirm(call.args()))
                            || (baseline.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE
                                && (tool == null || !tool.readOnly(call.args()))));
                    if (blockedBySafety) {
                        return baseline.decision() == PermissionDecision.ASK ? baseline
                            : PermissionResult.ask("本次操作命中敏感或不可逆门禁，工作区 allow 规则不能替代人工确认", baseline.tier());
                    }
                    return ruled.withTier(baseline.tier());
                }
                // 只有这类操作允许批量授权，才能复用用户之前在本会话的选择。
                if (baseline.decision() == PermissionDecision.ASK && memory != null && sessionId != null
                    && !sessionId.isBlank() && baseline.tier().allowsBatchOrAutoAllow()
                    && (tool == null || !tool.confirm(call.args())) && memory.isAllowed(sessionId, call)) {
                    return PermissionResult.allow(baseline.tier());
                }
                return baseline;
            }

            @Override
            public boolean supportsParallelPrecheck() {
                return base.supportsParallelPrecheck();
            }

            @Override
            public boolean fullyPermissive() {
                return base.fullyPermissive();
            }
        };
    }

    /** 每次请求前重看工作区规则，运行期间也可能新增限制。 */
    Supplier<Set<NativeCapability>> nativeToolPolicy(String workspace) {
        var rules = PermissionRuleStore.cachedRules(toolFactory.resolve(workspace));
        return () -> permittedNativeTools(rules.get());
    }

    /** 需要本地审批的工具不能交给模型提供方直接执行。 */
    static Set<NativeCapability> permittedNativeTools(PermissionRules rules) {
        var permitted = EnumSet.allOf(NativeCapability.class);
        permitted.removeIf(capability -> rules.requiresLocalGate(capability.toolName()));
        return Set.copyOf(permitted);
    }

    /** Goal 或 AUTO 自主模式且非只读会话时开启本地回环自治围栏；外网/登录/支付/敏感文件/CDP 硬边界由 BrowserTool 强制保留。 */
    boolean autonomousLocalBrowserFenceEnabled(ExecutionToolsContext ctx) {
        PermissionMode mode = executionPermissionMode(ctx);
        if (mode == PermissionMode.READ_ONLY) {
            return false;
        }
        boolean persistedGoal = ctx.executionTask() != null && ctx.executionTask().execution() != null
            && ExecutionMode.GOAL.is(ctx.executionTask().execution().mode());
        return mode == PermissionMode.AUTO || ctx.prepared().goalMode().active() || persistedGoal;
    }

    /** 本会话信任过的域名先放行，其余再看项目配置。 */
    boolean isBrowserDomainAllowed(String sessionId, Supplier<PermissionRules> rules, String host) {
        BrowserDomainTrustStore trust = this.browserDomainTrust;
        if (trust != null && trust.isDomainAllowed(sessionId, host)) {
            return true;
        }
        return rules != null && rules.get().allowsBrowserDomain(host);
    }
}
