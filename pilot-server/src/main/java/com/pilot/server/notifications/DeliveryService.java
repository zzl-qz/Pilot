package com.pilot.server.notifications;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.pilot.kit.util.Checks;
import com.pilot.server.results.ResultInboxService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 持久 outbox 通知投递服务；通知失败只重试投递，绝不触发模型执行，对外提供稳定幂等键。
 */
@Service
@Slf4j
public class DeliveryService {

    private static final String DESKTOP_TARGET = "desktop"; // 桌面渠道占位目标值
    private static final String MOBILE_TARGET_PREFIX = "mobile:"; // 移动端目标前缀
    private static final String MOBILE_CATEGORY_APPROVAL = "approval"; // 移动端审批类通知分类
    private static final String MOBILE_CATEGORY_COMPLETED = "completed"; // 移动端完成类通知分类
    private static final int MAX_ATTEMPTS = 6; // 单条通知最大自动投递次数
    private static final long LEASE_SECONDS = 45; // 领取后的租约时长（秒）
    private static final long RETRY_BASE_SECONDS = 15; // 失败退避基础等待时长（秒）
    private static final int RETRY_MAX_DOUBLINGS = 8; // 失败退避最大翻倍次数
    private static final long RETRY_MAX_SECONDS = 3600; // 失败退避封顶等待时长（秒）
    private static final int SEND_CONCURRENCY = 2; // Webhook 并发发送槽位数
    private static final int MAX_ERROR_CHARS = 300; // 失败错误信息最大保留字符数
    private static final String CHANNEL_CLOSED = "通知渠道已关闭或地址已改变";

    public record Settings(long version, boolean desktop, String webhookUrl, Instant desktopSince, Instant webhookSince,
        Boolean mobile, Instant mobileSince) {
        public Settings(long version, boolean desktop, String webhookUrl, Instant desktopSince, Instant webhookSince) {
            this(version, desktop, webhookUrl, desktopSince, webhookSince, null, null);
        }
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

    private final DeliveryOutboxStore outbox; // 投递记录与通知设置持久化仓储
    private final ObjectMapper mapper; // Webhook 载荷编码与业务响应解析器
    private final ResultInboxService results; // 结果收件箱离线条目来源
    private final Clock clock; // 统一时钟源
    private final Sender sender; // Webhook 发送执行器
    private final HostResolver resolver; // Webhook 主机名解析器（SSRF 防护）
    private final boolean allowPrivateTargets; // 是否放行内网地址（仅测试构造使用）
    private final Semaphore slots = new Semaphore(SEND_CONCURRENCY); // 并发发送限流信号量
    private final ExecutorService executor =
        Executors.newFixedThreadPool(SEND_CONCURRENCY, Thread.ofVirtual().factory()); // 虚拟线程外发执行池
    private DataMaintenance maintenance = new DataMaintenance(); // 数据维护期间暂停后台轮询的协调器

    @Autowired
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
        AutomationStore validStore = Checks.isNotNull(store, "AutomationStore 不能为空");
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
        this.outbox = new DeliveryOutboxStore(validStore, this.mapper);
        this.results = Checks.isNotNull(results, "ResultInboxService 不能为空");
        this.clock = Checks.isNotNull(clock, "Clock 不能为空");
        this.sender = Checks.isNotNull(sender, "Sender 不能为空");
        this.resolver = resolver == null ? InetAddress::getAllByName : resolver;
        this.allowPrivateTargets = allowPrivateTargets;
    }

    @Autowired
    void useMaintenance(PilotDataDir dataDir) {
        Checks.isNotNull(dataDir, "PilotDataDir 不能为空");
        this.maintenance = dataDir.maintenance();
    }

    static Sender httpSender(HostResolver resolver) {
        return DeliveryWebhookSupport.httpSender(resolver);
    }

    public Settings settings() {
        return DeliveryOutboxStore.scrubSettings(outbox.loadSettings());
    }

    public synchronized Settings configure(long version, boolean desktop, String webhook) {
        return configure(version, desktop, webhook, null);
    }

