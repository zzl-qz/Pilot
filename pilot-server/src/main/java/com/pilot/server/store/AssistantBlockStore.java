package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.block.AssistantBlock;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

/**
 * 物化助手消息块读取存储：SQLite 模式直接查询 assistant_blocks 索引表，
 * 内存测试模式从会话事件流实时投影，确保搜索、书签与导出在两种存储下行为一致
 */
@Component
public class AssistantBlockStore {

    /** 已物化的助手消息块记录 */
    public record StoredBlock(String sessionId, String runId, long sequence, AssistantBlock block, String updatedAt) {
    }

    private static final String SELECT_COLUMNS =
        "SELECT session_id, run_id, block_id, sequence, ordinal, kind, phase, revision, text, tool_json, settled, updated_at FROM assistant_blocks";

    private final SqliteStore store; // SQLite 持久化底层（内存模式下为 null）
    private final SessionService sessions; // 会话服务，供内存模式从事件流实时投影
    private final ObjectMapper objectMapper; // 工具块载荷 JSON 反序列化器

    @Autowired
    public AssistantBlockStore(@Autowired(required = false) SqliteStore store, SessionService sessions,
        ObjectMapper objectMapper) {
        this.store = store;
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
    }

    /** 按事件和块在事件中的位置还原展示顺序，没有存储时直接从会话事件重建。 */
    public List<StoredBlock> findBySession(String sessionId) {
        if (store == null) {
            return fromEvents(sessionId);
        }
        return store.query(SELECT_COLUMNS + " WHERE session_id = ? ORDER BY sequence ASC, ordinal ASC",
            statement -> statement.setString(1, sessionId), this::mapRow, "读取助手消息块失败: " + sessionId);
    }

    /** 按会话和运行一起找消息块，保持这一轮里原本的展示顺序。 */
    public List<StoredBlock> findByRun(String sessionId, String runId) {
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> Objects.equals(runId, item.runId())).toList();
        }
        return store.query(SELECT_COLUMNS + " WHERE session_id = ? AND run_id = ? ORDER BY ordinal ASC", statement -> {
            statement.setString(1, sessionId);
            statement.setString(2, runId);
        }, this::mapRow, "读取运行助手消息块失败: " + runId);
    }

    /** 同一个块编号只在指定会话里查，避免拿到分支会话的副本。 */
    public Optional<StoredBlock> findByBlockId(String sessionId, String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return Optional.empty();
        }
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> blockId.equals(item.block().blockId())).findFirst();
        }
        return store.queryOne(SELECT_COLUMNS + " WHERE session_id = ? AND block_id = ? LIMIT 1", statement -> {
            statement.setString(1, sessionId);
            statement.setString(2, blockId);
        }, this::mapRow, "按块 ID 查询助手消息块失败: " + blockId);
    }

    /** 页面按历史位置跳转时，用事件序号定位对应的消息块。 */
    public Optional<StoredBlock> findBySequence(String sessionId, long sequence) {
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> item.sequence() == sequence).findFirst();
        }
        return store.queryOne(SELECT_COLUMNS + " WHERE session_id = ? AND sequence = ? LIMIT 1", statement -> {
            statement.setString(1, sessionId);
            statement.setLong(2, sequence);
        }, this::mapRow, "按序号查询助手消息块失败: " + sequence);
    }

    /** 内存模式实时回放事件流：按 blockId 去重保留最高 revision 的已定稿块，并过滤已作废块 */
    private List<StoredBlock> fromEvents(String sessionId) {
        List<EventEnvelope> events;
        try {
            events = sessions.events(sessionId);
        } catch (RuntimeException ignored) {
            return List.of();
        }
        Map<String, StoredBlock> byId = new LinkedHashMap<>();
        Set<String> aborted = new HashSet<>();
        for (EventEnvelope envelope : events) {
            if (!(envelope.payload() instanceof AssistantBlockEvent block)) {
                continue;
            }
            // 已经撤回的块要记住编号，后面即使又收到它的内容也不能显示。
            if (block.isAborted()) {
                aborted.add(block.blockId());
                byId.remove(block.blockId());
                continue;
            }
            if (!block.settled() || aborted.contains(block.blockId())) {
                continue;
            }
            // 同一块只留下修订号最大的完整版本。
            StoredBlock existing = byId.get(block.blockId());
            if (existing != null && existing.block().revision() >= block.revision()) {
                continue;
            }
            byId.put(block.blockId(), new StoredBlock(envelope.sessionId(), envelope.runId(), envelope.sequence(),
                block.toBlock(), envelope.timestamp().toString()));
        }
        return List.copyOf(byId.values());
    }

    /** 把落库的消息块还原成页面使用的格式，保留所属事件的位置。 */
    private StoredBlock mapRow(ResultSet rows) throws SQLException {
        String sessionId = rows.getString("session_id");
        String runId = rows.getString("run_id");
        String blockId = rows.getString("block_id");
        long sequence = rows.getLong("sequence");
        int ordinal = rows.getInt("ordinal");
        AssistantBlockKind kind = AssistantBlockKind.fromWire(rows.getString("kind"));
        AssistantBlockPhase phase = AssistantBlockPhase.fromWire(rows.getString("phase"));
        int revision = rows.getInt("revision");
        String text = rows.getString("text");
        String toolJson = rows.getString("tool_json");
        boolean settled = rows.getInt("settled") != 0;
        String updatedAt = rows.getString("updated_at");
        // 工具调用单独存了结构化内容，不再把它当成普通文本显示一遍。
        AssistantBlockToolCall toolCall = toolJson == null || toolJson.isBlank() ? null
            : objectMapper.readValue(toolJson, AssistantBlockToolCall.class);
        AssistantBlock block = new AssistantBlock(blockId, ordinal, kind, revision, settled, null, phase,
            kind == AssistantBlockKind.TOOL ? null : text, toolCall, AssistantBlock.PROVENANCE_STREAMED);
        return new StoredBlock(sessionId, runId, sequence, block, updatedAt);
    }
}
