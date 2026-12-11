package com.pilot.server.notifications;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.results.ResultInboxService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/** 持久 outbox；通知失败只重试投递，绝不触发模型执行。对外提供稳定幂等键。 */
@Service
@Slf4j
public class DeliveryService {
    private static final String DELIVERY_KIND = "delivery";
    private static final String SETTINGS_KIND = "delivery-settings";
    private static final String SETTINGS_ID = "default";
    /** 桌面渠道没有地址，目标栏写这个占位值。 */
    private static final String DESKTOP_TARGET = "desktop";

    /** 同一条通知最多投递这么多次，之后只能手动重试。 */
    private static final int MAX_ATTEMPTS = 6;
    /** 领取后的租约时长；超时未回执会被重新领取。 */
    private static final long LEASE_SECONDS = 45;
    /** 失败重试的退避：从 15 秒起每次翻倍，最多翻 8 次，封顶一小时。 */
    private static final long RETRY_BASE_SECONDS = 15;
    private static final int RETRY_MAX_DOUBLINGS = 8;
    private static final long RETRY_MAX_SECONDS = 3600;
    /** 同时发送的 Webhook 数。 */
    private static final int SEND_CONCURRENCY = 2;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_WEBHOOK_URL_CHARS = 2048;
    private static final int MAX_RESPONSE_BODY_BYTES = 4096;
    private static final int MAX_SUMMARY_CHARS = 1500;
    private static final int MAX_ERROR_CHARS = 300;
    private static final int LIST_LIMIT = 200;
    private static final String CHANNEL_CLOSED = "通知渠道已关闭或地址已改变";

    private DataMaintenance maintenance = new DataMaintenance();

    @org.springframework.beans.factory.annotation.Autowired
    void useMaintenance(PilotDataDir dataDir) {
        this.maintenance = dataDir.maintenance();
    }

    public record Settings(long version, boolean desktop, String webhookUrl, Instant desktopSince,
        Instant webhookSince) {
    }

    public record Delivery(String id, long version, String resultId, String revision, String channel, String target,
        String title, String summary, String state, int attempts, Instant nextAt, String lease, String error,
        Instant createdAt, String outcome) {
    }

    public record Receipt(String lease, boolean success, String error) {
    }

    public record SendResult(int statusCode, String body) {
    }

    @FunctionalInterface
    public interface Sender {
        int send(String target, String id, String payload) throws Exception;

        default SendResult sendDetailed(String target, String id, String payload) throws Exception {
            return new SendResult(send(target, id, payload), null);
        }
    }

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final AutomationStore store;
    private final ObjectMapper mapper;
    private final ResultInboxService results;
    private final Clock clock;
    private final Sender sender;
    private final HostResolver resolver;
    private final boolean allowPrivateTargets;
    private final Semaphore slots = new Semaphore(SEND_CONCURRENCY);
    private final ExecutorService executor =
        Executors.newFixedThreadPool(SEND_CONCURRENCY, Thread.ofVirtual().factory());

    @org.springframework.beans.factory.annotation.Autowired
    public DeliveryService(AutomationStore store, ObjectMapper mapper, ResultInboxService results) {
        this(store, mapper, results, Clock.systemUTC());
    }

    public DeliveryService(AutomationStore store, ObjectMapper mapper, ResultInboxService results, Clock clock) {
        this(store, mapper, results, clock, httpSender(InetAddress::getAllByName), InetAddress::getAllByName, false);
    }

    public DeliveryService(AutomationStore store, ObjectMapper mapper, ResultInboxService results, Clock clock,
        Sender sender) {
        this(store, mapper, results, clock, sender, InetAddress::getAllByName, false);
    }

    DeliveryService(AutomationStore store, ObjectMapper mapper, ResultInboxService results, Clock clock, Sender sender,
        HostResolver resolver) {
        this(store, mapper, results, clock, sender, resolver, false);
    }

    DeliveryService(AutomationStore store, ObjectMapper mapper, ResultInboxService results, Clock clock, Sender sender,
        HostResolver resolver, boolean allowPrivateTargets) {
        this.store = store;
        this.mapper = mapper;
        this.results = results;
        this.clock = clock;
        this.sender = sender;
        this.resolver = resolver == null ? InetAddress::getAllByName : resolver;
        this.allowPrivateTargets = allowPrivateTargets;
    }

