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

    private static final int MAX_PLACEHOLDER_DIGITS = 4; // 占位词风格令牌最多容忍的数字个数
    private static final int MAX_PLACEHOLDER_WORD_LEN = 14; // 占位词单段最大长度，超过视为不透明随机串
    private static final int MIN_OPAQUE_SEGMENT_LEN = 12; // 判定高熵随机段的最小分段长度
    private static final int MIN_OPAQUE_DISTINCT_CHARS = 6; // 判定高熵随机段的最小不同字符种类数
    private static final List<String> SAFE_VALUE_PREFIXES = List.of(
            "${", "$", "process.env.", "System.get", "os.environ", "os.getenv"); // 代码/模板里的环境变量引用前缀

    private OutboundTokenClassifier() {
    }

    /**
     * 判断匹配到的 Bearer / Basic 认证片段是否属于需要出站脱敏的真实凭据
     */
    static boolean isOutboundAuthCredential(String input, int matchStart, String schemePrefix, String token) {
        // 先放行明显无害的占位词、模板变量和代码调用表达式
        if (isSimpleSafeValue(token)) {
            return false;
        }

        // 高置信结构（Basic user:pass、JWT、知名厂商前缀）无条件拦下，不用再猜
        boolean isBasic = schemePrefix.regionMatches(true, 0, "basic", 0, 5);
        if (isHighConfidenceAuthToken(token, isBasic)) {
            return true;
        }
        if (isBenignPlaceholderToken(token)) {
            return false;
        }

        // 兜底看随机熵特征；如果前面紧贴着 Authorization 头前缀，放宽一点判定门槛防漏网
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

    // 检查是否命中高置信凭据：Basic Base64 user:pass、标准三段 JWT 或已知服务商前缀
    private static boolean isHighConfidenceAuthToken(String token, boolean isBasic) {
        return (isBasic && isBasicUserPassBase64(token))
                || SecretPatterns.JWT.matcher(token).matches()
                || SecretPatterns.KNOWN_PREFIX.matcher(token).find();
    }

    // 判断是否为测试夹具或文档里的良性占位令牌（如 fake-token、sample_auth_key），避免误杀单测与文档
    private static boolean isBenignPlaceholderToken(String token) {
        // 纯小写单词（如 "token"）放行，但带 Base64 特征符（= + /）的绝不按占位词放过
        if (isPureLowercaseWord(token) || containsBase64Marker(token)) {
            return isPureLowercaseWord(token);
        }

        // 只要里面藏了一段高熵随机串就不算占位词；否则含测试词或全由短单词拼成的视为无害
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

    // 按字符多样性、字母数字混排与 Base64 末尾等号特征，判断普通位置上的令牌像不像真密钥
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

    // 紧跟在 Authorization 头后面的令牌阈值比普通正文更敏感（长度 16、多样性 10 即判真）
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

    // 校验 Basic 令牌解码后是不是可见 ASCII 的 "user:pass" 形式，区分真 Basic 凭据和普通英文词
    private static boolean isBasicUserPassBase64(String token) {
        // 标准 Base64 长度必须是 4 的倍数且至少 8 字符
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

        // 解码结果必须全是可打印 ASCII 且中间带冒号（用户名和密码均非空）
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

    // 往前偷看最多 32 个字符，判断当前位置前面是不是紧挨着 Authorization: / authorization= 头部
    private static boolean hasAuthorizationHeaderPrefix(String input, int matchStart) {
        int start = Math.max(0, matchStart - 32);
        String prefix = input.substring(start, matchStart);
        return SecretPatterns.AUTH_HEADER_PREFIX.matcher(prefix).find();
    }

    // 判断是否全由小写英文字母组成
    private static boolean isPureLowercaseWord(String token) {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return !token.isEmpty();
    }

    // 判断是否为明显无害的短值、词典占位符、环境变量模板、函数调用或星号/xxx 掩码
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

    // 判断 "Bearer xxx" / "Basic xxx" 整串字面量里携带的是不是良性测试占位符
    private static boolean isSafeAuthHeaderLiteral(String value) {
        // 先按第一个空格拆出 scheme 和后面的令牌体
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

        // 高置信真凭据绝不放行，其余再检查是不是占位词或安全表达式
        String token = value.substring(space + 1).strip();
        if (token.isEmpty() || token.indexOf(' ') >= 0 || isHighConfidenceAuthToken(token, isBasic)) {
            return false;
        }
        return isSimpleSafeValue(token) || isBenignPlaceholderToken(token);
    }

    // 剥掉一层外围单引号、双引号或转义双引号，拿到里面的真实值再做分类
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

    // 判断是否是 <placeholder> 或 ${ENV} / process.env.XXX 这类配置引用表达式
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

        // 一次性扫完整个令牌：统计不同字符数，并按 - / _ / . 切段逐段画像
        private static TokenProfile analyze(String token) {
            TokenProfile profile = new TokenProfile();
            profile.distinctChars = countDistinctAscii(token);

            // 循环边界走到 length()，把字符串末尾也当作分隔符顺带冲刷最后一段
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

        // 累加全局大小写字母和数字计数
        private void recordChar(char c) {
            if (isAsciiUpper(c)) {
                upper++;
            } else if (isAsciiLower(c)) {
                lower++;
            } else if (isAsciiDigit(c)) {
                digits++;
            }
        }

        // 分析单个分段：检查是否命中测试占位词、是否字母数字混排，以及是否像高熵随机串
        private void inspectSegment(String seg) {
            segments++;
            if (DUMMY_TOKEN_WORDS.contains(seg.toLowerCase(Locale.ROOT))) {
                hasDummyWord = true;
            }

            // 用位掩码一次算出本段里出现的大小写、数字和段内驼峰大写
            int mask = classifySegmentChars(seg);
            boolean segUpper = (mask & BIT_UPPER) != 0;
            boolean segLower = (mask & BIT_LOWER) != 0;
            boolean segDigit = (mask & BIT_DIGIT) != 0;
            if ((mask & BIT_INTERNAL_UPPER) != 0) {
                hasInternalUpper = true;
            }

            // 更新混排、短词与高熵段标志（高熵段优先一票否决占位词豁免）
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

        // 统计分段内的字符类型位掩码（顺便标记非首字符的大写，用来识别驼峰或随机串）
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

        // 统计字符串里出现过的不同 ASCII 字符个数，用于衡量随机多样性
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
