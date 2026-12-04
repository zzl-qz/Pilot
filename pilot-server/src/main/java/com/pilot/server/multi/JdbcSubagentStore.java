package com.pilot.server.multi;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.SqliteStore;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 单会话子代理的持久化元数据存储（表 {@code subagents}）。
 *
 * <p>每个子代理都绑定一条真实的 {@code child_session_id}（对话消息保存在既有 {@code conversations} 表中），
 * 本表仅记录子代理元数据、角色、隔离 Worktree 路径/分支与运行态，重启后可完整恢复列表并继续跨轮对话。
 * 无 SQLite 存储时自动退回进程内存映射，方便单测。
 */
@Component
public final class JdbcSubagentStore {

    public record SubagentRecord(String agentId, String parentSessionId, String childSessionId, String parentRunId,
        String name, String role, String mode, String isolation, String workspace, String worktreePath,
        String worktreeBranch, String task, String status, String stopReason, String summary, List<String> changedFiles,
        List<String> checks, boolean background, String createdAt, String updatedAt, String finishedAt,
        List<String> ownedPaths) {
        public SubagentRecord {
            agentId = text(agentId);
            parentSessionId = text(parentSessionId);
            childSessionId = text(childSessionId);
            parentRunId = text(parentRunId);
            name = text(name);
            role = text(role);
            mode = text(mode);
            isolation = text(isolation);
            workspace = text(workspace);
            worktreePath = text(worktreePath);
            worktreeBranch = text(worktreeBranch);
            task = task == null ? "" : task;
            status = text(status);
            stopReason = text(stopReason);
            summary = summary == null ? "" : summary;
            changedFiles = changedFiles == null ? List.of() : List.copyOf(changedFiles);
            checks = checks == null ? List.of() : List.copyOf(checks);
            createdAt = text(createdAt);
            updatedAt = text(updatedAt);
            finishedAt = finishedAt == null || finishedAt.isBlank() ? null : finishedAt.strip();
            ownedPaths = ownedPaths == null ? List.of() : List.copyOf(ownedPaths);
        }

        public SubagentRecord(String agentId, String parentSessionId, String childSessionId, String parentRunId,
            String name, String role, String mode, String isolation, String workspace, String worktreePath,
            String worktreeBranch, String task, String status, String stopReason, String summary,
            List<String> changedFiles, List<String> checks, boolean background, String createdAt, String updatedAt,
            String finishedAt) {
            this(agentId, parentSessionId, childSessionId, parentRunId, name, role, mode, isolation, workspace,
                worktreePath, worktreeBranch, task, status, stopReason, summary, changedFiles, checks, background,
                createdAt, updatedAt, finishedAt, List.of());
        }

        public SubagentRecord withRunning(String nextRunId, String nextTask, String nextWorkspace,
            String nextWorktreePath, String nextWorktreeBranch, boolean nextBackground) {
            String now = Instant.now().toString();
            return new SubagentRecord(agentId, parentSessionId, childSessionId, nextRunId, name, role, mode, isolation,
                nextWorkspace, nextWorktreePath, nextWorktreeBranch, nextTask, "running", "", summary, changedFiles,
                checks, nextBackground, createdAt, now, null, ownedPaths);
        }

        public SubagentRecord withFinished(String nextStatus, String nextStopReason, String nextSummary,
            List<String> nextChangedFiles, List<String> nextChecks, String nextWorkspace, String nextWorktreePath,
            String nextWorktreeBranch) {
            String now = Instant.now().toString();
            return new SubagentRecord(agentId, parentSessionId, childSessionId, parentRunId, name, role, mode,
                isolation, nextWorkspace, nextWorktreePath, nextWorktreeBranch, task, nextStatus, nextStopReason,
                nextSummary, nextChangedFiles, nextChecks, background, createdAt, now, now, ownedPaths);
        }

        public SubagentRecord withWorktreeCleared(String nextWorkspace, String note) {
            String now = Instant.now().toString();
            String nextSummary =
                note == null || note.isBlank() ? summary : (summary.isBlank() ? note : summary + "\n\n" + note);
            return new SubagentRecord(agentId, parentSessionId, childSessionId, parentRunId, name, role, mode,
                isolation, nextWorkspace, "", "", task, status, stopReason, nextSummary, changedFiles, checks,
                background, createdAt, now, finishedAt, ownedPaths);
        }
    }

