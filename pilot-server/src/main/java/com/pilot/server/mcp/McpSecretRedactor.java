package com.pilot.server.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.util.SecretScrubber;
import com.pilot.server.observability.Redaction;

/**
 * MCP 配置展示脱敏与诊断文本脱敏工具。
 * 复用 {@link SecretScrubber} 与 {@link Redaction} 统一密钥规则：展示字段仅脱敏凭据且保留本地路径，
 * 诊断文本先清洗 URL 内嵌凭据与敏感查询参数再交由 {@link Redaction#text(String)} 兜底截断。
 */
public final class McpSecretRedactor {

    static final String MASK = "***"; // 敏感字段统一掩码
    private static final String MASK_LIT = Matcher.quoteReplacement(MASK); // 正则替换用转义掩码
    private static final Pattern URL_USERINFO =
        Pattern.compile("(?i)\\b([A-Za-z][A-Za-z0-9+.-]*://)(?!\\*{3}@)([^:/@\\s\"'<>\\\\]+(?::[^/@\\s\"'<>\\\\]*)?)@"); // URL userinfo 段匹配
    private static final Pattern EMBEDDED_URL =
        Pattern.compile("(?i)\\b[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"'<>()（）\\[\\]{}，。；：、]+"); // 诊断文本中的内嵌 URL 匹配
    private static final Set<String> SENSITIVE_KEYS = Set.of("key", "apikey", "api_key", "api-key", "token", "secret",
        "password", "passwd", "pwd", "auth", "authorization", "bearer", "cookie", "set-cookie", "set_cookie",
        "credential", "credentials", "sig", "signature", "private_key", "private-key", "privatekey", "access_key",
        "access-key", "accesskey", "client_secret", "client-secret", "clientsecret", "access_token", "access-token",
        "accesstoken", "refresh_token", "refresh-token", "refreshtoken", "id_token", "id-token", "session_token",
        "session-token", "controltoken", "control_token", "control-token", "accountkey", "account_key", "pilot-token",
        "pilot-control-token"); // 精确匹配的敏感键名集合
    private static final List<String> SENSITIVE_SUFFIXES = List.of("_key", "-key", "_token", "-token", "_secret",
        "-secret", "_password", "-password", "_passwd", "-passwd", "_credential", "-credential", "_credentials",
        "-credentials", "_cookie", "-cookie", "_auth", "-auth"); // 敏感键名后缀列表

    private McpSecretRedactor() {
    }

    /** 脱敏诊断或报错文本：清洗内嵌 URL 凭据与敏感参数后交由 Redaction 兜底截断。 */
    public static String scrubDiagnosticText(String text) {
        return scrubDiagnosticText(text, (String)null);
    }

    /** 按完整 MCP 配置脱敏诊断文本，覆盖远程 url、oauth.tokenUrl 与 oauth.clientSecret。 */
    public static String scrubDiagnosticText(String text, McpServerConfig config) {
        if (text == null || text.isEmpty()) return "";
        if (config == null) return scrubDiagnosticText(text, (String)null);
        String result = replaceRawUrl(text, config.url());
        if (config.oauth() != null) {
            result = replaceRawUrl(result, config.oauth().tokenUrl());
            result = replaceRawSecret(result, config.oauth().clientSecret());
        }
        return scrubDiagnosticText(result, (String)null);
    }

    /** 按指定原始 URL 辅助脱敏诊断文本（兼容含空格等非法 URI 字符的原始地址）。 */
    public static String scrubDiagnosticText(String text, String rawUrl) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String result = replaceRawUrl(text, rawUrl);
        Matcher matcher = EMBEDDED_URL.matcher(result);
        StringBuilder sb = new StringBuilder(result.length());
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(scrubUrl(matcher.group())));
        }
        matcher.appendTail(sb);
        return Redaction.text(sb.toString());
    }

    /** 按传输类型结构化脱敏展示命令或远程 URL，供能力清单与配置列表共用。 */
    public static String displayCommand(McpServerConfig config) {
        if (config == null) {
            return "";
        }
        return displayCommand(config, scrubCommand(config.command()), scrubArgs(config.args()), scrubUrl(config.url()));
    }

    /** 远程连接显示地址，本地连接显示命令和参数，都只用遮盖后的值。 */
    static String displayCommand(McpServerConfig config, String scrubbedCommand, List<String> scrubbedArgs,
        String scrubbedUrl) {
        if (config.isRemote()) {
            return config.transport().toUpperCase(Locale.ROOT) + " " + scrubbedUrl;
        }
        if (scrubbedCommand == null) {
            return "";
        }
        return scrubbedArgs.isEmpty() ? scrubbedCommand : scrubbedCommand + " " + String.join(" ", scrubbedArgs);
    }

    static String scrubCommand(String command) {
        if (command == null || command.isEmpty()) {
            return command;
        }
        return SecretScrubber.scrub(command);
    }

    /** 地址里除了查询参数，主机名前和井号后面也可能带有凭据。 */
    static String scrubUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "";
        }
        // 先盖住用户名和密码，再把片段单独切出来，避免一起当成查询串处理。
        String result = URL_USERINFO.matcher(rawUrl).replaceAll("$1" + MASK_LIT + "@");
        int hashIndex = result.indexOf('#');
        String beforeFragment = hashIndex >= 0 ? result.substring(0, hashIndex) : result;
        String fragment = hashIndex >= 0 ? result.substring(hashIndex) : "";
        int queryIndex = beforeFragment.indexOf('?');
        if (queryIndex >= 0) {
            String base = beforeFragment.substring(0, queryIndex);
            String query = beforeFragment.substring(queryIndex + 1);
            beforeFragment = base + "?" + scrubQuery(query);
        }
        // 拼回各段后再扫一遍，照顾不按常见字段名传递的密钥。
        String combined = fragment.isEmpty() ? beforeFragment : beforeFragment + SecretScrubber.scrub(fragment);
        return SecretScrubber.scrub(combined);
    }

    static String scrubOAuthSecret(String clientSecret) {
        return clientSecret == null || clientSecret.isEmpty() ? "" : MASK;
    }

    /** 参数名和值可能分占两项，遮住值时仍要保留它在列表里的位置。 */
    static List<String> scrubArgs(List<String> args) {
        if (args == null || args.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(args.size());
        boolean expectSecretValue = false;
        for (String arg : args) {
            if (arg == null) {
                result.add("");
                expectSecretValue = false;
                continue;
            }
            // 上一个选项如果需要密钥，这里只处理紧跟的那一项。
            boolean wasExpectingSecret = expectSecretValue;
            expectSecretValue = false;
            if (wasExpectingSecret && !arg.isBlank() && !arg.startsWith("--")) {
                result.add(MASK);
                continue;
            }
            // 单独出现的敏感选项保留名字，等到下一轮再遮值。
            if (isStandaloneSensitiveFlag(arg)) {
                result.add(arg);
                expectSecretValue = true;
                continue;
            }
            result.add(scrubSingleArg(arg));
        }
        return List.copyOf(result);
    }

    static boolean sameRemoteOrigin(String existingUrl, String incomingUrl) {
        return McpSecretRestorer.sameRemoteOrigin(existingUrl, incomingUrl);
    }

    /** 识别常见密钥名，也要认得加过前缀的自定义请求头。 */
    static boolean isSensitiveKeyName(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return false;
        }
        String normalized = rawKey.strip().toLowerCase(Locale.ROOT);
        // 例如 X-Api-Key 和 Api-Key 应该按同一种字段处理。
        if (normalized.startsWith("x-") || normalized.startsWith("x_")) {
            normalized = normalized.substring(2);
        }
        if (SENSITIVE_KEYS.contains(normalized)) {
            return true;
        }
        // 自定义名字可能在前面加了业务标识，再看一次末尾。
        for (String suffix : SENSITIVE_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    static boolean isSensitiveQueryParam(String key, String value) {
        return isSensitiveKeyName(key) || SecretScrubber.containsSecretPattern(value)
            || SecretScrubber.containsSecretPattern(key + "=" + value);
    }

    private static String replaceRawUrl(String text, String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty() || !text.contains(rawUrl)) {
            return text;
        }
        return text.replace(rawUrl, scrubUrl(rawUrl));
    }

    private static String replaceRawSecret(String text, String secret) {
        if (secret == null || secret.isEmpty() || MASK.equals(secret) || !text.contains(secret)) {
            return text;
        }
        return text.replace(secret, MASK);
    }

    /** 保留参数名、顺序和空项，编辑页面才能把没改过的密钥对应回去。 */
    private static String scrubQuery(String query) {
        if (query.isEmpty()) {
            return "";
        }
        String[] parts = query.split("&", -1);
        StringBuilder out = new StringBuilder(query.length());
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) out.append('&');
            String part = parts[i];
            // 只在第一个等号处分开，密钥本身也可能带等号。
            int eq = part.indexOf('=');
            if (eq <= 0) {
                out.append(SecretScrubber.scrub(part));
                continue;
            }
            String key = part.substring(0, eq);
            String value = part.substring(eq + 1);
            if (!value.isEmpty() && isSensitiveQueryParam(key, value)) {
                out.append(key).append('=').append(MASK);
                continue;
            }
            // 普通参数也可能装着一段带凭据的内容。
            out.append(key).append('=').append(SecretScrubber.scrub(value));
        }
        return out.toString();
    }

    /** 判断下一个参数是不是密钥，避免把普通端口号一起遮住。 */
    private static boolean isStandaloneSensitiveFlag(String arg) {
        if (!arg.startsWith("-") || arg.contains("=")) {
            return false;
        }
        if (SecretScrubber.scrub(arg + " placeholder").equals(arg + " " + MASK)) {
            return true;
        }
        // 避免误伤短参数（如 -p 3000 端口），仅对长选项或显式敏感名匹配
        if (arg.startsWith("--") || arg.length() > 3) {
            return isSensitiveKeyName(arg.replaceFirst("^-+", ""));
        }
        return false;
    }

    /** 先辨认地址和请求头，再处理普通的键值参数。 */
    private static String scrubSingleArg(String arg) {
        if (arg.isEmpty()) return arg;
        if (arg.contains("://")) return scrubUrlArg(arg);
        int eq = arg.indexOf('=');
        int colon = arg.indexOf(':');
        // Header 形式优先于其中的 '='，且 colon > 1 天然跳过 Windows 盘符路径（如 C:\...）
        String headerScrubbed = scrubHeaderArg(arg, eq, colon);
        if (headerScrubbed != null) return headerScrubbed;
        if (eq > 0) return scrubKeyValueArg(arg, eq);
        return SecretScrubber.scrub(arg);
    }

    /** 区分直接传 URL 和把 URL 写在某个选项的等号后面。 */
    private static String scrubUrlArg(String arg) {
        int eq = arg.indexOf('=');
        if (eq <= 0 || eq >= arg.indexOf("://")) return scrubUrl(arg);
        String left = arg.substring(0, eq);
        String right = arg.substring(eq + 1);
        if (isSensitiveKeyName(left.replaceFirst("^-+", ""))) return left + "=" + MASK;
        return left + "=" + scrubUrl(right);
    }

    /** 冒号前得是敏感字段名，路径里的冒号不能按请求头处理。 */
    private static String scrubHeaderArg(String arg, int eq, int colon) {
        if (colon <= 1 || (eq >= 0 && colon >= eq)) return null;
        String left = arg.substring(0, colon);
        String right = arg.substring(colon + 1);
        if (left.contains(" ") || left.contains("/") || left.contains("\\") || right.isBlank()
            || !isSensitiveKeyName(left)) {
            return null;
        }
        return left + ": " + MASK;
    }

    /** 外层参数名即便普通，里面也可能又包了一层授权头。 */
    private static String scrubKeyValueArg(String arg, int eq) {
        String left = arg.substring(0, eq);
        String right = arg.substring(eq + 1);
        if (right.isEmpty()) return SecretScrubber.scrub(arg);
        if (isSensitiveKeyName(left.replaceFirst("^-+", ""))) return left + "=" + MASK;
        // 递归处理嵌套形式（如 --header=Cookie: sid=... 或 --env=COOKIE=...）
        return left + "=" + scrubSingleArg(right);
    }
}
