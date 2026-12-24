package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 细粒度权限规则集，格式与 Claude Code / Codex 的 settings 保持一致
 * <p>
 * 判定顺序固定为 {@code deny -> ask -> allow}，均未命中时回落至权限档位（READ_ONLY / ASK / AUTO_EDIT / AUTO）。
 * 仓库内 {@code .pilot/settings.json} 中的 {@code allow} 不可信会被忽略；
 * 用户在界面记住的工作区放行规则持久化于 {@code ~/.pilot/workspace-allow.json} 并按工作区隔离。
 */
public class PermissionRules {

    private final List<Rule> allow; // 放行规则列表
    private final List<Rule> deny; // 拒绝规则列表
    private final List<Rule> ask; // 强制挂起审批规则列表
    private final List<String> loadIssues; // 读取或合并配置时记录的告警信息

    /**
     * 单条权限规则，由工具名（支持 * 通配）和可选括号限定模式组成
     */
    @Getter
    @EqualsAndHashCode
    public static class Rule {

        private final String tool; // 规则作用的工具名；* 表示任意工具
        private final String specifier; // 括号内限定模式；为空表示裸工具规则

        public Rule(String tool, String specifier) {
            this.tool = Copies.text(tool);
            this.specifier = Copies.text(specifier);
        }

        public String tool() {
            return tool;
        }

        public String specifier() {
            return specifier;
        }
    }

    private PermissionRules(List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues) {
        this.allow = Copies.list(allow);
        this.deny = Copies.list(deny);
        this.ask = Copies.list(ask);
        this.loadIssues = Copies.list(loadIssues);
    }

    /**
     * 供文件层在解析合并后构造不可变规则集
     */
    static PermissionRules of(List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues) {
        return new PermissionRules(allow, deny, ask, loadIssues);
    }

    public static PermissionRules none() {
        return new PermissionRules(List.of(), List.of(), List.of(), List.of());
    }

    /**
     * 仅由内存放行规则构造规则集，供会话级临时允许记忆复用同一套路径/命令匹配与防注入逻辑
     */
    public static PermissionRules allowOnly(List<String> rawAllowRules) {
        if (rawAllowRules == null || rawAllowRules.isEmpty()) {
            return none();
        }
        List<Rule> parsed = new ArrayList<>();
        for (String raw : rawAllowRules) {
            Rule rule = parse(raw);
            if (rule != null) {
                parsed.add(rule);
            }
        }
        return parsed.isEmpty() ? none() : new PermissionRules(parsed, List.of(), List.of(), List.of());
    }

    /**
     * 返回当前生效的 allow 规则原文列表，供设置界面展示与编辑
     */
    public List<String> allowRules() {
        return renderRules(allow);
    }

    public List<String> denyRules() {
        return renderRules(deny);
    }

    public List<String> askRules() {
        return renderRules(ask);
    }

    /**
     * 原生联网等能力由服务商直接执行；只要存在针对该工具的 deny/ask 规则，就必须改走本地逐调用鉴权
     */
    public boolean requiresLocalGate(String toolName) {
        return Stream.concat(deny.stream(), ask.stream())
                .anyMatch(rule -> PermissionRuleMatcher.toolNameMatches(rule.tool(), toolName));
    }

    public boolean isEmpty() {
        return allow.isEmpty() && deny.isEmpty() && ask.isEmpty();
    }

    public List<String> loadIssues() {
        return loadIssues;
    }

    /**
     * 按 deny -> ask -> allow 顺序评估工具调用；未命中任何规则时返回 null，交回档位策略判定
     */
    public PermissionResult evaluate(ToolCall call) {
        if (isEmpty() || call == null) {
            return null;
        }

        // 优先级不能乱：拒绝 > 人工审批 > 自动放行，确保收紧规则永远盖过宽泛放行规则
        if (matches(deny, call, false)) {
            return PermissionResult.deny("命中 deny 规则：" + describe(deny, call));
        }
        if (matches(ask, call, false)) {
            return PermissionResult.ask("命中 ask 规则：" + describe(ask, call));
        }
        if (matches(allow, call, true)) {
            return PermissionResult.allow();
        }
        return null;
    }

    /**
     * 检查用户是否显式为「指定浏览器动作 + 站点」记住了授权（仅认带动作前缀的规则，通用站点规则不放宽页面脚本权限）
     */
    public boolean allowsBrowserAction(String action, Map<String, Object> args) {
        return PermissionRuleMatcher.allowsBrowserAction(allow, action, args);
    }

    /**
     * 检查用户权限规则中是否已为指定外网主机配置了通用站点放行规则
     */
    public boolean allowsBrowserDomain(String host) {
        return PermissionRuleMatcher.allowsBrowserDomain(allow, host);
    }

    /**
     * 路径通配匹配：{@code *} 不跨目录，{@code **} 跨目录，分隔符统一按 {@code /} 比较
     */
    public static boolean globMatches(String specifier, String target) {
        return PermissionRuleMatcher.globMatches(specifier, target);
    }

    /**
     * 把结构化规则还原成写回配置文件和界面展示用的字符串形式
     */
    static List<String> renderRules(List<Rule> rules) {
        return rules.stream()
                .map(rule -> rule.specifier().isEmpty() ? rule.tool() : rule.tool() + "(" + rule.specifier() + ")")
                .toList();
    }

