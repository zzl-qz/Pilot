package com.pilot.core.permission;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.LocalInteraction;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.WritesFiles;

/**
 * 权限策略：默认全放行，与 Codex / OpenCode 的默认行为对齐——写入和命令不再逐个打断，
 * 工作区边界由 PathValidator 保证，文件改动由快照兜底可回滚。
 * <ul>
 *   <li>AUTO：在已注册工具范围内放行（默认），包括不可逆操作；完全权限需要用户显式确认风险</li>
 *   <li>AUTO_EDIT：写入直接生效，命令仍挂起审批</li>
 *   <li>ASK：只读放行，写入/命令挂起等待用户审批</li>
 *   <li>READ_ONLY：只读工具放行，写入/命令一律拒绝（相当于 Codex / OpenCode 的 plan 模式）</li>
 * </ul>
 *
 * <p>档位与沙箱状态都可在运行时切换：传入 {@link Supplier} / {@link BooleanSupplier} 时每次检查都读取最新值，
 * 并通过 {@link PermissionTier#classify} 将三层安全边界附着到 {@link PermissionResult}。
 */
public final class PolicyPermissionGate implements PermissionGate {
    private static final BooleanSupplier SANDBOX_OFF = () -> false;

    private final Supplier<PermissionMode> mode;
    private final BooleanSupplier sandboxEnabled;

    public PolicyPermissionGate(PermissionMode mode) {
        this(mode, SANDBOX_OFF);
    }

    public PolicyPermissionGate(PermissionMode mode, BooleanSupplier sandboxEnabled) {
        PermissionMode fixed = mode == null ? PermissionMode.AUTO : mode;
        this.mode = () -> fixed;
        this.sandboxEnabled = sandboxEnabled == null ? SANDBOX_OFF : sandboxEnabled;
    }

    public PolicyPermissionGate(Supplier<PermissionMode> mode) {
        this(mode, SANDBOX_OFF);
    }

    public PolicyPermissionGate(Supplier<PermissionMode> mode, BooleanSupplier sandboxEnabled) {
        this.mode = Objects.requireNonNull(mode, "mode supplier must not be null");
        this.sandboxEnabled = sandboxEnabled == null ? SANDBOX_OFF : sandboxEnabled;
    }

    @Override
    public PermissionResult check(ToolCall call, Tool tool) {
        Map<String, Object> args = call == null ? null : call.args();
        String toolName = tool.name();
        boolean confirm = tool.confirm(args);
        boolean unsandboxed = isUnsandboxed(args);
        boolean outsideWorkspace = isOutsideWorkspace(args);
        boolean destructive = isDestructiveConfirm(toolName, args, confirm, unsandboxed);
        PermissionTier tier =
            PermissionTier.classify(toolName, args, sandboxEnabled(), destructive, unsandboxed, outsideWorkspace);

        if (mode() == PermissionMode.AUTO && tool.approvalRequiredEvenInAuto(args) && !tool.hardBlocked(args)) {
            return PermissionResult.ask("这项操作在完全权限下仍需明确确认", tier);
        }
        if (confirm) {
            return switch (mode()) {
                case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
                case AUTO -> PermissionResult.allow(tier);
                default -> PermissionResult.ask("这项操作有破坏性，需要你确认后才执行", tier);
            };
        }
        // 只读探查与确定会被工具层硬拒绝的命令（readOnly=true 且 confirm=false）直接放行到执行层，避免先弹审批卡再报错。
        if (tool.readOnly(args)) {
            return PermissionResult.allow(tier);
        }
        if (tier == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            return switch (mode()) {
                case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
                case AUTO -> tool.approvalRequiredEvenInAuto(args) && !tool.hardBlocked(args)
                    ? PermissionResult.ask("这项不可逆操作仍需明确确认", tier) : PermissionResult.allow(tier);
                default -> PermissionResult.ask("这项操作超出沙箱且不可逆，必须经人工确认后才执行", tier);
            };
        }
        return switch (mode()) {
            case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
            case ASK -> PermissionResult.ask("需要用户批准 " + toolName, tier);
            // 文件写入像 Codex 那样直接改，命令仍逐次确认：命令的副作用不能被快照回滚
            case AUTO_EDIT ->
                tool instanceof WritesFiles || tool instanceof LocalInteraction local && local.localInteraction(args)
                    ? PermissionResult.allow(tier) : PermissionResult.ask("需要用户批准 " + toolName, tier);
            case AUTO -> PermissionResult.allow(tier);
        };
    }

    public PermissionMode mode() {
        PermissionMode current = mode.get();
        return current == null ? PermissionMode.AUTO : current;
    }

    @Override
    public boolean fullyPermissive() {
        return mode() == PermissionMode.AUTO;
    }

    public boolean sandboxEnabled() {
        return sandboxEnabled.getAsBoolean();
    }

    @Override
    public boolean supportsParallelPrecheck() {
        return true;
    }

    private static boolean isUnsandboxed(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(args.get("unsandboxed"))
            || "unsandboxed_once".equalsIgnoreCase(String.valueOf(args.getOrDefault("sandboxMode", "")));
    }

    private static boolean isOutsideWorkspace(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(args.get("outsideWorkspace")) || Boolean.TRUE.equals(args.get("outside_workspace"))
            || Boolean.TRUE.equals(args.get("external"));
    }

    private static boolean isDestructiveConfirm(String toolName, Map<String, Object> args, boolean confirm,
        boolean unsandboxed) {
        if (!confirm || unsandboxed) {
            return false;
        }
        String normalized = toolName == null ? "" : toolName.strip().toLowerCase(Locale.ROOT);
        if ("mcp_call".equals(normalized) || "mcp_tools".equals(normalized) || "hook_command".equals(normalized)) {
            return false;
        }
        if ("browser".equals(normalized)) {
            if (args == null || args.isEmpty()) {
                return false;
            }
            String action = String.valueOf(args.getOrDefault("action", "")).strip().toLowerCase(Locale.ROOT);
            return "upload".equals(action) || "download".equals(action)
                || Boolean.TRUE.equals(args.get("allowProfileClear"));
        }
        return true;
    }
}