    private static final String[] SCHEMA = {"""
        CREATE TABLE IF NOT EXISTS subagents (
            agent_id TEXT PRIMARY KEY,
            parent_session_id TEXT NOT NULL,
            child_session_id TEXT NOT NULL,
            parent_run_id TEXT NOT NULL DEFAULT '',
            name TEXT NOT NULL DEFAULT '',
            role TEXT NOT NULL DEFAULT '',
            mode TEXT NOT NULL DEFAULT 'read',
            isolation TEXT NOT NULL DEFAULT 'none',
            workspace TEXT NOT NULL DEFAULT '',
            worktree_path TEXT NOT NULL DEFAULT '',
            worktree_branch TEXT NOT NULL DEFAULT '',
            task TEXT NOT NULL DEFAULT '',
            status TEXT NOT NULL DEFAULT 'running',
            stop_reason TEXT NOT NULL DEFAULT '',
            summary TEXT NOT NULL DEFAULT '',
            changed_files TEXT NOT NULL DEFAULT '[]',
            checks TEXT NOT NULL DEFAULT '[]',
            background INTEGER NOT NULL DEFAULT 0,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL,
            finished_at TEXT,
            owned_paths TEXT NOT NULL DEFAULT '[]'
        )""", "CREATE INDEX IF NOT EXISTS idx_subagents_parent ON subagents(parent_session_id, created_at)"};

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

    private final SqliteStore store;
    private final ObjectMapper mapper;
    private final ConcurrentMap<String, SubagentRecord> memory = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public JdbcSubagentStore(ObjectProvider<SqliteStore> store, ObjectMapper mapper) {
        this(store == null ? null : store.getIfAvailable(), mapper);
    }

    public JdbcSubagentStore(SqliteStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper == null ? Jsons.mapper() : mapper;
        if (this.store != null) {
            this.store.inTransaction(connection -> {
                try (Statement statement = connection.createStatement()) {
                    for (String ddl : SCHEMA) {
                        statement.execute(ddl);
                    }
                    boolean hasOwnedPaths = false;
                    try (ResultSet cols = statement.executeQuery("PRAGMA table_info(subagents)")) {
                        while (cols.next()) {
                            if ("owned_paths".equalsIgnoreCase(cols.getString("name"))) {
                                hasOwnedPaths = true;
                                break;
                            }
                        }
                    }
                    if (!hasOwnedPaths) {
                        statement.execute("ALTER TABLE subagents ADD COLUMN owned_paths TEXT NOT NULL DEFAULT '[]'");
                    }
                }
            }, "初始化子代理表失败");
        }
    }

    public void save(SubagentRecord record) {
        if (record == null || record.agentId().isEmpty()) {
            return;
        }
        if (store == null) {
            memory.put(record.agentId(), record);
            return;
        }
        store.update("""
            INSERT INTO subagents (agent_id, parent_session_id, child_session_id, parent_run_id, name, role, mode,
                isolation, workspace, worktree_path, worktree_branch, task, status, stop_reason, summary,
                changed_files, checks, background, created_at, updated_at, finished_at, owned_paths)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(agent_id) DO UPDATE SET
                parent_run_id = excluded.parent_run_id,
                name = excluded.name,
                role = excluded.role,
                mode = excluded.mode,
                isolation = excluded.isolation,
                workspace = excluded.workspace,
                worktree_path = excluded.worktree_path,
                worktree_branch = excluded.worktree_branch,
                task = excluded.task,
                status = excluded.status,
                stop_reason = excluded.stop_reason,
                summary = excluded.summary,
                changed_files = excluded.changed_files,
                checks = excluded.checks,
                background = excluded.background,
                updated_at = excluded.updated_at,
                finished_at = excluded.finished_at,
                owned_paths = excluded.owned_paths
            """, st -> {
            st.setString(1, record.agentId());
            st.setString(2, record.parentSessionId());
            st.setString(3, record.childSessionId());
            st.setString(4, record.parentRunId());
            st.setString(5, record.name());
            st.setString(6, record.role());
            st.setString(7, record.mode());
            st.setString(8, record.isolation());
            st.setString(9, record.workspace());
            st.setString(10, record.worktreePath());
            st.setString(11, record.worktreeBranch());
            st.setString(12, record.task());
            st.setString(13, record.status());
            st.setString(14, record.stopReason());
            st.setString(15, record.summary());
            st.setString(16, encodeList(record.changedFiles()));
            st.setString(17, encodeList(record.checks()));
            st.setInt(18, record.background() ? 1 : 0);
            st.setString(19, record.createdAt());
            st.setString(20, record.updatedAt());
            st.setString(21, record.finishedAt());
            st.setString(22, encodeList(record.ownedPaths()));
        }, "保存子代理状态失败");
    }

