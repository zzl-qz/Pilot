package com.pilot.core.util;

import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 出站 DLP 候选凭据的置信度与误报过滤分类器
 * <p>
 * 结合字符集特征、分段熵值、Base64 校验与占位词词典，区分真实密钥与代码表达式、文档词组及测试夹具。
 */
final class OutboundTokenClassifier {

    private static final Set<String> SAFE_PLACEHOLDER_VALUES = Set.of(
            "***", "[redacted]", "redacted", "null", "none", "true", "false", "string", "number", "boolean",
            "object", "undefined", "empty", "default", "example", "sample", "changeme", "placeholder",
            "your_api_key", "your-api-key", "your_secret", "your-secret", "your_token", "your-token",
            "your_password", "your-password", "password", "secret", "token", "apikey", "api_key");

    // 测试夹具与占位令牌常见词：仅在不含高熵随机段、且非 JWT/已知服务商前缀时用于降低出站误杀
    private static final Set<String> DUMMY_TOKEN_WORDS = Set.of(
            "test", "fake", "dummy", "mock", "example", "sample", "placeholder", "stub", "fixture", "demo",
            "invalid", "expired", "malformed", "redacted", "changeme", "your", "todo", "xxx", "foobar",
            "nonexistent", "missing");

    private static final int MAX_PLACEHOLDER_DIGITS = 4;
    private static final int MAX_PLACEHOLDER_WORD_LEN = 14;
    private static final int MIN_OPAQUE_SEGMENT_LEN = 12;
    private static final int MIN_OPAQUE_DISTINCT_CHARS = 6;
    private static final List<String> SAFE_VALUE_PREFIXES = List.of(
            "${", "$", "process.env.", "System.get", "os.environ", "os.getenv");

    private OutboundTokenClassifier() {
    }

    /**
     * 判断匹配到的 Bearer / Basic 认证片段是否属于需要出站脱敏的真实凭据
     */
    static boolean isOutboundAuthCredential(String input, int matchStart, String schemePrefix, String token) {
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

    /**
     * 判断键值或 CLI 参数中的候选值是否属于明显安全的占位符、代码表达式或测试认证头字面量
     */
    static boolean isSafeNonSecretValue(String rawValue) {
        if (rawValue == null) {
            return true;
        }
        String stripped = stripOuterQuotes(rawValue.strip());
        return isSimpleSafeValue(stripped) || isSafeAuthHeaderLiteral(stripped);
    }

    private static boolean isHighConfidenceAuthToken(String token, boolean isBasic) {
        return (isBasic && isBasicUserPassBase64(token))
                || SecretPatterns.JWT.matcher(token).matches()
                || SecretPatterns.KNOWN_PREFIX.matcher(token).find();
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
        return profile.segments >= 2
                && !profile.hasMixedAlphaNumSegment
                && !profile.hasInternalUpper
                && profile.allShortWords
                && profile.digits <= MAX_PLACEHOLDER_DIGITS;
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
        return SecretPatterns.AUTH_HEADER_PREFIX.matcher(prefix).find();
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

    /**
     * 候选令牌的字符分布与分段熵值画像
     */
    private static class TokenProfile {

        private static final int BIT_UPPER = 1;
        private static final int BIT_LOWER = 2;
        private static final int BIT_DIGIT = 4;
        private static final int BIT_INTERNAL_UPPER = 8;

        private int upper; // 大写 ASCII 字母数
        private int lower; // 小写 ASCII 字母数
        private int digits; // 数字字符数
        private int distinctChars; // 不同 ASCII 字符种类数
        private int segments; // 按 - / _ / . 切分的分段数
        private boolean hasDummyWord; // 是否命中常见测试/占位词
        private boolean hasMixedAlphaNumSegment; // 是否存在字母与数字混排的分段
        private boolean hasHighEntropySegment; // 是否存在长且高字符多样性的不透明分段
        private boolean hasInternalUpper; // 是否存在段内驼峰大写字母
        private boolean allShortWords = true; // 所有字母段长度是否都在占位词阈值内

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
