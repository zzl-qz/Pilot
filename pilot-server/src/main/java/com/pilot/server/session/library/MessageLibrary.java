package com.pilot.server.session.library;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantDelta;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.session.Session;
import com.pilot.core.session.SessionService;
import com.pilot.server.store.SqliteStore;

/** FTS5 trigram 覆盖中文子串；不足三个字符用字面量扫描，结果支持按块 ID 与事件序号双锚点定位。 */
@Service
public class MessageLibrary {
    private static final Set<String> BOOKMARKABLE_TYPES =
        Set.of("run.started", "run.steered", "assistant.delta", "assistant.block");

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Bookmark(long sequence, String title, String preview, String key, String blockId) {
        public Bookmark(long sequence, String title, String preview, String key) {
            this(sequence, title, preview, key, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Hit(String sessionId, String title, long sequence, long anchor, String role, String text,
        boolean bookmarked, String blockId) {
        public Hit(String sessionId, String title, long sequence, long anchor, String role, String text,
            boolean bookmarked) {
            this(sessionId, title, sequence, anchor, role, text, bookmarked, null);
        }
    }

    public record Page(List<Hit> items, boolean hasMore, int nextOffset) {
    }

    private final SqliteStore store;
    private final SessionService sessions;
    private final Map<String, Map<Long, Bookmark>> memory = new HashMap<>();
    private final Set<String> imports = new HashSet<>();

    @org.springframework.beans.factory.annotation.Autowired
    public MessageLibrary(ObjectProvider<SqliteStore> provider, SessionService sessions) {
        this(provider.getIfAvailable(), sessions);
    }

    public MessageLibrary(SqliteStore store, SessionService sessions) {
        this.store = store;
        this.sessions = sessions;
    }

    public synchronized List<Bookmark> bookmarks(String session) {
        require(session);
        if (store == null) {
            return memory.getOrDefault(session, Map.of()).values().stream()
                .filter(b -> event(session, b.sequence()) != null).sorted(Comparator.comparingLong(Bookmark::sequence))
                .toList();
        }
        return store.query(
            "SELECT b.sequence,b.title,b.preview,COALESCE(b.block_id,ab.block_id) AS block_id "
                + "FROM message_bookmarks b JOIN events e ON e.session_id=b.session_id AND e.sequence=b.sequence "
                + "LEFT JOIN assistant_blocks ab ON ab.session_id=b.session_id AND ab.sequence=b.sequence "
                + "WHERE b.session_id=? ORDER BY b.sequence",
            q -> q.setString(1, session), r -> new Bookmark(r.getLong("sequence"), r.getString("title"),
                r.getString("preview"), "", blankToNull(r.getString("block_id"))),
            "读取书签失败");
    }

    public synchronized Bookmark save(String session, long sequence) {
        require(session);
        if (sequence < 1) {
            throw new IllegalArgumentException("消息序号无效");
        }
        var event = event(session, sequence);
        if (!isBookmarkable(event)) {
            throw new IllegalArgumentException("消息不存在或不能收藏");
        }
        var old = bookmarks(session);
        if (old.size() >= 500 && old.stream().noneMatch(b -> b.sequence() == sequence)) {
            throw new IllegalArgumentException("每个对话最多 500 个书签");
        }
        String text = text(event);
        String title = text.lines().filter(line -> !line.isBlank()).findFirst().orElse("附件消息");
        String blockId = event.payload() instanceof AssistantBlockEvent block ? block.blockId() : null;
        var b = new Bookmark(sequence, clip(title, 100), clip(text, 350), "", blockId);
        if (store == null) {
            memory.computeIfAbsent(session, k -> new LinkedHashMap<>()).put(sequence, b);
        } else {
            store.update("INSERT INTO message_bookmarks(session_id,sequence,title,preview,created_at,block_id) "
                + "VALUES(?,?,?,?,?,?) ON CONFLICT(session_id,sequence) DO UPDATE SET block_id=COALESCE(excluded.block_id,message_bookmarks.block_id)",
                q -> {
                    q.setString(1, session);
                    q.setLong(2, sequence);
                    q.setString(3, b.title());
                    q.setString(4, b.preview());
                    q.setString(5, Instant.now().toString());
                    q.setString(6, blockId);
                }, "保存书签失败");
        }
        return b;
    }

    public synchronized Bookmark saveByBlockId(String session, String blockId) {
        require(session);
        Long sequence = sequenceForBlockId(session, blockId);
        if (sequence == null) {
            throw new IllegalArgumentException("消息块不存在或不能收藏");
        }
        return save(session, sequence);
    }

    public synchronized void delete(String session, long sequence) {
        require(session);
        if (store == null) {
            memory.getOrDefault(session, new HashMap<>()).remove(sequence);
            return;
        }
        store.update("DELETE FROM message_bookmarks WHERE session_id=? AND sequence=?", q -> {
            q.setString(1, session);
            q.setLong(2, sequence);
        }, "删除书签失败");
    }

    public synchronized void deleteByBlockId(String session, String blockId) {
        require(session);
        if (blockId == null || blockId.isBlank()) {
            return;
        }
        if (store == null) {
            memory.getOrDefault(session, new HashMap<>()).values().removeIf(b -> blockId.equals(b.blockId()));
            return;
        }
        Long sequence = sequenceForBlockId(session, blockId);
        if (sequence != null) {
            delete(session, sequence);
        } else {
            store.update("DELETE FROM message_bookmarks WHERE session_id=? AND block_id=?", q -> {
                q.setString(1, session);
                q.setString(2, blockId);
            }, "删除块书签失败");
        }
    }

    public record ImportResult(List<Bookmark> bookmarks, List<Long> skipped) {
    }

    public synchronized ImportResult migrate(String session, List<Long> sequences) {
        if (sequences == null || sequences.size() > 500) {
            throw new IllegalArgumentException("最多迁移 500 个书签");
        }
        require(session);
        String fingerprint = UUID.nameUUIDFromBytes(sequences.stream().filter(Objects::nonNull).distinct().sorted()
            .toList().toString().getBytes(StandardCharsets.UTF_8)).toString();
        boolean imported = store == null ? imports.contains(session + fingerprint)
            : store.queryOne("SELECT fingerprint FROM bookmark_imports WHERE session_id=? AND fingerprint=?", q -> {
                q.setString(1, session);
                q.setString(2, fingerprint);
            }, r -> r.getString(1), "读取书签迁移状态失败").isPresent();
        if (imported) {
            return new ImportResult(bookmarks(session), List.of());
        }
        List<Long> skipped = new ArrayList<>();
        for (Long seq : sequences) {
            if (seq == null || seq < 1) {
                if (seq != null) {
                    skipped.add(seq);
                }
                continue;
            }
            try {
                save(session, seq);
            } catch (IllegalArgumentException e) {
                skipped.add(seq);
            }
        }
        if (store == null) {
            imports.add(session + fingerprint);
        } else {
            store.update("INSERT OR IGNORE INTO bookmark_imports(session_id,fingerprint) VALUES(?,?)", q -> {
                q.setString(1, session);
                q.setString(2, fingerprint);
            }, "保存书签迁移状态失败");
        }
        return new ImportResult(bookmarks(session), List.copyOf(skipped));
    }

    public Page search(String query, String session, boolean saved, int offset) {
        return search(query, session, saved, offset, null, null);
    }

    public Page search(String query, String session, boolean saved, int offset, String role, String projectId) {
        String term = query == null ? "" : query.strip();
        String roleFilter = role == null ? "" : role.strip().toLowerCase(Locale.ROOT);
        if (!roleFilter.isEmpty() && !Set.of("user", "assistant").contains(roleFilter)) {
            throw new IllegalArgumentException("无效的角色筛选：" + role);
        }
        String projectFilter = projectId == null ? "" : projectId.strip();
        if (term.length() > 200 || offset < 0 || offset > 100000) {
            throw new IllegalArgumentException("搜索条件过长或页码无效");
        }
        if (term.isEmpty() && !saved) {
            return new Page(List.of(), false, 0);
        }
        if (session != null && !session.isBlank()) {
            require(session);
        }
        List<Hit> rows = store == null ? searchMemory(term, session, saved, offset, roleFilter, projectFilter)
            : searchSqlite(term, session, saved, offset, roleFilter, projectFilter);
        return new Page(rows.stream().limit(50).toList(), rows.size() > 50, offset + Math.min(rows.size(), 50));
    }

    private record MemoryQuery(String term, String lowerTerm, boolean saved, String roleFilter) {
    }

    private List<Hit> searchMemory(String term, String session, boolean saved, int offset, String roleFilter,
        String projectFilter) {
        List<Hit> all = new ArrayList<>();
        MemoryQuery query = new MemoryQuery(term, term.toLowerCase(Locale.ROOT), saved, roleFilter);
        for (var s : sessions.list()) {
            if (s.isSide() || (session != null && !session.isBlank() && !session.equals(s.id()))) {
                continue;
            }
            if (!projectFilter.isEmpty() && !projectFilter.equals(s.projectId())) {
                continue;
            }
            var bookmarks = bookmarks(s.id()).stream().map(Bookmark::sequence).collect(Collectors.toSet());
            var events = sessions.events(s.id());
            BlockIndex blockIndex = indexBlocks(events);
            collectSessionHits(s, events, bookmarks, blockIndex, query, all);
        }
        return all.stream()
            .sorted(
                Comparator.comparing(Hit::sessionId).thenComparing(Comparator.comparingLong(Hit::sequence).reversed()))
            .skip(offset).limit(51).toList();
    }

    private record BlockIndex(Set<Long> winningSequences, Set<String> runsWithFinalBlock) {
    }

    private static BlockIndex indexBlocks(List<EventEnvelope> events) {
        Map<String, EventEnvelope> latestByBlock = new LinkedHashMap<>();
        Set<String> aborted = new HashSet<>();
        for (var e : events) {
            if (!(e.payload() instanceof AssistantBlockEvent block)) {
                continue;
            }
            if (block.isAborted()) {
                aborted.add(block.blockId());
                latestByBlock.remove(block.blockId());
                continue;
            }
            if (!block.settled() || aborted.contains(block.blockId()) || block.kind() != AssistantBlockKind.TEXT) {
                continue;
            }
            EventEnvelope prev = latestByBlock.get(block.blockId());
            if (prev == null || ((AssistantBlockEvent)prev.payload()).revision() < block.revision()) {
                latestByBlock.put(block.blockId(), e);
            }
        }
        Set<Long> winningSequences = new HashSet<>();
        Set<String> runsWithFinal = new HashSet<>();
        for (var e : latestByBlock.values()) {
            winningSequences.add(e.sequence());
            AssistantBlockEvent block = (AssistantBlockEvent)e.payload();
            if (block.phase() != AssistantBlockPhase.COMMENTARY) {
                runsWithFinal.add(e.runId());
            }
        }
        return new BlockIndex(winningSequences, runsWithFinal);
    }

    private static void collectSessionHits(Session session, List<EventEnvelope> events, Set<Long> bookmarks,
        BlockIndex blockIndex, MemoryQuery query, List<Hit> out) {
        long anchor = 0;
        for (var e : events) {
            if (Set.of("run.started", "run.steered").contains(e.type())) {
                anchor = e.sequence();
            }
            if (!isSearchableEvent(e, blockIndex)) {
                continue;
            }
            String hitRole = isAssistantEvent(e.type()) ? "assistant" : "user";
            if (!query.roleFilter().isEmpty() && !query.roleFilter().equals(hitRole)) {
                continue;
            }
            String content = text(e);
            boolean marked = bookmarks.contains(e.sequence());
            if ((!query.saved() || marked) && content.toLowerCase(Locale.ROOT).contains(query.lowerTerm())) {
                String blockId = e.payload() instanceof AssistantBlockEvent block ? block.blockId() : null;
                out.add(new Hit(session.id(), session.title(), e.sequence(), anchor == 0 ? e.sequence() : anchor,
                    hitRole, snippet(content, query.term()), marked, blockId));
            }
        }
    }

    private static boolean isSearchableEvent(EventEnvelope e, BlockIndex blockIndex) {
        if (Set.of("run.started", "run.steered").contains(e.type())) {
            return true;
        }
        if (e.payload() instanceof AssistantBlockEvent) {
            return blockIndex.winningSequences().contains(e.sequence());
        }
        return "assistant.delta".equals(e.type()) && !blockIndex.runsWithFinalBlock().contains(e.runId());
    }

    private List<Hit> searchSqlite(String term, String session, boolean saved, int offset, String roleFilter,
        String projectFilter) {
        // MATCH 仅处理转义后的字面短语，避免用户的引号、星号或布尔词变成查询语法。
        boolean fts = term.codePointCount(0, term.length()) >= 3;
        String createdAt = SqliteStore.normalizedInstantSql("e.created_at");
        String roleSql = roleFilter.equals("assistant") ? "AND e.type IN ('assistant.delta','assistant.block') "
            : roleFilter.equals("user") ? "AND e.type IN ('run.started','run.steered') " : "";
        String sql =
            "SELECT m.session_id,m.sequence,m.text,s.title,e.type,b.sequence AS saved,ab.block_id AS block_id, "
                + "COALESCE((SELECT MAX(u.sequence) FROM events u WHERE u.session_id=m.session_id AND u.sequence<=m.sequence AND u.type IN ('run.started','run.steered')),m.sequence) AS anchor "
                + "FROM message_search m JOIN sessions s ON s.id=m.session_id JOIN events e ON e.session_id=m.session_id AND e.sequence=m.sequence "
                + "LEFT JOIN message_bookmarks b ON b.session_id=m.session_id AND b.sequence=m.sequence "
                + "LEFT JOIN assistant_blocks ab ON ab.session_id=m.session_id AND ab.sequence=m.sequence "
                + "WHERE (s.parent_session_id IS NULL OR s.parent_session_id='') "
                + (fts ? "AND message_search MATCH ? " : "AND instr(lower(m.text),lower(?))>0 ")
                + ((session != null && !session.isBlank()) ? "AND m.session_id=? " : "")
                + (!projectFilter.isEmpty() ? "AND s.project_id=? " : "") + roleSql
                + (saved ? "AND b.sequence IS NOT NULL " : "") + "ORDER BY " + createdAt
                + " DESC,m.session_id,m.sequence DESC LIMIT 51 OFFSET ?";
        return store.query(sql, q -> {
            int i = 1;
            q.setString(i++, fts ? '"' + term.replace("\"", "\"\"") + '"' : term);
            if (session != null && !session.isBlank()) {
                q.setString(i++, session);
            }
            if (!projectFilter.isEmpty()) {
                q.setString(i++, projectFilter);
            }
            q.setInt(i, offset);
        }, r -> new Hit(r.getString("session_id"), r.getString("title"), r.getLong("sequence"), r.getLong("anchor"),
            isAssistantEvent(r.getString("type")) ? "assistant" : "user", snippet(r.getString("text"), term),
            r.getObject("saved") != null, blankToNull(r.getString("block_id"))), "搜索消息失败");
    }

    private Long sequenceForBlockId(String session, String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return null;
        }
        if (store != null) {
            return store
                .queryOne("SELECT sequence FROM assistant_blocks WHERE session_id=? AND block_id=? LIMIT 1", q -> {
                    q.setString(1, session);
                    q.setString(2, blockId);
                }, r -> r.getLong(1), "按块 ID 定位消息失败").orElse(null);
        }
        return sessions
            .events(session).stream().filter(e -> e.payload() instanceof AssistantBlockEvent block
                && blockId.equals(block.blockId()) && block.settled() && !block.isAborted())
            .map(EventEnvelope::sequence).findFirst().orElse(null);
    }

    private void require(String id) {
        if (sessions.find(id).isEmpty()) {
            throw new IllegalArgumentException("对话不存在");
        }
    }

    private EventEnvelope event(String id, long sequence) {
        return sessions.eventsPageAfter(id, sequence - 1, 1).stream().filter(e -> e.sequence() == sequence).findFirst()
            .orElse(null);
    }

    private static boolean isBookmarkable(EventEnvelope event) {
        if (event == null || !BOOKMARKABLE_TYPES.contains(event.type())) {
            return false;
        }
        if (event.payload() instanceof AssistantBlockEvent block) {
            return block.settled() && !block.isAborted() && block.kind() != AssistantBlockKind.TOOL;
        }
        return true;
    }

    private static boolean isAssistantEvent(String type) {
        return "assistant.delta".equals(type) || "assistant.block".equals(type);
    }

    private static String text(EventEnvelope e) {
        if (e.payload() instanceof RunStarted s) {
            return Objects.toString(s.input(), "");
        }
        if (e.payload() instanceof RunSteered s) {
            return Objects.toString(s.input(), "");
        }
        if (e.payload() instanceof AssistantDelta d) {
            return Objects.toString(d.text(), "");
        }
        if (e.payload() instanceof AssistantBlockEvent b) {
            return Objects.toString(b.text(), "");
        }
        return "";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String clip(String value, int limit) {
        return value.substring(0, Math.min(value.length(), limit));
    }

    private static String snippet(String value, String term) {
        int at = value.toLowerCase(Locale.ROOT).indexOf(term.toLowerCase(Locale.ROOT));
        int start = Math.max(0, at - 70);
        return (start > 0 ? "…" : "") + clip(value.substring(start), 300) + (value.length() > start + 300 ? "…" : "");
    }
}
