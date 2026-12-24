package com.pilot.core.util;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 统一的凭证与密钥脱敏器，供模型出站 DLP 门禁、请求落盘、错误摘要、命令输出与诊断导出共享
 * <p>
 * 覆盖常见令牌格式（Bearer/Basic、键值与 JSON 密钥字段、国内外主流云与模型服务商前缀、
 * 飞书/钉钉/企业微信/Slack Webhook URL、PEM 私钥块、URL 内嵌口令）。
 * 脱敏只是纵深防御的一层，仍应优先避免把密钥写入日志或事件存储。
 */
public final class SecretScrubber {

    /**
     * 出站 DLP 文本扫描结果：包含确定性脱敏后的文本、命中计数与脱敏类别
     */
    public record OutboundScanResult(String text, int hitCount, Set<String> categories) {
    }

    private SecretScrubber() {
    }

    /**
     * 替换文本中的常见密钥与凭据片段；空入参返回空串
     */
    public static String scrub(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }

        // 先脱敏多行私钥块、IM Webhook 和带账号密码的 URL
        String result = SecretPatterns.PEM_PRIVATE_KEY.matcher(value)
                .replaceAll(SecretPatterns.REDACTED_KEY_PLACEHOLDER);
        result = scrubWebhooks(result);
        result = SecretPatterns.URL_CREDENTIALS.matcher(result).replaceAll("$1$2:" + SecretPatterns.MASK + "@");

