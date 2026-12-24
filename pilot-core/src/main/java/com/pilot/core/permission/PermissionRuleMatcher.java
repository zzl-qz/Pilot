package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionRules.Rule;
import com.pilot.core.util.Urls;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 权限规则模式匹配工具：统一处理工具名匹配、浏览器动作/站点匹配、命令前缀匹配与跨平台路径通配
 */
final class PermissionRuleMatcher {

    private static final Pattern ACTION_NAME = Pattern.compile("[a-z_]+"); // 浏览器动作前缀格式校验
    private static final List<String> BROWSER_URL_KEYS = List.of("expected_url", "url"); // 浏览器目标地址参数键

    @Getter
    private static class BrowserSpec {
        private final String action; // 要求的浏览器动作名（可为空串）
        private final String site; // 站点或路径匹配规则

        private BrowserSpec(String action, String site) {
            this.action = action;
            this.site = site;
        }
    }

    private PermissionRuleMatcher() {
    }

    static boolean toolMatches(Rule rule, ToolCall call) {
        return call != null && toolNameMatches(rule.tool(), call.name());
    }

    static boolean toolNameMatches(String ruleTool, String callName) {
        if (ruleTool == null || ruleTool.isEmpty() || callName == null || callName.isEmpty()) {
            return false;
        }
        if ("*".equals(ruleTool) || ruleTool.equalsIgnoreCase(callName)) {
            return true;
        }
        if ("mcp_call".equalsIgnoreCase(ruleTool) && isNativeMcpTool(callName)) {
            return true;
        }
        return ruleTool.indexOf('*') >= 0 && glob(ruleTool).matcher(callName).matches();
    }

    static boolean isNativeMcpTool(String toolName) {
        if (toolName == null) {
            return false;
        }
        String trimmed = toolName.strip();
        return trimmed.length() > 5 && trimmed.regionMatches(true, 0, "mcp__", 0, 5);
    }

    static boolean groupMatchesSpecifier(String specifier, List<String> candidates, boolean command,
            boolean allowRule) {
        for (String target : candidates) {
            if (command && allowRule && hasCommandControl(target)) {
                continue;
            }
            if (command ? commandMatches(specifier, target) : globMatches(specifier, target)) {
                return true;
            }
        }
        return false;
    }

    static boolean allowsBrowserAction(List<Rule> allowRules, String action, Map<String, Object> args) {
        String wanted = Copies.trimmed(action).toLowerCase(Locale.ROOT);
        if (wanted.isEmpty() || allowRules.isEmpty() || args == null) {
            return false;
        }
        Map<String, Object> scoped = new LinkedHashMap<>(args);
        scoped.put("action", wanted);
        ToolCall call = new ToolCall("browser-trust-check", ToolNames.BROWSER, scoped);
        String prefix = wanted + ":";
        for (Rule rule : allowRules) {
            if (toolMatches(rule, call) && rule.specifier().strip().toLowerCase(Locale.ROOT).startsWith(prefix)
                    && browserMatches(rule.specifier(), call)) {
                return true;
            }
        }
        return false;
    }

