package com.pilot.server.notifications;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.AutomationStore;

import tools.jackson.databind.ObjectMapper;

/**
 * 通知 outbox 持久化与设置仓储：封装投递记录读写、乐观锁更新、脱敏视图与渠道生效窗口计算。
 */
class DeliveryOutboxStore {

    private static final String DELIVERY_KIND = "delivery"; // 投递记录在 AutomationStore 中的类型名
    private static final String SETTINGS_KIND = "delivery-settings"; // 通知设置在 AutomationStore 中的类型名
    private static final String SETTINGS_ID = "default"; // 默认通知设置记录 ID
    private static final int MAX_SUMMARY_CHARS = 1500; // 投递摘要最大保留字符数
    private static final int LIST_LIMIT = 200; // 最近投递列表返回上限

    private final AutomationStore store; // 持久化键值存储
    private final ObjectMapper mapper; // 投递记录与配置 JSON 序列化器

    DeliveryOutboxStore(AutomationStore store, ObjectMapper mapper) {
        this.store = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    DeliveryService.Settings loadSettings() {
        return store.get(SETTINGS_KIND, SETTINGS_ID)
            .map(row -> mapper.readValue(row.payload(), DeliveryService.Settings.class))
            .orElse(new DeliveryService.Settings(0, false, "", null, null, null, null));
    }

    boolean saveSettings(long expectedVersion, DeliveryService.Settings next) {
        Checks.isNotNull(next, "通知设置不能为空");
        return store.put(SETTINGS_KIND, SETTINGS_ID, expectedVersion, mapper.writeValueAsString(next));
    }

    static DeliveryService.Settings scrubSettings(DeliveryService.Settings stored) {
        return new DeliveryService.Settings(stored.version(), stored.desktop(),
            DeliveryWebhookSupport.scrubWebhook(stored.webhookUrl()), stored.desktopSince(), stored.webhookSince(),
            stored.mobile(), stored.mobileSince());
    }

    List<DeliveryService.Delivery> openCandidates() {
        return store.deliveryCandidates().stream().map(this::readDelivery)
            .filter(delivery -> DeliveryState.open(delivery.state())).toList();
    }

    List<DeliveryService.Delivery> listRecent() {
        return store.latest(DELIVERY_KIND, LIST_LIMIT).stream().map(this::readDelivery)
            .sorted(Comparator.comparing(DeliveryService.Delivery::createdAt).reversed()).limit(LIST_LIMIT)
            .map(DeliveryOutboxStore::maskForList).toList();
    }

    DeliveryService.Delivery get(String id) {
        Checks.isTrue(id != null && !id.isBlank(), "投递记录不存在");
        return store.get(DELIVERY_KIND, id).map(this::readDelivery)
            .orElseThrow(() -> new IllegalArgumentException("投递记录不存在"));
    }

    /** 同一条结果的同一个版本，每个通知渠道只排一次队。 */
    boolean enqueue(String resultId, String revision, DeliveryChannel channel, String target, String title,
        String summary, String outcome, Instant now) {
        String key = UUID
            .nameUUIDFromBytes((resultId + ":" + revision + ":" + channel.name()).getBytes(StandardCharsets.UTF_8))
            .toString();
        String clipped = Objects.toString(summary, "");
        clipped = clipped.substring(0, Math.min(clipped.length(), MAX_SUMMARY_CHARS));
        DeliveryService.Delivery row = new DeliveryService.Delivery(key, 1, resultId, revision, channel.name(), target,
            title, clipped, DeliveryState.PENDING.name(), 0, now, "", "", now, outcome);
        return store.put(DELIVERY_KIND, key, 0, mapper.writeValueAsString(row));
    }

    /** 用读取时的版本更新投递状态，返回空值表示这条记录已被改动。 */
    DeliveryService.Delivery saveTransition(DeliveryService.Delivery current, DeliveryState state, int attempts,
        Instant nextAt, String lease, String error) {
        DeliveryService.Delivery next = new DeliveryService.Delivery(current.id(), current.version() + 1,
            current.resultId(), current.revision(), current.channel(), current.target(), current.title(),
            current.summary(), state.name(), attempts, nextAt, lease, error, current.createdAt(), current.outcome());
        return store.put(DELIVERY_KIND, current.id(), current.version(), mapper.writeValueAsString(next)) ? next : null;
    }

    /** 重新检查这条通知还能不能发，Webhook 地址改过就不能继续投到旧地址。 */
    static boolean isChannelEnabled(DeliveryService.Delivery delivery, DeliveryService.Settings config) {
        if (DeliveryChannel.DESKTOP.is(delivery.channel())) {
            return config.desktop();
        }
        if (DeliveryChannel.MOBILE.is(delivery.channel())) {
            return !Boolean.FALSE.equals(config.mobile());
        }
        return !config.webhookUrl().isBlank() && config.webhookUrl().equals(delivery.target());
    }

    /** 刚启用的渠道从现在开始接收通知，已有渠道改其他设置时可以沿用原来的起点。 */
    static Instant resolveSince(boolean enabled, boolean keepPrevious, Instant previous, Instant now) {
        if (!enabled) {
            return null;
        }
        return keepPrevious && previous != null ? previous : now;
    }

    /** 各渠道可能在不同时间开启，从最早开启的那个时间开始找结果。 */
    static Instant earliestSince(Instant... candidates) {
        Instant earliest = null;
        for (Instant item : candidates) {
            if (item != null && (earliest == null || item.isBefore(earliest))) {
                earliest = item;
            }
        }
        return earliest;
    }

    private DeliveryService.Delivery readDelivery(AutomationStore.Document row) {
        return mapper.readValue(row.payload(), DeliveryService.Delivery.class);
    }

    private static DeliveryService.Delivery maskForList(DeliveryService.Delivery delivery) {
        return new DeliveryService.Delivery(delivery.id(), delivery.version(), delivery.resultId(),
            delivery.revision(), delivery.channel(), "", delivery.title(), delivery.summary(), delivery.state(),
            delivery.attempts(), delivery.nextAt(), "", delivery.error(), delivery.createdAt(), delivery.outcome());
    }
}
