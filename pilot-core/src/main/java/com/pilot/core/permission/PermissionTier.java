package com.pilot.core.permission;

import com.pilot.kit.util.Copies;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 权限安全三层模型：区分「沙箱内可回滚 / 沙箱外可逆 / 沙箱外不可逆」
 * <p>
 * 供策略门禁与审批卡片明确标示操作影响边界，并统一拦截针对不可逆目标的永久或批量放行。
 */
public enum PermissionTier {

    /** 沙箱或工作区内且可回滚的本地操作 */
    IN_SANDBOX("沙箱内", "仅影响当前工作区或受控沙箱，可通过快照/Git 回滚", true),

    /** 越出工作区/沙箱边界，但本地影响可逆（如读写外部工作目录或本机可逆状态） */
    OUT_OF_SANDBOX_REVERSIBLE("沙箱外 · 可逆", "已超出当前沙箱边界，但操作影响仍可人工撤回或清理", true),

    /** 越出沙箱边界且不可逆（破坏性删除、远端推送/发布、外部网络变更或敏感系统操作） */
    OUT_OF_SANDBOX_IRREVERSIBLE("沙箱外 · 不可逆", "超出沙箱且不可自动回滚，必须逐次人工确认（禁止批量或永久放行）", false);

    private static final Set<String> IRREVERSIBLE_TOOLS = Set.of("git_push", "publish_release", "send_webhook"); // 天生不可逆工具集
    private static final Set<String> NETWORK_OR_REMOTE_TOOLS = Set.of("web_fetch", "browser", "mcp_call", "mcp_tools"); // 外部网络或远端工具集
    private static final Set<String> IRREVERSIBLE_BROWSER_ACTIONS = Set.of(
            "click", "fill", "fill_form", "submit", "upload", "fetch", "script"); // 外部站点下视为不可逆的浏览器动作
    private static final List<String> IRREVERSIBLE_COMMAND_MARKERS = List.of(
            "git push", "rm -rf", "rm -fr", "npm publish", "pnpm publish", "yarn publish",
            "bun publish", "cargo publish", "mvn deploy", "curl -x post", "curl -x delete",
            "drop table", "drop database", "truncate table", "reset --hard",
            "git clean -f", "git clean -fd"); // 命令文本中的不可逆破坏/发布特征
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 压缩连续空白以统一匹配

    private final String label; // 界面展示标签
    private final String reversibilityNote; // 可逆性与边界说明
    private final boolean allowsBatchOrAutoAllow; // 是否允许批量或永久放行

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

    /**
     * 审批卡要告诉用户，这次操作影响到哪里，出了问题能不能撤回。
     */
    public static PermissionTier classify(String toolName, Map<String, Object> args, boolean sandboxEnabled,
            boolean destructive, boolean unsandboxed, boolean outsideWorkspace) {
        String normalized = Copies.trimmed(toolName).toLowerCase(Locale.ROOT);
        // 先看不可撤回的影响。比如执行 git push，回滚本地文件也撤不回已经推到远端的提交
        if (destructive || IRREVERSIBLE_TOOLS.contains(normalized)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if (hasIrreversibleArg(normalized, args)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }

        // 能撤回也不代表只影响工作区，尤其是没开沙箱时执行的命令
        if (unsandboxed || outsideWorkspace || NETWORK_OR_REMOTE_TOOLS.contains(normalized)) {
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        if (!sandboxEnabled && "run_command".equals(normalized)) {
            return OUT_OF_SANDBOX_REVERSIBLE;
        }
        return IN_SANDBOX;
    }

    /**
     * 实际执行命令和保存放行规则时，都按同一份清单检查命令文本。
     */
    public static boolean hasIrreversibleCommandText(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return false;
        }
        String command = WHITESPACE.matcher(rawCommand.strip().toLowerCase(Locale.ROOT)).replaceAll(" ");
        for (String marker : IRREVERSIBLE_COMMAND_MARKERS) {
            if (command.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 保存放行规则时还不知道下次会传什么参数，要按这条规则可能放过的操作来判断。
     */
    public static PermissionTier classifyRule(String toolName, String pattern) {
        String normalizedTool = Copies.trimmed(toolName).toLowerCase(Locale.ROOT);
        String cleanPattern = Copies.trimmed(pattern);
        // 允许所有工具也就允许了发布和推送，不能把通配符当成普通工具名
        if (normalizedTool.isEmpty() || "*".equals(normalizedTool) || IRREVERSIBLE_TOOLS.contains(normalizedTool)) {
            return OUT_OF_SANDBOX_IRREVERSIBLE;
        }
        if ("run_command".equals(normalizedTool)) {
            // 整条命令都没限制时先拦下。指定了前缀的规则，去掉末尾的 :* 再检查命令本身
            if (cleanPattern.isEmpty() || "*".equals(cleanPattern) || ":*".equals(cleanPattern)) {
                return OUT_OF_SANDBOX_IRREVERSIBLE;
            }
            String probe = cleanPattern.endsWith(":*")
                    ? cleanPattern.substring(0, cleanPattern.length() - 2).strip()
                    : cleanPattern;
            return hasIrreversibleCommandText(probe) ? OUT_OF_SANDBOX_IRREVERSIBLE : OUT_OF_SANDBOX_REVERSIBLE;
        }

        // 上传和下载会在站点和本机之间传文件，不能沿用普通浏览操作的放行范围
        if ("browser".equals(normalizedTool)) {
            String lower = cleanPattern.toLowerCase(Locale.ROOT);
            if (lower.startsWith("upload:") || "upload".equals(lower)
                    || lower.startsWith("download:") || "download".equals(lower)) {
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

    /**
     * 解析 {@code tool} 或 {@code tool(pattern)} 规则文本并判定其所属安全层级
     */
    public static PermissionTier classifyRule(String rawRule) {
        String text = Copies.trimmed(rawRule);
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

    /**
     * 大小写不敏感地解析安全层级名称，非法或空白返回 null
     */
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

    /**
     * 检查命令或外网浏览器参数本身是否带有不可逆操作（如 git push、外站提交表单/上传）
     */
    private static boolean hasIrreversibleArg(String toolName, Map<String, Object> args) {
        if (args == null || args.isEmpty()) return false;
        if ("run_command".equals(toolName)) {
            return hasIrreversibleCommandText(String.valueOf(args.getOrDefault("command", "")));
        }
        if (!"browser".equals(toolName)) return false;
        String action = String.valueOf(args.getOrDefault("action", "")).toLowerCase(Locale.ROOT);
        boolean external = Boolean.TRUE.equals(args.get("external"))
                || Boolean.TRUE.equals(args.get("approvedExternal"));
        return external && IRREVERSIBLE_BROWSER_ACTIONS.contains(action);
    }
}
