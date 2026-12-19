package com.pilot.core.util;

import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一的凭证与密钥脱敏器，供模型出站 DLP 门禁、请求落盘、错误摘要、命令输出与诊断导出共享。
 *
 * <p>覆盖常见令牌格式（Bearer/Basic、键值与 JSON 密钥字段、国内外主流云与模型服务商前缀、
 * 飞书/钉钉/企业微信/Slack Webhook URL、PEM 私钥块、URL 内嵌口令）。
 * 脱敏只是纵深防御的一层，仍应优先避免把密钥写入日志或事件存储。
 */
public final class SecretScrubber {
    private static final String MASK = "***";
    private static final String REDACTED_KEY_PLACEHOLDER = "[REDACTED_PRIVATE_KEY]";

    private static final Pattern PEM_PRIVATE_KEY =
        Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern FEISHU_WEBHOOK = Pattern
        .compile("(?i)(https?://open\\.(?:feishu\\.cn|larksuite\\.com)/open-apis/bot/v2/hook/)([A-Za-z0-9_-]{8,})");
    private static final Pattern DINGTALK_WEBHOOK = Pattern.compile(
        "(?i)(https?://oapi\\.dingtalk\\.com/robot/send\\?[^\\s\"'<>]*?(?:access_token|sign)=)([^\\s\"'&<>]{8,})");
    private static final Pattern WECOM_WEBHOOK = Pattern
        .compile("(?i)(https?://qyapi\\.weixin\\.qq\\.com/cgi-bin/webhook/send\\?[^\\s\"'<>]*?key=)([^\\s\"'&<>]{8,})");
    private static final Pattern SLACK_WEBHOOK =
        Pattern.compile("(?i)(https?://hooks\\.slack\\.com/services/)[A-Za-z0-9]+/[A-Za-z0-9]+/[A-Za-z0-9]{12,}");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)(\\b(?:bearer|basic)\\s+)([A-Za-z0-9._~+/=-]{6,})");
    private static final Pattern AUTH_HEADER_PREFIX =
        Pattern.compile("(?i)(?:^|[\\r\\n\\s\"'{,(])authorization\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?$");
    private static final Pattern URL_CREDENTIALS = Pattern.compile(
        "(?i)\\b((?:https?|socks5?|ftp|postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|rediss?|amqps?)://)([^:/@\\s]+):([^/@\\s]{2,})@");
    private static final Pattern JSON_SECRET = Pattern.compile(
        "(?i)(\"(?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|secret|client[_-]?secret|"
            + "private[_-]?key|password|passwd|authorization|cookie|set-cookie)\"\\s*:\\s*\")([^\"]{4,})(\")");
    private static final Pattern QUOTED_SECRET = Pattern.compile(
        "(?i)((?:'|\")?(?:api[_-]?key|apikey|secret|token|password|cookie)(?:'|\")?\\s*:\\s*)(['\"])([^'\"]{4,})\\2");
    private static final Pattern ESCAPED_JSON_SECRET = Pattern.compile(
        "(?i)(\\\\\\\"(?:api[_-]?key|apikey|secret|token|password|cookie|set-cookie)\\\\\\\"\\s*:\\s*\\\\\\\")([^\\\\\\\"]{4,})(\\\\\\\")");
    private static final Pattern CLI_FLAG =
        Pattern.compile("(?i)(?<![A-Za-z0-9_-])(--?(?:password|passwd|token|secret|api[-_]?key|access[-_]?key)[= \\t]+)"
            + "(?!\\\\?[\"']?\\*{3}\\\\?[\"']?(?=[\\s\"',;&}\\]（）()]|$))"
            + "(\\\\\"[^\\\\\"\\r\\n]+\\\\\"|\"(?!\\s*[,}\\]])[^\"\\r\\n]+\"|'[^'\\r\\n]+'|[^\\s\"',;&}\\]（）()]+)");
    private static final Pattern KEY_VALUE = Pattern
        .compile("(?i)((?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|token|secret|"
            + "client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|aws_secret_access_key)\\s*[=:]\\s*)([\\\"']?)([^\\s\\\"',;&}（）()]{4,})");
    /** 出站场景专用的环境变量/配置赋值模式：限定高置信凭据键名或显式字面量，避免误杀源码里的变量赋值。 */
    private static final Pattern OUTBOUND_ENV_ASSIGNMENT = Pattern.compile(
        "(?m)(?<![A-Za-z0-9_])((?:[A-Z][A-Z0-9_]*_)?(?:API_KEY|ACCESS_KEY_SECRET|SECRET_KEY|SECRET_ACCESS_KEY|CLIENT_SECRET|"
            + "PRIVATE_KEY|ACCESS_TOKEN|REFRESH_TOKEN|AUTH_TOKEN|BOT_TOKEN|DB_PASSWORD|DATABASE_PASSWORD|REDIS_PASSWORD|"
            + "PASSWORD|PASSWD|APP_SECRET)\\s*=\\s*)([\"']?)([^\\s\"',;&}（）()]{6,})\\2");
    private static final Pattern AZURE_ACCOUNT_KEY =
        Pattern.compile("(?i)(?<![A-Za-z0-9_])(accountkey\\s*[=:]\\s*)([\"']?)([^\\s\"',;&}]{8,})");
    private static final Pattern SAS_SIGNATURE =
        Pattern.compile("(?i)(?<![A-Za-z0-9_])(sig\\s*=\\s*)([\"']?)([A-Za-z0-9%+/_=-]{16,})");
    private static final Pattern JWT =
        Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    private static final Pattern KNOWN_PREFIX = Pattern
        .compile("(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{8,}|"
            + "(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Za-z0-9_-])|"
            + "LTAI(?=[A-Za-z0-9]{12,26}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{12,26}|"
            + "AKID(?=[A-Za-z0-9]{16,40}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{16,40}|"
            + "AKLT(?=[A-Za-z0-9_-]{16,}(?![A-Za-z0-9_-]))(?=[A-Za-z_-]*[0-9])[A-Za-z0-9_-]{16,}|"
            + "AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{10,}|"
            + "glpat-[A-Za-z0-9_-]{10,}|hf_[A-Za-z0-9]{12,}|npm_[A-Za-z0-9]{12,}|pypi-[A-Za-z0-9_-]{16,}|"
            + "(?:rk|sk)_(?:live|test)_[A-Za-z0-9]{12,}|whsec_[A-Za-z0-9]{12,})");

    private static final Set<String> SAFE_PLACEHOLDER_VALUES = Set.of("***", "[redacted]", "redacted", "null", "none",
        "true", "false", "string", "number", "boolean", "object", "undefined", "empty", "default", "example", "sample",
        "changeme", "placeholder", "your_api_key", "your-api-key", "your_secret", "your-secret", "your_token",
        "your-token", "your_password", "your-password", "password", "secret", "token", "apikey", "api_key");
    /** 测试夹具与占位令牌常见词：仅在不含高熵随机段、且非 JWT/已知服务商前缀时用于降低出站误杀。 */
    private static final Set<String> DUMMY_TOKEN_WORDS = Set.of("test", "fake", "dummy", "mock", "example", "sample",
        "placeholder", "stub", "fixture", "demo", "invalid", "expired", "malformed", "redacted", "changeme", "your",
        "todo", "xxx", "foobar", "nonexistent", "missing");
    private static final int MAX_PLACEHOLDER_DIGITS = 4;
    private static final int MAX_PLACEHOLDER_WORD_LEN = 14;
    private static final int MIN_OPAQUE_SEGMENT_LEN = 12;
    private static final int MIN_OPAQUE_DISTINCT_CHARS = 6;
    private static final List<String> SAFE_VALUE_PREFIXES =
        List.of("${", "$", "process.env.", "System.get", "os.environ", "os.getenv");

    /** 出站 DLP 文本扫描结果：包含确定性脱敏后的文本、命中计数与脱敏类别。 */
    public record OutboundScanResult(String text, int hitCount, Set<String> categories) {
    }

    private SecretScrubber() {
    }

    /** 替换文本中的常见密钥与凭据片段；空入参返回空串。 */
    public static String scrub(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        String result = PEM_PRIVATE_KEY.matcher(value).replaceAll(REDACTED_KEY_PLACEHOLDER);
        result = scrubWebhooks(result);
        result = URL_CREDENTIALS.matcher(result).replaceAll("$1$2:" + MASK + "@");
        result = AUTH_SCHEME.matcher(result).replaceAll("$1" + MASK);
        result = JSON_SECRET.matcher(result).replaceAll("$1" + MASK + "$3");
        result = ESCAPED_JSON_SECRET.matcher(result).replaceAll("$1" + MASK + "$3");
        result = QUOTED_SECRET.matcher(result).replaceAll("$1$2" + MASK + "$2");
        result = CLI_FLAG.matcher(result).replaceAll("$1" + MASK);
        result = KEY_VALUE.matcher(result).replaceAll("$1$2" + MASK);
        result = AZURE_ACCOUNT_KEY.matcher(result).replaceAll("$1$2" + MASK);
        result = SAS_SIGNATURE.matcher(result).replaceAll("$1$2" + MASK);
        result = JWT.matcher(result).replaceAll(MASK);
        result = KNOWN_PREFIX.matcher(result).replaceAll(MASK);
        return result;
    }

    /** 文本是否包含明文密钥或认证凭据特征（用于高危外发预检）。 */
    public static boolean containsSecretPattern(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return containsHighConfidenceSecret(value) || JSON_SECRET.matcher(value).find()
            || ESCAPED_JSON_SECRET.matcher(value).find() || QUOTED_SECRET.matcher(value).find()
            || CLI_FLAG.matcher(value).find() || KEY_VALUE.matcher(value).find();
    }

    /** 文本是否包含高置信度外部密钥/私钥/令牌特征（不含通用表单 password/token/cookie 字段，用于本机回环调试防误报）。 */
    public static boolean containsHighConfidenceSecret(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return PEM_PRIVATE_KEY.matcher(value).find() || containsWebhookSecret(value)
            || AUTH_SCHEME.matcher(value).find() || URL_CREDENTIALS.matcher(value).find()
            || KNOWN_PREFIX.matcher(value).find() || AZURE_ACCOUNT_KEY.matcher(value).find()
            || SAS_SIGNATURE.matcher(value).find() || JWT.matcher(value).find();
    }

    /**
     * 面向外部 LLM 出站请求的精确脱敏：仅对真实凭据字面量与高置信凭据格式执行确定性占位符替换，
     * 严防误杀源码标识符、函数调用表达式、Git SHA 与 UUID。
     */
    public static OutboundScanResult scrubForOutbound(String value) {
        if (value == null || value.isEmpty()) {
            return new OutboundScanResult(value == null ? "" : value, 0, Set.of());
        }
        Set<String> categories = new LinkedHashSet<>();
        int[] hits = {0};
        String result = value;

        result = replaceCounting(PEM_PRIVATE_KEY, result, REDACTED_KEY_PLACEHOLDER, "private_key", hits, categories);
        result = replaceCounting(FEISHU_WEBHOOK, result, "$1" + MASK, "webhook_url", hits, categories);
        result = replaceLoopCounting(DINGTALK_WEBHOOK, result, "$1" + MASK, "webhook_url", hits, categories);
        result = replaceLoopCounting(WECOM_WEBHOOK, result, "$1" + MASK, "webhook_url", hits, categories);
        result = replaceCounting(SLACK_WEBHOOK, result, "$1" + MASK, "webhook_url", hits, categories);
        result = replaceCounting(URL_CREDENTIALS, result, "$1$2:" + MASK + "@", "url_credentials", hits, categories);
        result = replaceOutboundAuthScheme(result, hits, categories);
        result = replaceCounting(KNOWN_PREFIX, result, MASK, "provider_key", hits, categories);
        result = replaceCounting(JWT, result, MASK, "jwt", hits, categories);
        result = replaceCounting(AZURE_ACCOUNT_KEY, result, "$1$2" + MASK, "cloud_signature", hits, categories);
        result = replaceCounting(SAS_SIGNATURE, result, "$1$2" + MASK, "cloud_signature", hits, categories);
        result = replaceFilteredGroup(JSON_SECRET, result, 2, "$1" + MASK + "$3", "secret_field", hits, categories);
        result =
            replaceFilteredGroup(ESCAPED_JSON_SECRET, result, 2, "$1" + MASK + "$3", "secret_field", hits, categories);
        result = replaceFilteredGroup(CLI_FLAG, result, 2, "$1" + MASK, "cli_secret", hits, categories);
        result = replaceFilteredGroup(OUTBOUND_ENV_ASSIGNMENT, result, 3, "$1$2" + MASK + "$2", "env_secret", hits,
            categories);

        return new OutboundScanResult(result, hits[0], hits[0] == 0 ? Set.of() : Set.copyOf(categories));
    }

    private static String scrubWebhooks(String input) {
        String result = FEISHU_WEBHOOK.matcher(input).replaceAll("$1" + MASK);
        result = replaceLoop(DINGTALK_WEBHOOK, result, "$1" + MASK);
        result = replaceLoop(WECOM_WEBHOOK, result, "$1" + MASK);
        return SLACK_WEBHOOK.matcher(result).replaceAll("$1" + MASK);
    }

    private static boolean containsWebhookSecret(String input) {
        return FEISHU_WEBHOOK.matcher(input).find() || DINGTALK_WEBHOOK.matcher(input).find()
            || WECOM_WEBHOOK.matcher(input).find() || SLACK_WEBHOOK.matcher(input).find();
    }

    private static String replaceLoop(Pattern pattern, String input, String replacement) {
        String current = input;
        for (int i = 0; i < 4; i++) {
            String next = pattern.matcher(current).replaceAll(replacement);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String replaceCounting(Pattern pattern, String input, String replacement, String category,
        int[] hits, Set<String> categories) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) {
            return input;
        }
        StringBuilder out = new StringBuilder();
        do {
            hits[0]++;
            categories.add(category);
            matcher.appendReplacement(out, replacement);
        } while (matcher.find());
        matcher.appendTail(out);
        return out.toString();
    }

    private static String replaceLoopCounting(Pattern pattern, String input, String replacement, String category,
        int[] hits, Set<String> categories) {
        String current = input;
        for (int i = 0; i < 4; i++) {
            int before = hits[0];
            String next = replaceCounting(pattern, current, replacement, category, hits, categories);
            if (hits[0] == before || next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String replaceFilteredGroup(Pattern pattern, String input, int valueGroup, String replacement,
        String category, int[] hits, Set<String> categories) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) {
            return input;
        }
        StringBuilder out = new StringBuilder();
        boolean changed = false;
        do {
            String candidate = matcher.group(valueGroup);
            if (isSafeNonSecretValue(candidate)) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
            } else {
                hits[0]++;
                categories.add(category);
                changed = true;
                matcher.appendReplacement(out, replacement);
            }
        } while (matcher.find());
        if (!changed) {
            return input;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String replaceOutboundAuthScheme(String input, int[] hits, Set<String> categories) {
        Matcher matcher = AUTH_SCHEME.matcher(input);
        if (!matcher.find()) {
            return input;
        }
        StringBuilder out = new StringBuilder();
        boolean changed = false;
        do {
            String schemePrefix = matcher.group(1);
            String token = matcher.group(2);
            if (isOutboundAuthCredential(input, matcher.start(), schemePrefix, token)) {
                hits[0]++;
                categories.add("auth_header");
                changed = true;
                matcher.appendReplacement(out, "$1" + MASK);
            } else {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
            }
        } while (matcher.find());
        if (!changed) {
            return input;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean isOutboundAuthCredential(String input, int matchStart, String schemePrefix, String token) {
        if (isSimpleSafeValue(token)) {
            return false;
        }
        boolean isBasic = schemePrefix.regionMatches(true, 0, "basic", 0, 5);
        if (isHighConfidenceAuthToken(token, isBasic)) {
            return true;
        }
        if (isBenignPlaceholderToken(token)) {
            return false;
        }
        if (isLikelyCredentialToken(token)) {
            return true;
        }
        return hasAuthorizationHeaderPrefix(input, matchStart) && looksLikeHeaderSecret(token);
    }

    private static boolean isHighConfidenceAuthToken(String token, boolean isBasic) {
        return (isBasic && isBasicUserPassBase64(token)) || JWT.matcher(token).matches()
            || KNOWN_PREFIX.matcher(token).find();
    }

    private static boolean isBenignPlaceholderToken(String token) {
        if (isPureLowercaseWord(token) || containsBase64Marker(token)) {
            return isPureLowercaseWord(token);
        }
        TokenProfile profile = TokenProfile.analyze(token);
        if (profile.hasHighEntropySegment) {
            return false;
        }
        if (profile.hasDummyWord) {
            return true;
        }
        return profile.segments >= 2 && !profile.hasMixedAlphaNumSegment && !profile.hasInternalUpper
            && profile.allShortWords && profile.digits <= MAX_PLACEHOLDER_DIGITS;
    }

    private static boolean containsBase64Marker(String token) {
        return token.indexOf('=') >= 0 || token.indexOf('+') >= 0 || token.indexOf('/') >= 0;
    }

    private static boolean isLikelyCredentialToken(String token) {
        if (token.length() < 8) {
            return false;
        }
        TokenProfile profile = TokenProfile.analyze(token);
        if (profile.hasMixedAlphaNumSegment && profile.distinctChars >= 5) {
            return true;
        }
        if (token.endsWith("=") && profile.upper > 0 && profile.lower > 0) {
            return true;
        }
        return token.length() >= 20 && profile.upper >= 4 && profile.lower >= 4 && profile.distinctChars >= 12;
    }

    private static boolean looksLikeHeaderSecret(String token) {
        if (token.length() < 8) {
            return false;
        }
        TokenProfile profile = TokenProfile.analyze(token);
        if (profile.digits > 0 && profile.distinctChars >= 5) {
            return true;
        }
        if (token.endsWith("=") && profile.upper > 0 && profile.lower > 0) {
            return true;
        }
        return token.length() >= 16 && profile.upper >= 4 && profile.lower >= 4 && profile.distinctChars >= 10;
    }

    private static boolean isBasicUserPassBase64(String token) {
        if (token.length() < 8 || (token.length() & 3) != 0) {
            return false;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(token);
        } catch (IllegalArgumentException notBase64) {
            return false;
        }
        if (decoded.length < 3) {
            return false;
        }
        int colonIdx = -1;
        for (int i = 0; i < decoded.length; i++) {
            int b = decoded[i] & 0xFF;
            if (b < 0x20 || b > 0x7E) {
                return false;
            }
            if (b == ':' && colonIdx < 0) {
                colonIdx = i;
            }
        }
        return colonIdx > 0 && colonIdx < decoded.length - 1;
    }

    private static boolean hasAuthorizationHeaderPrefix(String input, int matchStart) {
        int start = Math.max(0, matchStart - 32);
        String prefix = input.substring(start, matchStart);
        return AUTH_HEADER_PREFIX.matcher(prefix).find();
    }

    private static boolean isPureLowercaseWord(String token) {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return !token.isEmpty();
    }

    private static boolean isSafeNonSecretValue(String rawValue) {
        if (rawValue == null) {
            return true;
        }
        String stripped = stripOuterQuotes(rawValue.strip());
        return isSimpleSafeValue(stripped) || isSafeAuthHeaderLiteral(stripped);
    }

    private static boolean isSimpleSafeValue(String value) {
        if (value == null) {
            return true;
        }
        String stripped = stripOuterQuotes(value.strip());
        if (stripped.length() < 4) {
            return true;
        }
        String lower = stripped.toLowerCase(Locale.ROOT);
        if (SAFE_PLACEHOLDER_VALUES.contains(lower) || isEnvOrTemplateExpression(stripped)) {
            return true;
        }
        // 避免误杀常见代码成员访问与函数调用（如 req.getPassword()、config.apiKey）
        if (stripped.contains("(") && stripped.contains(")")) {
            return true;
        }
        return lower.matches("x{3,}|\\*{3,}");
    }

    private static boolean isSafeAuthHeaderLiteral(String value) {
        int space = value.indexOf(' ');
        if (space <= 0 || space >= value.length() - 1) {
            return false;
        }
        String scheme = value.substring(0, space);
        boolean isBearer = "bearer".equalsIgnoreCase(scheme);
        boolean isBasic = "basic".equalsIgnoreCase(scheme);
        if (!isBearer && !isBasic) {
            return false;
        }
        String token = value.substring(space + 1).strip();
        if (token.isEmpty() || token.indexOf(' ') >= 0 || isHighConfidenceAuthToken(token, isBasic)) {
            return false;
        }
        return isSimpleSafeValue(token) || isBenignPlaceholderToken(token);
    }

    private static String stripOuterQuotes(String value) {
        if (value.startsWith("\\\"") && value.endsWith("\\\"") && value.length() >= 4) {
            return value.substring(2, value.length() - 2).strip();
        }
        boolean doubleQuoted = value.startsWith("\"") && value.endsWith("\"");
        boolean singleQuoted = value.startsWith("'") && value.endsWith("'");
        if ((doubleQuoted || singleQuoted) && value.length() >= 2) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    private static boolean isEnvOrTemplateExpression(String value) {
        if (value.startsWith("<") && value.endsWith(">")) {
            return true;
        }
        for (String prefix : SAFE_VALUE_PREFIXES) {
            if (value.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static final class TokenProfile {
        private static final int BIT_UPPER = 1;
        private static final int BIT_LOWER = 2;
        private static final int BIT_DIGIT = 4;
        private static final int BIT_INTERNAL_UPPER = 8;

        private int upper;
        private int lower;
        private int digits;
        private int distinctChars;
        private int segments;
        private boolean hasDummyWord;
        private boolean hasMixedAlphaNumSegment;
        private boolean hasHighEntropySegment;
        private boolean hasInternalUpper;
        private boolean allShortWords = true;

        private static TokenProfile analyze(String token) {
            TokenProfile profile = new TokenProfile();
            profile.distinctChars = countDistinctAscii(token);
            int segStart = 0;
            for (int i = 0; i <= token.length(); i++) {
                boolean boundary = i == token.length() || isSegmentSeparator(token.charAt(i));
                if (!boundary) {
                    profile.recordChar(token.charAt(i));
                    continue;
                }
                if (i > segStart) {
                    profile.inspectSegment(token.substring(segStart, i));
                }
                segStart = i + 1;
            }
            return profile;
        }

        private void recordChar(char c) {
            if (isAsciiUpper(c)) {
                upper++;
            } else if (isAsciiLower(c)) {
                lower++;
            } else if (isAsciiDigit(c)) {
                digits++;
            }
        }

        private void inspectSegment(String seg) {
            segments++;
            if (DUMMY_TOKEN_WORDS.contains(seg.toLowerCase(Locale.ROOT))) {
                hasDummyWord = true;
            }
            int mask = classifySegmentChars(seg);
            boolean segUpper = (mask & BIT_UPPER) != 0;
            boolean segLower = (mask & BIT_LOWER) != 0;
            boolean segDigit = (mask & BIT_DIGIT) != 0;
            if ((mask & BIT_INTERNAL_UPPER) != 0) {
                hasInternalUpper = true;
            }
            boolean segLetter = segUpper || segLower;
            if (segLetter && segDigit) {
                hasMixedAlphaNumSegment = true;
            }
            if (segLetter && seg.length() > MAX_PLACEHOLDER_WORD_LEN) {
                allShortWords = false;
            }
            boolean mixedClasses = (segLetter && segDigit) || (segUpper && segLower);
            if (mixedClasses && seg.length() >= MIN_OPAQUE_SEGMENT_LEN
                && countDistinctAscii(seg) >= MIN_OPAQUE_DISTINCT_CHARS) {
                hasHighEntropySegment = true;
            }
        }

        private static int classifySegmentChars(String seg) {
            int mask = 0;
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                if (isAsciiUpper(c)) {
                    mask |= i > 0 ? (BIT_UPPER | BIT_INTERNAL_UPPER) : BIT_UPPER;
                } else if (isAsciiLower(c)) {
                    mask |= BIT_LOWER;
                } else if (isAsciiDigit(c)) {
                    mask |= BIT_DIGIT;
                }
            }
            return mask;
        }

        private static int countDistinctAscii(String text) {
            boolean[] seen = new boolean[128];
            int count = 0;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c < seen.length && !seen[c]) {
                    seen[c] = true;
                    count++;
                }
            }
            return count;
        }

        private static boolean isAsciiUpper(char c) {
            return c >= 'A' && c <= 'Z';
        }

        private static boolean isAsciiLower(char c) {
            return c >= 'a' && c <= 'z';
        }

        private static boolean isAsciiDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static boolean isSegmentSeparator(char c) {
            return c == '-' || c == '_' || c == '.';
        }
    }
}
