package com.pilot.server.mobile.receipt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.ServletException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.server.mobile.receipt.MobileReceiptStorage.State;
import com.pilot.server.store.DataMaintenance;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 持久回执与设备绑定的限时请求标识存储：删除前持久化时间下限，时钟回拨或重启不能使已清理的请求重新生效。
 */
@Component
@Slf4j
public class MobileReceiptStore {

    public static final String TOKEN_PATTERN = "r3\\.[0-9]{1,16}\\.[a-f0-9-]{36}\\.[a-f0-9]{64}"; // 回执令牌正则格式

    private static final long RESPONSE_RESERVE = 24L * 1024 * 1024; // 接收新写入前预留的响应体落盘空间

    private final MobileReceiptStorage storage; // 回执文件读写与 HMAC 签名协作者
    private final DataMaintenance maintenance; // 数据维护期互斥协调器
    private final Clock clock; // 单调时钟数据源
    private final long lifetime; // 单个请求标识的有效期（毫秒）
    private final long retention; // 已确认回执清理前的保留期（毫秒）
    private final int maxCount; // 回执最大保留条数
    private final long maxBytes; // 回执目录最大占用字节数
    private final ConcurrentHashMap<String, RequestLock> requestLocks = new ConcurrentHashMap<>(); // 按请求标识分段的并发锁
    private State state; // 已加载的签名密钥与单调时间下限状态
    private long count; // 当前目录中有效回执文件总数
    private long bytes; // 当前回执文件累计占用字节数
    private long lastCleanup; // 最近一次清理完成时间戳（毫秒）
    private int lastRemoved; // 最近一次清理删除的回执条数
    private volatile String maintenanceError = ""; // 最近一次定时清理失败提示

    private static class RequestLock {
        private final AtomicInteger refs = new AtomicInteger(); // 当前排队或持有该分段锁的请求引用计数
    }

    @FunctionalInterface
    interface CheckedRunnable {
        void run() throws IOException, ServletException;
    }

    @Autowired
    public MobileReceiptStore(PilotDataDir data, ObjectMapper mapper,
        @Value("${pilot.mobile.receipts.request-hours:24}") int requestHours,
        @Value("${pilot.mobile.receipts.retention-days:30}") int retentionDays,
        @Value("${pilot.mobile.receipts.max-count:10000}") int maxCount,
        @Value("${pilot.mobile.receipts.max-bytes:536870912}") long maxBytes) {
        this(data, mapper, Clock.systemUTC(), Duration.ofHours(requestHours), Duration.ofDays(retentionDays), maxCount,
            maxBytes);
    }

    /** 请求多久还能用、确认后的回执再留多久，分别由两个时间控制。 */
    MobileReceiptStore(PilotDataDir data, ObjectMapper mapper, Clock clock, Duration lifetime, Duration retention,
        int maxCount, long maxBytes) {
        Checks.isNotNull(data, "data 不能为空");
        Checks.isNotNull(mapper, "mapper 不能为空");
        Checks.isNotNull(clock, "clock 不能为空");
        Checks.isNotNull(lifetime, "lifetime 不能为空");
        Checks.isNotNull(retention, "retention 不能为空");
        // 新请求至少要留得下一份响应，否则操作做完却没地方保存结果。
        Checks.isTrue(!lifetime.isNegative() && !lifetime.isZero() && !retention.isNegative() && maxCount >= 1
            && maxBytes >= RESPONSE_RESERVE, () -> new IllegalArgumentException("回执有效期、保留期或容量配置无效"));
        this.storage = new MobileReceiptStorage(data.file("mobile", "receipts"), mapper);
        this.maintenance = data.maintenance();
        this.clock = clock;
        this.lifetime = lifetime.toMillis();
        this.retention = retention.toMillis();
        this.maxCount = maxCount;
        this.maxBytes = maxBytes;
    }

    /** 为指定设备签发带过期时间与 HMAC 签名的请求令牌 */
    public synchronized String issue(String peer) throws IOException {
        validatePeer(peer);
        initialize();
        checkCapacity();
        String unsigned = "r3." + Math.addExact(now(), lifetime) + "." + UUID.randomUUID();
        return unsigned + "." + storage.sign(state.getKey(), peer, unsigned);
    }

    /** 只读核对请求回执：仅验签而不执行原操作，过期或容量耗尽时仍可查询 */
    public synchronized Receipt lookup(String id) throws IOException {
        verifySignature(id);
        return get(id);
    }

    /** 按完整请求标识验签并确认回执 */
    public synchronized void acknowledgeRequest(String id) throws IOException {
        String[] parts = verifySignature(id);
        acknowledge(parts[0], parts[1]);
    }

