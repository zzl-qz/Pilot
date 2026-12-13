package com.pilot.server.permission;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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

/**
 * 会话级临时允许记忆（线程安全内存存储）：
 * 按 {@code sessionId} 记录用户在当前会话内临时放行的工具、命令前缀或目录模式，
 * 随会话结束或 {@link #forget(String)} 清理，绝不落盘，且严格拒绝记录
 * {@link PermissionTier#OUT_OF_SANDBOX_IRREVERSIBLE} 级别操作。
 */
@Component
public final class SessionPermissionMemory {
    private record SessionEntry(List<String> rules, PermissionRules compiled) {
    }

    private record NormalizedSpec(String tool, String pattern, String rule) {
    }

    private final ConcurrentMap<String, SessionEntry> sessions = new ConcurrentHashMap<>();

    /** 记录某会话的临时放行规则，返回规范化后的规则文本。 */
    public String remember(String sessionId, String tool, String pattern) {
        return remember(sessionId, tool, pattern, null);
    }

    /** 记录某会话的临时放行规则，同时校验显式传入与规则推导出的安全层级。 */
    public String remember(String sessionId, String tool, String pattern, PermissionTier explicitTier) {
        String cleanSessionId = Checks.isNotBlank(sessionId, () -> new IllegalArgumentException("sessionId 不能为空"));
        NormalizedSpec spec = normalize(tool, pattern);
        if (explicitTier != null && !explicitTier.allowsBatchOrAutoAllow()) {
            throw new IllegalArgumentException("沙箱外不可逆操作（" + explicitTier.label() + "）禁止写入会话级临时允许记忆：" + spec.rule());
        }
        PermissionTier classified = PermissionTier.classifyRule(spec.tool(), spec.pattern());
        if (!classified.allowsBatchOrAutoAllow()) {
            throw new IllegalArgumentException("沙箱外不可逆操作（" + classified.label() + "）禁止写入会话级临时允许记忆：" + spec.rule());
        }
        sessions.compute(cleanSessionId, (ignored, existing) -> {
            List<String> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing.rules());
            if (!next.contains(spec.rule())) {
                next.add(spec.rule());
            }
            List<String> immutable = List.copyOf(next);
            return new SessionEntry(immutable, PermissionRules.allowOnly(immutable));
        });
        return spec.rule();
    }

    /** 检查某次工具调用是否命中该会话的临时允许记忆；不可逆调用永远返回 {@code false}。 */
    public boolean isAllowed(String sessionId, ToolCall call) {
        if (sessionId == null || sessionId.isBlank() || call == null) {
            return false;
        }
        SessionEntry entry = sessions.get(sessionId.strip());
        if (entry == null) {
            return false;
        }
        PermissionTier callTier = PermissionTier.classify(call.name(), call.args(), true, false, false, false);
        if (!callTier.allowsBatchOrAutoAllow()) {
            return false;
        }
        PermissionResult evaluated = entry.compiled().evaluate(call);
        return evaluated != null && evaluated.decision() == PermissionDecision.ALLOW;
    }

    /**
     * 将会话级临时允许记忆叠加到基础 {@link PermissionGate} 上，供运行装配层接入。
     * 仅对非不可逆、非 {@link Tool#confirm} 的 {@code ASK} 生效，绝不覆盖 {@code DENY}。
     */
    public PermissionGate wrap(PermissionGate base, String sessionId) {
        Objects.requireNonNull(base, "base permissionGate must not be null");
        if (sessionId == null || sessionId.isBlank()) {
            return base;
        }
        String cleanSessionId = sessionId.strip();
        return new PermissionGate() {
            @Override
            public PermissionResult check(ToolCall call, Tool tool) {
                PermissionResult baseline = base.check(call, tool);
                if (baseline.decision() != PermissionDecision.ASK) {
                    return baseline;
                }
                if (!baseline.tier().allowsBatchOrAutoAllow()) {
                    return baseline;
                }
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
        return entry == null ? List.of() : entry.rules();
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

    private static NormalizedSpec normalize(String rawTool, String rawPattern) {
        String tool = Checks.isNotBlank(rawTool, () -> new IllegalArgumentException("tool 不能为空"));
        String pattern = rawPattern == null ? "" : rawPattern.strip();
        if (pattern.isEmpty()) {
            int open = tool.indexOf('(');
            if (open > 0 && tool.endsWith(")")) {
                pattern = tool.substring(open + 1, tool.length() - 1).strip();
                tool = tool.substring(0, open).strip();
            }
        }
        if (tool.isEmpty()) {
            throw new IllegalArgumentException("tool 不能为空");
        }
        String lowerTool = tool.toLowerCase(Locale.ROOT);
        if (ToolNames.RUN_COMMAND.equals(lowerTool) && !pattern.isEmpty()) {
            if (hasCompoundShellControl(pattern)) {
                throw new IllegalArgumentException("命令前缀不能包含复合 Shell 控制符：" + pattern);
            }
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

    private static boolean hasCompoundShellControl(String pattern) {
        return pattern.contains("&&") || pattern.contains("||") || pattern.contains(";") || pattern.contains("|")
            || pattern.contains("\n") || pattern.contains("\r") || pattern.contains("`") || pattern.contains("$(")
            || pattern.contains(">");
    }
}
