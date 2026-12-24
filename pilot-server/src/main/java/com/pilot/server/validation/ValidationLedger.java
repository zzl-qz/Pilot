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

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 会话级校验证据账本：按候选产物指纹持久化最近 {@value #MAX_ENTRIES} 条校验证据（{@code .pilot/validation/<session>.json}），
 * 查询时核对当前指纹防止旧证据失效后仍被误判为通过；写盘失败时降级标记存储健康而不阻断任务
 */
@Component
@Slf4j
public class ValidationLedger {

    static final int MAX_ENTRIES = 50; // 单会话保留的最近证据上限
    private static final int MAX_STATES = 2048; // 内存状态缓存容量上限

    /**
     * 校验证据核对报告（受 schema-types.json 协议契约保护）
     */
    public record Report(boolean current, String reason, String code, String currentCandidateHash,
        ValidationEvidence latest, List<ValidationEvidence> recent) {
        public Report {
            reason = Copies.text(reason);
            code = code == null || code.isBlank() ? ValidationReason.OK : code;
            recent = Copies.list(recent);
        }
    }

    private final PilotDataDir dataDir; // 数据目录解析器
    private final ObjectMapper mapper; // JSON 序列化器
    private final SqliteStore sqlite; // SQLite 兜底挂起标记存储（可选）
    private final StorageHealthService storageHealth; // 存储健康降级登记服务
    private final ConcurrentMap<String, State> states = new ConcurrentHashMap<>(); // 会话级证据与降级状态缓存

    @Autowired
    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, ObjectProvider<SqliteStore> store,
        StorageHealthService storageHealth) {
        this(dataDir, mapper, store == null ? null : store.getIfAvailable(), storageHealth);
    }

    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper) {
        this(dataDir, mapper, (SqliteStore)null, new StorageHealthService());
    }

    public ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, ObjectProvider<SqliteStore> store) {
        this(dataDir, mapper, store == null ? null : store.getIfAvailable(), new StorageHealthService());
    }

    private ValidationLedger(PilotDataDir dataDir, ObjectMapper mapper, SqliteStore sqlite,
        StorageHealthService storageHealth) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.sqlite = sqlite;
        this.storageHealth = storageHealth == null ? new StorageHealthService() : storageHealth;
    }

    /** 启动时检查上次没写完的会话，文件和数据库里的标记都要查。 */
    @PostConstruct
    void reportPendingWrites() {
        try {
            scanPendingDirectory(dataDir.file("validation"));
            if (sqlite != null) sqlite.pendingValidationSessions().forEach(this::state);
        } catch (IOException | RuntimeException e) {
            storageHealth.markDegraded("validation", "读取待保存的校验证据失败：" + e.getMessage());
        }
    }

    private void scanPendingDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.list(directory)) {
            files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".pending"))
                .map(name -> name.substring(0, name.length() - ".pending".length())).forEach(this::state);
        }
    }

    /** 追加一条校验证据并原子落盘，超过上限时淘汰最旧记录 */
    public synchronized void record(ValidationEvidence evidence) {
        if (evidence == null || evidence.sessionId() == null) {
            return;
        }
        String sessionId = evidence.sessionId();
        List<ValidationEvidence> previous = recent(sessionId);
        // 写入期间暂停使用旧结果，防止其他请求误以为本次校验已经通过。
        putState(sessionId, new State(previous, "证据正在写入"));
        try {
            // 改文件前先留下标记，进程中途退出后仍能发现这次写入没完成。
            beginUpdate(sessionId);
            List<ValidationEvidence> entries = new ArrayList<>(previous);
            entries.add(evidence);
            if (entries.size() > MAX_ENTRIES) {
                entries.removeFirst();
            }
            persist(sessionId, entries);
            finishUpdate(sessionId);
            // 文件已保存且标记已清除，这时才允许用新结果判断校验是否通过。
            putState(sessionId, new State(List.copyOf(entries), null));
            recoverHealth();
        } catch (IOException | RuntimeException e) {
            log.warn("写入校验证据失败: {}", file(sessionId), e);
            putState(sessionId, failed(sessionId, previous, "校验证据未能可靠落盘：" + e.getMessage()));
        }
    }

    /** 返回会话已记录的最近校验证据列表 */
    public List<ValidationEvidence> recent(String sessionId) {
        return state(sessionId).getEntries();
    }

    /** 同一会话反复查询时复用已读出的记录和读写错误。 */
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

    /** 只限制留在内存里的会话数，被移出的会话下次查询时会重新读文件。 */
    private void putState(String sessionId, State state) {
        if (!states.containsKey(sessionId) && states.size() >= MAX_STATES) {
            states.keySet().stream().filter(existing -> !existing.equals(sessionId)).findAny()
                .ifPresent(states::remove);
        }
        states.put(sessionId, state);
    }

    /** 核对当前产物是否存在可用的通过证据 */
    public Report report(String sessionId, String currentCandidateHash) {
        return report(sessionId, currentCandidateHash, currentCandidateHash != null && !currentCandidateHash.isBlank());
    }

    /** 核对当前产物是否存在可用的通过证据；账本为空时按 hasVerifiableChanges 区分无改动与缺证据 */
    public Report report(String sessionId, String currentCandidateHash, boolean hasVerifiableChanges) {
        State state = state(sessionId);
        List<ValidationEvidence> entries = state.getEntries();
        if (state.getIssue() != null) {
            return new Report(false, state.getIssue(), ValidationReason.STORAGE_DEGRADED, currentCandidateHash,
                entries.isEmpty() ? null : entries.getLast(), entries);
        }
        if (!entries.isEmpty()) return evaluateEntry(entries.getLast(), currentCandidateHash, entries);
        if (!hasVerifiableChanges) {
            return new Report(false, "本轮没有需要校验的代码改动", ValidationReason.NO_CHANGES, "", null, List.of());
        }
        return new Report(false, "还没有任何校验证据", ValidationReason.NO_EVIDENCE, Copies.text(currentCandidateHash), null,
            List.of());
    }

    /** 核对指定的历史证据（如按单份交付成果匹配到的证据）是否仍覆盖当前产物 */
    public Report report(String sessionId, ValidationEvidence target, String currentCandidateHash) {
        State state = state(sessionId);
        List<ValidationEvidence> entries = state.getEntries();
        if (state.getIssue() != null) {
            return new Report(false, state.getIssue(), ValidationReason.STORAGE_DEGRADED, currentCandidateHash,
                target != null ? target : (entries.isEmpty() ? null : entries.getLast()), entries);
        }
        if (entries.isEmpty() || target == null) {
            return report(sessionId, currentCandidateHash, true);
        }
        return evaluateEntry(target, currentCandidateHash, entries);
    }

    /** 先确认校验针对当前代码，再判断是否通过，避免沿用旧版本的结果。 */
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
            // 状态码留给 reason code，用户文案避免夹带英文原始状态
            return new Report(false, "最近一次校验没有通过", ValidationReason.FAILED, currentCandidateHash, target, entries);
        }
        return new Report(true, "", ValidationReason.OK, currentCandidateHash, target, entries);
    }

    /** 删除指定会话的校验证据文件与内存缓存 */
    public synchronized int deleteBySession(String sessionId) {
        Path file = file(sessionId);
        List<ValidationEvidence> previous = recent(sessionId);
        // 删除期间先停用这批证据，文件没删掉时还要保留原来的记录供排查。
        putState(sessionId, new State(previous, "证据正在删除"));
        try {
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                beginUpdate(sessionId);
            }
            int removed = Files.deleteIfExists(file) ? 1 : 0;
            // 文件已不存在时也要清理上一次操作留下的标记。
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

    /** 清理早于截止时间且不属于活跃会话的过期证据文件 */
    public synchronized int purgeOlderThan(Instant cutoff, Set<String> activeSessions) {
        Path directory = dataDir.file("validation");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return 0;
        try (var files = Files.list(directory)) {
            List<Path> candidates =
                files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList();
            return purgeExpiredFiles(candidates, cutoff, activeSessions);
        } catch (IOException e) {
            storageHealth.markDegraded("validation", "清理过期证据失败：" + e.getMessage());
            log.warn("清理过期证据失败", e);
            return 0;
        }
    }

    /** 只清理超过保留期且已不在使用的会话，仍在用的会话保留校验记录。 */
    private int purgeExpiredFiles(List<Path> candidates, Instant cutoff, Set<String> activeSessions)
        throws IOException {
        int removed = 0;
        for (Path file : candidates) {
            String name = file.getFileName().toString();
            if (!name.endsWith(".json")) continue;
            String id = name.substring(0, name.length() - ".json".length());
            if (activeSessions.contains(id) || !Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) continue;
            removed += deleteBySession(id);
        }
        return removed;
    }

    /** 从磁盘恢复会话的校验记录，同时判断这些结果还能不能用。 */
    private State load(String sessionId) {
        Path file = file(sessionId);
        try {
            List<ValidationEvidence> entries = List.of();
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                Stored stored = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Stored.class);
                // 文件名和内容里的会话编号必须对得上，避免误用其他会话的结果。
                Checks.isTrue(stored != null && sessionId.equals(stored.getSessionId()),
                    () -> new IOException("会话与证据文件不匹配"));
                entries = stored.getEntries();
            }
            // 任何一处还留着写入标记，都只能查看历史，不能据此认定校验通过。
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

    /** 其他会话还报错时，一次成功写入不能消掉整个模块的告警。 */
    private void recoverHealth() {
        if (states.values().stream().noneMatch(state -> state.getIssue() != null)) {
            storageHealth.recovered("validation");
        }
    }

    // 先写入挂起意图标记，确保异常中断重启后仍能识别未完成的落盘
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

    /** 最后才清除文件标记，数据库更新失败时重启后仍能识别这次未完成的操作。 */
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

    @Getter
    @Setter
    private static class Stored {
        private String sessionId; // 所属会话 ID
        private List<ValidationEvidence> entries = List.of(); // 落盘证据列表

        Stored() {
        }

        Stored(String sessionId, List<ValidationEvidence> entries) {
            this.sessionId = sessionId;
            this.entries = Copies.list(entries);
        }

        public void setEntries(List<ValidationEvidence> entries) {
            this.entries = Copies.list(entries);
        }
    }

    @Getter
    private static class State {
        private final List<ValidationEvidence> entries; // 缓存的证据列表
        private final String issue; // 当前降级或写入中原因，正常时为 null

        State(List<ValidationEvidence> entries, String issue) {
            this.entries = entries;
            this.issue = issue;
        }
    }
}
