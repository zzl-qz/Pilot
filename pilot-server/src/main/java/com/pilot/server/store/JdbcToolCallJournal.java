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

/**
 * 基于 SQLite 的幂等账本，按工作区核对文件现状后才重放。
 *
 * <p>「同一个调用」由工具名 + 规范化参数的哈希定义，和模型给的 callId 无关：
 * 重启后模型重新发起同样的写文件调用时 callId 一定不同，但参数相同。
 * 重放前重新计算相关文件的现状指纹，只要有一个文件被用户改过就放弃重放、正常执行，
 * 保证幂等不会变成「覆盖别人的修改」。
 */
public final class JdbcToolCallJournal implements ToolCallJournal {
    private static final int MAX_OBSERVATION_CHARS = 200_000;
    /** 超大观察按此大小切片入库：既避免单条 SQLite 行过大，又保证 {@code read_tool_output} 能分页读回。 */
    private static final int OBSERVATION_CHUNK_CHARS = 64_000;
    private static final String INSERT_OBSERVATION = """
        INSERT INTO tool_observations(run_id, session_id, call_id, fingerprint, tool, result, created_at, chunked)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(run_id, call_id) DO NOTHING
        """;
    private static final String INSERT_CHUNK = """
        INSERT INTO tool_observation_chunks(run_id, call_id, session_id, seq, content)
        VALUES (?, ?, ?, ?, ?)
        """;
    /** 现状指纹里代替内容哈希的标记：文件已经不在了。 */
    private static final String DELETED = "DELETED";
    private final SqliteStore store;
    private final ObjectMapper mapper;
    private final String sessionId;
    private final Path workspace;
    private final List<Path> extraRoots;
    private final StorageHealthService storageHealth;

    public JdbcToolCallJournal(SqliteStore store, ObjectMapper mapper, String sessionId, Path workspace,
        StorageHealthService storageHealth) {
        this(store, mapper, sessionId, workspace, storageHealth, List.of());
    }

    /** 多根工作区：附加根与主工作区同级，参与路径归属校验。 */
    public JdbcToolCallJournal(SqliteStore store, ObjectMapper mapper, String sessionId, Path workspace,
        StorageHealthService storageHealth, List<Path> extraRoots) {
        this.store = store;
        this.mapper = mapper;
        this.sessionId = sessionId;
        this.workspace = canonicalRoot(workspace);
        this.extraRoots = extraRoots == null ? List.of() : extraRoots.stream().filter(Objects::nonNull)
            .map(JdbcToolCallJournal::canonicalRoot).filter(Objects::nonNull).toList();
        this.storageHealth = storageHealth;
    }

    /** 根目录按真实路径规范化：macOS {@code /var}↔{@code /private/var}、Windows 8.3 短路径下词法前缀会误拒。 */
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

    @Override
    public Optional<Recorded> replay(String runId, ToolCall call) {
        String fingerprint = ToolCallJournal.fingerprint(call);
        Optional<Row> row = queryOne(
            "SELECT * FROM tool_call_journal WHERE run_id = ? AND fingerprint = ? AND session_id = ?", statement -> {
                statement.setString(1, runId);
                statement.setString(2, fingerprint);
                statement.setString(3, sessionId);
            }, rows -> new Row(rows.getString("result"), rows.getString("changed_paths"), rows.getString("checks"),
                rows.getString("post_hash")),
            "读取工具调用账本失败");
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Row saved = row.get();
        List<String> paths = read(saved.changedPaths());
        if (paths.isEmpty() || saved.postHash() == null) {
            throw unavailable("工具调用账本缺少文件核对依据", null);
        }
        if (!Objects.equals(saved.postHash(), postHash(paths))) {
            return Optional.empty();
        }
        return Optional
            .of(new Recorded(saved.result(), paths, read(saved.checks()), fingerprint, saved.postHash(), true));
    }

