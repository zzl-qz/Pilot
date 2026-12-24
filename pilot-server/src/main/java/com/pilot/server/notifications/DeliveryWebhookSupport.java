package com.pilot.server.notifications;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.kit.util.Checks;
import com.pilot.server.config.EndpointSecurity;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Webhook 目标校验、脱敏、HTTP 发送器、IM 载荷适配与业务响应码核验工具。
 */
@Slf4j
final class DeliveryWebhookSupport {

    private static final int MAX_WEBHOOK_URL_CHARS = 2048; // Webhook URL 最大允许长度
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8); // Webhook 建立连接超时
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15); // Webhook 单次请求超时
    private static final int MAX_RESPONSE_BODY_BYTES = 4096; // 响应体最大读取字节数
    private static final Set<String> ALLOWED_SCHEMES = Set.of("https", "http"); // 允许的外发协议
    private static final Pattern SECRET_PATH_PATTERN =
        Pattern.compile("(?i)/(token|key|secret|hook|hooks|webhook|webhooks)/[^/]++(?:/[^/]++)*+"); // 路径凭据段掩码正则
    private static final Pattern SLACK_SERVICES_PATH_PATTERN =
        Pattern.compile("(?i)/services/[^/]++/[^/]++/[^/]++"); // Slack Webhook 三段密钥路径正则
    private static final Pattern IPV4_LITERAL_PATTERN = Pattern.compile("[0-9.]++"); // IPv4 字面量判断正则

    private DeliveryWebhookSupport() {
    }

    static DeliveryService.Sender httpSender(DeliveryService.HostResolver resolver) {
        HttpClient client =
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        return new DeliveryService.Sender() {
            @Override
            public int send(String target, String id, String body) throws Exception {
                return sendDetailed(target, id, body).statusCode();
            }

            @Override
            public DeliveryService.SendResult sendDetailed(String target, String id, String body) throws Exception {
                if (resolver != null) {
                    validateTarget(target, resolver, false);
                }
                HttpRequest request = HttpRequest.newBuilder(URI.create(target)).timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json").header("Idempotency-Key", id)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    byte[] bytes = in == null ? new byte[0] : in.readNBytes(MAX_RESPONSE_BODY_BYTES);
                    return new DeliveryService.SendResult(response.statusCode(),
                        new String(bytes, StandardCharsets.UTF_8));
                }
            }
        };
    }

    static void validateTarget(String url, DeliveryService.HostResolver resolver, boolean allowPrivateTargets) {
        if (url == null || url.isBlank()) {
            return;
        }
        Checks.isTrue(url.length() <= MAX_WEBHOOK_URL_CHARS, "Webhook URL 过长");
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            Checks.isTrue(host != null && uri.getUserInfo() == null && uri.getFragment() == null
                && ALLOWED_SCHEMES.contains(uri.getScheme()), IllegalArgumentException::new);
            Checks.isTrue(
                allowPrivateTargets
                    || (!isBlockedHostName(host) && !isPrivateLiteral(host) && isPublicHost(host, resolver)),
                IllegalArgumentException::new);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Webhook 须为公网 HTTP(S) 地址，不能包含账号密码或片段");
        }
    }

    static String scrubWebhook(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url);
            String userInfo = maskUserInfo(uri.getRawUserInfo());
            String query = maskQuery(uri.getQuery());
            String path = maskPath(uri.getPath());
            return new URI(uri.getScheme(), userInfo, uri.getHost(), uri.getPort(), path, query, null).toString();
        } catch (Exception e) {
            log.debug("Webhook URL 脱敏失败，使用统一掩码: {}", e.getMessage());
            return "[REDACTED]";
        }
    }

    /** 校验飞书/钉钉 Webhook 的业务返回体，避免 HTTP 200 但业务码非 0 被误标为已投递。 */
    static String webhookResponseError(ObjectMapper mapper, String target, String body) {
        URI uri = parseUri(target);
        String host = uri == null ? "" : Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
        boolean feishu = isFeishu(host);
        if (body == null || (!feishu && !isDingTalk(host))) {
            return null;
        }
        if (body.isBlank()) {
            return "Webhook 响应为空，缺少状态码";
        }
        try {
            JsonNode json = mapper.readTree(body);
            if (json == null || !json.isObject()) {
                return "Webhook 响应不是有效 JSON 对象";
            }
            return feishu ? checkFeishuCode(json) : checkWebhookCode("钉钉", json, "errcode", "errmsg", "msg");
        } catch (RuntimeException e) {
            log.debug("解析 Webhook 响应 JSON 失败: {}", e.getMessage());
            return "Webhook 响应 JSON 解析失败";
        }
    }

    /** 按常见 IM Webhook 协议自动适配载荷（飞书/Lark、钉钉、Slack、Discord），其余目标保持通用结构化 JSON。 */
    static String formatWebhookPayload(ObjectMapper mapper, DeliveryService.Delivery delivery) {
        URI uri = parseUri(delivery.target());
        String host = uri == null ? "" : Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
        String path = uri == null ? "" : Objects.toString(uri.getPath(), "").toLowerCase(Locale.ROOT);
        String tail = delivery.summary() == null || delivery.summary().isBlank() ? "" : "\n" + delivery.summary();
        String text = "[Pilot] " + delivery.title() + tail;
        if (isFeishu(host)) {
            return mapper.writeValueAsString(Map.of("msg_type", "text", "content", Map.of("text", text)));
        }
        if (isDingTalk(host)) {
            return mapper.writeValueAsString(Map.of("msgtype", "text", "text", Map.of("content", text)));
        }
        if (host.equals("hooks.slack.com") || host.equals("hooks.slack-gov.com")) {
            return mapper.writeValueAsString(Map.of("text", "*" + delivery.title() + "*" + tail));
        }
        if ((host.equals("discord.com") || host.equals("discordapp.com") || host.endsWith(".discord.com"))
            && path.startsWith("/api/webhooks/")) {
            return mapper.writeValueAsString(Map.of("content", "**" + delivery.title() + "**" + tail));
        }
        return mapper.writeValueAsString(Map.of("id", delivery.id(), "resultId", delivery.resultId(), "title",
            delivery.title(), "summary", delivery.summary(), "state", delivery.outcome(), "createdAt",
            delivery.createdAt().toString()));
    }

    private static String maskUserInfo(String userInfo) {
        if (userInfo == null) {
            return null;
        }
        int colon = userInfo.indexOf(':');
        return colon >= 0 ? userInfo.substring(0, colon) + ":***" : "***";
    }

    private static String maskQuery(String query) {
        if (query == null) {
            return null;
        }
        return Arrays.stream(query.split("&", -1))
            .map(part -> part.contains("=") ? part.substring(0, part.indexOf('=') + 1) + "***" : "***")
            .collect(Collectors.joining("&"));
    }

    private static String maskPath(String path) {
        if (path == null) {
            return null;
        }
        String masked = SECRET_PATH_PATTERN.matcher(path).replaceAll("/$1/***");
        return SLACK_SERVICES_PATH_PATTERN.matcher(masked).replaceAll("/services/***");
    }

    private static boolean isBlockedHostName(String host) {
        String lower = host.strip().toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return lower.equals("localhost") || lower.endsWith(".localhost") || lower.endsWith(".local")
            || EndpointSecurity.isCloudMetadataHost(lower);
    }

    private static boolean isPrivateLiteral(String host) {
        try {
            String literal = stripBrackets(host);
            return (IPV4_LITERAL_PATTERN.matcher(literal).matches() || literal.contains(":"))
                && isPrivateAddress(InetAddress.getByName(literal));
        } catch (UnknownHostException e) {
            return true;
        }
    }

    private static boolean isPublicHost(String host, DeliveryService.HostResolver resolver) {
        try {
            InetAddress[] addresses = resolver.resolve(stripBrackets(host));
            return addresses != null && addresses.length > 0
                && Arrays.stream(addresses).noneMatch(DeliveryWebhookSupport::isPrivateAddress);
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static boolean isPrivateAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
            || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xFF;
            int second = bytes[1] & 0xFF;
            return first == 0 || (first == 100 && (second & 0xC0) == 64);
        }
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
    }

    private static URI parseUri(String target) {
        try {
            return URI.create(Objects.toString(target, ""));
        } catch (RuntimeException e) {
            log.debug("解析 Webhook 地址失败: {}", e.getMessage());
            return null;
        }
    }

    private static boolean isFeishu(String host) {
        return host.equals("feishu.cn") || host.endsWith(".feishu.cn") || host.equals("larksuite.com")
            || host.endsWith(".larksuite.com");
    }

    private static boolean isDingTalk(String host) {
        return host.equals("oapi.dingtalk.com") || host.endsWith(".dingtalk.com");
    }

    private static String checkFeishuCode(JsonNode json) {
        boolean hasCode = json.path("code").isNumber();
        boolean hasStatus = json.path("StatusCode").isNumber();
        if (!hasCode && !hasStatus) {
            return "飞书 Webhook 响应缺少状态码";
        }
        String err = hasCode ? checkWebhookCode("飞书", json, "code", "msg", "StatusMessage", "message") : null;
        return err != null || !hasStatus ? err : checkWebhookCode("飞书", json, "StatusCode", "StatusMessage", "msg");
    }

    private static String checkWebhookCode(String provider, JsonNode json, String codeKey, String... msgKeys) {
        JsonNode node = json.path(codeKey);
        if (!node.isNumber()) {
            return provider + " Webhook 响应缺少 " + codeKey;
        }
        int code = node.asInt();
        if (code == 0) {
            return null;
        }
        String detail = Arrays.stream(msgKeys).map(k -> json.path(k).asString("").strip()).filter(s -> !s.isEmpty())
            .findFirst().orElse("");
        String base = provider + " Webhook 返回错误 (" + codeKey + "=" + code + ")";
        return detail.isEmpty() ? base : base + ": " + detail;
    }
}
