package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.pilot.kit.util.Checks;

/**
 * 统一防死循环收敛守卫：供 CompletionGate、IndependentVerificationGate 与 VerificationLoopTracker 复用，
 * 通过同错停滞、震荡环、零改动重跑以及总次数/墙钟上限保证验证修复闭环单调收敛终止。
 */
public class ConvergenceGuard {
    /** 熔断判定原因枚举 */
    public enum Reason {
        CONTINUE, STAGNATION_SAME_ERROR, OSCILLATION_CYCLE, ZERO_EDIT_RERUN, MAX_ATTEMPTS_EXCEEDED, WALL_CLOCK_EXCEEDED
    }

    /** 守卫阈值配置：构造时自动兜底合法下限，避免传入过小值把正常修复提前掐断 */
    public record Config(int sameErrorLimit, int zeroEditRerunLimit, int maxCycleLength, int windowSize,
        int maxTotalAttempts, int maxLifetimeAttempts, long maxWallClockMs) {
        public static final int DEFAULT_SAME_ERROR_LIMIT = 2; // 默认同错连续 2 次熔断
        public static final int DEFAULT_ZERO_EDIT_RERUN_LIMIT = 2; // 默认不改代码空跑同错 2 次熔断
        public static final int DEFAULT_MAX_CYCLE_LENGTH = 3; // 默认最多检测 3 步震荡环（如 A->B->C->A->B->C）
        public static final int DEFAULT_WINDOW_SIZE = 12; // 震荡检测滑动窗口容量
        public static final int DEFAULT_MAX_TOTAL_ATTEMPTS = 6; // 单段连续失败硬上限
        public static final long DEFAULT_MAX_WALL_CLOCK_MS = 10L * 60L * 1_000L; // 单段失败窗口墙钟硬上限（10 分钟）

        /** 兜底各项阈值到安全区间，保证至少能检出 2 周期震荡环 */
        public Config {
            sameErrorLimit = Math.max(2, sameErrorLimit);
            zeroEditRerunLimit = Math.max(2, zeroEditRerunLimit);
            maxCycleLength = Math.max(2, Math.min(6, maxCycleLength));
            windowSize = Math.max(maxCycleLength * 2, windowSize);
            maxTotalAttempts = Math.max(2, maxTotalAttempts);
            maxLifetimeAttempts = Math.max(maxTotalAttempts, maxLifetimeAttempts);
            maxWallClockMs = Math.max(1L, maxWallClockMs);
        }

        /** 返回通用默认守卫配置 */
        public static Config defaults() {
            return new Config(DEFAULT_SAME_ERROR_LIMIT, DEFAULT_ZERO_EDIT_RERUN_LIMIT, DEFAULT_MAX_CYCLE_LENGTH,
                DEFAULT_WINDOW_SIZE, DEFAULT_MAX_TOTAL_ATTEMPTS, DEFAULT_MAX_TOTAL_ATTEMPTS * 3,
                DEFAULT_MAX_WALL_CLOCK_MS);
        }

        /** 按门禁场景快速构造配置（零改动重跑沿用默认上限） */
        public static Config forGate(int sameErrorLimit, int maxTotalAttempts, long maxWallClockMs) {
            return forGate(sameErrorLimit, DEFAULT_ZERO_EDIT_RERUN_LIMIT, maxTotalAttempts, maxWallClockMs);
        }

        /** 按门禁场景构造配置，并自动推算全生命周期总失败上限（防 pass/fail 交替活锁） */
        public static Config forGate(int sameErrorLimit, int zeroEditRerunLimit, int maxTotalAttempts,
            long maxWallClockMs) {
            int safeTotal = Math.max(2, maxTotalAttempts);
            return new Config(sameErrorLimit, zeroEditRerunLimit, DEFAULT_MAX_CYCLE_LENGTH, DEFAULT_WINDOW_SIZE,
                safeTotal, Math.max(safeTotal * 3, 18), maxWallClockMs);
        }
    }

    /** 单次失败后的收敛判定结果，包含是否该立刻停手及人类可读摘要 */
    public record Verdict(Reason reason, int totalAttempts, int sameSignatureStreak, List<String> cycleSignatures,
        long elapsedMs, String summary) {
        /** 兜底空字段，防止调用方拿到 null 列表或 null 原因 */
        public Verdict {
            reason = reason == null ? Reason.CONTINUE : reason;
            cycleSignatures = cycleSignatures == null ? List.of() : List.copyOf(cycleSignatures);
            summary = summary == null ? "" : summary;
        }

        /** 构造“允许继续修复”的正常判定 */
        public static Verdict ok(int totalAttempts, int sameSignatureStreak, long elapsedMs) {
            return new Verdict(Reason.CONTINUE, totalAttempts, sameSignatureStreak, List.of(), elapsedMs, "");
        }

        public boolean shouldHalt() {
            return reason != Reason.CONTINUE;
        }
    }

