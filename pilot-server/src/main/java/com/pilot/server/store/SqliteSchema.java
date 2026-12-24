package com.pilot.server.store;

import java.sql.SQLException;
import java.sql.Statement;

/**
 * SQLite 核心表结构、索引与 FTS5 全文检索触发器初始化工具
 */
final class SqliteSchema {

    private static final String[] CORE_DDL = {
        "CREATE TABLE IF NOT EXISTS automation_documents (kind TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(kind,id))",
        "CREATE INDEX IF NOT EXISTS idx_automation_state ON automation_documents(kind, json_extract(payload,'$.state'))",
        "CREATE TABLE IF NOT EXISTS result_receipts (id TEXT PRIMARY KEY, revision TEXT NOT NULL, seen INTEGER NOT NULL DEFAULT 0, handled INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS scheduled_tasks (id TEXT PRIMARY KEY, version INTEGER NOT NULL, payload TEXT NOT NULL)",
        """
            CREATE TABLE IF NOT EXISTS queue_holds (
                session_id TEXT PRIMARY KEY,
                held INTEGER NOT NULL
            )""", """
            CREATE TABLE IF NOT EXISTS sessions (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                workspace TEXT,
                created_at TEXT NOT NULL,
                status TEXT NOT NULL,
                sequence INTEGER NOT NULL DEFAULT 0,
                project_id TEXT,
                is_blank INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                parent_session_id TEXT,
                history_revision INTEGER NOT NULL DEFAULT 0,
                updated_at TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                unread INTEGER NOT NULL DEFAULT 0,
                title_manual INTEGER NOT NULL DEFAULT 0,
                forked_from_session_id TEXT,
                forked_at_sequence INTEGER NOT NULL DEFAULT 0,
                forked_from_title TEXT,
                scratch INTEGER NOT NULL DEFAULT 0
            )""", """
            CREATE TABLE IF NOT EXISTS projects (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                base_commit TEXT,
                permission_mode TEXT,
                sandbox_enabled INTEGER
            )""", """
            CREATE TABLE IF NOT EXISTS project_folders (
                project_id TEXT NOT NULL,
                position INTEGER NOT NULL,
                path TEXT NOT NULL,
                PRIMARY KEY (project_id, position)
            )""", """
            CREATE TABLE IF NOT EXISTS events (
                session_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                run_id TEXT NOT NULL,
                type TEXT NOT NULL,
                payload TEXT NOT NULL,
                created_at TEXT NOT NULL,
                PRIMARY KEY (session_id, sequence)
            )""", """
            CREATE TABLE IF NOT EXISTS assistant_blocks (
                session_id TEXT NOT NULL,
                run_id TEXT NOT NULL,
                block_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                ordinal INTEGER NOT NULL,
                kind TEXT NOT NULL,
                phase TEXT,
                revision INTEGER NOT NULL,
                text TEXT NOT NULL,
                tool_json TEXT,
                settled INTEGER NOT NULL,
                updated_at TEXT NOT NULL,
                PRIMARY KEY (session_id, block_id)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_assistant_blocks_run ON assistant_blocks(session_id, run_id, ordinal)",
        "CREATE INDEX IF NOT EXISTS idx_assistant_blocks_sequence ON assistant_blocks(session_id, sequence)", """
            CREATE TABLE IF NOT EXISTS runs (
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                status TEXT NOT NULL,
                started_at TEXT NOT NULL,
                finished_at TEXT
            )""", """
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )""", """
            CREATE TABLE IF NOT EXISTS conversation_messages (
                session_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_calls TEXT,
                tool_call_id TEXT,
                attachments TEXT,
                image_positions TEXT,
                reasoning_content TEXT,
                created_at TEXT NOT NULL,
                PRIMARY KEY (session_id, seq)
            )""", """
            CREATE TABLE IF NOT EXISTS plan_items (
                session_id TEXT NOT NULL,
                ord INTEGER NOT NULL,
                step TEXT NOT NULL,
                status TEXT NOT NULL,
                note TEXT NOT NULL DEFAULT '',
                verification TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (session_id, ord)
            )""", "CREATE INDEX IF NOT EXISTS idx_runs_session ON runs(session_id, status)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_project ON sessions(project_id, created_at)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_parent ON sessions(parent_session_id)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_activity ON sessions(pinned DESC, updated_at DESC, id)",
        "CREATE INDEX IF NOT EXISTS idx_sessions_project_activity ON sessions(project_id, pinned DESC, updated_at DESC, id)",
        "CREATE TABLE IF NOT EXISTS queued_messages (session_id TEXT NOT NULL, position INTEGER NOT NULL, content TEXT NOT NULL, PRIMARY KEY (session_id, position))",
        // 可恢复调度状态：重启后靠它判断「做到哪一步、下一步做什么、谁持有租约」。
        // 事件与消息历史只记录发生过什么，不能替代这份最小接管状态。
        """
            CREATE TABLE IF NOT EXISTS run_checkpoints (
                run_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                phase TEXT NOT NULL,
                step INTEGER NOT NULL DEFAULT 0,
                last_tool_call_id TEXT,
                last_successful_step TEXT,
                next_action TEXT,
                workspace TEXT,
                status TEXT NOT NULL,
                owner TEXT,
                lease_expires_at TEXT,
                heartbeat_at TEXT,
                updated_at TEXT NOT NULL,
                execution_mode TEXT NOT NULL DEFAULT 'act',
                skill TEXT,
                journal_group_id TEXT,
                deferred_tools TEXT NOT NULL DEFAULT '[]'
            )""", "CREATE INDEX IF NOT EXISTS idx_run_checkpoints_session ON run_checkpoints(session_id, status)",
        // 工具调用幂等账本：同一运行里参数相同的写文件调用只真正执行一次。
        """
            CREATE TABLE IF NOT EXISTS tool_call_journal (
                run_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                tool TEXT NOT NULL,
                result TEXT NOT NULL,
                changed_paths TEXT,
                checks TEXT,
                post_hash TEXT,
                created_at TEXT NOT NULL,
                PRIMARY KEY (run_id, fingerprint)
            )""", """
            CREATE TABLE IF NOT EXISTS tool_observations (
                run_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                call_id TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                tool TEXT NOT NULL,
                result TEXT NOT NULL,
                chunked INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                PRIMARY KEY (run_id, call_id)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_tool_observations_session ON tool_observations(session_id, created_at)", """
            CREATE TABLE IF NOT EXISTS tool_observation_chunks (
                run_id TEXT NOT NULL,
                call_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                content TEXT NOT NULL,
                PRIMARY KEY (run_id, call_id, seq)
            )""",
        "CREATE INDEX IF NOT EXISTS idx_tool_observation_chunks_session ON tool_observation_chunks(session_id)",
        "CREATE INDEX IF NOT EXISTS idx_events_result_time ON events(type, created_at DESC)",
        "CREATE INDEX IF NOT EXISTS idx_events_run_sequence ON events(run_id, sequence DESC)",
        "CREATE TABLE IF NOT EXISTS validation_pending (session_id TEXT PRIMARY KEY)",
        "CREATE TABLE IF NOT EXISTS history_commits (operation_id TEXT PRIMARY KEY, result TEXT NOT NULL)"};

    private SqliteSchema() {
    }

    /** 幂等创建核心业务表、索引以及消息书签与 FTS5 全文检索触发器 */
    static void bootstrap(Statement statement) throws SQLException {
        for (String ddl : CORE_DDL) {
            statement.execute(ddl);
        }
        initializeSearch(statement);
    }

    /** 初始化消息书签表、trigram FTS5 虚表与事件同步触发器 */
    private static void initializeSearch(Statement statement) throws SQLException {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS message_bookmarks (session_id TEXT NOT NULL, sequence INTEGER NOT NULL, title TEXT NOT NULL, preview TEXT NOT NULL, created_at TEXT NOT NULL, block_id TEXT, PRIMARY KEY(session_id,sequence))");
        statement.execute(
            "CREATE VIRTUAL TABLE IF NOT EXISTS message_search USING fts5(session_id UNINDEXED, sequence UNINDEXED, text, tokenize='trigram')");

        // 同一消息块已有更新版本或已撤回时，后到的旧内容不能再进搜索结果。
        String blockIsLatest = "NOT EXISTS ("
            + "SELECT 1 FROM events prev WHERE prev.session_id = new.session_id AND prev.type = 'assistant.block' "
            + "AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(new.payload,'$.blockId') "
            + "AND prev.rowid != new.rowid AND (" + "COALESCE(json_extract(prev.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) >= COALESCE(json_extract(new.payload,'$.revision'), 0)))";
        // 用户输入可以直接索引，助手只索引已经完整写出的最新文本。
        String indexedCondition = "json_valid(new.payload) = 1 AND (" + "new.type IN ('run.started','run.steered') "
            + "OR (new.type = 'assistant.block' AND json_extract(new.payload,'$.kind') = 'text' "
            + "AND json_extract(new.payload,'$.settled') = 1 AND COALESCE(json_extract(new.payload,'$.aborted'), 0) = 0 "
            + "AND " + blockIsLatest + "))";
        // 新版本或撤回事件到达时，旧版本留下的搜索记录也要清掉。
        String pruneSupersededBlock = "DELETE FROM message_search WHERE new.type = 'assistant.block' "
            + "AND json_valid(new.payload) = 1 AND rowid IN ("
            + "SELECT prev.rowid FROM events prev WHERE prev.session_id = new.session_id "
            + "AND prev.type = 'assistant.block' AND json_valid(prev.payload) = 1 "
            + "AND json_extract(prev.payload,'$.blockId') = json_extract(new.payload,'$.blockId') "
            + "AND prev.rowid != new.rowid AND (" + "COALESCE(json_extract(new.payload,'$.aborted'), 0) = 1 "
            + "OR COALESCE(json_extract(prev.payload,'$.revision'), 0) < COALESCE(json_extract(new.payload,'$.revision'), 0))); ";

        // 旧数据库可能还沿用之前的筛选方式，先移除旧触发器再统一建立。
        statement.execute("DROP TRIGGER IF EXISTS message_search_insert");
        statement.execute("DROP TRIGGER IF EXISTS message_search_delete");
        statement.execute("DROP TRIGGER IF EXISTS message_search_update");
        statement.execute("CREATE TRIGGER message_search_insert AFTER INSERT ON events "
            + "WHEN new.type IN ('run.started','run.steered','assistant.block') BEGIN " + pruneSupersededBlock
            + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
        // 回退历史删掉事件时，书签、搜索结果和显示用的消息块也要同步删除。
        statement.execute("CREATE TRIGGER message_search_delete AFTER DELETE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; "
            + "DELETE FROM message_bookmarks WHERE session_id=old.session_id AND sequence=old.sequence; "
            + "DELETE FROM assistant_blocks WHERE session_id=old.session_id AND sequence=old.sequence; END");
        statement.execute("CREATE TRIGGER message_search_update AFTER UPDATE ON events BEGIN "
            + "DELETE FROM message_search WHERE rowid=old.rowid; " + pruneSupersededBlock
            + "INSERT INTO message_search(rowid,session_id,sequence,text) "
            + "SELECT new.rowid,new.session_id,new.sequence,"
            + "COALESCE(json_extract(new.payload,'$.input'),json_extract(new.payload,'$.text'),'') " + "WHERE "
            + indexedCondition + "; END");
    }
}
