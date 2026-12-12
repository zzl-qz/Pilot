package com.pilot.server.mcp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.mcp.McpServerConfig;
import com.pilot.core.util.SecretScrubber;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.observability.Redaction;

import tools.jackson.databind.JsonNode;

/**
 * MCP 配置展示脱敏、诊断文本脱敏与编辑占位符安全还原。
 *
 * <p>复用 {@link SecretScrubber} 与 {@link Redaction} 统一密钥规则：
 * 配置展示字段（URL / args / command）仅脱敏密钥与内嵌凭据、不改写本地文件系统路径；
 * 诊断与报错文本先按 URL 敏感查询规则脱敏再交 {@link Redaction#text(String)} 兜底与截断。
 */
public final class McpSecretRedactor {
    static final String MASK = "***";
    private static final String MASK_LIT = Matcher.quoteReplacement(MASK);

    private static final Pattern URL_USERINFO =
        Pattern.compile("(?i)\\b([A-Za-z][A-Za-z0-9+.-]*://)(?!\\*{3}@)([^:/@\\s\"'<>\\\\]+(?::[^/@\\s\"'<>\\\\]*)?)@");
    private static final Pattern EMBEDDED_URL =
        Pattern.compile("(?i)\\b[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"'<>()（）\\[\\]{}，。；：、]+");
    private static final Pattern ENV_VAR_REF = Pattern.compile("\\$\\{[^}]+}");
    private static final Set<String> SENSITIVE_KEYS = Set.of("key", "apikey", "api_key", "api-key", "token", "secret",
        "password", "passwd", "pwd", "auth", "authorization", "bearer", "cookie", "set-cookie", "set_cookie",
        "credential", "credentials", "sig", "signature", "private_key", "private-key", "privatekey", "access_key",
        "access-key", "accesskey", "client_secret", "client-secret", "clientsecret", "access_token", "access-token",
        "accesstoken", "refresh_token", "refresh-token", "refreshtoken", "id_token", "id-token", "session_token",
        "session-token", "controltoken", "control_token", "control-token", "accountkey", "account_key", "pilot-token",
        "pilot-control-token");
    private static final List<String> SENSITIVE_SUFFIXES = List.of("_key", "-key", "_token", "-token", "_secret",
        "-secret", "_password", "-password", "_passwd", "-passwd", "_credential", "-credential", "_credentials",
        "-credentials", "_cookie", "-cookie", "_auth", "-auth");

    private McpSecretRedactor() {
    }

    static String scrubCommand(String command) {
        if (command == null || command.isEmpty()) {
            return command;
        }
        return SecretScrubber.scrub(command);
    }

    static String scrubUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "";
        }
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
        String combined = fragment.isEmpty() ? beforeFragment : beforeFragment + SecretScrubber.scrub(fragment);
        return SecretScrubber.scrub(combined);
    }

    /** 诊断/错误文本统一脱敏：先清洗任意 URL 内嵌凭据与敏感查询参数（含短值与 ?key=/?auth=），再交 Redaction 兜底截断。 */
    public static String scrubDiagnosticText(String text) {
        return scrubDiagnosticText(text, (String)null);
    }

    /** 诊断/错误文本按完整 MCP 配置脱敏：同时覆盖远程 url 与 oauth.tokenUrl（即使含空格等非法 URI 字符），再走通用内嵌 URL 与 Redaction 兜底。 */
    public static String scrubDiagnosticText(String text, McpServerConfig config) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String result = text;
        if (config != null) {
            result = replaceRawUrl(result, config.url());
            if (config.oauth() != null) {
                result = replaceRawUrl(result, config.oauth().tokenUrl());
                result = replaceRawSecret(result, config.oauth().clientSecret());
            }
        }
        return scrubDiagnosticText(result, (String)null);
    }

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

    static String scrubOAuthSecret(String clientSecret) {
        return clientSecret == null || clientSecret.isEmpty() ? "" : MASK;
    }

    static String restoreOAuthSecret(String incomingSecret, JsonNode existingOAuth, boolean mayPreserve) {
        String value = incomingSecret == null ? "" : incomingSecret;
        if ((value.isEmpty() || MASK.equals(value)) && mayPreserve && existingOAuth != null && existingOAuth.isObject()
            && existingOAuth.path("clientSecret").isTextual()) {
            return existingOAuth.path("clientSecret").asString();
        }
        return value;
    }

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
            if (expectSecretValue) {
                expectSecretValue = false;
                if (!arg.isBlank() && !arg.startsWith("--")) {
                    result.add(MASK);
                    continue;
                }
            }
            if (isStandaloneSensitiveFlag(arg)) {
                result.add(arg);
                expectSecretValue = true;
                continue;
            }
            result.add(scrubSingleArg(arg));
        }
        return List.copyOf(result);
    }

    /** 按传输类型结构化脱敏展示命令或远程 URL，供能力清单与配置展示统一复用。 */
    public static String displayCommand(McpServerConfig config) {
        if (config == null) {
            return "";
        }
        return displayCommand(config, scrubCommand(config.command()), scrubArgs(config.args()), scrubUrl(config.url()));
    }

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

    /**
     * 判定远程 URL 是否同源：兼容查询参数/路径中含 {@code ${ENV_VAR}} 的合法配置，
     * 仅提取 {@code scheme://authority} 交由 {@link EndpointSecurity#sameOrigin} 校验；
     * 若协议或主机段本身含 {@code ${...}} 则严格 fail-closed 返回 {@code false}。
     */
    static boolean sameRemoteOrigin(String existingUrl, String incomingUrl) {
        String existingOrigin = extractOriginPrefix(existingUrl);
        String incomingOrigin = extractOriginPrefix(incomingUrl);
        if (existingOrigin == null || incomingOrigin == null) {
            return false;
        }
        if (existingOrigin.contains("${") || incomingOrigin.contains("${")) {
            return false;
        }
        return EndpointSecurity.sameOrigin(existingOrigin, incomingOrigin);
    }

    /**
     * 同源远程条目在 {@code preserveExistingSecrets=true} 下编辑时，将脱敏回传的查询参数占位符还原为原值，
     * 避免用户修改其他字段时把既有 URL 密钥（或 {@code ${ENV_VAR}} 引用）误覆写为 {@code ***}。
     */
    static String restoreUrlSecrets(String incomingUrl, String existingUrl, boolean mayPreserve) {
        if (!mayPreserve || incomingUrl == null || existingUrl == null || existingUrl.isBlank()) {
            return incomingUrl;
        }
        if (incomingUrl.equals(scrubUrl(existingUrl))) {
            return existingUrl;
        }
        int incomingQueryIndex = incomingUrl.indexOf('?');
        int existingQueryIndex = existingUrl.indexOf('?');
        if (incomingQueryIndex < 0 || existingQueryIndex < 0 || !incomingUrl.contains(MASK)) {
            return incomingUrl;
        }
        int incomingHashIndex = incomingUrl.indexOf('#', incomingQueryIndex);
        String incomingBase = incomingUrl.substring(0, incomingQueryIndex);
        String incomingQuery = incomingHashIndex >= 0 ? incomingUrl.substring(incomingQueryIndex + 1, incomingHashIndex)
            : incomingUrl.substring(incomingQueryIndex + 1);
        String incomingFragment = incomingHashIndex >= 0 ? incomingUrl.substring(incomingHashIndex) : "";

        int existingHashIndex = existingUrl.indexOf('#', existingQueryIndex);
        String existingQuery = existingHashIndex >= 0 ? existingUrl.substring(existingQueryIndex + 1, existingHashIndex)
            : existingUrl.substring(existingQueryIndex + 1);
        Map<String, Deque<String>> existingParams = parseQueryParams(existingQuery);
        if (existingParams.isEmpty()) {
            return incomingUrl;
        }
        String[] parts = incomingQuery.split("&", -1);
        StringBuilder restored = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                restored.append('&');
            }
            String part = parts[i];
            int eq = part.indexOf('=');
            if (eq > 0) {
                String key = part.substring(0, eq);
                String value = part.substring(eq + 1);
                Deque<String> values = existingParams.get(key);
                String existingValue = values == null ? null : values.pollFirst();
                if (MASK.equals(value) && existingValue != null && !existingValue.isEmpty()
                    && isRestorableQueryParam(key, existingValue)) {
                    restored.append(key).append('=').append(existingValue);
                    continue;
                }
            }
            restored.append(part);
        }
        return incomingBase + "?" + restored + incomingFragment;
    }

    /**
     * 同命令 stdio 条目在 {@code preserveExistingSecrets=true} 下编辑时，仅当参数个数与全部非密钥参数位保持一致，
     * 才将回传的脱敏占位符槽位还原为原值（含密钥位中的 {@code ${ENV_VAR}}），防止借修改目标脚本/包名窃取旧凭据。
     */
    static List<String> restoreArgsSecrets(List<String> incomingArgs, JsonNode existingArgsNode, boolean mayPreserve) {
        if (!mayPreserve || incomingArgs == null || existingArgsNode == null || !existingArgsNode.isArray()) {
            return incomingArgs;
        }
        if (incomingArgs.size() != existingArgsNode.size()) {
            return incomingArgs;
        }
        List<String> existingArgs = new ArrayList<>(existingArgsNode.size());
        for (JsonNode item : existingArgsNode) {
            if (!item.isTextual()) {
                return incomingArgs;
            }
            existingArgs.add(item.asString());
        }
        List<String> scrubbedExisting = scrubArgs(existingArgs);
        List<String> restored = new ArrayList<>(incomingArgs.size());
        for (int i = 0; i < incomingArgs.size(); i++) {
            String incoming = incomingArgs.get(i);
            String existing = existingArgs.get(i);
            String scrubbed = scrubbedExisting.get(i);
            // 仅真正被脱敏规则判定为密钥的槽位才允许还原或替换；非密钥位（即使含 ${VAR} 路径变量）一经改动即整体拒绝继承
            boolean secretSlot = !scrubbed.equals(existing);
            if (incoming.equals(existing)) {
                restored.add(existing);
            } else if (secretSlot && (incoming.equals(scrubbed) || MASK.equals(incoming))) {
                restored.add(existing);
            } else if (secretSlot) {
                // 用户显式替换为新密钥，保留新值
                restored.add(incoming);
            } else {
                // 非密钥参数（如脚本路径、包名或 flag 名）已改变，拒绝继承旧密钥
                return incomingArgs;
            }
        }
        return List.copyOf(restored);
    }

    static Map<String, String> mergeSecrets(Map<String, String> incoming, JsonNode existingSecrets, boolean preserve) {
        Map<String, String> merged = new LinkedHashMap<>();
        incoming.forEach((key, value) -> {
            if ((value.isEmpty() || MASK.equals(value)) && preserve && existingSecrets != null
                && existingSecrets.isObject() && existingSecrets.path(key).isTextual()) {
                merged.put(key, existingSecrets.path(key).asString());
            } else {
                merged.put(key, value);
            }
        });
        return merged;
    }

    static boolean isSensitiveKeyName(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return false;
        }
        String normalized = rawKey.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("x-") || normalized.startsWith("x_")) {
            normalized = normalized.substring(2);
        }
        if (SENSITIVE_KEYS.contains(normalized)) {
            return true;
        }
        for (String suffix : SENSITIVE_SUFFIXES) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static String extractOriginPrefix(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.strip();
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd <= 0) {
            return null;
        }
        int authorityStart = schemeEnd + 3;
        int end = trimmed.length();
        for (int i = authorityStart; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') {
                end = i;
                break;
            }
        }
        return end > authorityStart ? trimmed.substring(0, end) : null;
    }

    private static String scrubQuery(String query) {
        if (query.isEmpty()) {
            return "";
        }
        String[] parts = query.split("&", -1);
        StringBuilder out = new StringBuilder(query.length());
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                out.append('&');
            }
            String part = parts[i];
            int eq = part.indexOf('=');
            if (eq > 0) {
                String key = part.substring(0, eq);
                String value = part.substring(eq + 1);
                if (!value.isEmpty() && isSensitiveQueryParam(key, value)) {
                    out.append(key).append('=').append(MASK);
                    continue;
                }
                out.append(key).append('=').append(SecretScrubber.scrub(value));
            } else {
                out.append(SecretScrubber.scrub(part));
            }
        }
        return out.toString();
    }

    private static boolean isSensitiveQueryParam(String key, String value) {
        return isSensitiveKeyName(key) || SecretScrubber.containsSecretPattern(value)
            || SecretScrubber.containsSecretPattern(key + "=" + value);
    }

    private static boolean isRestorableQueryParam(String key, String existingValue) {
        return isSensitiveQueryParam(key, existingValue) || ENV_VAR_REF.matcher(existingValue).find();
    }

    private static Map<String, Deque<String>> parseQueryParams(String query) {
        Map<String, Deque<String>> params = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return params;
        }
        for (String part : query.split("&", -1)) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                params.computeIfAbsent(part.substring(0, eq), ignored -> new ArrayDeque<>())
                    .addLast(part.substring(eq + 1));
            }
        }
        return params;
    }

    private static boolean isStandaloneSensitiveFlag(String arg) {
        if (!arg.startsWith("-") || arg.contains("=")) {
            return false;
        }
        if (SecretScrubber.scrub(arg + " placeholder").equals(arg + " " + MASK)) {
            return true;
        }
        // 避免误伤短参数（如 -p 3000 端口），仅对长选项或显式敏感名匹配
        if (arg.startsWith("--") || arg.length() > 3) {
            String stripped = arg.replaceFirst("^-+", "");
            return isSensitiveKeyName(stripped);
        }
        return false;
    }

    private static String scrubSingleArg(String arg) {
        if (arg.isEmpty()) {
            return arg;
        }
        if (arg.contains("://")) {
            int eq = arg.indexOf('=');
            if (eq > 0 && eq < arg.indexOf("://")) {
                String left = arg.substring(0, eq);
                String right = arg.substring(eq + 1);
                String strippedKey = left.replaceFirst("^-+", "");
                if (isSensitiveKeyName(strippedKey)) {
                    return left + "=" + MASK;
                }
                return left + "=" + scrubUrl(right);
            }
            return scrubUrl(arg);
        }
        int eq = arg.indexOf('=');
        int colon = arg.indexOf(':');
        // Header 形式（如 "Cookie: sid=..." / "Authorization: Token ..."）优先于其中的 '='，
        // 同时 colon > 1 天然跳过 Windows 盘符路径（如 C:\... / D:\...）。
        if (colon > 1 && (eq < 0 || colon < eq)) {
            String left = arg.substring(0, colon);
            String right = arg.substring(colon + 1);
            if (!left.contains(" ") && !left.contains("/") && !left.contains("\\") && !right.isBlank()
                && isSensitiveKeyName(left)) {
                return left + ": " + MASK;
            }
        }
        if (eq > 0) {
            String left = arg.substring(0, eq);
            String right = arg.substring(eq + 1);
            String strippedKey = left.replaceFirst("^-+", "");
            if (!right.isEmpty() && isSensitiveKeyName(strippedKey)) {
                return left + "=" + MASK;
            }
            // 递归处理嵌套形式（如 "--header=Cookie: sid=..." / "--header=Authorization: Token ..." / "--env=COOKIE=..."）
            if (!right.isEmpty()) {
                return left + "=" + scrubSingleArg(right);
            }
        }
        return SecretScrubber.scrub(arg);
    }
}