    private final Config config; // 熔断阈值配置
    private final LongSupplier nanosSource; // 可注入的单调时钟，方便单测精确控时
    private boolean hasActiveFailureWindow; // 当前是否处于连续失败计时段内
    private long firstFailureNanos; // 本段第一次失败的时间戳

    private final List<String> recentSignatures = new ArrayList<>(); // 近期失败签名滑动窗口（查震荡环用）
    private String currentSourceFingerprint = ""; // 最近一次源码改动后的指纹
    private String lastFailureSourceFingerprint = ""; // 上一次失败时的源码指纹
    private String lastFailureCommandScope = ""; // 上一次失败的命令作用域（区分全量转缩窄复现）
    private String lastSignature = ""; // 上一次失败的归一化签名
    private int sameSignatureStreak; // 连续命中同一失败签名的次数
    private int zeroEditSameFailureStreak; // 代码没变且命令未缩窄却连续同错的次数
    private int totalAttempts; // 本段失败累计次数（通过验证后清零）
    private int lifetimeAttempts; // 全生命周期累计失败次数（永不清零，防 pass-fail 活锁）
    private Verdict lastVerdict = Verdict.ok(0, 0, 0L); // 最近一次判定快照

    public ConvergenceGuard() {
        this(Config.defaults(), System::nanoTime);
    }

    public ConvergenceGuard(Config config) {
        this(config, System::nanoTime);
    }

    public ConvergenceGuard(Config config, LongSupplier nanosSource) {
        this.config = Checks.isNotNull(config, "config 不能为空");
        this.nanosSource = nanosSource == null ? System::nanoTime : nanosSource;
    }

    /** 记录源码发生变化：更新源码指纹，但不清空震荡窗口与总失败计数，确保跨编辑的乒乓震荡与同错停滞无处可逃。 */
    public synchronized void onCodeChanged(String sourceFingerprint) {
        currentSourceFingerprint = normalizeFingerprint(sourceFingerprint);
    }

    /** 记录一次真实通过验证：清空当前失败连击、活跃窗口与当前失败段墙钟起点，但保留全生命周期计数以防 pass-fail 交替活锁。 */
    public synchronized void recordPass() {
        recentSignatures.clear();
        lastSignature = "";
        lastFailureSourceFingerprint = "";
        lastFailureCommandScope = "";
        sameSignatureStreak = 0;
        zeroEditSameFailureStreak = 0;
        totalAttempts = 0;
        hasActiveFailureWindow = false;
        firstFailureNanos = 0L;
        lastVerdict = Verdict.ok(0, 0, 0L);
    }

    /** 记录一次验证/运行时失败并返回确定性收敛判定。 */
    public synchronized Verdict recordFailure(String rawSignature) {
        return recordFailure(rawSignature, currentSourceFingerprint);
    }

    /** 记录一次验证/运行时失败（携带显式源码指纹），返回确定性收敛判定。 */
    public synchronized Verdict recordFailure(String rawSignature, String sourceFingerprint) {
        return recordFailure(rawSignature, sourceFingerprint, "");
    }