    static Sender httpSender(HostResolver resolver) {
        var client =
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        return new Sender() {
            public int send(String target, String id, String body) throws Exception {
                return sendDetailed(target, id, body).statusCode();
            }

            public SendResult sendDetailed(String target, String id, String body) throws Exception {
                if (resolver != null) {
                    validateTarget(target, resolver, false);
                }
                var req = HttpRequest.newBuilder(URI.create(target)).timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json").header("Idempotency-Key", id)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                var res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = res.body()) {
                    byte[] bytes = in == null ? new byte[0] : in.readNBytes(MAX_RESPONSE_BODY_BYTES);
                    return new SendResult(res.statusCode(), new String(bytes, StandardCharsets.UTF_8));
                }
            }
        };
    }

    public Settings settings() {
        return scrubbed(storedSettings());
    }

    private static Settings scrubbed(Settings stored) {
        return new Settings(stored.version(), stored.desktop(), scrubWebhook(stored.webhookUrl()),
            stored.desktopSince(), stored.webhookSince());
    }

    private Settings storedSettings() {
        return store.get(SETTINGS_KIND, SETTINGS_ID).map(d -> mapper.readValue(d.payload(), Settings.class))
            .orElse(new Settings(0, false, "", null, null));
    }

    public synchronized Settings configure(long version, boolean desktop, String webhook) {
        var old = storedSettings();
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("通知设置已变化，请刷新"));
        String url = webhook == null ? "" : webhook.strip();
        if (!old.webhookUrl().isBlank() && url.equals(scrubWebhook(old.webhookUrl()))) {
            url = old.webhookUrl();
        }
        validateTarget(url, resolver, allowPrivateTargets);
        var next = new Settings(version + 1, desktop, url,
            desktop ? (old.desktop() ? old.desktopSince() : clock.instant()) : null,
            url.isBlank() ? null : url.equals(old.webhookUrl()) ? old.webhookSince() : clock.instant());
        boolean saved = store.put(SETTINGS_KIND, SETTINGS_ID, version, mapper.writeValueAsString(next));
        Checks.isTrue(saved, () -> new IllegalStateException("通知设置已变化，请刷新"));
        for (var d : candidates()) {
            if (!enabled(d, next) && !DeliveryState.SENDING.is(d.state)) {
                save(d, DeliveryState.CANCELLED, d.attempts, clock.instant(), "", CHANNEL_CLOSED);
            }
        }
        return scrubbed(next);
    }

    private static void validateTarget(String url, HostResolver resolver, boolean allowPrivateTargets) {
        if (url.isBlank()) {
            return;
        }
        Checks.isTrue(url.length() <= MAX_WEBHOOK_URL_CHARS, () -> new IllegalArgumentException("Webhook URL 过长"));
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            Checks.isTrue(host != null && uri.getUserInfo() == null && uri.getFragment() == null
                && Set.of("https", "http").contains(uri.getScheme()), () -> new IllegalArgumentException());
            Checks.isTrue(
                allowPrivateTargets
                    || (!isBlockedHostName(host) && !isPrivateLiteral(host) && isPublicHost(host, resolver)),
                IllegalArgumentException::new);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Webhook 须为公网 HTTP(S) 地址，不能包含账号密码或片段");
        }
    }

    private static boolean isBlockedHostName(String host) {
        String lower = host.strip().toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        return lower.equals("localhost") || lower.endsWith(".localhost") || lower.endsWith(".local")
            || EndpointSecurity.isCloudMetadataHost(lower);
    }

    private static String scrubWebhook(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url);
            String userInfo = uri.getRawUserInfo();
            if (userInfo != null) {
                int colon = userInfo.indexOf(':');
                userInfo = colon >= 0 ? userInfo.substring(0, colon) + ":***" : "***";
            }
            String query = uri.getQuery();
            if (query != null) {
                query = Arrays.stream(query.split("&", -1))
                    .map(part -> part.contains("=") ? part.substring(0, part.indexOf('=') + 1) + "***" : "***")
                    .collect(Collectors.joining("&"));
            }
            String path = uri.getPath();
            if (path != null) {
                path =
                    path.replaceAll("(?i)/(token|key|secret|hook|hooks|webhook|webhooks)/[^/]+(?:/[^/]+)*", "/$1/***");
                path = path.replaceAll("(?i)/services/[^/]+/[^/]+/[^/]+", "/services/***");
            }
            return new URI(uri.getScheme(), userInfo, uri.getHost(), uri.getPort(), path, query, null).toString();
        } catch (Exception e) {
            return "[REDACTED]";
        }
    }

    private static boolean isPrivateLiteral(String host) {
        try {
            String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            return (literal.matches("[0-9.]+") || literal.contains(":"))
                && isPrivateAddress(InetAddress.getByName(literal));
        } catch (UnknownHostException e) {
            return true;
        }
    }

    private static boolean isPublicHost(String host, HostResolver resolver) {
        try {
            String lookup = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            InetAddress[] addresses = resolver.resolve(lookup);
            return addresses != null && addresses.length > 0
                && Arrays.stream(addresses).noneMatch(DeliveryService::isPrivateAddress);
        } catch (UnknownHostException e) {
            return false;
        }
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

    private List<Delivery> candidates() {
        return store.deliveryCandidates().stream().map(d -> mapper.readValue(d.payload(), Delivery.class))
            .filter(d -> DeliveryState.open(d.state)).toList();
    }

    public List<Delivery> list() {
        return store.latest(DELIVERY_KIND, LIST_LIMIT).stream().map(d -> mapper.readValue(d.payload(), Delivery.class))
            .sorted(Comparator.comparing(Delivery::createdAt).reversed()).limit(LIST_LIMIT)
            .map(d -> new Delivery(d.id, d.version, d.resultId, d.revision, d.channel, "", d.title, d.summary, d.state,
                d.attempts, d.nextAt, "", d.error, d.createdAt, d.outcome))
            .toList();
    }

    public Delivery get(String id) {
        return store.get(DELIVERY_KIND, id).map(d -> mapper.readValue(d.payload(), Delivery.class))
            .orElseThrow(() -> new IllegalArgumentException("投递记录不存在"));
    }

    public synchronized void collect() {
        var config = storedSettings();
        if (!config.desktop() && config.webhookUrl().isBlank()) {
            return;
        }
        Instant since = config.desktopSince() == null ? config.webhookSince()
            : config.webhookSince() == null ? config.desktopSince()
                : config.desktopSince().isBefore(config.webhookSince()) ? config.desktopSince() : config.webhookSince();
        for (var item : results.deliveryItems(since)) {
            String title = (ResultInboxService.needsAttention(item) ? "需要处理 · " : "任务结果 · ") + item.title();
            if (config.desktop() && !item.at().isBefore(config.desktopSince())) {
                enqueueRow(item.id(), item.revision(), DeliveryChannel.DESKTOP, DESKTOP_TARGET, title, item.summary(),
                    item.state());
            }
            if (!config.webhookUrl().isBlank() && !item.at().isBefore(config.webhookSince())) {
                enqueueRow(item.id(), item.revision(), DeliveryChannel.WEBHOOK, config.webhookUrl(), title,
                    item.summary(), item.state());
            }
        }
    }

    /** 立即写入一条“需输入/需审批/异常提醒”持久化通知（桌面 + Webhook 双通道幂等入队），供无头实例暂停时推送。 */
    public synchronized boolean notifyAttention(String eventKey, String title, String summary, String outcome) {
        if (eventKey == null || eventKey.isBlank()) {
            return false;
        }
        var config = storedSettings();
        if (!config.desktop() && config.webhookUrl().isBlank()) {
            return false;
        }
        String key = eventKey.strip();
        String resolvedTitle = title == null || title.isBlank() ? "需要处理" : title.strip();
        String resolvedSummary = Objects.toString(summary, "").strip();
        String resolvedOutcome = outcome == null || outcome.isBlank() ? "NEED_INPUT" : outcome.strip();
        boolean desktop = config.desktop() && enqueueRow(key, "v1", DeliveryChannel.DESKTOP, DESKTOP_TARGET,
            resolvedTitle, resolvedSummary, resolvedOutcome);
        boolean webhook = !config.webhookUrl().isBlank() && enqueueRow(key, "v1", DeliveryChannel.WEBHOOK,
            config.webhookUrl(), resolvedTitle, resolvedSummary, resolvedOutcome);
        return desktop || webhook;
    }

    private boolean enqueueRow(String resultId, String revision, DeliveryChannel channel, String target, String title,
        String summary, String outcome) {
        String key =
            UUID.nameUUIDFromBytes((resultId + ":" + revision + ":" + channel.name()).getBytes(StandardCharsets.UTF_8))
                .toString();
        String clipped = Objects.toString(summary, "");
        clipped = clipped.substring(0, Math.min(clipped.length(), MAX_SUMMARY_CHARS));
        Instant now = clock.instant();
        var row = new Delivery(key, 1, resultId, revision, channel.name(), target, title, clipped,
            DeliveryState.PENDING.name(), 0, now, "", "", now, outcome);
        return store.put(DELIVERY_KIND, key, 0, mapper.writeValueAsString(row));
    }

    private static boolean enabled(Delivery d, Settings config) {
        return DeliveryChannel.DESKTOP.is(d.channel) ? config.desktop()
            : !config.webhookUrl().isBlank() && config.webhookUrl().equals(d.target);
    }

    public synchronized Delivery claim(DeliveryChannel channel) {
        Instant now = clock.instant();
        var config = storedSettings();
        for (var d : candidates().stream().sorted(Comparator.comparing(Delivery::createdAt)).toList()) {
            if (!channel.is(d.channel) || !DeliveryState.open(d.state) || d.nextAt.isAfter(now)) {
                continue;
            }
            if (!enabled(d, config)) {
                save(d, DeliveryState.CANCELLED, d.attempts, now, "", CHANNEL_CLOSED);
                continue;
            }
            if (d.attempts >= MAX_ATTEMPTS) {
                save(d, DeliveryState.FAILED, d.attempts, now, "", "已达到 " + MAX_ATTEMPTS + " 次投递上限，可手动重试");
                continue;
            }
            var claimed = save(d, DeliveryState.SENDING, d.attempts + 1, now.plusSeconds(LEASE_SECONDS),
                UUID.randomUUID().toString(), "");
            if (claimed != null) {
                return claimed;
            }
        }
        return null;
    }

    private Delivery save(Delivery d, DeliveryState state, int attempts, Instant at, String lease, String error) {
        var next = new Delivery(d.id, d.version + 1, d.resultId, d.revision, d.channel, d.target, d.title, d.summary,
            state.name(), attempts, at, lease, error, d.createdAt, d.outcome);
        return store.put(DELIVERY_KIND, d.id, d.version, mapper.writeValueAsString(next)) ? next : null;
    }

    public synchronized void receipt(String id, Receipt receipt) {
        var row = get(id);
        Checks.isTrue(receipt != null && validLease(row, receipt.lease()),
            () -> new IllegalStateException("投递租约已过期，请刷新"));
        boolean ok = receipt.success();
        DeliveryState state =
            ok ? DeliveryState.DELIVERED : row.attempts >= MAX_ATTEMPTS ? DeliveryState.FAILED : DeliveryState.RETRY;
        String error = ok ? "" : Objects.toString(receipt.error(), "投递失败");
        error = error.substring(0, Math.min(error.length(), MAX_ERROR_CHARS));
        var saved = save(row, state, row.attempts,
            clock.instant().plusSeconds(ok ? 0 : retryDelaySeconds(row.attempts)), "", error);
        Checks.isNotNull(saved, () -> new IllegalStateException("投递状态已变化"));
    }

    private static long retryDelaySeconds(int attempts) {
        return Math.min(RETRY_MAX_SECONDS, RETRY_BASE_SECONDS << Math.min(attempts, RETRY_MAX_DOUBLINGS));
    }

    public synchronized void retry(String id, long version) {
        var d = get(id);
        Checks.isTrue(d.version == version, () -> new IllegalStateException("投递状态已变化，请刷新"));
        Checks.isTrue(DeliveryState.retryable(d.state), () -> new IllegalArgumentException("只有失败的投递可以重试"));
        Checks.isTrue(enabled(d, storedSettings()), () -> new IllegalArgumentException("通知渠道已关闭或地址已变化，请检查设置"));
        var saved = save(d, DeliveryState.PENDING, 0, clock.instant(), "", "");
        Checks.isNotNull(saved, () -> new IllegalStateException("投递状态已变化"));
    }

    public void send(Delivery d) {
        try {
            if (!prepareSend(d)) {
                return;
            }
            SendResult res = sender.sendDetailed(d.target, d.id, formatWebhookPayload(d));
            boolean ok = res.statusCode() >= 200 && res.statusCode() < 300;
            String err = ok ? webhookResponseError(d.target, res.body()) : "Webhook 返回 HTTP " + res.statusCode();
            receipt(d.id, new Receipt(d.lease, err == null, err == null ? "" : err));
        } catch (Exception e) {
            try {
                receipt(d.id, new Receipt(d.lease, false, "Webhook 连接失败或超时，请检查地址和接收服务"));
            } catch (RuntimeException ignored) {
                log.debug("记录 Webhook 失败回执时租约已变更: {}", ignored.getMessage());
            }
        }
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

    /** 校验飞书/钉钉 Webhook 的业务返回体，避免 HTTP 200 但业务码非 0 被误标为已投递。 */
    String webhookResponseError(String target, String body) {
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

    /** 按常见 IM Webhook 协议自动适配载荷（飞书/Lark、钉钉、Slack、Discord），其余目标保持通用结构化 JSON。 */
    String formatWebhookPayload(Delivery d) {
        URI uri = parseUri(d.target);
        String host = uri == null ? "" : Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
        String path = uri == null ? "" : Objects.toString(uri.getPath(), "").toLowerCase(Locale.ROOT);
        String tail = d.summary == null || d.summary.isBlank() ? "" : "\n" + d.summary;
        String text = "[Pilot] " + d.title + tail;
        if (isFeishu(host)) {
            return mapper.writeValueAsString(Map.of("msg_type", "text", "content", Map.of("text", text)));
        }
        if (isDingTalk(host)) {
            return mapper.writeValueAsString(Map.of("msgtype", "text", "text", Map.of("content", text)));
        }
        if (host.equals("hooks.slack.com") || host.equals("hooks.slack-gov.com")) {
            return mapper.writeValueAsString(Map.of("text", "*" + d.title + "*" + tail));
        }
        if ((host.equals("discord.com") || host.equals("discordapp.com") || host.endsWith(".discord.com"))
            && path.startsWith("/api/webhooks/")) {
            return mapper.writeValueAsString(Map.of("content", "**" + d.title + "**" + tail));
        }
        return mapper.writeValueAsString(Map.of("id", d.id, "resultId", d.resultId, "title", d.title, "summary",
            d.summary, "state", d.outcome, "createdAt", d.createdAt.toString()));
    }

    private boolean validLease(Delivery row, String lease) {
        return DeliveryState.SENDING.is(row.state) && row.lease.equals(lease) && row.nextAt.isAfter(clock.instant());
    }

    /** 领取后可能等待维护锁；实际发送前重新核对租约和渠道，不能使用过期的排队快照。 */
    private synchronized boolean prepareSend(Delivery claimed) {
        var row = get(claimed.id);
        if (!DeliveryChannel.WEBHOOK.is(row.channel) || !validLease(row, claimed.lease)) {
            return false;
        }
        if (!enabled(row, storedSettings())) {
            save(row, DeliveryState.CANCELLED, row.attempts, clock.instant(), "", CHANNEL_CLOSED);
            return false;
        }
        return true;
    }

    @Scheduled(fixedDelayString = "${pilot.notifications.poll-ms:5000}")
    public void poll() {
        maintenance.whenAvailable(this::pollDeliveries);
    }

    private void pollDeliveries() {
        try {
            collect();
            while (slots.tryAcquire()) {
                boolean handedOff = false;
                try {
                    Delivery d = claim(DeliveryChannel.WEBHOOK);
                    if (d == null) {
                        break;
                    }
                    executor.submit(() -> {
                        try (var activity = maintenance.activity()) {
                            send(d);
                        } finally {
                            slots.release();
                        }
                    });
                    handedOff = true;
                } finally {
                    if (!handedOff) {
                        slots.release();
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("通知投递暂不可用，稍后重试", e);
        }
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        executor.shutdownNow();
    }
}