    @Override
    public void record(String runId, ToolCall call, String result, List<String> changedPaths, List<String> checks,
        boolean replayable) {
        if (!replayable || changedPaths == null || changedPaths.isEmpty()) {
            return;
        }
        String fingerprint = ToolCallJournal.fingerprint(call);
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
            statement.setString(6, write(changedPaths));
            statement.setString(7, write(checks));
            statement.setString(8, postHash(changedPaths));
            statement.setString(9, SqliteStore.canonicalInstant(Instant.now()));
        }, "写入工具调用账本失败");
    }

    @Override
    public void recordObservation(String runId, ToolCall call, String result) {
        if (runId == null || runId.isBlank() || call == null || result == null) {
            return;
        }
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

    /** 超过单行上限的观察拆成定长分片，{@link #observation} 按 seq 拼回原文。 */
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
                    // 正文在分片表；chunked=1 才是「按分片读取」的依据，空串观察仍是合法内容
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

    @Override
    public Optional<String> observation(String runId, String callId) {
        Optional<ObservationRow> row = queryOne(
            "SELECT result, chunked FROM tool_observations WHERE run_id = ? AND call_id = ? AND session_id = ?",
            statement -> {
                statement.setString(1, runId);
                statement.setString(2, callId);
                statement.setString(3, sessionId);
            }, rows -> new ObservationRow(rows.getString("result"), rows.getInt("chunked") == 1), "读取工具观察记录失败");
        if (row.isEmpty() || !row.get().chunked()) {
            return row.map(ObservationRow::result);
        }
        List<String> chunks;
        try {
            // 顺序在 SQL 里显式指定、在 Java 侧拼接：SQLite 不保证 group_concat 保留子查询排序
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

    @Override
    public int deleteBySession(String sessionId) {
        try {
            return store.inTransaction(connection -> {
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

    /** 现状指纹：{@code path + 内容哈希}，文件消失记为 DELETED。 */
    private String postHash(List<String> paths) {
        List<String> lines = new ArrayList<>();
        for (String path : paths) {
            lines.add(path + " " + currentHash(path));
        }
        lines.sort(String::compareTo);
        return Sha256.hex(String.join("\n", lines));
    }

    private String currentHash(String relative) {
        if (workspace == null) {
            throw unavailable("工具调用账本缺少工作区", null);
        }
        try {
            Path file = resolveWithinRoots(relative);
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                return DELETED;
            }
            Checks.isTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), () -> new IOException("文件无法可靠读取"));
            return Sha256.hex(file);
        } catch (IOException | RuntimeException e) {
            throw unavailable("无法核对工具调用涉及的文件", e);
        }
    }

    /** 相对路径按主工作区解析；绝对路径必须落在主工作区或某个附加根内。 */
    private Path resolveWithinRoots(String relative) throws IOException {
        Path raw = Path.of(relative);
        Path resolved = (raw.isAbsolute() ? raw : workspace.resolve(raw)).normalize();
        Path canonical = canonicalize(resolved);
        Checks.isTrue(withinAnyRoot(canonical), () -> new IOException("文件路径越出工作区"));
        return canonical;
    }

    /**
     * 沿最近已存在祖先做 {@code toRealPath} 再拼回剩余段：软链目录指向根外时，
     * 即使目标文件尚不存在也会在此判定越界，而不是先判成「文件已删除」放过。
     */
    private static Path canonicalize(Path resolved) throws IOException {
        Path cursor = resolved;
        List<Path> missing = new ArrayList<>();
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
        Path real = cursor.toRealPath();
        for (Path name : missing) {
            real = real.resolve(name);
        }
        return real;
    }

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

    private String write(List<String> values) {
        return mapper.writeValueAsString(values == null ? List.of() : values);
    }

    private List<String> read(String json) {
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

    private <T> Optional<T> queryOne(String sql, SqliteStore.Binder binder, SqliteStore.RowMapper<T> mapper,
        String failure) {
        try {
            return store.queryOne(sql, binder, mapper, failure);
        } catch (RuntimeException e) {
            throw unavailable(failure, e);
        }
    }

    private IllegalStateException unavailable(String message, Exception cause) {
        storageHealth.markDegraded("tool-journal", message + "（" + sessionId + "）");
        return new IllegalStateException(message, cause);
    }

    private record Row(String result, String changedPaths, String checks, String postHash) {
    }

    private record ObservationRow(String result, boolean chunked) {
    }
}
