package com.pilot.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

import tools.jackson.databind.ObjectMapper;

/**
 * 物化助手消息块读取存储：SQLite 模式直接查 {@code assistant_blocks} 索引表，
 * 内存测试模式从会话事件流实时投影，保证搜索、书签与导出在两种存储下行为一致。
 */
@Component
public class AssistantBlockStore {
    public record StoredBlock(String sessionId, String runId, long sequence, AssistantBlock block, String updatedAt) {
    }

    private final SqliteStore store;
    private final SessionService sessions;
    private final ObjectMapper objectMapper;

    @Autowired
    public AssistantBlockStore(@Autowired(required = false) SqliteStore store, SessionService sessions,
        ObjectMapper objectMapper) {
        this.store = store;
        this.sessions = sessions;
        this.objectMapper = objectMapper;
    }

    public List<StoredBlock> findBySession(String sessionId) {
        if (store == null) {
            return fromEvents(sessionId);
        }
        return store.query(
            "SELECT session_id, run_id, block_id, sequence, ordinal, kind, phase, revision, text, tool_json, settled, "
                + "updated_at FROM assistant_blocks WHERE session_id = ? ORDER BY sequence ASC, ordinal ASC",
            statement -> statement.setString(1, sessionId), this::mapRow, "读取助手消息块失败: " + sessionId);
    }

    public List<StoredBlock> findByRun(String sessionId, String runId) {
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> runId.equals(item.runId())).toList();
        }
        return store.query(
            "SELECT session_id, run_id, block_id, sequence, ordinal, kind, phase, revision, text, tool_json, settled, "
                + "updated_at FROM assistant_blocks WHERE session_id = ? AND run_id = ? ORDER BY ordinal ASC",
            statement -> {
                statement.setString(1, sessionId);
                statement.setString(2, runId);
            }, this::mapRow, "读取运行助手消息块失败: " + runId);
    }

    public Optional<StoredBlock> findByBlockId(String sessionId, String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return Optional.empty();
        }
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> blockId.equals(item.block().blockId())).findFirst();
        }
        List<StoredBlock> rows = store.query(
            "SELECT session_id, run_id, block_id, sequence, ordinal, kind, phase, revision, text, tool_json, settled, "
                + "updated_at FROM assistant_blocks WHERE session_id = ? AND block_id = ? LIMIT 1",
            statement -> {
                statement.setString(1, sessionId);
                statement.setString(2, blockId);
            }, this::mapRow, "按块 ID 查询助手消息块失败: " + blockId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public Optional<StoredBlock> findBySequence(String sessionId, long sequence) {
        if (store == null) {
            return fromEvents(sessionId).stream().filter(item -> item.sequence() == sequence).findFirst();
        }
        List<StoredBlock> rows = store.query(
            "SELECT session_id, run_id, block_id, sequence, ordinal, kind, phase, revision, text, tool_json, settled, "
                + "updated_at FROM assistant_blocks WHERE session_id = ? AND sequence = ? LIMIT 1",
            statement -> {
                statement.setString(1, sessionId);
                statement.setLong(2, sequence);
            }, this::mapRow, "按序号查询助手消息块失败: " + sequence);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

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
            if (block.isAborted()) {
                aborted.add(block.blockId());
                byId.remove(block.blockId());
                continue;
            }
            if (!block.settled() || aborted.contains(block.blockId())) {
                continue;
            }
            StoredBlock existing = byId.get(block.blockId());
            if (existing != null && existing.block().revision() >= block.revision()) {
                continue;
            }
            byId.put(block.blockId(), new StoredBlock(envelope.sessionId(), envelope.runId(), envelope.sequence(),
                block.toBlock(), envelope.timestamp().toString()));
        }
        return List.copyOf(byId.values());
    }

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
        AssistantBlockToolCall toolCall = toolJson == null || toolJson.isBlank() ? null
            : objectMapper.readValue(toolJson, AssistantBlockToolCall.class);
        AssistantBlock block = new AssistantBlock(blockId, ordinal, kind, revision, settled, null, phase,
            kind == AssistantBlockKind.TOOL ? null : text, toolCall, AssistantBlock.PROVENANCE_STREAMED);
        return new StoredBlock(sessionId, runId, sequence, block, updatedAt);
    }
}