    /** 修改通知设置时记录各渠道从什么时候开始接收，已经关闭的渠道不再补发。 */
    public synchronized Settings configure(long version, boolean desktop, String webhook, Boolean mobile) {
        Settings old = outbox.loadSettings();
        Checks.isTrue(old.version() == version, () -> new IllegalStateException("通知设置已变化，请刷新"));
        String url = webhook == null ? "" : webhook.strip();
        // 页面显示的是遮过密钥的地址，原样交回来表示用户没有改它。
        if (!old.webhookUrl().isBlank() && url.equals(DeliveryWebhookSupport.scrubWebhook(old.webhookUrl()))) {
            url = old.webhookUrl();
        }
        DeliveryWebhookSupport.validateTarget(url, resolver, allowPrivateTargets);
        Instant now = clock.instant();
        Boolean nextMobile = mobile == null ? old.mobile() : mobile;
        // 只给新开的渠道或新换的地址重算起点，已有渠道沿用原时间。
        Instant desktopSince = DeliveryOutboxStore.resolveSince(desktop, old.desktop(), old.desktopSince(), now);
        Instant webhookSince =
            DeliveryOutboxStore.resolveSince(!url.isBlank(), url.equals(old.webhookUrl()), old.webhookSince(), now);
        Instant mobileSince = DeliveryOutboxStore.resolveSince(Boolean.TRUE.equals(nextMobile),
            Boolean.TRUE.equals(old.mobile()), old.mobileSince(), now);
        Settings next = new Settings(version + 1, desktop, url, desktopSince, webhookSince, nextMobile, mobileSince);
        boolean saved = outbox.saveSettings(version, next);
        Checks.isTrue(saved, () -> new IllegalStateException("通知设置已变化，请刷新"));
        // 确认设置已经存好再取消待发记录，避免另一人抢先修改时误删通知。
        cancelDisabledOpenDeliveries(next, now);
        return DeliveryOutboxStore.scrubSettings(next);
    }

    public List<Delivery> list() {
        return outbox.listRecent();
    }

    public Delivery get(String id) {
        return outbox.get(id);
    }

    /** 按所有已启用渠道里最早的时间找结果，入队前再分别判断。 */
    public synchronized void collect() {
        Settings config = outbox.loadSettings();
        boolean mobileAuto = Boolean.TRUE.equals(config.mobile()) && config.mobileSince() != null;
        if (!config.desktop() && config.webhookUrl().isBlank() && !mobileAuto) {
            return;
        }
        Instant since = DeliveryOutboxStore.earliestSince(config.desktop() ? config.desktopSince() : null,
            config.webhookUrl().isBlank() ? null : config.webhookSince(), mobileAuto ? config.mobileSince() : null);
        for (ResultInboxService.Item item : results.deliveryItems(since)) {
            enqueueResultItem(item, config, mobileAuto);
        }
    }

    /** 立即写入一条“需输入/需审批/异常提醒”持久化通知（桌面 + Webhook + 可选移动端幂等入队），供无头实例暂停时推送。 */
    public synchronized boolean notifyAttention(String eventKey, String title, String summary, String outcome) {
        if (eventKey == null || eventKey.isBlank()) {
            return false;
        }
        Settings config = outbox.loadSettings();
        // 手机端要明确启用自动提醒，不能把没设过开关当成已经同意。
        boolean mobileAuto = Boolean.TRUE.equals(config.mobile());
        if (!config.desktop() && config.webhookUrl().isBlank() && !mobileAuto) {
            return false;
        }
        String key = eventKey.strip();
        String resolvedTitle = title == null || title.isBlank() ? "需要处理" : title.strip();
        String resolvedSummary = Objects.toString(summary, "").strip();
        String resolvedOutcome = outcome == null || outcome.isBlank() ? "NEED_INPUT" : outcome.strip();
        // 分别尝试每个渠道，一个成功了也要继续处理其余渠道。
        boolean desktop = config.desktop() && enqueueRow(key, "v1", DeliveryChannel.DESKTOP, DESKTOP_TARGET,
            resolvedTitle, resolvedSummary, resolvedOutcome);
        boolean webhook = !config.webhookUrl().isBlank() && enqueueRow(key, "v1", DeliveryChannel.WEBHOOK,
            config.webhookUrl(), resolvedTitle, resolvedSummary, resolvedOutcome);
        boolean mobile = mobileAuto && enqueueRow(key, "v1", DeliveryChannel.MOBILE,
            mobileTarget(MOBILE_CATEGORY_APPROVAL, ""), resolvedTitle, resolvedSummary, resolvedOutcome);
        return desktop || webhook || mobile;
    }

