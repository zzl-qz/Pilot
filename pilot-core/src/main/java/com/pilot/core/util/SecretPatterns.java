package com.pilot.core.util;

import java.util.regex.Pattern;

/**
 * 凭据与密钥脱敏正则规则集（由 SecretScrubber 与 OutboundTokenClassifier 共享）
 */
final class SecretPatterns {

    static final String MASK = "***"; // 通用密钥脱敏掩码
    static final String REDACTED_KEY_PLACEHOLDER = "[REDACTED_PRIVATE_KEY]"; // PEM 私钥块整体脱敏占位符

    // 私钥块与 IM Webhook 地址
    static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    static final Pattern FEISHU_WEBHOOK = Pattern.compile(
            "(?i)(https?://open\\.(?:feishu\\.cn|larksuite\\.com)/open-apis/bot/v2/hook/)([A-Za-z0-9_-]{8,})");
    static final Pattern DINGTALK_WEBHOOK = Pattern.compile(
            "(?i)(https?://oapi\\.dingtalk\\.com/robot/send\\?[^\\s\"'<>]*?(?:access_token|sign)=)([^\\s\"'&<>]{8,})");
    static final Pattern WECOM_WEBHOOK = Pattern.compile(
            "(?i)(https?://qyapi\\.weixin\\.qq\\.com/cgi-bin/webhook/send\\?[^\\s\"'<>]*?key=)([^\\s\"'&<>]{8,})");
    static final Pattern SLACK_WEBHOOK = Pattern.compile(
            "(?i)(https?://hooks\\.slack\\.com/services/)[A-Za-z0-9]+/[A-Za-z0-9]+/[A-Za-z0-9]{12,}");

    // 认证头、URL 口令与结构化凭据字段
    static final Pattern AUTH_SCHEME = Pattern.compile(
            "(?i)(\\b(?:bearer|basic)\\s+)([A-Za-z0-9._~+/=-]{6,})");
    static final Pattern AUTH_HEADER_PREFIX = Pattern.compile(
            "(?i)(?:^|[\\r\\n\\s\"'{,(])authorization\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?$");
    static final Pattern URL_CREDENTIALS = Pattern.compile(
            "(?i)\\b((?:https?|socks5?|ftp|postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|rediss?|amqps?)://)([^:/@\\s]+):([^/@\\s]{2,})@");
    static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|secret|client[_-]?secret|"
                    + "private[_-]?key|password|passwd|authorization|cookie|set-cookie)\"\\s*:\\s*\")([^\"]{4,})(\")");
    static final Pattern QUOTED_SECRET = Pattern.compile(
            "(?i)((?:'|\")?(?:api[_-]?key|apikey|secret|token|password|cookie)(?:'|\")?\\s*:\\s*)(['\"])([^'\"]{4,})\\2");
    static final Pattern ESCAPED_JSON_SECRET = Pattern.compile(
            "(?i)(\\\\\\\"(?:api[_-]?key|apikey|secret|token|password|cookie|set-cookie)\\\\\\\"\\s*:\\s*\\\\\\\")([^\\\\\\\"]{4,})(\\\\\\\")");
    static final Pattern CLI_FLAG = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_-])(--?(?:password|passwd|token|secret|api[-_]?key|access[-_]?key)[= \\t]+)"
                    + "(?!\\\\?[\"']?\\*{3}\\\\?[\"']?(?=[\\s\"',;&}\\]（）()]|$))"
                    + "(\\\\\"[^\\\\\"\\r\\n]+\\\\\"|\"(?!\\s*[,}\\]])[^\"\\r\\n]+\"|'[^'\\r\\n]+'|[^\\s\"',;&}\\]（）()]+)");
    static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)((?:api[_-]?key|apikey|x-api-key|x_api_key|access[_-]?token|refresh[_-]?token|token|secret|"
                    + "client[_-]?secret|private[_-]?key|password|passwd|authorization|cookie|set-cookie|aws_secret_access_key)\\s*[=:]\\s*)([\\\"']?)([^\\s\\\"',;&}（）()]{4,})");

    // 出站场景专用的环境变量/配置赋值模式：限定高置信凭据键名或显式字面量，避免误杀源码里的变量赋值
    static final Pattern OUTBOUND_ENV_ASSIGNMENT = Pattern.compile(
            "(?m)(?<![A-Za-z0-9_])((?:[A-Z][A-Z0-9_]*_)?(?:API_KEY|ACCESS_KEY_SECRET|SECRET_KEY|SECRET_ACCESS_KEY|CLIENT_SECRET|"
                    + "PRIVATE_KEY|ACCESS_TOKEN|REFRESH_TOKEN|AUTH_TOKEN|BOT_TOKEN|DB_PASSWORD|DATABASE_PASSWORD|REDIS_PASSWORD|"
                    + "PASSWORD|PASSWD|APP_SECRET)\\s*=\\s*)([\"']?)([^\\s\"',;&}（）()]{6,})\\2");

    // 云签名、JWT 与主流服务商令牌前缀
    static final Pattern AZURE_ACCOUNT_KEY = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(accountkey\\s*[=:]\\s*)([\"']?)([^\\s\"',;&}]{8,})");
    static final Pattern SAS_SIGNATURE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(sig\\s*=\\s*)([\"']?)([A-Za-z0-9%+/_=-]{16,})");
    static final Pattern JWT = Pattern.compile(
            "eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    static final Pattern KNOWN_PREFIX = Pattern.compile(
            "(?<![A-Za-z0-9_-])(?:sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9]{8,}|github_pat_[A-Za-z0-9_]{8,}|"
                    + "(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Za-z0-9_-])|"
                    + "LTAI(?=[A-Za-z0-9]{12,26}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{12,26}|"
                    + "AKID(?=[A-Za-z0-9]{16,40}(?![A-Za-z0-9_-]))(?=[A-Za-z]*[0-9])[A-Za-z0-9]{16,40}|"
                    + "AKLT(?=[A-Za-z0-9_-]{16,}(?![A-Za-z0-9_-]))(?=[A-Za-z_-]*[0-9])[A-Za-z0-9_-]{16,}|"
                    + "AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|xapp-[A-Za-z0-9-]{10,}|"
                    + "glpat-[A-Za-z0-9_-]{10,}|hf_[A-Za-z0-9]{12,}|npm_[A-Za-z0-9]{12,}|pypi-[A-Za-z0-9_-]{16,}|"
                    + "(?:rk|sk)_(?:live|test)_[A-Za-z0-9]{12,}|whsec_[A-Za-z0-9]{12,})");

    private SecretPatterns() {
    }
}