    /**
     * 解析 {@code Tool} 或 {@code Tool(specifier)} 两种规则写法
     */
    static Rule parse(String raw) {
        String text = Copies.trimmed(raw);
        if (text.isEmpty()) {
            return null;
        }

        // 不带括号或没成对闭合时，整段当成不限参数的裸工具规则
        int open = text.indexOf('(');
        if (open < 0 || !text.endsWith(")")) {
            return new Rule(text, "");
        }

        // 拆出工具名和括号内的目标限定模式
        String tool = text.substring(0, open).strip();
        String specifier = text.substring(open + 1, text.length() - 1).strip();
        if (tool.isEmpty()) {
            return null;
        }
        return new Rule(tool, specifier);
    }

    /**
     * 判断一组规则是否命中本次调用：deny/ask 只要沾边一个目标就算命中，allow 必须每个目标都覆盖到
     */
    private static boolean matches(List<Rule> rules, ToolCall call, boolean allowRules) {
        if (rules.isEmpty()) {
            return false;
        }
        if (!allowRules) {
            return rules.stream().anyMatch(rule -> ruleMatchesAnyTarget(rule, call, false));
        }

        // 1. allow 规则下，裸工具规则直接放行；浏览器工具交由站点与动作匹配器判定
        for (Rule rule : rules) {
            if (PermissionRuleMatcher.toolMatches(rule, call) && rule.specifier().isEmpty()) return true;
        }
        if (ToolNames.BROWSER.equalsIgnoreCase(call.name())) {
            return rules.stream().anyMatch(rule -> PermissionRuleMatcher.toolMatches(rule, call)
                    && PermissionRuleMatcher.browserMatches(rule.specifier(), call));
        }

        // 2. 多目标工具（apply_patch / move_file / 双下划线多义 MCP）必须所有逻辑目标均命中至少一条 allow 规则
        List<List<String>> groups = PermissionTargetExtractor.targetGroups(call, true);
        if (groups.isEmpty()) {
            return false;
        }
        boolean command = ToolNames.RUN_COMMAND.equalsIgnoreCase(call.name());
        for (List<String> group : groups) {
            if (!anyAllowRuleMatchesGroup(rules, call, group, command)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 检查单个逻辑目标组有没有被任意一条带限定模式的 allow 规则覆盖
     */
    private static boolean anyAllowRuleMatchesGroup(List<Rule> rules, ToolCall call, List<String> group,
            boolean command) {
        for (Rule rule : rules) {
            if (!PermissionRuleMatcher.toolMatches(rule, call) || rule.specifier().isEmpty()) {
                continue;
            }
            if (PermissionRuleMatcher.groupMatchesSpecifier(rule.specifier(), group, command, true)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 找出第一条命中的规则原文，拼进拒绝/审批提示里告诉用户到底是哪条规则拦下来的
     */
    private static String describe(List<Rule> rules, ToolCall call) {
        for (Rule rule : rules) {
            if (ruleMatchesAnyTarget(rule, call, false)) {
                return rule.specifier().isEmpty() ? rule.tool() : rule.tool() + "(" + rule.specifier() + ")";
            }
        }
        return "";
    }

    /**
     * 判断单条规则是否命中本次调用的任意一个目标（浏览器和原生 MCP 走专用匹配逻辑）
     */
    private static boolean ruleMatchesAnyTarget(Rule rule, ToolCall call, boolean allowRule) {
        // 先核对工具名，没限定括号参数的裸规则直接算命中
        if (!PermissionRuleMatcher.toolMatches(rule, call)) {
            return false;
        }
        if (rule.specifier().isEmpty()) {
            return true;
        }

        // 浏览器按动作+站点匹配，原生 MCP 走双下划线多义切分匹配
        if (ToolNames.BROWSER.equalsIgnoreCase(call.name())) {
            return PermissionRuleMatcher.browserMatches(rule.specifier(), call);
        }
        if (PermissionRuleMatcher.isNativeMcpTool(call.name())) {
            return matchesNativeMcpRule(rule, call, allowRule);
        }

        // 其他常规工具抽出目标组逐个比对（run_command 走命令前缀/通配，文件工具走路径 glob）
        List<List<String>> groups = PermissionTargetExtractor.targetGroups(call, allowRule);
        if (groups.isEmpty()) {
            return false;
        }
        boolean command = ToolNames.RUN_COMMAND.equalsIgnoreCase(call.name());
        for (List<String> group : groups) {
            if (PermissionRuleMatcher.groupMatchesSpecifier(rule.specifier(), group, command, allowRule)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 匹配原生 MCP 工具（mcp__server__tool）：先比对服务/工具名，再对 deny/ask 兜底查入参里的敏感路径
     */
    private static boolean matchesNativeMcpRule(Rule rule, ToolCall call, boolean allowRule) {
        List<List<String>> mcpGroups = PermissionTargetExtractor.nativeMcpTargetGroups(call.name());
        String specifier = rule.specifier();
        String sanitizedSpecifier = !allowRule ? PermissionTargetExtractor.sanitizeMcpSpecifier(specifier) : specifier;
        for (List<String> group : mcpGroups) {
            if (PermissionRuleMatcher.groupMatchesSpecifier(specifier, group, false, allowRule)) {
                return true;
            }
            if (!allowRule && !sanitizedSpecifier.equals(specifier)
                    && PermissionRuleMatcher.groupMatchesSpecifier(sanitizedSpecifier, group, false, false)) {
                return true;
            }
        }
        // 非 mcp_call 的通用规则（如 *(**/.env)）仍需检查原生 MCP 工具入参中的敏感路径
        if (allowRule || "mcp_call".equalsIgnoreCase(rule.tool())) return false;
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        for (List<String> group : PermissionTargetExtractor.genericArgTargetGroups(args)) {
            if (PermissionRuleMatcher.groupMatchesSpecifier(specifier, group, false, false)) return true;
        }
        return false;
    }
}
