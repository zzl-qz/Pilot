package com.pilot.server.validation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.store.StorageHealthService;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话级校验证据账本。
 *
 * <p>解决的问题是「报告通过，但产物已经变了」：完成声明必须能对应一条仍覆盖当前产物的证据。
 * 证据按候选指纹保存，查询时用当前指纹比对，因此旧证据不会在代码变化后继续生效。
 *
 * <p>落盘为会话级 JSON（{@code .pilot/validation/<session>.json}），保留最近 {@value #MAX_ENTRIES} 条；
 * 写盘失败只降级为「本次会话诊断不可复核」，不阻断任务。
 */
@Component
@Slf4j
public class ValidationLedger {
    static final int MAX_ENTRIES = 50;
    private static final int MAX_STATES = 2048;

    /**
     * @param current 最近一条证据是否覆盖当前产物
     * @param reason  不可用的原因；可用时为空串
     * @param code    原因的分类代号，供界面直接判断，不必匹配中文文案
     */
    public record Report(boolean current, String reason, String code, String currentCandidateHash,
        ValidationEvidence latest, List<ValidationEvidence> recent) {
        public Report {
            reason = Copies.text(reason);
            code = code == null || code.isBlank() ? ValidationReason.OK : code;
            recent = Copies.list(recent);
        }
    }

    private record Stored(String sessionId, List<ValidationEvidence> entries) {
        private Stored {
            entries = Copies.list(entries);
        }
    }

    private record State(List<ValidationEvidence> entries, String issue) {
    }

    private final PilotDataDir dataDir;
    private final ObjectMapper mapper;
    private final SqliteStore sqlite;
    private final StorageHealthService storageHealth;
    private final ConcurrentMap<String, State> states = new ConcurrentHashMap<>();

    @Autowired
    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, ObjectProvider<SqliteStore> store,
        StorageHealthService storageHealth) {
        this(dataDir, mapper, store.getIfAvailable(), storageHealth);
    }

    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper) {
        this(dataDir, mapper, (SqliteStore)null, new StorageHealthService());
    }

    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, ObjectProvider<SqliteStore> store) {
        this(dataDir, mapper, store.getIfAvailable(), new StorageHealthService());
    }

    private ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, SqliteStore sqlite,
        StorageHealthService storageHealth) {
        this.dataDir = dataDir;
        this.mapper = mapper;
        this.sqlite = sqlite;
        this.storageHealth = storageHealth;
    }

    @PostConstruct
    void reportPendingWrites() {
        try {
            Path directory = dataDir.file("validation");
            if (Files.isDirectory(directory)) {
                try (var files = Files.list(directory)) {
                    files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".pending"))
                        .map(name -> name.substring(0, name.length() - ".pending".length())).forEach(this::state);
                }
            }
            if (sqlite != null) {
                sqlite.pendingValidationSessions().forEach(this::state);
            }
        } catch (IOException | RuntimeException e) {
            storageHealth.markDegraded("validation", "读取待保存的校验证据失败：" + e.getMessage());
        }
    }

    public synchronized void record(ValidationEvidence evidence) {
        if (evidence == null || evidence.sessionId() == null) {
            return;
        }
        String sessionId = evidence.sessionId();
        List<ValidationEvidence> previous = recent(sessionId);
        putState(sessionId, new State(previous, "证据正在写入"));
        try {
            beginUpdate(sessionId);
            List<ValidationEvidence> entries = new ArrayList<>(previous);
            entries.add(evidence);
            if (entries.size() > MAX_ENTRIES) {
                entries.removeFirst();
            }
            persist(sessionId, entries);
            finishUpdate(sessionId);
            putState(sessionId, new State(List.copyOf(entries), null));
            recoverHealth();
        } catch (IOException | RuntimeException e) {
            log.warn("写入校验证据失败: {}", file(sessionId), e);
            putState(sessionId, failed(sessionId, previous, "校验证据未能可靠落盘：" + e.getMessage()));
        }
    }

    public List<ValidationEvidence> recent(String sessionId) {
        return state(sessionId).entries();
    }

    private State state(String sessionId) {
        if (sessionId == null) {
            return new State(List.of(), null);
        }
        State existing = states.get(sessionId);
        if (existing != null) {
            return existing;
        }
        State loaded = load(sessionId);
        putState(sessionId, loaded);
        return loaded;
    }

    private void putState(String sessionId, State state) {
        if (!states.containsKey(sessionId) && states.size() >= MAX_STATES) {
            states.keySet().stream().filter(existing -> !existing.equals(sessionId)).findAny()
                .ifPresent(states::remove);
        }
        states.put(sessionId, state);
    }

    /** 当前产物是否有可用的通过证据。 */
    public Report report(String sessionId, String currentCandidateHash) {
        return report(sessionId, currentCandidateHash, currentCandidateHash != null && !currentCandidateHash.isBlank());
    }

    /**
     * 当前产物是否有可用的通过证据。
     *
     * @param hasVerifiableChanges 当账本尚无记录时，区分「确实改动了可验证代码但未验证」与「本轮没有需要校验的代码改动」。
     */
    public Report report(String sessionId, String currentCandidateHash, boolean hasVerifiableChanges) {
        State state = state(sessionId);
        List<ValidationEvidence> entries = state.entries();
        if (state.issue() != null) {
            return new Report(false, state.issue(), ValidationReason.STORAGE_DEGRADED, currentCandidateHash,
                entries.isEmpty() ? null : entries.getLast(), entries);
        }
        if (entries.isEmpty()) {
            if (!hasVerifiableChanges) {
                return new Report(false, "本轮没有需要校验的代码改动", ValidationReason.NO_CHANGES, "", null, List.of());
            }
            return new Report(false, "还没有任何校验证据", ValidationReason.NO_EVIDENCE, Copies.text(currentCandidateHash), null,
                List.of());
        }
        return evaluateEntry(entries.getLast(), currentCandidateHash, entries);
    }

    /** 核对指定的历史证据（如按单份交付成果匹配到的证据）是否仍覆盖当前产物。 */
    public Report report(String sessionId, ValidationEvidence target, String currentCandidateHash) {
        State state = state(sessionId);
        List<ValidationEvidence> entries = state.entries();
        if (state.issue() != null) {
            return new Report(false, state.issue(), ValidationReason.STORAGE_DEGRADED, currentCandidateHash,
                target != null ? target : (entries.isEmpty() ? null : entries.getLast()), entries);
        }
        if (entries.isEmpty() || target == null) {
            return report(sessionId, currentCandidateHash, true);
        }
        return evaluateEntry(target, currentCandidateHash, entries);
    }

    private static Report evaluateEntry(ValidationEvidence target, String currentCandidateHash,
        List<ValidationEvidence> entries) {
        if (currentCandidateHash == null || currentCandidateHash.isBlank()) {
            return new Report(false, "本轮没有需要校验的代码改动", ValidationReason.NO_CHANGES, "", target, entries);
        }
        if (!currentCandidateHash.equals(target.candidateHash())) {
            return new Report(false, "最近一次校验针对的是旧产物，代码已变化", ValidationReason.STALE_CANDIDATE, currentCandidateHash,
                target, entries);
        }
        if (ValidationEvidence.SKIPPED.equals(target.status())) {
            return new Report(false, "这一轮没有跑完校验", ValidationReason.SKIPPED, currentCandidateHash, target, entries);
        }
        if (!target.passed()) {
            // 状态码留给 reason code，用户文案不要夹英文 raw status。
            return new Report(false, "最近一次校验没有通过", ValidationReason.FAILED, currentCandidateHash, target, entries);
        }
        return new Report(true, "", ValidationReason.OK, currentCandidateHash, target, entries);
    }

    public synchronized int deleteBySession(String sessionId) {
        Path file = file(sessionId);
        List<ValidationEvidence> previous = recent(sessionId);
        putState(sessionId, new State(previous, "证据正在删除"));
        try {
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                beginUpdate(sessionId);
            }
            int removed = Files.deleteIfExists(file) ? 1 : 0;
            finishUpdate(sessionId);
            states.remove(sessionId);
            recoverHealth();
            return removed;
        } catch (IOException | RuntimeException e) {
            log.warn("删除校验证据失败: {}", file, e);
            putState(sessionId, failed(sessionId, previous, "删除校验证据失败：" + e.getMessage()));
            return 0;
        }
    }

    public synchronized int purgeOlderThan(Instant cutoff, Set<String> activeSessions) {
        Path directory = dataDir.file("validation");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int removed = 0;
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".json")) {
                    String id = name.substring(0, name.length() - ".json".length());
                    if (!activeSessions.contains(id) && Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                        removed += deleteBySession(id);
                    }
                }
            }
        } catch (IOException e) {
            storageHealth.markDegraded("validation", "清理过期证据失败：" + e.getMessage());
            log.warn("清理过期证据失败", e);
        }
        return removed;
    }

    private State load(String sessionId) {
        Path file = file(sessionId);
        try {
            List<ValidationEvidence> entries = List.of();
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                Stored stored = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
                Checks.isTrue(stored != null && sessionId.equals(stored.sessionId()),
                    () -> new IOException("会话与证据文件不匹配"));
                entries = stored.entries();
            }
            if (Files.exists(marker(sessionId), LinkOption.NOFOLLOW_LINKS)
                || sqlite != null && sqlite.validationPending(sessionId)) {
                return failed(sessionId, entries, "上一次校验证据未能可靠落盘");
            }
            return new State(entries, null);
        } catch (IOException | RuntimeException e) {
            log.warn("读取校验证据失败: {}", file, e);
            return failed(sessionId, List.of(), "证据文件损坏或不可读");
        }
    }

    private State failed(String sessionId, List<ValidationEvidence> entries, String reason) {
        storageHealth.markDegraded("validation", sessionId + " " + reason);
        return new State(entries, reason);
    }

    private void recoverHealth() {
        if (states.values().stream().noneMatch(state -> state.issue() != null)) {
            storageHealth.recovered("validation");
        }
    }

    /** 先留下写入意图，即使旧记录仍在，重启后也能识别未完成的写入。 */
    private void beginUpdate(String sessionId) throws IOException {
        Path marker = marker(sessionId);
        try {
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, "pending", StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException e) {
            if (sqlite != null) {
                sqlite.setValidationPending(sessionId, true);
            }
            throw e;
        }
    }

    private void finishUpdate(String sessionId) throws IOException {
        if (sqlite != null && sqlite.validationPending(sessionId)) {
            sqlite.setValidationPending(sessionId, false);
        }
        Files.deleteIfExists(marker(sessionId));
    }

    private Path marker(String sessionId) {
        return dataDir.file("validation", sanitize(sessionId) + ".pending");
    }

    private void persist(String sessionId, List<ValidationEvidence> entries) throws IOException {
        FileTrees.writeAtomicSync(file(sessionId),
            mapper.writeValueAsString(new Stored(sessionId, entries)).getBytes(StandardCharsets.UTF_8));
    }

    private Path file(String sessionId) {
        return dataDir.file("validation", sanitize(sessionId) + ".json");
    }

    private static String sanitize(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