    /** 写入一条移动端系统推送提醒（待审批或任务完成），供手机端领取并展示原生系统通知；按 key 幂等去重。 */
    public synchronized boolean enqueueMobileAlert(String key, String category, String title, String summary,
        String sessionId) {
        if (key == null || key.isBlank()) {
            return false;
        }
        Settings config = outbox.loadSettings();
        // 手机主动发起的提醒只在明确关闭时拦截，和自动收集结果的条件不同。
        if (Boolean.FALSE.equals(config.mobile())) {
            return false;
        }
        String cleanKey = key.strip();
        // 审批和任务完成会打开不同的入口，标题和状态要跟类别对应。
        boolean approval = isApprovalCategory(category);
        String normalizedCategory = approval ? MOBILE_CATEGORY_APPROVAL : MOBILE_CATEGORY_COMPLETED;
        String resolvedOutcome = approval ? "NEED_APPROVAL" : "COMPLETED";
        String defaultTitle = approval ? "需要审批" : "任务已完成";
        String resolvedTitle = title == null || title.isBlank() ? defaultTitle : title.strip();
        String resolvedSummary = Objects.toString(summary, "").strip();
        String target = mobileTarget(normalizedCategory, sessionId);
        return enqueueRow(cleanKey, "v1", DeliveryChannel.MOBILE, target, resolvedTitle, resolvedSummary,
            resolvedOutcome);
    }

    /** 在已到发送时间的通知里先领最早创建的那条，同一时刻只允许一个发送者领到它。 */
    public synchronized Delivery claim(DeliveryChannel channel) {
        Checks.isNotNull(channel, "通知渠道不能为空");
        Instant now = clock.instant();
        Settings config = outbox.loadSettings();
        List<Delivery> ordered =
            outbox.openCandidates().stream().sorted(Comparator.comparing(Delivery::createdAt)).toList();
        for (Delivery delivery : ordered) {
            if (!channel.is(delivery.channel()) || !DeliveryState.open(delivery.state())
                || delivery.nextAt().isAfter(now)) {
                continue;
            }
            // 排队后设置可能变过，已经关闭的渠道直接取消，不占用重试次数。
            if (!DeliveryOutboxStore.isChannelEnabled(delivery, config)) {
                outbox.saveTransition(delivery, DeliveryState.CANCELLED, delivery.attempts(), now, "", CHANNEL_CLOSED);
                continue;
            }
            if (delivery.attempts() >= MAX_ATTEMPTS) {
                outbox.saveTransition(delivery, DeliveryState.FAILED, delivery.attempts(), now, "",
                    "已达到 " + MAX_ATTEMPTS + " 次投递上限，可手动重试");
                continue;
            }
            // 附上这一次领取的凭证和截止时间，发送进程退出后别人还能接手。
            Delivery claimed = outbox.saveTransition(delivery, DeliveryState.SENDING, delivery.attempts() + 1,
                now.plusSeconds(LEASE_SECONDS), UUID.randomUUID().toString(), "");
            if (claimed != null) {
                return claimed;
            }
        }
        return null;
    }

    /** 只接受这次领取对应的回执，旧发送者晚到的结果不能覆盖新的状态。 */
    public synchronized void receipt(String id, Receipt receipt) {
        Delivery row = get(id);
        Checks.isTrue(receipt != null && validLease(row, receipt.lease()),
            () -> new IllegalStateException("投递租约已过期，请刷新"));
        boolean ok = receipt.success();
        DeliveryState state = resolveReceiptState(ok, row.attempts());
        String error = ok ? "" : Objects.toString(receipt.error(), "投递失败");
        error = error.substring(0, Math.min(error.length(), MAX_ERROR_CHARS));
        Delivery saved = outbox.saveTransition(row, state, row.attempts(),
            clock.instant().plusSeconds(ok ? 0 : retryDelaySeconds(row.attempts())), "", error);
        Checks.isNotNull(saved, () -> new IllegalStateException("投递状态已变化"));
    }

