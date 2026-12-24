package com.pilot.server.permission;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.stereotype.Component;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.tool.Tool;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 会话级临时允许记忆（线程安全内存存储）：按 sessionId 记录当前会话内临时放行的工具、命令前缀或目录模式，
 * 随会话结束或 {@link #forget(String)} 清理，绝不落盘，且严格拒绝记录不可逆操作。
 */
@Component
public class SessionPermissionMemory {

    @Getter
    private static class SessionEntry {
        private final List<String> rules; // 规范化后的会话临时允许规则列表
        private final PermissionRules compiled; // 已编译的会话临时允许规则集

        private SessionEntry(List<String> rules, PermissionRules compiled) {
            this.rules = rules;
            this.compiled = compiled;
        }
    }

    @Getter
    private static class NormalizedSpec {
        private final String tool; // 规范化后的工具名
        private final String pattern; // 规范化后的匹配模式
        private final String rule; // 组合后的完整规则文本

        private NormalizedSpec(String tool, String pattern, String rule) {
            this.tool = tool;
            this.pattern = pattern;
            this.rule = rule;
        }
    }

    private final ConcurrentMap<String, SessionEntry> sessions = new ConcurrentHashMap<>(); // 会话 ID 到临时允许规则的映射

    /** 记录某会话的临时放行规则，返回规范化后的规则文本。 */
    public String remember(String sessionId, String tool, String pattern) {
        return remember(sessionId, tool, pattern, null);
    }

    /** 记录某会话的临时放行规则，同时校验显式传入与规则推导出的安全层级。 */
    public String remember(String sessionId, String tool, String pattern, PermissionTier explicitTier) {
        String cleanSessionId = Checks.isNotBlank(sessionId, "sessionId 不能为空");
        NormalizedSpec spec = normalize(tool, pattern);
        // 调用方给的风险等级和规则本身的风险都要检查，任一不允许就不能记住。
        Checks.isTrue(explicitTier == null || explicitTier.allowsBatchOrAutoAllow(),
            "沙箱外不可逆操作（" + (explicitTier == null ? "" : explicitTier.label()) + "）禁止写入会话级临时允许记忆：" + spec.getRule());
        PermissionTier classified = PermissionTier.classifyRule(spec.getTool(), spec.getPattern());
        Checks.isTrue(classified.allowsBatchOrAutoAllow(),
            "沙箱外不可逆操作（" + classified.label() + "）禁止写入会话级临时允许记忆：" + spec.getRule());

        // 同一会话可能同时批准多项，合并后把规则文本和可执行的判断一起换掉。
        sessions.compute(cleanSessionId, (ignored, existing) -> {
            List<String> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing.getRules());
            if (!next.contains(spec.getRule())) {
                next.add(spec.getRule());
            }
            List<String> immutable = List.copyOf(next);
            return new SessionEntry(immutable, PermissionRules.allowOnly(immutable));
        });
        return spec.getRule();
    }

    /** 检查某次工具调用是否命中该会话的临时允许记忆；不可逆调用永远返回 false。 */
    public boolean isAllowed(String sessionId, ToolCall call) {
        if (sessionId == null || sessionId.isBlank() || call == null) {
            return false;
        }
        SessionEntry entry = sessions.get(sessionId.strip());
        if (entry == null) {
            return false;
        }
        // 先看这次实际参数的风险，之前记住的宽泛规则不能跳过逐次确认。
        PermissionTier callTier = PermissionTier.classify(call.name(), call.args(), true, false, false, false);
        if (!callTier.allowsBatchOrAutoAllow()) {
            return false;
        }
        PermissionResult evaluated = entry.getCompiled().evaluate(call);
        return evaluated != null && evaluated.decision() == PermissionDecision.ALLOW;
    }

    /** 将会话级临时允许记忆叠加到基础 {@link PermissionGate} 上；仅对非不可逆、非 confirm 的 ASK 生效，绝不覆盖 DENY。 */
    public PermissionGate wrap(PermissionGate base, String sessionId) {
        Checks.isNotNull(base, "base 权限门禁不能为空");
        if (sessionId == null || sessionId.isBlank()) {
            return base;
        }
        String cleanSessionId = sessionId.strip();
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                // 只有本来要询问的操作才查临时授权，明确拒绝的不能在这里改成允许。
                PermissionResult baseline = base.check(call, tool);
                if (baseline.decision() != PermissionDecision.ASK) {
                    return baseline;
                }
                if (!baseline.tier().allowsBatchOrAutoAllow()) {
                    return baseline;
                }
                // 工具自己要求确认时，仍然得让用户做决定。
                if (tool != null && tool.confirm(call == null ? null : call.args())) {
                    return baseline;
                }
                return isAllowed(cleanSessionId, call) ? PermissionResult.allow(baseline.tier()) : baseline;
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

    /** 查询某会话当前记录的全部临时允许规则（只读快照）。 */
    public List<String> list(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        SessionEntry entry = sessions.get(sessionId.strip());
        return entry == null ? List.of() : entry.getRules();
    }

    /** 清理某会话的全部临时允许记忆（会话结束或删除时调用）。 */
    public void forget(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        sessions.remove(sessionId.strip());
    }

    /** 清理全部会话记忆（主要用于测试重置）。 */
    public void clear() {
        sessions.clear();
    }

    /** 把分开填写和写成一行的授权条件整理成同一种规则。 */
    private static NormalizedSpec normalize(String rawTool, String rawPattern) {
        String tool = Checks.isNotBlank(rawTool, "tool 不能为空");
        String pattern = rawPattern == null ? "" : rawPattern.strip();
        // 兼容未拆分入参：从 tool(pattern) 形式提取内嵌模式
        int open = pattern.isEmpty() ? tool.indexOf('(') : -1;
        if (open > 0 && tool.endsWith(")")) {
            pattern = tool.substring(open + 1, tool.length() - 1).strip();
            tool = tool.substring(0, open).strip();
        }
        Checks.isTrue(!tool.isEmpty(), "tool 不能为空");
        String lowerTool = tool.toLowerCase(Locale.ROOT);
        // 命令前缀和文件目录的匹配方式不同，不能一律在末尾加同一个通配符。
        if (ToolNames.RUN_COMMAND.equals(lowerTool) && !pattern.isEmpty()) {
            Checks.isTrue(!hasCompoundShellControl(pattern), "命令前缀不能包含复合 Shell 控制符：" + pattern);
            if (!pattern.contains("*")) {
                pattern = pattern + ":*";
            }
        } else if (isFileTool(lowerTool) && pattern.endsWith("/") && !pattern.contains("*")) {
            pattern = pattern + "**";
        }
        String rule = pattern.isEmpty() ? tool : tool + "(" + pattern + ")";
        return new NormalizedSpec(tool, pattern, rule);
    }

    private static boolean isFileTool(String lowerTool) {
        return ToolNames.FILE_EDITS.contains(lowerTool);
    }

    /** 命令授权只记单条前缀，拒绝把串联命令和重定向也一起记住。 */
    private static boolean hasCompoundShellControl(String pattern) {
        return pattern.contains("&&") || pattern.contains("||") || pattern.contains(";") || pattern.contains("|")
            || pattern.contains("\n") || pattern.contains("\r") || pattern.contains("`") || pattern.contains("$(")
            || pattern.contains(">");
    }
}
