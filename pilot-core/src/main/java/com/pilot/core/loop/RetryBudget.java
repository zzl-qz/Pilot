package com.pilot.core.loop;

import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

import com.pilot.kit.util.Checks;

/**
 * 模型请求重试预算与熔断治理：对可重试故障按档位做指数退避与等量抖动，
 * 在总次数、总耗时、服务端 Retry-After 冷却与连续失败熔断边界内决定是否继续等待
 */
public class RetryBudget {

    private static final long MAX_RETRY_AFTER_HINT_MS = 120_000L; // 429 限流 Retry-After 最长接受 2 分钟
    private static final long MAX_SERVER_ERROR_RETRY_AFTER_FIRST_MS = 15_000L; // 5xx 首次故障 Retry-After 封顶 15 秒
    private static final long MAX_SERVER_ERROR_RETRY_AFTER_MS = 30_000L; // 5xx 后续故障 Retry-After 封顶 30 秒
    private static final long RATE_LIMIT_MIN_BASE_MS = 2_000L; // 429 限流首轮最低退避 2 秒
    private static final long RATE_LIMIT_MIN_MAX_MS = 60_000L; // 429 限流单次退避最低封顶 60 秒
    private static final long SERVER_ERROR_MIN_MAX_MS = 45_000L; // 5xx 服务端异常单次退避最低封顶 45 秒

    /**
     * 按故障类型区分的分级退避档位：429 限流更舒缓，5xx 中档退避，网络断连快速首试再退避
     */
    public enum Tier {
        DEFAULT, RATE_LIMIT, SERVER_ERROR, NETWORK
    }

