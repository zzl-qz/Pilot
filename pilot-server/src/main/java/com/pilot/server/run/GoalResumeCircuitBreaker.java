package com.pilot.server.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 重启自动续跑的持久化崩溃环熔断器（Crash-Loop Circuit Breaker）。
 *
 * <p>防无限重启循环的两道硬防线：
 * <ul>
 *   <li>总次数硬上限：同一会话最多自动续跑 {@value #DEFAULT_MAX_AUTO_RESUMES} 次（可配置，受硬上限 {@value #HARD_MAX_AUTO_RESUMES} 保护）；</li>
 *   <li>快速崩溃熔断：若上次自动续跑后不足 {@value #DEFAULT_RAPID_CRASH_WINDOW_SECONDS}s 进程就再次崩溃/中断，
 *       累计快速崩溃达 {@value #DEFAULT_RAPID_CRASH_THRESHOLD} 次立即永久熔断，保持 {@code INTERRUPTED} 等待人工介入；</li>
 *   <li>写前落盘与失败封闭（fail-closed）：每次放行续跑前先原子写盘，状态文件损坏或无法落盘时直接拒绝自动续跑。</li>
 * </ul>
 */
@Slf4j
public final class GoalResumeCircuitBreaker {
    public static final int DEFAULT_MAX_AUTO_RESUMES = 3;
    public static final int HARD_MAX_AUTO_RESUMES = 5;
    public static final long DEFAULT_RAPID_CRASH_WINDOW_SECONDS = 60L;
    public static final long MIN_RAPID_CRASH_WINDOW_SECONDS = 5L;
    public static final long HARD_MAX_RAPID_CRASH_WINDOW_SECONDS = 3_600L;
    public static final int DEFAULT_RAPID_CRASH_THRESHOLD = 2;
    public static final int HARD_MAX_RAPID_CRASH_THRESHOLD = 5;

    private static final int SCHEMA_VERSION = 1;

    public record SessionResumeState(int resumeAttempts, long lastResumeAtEpochMillis, int rapidCrashCount,
        boolean tripped, String trippedReason, long updatedAtEpochMillis) {
        public SessionResumeState {
            resumeAttempts = Math.max(0, resumeAttempts);
            lastResumeAtEpochMillis = Math.max(0L, lastResumeAtEpochMillis);
            rapidCrashCount = Math.max(0, rapidCrashCount);
            trippedReason = Copies.trimmed(trippedReason);
            updatedAtEpochMillis = Math.max(0L, updatedAtEpochMillis);
        }

        public static SessionResumeState empty() {
            return new SessionResumeState(0, 0L, 0, false, "", 0L);
        }
    }

    public record Decision(boolean allowed, int attempt, int maxAttempts, int rapidCrashCount, boolean tripped,
        String reason) {
        public Decision {
            reason = Copies.trimmed(reason);
        }
    }

    private record PersistedState(int version, Map<String, SessionResumeState> sessions) {
        PersistedState {
            sessions = sessions == null ? Map.of() : Map.copyOf(sessions);
        }
    }

    private final Path stateFile;
    private final ObjectMapper mapper;
    private final int maxAutoResumes;
    private final long rapidCrashWindowSeconds;
    private final long rapidCrashWindowMillis;
    private final int rapidCrashThreshold;
    private final Map<String, SessionResumeState> inMemoryStates = new LinkedHashMap<>();

    public GoalResumeCircuitBreaker(PilotDataDir dataDir, ObjectMapper mapper) {
        this(dataDir == null ? null : dataDir.file("recovery", "goal-auto-resume.json"), mapper,
            DEFAULT_MAX_AUTO_RESUMES, DEFAULT_RAPID_CRASH_WINDOW_SECONDS, DEFAULT_RAPID_CRASH_THRESHOLD);
    }

    public GoalResumeCircuitBreaker(Path stateFile, ObjectMapper mapper, int maxAutoResumes,
        long rapidCrashWindowSeconds, int rapidCrashThreshold) {
        this.stateFile = stateFile == null ? null : stateFile.toAbsolutePath().normalize();
        this.mapper = mapper == null ? JsonMapper.builder().build() : mapper;
        this.maxAutoResumes = Math.max(0, Math.min(maxAutoResumes, HARD_MAX_AUTO_RESUMES));
        this.rapidCrashWindowSeconds = Math.max(MIN_RAPID_CRASH_WINDOW_SECONDS,
            Math.min(rapidCrashWindowSeconds, HARD_MAX_RAPID_CRASH_WINDOW_SECONDS));
        this.rapidCrashWindowMillis = this.rapidCrashWindowSeconds * 1_000L;
        this.rapidCrashThreshold = Math.max(1, Math.min(rapidCrashThreshold, HARD_MAX_RAPID_CRASH_THRESHOLD));
    }

    /**
     * 评估指定会话在本次重启收敛后是否允许自动续跑，并在放行前持久化计数与时间戳。
     */
    public synchronized Decision evaluateAndRecord(String sessionId, Instant now) {
        String id = Copies.trimmed(sessionId);
        if (id.isEmpty()) {
            return new Decision(false, 0, maxAutoResumes, 0, false, "会话 ID 为空，拒绝自动续跑");
        }
        Instant timestamp = now == null ? Instant.now() : now;
        long nowMs = timestamp.toEpochMilli();
        Map<String, SessionResumeState> states;
        try {
            states = loadAll();
        } catch (IOException | RuntimeException e) {
            log.warn("读取自动续跑崩溃环状态失败，按 fail-closed 拒绝自动续跑 session={}: {}", id, e.getMessage());
            return new Decision(false, 0, maxAutoResumes, 0, true, "无法读取崩溃环状态文件，已拒绝自动续跑以防重启循环");
        }
        SessionResumeState prev = states.getOrDefault(id, SessionResumeState.empty());
        if (prev.tripped()) {
            return new Decision(false, prev.resumeAttempts(), maxAutoResumes, prev.rapidCrashCount(), true,
                "会话已触发崩溃环熔断，保持 INTERRUPTED 等待人工介入：" + prev.trippedReason());
        }
        int rapidCrashes = prev.rapidCrashCount();
        if (prev.lastResumeAtEpochMillis() > 0L) {
            long elapsedMs = nowMs - prev.lastResumeAtEpochMillis();
            if (elapsedMs < rapidCrashWindowMillis) {
                rapidCrashes++;
            }
        }
        if (rapidCrashes >= rapidCrashThreshold) {
            String reason = "自动续跑后不足 " + rapidCrashWindowSeconds + "s 再次中断，累计快速崩溃达 " + rapidCrashes + "/"
                + rapidCrashThreshold + " 次，永久回退至 INTERRUPTED";
            SessionResumeState trippedState = new SessionResumeState(prev.resumeAttempts(),
                prev.lastResumeAtEpochMillis(), rapidCrashes, true, reason, nowMs);
            states.put(id, trippedState);
            persistQuietly(states, id);
            return new Decision(false, prev.resumeAttempts(), maxAutoResumes, rapidCrashes, true, reason);
        }
        if (maxAutoResumes <= 0 || prev.resumeAttempts() >= maxAutoResumes) {
            String reason =
                "同一会话自动续跑次数已达上限（" + prev.resumeAttempts() + "/" + maxAutoResumes + "），永久回退至 INTERRUPTED 等待人工介入";
            SessionResumeState trippedState = new SessionResumeState(prev.resumeAttempts(),
                prev.lastResumeAtEpochMillis(), rapidCrashes, true, reason, nowMs);
            states.put(id, trippedState);
            persistQuietly(states, id);
            return new Decision(false, prev.resumeAttempts(), maxAutoResumes, rapidCrashes, true, reason);
        }
        int nextAttempt = prev.resumeAttempts() + 1;
        SessionResumeState nextState = new SessionResumeState(nextAttempt, nowMs, rapidCrashes, false, "", nowMs);
        states.put(id, nextState);
        try {
            persist(states);
        } catch (IOException | RuntimeException e) {
            log.warn("持久化自动续跑崩溃环状态失败，按 fail-closed 拒绝自动续跑 session={}: {}", id, e.getMessage());
            return new Decision(false, prev.resumeAttempts(), maxAutoResumes, rapidCrashes, true,
                "无法落盘崩溃环状态，拒绝自动续跑以防无限重启循环");
        }
        return new Decision(true, nextAttempt, maxAutoResumes, rapidCrashes, false,
            "允许重启后第 " + nextAttempt + "/" + maxAutoResumes + " 次安全自动续跑");
    }

    /** 查询某会话当前持久化的自动续跑与熔断状态。 */
    public synchronized SessionResumeState state(String sessionId) {
        String id = Copies.trimmed(sessionId);
        if (id.isEmpty()) {
            return SessionResumeState.empty();
        }
        try {
            return loadAll().getOrDefault(id, SessionResumeState.empty());
        } catch (IOException | RuntimeException e) {
            log.debug("读取会话 {} 崩溃环状态失败：{}", id, e.getMessage());
            return SessionResumeState.empty();
        }
    }

    /** 人工介入重新启动后可显式清零该会话的熔断记录。 */
    public synchronized void reset(String sessionId) {
        String id = Copies.trimmed(sessionId);
        if (id.isEmpty()) {
            return;
        }
        try {
            Map<String, SessionResumeState> states = loadAll();
            if (states.remove(id) != null) {
                persist(states);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("清理会话 {} 崩溃环状态失败：{}", id, e.getMessage());
        }
    }

    public int maxAutoResumes() {
        return maxAutoResumes;
    }

    public long rapidCrashWindowSeconds() {
        return rapidCrashWindowSeconds;
    }

    public int rapidCrashThreshold() {
        return rapidCrashThreshold;
    }

    private Map<String, SessionResumeState> loadAll() throws IOException {
        if (stateFile == null) {
            return new LinkedHashMap<>(inMemoryStates);
        }
        if (!Files.exists(stateFile)) {
            return new LinkedHashMap<>();
        }
        String raw = Files.readString(stateFile);
        if (raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        PersistedState parsed = mapper.readValue(raw, PersistedState.class);
        Map<String, SessionResumeState> copy = new LinkedHashMap<>();
        if (parsed != null && parsed.sessions() != null) {
            parsed.sessions().forEach((k, v) -> {
                if (k != null && !k.isBlank() && v != null) {
                    copy.put(k, v);
                }
            });
        }
        return copy;
    }

    private void persist(Map<String, SessionResumeState> states) throws IOException {
        if (stateFile == null) {
            inMemoryStates.clear();
            inMemoryStates.putAll(states);
            return;
        }
        String json = mapper.writeValueAsString(new PersistedState(SCHEMA_VERSION, states));
        FileTrees.writeAtomic(stateFile, Objects.requireNonNull(json));
    }

    private void persistQuietly(Map<String, SessionResumeState> states, String sessionId) {
        try {
            persist(states);
        } catch (IOException | RuntimeException e) {
            log.warn("落盘会话 {} 熔断状态失败：{}", sessionId, e.getMessage());
        }
    }
}
