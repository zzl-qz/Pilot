package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.LocalInteraction;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.WritesFiles;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 基于权限档位与沙箱状态的标准策略门禁
 * <p>
 * 支持在运行期动态读取最新权限档位与沙箱开关，并将 {@link PermissionTier#classify} 计算出的三层安全边界
 * 附着到返回的 {@link PermissionResult} 上。
 */
public class PolicyPermissionGate implements PermissionGate {

    private static final BooleanSupplier SANDBOX_OFF = () -> false; // 默认关闭沙箱的占位提供器
    private static final Set<String> NON_DESTRUCTIVE_CONFIRM_TOOLS = Set.of("mcp_call", "mcp_tools", "hook_command"); // 需确认但默认不按破坏性升级的工具

    private final Supplier<PermissionMode> mode; // 运行期权限档位提供器
    private final BooleanSupplier sandboxEnabled; // 运行期 OS 沙箱开关提供器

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
        this.mode = Checks.isNotNull(mode, "权限档位提供器 mode 不能为空");
        this.sandboxEnabled = sandboxEnabled == null ? SANDBOX_OFF : sandboxEnabled;
    }

    /**
     * 综合当前权限档位、工具属性和三层安全边界，裁决本次调用是放行、拒绝还是弹审批
     */
    @Override
    public PermissionResult check(ToolCall call, Tool tool) {
        Map<String, Object> args = call == null ? null : call.args();
        String toolName = tool.name();
        boolean confirm = tool.confirm(args);
        boolean unsandboxed = isUnsandboxed(args);
        boolean outsideWorkspace = isOutsideWorkspace(args);
        boolean destructive = isDestructiveConfirm(toolName, args, confirm, unsandboxed);
        PermissionTier tier = PermissionTier.classify(toolName, args, sandboxEnabled(), destructive, unsandboxed,
                outsideWorkspace);

        // 1. 完全权限下仍显式要求确认且非硬拒绝的工具直接挂起审批
        if (mode() == PermissionMode.AUTO && tool.approvalRequiredEvenInAuto(args) && !tool.hardBlocked(args)) {
            return PermissionResult.ask("这项操作在完全权限下仍需明确确认", tier);
        }

        // 2. 工具自身标定为破坏性/需确认的操作按当前档位裁决
        if (confirm) {
            return switch (mode()) {
                case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
                case AUTO -> PermissionResult.allow(tier);
                default -> PermissionResult.ask("这项操作有破坏性，需要你确认后才执行", tier);
            };
        }

        // 3. 只读探查与确定会被工具层硬拒绝的命令直接放行到执行层，避免先弹审批卡再报错
        if (tool.readOnly(args)) {
            return PermissionResult.allow(tier);
        }

        // 4. 沙箱外不可逆操作除 AUTO（且无强制确认）外必须逐次人工确认
        if (tier == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            return switch (mode()) {
                case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
                case AUTO -> tool.approvalRequiredEvenInAuto(args) && !tool.hardBlocked(args)
                        ? PermissionResult.ask("这项不可逆操作仍需明确确认", tier)
                        : PermissionResult.allow(tier);
                default -> PermissionResult.ask("这项操作超出沙箱且不可逆，必须经人工确认后才执行", tier);
            };
        }

        // 5. 其余有副作用操作按档位裁决；AUTO_EDIT 直接放行文件写入与本地交互，命令仍逐次审批
        return switch (mode()) {
            case READ_ONLY -> PermissionResult.deny("READ_ONLY 模式禁止执行 " + toolName, tier);
            case ASK -> PermissionResult.ask("需要用户批准 " + toolName, tier);
            case AUTO_EDIT -> tool instanceof WritesFiles
                    || (tool instanceof LocalInteraction local && local.localInteraction(args))
                            ? PermissionResult.allow(tier)
                            : PermissionResult.ask("需要用户批准 " + toolName, tier);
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

    /**
     * 判断本次调用是否显式要求脱离 OS 沙箱执行
     */
    private static boolean isUnsandboxed(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(args.get("unsandboxed"))
                || "unsandboxed_once".equalsIgnoreCase(String.valueOf(args.getOrDefault("sandboxMode", "")));
    }

    /**
     * 判断本次调用是否触及工作区外部目录或外部站点
     */
    private static boolean isOutsideWorkspace(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(args.get("outsideWorkspace"))
                || Boolean.TRUE.equals(args.get("outside_workspace"))
                || Boolean.TRUE.equals(args.get("external"));
    }

    /**
     * 区分「需要确认但非破坏性」和「真正有破坏性」的 confirm 动作（比如浏览器仅上传/下载/清配置算破坏性）
     */
    private static boolean isDestructiveConfirm(String toolName, Map<String, Object> args, boolean confirm,
            boolean unsandboxed) {
        if (!confirm || unsandboxed) {
            return false;
        }
        String normalized = Copies.trimmed(toolName).toLowerCase(Locale.ROOT);
        if (NON_DESTRUCTIVE_CONFIRM_TOOLS.contains(normalized)) {
            return false;
        }
        if (!"browser".equals(normalized)) return true;
        if (args == null || args.isEmpty()) return false;
        String action = String.valueOf(args.getOrDefault("action", "")).strip().toLowerCase(Locale.ROOT);
        return "upload".equals(action) || "download".equals(action)
                || Boolean.TRUE.equals(args.get("allowProfileClear"));
    }
}