    public Optional<SubagentRecord> find(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Optional.empty();
        }
        String key = agentId.strip();
        if (store == null) {
            return Optional.ofNullable(memory.get(key));
        }
        List<SubagentRecord> rows = store.query("""
            SELECT agent_id, parent_session_id, child_session_id, parent_run_id, name, role, mode, isolation,
                   workspace, worktree_path, worktree_branch, task, status, stop_reason, summary,
                   changed_files, checks, background, created_at, updated_at, finished_at, owned_paths
            FROM subagents WHERE agent_id = ?
            """, st -> st.setString(1, key), this::mapRow, "查询子代理失败");
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public List<SubagentRecord> listByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return List.of();
        }
        String key = parentSessionId.strip();
        if (store == null) {
            return memory.values().stream().filter(r -> key.equals(r.parentSessionId()))
                .sorted(Comparator.comparing(SubagentRecord::createdAt)).toList();
        }
        return store.query("""
            SELECT agent_id, parent_session_id, child_session_id, parent_run_id, name, role, mode, isolation,
                   workspace, worktree_path, worktree_branch, task, status, stop_reason, summary,
                   changed_files, checks, background, created_at, updated_at, finished_at, owned_paths
            FROM subagents WHERE parent_session_id = ? ORDER BY created_at ASC
            """, st -> st.setString(1, key), this::mapRow, "列出子代理失败");
    }

    public void deleteByParentSession(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return;
        }
        String key = parentSessionId.strip();
        if (store == null) {
            memory.values().removeIf(r -> key.equals(r.parentSessionId()));
            return;
        }
        store.update("DELETE FROM subagents WHERE parent_session_id = ?", st -> st.setString(1, key), "删除会话子代理失败");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        if (store == null) {
            return;
        }
        String now = Instant.now().toString();
        store.update("""
            UPDATE subagents SET status = 'stopped', stop_reason = 'INTERRUPTED', updated_at = ?, finished_at = ?
            WHERE status = 'running'
            """, st -> {
            st.setString(1, now);
            st.setString(2, now);
        }, "收敛重启中断的子代理失败");
    }

    private SubagentRecord mapRow(ResultSet rs) throws SQLException {
        return new SubagentRecord(rs.getString("agent_id"), rs.getString("parent_session_id"),
            rs.getString("child_session_id"), rs.getString("parent_run_id"), rs.getString("name"), rs.getString("role"),
            rs.getString("mode"), rs.getString("isolation"), rs.getString("workspace"), rs.getString("worktree_path"),
            rs.getString("worktree_branch"), rs.getString("task"), rs.getString("status"), rs.getString("stop_reason"),
            rs.getString("summary"), decodeList(rs.getString("changed_files")), decodeList(rs.getString("checks")),
            rs.getInt("background") == 1, rs.getString("created_at"), rs.getString("updated_at"),
            rs.getString("finished_at"), decodeList(rs.getString("owned_paths")));
    }

    private String encodeList(List<String> items) {
        try {
            return mapper.writeValueAsString(items == null ? List.of() : items);
        } catch (RuntimeException e) {
            return "[]";
        }
    }

    private List<String> decodeList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = mapper.readValue(json, STRING_LIST);
            return parsed == null ? List.of() : List.copyOf(parsed);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }
}
