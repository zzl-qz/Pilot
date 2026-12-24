package com.pilot.server.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.pilot.core.model.MeteredModelClient;
import com.pilot.core.model.NativeCapability;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.SettingsStore;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 按端点、模型、协议与凭证隔离的后台能力验证服务：负责并发槽位管控、有界缓存持久化与运行时拒绝熔断；
 * 实际 HTTP 协议探测与结构化结果核验由 {@link ModelCapabilityProber} 完成，探测不携带用户会话或文件。
 */
@Component
public class ModelCapabilityDiscovery implements AutoCloseable {

    private static final String CACHE_KEY = "model.capability-cache.v1"; // 能力验证缓存持久化键
    private static final int MAX_ENTRIES = 64; // 内存与落盘缓存的最大条目数
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3); // 探测建连超时
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(6); // 单次后台探测超时上限，宁可放弃也不久占槽位
    private static final long VERIFIED_TTL_MS = Duration.ofHours(6).toMillis(); // 验证通过结果缓存时长
    private static final long UNSUPPORTED_TTL_MS = Duration.ofMinutes(30).toMillis(); // 明确不支持结果缓存时长
    private static final long UNKNOWN_TTL_MS = Duration.ofMinutes(5).toMillis(); // 未知/临时失败结果重试间隔

    private final SettingsStore store; // 持久化键值存储
    private final ObjectMapper mapper; // JSON 编解码器
    private final Clock clock; // 时间源
    private final ModelCapabilityProber prober; // HTTP 协议与工具执行探测器
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor(); // 后台虚拟线程执行器
    private final Semaphore slots = new Semaphore(2); // 并发探测槽位上限
    private final Map<String, Report> cache = new LinkedHashMap<>(); // 哈希隔离的能力报告缓存
    private boolean closed; // 是否已关闭
    private volatile boolean enabled = true; // 是否开启自动后台验证

    @Value("${pilot.model.capability-discovery.enabled:true}")
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public record Report(String state, String protocol, Set<NativeCapability> capabilities, long checkedAt,
        long expiresAt, String message, int probeRequests, long inputTokens, long outputTokens) {
        public static final String CHECKING = "checking"; // 正在后台验证，结果还没回来
        public static final String VERIFIED = "verified"; // 已用真实工具调用验证通过
        public static final String UNSUPPORTED = "unsupported"; // 服务端明确拒绝，短期内不再重试
        public static final String UNKNOWN = "unknown"; // 没法下结论，稍后自动重试

        public Report {
            capabilities = Copies.set(capabilities);
        }
    }

    @Autowired
    public ModelCapabilityDiscovery(SettingsStore store, ObjectMapper mapper) {
        this(store, mapper,
            HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build(),
            Clock.systemUTC(), PROBE_TIMEOUT);
    }

    ModelCapabilityDiscovery(SettingsStore store, ObjectMapper mapper, HttpClient http, Clock clock, Duration timeout) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.prober = new ModelCapabilityProber(http, mapper, timeout);
        restoreCache();
    }

    synchronized Report cached(ModelSettings.Snapshot target, String hint) {
        if (!enabled) {
            return report("disabled", "", Set.of(), "自动验证已关闭，当前使用 Pilot 工具", 0, 0, 0);
        }
        Report existing = cache.get(key(target, hint));
        return existing != null && existing.expiresAt() > clock.millis() ? existing : null;
    }

    /** 读取已有缓存或在未命中时异步触发一次后台能力探测，调用方立即返回不阻塞主任务 */
    public synchronized Report inspect(ModelSettings.Snapshot target, String hint) {
        Report previous = cached(target, hint);
        if (previous != null) {
            return previous;
        }
        String cacheKey = key(target, hint);
        // 验证名额用完时，当前对话仍可用 Pilot 工具，不排队等结果。
        if (closed || !slots.tryAcquire()) {
            return report(Report.UNKNOWN, "", Set.of(), "后台验证繁忙，当前使用 Pilot 工具", 0, 0, 0);
        }
        Report pending = new Report(Report.CHECKING, "", Set.of(), clock.millis(), Long.MAX_VALUE,
            "正在后台自动验证服务端能力，当前任务可继续使用 Pilot 工具", 0, 0, 0);
        if (!evictIfFull()) {
            slots.release();
            return report(Report.UNKNOWN, "", Set.of(), "后台验证繁忙", 0, 0, 0);
        }
        // 先让后续请求看见正在检查，再把网络请求交给后台。
        cache.put(cacheKey, pending);
        executor.execute(() -> runProbe(cacheKey, target, hint, pending));
        return pending;
    }

    /** 记录运行时原生工具被服务端拒绝，降级回 Pilot 本地工具 */
    public void reject(ModelSettings.Snapshot target, String hint, String protocol) {
        reject(target, hint, protocol, false);
    }

    /** 记录运行时原生工具或协议路由被服务端拒绝，并立即覆盖缓存防止迟到探测写回 */
    public synchronized void reject(ModelSettings.Snapshot target, String hint, String protocol,
        boolean protocolRejected) {
        cache.put(key(target, hint), report(protocolRejected ? Report.UNKNOWN : Report.UNSUPPORTED, protocol, Set.of(),
            protocolRejected ? "当前协议路由不可用，正在自动选择兼容协议并使用 Pilot 工具" : "实际请求拒绝了原生工具，已自动切回 Pilot 工具，稍后重新验证", 0, 0, 0));
        while (cache.size() > MAX_ENTRIES) {
            String oldest = findEvictableKey();
            if (oldest == null) {
                break;
            }
            cache.remove(oldest);
        }
        persist();
    }

    static URI endpoint(String value, String protocol) {
        return ModelCapabilityProber.endpoint(value, protocol);
    }

    static boolean executed(JsonNode body, String protocol, NativeCapability capability) {
        return ModelCapabilityProber.executed(body, protocol, capability);
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        closed = true;
        executor.shutdownNow();
    }

    /** 探测和当前任务分开，只有仍在等待这次结果的记录才允许更新。 */
    private void runProbe(String cacheKey, ModelSettings.Snapshot target, String hint, Report pending) {
        try {
            Report result;
            try {
                ModelCapabilityProber.ProbeOutcome outcome = prober.probe(target, hint);
                result = report(outcome.getState(), outcome.getProtocol(), outcome.getCapabilities(),
                    outcome.getMessage(), outcome.getProbeRequests(), outcome.getInputTokens(),
                    outcome.getOutputTokens());
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                result = report(Report.UNKNOWN, "", Set.of(), "后台验证已中断，当前使用 Pilot 工具", 0, 0, 0);
            } catch (Exception failure) {
                result = report(Report.UNKNOWN, "", Set.of(), "暂时无法确认服务端能力，稍后自动重试；当前使用 Pilot 工具", 0, 0, 0);
            }
            synchronized (this) {
                // 运行时拒绝、关闭或新一轮探测不能被迟到的后台结果覆盖
                if (!closed && cache.get(cacheKey) == pending) {
                    cache.put(cacheKey, result);
                    persist();
                }
            }
        } finally {
            slots.release();
        }
    }

    private void restoreCache() {
        try {
            String saved = store.find(CACHE_KEY).orElse("{}");
            restoreCacheEntries(mapper.readTree(saved));
        } catch (RuntimeException ignored) {
            // 缓存损坏只影响加速，不影响正常任务与下一轮自动验证
        }
    }

    /** 重启前还在检查的任务已经不在了，连同过期结果一起跳过。 */
    private void restoreCacheEntries(JsonNode entries) {
        for (var property : entries.properties()) {
            if (cache.size() >= MAX_ENTRIES) break;
            Report value = mapper.treeToValue(property.getValue(), Report.class);
            if (value.expiresAt() <= clock.millis() || Report.CHECKING.equals(value.state())) continue;
            cache.put(property.getKey(), value);
        }
    }

    /** 缓存满了又没有能移走的记录，就先不启动新的检查。 */
    private boolean evictIfFull() {
        if (cache.size() < MAX_ENTRIES) {
            return true;
        }
        String removable = findEvictableKey();
        if (removable == null) {
            return false;
        }
        cache.remove(removable);
        return true;
    }

    private String findEvictableKey() {
        return cache.entrySet().stream().filter(item -> !Report.CHECKING.equals(item.getValue().state()))
            .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    /** 已验证、不支持和暂时无法判断的结果分别设置有效期，决定下次何时重新探测。 */
    private Report report(String state, String protocol, Set<NativeCapability> capabilities, String message,
        int requests, long input, long output) {
        long ttl = Report.VERIFIED.equals(state) ? VERIFIED_TTL_MS
            : Report.UNSUPPORTED.equals(state) ? UNSUPPORTED_TTL_MS : UNKNOWN_TTL_MS;
        long now = clock.millis();
        return new Report(state, protocol, capabilities, now, now + ttl, message, requests, input, output);
    }

    private static String key(ModelSettings.Snapshot target, String hint) {
        return MeteredModelClient.hash(target.endpoint() + "\n" + target.model() + "\n"
            + MeteredModelClient.hash(target.apiKey() == null ? "" : target.apiKey()) + "\n" + hint);
    }

    /** 只保存重启后还能用的结果，进行中的任务不能靠恢复缓存继续跑。 */
    private void persist() {
        try {
            Map<String, Report> saved = new LinkedHashMap<>();
            long now = clock.millis();
            cache.forEach((key, value) -> {
                if (!Report.CHECKING.equals(value.state()) && value.expiresAt() > now) {
                    saved.put(key, value);
                }
            });
            store.save(CACHE_KEY, mapper.writeValueAsString(saved));
        } catch (RuntimeException ignored) {
            // 落盘失败不重放已经完成的探测，也不影响当前任务
        }
    }
}
