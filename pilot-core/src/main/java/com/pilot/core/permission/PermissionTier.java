package com.pilot.core.permission;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 权限安全三层模型：区分「沙箱内可回滚 / 沙箱外可逆 / 沙箱外不可逆」，
 * 供策略门禁与审批卡片明确标示影响边界。
 */
public enum PermissionTier {
    /** 沙箱或工作区内且可回滚的本地操作。 */
    IN_SANDBOX("沙箱内", "仅影响当前工作区或受控沙箱，可通过快照/Git 回滚", true),

    /** 越出工作区/沙箱边界，但本地影响可逆（如读写外部工作目录或本机可逆状态）。 */
    OUT_OF_SANDBOX_REVERSIBLE("沙箱外 · 可逆", "已超出当前沙箱边界，但操作影响仍可人工撤回或清理", true),

    /** 越出沙箱边界且不可逆（破坏性删除、远端推送/发布、外部网络变更或敏感系统操作）。 */
    OUT_OF_SANDBOX_IRREVERSIBLE("沙箱外 · 不可逆", "超出沙箱且不可自动回滚，必须逐次人工确认（禁止批量或永久放行）", false);

    private static final Set<String> IRREVERSIBLE_TOOLS = Set.of("git_push", "publish_release", "send_webhook");
    private static final Set<String> NETWORK_OR_REMOTE_TOOLS = Set.of("web_fetch", "browser", "mcp_call", "mcp_tools");

    private final String label;
    private final String reversibilityNote;
    private final boolean allowsBatchOrAutoAllow;

    PermissionTier(String label, String reversibilityNote, boolean allowsBatchOrAutoAllow) {
        this.label = label;
        this.reversibilityNote = reversibilityNote;
        this.allowsBatchOrAutoAllow = allowsBatchOrAutoAllow;
    }

    public String label() {
        return label;
    }

    public String reversibilityNote() {
        return reversibilityNote;
    }

    public boolean allowsBatchOrAutoAllow() {
        return allowsBatchOrAutoAllow;
    }

    /** 统一判定某次工具调用落入哪一层安全边界。 */
    public static PermissionTier classify(String toolName, Map<String, Object> args, boolean sandboxEnabled,
        boolean destructive, boolean unsandboxed, boolean outsideWorkspace) {
        String normalized = toolName == null ? "" : toolName.strip().toLowerCase(Locale.ROOT);
        if (destructive || IRREVERSIBLE_TOOLS.contains(normalized)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if (hasIrreversibleArg(normalized, args)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if (unsandboxed || outsideWorkspace || NETWORK_OR_REMOTE_TOOLS.contains(normalized)) {
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        if (!sandboxEnabled && "run_command".equals(normalized)) {
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        return IN_SANDBOX;
    }

    private static boolean hasIrreversibleArg(String toolName, Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return false;
        }
        if ("run_command".equals(toolName)) {
            String command = String.valueOf(args.getOrDefault("command", ""));
            if (hasIrreversibleCommandText(command)) {
                return true;
            }
        }
        if ("browser".equals(toolName)) {
            String action = String.valueOf(args.getOrDefault("action", "")).toLowerCase(Locale.ROOT);
            boolean external =
                Boolean.TRUE.equals(args.get("external")) || Boolean.TRUE.equals(args.get("approvedExternal"));
            if (external
                && Set.of("click", "fill", "fill_form", "submit", "upload", "fetch", "script").contains(action)) {
                return true;
            }
        }
        return false;
    }

    /** 检查命令文本是否命中不可逆破坏/外发/发布特征（与规则校验共享同一真源）。 */
    public static boolean hasIrreversibleCommandText(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return false;
        }
        String command = rawCommand.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return command.contains("git push") || command.contains("rm -rf") || command.contains("rm -fr")
            || command.contains("npm publish") || command.contains("pnpm publish") || command.contains("yarn publish")
            || command.contains("bun publish") || command.contains("cargo publish") || command.contains("mvn deploy")
            || command.contains("curl -x post") || command.contains("curl -x delete") || command.contains("drop table")
            || command.contains("drop database") || command.contains("truncate table")
            || command.contains("reset --hard") || command.contains("git clean -f")
            || command.contains("git clean -fd");
    }

    /**
     * 判定某条放行规则（工具名 + 匹配模式）所属的安全层级，供永久放行与会话临时允许入口统一拦截不可逆目标。
     */
    public static PermissionTier classifyRule(String toolName, String pattern) {
        String normalizedTool = toolName == null ? "" : toolName.strip().toLowerCase(Locale.ROOT);
        String cleanPattern = pattern == null ? "" : pattern.strip();
        if (normalizedTool.isEmpty() || "*".equals(normalizedTool) || IRREVERSIBLE_TOOLS.contains(normalizedTool)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if ("run_command".equals(normalizedTool)) {
            if (cleanPattern.isEmpty() || "*".equals(cleanPattern) || ":*".equals(cleanPattern)) {
                return OUT_OF_SANDBOX_IRREVERSIBLE;
            }
            String probe = cleanPattern.endsWith(":*") ? cleanPattern.substring(0, cleanPattern.length() - 2).strip()
                : cleanPattern;
            return hasIrreversibleCommandText(probe) ? OUT_OF_SANDBOX_IRREVERSIBLE : OUT_OF_SANDBOX_REVERSIBLE;
        }
        if ("browser".equals(normalizedTool)) {
            String lower = cleanPattern.toLowerCase(Locale.ROOT);
            if (lower.startsWith("upload:") || "upload".equals(lower) || lower.startsWith("download:")
                || "download".equals(lower)) {
                return OUT_OF_SANDBOX_IRREVERSIBLE;
            }
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        if (!cleanPattern.isEmpty() && SensitiveFileGuard.isSensitivePath(cleanPattern)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if (NETWORK_OR_REMOTE_TOOLS.contains(normalizedTool)) {
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        return IN_SANDBOX;
    }

    /** 解析 {@code tool} 或 {@code tool(pattern)} 规则文本并判定其所属安全层级。 */
    public static PermissionTier classifyRule(String rawRule) {
        String text = rawRule == null ? "" : rawRule.strip();
        if (text.isEmpty()) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        int open = text.indexOf('(');
        if (open < 0 || !text.endsWith(")")) {
            return classifyRule(text, "");
        }
        String tool = text.substring(0, open).strip();
        String pattern = text.substring(open + 1, text.length() - 1).strip();
        return classifyRule(tool, pattern);
    }

    public static PermissionTier parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PermissionTier.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