    /** 记录一次验证/运行时失败（携带显式源码指纹与命令作用域，区分全量转缩窄单测复现），返回确定性收敛判定。 */
    public synchronized Verdict recordFailure(String rawSignature, String sourceFingerprint, String commandScope) {
        // 1. 先归一化输入，未显式传指纹时回退到最近一次 onCodeChanged 记下的指纹
        String sig = normalizeSignature(rawSignature);
        String fp = normalizeFingerprint(sourceFingerprint);
        String scope = normalizeScope(commandScope);
        if (fp.isEmpty()) {
            fp = currentSourceFingerprint;
        }

        // 2. 累加本段与全生命周期失败次数，并在首次失败时启动墙钟计时
        totalAttempts++;
        lifetimeAttempts++;
        if (!hasActiveFailureWindow) {
            firstFailureNanos = nanosSource.getAsLong();
            hasActiveFailureWindow = true;
        }
        long elapsedMs = elapsedMillis();

        // 3. 更新连续同错计数与“零改动空转”计数：从全量测试缩窄到单测复现不算空转
        boolean sameSig = sig.equals(lastSignature);
        sameSignatureStreak = sameSig ? sameSignatureStreak + 1 : 1;

        boolean sameSourceWithoutEdit = !fp.isEmpty() && fp.equals(lastFailureSourceFingerprint);
        boolean narrowedCommandScope =
            !scope.isEmpty() && !lastFailureCommandScope.isEmpty() && !scope.equals(lastFailureCommandScope);
        zeroEditSameFailureStreak =
            (sameSig && sameSourceWithoutEdit && !narrowedCommandScope) ? zeroEditSameFailureStreak + 1 : 1;

        lastSignature = sig;
        lastFailureSourceFingerprint = fp;
        lastFailureCommandScope = scope;
        appendWindow(sig);

        // 4. 按优先级依次判定 5 道熔断闸：墙钟超时 -> 零改动重跑 -> 连续同错 -> 乒乓震荡 -> 总次数上限
        if (totalAttempts >= 2 && elapsedMs >= config.maxWallClockMs()) {
            lastVerdict = new Verdict(Reason.WALL_CLOCK_EXCEEDED, totalAttempts, sameSignatureStreak, List.of(),
                elapsedMs, "验证修复循环已超过墙钟时间硬上限（" + elapsedMs + "ms >= " + config.maxWallClockMs() + "ms），已自动熔断止损");
            return lastVerdict;
        }
        if (sameSourceWithoutEdit && zeroEditSameFailureStreak >= config.zeroEditRerunLimit()) {
            lastVerdict = new Verdict(Reason.ZERO_EDIT_RERUN, totalAttempts, sameSignatureStreak, List.of(), elapsedMs,
                "源码指纹（" + fp + "）未发生变化却重复触发相同失败签名（" + sig + "）" + zeroEditSameFailureStreak + " 次，已判定零有效改动空转并立即熔断");
            return lastVerdict;
        }
        if (sameSignatureStreak >= config.sameErrorLimit()) {
            lastVerdict = new Verdict(Reason.STAGNATION_SAME_ERROR, totalAttempts, sameSignatureStreak, List.of(),
                elapsedMs, "同一归一化错误签名（" + sig + "）连续出现 " + sameSignatureStreak + " 次，已判定停滞并立即熔断");
            return lastVerdict;
        }
        List<String> cycle = detectOscillationCycle();
        if (!cycle.isEmpty()) {
            String cycleDesc = String.join(" -> ", cycle) + " -> " + String.join(" -> ", cycle);
            lastVerdict = new Verdict(Reason.OSCILLATION_CYCLE, totalAttempts, sameSignatureStreak, cycle, elapsedMs,
                "检测到验证失败乒乓震荡环（" + cycleDesc + "），已立即熔断防止死循环");
            return lastVerdict;
        }
        if (totalAttempts >= config.maxTotalAttempts() || lifetimeAttempts >= config.maxLifetimeAttempts()) {
            String detail = lifetimeAttempts >= config.maxLifetimeAttempts()
                ? "全生命周期累计验证失败已达硬上限（" + lifetimeAttempts + "/" + config.maxLifetimeAttempts() + "）"
                : "本轮验证失败次数已达硬上限（" + totalAttempts + "/" + config.maxTotalAttempts() + "）";
            lastVerdict = new Verdict(Reason.MAX_ATTEMPTS_EXCEEDED, totalAttempts, sameSignatureStreak, List.of(),
                elapsedMs, detail + "，已自动熔断终止");
            return lastVerdict;
        }
        lastVerdict = Verdict.ok(totalAttempts, sameSignatureStreak, elapsedMs);
        return lastVerdict;
    }

    public synchronized Verdict lastVerdict() {
        return lastVerdict;
    }

    public synchronized int totalAttempts() {
        return totalAttempts;
    }

    public synchronized int sameSignatureStreak() {
        return sameSignatureStreak;
    }

    public synchronized List<String> recentSignatures() {
        return List.copyOf(recentSignatures);
    }

    /** 返回本段连续失败已消耗的墙钟毫秒数，未进入失败窗口时返回 0 */
    public synchronized long elapsedMillis() {
        if (!hasActiveFailureWindow) {
            return 0L;
        }
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - firstFailureNanos));
    }

    /** 把本次失败签名追加到滑动窗口，超出容量时淘汰最早一条 */
    private void appendWindow(String signature) {
        recentSignatures.add(signature);
        while (recentSignatures.size() > config.windowSize()) {
            recentSignatures.removeFirst();
        }
    }

    /**
     * 在有界窗口尾部检测长度为 {@code 2..maxCycleLength} 的 2 周期震荡环（如 {@code A->B->A->B} 或 {@code A->B->C->A->B->C}）。
     * 周期内至少包含 2 个不同签名（长度 1 的重复由同错停滞规则处理）。
     */
    private List<String> detectOscillationCycle() {
        int n = recentSignatures.size();
        for (int period = 2; period <= config.maxCycleLength(); period++) {
            if (n < period * 2) continue;
            if (matchesCyclePeriod(n, period)) {
                return List.copyOf(recentSignatures.subList(n - period, n));
            }
        }
        return List.of();
    }

    /** 逐位核对窗口最后两段长度为 period 的序列是否完全一致且包含至少 2 种不同签名 */
    private boolean matchesCyclePeriod(int n, int period) {
        Set<String> distinct = new HashSet<>();
        for (int i = 0; i < period; i++) {
            String older = recentSignatures.get(n - period * 2 + i);
            String newer = recentSignatures.get(n - period + i);
            if (!older.equals(newer)) return false;
            distinct.add(newer);
        }
        return distinct.size() >= 2;
    }

    /** 把错误签名压平空白并转小写，空串统一兜底为 <unknown> */
    static String normalizeSignature(String raw) {
        if (raw == null || raw.isBlank()) {
            return "<unknown>";
        }
        return raw.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String normalizeFingerprint(String raw) {
        return raw == null ? "" : raw.strip();
    }

    private static String normalizeScope(String raw) {
        return raw == null ? "" : raw.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