    /** 手动重试前重新核对版本和渠道，通过后从第一次尝试重新计数。 */
    public synchronized void retry(String id, long version) {
        Delivery delivery = get(id);
        Checks.isTrue(delivery.version() == version, () -> new IllegalStateException("投递状态已变化，请刷新"));
        Checks.isTrue(DeliveryState.retryable(delivery.state()), "只有失败的投递可以重试");
        Checks.isTrue(DeliveryOutboxStore.isChannelEnabled(delivery, outbox.loadSettings()),
            "通知渠道已关闭或地址已变化，请检查设置");
        Delivery saved = outbox.saveTransition(delivery, DeliveryState.PENDING, 0, clock.instant(), "", "");
        Checks.isNotNull(saved, () -> new IllegalStateException("投递状态已变化"));
    }

    /** 按接收平台的成功条件记回执，连接失败也走同一套重试处理。 */
    public void send(Delivery delivery) {
        Checks.isNotNull(delivery, "投递记录不能为空");
        try {
            if (!prepareSend(delivery)) {
                return;
            }
            SendResult res = sender.sendDetailed(delivery.target(), delivery.id(), formatWebhookPayload(delivery));
            boolean ok = res.statusCode() >= 200 && res.statusCode() < 300;
            // 有的平台 HTTP 返回成功，正文却提示消息被拒绝。
            String err = ok ? webhookResponseError(delivery.target(), res.body())
                : "Webhook 返回 HTTP " + res.statusCode();
            receipt(delivery.id(), new Receipt(delivery.lease(), err == null, err == null ? "" : err));
        } catch (Exception e) {
            try {
                // 记录失败时这条消息可能已被其他发送者接手，不能覆盖它的结果。
                receipt(delivery.id(), new Receipt(delivery.lease(), false, "Webhook 连接失败或超时，请检查地址和接收服务"));
            } catch (RuntimeException ignored) {
                log.debug("记录 Webhook 失败回执时租约已变更: {}", ignored.getMessage());
            }
        }
    }

    /** 校验飞书/钉钉 Webhook 的业务返回体，避免 HTTP 200 但业务码非 0 被误标为已投递。 */
    String webhookResponseError(String target, String body) {
        return DeliveryWebhookSupport.webhookResponseError(mapper, target, body);
    }

    /** 按常见 IM Webhook 协议自动适配载荷（飞书/Lark、钉钉、Slack、Discord），其余目标保持通用结构化 JSON。 */
    String formatWebhookPayload(Delivery delivery) {
        return DeliveryWebhookSupport.formatWebhookPayload(mapper, delivery);
    }

    @Scheduled(fixedDelayString = "${pilot.notifications.poll-ms:5000}")
    public void poll() {
        maintenance.whenAvailable(this::pollDeliveries);
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
    }

    /** 渠道关闭时取消排队中的通知，已经交给发送线程的等它自己报告结果。 */
    private void cancelDisabledOpenDeliveries(Settings next, Instant now) {
        for (Delivery delivery : outbox.openCandidates()) {
            if (!DeliveryOutboxStore.isChannelEnabled(delivery, next) && !DeliveryState.SENDING.is(delivery.state())) {
                outbox.saveTransition(delivery, DeliveryState.CANCELLED, delivery.attempts(), now, "", CHANNEL_CLOSED);
            }
        }
    }

