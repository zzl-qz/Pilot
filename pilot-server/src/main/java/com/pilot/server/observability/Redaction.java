package com.pilot.server.observability;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.SecretScrubber;

/**
 * 诊断输出脱敏工具。
 * 在复用 SecretScrubber 统一密钥规则的基础上，补充覆盖 Cookie、全方案 Authorization、
 * 引号凭据、JSON 敏感字段、配对码、URL 单凭据及跨平台用户主目录路径，并提供安全截断。
 */
public final class Redaction {

    private static final int MAX_LENGTH = 2_000; // text() 输出截断上限
    private static final String MASK = "***"; // 脱敏替换掩码
    private static final String MASK_LIT = Matcher.quoteReplacement(MASK); // 正则替换字面量掩码
    private static final String ESCAPED_QUOTE_GUARD = "\t\uE000"; // 双层转义 JSON 引号保护占位符

    private static final Pattern PAIRING_URI = Pattern.compile("(?i)\\bpilot://pair/[A-Za-z0-9_-]{8,}"); // 手机配对链接
    // 严格线性 O(N) + 占有量词：跳过成对 \\ 而不吞掉 JSON 转义引号 \" 或换行 \n，杜绝 ReDoS、递归爆栈与语法破坏
    private static final Pattern AUTHORIZATION_HEADER = Pattern.compile(
        "(?i)(\\bauthorization[\\t ]*:[\\t ]*)(?!(?:(?:bearer|basic|token|apikey|digest|aws4-hmac-sha256)[\\t ]+)?\\*{3})"
            + "((?:(?:bearer|basic|token|apikey|digest|aws4-hmac-sha256)[\\t ]+)?)"
            + "(?:[^\\s\"',}|\\\\]++|\\\\\\\\)++(?:[ \\t]++(?:[^\\s\"',}|\\\\]++|\\\\\\\\)++)*+");
    private static final Pattern COOKIE_HEADER =
        Pattern.compile("(?i)(^|[\\r\\n\\t \"'])((?:set-)?cookie[\\t ]*:[\\t ]*)(?!\\*{3})"
            + "(?:[^\\s\"|\\\\]++|\\\\\\\\)++(?:[ \\t]++(?:[^\\s\"|\\\\]++|\\\\\\\\)++)*+");
    private static final Pattern JSON_EXTRA_SECRET = Pattern
        .compile("(?i)(\"(?:cookie|set-cookie|x-pilot-token|x-pilot-control-token|aws_access_key_id|aws_session_token|"
            + "controltoken|id_token|token)\"\\s*:\\s*\")((?:[^\"\\\\]|\\\\.)(?:[^\"\\\\]++|\\\\.)++)(\")");
    private static final Pattern ESCAPED_JSON_EXTRA_SECRET = Pattern
        .compile("(?i)(\\\\\\\"(?:authorization|cookie|set-cookie|x-pilot-token|x-pilot-control-token|private[_-]?key|"
            + "passwd|controltoken|id_token)\\\\\\\"\\s*:\\s*\\\\\\\")((?:[^\\\\]|\\\\(?!\"))(?:[^\\\\]++|\\\\(?!\"))++)(\\\\\\\")");
    private static final Pattern ESCAPED_QUOTED_SECRET_EQ =
        Pattern.compile("(?i)(\\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|"
            + "refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|"
            + "secret|token|controltoken)\\s*[=:]\\s*)(\\\\\\\")((?!\\*{3}\\\\\\\")(?:[^\\\\\\r\\n]|\\\\(?!\"))(?:[^\\\\\\r\\n]++|\\\\(?!\"))++)(\\\\\\\")");
    private static final Pattern QUOTED_SECRET_EQ =
        Pattern.compile("(?i)(\\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|"
            + "refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|"
            + "secret|token|controltoken)\\s*[=:]\\s*)([\"'])(?!\\*{3}\\2)((?:[^\"'\\\\\\r\\n]|\\\\.)(?:[^\"'\\\\\\r\\n]++|\\\\.)++)\\2");
    private static final Pattern PLAIN_SECRET_KV =
        Pattern.compile("(?i)(\\b(?:api[_-]?key|apikey|x-api-key|x-pilot-token|x-pilot-control-token|access[_-]?token|"
            + "refresh[_-]?token|client[_-]?secret|private[_-]?key|password|passwd|secret|token|controltoken|"
            + "aws_secret_access_key|aws_session_token)\\s*[=:]\\s*)(?!\\*{3}(?:[\\s\"',;&})\\\\]|$))"
            + "[^\\s\"',;&})\\\\]{4,}");
    private static final Pattern URL_CREDENTIALS_ALL = Pattern
        .compile("(?i)\\b((?:https?|wss?|socks5?|s?ftp|ssh|postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|rediss?|amqps?)://)"
            + "(?!\\*{3}@)([^:/@\\s\"'<>\\\\]+(?::[^/@\\s\"'<>\\\\]*)?)@");
    private static final Pattern QUERY_EXTRA_SECRET =
        Pattern.compile("(?i)([?&#](?:controltoken|x-pilot-token|x-pilot-control-token|cookie|set-cookie)=)"
            + "(?!\\*{3}(?:[&#\\s\"',}\\\\]|$))[^&#\\s\"',}\\\\]+");
    private static final Pattern EXTRA_KNOWN_PREFIX =
        Pattern.compile("(?<![A-Za-z0-9_-])(?:ASIA[0-9A-Z]{16}|xapp-[A-Za-z0-9-]{10,}|npm_[A-Za-z0-9]{12,}|"
            + "pypi-[A-Za-z0-9_-]{16,}|(?:rk|sk)_(?:live|test)_[A-Za-z0-9]{12,}|whsec_[A-Za-z0-9]{12,})");
    private static final Pattern POSIX_HOME_PATH = Pattern
        .compile("(?<![A-Za-z0-9_.-])(/(?:Users|home)/)(?!\\*{3}(?:[/\\s\"',;)\\]}\\\\]|$))([^/\\s\"',;)\\]}\\\\]+)");
    private static final Pattern WINDOWS_HOME_PATH = Pattern
        .compile("(?i)([A-Za-z]:\\\\{1,2}Users\\\\{1,2})(?!\\*{3}(?:[\\\\/\"'\\s,;)\\]}]|$))([^\\\\/\"'\\s,;)\\]}]+)");

