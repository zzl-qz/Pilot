package com.pilot.server.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 重启自动续跑的持久化崩溃环熔断器（Crash-Loop Circuit Breaker）。
 *
 * <p>通过单会话总次数硬上限（默认 {@value #DEFAULT_MAX_AUTO_RESUMES}，硬上限 {@value #HARD_MAX_AUTO_RESUMES}）、
 * 快速崩溃窗口阈值（默认 {@value #DEFAULT_RAPID_CRASH_WINDOW_SECONDS}s 内达 {@value #DEFAULT_RAPID_CRASH_THRESHOLD} 次）
 * 以及放行前原子写盘与失败封闭（fail-closed）策略，阻断无限重启循环。
 */
@Slf4j
public class GoalResumeCircuitBreaker {

    public static final int DEFAULT_MAX_AUTO_RESUMES = 3;
    public static final int HARD_MAX_AUTO_RESUMES = 5;
    public static final long DEFAULT_RAPID_CRASH_WINDOW_SECONDS = 60L;
    public static final long MIN_RAPID_CRASH_WINDOW_SECONDS = 5L;
    public static final long HARD_MAX_RAPID_CRASH_WINDOW_SECONDS = 3_600L;
    public static final int DEFAULT_RAPID_CRASH_THRESHOLD = 2;
    public static final int HARD_MAX_RAPID_CRASH_THRESHOLD = 5;

    private static final int SCHEMA_VERSION = 1; // 落盘状态文件格式版本号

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

    @Getter
    @Setter
    private static class PersistedState {
        private int version; // 状态文件版本号
        private Map<String, SessionResumeState> sessions = Map.of(); // 会话级熔断记录表

        PersistedState() {
        }

        PersistedState(int version, Map<String, SessionResumeState> sessions) {
            this.version = version;
            this.sessions = sessions == null ? Map.of() : Map.copyOf(sessions);
        }
    }

    private final Path stateFile; // 持久化状态文件路径（为空时退化为内存模式）
    private final ObjectMapper mapper; // JSON 序列化器
    private final int maxAutoResumes; // 钳制后的最大自动续跑次数
    private final long rapidCrashWindowSeconds; // 钳制后的快速崩溃判定窗口（秒）
    private final long rapidCrashWindowMillis; // 快速崩溃判定窗口（毫秒）
    private final int rapidCrashThreshold; // 钳制后的快速崩溃熔断阈值
    private final Map<String, SessionResumeState> inMemoryStates = new LinkedHashMap<>(); // 无落盘文件时的内存状态表

    public GoalResumeCircuitBreaker(PilotDataDir dataDir, ObjectMapper mapper) {
        this(dataDir == null ? null : dataDir.file("recovery", "goal-auto-resume.json"), mapper,
            DEFAULT_MAX_AUTO_RESUMES, DEFAULT_RAPID_CRASH_WINDOW_SECONDS, DEFAULT_RAPID_CRASH_THRESHOLD);
    }

    public GoalResumeCircuitBreaker(Path stateFile, ObjectMapper mapper, int maxAutoResumes,
        long rapidCrashWindowSeconds, int rapidCrashThreshold) {
        this.stateFile = stateFile == null ? null : stateFile.toAbsolutePath().normalize();
        this.mapper = mapper == null ? JsonMapper.builder().build() : mapper;
        this.maxAutoResumes = Math.clamp(maxAutoResumes, 0, HARD_MAX_AUTO_RESUMES);
        this.rapidCrashWindowSeconds = Math.clamp(rapidCrashWindowSeconds, MIN_RAPID_CRASH_WINDOW_SECONDS,
            HARD_MAX_RAPID_CRASH_WINDOW_SECONDS);
        this.rapidCrashWindowMillis = this.rapidCrashWindowSeconds * 1_000L;
        this.rapidCrashThreshold = Math.clamp(rapidCrashThreshold, 1, HARD_MAX_RAPID_CRASH_THRESHOLD);
    }

    /** 评估指定会话在本次重启收敛后是否允许自动续跑，并在放行前持久化计数与时间戳。 */
    public synchronized Decision evaluateAndRecord(String sessionId, Instant now) {
        String id = Copies.trimmed(sessionId);
        if (id.isEmpty()) {
            return new Decision(false, 0, maxAutoResumes, 0, false, "会话 ID 为空，拒绝自动续跑");
        }
        long nowMs = (now == null ? Instant.now() : now).toEpochMilli();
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

        // 统计窗口内快速崩溃次数并在达到阈值或总次数上限时永久熔断
        int rapidCrashes = prev.rapidCrashCount();
        if (prev.lastResumeAtEpochMillis() > 0L && nowMs - prev.lastResumeAtEpochMillis() < rapidCrashWindowMillis) {
            rapidCrashes++;
        }
        if (rapidCrashes >= rapidCrashThreshold) {
            String reason = "自动续跑后不足 " + rapidCrashWindowSeconds + "s 再次中断，累计快速崩溃达 " + rapidCrashes + "/"
                + rapidCrashThreshold + " 次，永久回退至 INTERRUPTED";
            return tripAndPersist(states, id, prev, rapidCrashes, nowMs, reason);
        }
        if (maxAutoResumes <= 0 || prev.resumeAttempts() >= maxAutoResumes) {
            String reason =
                "同一会话自动续跑次数已达上限（" + prev.resumeAttempts() + "/" + maxAutoResumes + "），永久回退至 INTERRUPTED 等待人工介入";
            return tripAndPersist(states, id, prev, rapidCrashes, nowMs, reason);
        }

        // 放行前先原子落盘新计数，确保落盘失败时按 fail-closed 拒绝
        int nextAttempt = prev.resumeAttempts() + 1;
        states.put(id, new SessionResumeState(nextAttempt, nowMs, rapidCrashes, false, "", nowMs));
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

    private Decision tripAndPersist(Map<String, SessionResumeState> states, String id, SessionResumeState prev,
        int rapidCrashes, long nowMs, String reason) {
        SessionResumeState trippedState = new SessionResumeState(prev.resumeAttempts(),
            prev.lastResumeAtEpochMillis(), rapidCrashes, true, reason, nowMs);
        states.put(id, trippedState);
        persistQuietly(states, id);
        return new Decision(false, prev.resumeAttempts(), maxAutoResumes, rapidCrashes, true, reason);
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
        if (parsed == null || parsed.getSessions() == null) return new LinkedHashMap<>();
        Map<String, SessionResumeState> copy = new LinkedHashMap<>();
        for (Map.Entry<String, SessionResumeState> entry : parsed.getSessions().entrySet()) {
            String key = entry.getKey();
            SessionResumeState value = entry.getValue();
            if (key == null || key.isBlank() || value == null) continue;
            copy.put(key, value);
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
        FileTrees.writeAtomic(stateFile, Checks.isNotNull(json, "熔断状态序列化结果不能为空"));
    }

    private void persistQuietly(Map<String, SessionResumeState> states, String sessionId) {
        try {
            persist(states);
        } catch (IOException | RuntimeException e) {
            log.warn("落盘会话 {} 熔断状态失败：{}", sessionId, e.getMessage());
        }
    }
}
