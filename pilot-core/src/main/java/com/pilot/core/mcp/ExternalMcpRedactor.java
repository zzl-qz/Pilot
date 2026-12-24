package com.pilot.core.mcp;

import com.pilot.core.util.SecretScrubber;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 外部 MCP 候选配置展示脱敏器：强制隐藏全部 env/headers 值，并清洗命令行参数与远程 URL 中的敏感片段
 */
final class ExternalMcpRedactor {

    static final String REDACTED_VALUE = "***"; // 敏感值统一脱敏占位符

    private static final Set<String> SENSITIVE_FLAGS = Set.of("api-key", "api_key", "apikey", "token", "access-token",
            "access_token", "secret", "client-secret", "client_secret", "password", "passwd", "auth",
            "authorization"); // 需要脱敏其后参数的命令行标志名

    private ExternalMcpRedactor() {
    }

    /**
     * 把 env/headers 里的值全部替换成 ***，只保留键名给前端展示
     */
    static Map<String, String> redactSecretMap(Map<String, String> rawMap) {
        if (rawMap == null || rawMap.isEmpty()) {
            return Map.of();
        }
        Map<String, String> redacted = new TreeMap<>();
        for (Map.Entry<String, String> entry : rawMap.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()) {
                redacted.put(entry.getKey().strip(), REDACTED_VALUE);
            }
        }
        return Map.copyOf(redacted);
    }

    /**
     * 清洗命令行参数：把敏感标志（如 --api-key）后面紧跟的值以及 key=value 里的密钥打码
     */
    static List<String> scrubArgs(List<String> args) {
        if (args == null || args.isEmpty()) {
            return List.of();
        }
        List<String> scrubbed = new ArrayList<>(args.size());
        boolean expectingSecret = false;
        for (String arg : args) {
            boolean maskedValue = expectingSecret && arg != null && !arg.startsWith("-");
            scrubbed.add(resolveScrubbedArg(arg, maskedValue));
            expectingSecret = !maskedValue && arg != null && isSensitiveFlag(arg);
        }
        return List.copyOf(scrubbed);
    }

    /**
     * 脱敏远程 URL 用于展示：遮掉 user:pass@ 和 ? 后面的查询参数（防 key 挂在 query 里泄露）
     */
    static String scrubUrlDisplay(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String withoutUserInfo = maskUrlUserInfo(rawUrl.strip());
        String scrubbed = SecretScrubber.scrub(withoutUserInfo);
        int queryIndex = scrubbed.indexOf('?');
        return queryIndex < 0 ? scrubbed : scrubbed.substring(0, queryIndex) + "?" + REDACTED_VALUE;
    }

    // 根据上一位是不是敏感标志，决定直接打码还是按单参清洗
    private static String resolveScrubbedArg(String arg, boolean maskedValue) {
        if (arg == null) {
            return "";
        }
        return maskedValue ? REDACTED_VALUE : scrubSingleArg(arg);
    }

    // 把 URL 里 scheme://user:pass@host 的鉴权段替换成 ***
    private static String maskUrlUserInfo(String rawUrl) {
        int schemeEnd = rawUrl.indexOf("://");
        if (schemeEnd < 0) {
            return rawUrl;
        }
        int authorityStart = schemeEnd + 3;
        int slashIndex = rawUrl.indexOf('/', authorityStart);
        int authorityEnd = slashIndex < 0 ? rawUrl.length() : slashIndex;
        int atIndex = rawUrl.lastIndexOf('@', authorityEnd - 1);
        if (atIndex <= authorityStart) {
            return rawUrl;
        }
        return rawUrl.substring(0, authorityStart) + REDACTED_VALUE + rawUrl.substring(atIndex);
    }

    // 判断参数是不是不带等号的敏感标志（例如 --token），它的下一项就是密钥值
    private static boolean isSensitiveFlag(String arg) {
        if (!arg.startsWith("-") || arg.contains("=")) {
            return false;
        }
        String normalized = arg.replaceFirst("^-+", "").toLowerCase(Locale.ROOT);
        return SENSITIVE_FLAGS.contains(normalized);
    }

    // 清洗单个参数：--token=xxx 直接遮右边，其它交给通用脱敏器扫一遍
    private static String scrubSingleArg(String arg) {
        int equalsIndex = arg.indexOf('=');
        if (equalsIndex <= 0 || equalsIndex >= arg.length() - 1) return SecretScrubber.scrub(arg);
        String key = arg.substring(0, equalsIndex).replaceFirst("^-+", "").toLowerCase(Locale.ROOT);
        if (SENSITIVE_FLAGS.contains(key)) return arg.substring(0, equalsIndex + 1) + REDACTED_VALUE;
        return SecretScrubber.scrub(arg);
    }
}
