package com.pilot.server.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;

/**
 * 基于 SQLite 的工具调用幂等账本：按「工具名 + 规范化参数哈希」标识同一次调用，
 * 重放前核对关联文件的现状指纹，若已被外部修改则放弃重放以免覆盖用户改动；同时归档原始工具观察记录
 */
public class JdbcToolCallJournal implements ToolCallJournal {

    private static final int MAX_OBSERVATION_CHARS = 200_000; // 单行直接存储的观察字符上限
    private static final int OBSERVATION_CHUNK_CHARS = 64_000; // 超大观察定长切片大小，供 read_tool_output 分页读回
    private static final String DELETED = "DELETED"; // 现状指纹中表示文件已不存在的占位标记

    private static final String INSERT_OBSERVATION = """
        INSERT INTO tool_observations(run_id, session_id, call_id, fingerprint, tool, result, created_at, chunked)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(run_id, call_id) DO NOTHING
        """;
    private static final String INSERT_CHUNK = """
        INSERT INTO tool_observation_chunks(run_id, call_id, session_id, seq, content)
        VALUES (?, ?, ?, ?, ?)
        """;

    private final SqliteStore store; // SQLite 持久化底层
    private final ObjectMapper mapper; // 路径清单与检查项 JSON 编解码器
    private final String sessionId; // 所属会话 ID
    private final Path workspace; // 规范化后的主工作区根路径（删除会话时可为 null）
    private final List<Path> extraRoots; // 规范化后的附加工作区根路径列表
    private final StorageHealthService storageHealth; // 存储健康降级上报器（可为 null）

    public JdbcToolCallJournal(SqliteStore store, ObjectMapper mapper, String sessionId, Path workspace,
        StorageHealthService storageHealth) {
        this(store, mapper, sessionId, workspace, storageHealth, List.of());
    }