    /** 每个渠道只接收它开启以后的结果，老任务不因新开通知被一股脑补发。 */
    private void enqueueResultItem(ResultInboxService.Item item, Settings config, boolean mobileAuto) {
        boolean needsAttention = ResultInboxService.needsAttention(item);
        String title = (needsAttention ? "需要处理 · " : "任务结果 · ") + item.title();
        if (config.desktop() && !item.at().isBefore(config.desktopSince())) {
            enqueueRow(item.id(), item.revision(), DeliveryChannel.DESKTOP, DESKTOP_TARGET, title, item.summary(),
                item.state());
        }
        if (!config.webhookUrl().isBlank() && !item.at().isBefore(config.webhookSince())) {
            enqueueRow(item.id(), item.revision(), DeliveryChannel.WEBHOOK, config.webhookUrl(), title, item.summary(),
                item.state());
        }
        // 手机还要带上会话和提醒类别，点开后才能直接找到对应任务。
        if (mobileAuto && !item.at().isBefore(config.mobileSince())) {
            String category = needsAttention ? MOBILE_CATEGORY_APPROVAL : MOBILE_CATEGORY_COMPLETED;
            enqueueRow(item.id(), item.revision(), DeliveryChannel.MOBILE, mobileTarget(category, item.sessionId()),
                title, item.summary(), item.state());
        }
    }

    private boolean enqueueRow(String resultId, String revision, DeliveryChannel channel, String target, String title,
        String summary, String outcome) {
        return outbox.enqueue(resultId, revision, channel, target, title, summary, outcome, clock.instant());
    }

    private boolean validLease(Delivery row, String lease) {
        return DeliveryState.SENDING.is(row.state()) && row.lease().equals(lease)
            && row.nextAt().isAfter(clock.instant());
    }

    /** 领取后可能等待维护锁；实际发送前重新核对租约和渠道，不能使用过期的排队快照。 */
    private synchronized boolean prepareSend(Delivery claimed) {
        Delivery row = get(claimed.id());
        if (!DeliveryChannel.WEBHOOK.is(row.channel()) || !validLease(row, claimed.lease())) {
            return false;
        }
        if (!DeliveryOutboxStore.isChannelEnabled(row, outbox.loadSettings())) {
            outbox.saveTransition(row, DeliveryState.CANCELLED, row.attempts(), clock.instant(), "", CHANNEL_CLOSED);
            return false;
        }
        return true;
    }

    private void pollDeliveries() {
        try {
            collect();
            drainDeliveries();
        } catch (RuntimeException e) {
            log.warn("通知投递暂不可用，稍后重试", e);
        }
    }

    private void drainDeliveries() {
        while (slots.tryAcquire()) {
            if (!dispatchNextDelivery()) break;
        }
    }

    /** 成功提交的任务自己归还名额，没领到通知或提交失败时由这里归还。 */
    private boolean dispatchNextDelivery() {
        boolean handedOff = false;
        try {
            Delivery delivery = claim(DeliveryChannel.WEBHOOK);
            if (delivery == null) return false;
            executor.submit(() -> executeDelivery(delivery));
            handedOff = true;
            return true;
        } finally {
            if (!handedOff) slots.release();
        }
    }

    /** 整个发送过程都算作数据目录正在使用，发送失败也得归还并发名额。 */
    private void executeDelivery(Delivery delivery) {
        try (DataMaintenance.Scope ignored = maintenance.activity()) {
            send(delivery);
        } finally {
            slots.release();
        }
    }

    private static boolean isApprovalCategory(String category) {
        if (category == null || category.isBlank()) {
            return false;
        }
        String normalized = category.strip().toLowerCase(Locale.ROOT);
        return MOBILE_CATEGORY_APPROVAL.equals(normalized) || "need_approval".equals(normalized);
    }

    private static String mobileTarget(String category, String sessionId) {
        String cleanSession = sessionId == null ? "" : sessionId.strip();
        return cleanSession.isEmpty() ? MOBILE_TARGET_PREFIX + category
            : MOBILE_TARGET_PREFIX + category + ":" + cleanSession;
    }

    private static DeliveryState resolveReceiptState(boolean ok, int attempts) {
        if (ok) {
            return DeliveryState.DELIVERED;
        }
        return attempts >= MAX_ATTEMPTS ? DeliveryState.FAILED : DeliveryState.RETRY;
    }

    private static long retryDelaySeconds(int attempts) {
        return Math.min(RETRY_MAX_SECONDS, RETRY_BASE_SECONDS << Math.min(attempts, RETRY_MAX_DOUBLINGS));
    }
}