        // 再脱敏认证头、JSON/CLI/键值对里的敏感字段，最后兜底扫云签名、JWT 和主流厂商前缀
        result = SecretPatterns.AUTH_SCHEME.matcher(result).replaceAll("$1" + SecretPatterns.MASK);
        result = SecretPatterns.JSON_SECRET.matcher(result).replaceAll("$1" + SecretPatterns.MASK + "$3");
        result = SecretPatterns.ESCAPED_JSON_SECRET.matcher(result).replaceAll("$1" + SecretPatterns.MASK + "$3");
        result = SecretPatterns.QUOTED_SECRET.matcher(result).replaceAll("$1$2" + SecretPatterns.MASK + "$2");
        result = SecretPatterns.CLI_FLAG.matcher(result).replaceAll("$1" + SecretPatterns.MASK);
        result = SecretPatterns.KEY_VALUE.matcher(result).replaceAll("$1$2" + SecretPatterns.MASK);
        result = SecretPatterns.AZURE_ACCOUNT_KEY.matcher(result).replaceAll("$1$2" + SecretPatterns.MASK);
        result = SecretPatterns.SAS_SIGNATURE.matcher(result).replaceAll("$1$2" + SecretPatterns.MASK);
        result = SecretPatterns.JWT.matcher(result).replaceAll(SecretPatterns.MASK);
        result = SecretPatterns.KNOWN_PREFIX.matcher(result).replaceAll(SecretPatterns.MASK);
        return result;
    }

    /**
     * 文本是否包含明文密钥或认证凭据特征（用于高危外发预检）
     */
    public static boolean containsSecretPattern(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return containsHighConfidenceSecret(value)
                || SecretPatterns.JSON_SECRET.matcher(value).find()
                || SecretPatterns.ESCAPED_JSON_SECRET.matcher(value).find()
                || SecretPatterns.QUOTED_SECRET.matcher(value).find()
                || SecretPatterns.CLI_FLAG.matcher(value).find()
                || SecretPatterns.KEY_VALUE.matcher(value).find();
    }

    /**
     * 文本是否包含高置信度外部密钥/私钥/令牌特征（不含通用表单 password/token/cookie 字段，用于本机回环调试防误报）
     */
    public static boolean containsHighConfidenceSecret(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return SecretPatterns.PEM_PRIVATE_KEY.matcher(value).find()
                || containsWebhookSecret(value)
                || SecretPatterns.AUTH_SCHEME.matcher(value).find()
                || SecretPatterns.URL_CREDENTIALS.matcher(value).find()
                || SecretPatterns.KNOWN_PREFIX.matcher(value).find()
                || SecretPatterns.AZURE_ACCOUNT_KEY.matcher(value).find()
                || SecretPatterns.SAS_SIGNATURE.matcher(value).find()
                || SecretPatterns.JWT.matcher(value).find();
    }

    /**
     * 面向外部 LLM 出站请求的精确脱敏：仅对真实凭据字面量与高置信凭据格式执行确定性占位符替换，
     * 严防误杀源码标识符、函数调用表达式、Git SHA 与 UUID
     */
    public static OutboundScanResult scrubForOutbound(String value) {
        if (value == null || value.isEmpty()) {
            return new OutboundScanResult(value == null ? "" : value, 0, Set.of());
        }
        Set<String> categories = new LinkedHashSet<>();
        int[] hits = {0};
        String result = value;

        // 1. 强结构凭据（私钥、Webhook、URL 口令、认证头、服务商前缀、JWT、云签名）
        result = replaceCounting(SecretPatterns.PEM_PRIVATE_KEY, result, SecretPatterns.REDACTED_KEY_PLACEHOLDER,
                "private_key", hits, categories);
        result = replaceCounting(SecretPatterns.FEISHU_WEBHOOK, result, "$1" + SecretPatterns.MASK,
                "webhook_url", hits, categories);
        result = replaceLoopCounting(SecretPatterns.DINGTALK_WEBHOOK, result, "$1" + SecretPatterns.MASK,
                "webhook_url", hits, categories);
        result = replaceLoopCounting(SecretPatterns.WECOM_WEBHOOK, result, "$1" + SecretPatterns.MASK,
                "webhook_url", hits, categories);
        result = replaceCounting(SecretPatterns.SLACK_WEBHOOK, result, "$1" + SecretPatterns.MASK,
                "webhook_url", hits, categories);
        result = replaceCounting(SecretPatterns.URL_CREDENTIALS, result, "$1$2:" + SecretPatterns.MASK + "@",
                "url_credentials", hits, categories);
        result = replaceOutboundAuthScheme(result, hits, categories);
        result = replaceCounting(SecretPatterns.KNOWN_PREFIX, result, SecretPatterns.MASK,
                "provider_key", hits, categories);
        result = replaceCounting(SecretPatterns.JWT, result, SecretPatterns.MASK,
                "jwt", hits, categories);
        result = replaceCounting(SecretPatterns.AZURE_ACCOUNT_KEY, result, "$1$2" + SecretPatterns.MASK,
                "cloud_signature", hits, categories);
        result = replaceCounting(SecretPatterns.SAS_SIGNATURE, result, "$1$2" + SecretPatterns.MASK,
                "cloud_signature", hits, categories);

        // 2. 弱结构字段（JSON 凭据字段、CLI 标志、高置信环境变量赋值）需经过占位符与代码表达式过滤
        result = replaceFilteredGroup(SecretPatterns.JSON_SECRET, result, 2, "$1" + SecretPatterns.MASK + "$3",
                "secret_field", hits, categories);
        result = replaceFilteredGroup(SecretPatterns.ESCAPED_JSON_SECRET, result, 2, "$1" + SecretPatterns.MASK + "$3",
                "secret_field", hits, categories);
        result = replaceFilteredGroup(SecretPatterns.CLI_FLAG, result, 2, "$1" + SecretPatterns.MASK,
                "cli_secret", hits, categories);
        result = replaceFilteredGroup(SecretPatterns.OUTBOUND_ENV_ASSIGNMENT, result, 3,
                "$1$2" + SecretPatterns.MASK + "$2", "env_secret", hits, categories);

        return new OutboundScanResult(result, hits[0], hits[0] == 0 ? Set.of() : Set.copyOf(categories));
    }

    /**
     * 脱敏飞书、钉钉、企微和 Slack 机器人 Webhook 里的 token/sign/key 参数
     */
    private static String scrubWebhooks(String input) {
        String result = SecretPatterns.FEISHU_WEBHOOK.matcher(input).replaceAll("$1" + SecretPatterns.MASK);
        result = replaceLoop(SecretPatterns.DINGTALK_WEBHOOK, result, "$1" + SecretPatterns.MASK);
        result = replaceLoop(SecretPatterns.WECOM_WEBHOOK, result, "$1" + SecretPatterns.MASK);
        return SecretPatterns.SLACK_WEBHOOK.matcher(result).replaceAll("$1" + SecretPatterns.MASK);
    }

    /**
     * 检查文本中是否出现任意主流 IM Webhook 密钥地址
     */
    private static boolean containsWebhookSecret(String input) {
        return SecretPatterns.FEISHU_WEBHOOK.matcher(input).find()
                || SecretPatterns.DINGTALK_WEBHOOK.matcher(input).find()
                || SecretPatterns.WECOM_WEBHOOK.matcher(input).find()
                || SecretPatterns.SLACK_WEBHOOK.matcher(input).find();
    }

    /**
     * 最多循环替换 4 轮，覆盖同一条钉钉/企微 URL 里同时带 access_token 和 sign 多个查询参数的情况
     */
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

    /**
     * 正则全量替换并累加命中次数和脱敏分类（没命中直接返回原串省分配）
     */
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

    /**
     * 多轮计数替换（应对同一 URL 上同时存在多个敏感查询参数的场景）
     */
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

    /**
     * 对弱结构凭据字段做逐条复核：占位符/代码表达式原样放行，真凭据才打码并计入命中统计
     */
    private static String replaceFilteredGroup(Pattern pattern, String input, int valueGroup, String replacement,
                                               String category, int[] hits, Set<String> categories) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) {
            return input;
        }

        // 逐条把捕获值交给 OutboundTokenClassifier 验真，安全值原样保留，避免把源码和单测夹具误打码
        StringBuilder out = new StringBuilder();
        boolean changed = false;
        do {
            String candidate = matcher.group(valueGroup);
            if (OutboundTokenClassifier.isSafeNonSecretValue(candidate)) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
            } else {
                hits[0]++;
                categories.add(category);
                changed = true;
                matcher.appendReplacement(out, replacement);
            }
        } while (matcher.find());

        // 全部命中都被判为安全值时直接回传原字符串引用，零多余拷贝
        if (!changed) {
            return input;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 针对出站文本里的 Bearer/Basic 片段逐条判定：确认是真实凭据才脱敏，过滤文档与测试示例
     */
    private static String replaceOutboundAuthScheme(String input, int[] hits, Set<String> categories) {
        Matcher matcher = SecretPatterns.AUTH_SCHEME.matcher(input);
        if (!matcher.find()) {
            return input;
        }

        // 结合前置上下文与令牌熵特征判真，防止把英文文档里的 "basic example" 误替换成 ***
        StringBuilder out = new StringBuilder();
        boolean changed = false;
        do {
            String schemePrefix = matcher.group(1);
            String token = matcher.group(2);
            if (OutboundTokenClassifier.isOutboundAuthCredential(input, matcher.start(), schemePrefix, token)) {
                hits[0]++;
                categories.add("auth_header");
                changed = true;
                matcher.appendReplacement(out, "$1" + SecretPatterns.MASK);
            } else {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
            }
        } while (matcher.find());

        // 没有任何真凭据命中时原样返回
        if (!changed) {
            return input;
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
