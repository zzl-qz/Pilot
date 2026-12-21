package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 统一防死循环收敛守卫：供 {@link CompletionGate}、{@link IndependentVerificationGate} 与 {@link VerificationLoopTracker} 复用。
 *
 * <p>从数学上保证任意验证-修复闭环在有限步数与有限墙钟时间内严格单调收敛终止：
 * <ul>
 *   <li><b>同错连续停滞检测</b>：同一归一化错误签名连续出现达到阈值（默认 {@value Config#DEFAULT_SAME_ERROR_LIMIT} 次）即熔断；</li>
 *   <li><b>震荡环（Oscillation Cycle）检测</b>：在有界签名窗口中识别 {@code A -> B -> A -> B} 或
 *       {@code A -> B -> C -> A -> B -> C} 乒乓死循环，出现 2 周期立即熔断并输出涉环签名；</li>
 *   <li><b>零有效改动重跑检测</b>：源码指纹未发生变化却反复触发相同失败时立即熔断；</li>
 *   <li><b>总次数与总墙钟时间双重硬上限</b>：即使错误不断变换或穿插短暂通过，仍受总次数、全生命周期上限与墙钟上限严格约束。</li>
 * </ul>
 */
public final class ConvergenceGuard {
    public enum Reason {
        CONTINUE, STAGNATION_SAME_ERROR, OSCILLATION_CYCLE, ZERO_EDIT_RERUN, MAX_ATTEMPTS_EXCEEDED, WALL_CLOCK_EXCEEDED
    }

    public record Config(int sameErrorLimit, int zeroEditRerunLimit, int maxCycleLength, int windowSize,
        int maxTotalAttempts, int maxLifetimeAttempts, long maxWallClockMs) {
        public static final int DEFAULT_SAME_ERROR_LIMIT = 2;
        public static final int DEFAULT_ZERO_EDIT_RERUN_LIMIT = 2;
        public static final int DEFAULT_MAX_CYCLE_LENGTH = 3;
        public static final int DEFAULT_WINDOW_SIZE = 12;
        public static final int DEFAULT_MAX_TOTAL_ATTEMPTS = 6;
        public static final long DEFAULT_MAX_WALL_CLOCK_MS = 10L * 60L * 1_000L;

        public Config {
            sameErrorLimit = Math.max(2, sameErrorLimit);
            zeroEditRerunLimit = Math.max(2, zeroEditRerunLimit);
            maxCycleLength = Math.max(2, Math.min(6, maxCycleLength));
            windowSize = Math.max(maxCycleLength * 2, windowSize);
            maxTotalAttempts = Math.max(2, maxTotalAttempts);
            maxLifetimeAttempts = Math.max(maxTotalAttempts, maxLifetimeAttempts);
            maxWallClockMs = Math.max(1L, maxWallClockMs);
        }

        public static Config defaults() {
            return new Config(DEFAULT_SAME_ERROR_LIMIT, DEFAULT_ZERO_EDIT_RERUN_LIMIT, DEFAULT_MAX_CYCLE_LENGTH,
                DEFAULT_WINDOW_SIZE, DEFAULT_MAX_TOTAL_ATTEMPTS, DEFAULT_MAX_TOTAL_ATTEMPTS * 3,
                DEFAULT_MAX_WALL_CLOCK_MS);
        }

        public static Config forGate(int sameErrorLimit, int maxTotalAttempts, long maxWallClockMs) {
            return forGate(sameErrorLimit, DEFAULT_ZERO_EDIT_RERUN_LIMIT, maxTotalAttempts, maxWallClockMs);
        }

        public static Config forGate(int sameErrorLimit, int zeroEditRerunLimit, int maxTotalAttempts,
            long maxWallClockMs) {
            int safeTotal = Math.max(2, maxTotalAttempts);
            return new Config(sameErrorLimit, zeroEditRerunLimit, DEFAULT_MAX_CYCLE_LENGTH, DEFAULT_WINDOW_SIZE,
                safeTotal, Math.max(safeTotal * 3, 18), maxWallClockMs);
        }
    }

    public record Verdict(Reason reason, int totalAttempts, int sameSignatureStreak, List<String> cycleSignatures,
        long elapsedMs, String summary) {
        public Verdict {
            reason = reason == null ? Reason.CONTINUE : reason;
            cycleSignatures = cycleSignatures == null ? List.of() : List.copyOf(cycleSignatures);
            summary = summary == null ? "" : summary;
        }

        public static Verdict ok(int totalAttempts, int sameSignatureStreak, long elapsedMs) {
            return new Verdict(Reason.CONTINUE, totalAttempts, sameSignatureStreak, List.of(), elapsedMs, "");
        }

        public boolean shouldHalt() {
            return reason != Reason.CONTINUE;
        }
    }

    private final Config config;
    private final LongSupplier nanosSource;
    private boolean hasActiveFailureWindow;
    private long firstFailureNanos;

    private final List<String> recentSignatures = new ArrayList<>();
    private String currentSourceFingerprint = "";
    private String lastFailureSourceFingerprint = "";
    private String lastFailureCommandScope = "";
    private String lastSignature = "";
    private int sameSignatureStreak;
    private int zeroEditSameFailureStreak;
    private int totalAttempts;
    private int lifetimeAttempts;
    private Verdict lastVerdict = Verdict.ok(0, 0, 0L);

    public ConvergenceGuard() {
        this(Config.defaults(), System::nanoTime);
    }

    public ConvergenceGuard(Config config) {
        this(config, System::nanoTime);
    }

    public ConvergenceGuard(Config config, LongSupplier nanosSource) {
        this.config = Objects.requireNonNull(config, "config must not be null");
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
        String sig = normalizeSignature(rawSignature);
        String fp = normalizeFingerprint(sourceFingerprint);
        String scope = normalizeScope(commandScope);
        if (fp.isEmpty()) {
            fp = currentSourceFingerprint;
        }

        totalAttempts++;
        lifetimeAttempts++;
        if (!hasActiveFailureWindow) {
            firstFailureNanos = nanosSource.getAsLong();
            hasActiveFailureWindow = true;
        }
        long elapsedMs = elapsedMillis();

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

    public synchronized long elapsedMillis() {
        if (!hasActiveFailureWindow) {
            return 0L;
        }
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(nanosSource.getAsLong() - firstFailureNanos));
    }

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
            if (n < period * 2) {
                continue;
            }
            boolean matched = true;
            Set<String> distinct = new HashSet<>();
            for (int i = 0; i < period; i++) {
                String older = recentSignatures.get(n - period * 2 + i);
                String newer = recentSignatures.get(n - period + i);
                if (!older.equals(newer)) {
                    matched = false;
                    break;
                }
                distinct.add(newer);
            }
            if (matched && distinct.size() >= 2) {
                return List.copyOf(recentSignatures.subList(n - period, n));
            }
        }
        return List.of();
    }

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