    private Redaction() {
    }

    /** 完整脱敏但不截断，供诊断导出树节点兜底扫描使用。 */
    public static String scrub(String value) {
        return scrub(value, System.getProperty("user.home", ""));
    }

    /** 可注入用户主目录的脱敏入口，便于跨平台离线单测。 */
    static String scrub(String value, String userHome) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        // 先替换完整 userHome（兼容 Windows 含空格用户名），避免通用路径正则截断后半段漏泄
        String result = scrubCustomUserHome(value, userHome);
        // 在 SecretScrubber 之前处理带空格引号值、多词 Authorization、Cookie 与单凭据 URL
        result = PAIRING_URI.matcher(result).replaceAll("pilot://pair/" + MASK_LIT);
        result = URL_CREDENTIALS_ALL.matcher(result).replaceAll("$1" + MASK_LIT + "@");
        result = AUTHORIZATION_HEADER.matcher(result).replaceAll("$1$2" + MASK_LIT);
        result = COOKIE_HEADER.matcher(result).replaceAll("$1$2" + MASK_LIT);
        result = JSON_EXTRA_SECRET.matcher(result).replaceAll("$1" + MASK_LIT + "$3");
        result = ESCAPED_JSON_EXTRA_SECRET.matcher(result).replaceAll("$1" + MASK_LIT + "$3");
        result = ESCAPED_QUOTED_SECRET_EQ.matcher(result).replaceAll("$1$2" + MASK_LIT + "$4");
        result = QUOTED_SECRET_EQ.matcher(result).replaceAll("$1$2" + MASK_LIT + "$2");
        result = QUERY_EXTRA_SECRET.matcher(result).replaceAll("$1" + MASK_LIT);
        result = PLAIN_SECRET_KV.matcher(result).replaceAll("$1" + MASK_LIT);
        result = EXTRA_KNOWN_PREFIX.matcher(result).replaceAll(MASK_LIT);
        // 保护双层转义 JSON 中紧贴转义引号前的 ***\"，避免底层规则吞掉反斜杠
        boolean guarded = result.contains(MASK + "\\\"");
        if (guarded) {
            result = result.replace(MASK + "\\\"", MASK + ESCAPED_QUOTE_GUARD + "\\\"");
        }
        result = SecretScrubber.scrub(result);
        if (guarded) {
            result = result.replace(MASK + ESCAPED_QUOTE_GUARD + "\\\"", MASK + "\\\"");
        }
        result = POSIX_HOME_PATH.matcher(result).replaceAll("$1" + MASK_LIT);
        result = WINDOWS_HOME_PATH.matcher(result).replaceAll("$1" + MASK_LIT);
        return result;
    }

    /** 先在完整文本中找到并遮掉密钥，再截短，避免半截密钥躲过识别。 */
    public static String text(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        String result = scrub(value);
        return result.length() <= MAX_LENGTH ? result : result.substring(0, MAX_LENGTH) + "…";
    }

    /** 自定义用户目录既可能是原始路径，也可能已经在 JSON 里转义过。 */
    private static String scrubCustomUserHome(String text, String userHome) {
        if (userHome == null || userHome.isBlank() || userHome.length() < 3) {
            return text;
        }
        String normalized = userHome.strip();
        String result = text.replace(normalized, "~");
        String escaped = normalized.replace("\\", "\\\\");
        if (!escaped.equals(normalized)) {
            result = result.replace(escaped, "~");
        }
        return result;
    }
}