    /** 按设备标识与请求令牌确认回执；已清理或不存在时幂等返回 */
    public synchronized void acknowledge(String peer, String token) throws IOException {
        validatePeer(peer);
        MobileReceiptStorage.validateToken(token);
        String id = peer + ":" + token;
        Receipt receipt = get(id);
        if (receipt == null) {
            // 确认丢包后允许重复确认，但绝不创建回执或执行原操作
            return;
        }
        Checks.isTrue(receipt.status() != 0 && receipt.status() < 500, () -> new Rejected(Rejection.RESULT_UNCERTAIN));
        if (receipt.acknowledgedAt() == 0) {
            save(id, new Receipt(receipt.fingerprint(), receipt.status(), receipt.contentType(), receipt.body(),
                receipt.createdAt(), receipt.expiresAt(), now()));
        }
    }

    /** 汇总当前回执容量、未知状态、待确认与损坏记录统计 */
    public synchronized Status status() throws IOException {
        initialize();
        long unknown = 0;
        long unconfirmed = 0;
        long corrupt = 0;
        for (Path file : storage.listReceiptFiles()) {
            Receipt receipt = readReceiptOrNull(file);
            if (receipt == null) {
                corrupt++;
                continue;
            }
            // 没有结果或服务端出了错都得先核实，跟手机还没确认收到是两回事。
            if (receipt.status() == 0 || receipt.status() >= 500) {
                unknown++;
            } else if (receipt.acknowledgedAt() == 0) {
                unconfirmed++;
            }
        }
        return new Status(count, bytes, unknown, unconfirmed, corrupt, maxCount, maxBytes,
            count >= maxCount || bytes > maxBytes - RESPONSE_RESERVE, lifetime, retention, lastCleanup, lastRemoved,
            maintenanceError);
    }

    /** 先持久化时间下限再清理已过期且超过确认保留期的回执文件 */
    public synchronized Status cleanup() throws IOException {
        initialize();
        long time = now();
        // 必须先成功持久化下限，再删除；即使随后崩溃或系统时间回拨也无法复活旧标识
        State next = new State(state.getKey(), time);
        storage.saveState(next);
        state = next;

        int removed = 0;
        for (Path file : storage.listReceiptFiles()) {
            Receipt receipt = readReceiptOrNull(file);
            // 损坏回执保留，不能因为读取失败把它当成未执行
            if (receipt == null || !isEligibleForCleanup(receipt, time)) continue;
            long size = Files.size(file);
            Files.delete(file);
            count--;
            bytes -= size;
            removed++;
        }
        lastCleanup = time;
        lastRemoved = removed;
        maintenanceError = "";
        return status();
    }

    /** 后台定时清理过期已确认回执；清理异常时保留全部记录并更新告警文案 */
    @Scheduled(fixedDelayString = "${pilot.mobile.receipts.cleanup-ms:3600000}", initialDelay = 60000)
    public void scheduledCleanup() {
        maintenance.whenAvailable(() -> {
            try {
                cleanup();
            } catch (RuntimeException | IOException e) {
                maintenanceError = "回执清理失败，记录已保留，请检查数据目录与磁盘状态";
                log.warn(maintenanceError);
            }
        });
    }

    /** 同一请求的两次重试得排队，其他请求用自己的锁。 */
    void withRequestLock(String id, CheckedRunnable action) throws IOException, ServletException {
        // 取锁时就把等待者算进去，否则前一个请求结束后可能有人另建一把锁。
        RequestLock lock = requestLocks.compute(id, (key, existing) -> {
            RequestLock entry = existing == null ? new RequestLock() : existing;
            entry.refs.incrementAndGet();
            return entry;
        });
        try {
            synchronized (lock) {
                action.run();
            }
        } finally {
            // 最后一个使用者离开才能移除这把锁。
            requestLocks.computeIfPresent(id,
                (key, existing) -> existing.refs.decrementAndGet() <= 0 ? null : existing);
        }
    }

    static void validatePeer(String peer) {
        MobileReceiptStorage.validatePeer(peer);
    }

    /** 新请求先验签和检查有效期，确认还有地方存回执再放行。 */
    synchronized long validateNew(String id) throws IOException {
        String[] parts = verifySignature(id);
        long expiry = MobileReceiptStorage.parseExpiry(parts[1]);
        if (expiry <= now()) {
            // 仅在拒绝过期令牌时持久化时间下限，避免正常热路径每次发消息额外 fsync state.json
            checkpoint();
            throw new Rejected(Rejection.REQUEST_EXPIRED);
        }
        checkCapacity();
        return expiry;
    }