    /**
     * 重试预算参数：最大次数（不含首试）、最长总耗时、首轮基准等待、单次封顶与连续失败熔断阈值
     */
    public record Settings(int maxAttempts, long maxElapsedMs, long baseDelayMs, long maxDelayMs,
        int breakerAfterFailures) {

        // 校验各项参数非负，并把基准和封顶等待时长拉到合法正数区间
        public Settings {
            Checks.isTrue(maxAttempts >= 0, "最大重试次数不能为负数");
            Checks.isTrue(maxElapsedMs >= 0, "最大重试总时长不能为负数");
            baseDelayMs = Math.max(1L, baseDelayMs);
            maxDelayMs = Math.max(baseDelayMs, maxDelayMs);
            Checks.isTrue(breakerAfterFailures >= 0, "连续失败熔断阈值不能为负数");
        }

        /**
         * 默认配置：最多 60 次、最长 30 分钟、1 秒起翻倍至 30 秒、连续失败 20 次熔断
         */
        public static Settings defaults() {
            return new Settings(60, 30 * 60_000L, 1_000L, 30_000L, 20);
        }

        /**
         * 从系统属性读取覆盖参数，便于本机按需调优
         */
        public static Settings fromSystemProperties() {
            Settings defaults = defaults();
            return new Settings(integer("pilot.retry.max-attempts", defaults.maxAttempts()),
                integer("pilot.retry.max-elapsed-seconds", (int)(defaults.maxElapsedMs() / 1000)) * 1000L,
                integer("pilot.retry.base-delay-ms", (int)defaults.baseDelayMs()),
                integer("pilot.retry.max-delay-ms", (int)defaults.maxDelayMs()),
                integer("pilot.retry.breaker-after-failures", defaults.breakerAfterFailures()));
        }

        // 读取整型 JVM 属性，未配置或格式非法时回退默认值
        private static int integer(String key, int fallback) {
            String raw = System.getProperty(key);
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return Integer.parseInt(raw.strip());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }

    /**
     * 单次失败后的重试裁决：是否继续、重试序号、建议等待时长、已耗时、剩余预算（-1 表示无上限）与熔断标记
     */
    public record Decision(boolean retry, int attempt, long delayMs, long elapsedMs, long remainingMs,
        boolean circuitOpen, String reason) {

        public Decision {
            reason = reason == null ? "" : reason;
        }
    }

    private final Settings settings; // 生效的重试配额与退避配置
    private final LongSupplier clock; // 毫秒时钟源
    private final DoubleSupplier random; // 抖动随机数源（范围 [0, 1]）
    private boolean started; // 当前故障周期是否已开始计时
    private long startedAt; // 首次失败时间戳
    private int attempts; // 当前周期已记录的失败次数
    private int consecutiveFailures; // 连续失败次数
    private int consecutiveNetworkFailures; // 连续连接级中断次数

    public RetryBudget(Settings settings) {
        this(settings, System::currentTimeMillis, Math::random);
    }

    /** 构造可注入时钟与随机数源的重试预算（便于单测确定性验证） */
    public RetryBudget(Settings settings, LongSupplier clock, DoubleSupplier random) {
        this.settings = Checks.isNotNull(settings, "重试预算配置不能为空");
        this.clock = Checks.isNotNull(clock, "时钟提供者不能为空");
        this.random = Checks.isNotNull(random, "随机数提供者不能为空");
    }

    public static RetryBudget fromSystemProperties() {
        return new RetryBudget(Settings.fromSystemProperties());
    }

    /**
     * 一次请求成功后清零状态，下一次故障重新计算退避与预算
     */
    public synchronized void reset() {
        started = false;
        startedAt = 0;
        attempts = 0;
        consecutiveFailures = 0;
        consecutiveNetworkFailures = 0;
    }

    public synchronized int attempts() {
        return attempts;
    }

    /**
     * 返回生效的最大重试次数，供界面展示进度
     */
    public int maxAttempts() {
        return settings.maxAttempts();
    }

    /**
     * 系统休眠唤醒后补偿时钟跳变，避免休眠时长耗尽总预算或误触发熔断
     */
    public synchronized void compensateSleep(long sleptMs) {
        if (sleptMs <= 0) {
            return;
        }
        if (started) {
            long now = clock.getAsLong();
            startedAt = Math.min(now, startedAt + sleptMs);
        }
        consecutiveFailures = 0;
        consecutiveNetworkFailures = 0;
    }

    /**
     * 按默认档位记录一次可重试失败并返回裁决
     */
    public synchronized Decision afterFailure(String reason) {
        return afterFailure(reason, Tier.DEFAULT, -1L);
    }

    /**
     * 按分级退避档位与可选服务端 Retry-After 毫秒提示裁决下一次重试等待
     */
    public synchronized Decision afterFailure(String reason, Tier tier, long retryAfterMs) {
        // 从第一次失败开始计时，后续的等待也占这段总时间
        long now = clock.getAsLong();
        if (!started) {
            started = true;
            startedAt = now;
        }
        attempts++;
        consecutiveFailures++;

        long elapsed = Math.max(0L, now - startedAt);
        long remaining = settings.maxElapsedMs() <= 0 ? -1 : Math.max(0L, settings.maxElapsedMs() - elapsed);
        Tier effectiveTier = tier == null ? Tier.DEFAULT : tier;

        // 连续断网单独计数。中间只要有一次换成别的错误，就不能当成一直连不上
        boolean connectionDrop = effectiveTier == Tier.NETWORK && ModelRetryPolicy.connectionLost(reason);
        consecutiveNetworkFailures = connectionDrop ? consecutiveNetworkFailures + 1 : 0;
        long delay = delayFor(Math.max(1, consecutiveFailures), effectiveTier);

        if (settings.breakerAfterFailures() > 0 && connectionDrop
            && consecutiveNetworkFailures >= ModelRetryPolicy.CONNECTION_BREAKER_FAILURES) {
            return new Decision(false, attempts, 0, elapsed, remaining, true,
                clip(reason) + "（连续 " + consecutiveNetworkFailures + " 次连接失败，已快速熔断；将尝试切换备用端点或可稍后继续执行）");
        }
        if (settings.breakerAfterFailures() > 0 && consecutiveFailures >= settings.breakerAfterFailures()) {
            return new Decision(false, attempts, 0, elapsed, remaining, true,
                clip(reason) + "（连续失败 " + consecutiveFailures + " 次，已熔断）");
        }

        // 没触发连续失败限制，也得检查这轮还能重试几次、还能等多久
        if (attempts > settings.maxAttempts()) {
            return new Decision(false, attempts, 0, elapsed, remaining, false,
                clip(reason) + "（重试次数已达上限 " + settings.maxAttempts() + "）");
        }
        if (remaining == 0) {
            return new Decision(false, attempts, 0, elapsed, 0, false,
                clip(reason) + "（重试总时长已达上限 " + (settings.maxElapsedMs() / 1000) + " 秒）");
        }
        if (retryAfterMs <= 0) return retryDecision(delay, elapsed, remaining, reason);
        boolean strictRateLimit = effectiveTier == Tier.RATE_LIMIT;
        long hintCap = strictRateLimit ? MAX_RETRY_AFTER_HINT_MS
            : consecutiveFailures <= 1 ? MAX_SERVER_ERROR_RETRY_AFTER_FIRST_MS : MAX_SERVER_ERROR_RETRY_AFTER_MS;
        if (strictRateLimit && (retryAfterMs > hintCap || (remaining > 0 && retryAfterMs > remaining))) {
            return new Decision(false, attempts, 0, elapsed, remaining, false,
                clip(reason) + "（服务端要求冷却 " + retryAfterMs + " 毫秒，超过可用等待时间）");
        }
        // 限流时不能早于服务指定的时间重试。服务端故障给出的等待时间则有上限
        long effectiveHint = strictRateLimit ? retryAfterMs : Math.min(hintCap, retryAfterMs);
        long spread =
            strictRateLimit || effectiveTier == Tier.SERVER_ERROR ? Math.min(1_000L, effectiveHint / 10) : 0;
        long jitter = spread == 0 ? 0 : (long)(spread * Math.clamp(random.getAsDouble(), 0.0, 1.0));
        delay = Math.max(delay, Math.min(hintCap, effectiveHint + jitter));
        return retryDecision(delay, elapsed, remaining, reason);
    }

    // 构造“继续重试”裁决，确保等待时长不会越过剩余总时间预算
    private Decision retryDecision(long delay, long elapsed, long remaining, String reason) {
        // 剩余预算不足覆盖完整退避时缩短等待，避免等完即超预算
        long bounded = remaining > 0 ? Math.min(delay, remaining) : delay;
        return new Decision(true, attempts, bounded, elapsed, remaining, false, clip(reason));
    }

    /**
     * 计算第 attempt 次重试的等量抖动退避时长（默认档位）
     */
    long delayFor(int attempt) {
        return delayFor(attempt, Tier.DEFAULT);
    }

    // 按档位算指数翻倍 + 等量抖动（Equal Jitter）退避时长
    long delayFor(int attempt, Tier tier) {
        long base = tierBaseDelayMs(tier);
        long max = tierMaxDelayMs(tier, base);
        int exponent = Math.max(0, Math.min(attempt - 1, 20));
        long exponential = base << Math.min(exponent, 20);
        long capped = Math.min(max, Math.max(base, exponential));
        double jitter = Math.max(0.0, Math.min(1.0, random.getAsDouble()));
        // 等量抖动使实际等待落在 [capped/2, capped]，避免并发任务同步重连
        return Math.max(1L, (long)(capped * (0.5 + 0.5 * jitter)));
    }

    // 429 限流首轮起步至少 2 倍基准且不低于 2 秒，其他档位沿用基准
    private long tierBaseDelayMs(Tier tier) {
        long base = settings.baseDelayMs();
        return switch (tier) {
            case RATE_LIMIT -> Math.max(RATE_LIMIT_MIN_BASE_MS, base * 2);
            case SERVER_ERROR, NETWORK, DEFAULT -> base;
        };
    }

    // 429 限流和 5xx 服务端异常提高单次封顶时长，避免高频撞墙
    private long tierMaxDelayMs(Tier tier, long base) {
        long max = settings.maxDelayMs();
        long tiered = switch (tier) {
            case RATE_LIMIT -> Math.max(RATE_LIMIT_MIN_MAX_MS, max * 2);
            case SERVER_ERROR -> Math.max(SERVER_ERROR_MIN_MAX_MS, (max * 3) / 2);
            case NETWORK, DEFAULT -> max;
        };
        return Math.max(base, tiered);
    }

    // 把失败原因压成单行并截到 200 字以内，防界面或日志被大段 HTML 刷屏
    private static String clip(String reason) {
        if (reason == null) {
            return "";
        }
        String oneLine = reason.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= 200 ? oneLine : oneLine.substring(0, 200);
    }
}