    static boolean allowsBrowserDomain(List<Rule> allowRules, String host) {
        String normalized = Copies.trimmed(host).toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || allowRules.isEmpty()) {
            return false;
        }
        String probeUrl = "https://" + normalized + "/";
        for (Rule rule : allowRules) {
            if (!ToolNames.BROWSER.equalsIgnoreCase(rule.tool()) && !"*".equals(rule.tool())) {
                continue;
            }
            String spec = Copies.trimmed(rule.specifier()).toLowerCase(Locale.ROOT);
            if (spec.isEmpty()
                    || (!spec.startsWith("http://") && !spec.startsWith("https://") && spec.contains(":"))) {
                continue;
            }
            if (siteMatches(spec, probeUrl)) {
                return true;
            }
        }
        return false;
    }

    static boolean browserMatches(String specifier, ToolCall call) {
        String spec = Copies.trimmed(specifier).toLowerCase(Locale.ROOT);
        if (spec.isEmpty()) return false;
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        BrowserSpec parsed = parseBrowserSpec(spec);
        if (!matchesRequiredAction(parsed.getAction(), args)) return false;
        if (!parsed.getAction().isEmpty() && parsed.getSite().isEmpty()) return true;
        for (String url : browserUrls(args)) {
            if (siteMatches(parsed.getSite(), url)) return true;
        }
        return false;
    }

    private static BrowserSpec parseBrowserSpec(String spec) {
        if (spec.startsWith("http://") || spec.startsWith("https://")) return new BrowserSpec("", spec);
        int colon = spec.indexOf(':');
        if (colon <= 0 || !ACTION_NAME.matcher(spec.substring(0, colon)).matches()) return new BrowserSpec("", spec);
        return new BrowserSpec(spec.substring(0, colon), spec.substring(colon + 1).strip());
    }

    private static boolean matchesRequiredAction(String requiredAction, Map<String, Object> args) {
        if (requiredAction.isEmpty()) return true;
        Object rawAction = args.get("action");
        String actualAction = rawAction == null ? "" : String.valueOf(rawAction).strip().toLowerCase(Locale.ROOT);
        return requiredAction.equals(actualAction);
    }

    /**
     * 命令规则匹配：{@code mvn test:*} 表示前缀，含 {@code *} 按通配匹配，否则要求完全相同
     */
    static boolean commandMatches(String specifier, String command) {
        String normalized = command.strip().replace('\\', '/');
        if (specifier.endsWith(":*")) {
            String prefix = specifier.substring(0, specifier.length() - 2).strip().replace('\\', '/');
            return normalized.equals(prefix)
                    || normalized.startsWith(prefix + " ")
                    || normalized.startsWith(prefix + "/");
        }
        if (specifier.indexOf('*') >= 0) {
            return glob(specifier).matcher(normalized).matches();
        }
        return normalized.equals(specifier.strip().replace('\\', '/'));
    }

    static boolean hasCommandControl(String command) {
        return command.contains("&&") || command.contains("||") || command.contains(";") || command.contains("|")
                || command.contains("\n") || command.contains("\r") || command.contains("`") || command.contains("$(")
                || command.contains(">");
    }

    /**
     * 路径通配匹配：{@code *} 不跨目录，{@code **} 跨目录，分隔符统一按 {@code /} 比较
     */
    static boolean globMatches(String specifier, String target) {
        String normalized = normalizeGlobTarget(target.strip().replace('\\', '/'));
        String pattern = specifier.strip().replace('\\', '/');
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return glob(pattern).matcher(normalized).matches();
    }

    private static String normalizeGlobTarget(String raw) {
        if (raw.contains("://")) return raw;
        try {
            return Path.of(raw).normalize().toString().replace('\\', '/');
        } catch (InvalidPathException ignored) {
            // 非法路径字符（如通配符或 URL 片段）保留原始串参与匹配
            return raw;
        }
    }

    private static boolean siteMatches(String siteSpec, String rawUrl) {
        String origin = Urls.originOf(rawUrl);
        if (origin == null) {
            return false;
        }
        String host = URI.create(origin).getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        // 回环地址必须精确匹配 scheme + host + port，防止不同本地开发服务端口共享放行规则
        if (Urls.isLoopbackHost(host)) {
            String expectedOrigin = Urls.originOf(siteSpec);
            return expectedOrigin != null && expectedOrigin.equals(origin);
        }
        String expectedOrigin = Urls.originOf(siteSpec);
        if (expectedOrigin != null) {
            return expectedOrigin.equals(origin);
        }
        if (siteSpec.contains("://") || siteSpec.contains("/")) return globMatches(siteSpec, origin);
        if (siteSpec.startsWith("*.")) {
            String base = siteSpec.substring(2);
            return !base.isEmpty() && (host.equals(base) || host.endsWith("." + base));
        }
        return host.equals(siteSpec) || globMatches(siteSpec, host);
    }

    private static List<String> browserUrls(Map<String, Object> args) {
        List<String> urls = new ArrayList<>();
        for (String key : BROWSER_URL_KEYS) {
            Object value = args.get(key);
            if (value instanceof String text && !text.isBlank()) {
                urls.add(text.strip());
            }
        }
        return urls;
    }

    private static Pattern glob(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (ch == '*') {
                i = appendGlobWildcard(pattern, i, regex);
            } else if (ch == '?') {
                regex.append('.');
            } else if ("\\.[]{}()+-^$|".indexOf(ch) >= 0) {
                regex.append('\\').append(ch);
            } else {
                regex.append(ch);
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static int appendGlobWildcard(String pattern, int index, StringBuilder regex) {
        if (index + 1 >= pattern.length() || pattern.charAt(index + 1) != '*') {
            regex.append("[^/]*");
            return index;
        }
        if (index + 2 < pattern.length() && pattern.charAt(index + 2) == '/') {
            regex.append("(?:.*/)?");
            return index + 2;
        }
        regex.append(".*");
        return index + 1;
    }
}