    /** 多根工作区构造：附加根与主工作区同级，共同参与路径归属校验 */
    public JdbcToolCallJournal(SqliteStore store, ObjectMapper mapper, String sessionId, Path workspace,
        StorageHealthService storageHealth, List<Path> extraRoots) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.sessionId = sessionId;
        this.workspace = canonicalRoot(workspace);
        this.extraRoots = extraRoots == null ? List.of() : extraRoots.stream().filter(Objects::nonNull)
            .map(JdbcToolCallJournal::canonicalRoot).filter(Objects::nonNull).toList();
        this.storageHealth = storageHealth;
    }

    /** 找到同一轮的相同调用后，还得确认它改过的文件仍是当时的样子。 */
    @Override
    public Optional<Recorded> replay(String runId, ToolCall call) {
        String fingerprint = ToolCallJournal.fingerprint(call);
        Optional<JournalRow> row = queryOne(
            "SELECT * FROM tool_call_journal WHERE run_id = ? AND fingerprint = ? AND session_id = ?", statement -> {
                statement.setString(1, runId);
                statement.setString(2, fingerprint);
                statement.setString(3, sessionId);
            }, rows -> new JournalRow(rows.getString("result"), rows.getString("changed_paths"),
                rows.getString("checks"), rows.getString("post_hash")),
            "读取工具调用账本失败");
        if (row.isEmpty()) {
            return Optional.empty();
        }

        // 核对历史记录完整性及文件现状指纹，发现外部改动即放弃重放
        JournalRow saved = row.get();
        List<String> paths = readStringList(saved.getChangedPaths());
        if (paths.isEmpty() || saved.getPostHash() == null) {
            throw unavailable("工具调用账本缺少文件核对依据", null);
        }
        if (!Objects.equals(saved.getPostHash(), postHash(paths))) {
            return Optional.empty();
        }
        return Optional.of(new Recorded(saved.getResult(), paths, readStringList(saved.getChecks()), fingerprint,
            saved.getPostHash(), true));
    }

    /** 记下本轮改过文件的工具调用，续跑时可以核对文件后直接沿用结果。 */
    @Override
    public void record(String runId, ToolCall call, String result, List<String> changedPaths, List<String> checks,
        boolean replayable) {
        if (!replayable || changedPaths == null || changedPaths.isEmpty()) {
            return;
        }
        String fingerprint = ToolCallJournal.fingerprint(call);
        // 重跑同一调用时更新结果，条件里再核对会话，避免覆盖别的会话留下的记录。
        update("""
            INSERT INTO tool_call_journal
                (run_id, session_id, fingerprint, tool, result, changed_paths, checks, post_hash, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(run_id, fingerprint) DO UPDATE SET
                result = excluded.result, changed_paths = excluded.changed_paths,
                checks = excluded.checks, post_hash = excluded.post_hash
            WHERE tool_call_journal.session_id = excluded.session_id
            """, statement -> {
            statement.setString(1, runId);
            statement.setString(2, sessionId);
            statement.setString(3, fingerprint);
            statement.setString(4, call.name());
            statement.setString(5, result);
            statement.setString(6, writeStringList(changedPaths));
            statement.setString(7, writeStringList(checks));
            // 要记工具执行完以后的文件内容指纹，后面有人再改过文件就不能复用这次结果。
            statement.setString(8, postHash(changedPaths));
            statement.setString(9, SqliteStore.canonicalInstant(Instant.now()));
        }, "写入工具调用账本失败");
    }

    /** 按本次调用编号保存工具看到的原始结果，方便续跑时找回。 */
    @Override
    public void recordObservation(String runId, ToolCall call, String result) {
        if (runId == null || runId.isBlank() || call == null || result == null) {
            return;
        }
        // 输出太长时分片保存，不能只截取开头让下一轮以为结果完整。
        if (result.length() > MAX_OBSERVATION_CHARS) {
            recordChunkedObservation(runId, call, result);
            return;
        }
        update(INSERT_OBSERVATION, statement -> {
            statement.setString(1, runId);
            statement.setString(2, sessionId);
            statement.setString(3, call.callId());
            statement.setString(4, ToolCallJournal.fingerprint(call));
            statement.setString(5, call.name());
            statement.setString(6, result);
            statement.setString(7, SqliteStore.canonicalInstant(Instant.now()));
            statement.setInt(8, 0);
        }, "保存工具观察记录失败");
    }

    /** 超过单行上限的观察拆成定长分片落库，读取时按 seq 顺序拼回原文 */
    private void recordChunkedObservation(String runId, ToolCall call, String result) {
        try {
            store.inTransaction(connection -> {
                String fingerprint = ToolCallJournal.fingerprint(call);
                int inserted = store.exec(connection, INSERT_OBSERVATION, statement -> {
                    statement.setString(1, runId);
                    statement.setString(2, sessionId);
                    statement.setString(3, call.callId());
                    statement.setString(4, fingerprint);
                    statement.setString(5, call.name());
                    // 正文存于分片表；chunked=1 作为分片读取依据，避免与合法空串观察混淆
                    statement.setString(6, "");
                    statement.setString(7, SqliteStore.canonicalInstant(Instant.now()));
                    statement.setInt(8, 1);
                });
                if (inserted == 0) {
                    return 0;
                }
                int seq = 0;
                for (int offset = 0; offset < result.length(); offset += OBSERVATION_CHUNK_CHARS) {
                    String chunk =
                        result.substring(offset, Math.min(result.length(), offset + OBSERVATION_CHUNK_CHARS));
                    int chunkSeq = seq++;
                    store.exec(connection, INSERT_CHUNK, statement -> {
                        statement.setString(1, runId);
                        statement.setString(2, call.callId());
                        statement.setString(3, sessionId);
                        statement.setInt(4, chunkSeq);
                        statement.setString(5, chunk);
                    });
                }
                return seq;
            }, "保存工具观察记录失败");
        } catch (RuntimeException e) {
            throw unavailable("保存工具观察记录失败", e);
        }
    }

    /** 根据记录里的分片标记决定直接读结果还是按顺序拼回全文。 */
    @Override
    public Optional<String> observation(String runId, String callId) {
        Optional<ObservationRow> row = queryOne(
            "SELECT result, chunked FROM tool_observations WHERE run_id = ? AND call_id = ? AND session_id = ?",
            statement -> {
                statement.setString(1, runId);
                statement.setString(2, callId);
                statement.setString(3, sessionId);
            }, rows -> new ObservationRow(rows.getString("result"), rows.getInt("chunked") == 1), "读取工具观察记录失败");
        if (row.isEmpty() || !row.get().isChunked()) {
            return row.map(ObservationRow::getResult);
        }

        // 在 SQL 中显式按 seq 排序并于 Java 侧拼接，避免依赖 SQLite group_concat 排序行为
        List<String> chunks;
        try {
            chunks = store.query("""
                SELECT content FROM tool_observation_chunks
                WHERE run_id = ? AND call_id = ? AND session_id = ?
                ORDER BY seq
                """, statement -> {
                statement.setString(1, runId);
                statement.setString(2, callId);
                statement.setString(3, sessionId);
            }, rows -> rows.getString("content"), "读取工具观察记录分片失败");
        } catch (RuntimeException e) {
            throw unavailable("读取工具观察记录分片失败", e);
        }
        if (chunks.isEmpty()) {
            throw unavailable("工具观察记录分片缺失", null);
        }
        return Optional.of(String.join("", chunks));
    }

    /** 删除会话时把工具结果、长输出的分片和调用记录一起清掉。 */
    @Override
    public int deleteBySession(String sessionId) {
        try {
            return store.inTransaction(connection -> {
                // 先删分片再删对应的记录，任何一步失败都回滚整次删除。
                int chunks = store.exec(connection, "DELETE FROM tool_observation_chunks WHERE session_id = ?",
                    statement -> statement.setString(1, sessionId));
                int observations = store.exec(connection, "DELETE FROM tool_observations WHERE session_id = ?",
                    statement -> statement.setString(1, sessionId));
                return chunks + observations
                    + store.exec(connection, "DELETE FROM tool_call_journal WHERE session_id = ?",
                        statement -> statement.setString(1, sessionId));
            }, "删除工具调用账本失败: " + sessionId);
        } catch (RuntimeException e) {
            throw unavailable("删除工具调用账本失败: " + sessionId, e);
        }
    }

    /** 根目录按真实路径规范化，兼容 macOS /private/var 软链及 Windows 8.3 短路径 */
    private static Path canonicalRoot(Path root) {
        if (root == null) {
            return null;
        }
        Path absolute = root.toAbsolutePath().normalize();
        try {
            return Files.exists(absolute) ? absolute.toRealPath() : absolute;
        } catch (IOException e) {
            return absolute;
        }
    }

    /** 计算路径集合的现状指纹：按「path + 内容哈希」排序拼接，已删除文件记为 DELETED */
    private String postHash(List<String> paths) {
        List<String> lines = new ArrayList<>(paths.size());
        for (String path : paths) {
            lines.add(path + " " + currentHash(path));
        }
        lines.sort(String::compareTo);
        return Sha256.hex(String.join("\n", lines));
    }

    /** 核对工具执行后的文件状态，文件已删除和无法读取是两种结果。 */
    private String currentHash(String relative) {
        if (workspace == null) {
            throw unavailable("工具调用账本缺少工作区", null);
        }
        try {
            Path file = resolveWithinRoots(relative);
            // 只有明确不存在才记为删除，读不到内容不能假设文件已经没了。
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                return DELETED;
            }
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), () -> new IOException("文件无法可靠读取"));
            return Sha256.hex(file);
        } catch (IOException | RuntimeException e) {
            throw unavailable("无法核对工具调用涉及的文件", e);
        }
    }

    /** 相对路径按主工作区解析，绝对路径必须落在主工作区或附加根范围内 */
    private Path resolveWithinRoots(String relative) throws IOException {
        Path raw = Path.of(relative);
        Path resolved = (raw.isAbsolute() ? raw : workspace.resolve(raw)).normalize();
        Path canonical = canonicalize(resolved);
        Checks.isTrue(withinAnyRoot(canonical), () -> new IOException("文件路径越出工作区"));
        return canonical;
    }

    /** 沿最近已存在祖先做 toRealPath 再拼回缺失段，防止软链目录指向根外时误判为已删除文件 */
    private static Path canonicalize(Path resolved) throws IOException {
        Path cursor = resolved;
        List<Path> missing = new ArrayList<>();
        // 文件可能刚被工具删除，先往上找到还能查真实路径的目录。
        while (cursor != null && Files.notExists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            Path name = cursor.getFileName();
            if (name != null) {
                missing.add(0, name);
            }
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            throw new IOException("文件路径越出工作区");
        }
        // 在真实目录后补回缺失的路径，后面才能判断是不是仍在允许范围内。
        Path real = cursor.toRealPath();
        for (Path name : missing) {
            real = real.resolve(name);
        }
        return real;
    }

    /** 文件可以位于当前工作区，也可以在明确允许的其他根目录下。 */
    private boolean withinAnyRoot(Path candidate) {
        for (Path root : roots()) {
            if (candidate.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    private List<Path> roots() {
        List<Path> all = new ArrayList<>(extraRoots.size() + 1);
        if (workspace != null) {
            all.add(workspace);
        }
        all.addAll(extraRoots);
        return all;
    }

    private String writeStringList(List<String> values) {
        return mapper.writeValueAsString(values == null ? List.of() : values);
    }

    /** 旧记录留空时按没有条目处理，已经存了却读不出来就不能放心重放。 */
    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            String[] values = mapper.readValue(json, String[].class);
            return values == null ? List.of()
                : Arrays.stream(values).filter(value -> value != null && !value.isBlank()).toList();
        } catch (RuntimeException e) {
            throw unavailable("工具调用账本内容损坏", e);
        }
    }

    private int update(String sql, SqliteStore.Binder binder, String failure) {
        try {
            return store.update(sql, binder, failure);
        } catch (RuntimeException e) {
            throw unavailable(failure, e);
        }
    }

    private <T> Optional<T> queryOne(String sql, SqliteStore.Binder binder, SqliteStore.RowMapper<T> rowMapper,
        String failure) {
        try {
            return store.queryOne(sql, binder, rowMapper, failure);
        } catch (RuntimeException e) {
            throw unavailable(failure, e);
        }
    }

    /** 账本读写失败要让调用方知道，也要在存储状态里标明受影响的会话。 */
    private IllegalStateException unavailable(String message, Exception cause) {
        if (storageHealth != null) {
            storageHealth.markDegraded("tool-journal", message + "（" + sessionId + "）");
        }
        return new IllegalStateException(message, cause);
    }

    @Getter
    private static class JournalRow {

        private final String result; // 历史工具返回文本
        private final String changedPaths; // JSON 序列化的变更文件路径列表
        private final String checks; // JSON 序列化的校验证据列表
        private final String postHash; // 写入完成后的文件现状指纹

        JournalRow(String result, String changedPaths, String checks, String postHash) {
            this.result = result;
            this.changedPaths = changedPaths;
            this.checks = checks;
            this.postHash = postHash;
        }
    }

    @Getter
    private static class ObservationRow {

        private final String result; // 非分片模式下的完整观察文本
        private final boolean chunked; // 是否存于 tool_observation_chunks 分片表

        ObservationRow(String result, boolean chunked) {
            this.result = result;
            this.chunked = chunked;
        }
    }
}