    long now() {
        return Math.max(clock.millis(), state.getFloor());
    }

    synchronized Receipt get(String id) throws IOException {
        initialize();
        Path file = storage.receiptPath(id);
        return Files.exists(file) ? storage.readReceipt(file) : null;
    }

    /** 用结果替换占位回执时只补字节差额，条数不能重复算。 */
    synchronized void save(String id, Receipt receipt) throws IOException {
        initialize();
        Path file = storage.receiptPath(id);
        boolean existed = Files.exists(file);
        long previous = existed ? Files.size(file) : 0;
        storage.writeReceipt(file, receipt);
        bytes += Files.size(file) - previous;
        if (!existed) {
            count++;
        }
    }

    static String digest(byte[] bytes) {
        return MobileReceiptStorage.digest(bytes);
    }

    /** 服务重启后第一次使用时从磁盘重算占用，读完再标成已初始化。 */
    private void initialize() throws IOException {
        if (state != null) {
            return;
        }
        State loaded = storage.loadOrCreateState(clock.millis());
        List<Path> receipts = storage.listReceiptFiles();
        long total = 0;
        for (Path receipt : receipts) {
            total += Files.size(receipt);
        }
        count = receipts.size();
        bytes = total;
        state = loaded;
    }

    private String[] verifySignature(String id) throws IOException {
        initialize();
        return storage.verifyAndSplit(state.getKey(), id);
    }

    /** 把见过的时间下限写到磁盘，避免系统时钟往回调后已过期的请求又生效。 */
    private void checkpoint() throws IOException {
        long time = now();
        if (time > state.getFloor()) {
            State next = new State(state.getKey(), time);
            storage.saveState(next);
            state = next;
        }
    }

    /** 按一整份结果预留空间，不能只看眼前的占位回执装不装得下。 */
    private void checkCapacity() {
        Checks.isTrue(count < maxCount && bytes <= maxBytes - RESPONSE_RESERVE,
            () -> new Rejected(Rejection.RECEIPT_CAPACITY));
    }

    private Receipt readReceiptOrNull(Path file) {
        try {
            return storage.readReceipt(file);
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    /** 只清理已过期、已确认且留够时间的回执，结果不明的留给用户核实。 */
    private boolean isEligibleForCleanup(Receipt receipt, long time) {
        return receipt.expiresAt() > 0 && receipt.expiresAt() <= time && receipt.status() > 0
            && receipt.status() < 500 && receipt.acknowledgedAt() > 0 && receipt.acknowledgedAt() <= time - retention;
    }

    /** 单次写操作的持久回执记录 */
    public record Receipt(String fingerprint, int status, String contentType, String body, long createdAt,
        long expiresAt, long acknowledgedAt) {
    }

    /** 回执存储容量与维护状态快照 */
    public record Status(long count, long bytes, long unknown, long unconfirmed, long corrupt, int maxCount,
        long maxBytes, boolean capacityReached, long requestLifetimeMillis, long retentionMillis, long lastCleanupAt,
        int lastRemoved, String maintenanceError) {
    }

    /** 回执请求被拒绝的原因：HTTP 状态与提示文案集中定义，枚举名即对外错误码 */
    public enum Rejection {
        INVALID_DEVICE(400, "设备标识无效，请更新电脑连接组件"),
        REQUEST_EXPIRED(410, "请求已过期，请查看任务记录核对结果；不会重新执行"),
        INVALID_REQUEST_TOKEN(400, "请求标识签名无效，请核对原请求"),
        RECEIPT_CAPACITY(507, "移动回执空间不足，请在电脑端核对待确认记录并清理；读取和结果核对仍可使用"),
        INVALID_REQUEST_ID(400, "无效的回执标识"),
        RESULT_UNCERTAIN(409, "结果仍待核实，不能确认或清理");

        private final int status; // 返回给客户端的 HTTP 状态码
        private final String message; // 面向用户的中文原因说明

        Rejection(int status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    /** 回执校验拒绝异常：一律标记为结果不确定，要求客户端只核对不重放 */
    public static class Rejected extends RuntimeException {

        private final int status; // HTTP 状态码
        private final String code; // 错误码（对应 Rejection 枚举名）
        private final boolean uncertain; // 结果是否不确定（恒为 true）

        public Rejected(Rejection reason) {
            super(reason.message);
            this.status = reason.status;
            this.code = reason.name();
            this.uncertain = true;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }

        public boolean uncertain() {
            return uncertain;
        }
    }
}
