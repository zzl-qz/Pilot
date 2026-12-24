package com.pilot.server.session.library;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.SqliteStore;

/**
 * 消息收藏与检索门面：维护会话书签（按事件序号与助手块 ID 双锚点）并对外提供全文与会话联合检索；
 * FTS5 trigram 与内存检索实现委托给 {@link MessageLibrarySearch}。
 */
@Service
public class MessageLibrary {

    private static final int MAX_BOOKMARKS_PER_SESSION = 500; // 单个会话允许的最大书签数
    private static final int MAX_TITLE_CHARS = 100; // 书签标题截断长度
    private static final int MAX_PREVIEW_CHARS = 350; // 书签预览截断长度
    private static final int MAX_QUERY_CHARS = 200; // 单次搜索词最大长度
    private static final int MAX_OFFSET = 100_000; // 分页偏移上限
    private static final int PAGE_SIZE = 50; // 单页返回命中条数
    private static final int DEFAULT_SESSION_LIMIT = 20; // 会话搜索默认返回条数
    private static final int MAX_SESSION_LIMIT = 100; // 会话搜索最大返回条数
    private static final Set<String> VALID_ROLE_FILTERS = Set.of("user", "assistant"); // 允许的角色筛选值
    private static final Set<String> BOOKMARKABLE_TYPES = Set.of(EventType.RUN_STARTED.wireName(),
        EventType.RUN_STEERED.wireName(), EventType.ASSISTANT_BLOCK.wireName()); // 允许收藏的事件类型

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Bookmark(long sequence, String title, String preview, String blockId) {
        public Bookmark(long sequence, String title, String preview) {
            this(sequence, title, preview, null);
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

    private final SqliteStore store; // SQLite 存储（内存模式为 null）
    private final SessionService sessions; // 会话与事件服务
    private final MessageLibrarySearch searchEngine; // 全文与内存搜索协作者
    private final Map<String, Map<Long, Bookmark>> memory = new HashMap<>(); // 内存模式下的会话书签表

    @Autowired
    public MessageLibrary(ObjectProvider<SqliteStore> provider, SessionService sessions) {
        this(Checks.isNotNull(provider, "provider 不能为空").getIfAvailable(), sessions);
    }

    public MessageLibrary(SqliteStore store, SessionService sessions) {
        this.store = store;
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.searchEngine = new MessageLibrarySearch(store, this.sessions);
    }

    public synchronized List<Bookmark> bookmarks(String session) {
        require(session);
        if (store == null) {
            return memory.getOrDefault(session, Map.of()).values().stream()
                .filter(bookmark -> event(session, bookmark.sequence()) != null)
                .sorted(Comparator.comparingLong(Bookmark::sequence)).toList();
        }
        return store.query(
            "SELECT b.sequence,b.title,b.preview,COALESCE(b.block_id,ab.block_id) AS block_id "
                + "FROM message_bookmarks b JOIN events e ON e.session_id=b.session_id AND e.sequence=b.sequence "
                + "LEFT JOIN assistant_blocks ab ON ab.session_id=b.session_id AND ab.sequence=b.sequence "
                + "WHERE b.session_id=? ORDER BY b.sequence",
            statement -> statement.setString(1, session),
            rows -> new Bookmark(rows.getLong("sequence"), rows.getString("title"), rows.getString("preview"),
                MessageLibrarySearch.blankToNull(rows.getString("block_id"))),
            "读取书签失败");
    }

    public synchronized Bookmark save(String session, long sequence) {
        require(session);
        Checks.isTrue(sequence >= 1, "消息序号无效");
        EventEnvelope event = event(session, sequence);
        Checks.isTrue(isBookmarkable(event), "消息不存在或不能收藏");
        List<Bookmark> existing = bookmarks(session);
        Checks.isTrue(
            existing.size() < MAX_BOOKMARKS_PER_SESSION
                || existing.stream().anyMatch(bookmark -> bookmark.sequence() == sequence),
            "每个对话最多 500 个书签");
        String text = MessageLibrarySearch.eventText(event);
        String title = text.lines().filter(line -> !line.isBlank()).findFirst().orElse("附件消息");
        String blockId = event.payload() instanceof AssistantBlockEvent block ? block.blockId() : null;
        Bookmark bookmark = new Bookmark(sequence, MessageLibrarySearch.clip(title, MAX_TITLE_CHARS),
            MessageLibrarySearch.clip(text, MAX_PREVIEW_CHARS), blockId);
        if (store == null) {
            memory.computeIfAbsent(session, key -> new LinkedHashMap<>()).put(sequence, bookmark);
        } else {
            store.update("INSERT INTO message_bookmarks(session_id,sequence,title,preview,created_at,block_id) "
                + "VALUES(?,?,?,?,?,?) ON CONFLICT(session_id,sequence) DO UPDATE "
                + "SET block_id=COALESCE(excluded.block_id,message_bookmarks.block_id)", statement -> {
                    statement.setString(1, session);
                    statement.setLong(2, sequence);
                    statement.setString(3, bookmark.title());
                    statement.setString(4, bookmark.preview());
                    statement.setString(5, SqliteStore.canonicalInstant(Instant.now()));
                    statement.setString(6, blockId);
                }, "保存书签失败");
        }
        return bookmark;
    }

    public synchronized Bookmark saveByBlockId(String session, String blockId) {
        require(session);
        Long sequence = Checks.isNotNull(sequenceForBlockId(session, blockId), "消息块不存在或不能收藏");
        return save(session, sequence);
    }

    public synchronized void delete(String session, long sequence) {
        require(session);
        if (store == null) {
            memory.getOrDefault(session, new HashMap<>()).remove(sequence);
            return;
        }
        store.update("DELETE FROM message_bookmarks WHERE session_id=? AND sequence=?", statement -> {
            statement.setString(1, session);
            statement.setLong(2, sequence);
        }, "删除书签失败");
    }

    public synchronized void deleteByBlockId(String session, String blockId) {
        require(session);
        if (blockId == null || blockId.isBlank()) {
            return;
        }
        if (store == null) {
            memory.getOrDefault(session, new HashMap<>()).values()
                .removeIf(bookmark -> blockId.equals(bookmark.blockId()));
            return;
        }
        Long sequence = sequenceForBlockId(session, blockId);
        if (sequence != null) {
            delete(session, sequence);
        } else {
            store.update("DELETE FROM message_bookmarks WHERE session_id=? AND block_id=?", statement -> {
                statement.setString(1, session);
                statement.setString(2, blockId);
            }, "删除块书签失败");
        }
    }

    public Page search(String query, String session, boolean saved, int offset) {
        return search(query, session, saved, offset, null, null);
    }

    public Page search(String query, String session, boolean saved, int offset, String role, String projectId) {
        String term = query == null ? "" : query.strip();
        String roleFilter = role == null ? "" : role.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(roleFilter.isEmpty() || VALID_ROLE_FILTERS.contains(roleFilter),
            () -> new IllegalArgumentException("无效的角色筛选：" + role));
        String projectFilter = projectId == null ? "" : projectId.strip();
        Checks.isTrue(term.length() <= MAX_QUERY_CHARS && offset >= 0 && offset <= MAX_OFFSET, "搜索条件过长或页码无效");
        if (term.isEmpty() && !saved) {
            return new Page(List.of(), false, 0);
        }
        if (session != null && !session.isBlank()) {
            require(session);
        }
        List<Hit> rows = store == null
            ? searchEngine.searchMemory(term, session, saved, offset, roleFilter, projectFilter,
                this::bookmarkedSequences)
            : searchEngine.searchSqlite(term, session, saved, offset, roleFilter, projectFilter);
        if (!saved && (session == null || session.isBlank()) && roleFilter.isEmpty() && offset == 0
            && !term.isEmpty()) {
            rows = searchEngine.appendTitleMatches(rows, term, projectFilter);
        }
        return new Page(rows.stream().limit(PAGE_SIZE).toList(), rows.size() > PAGE_SIZE,
            offset + Math.min(rows.size(), PAGE_SIZE));
    }

    /** 按标题、项目路径与消息全文联合检索历史主会话（过滤侧边/子代理会话） */
    public List<Session> searchSessions(String query, String projectId, int limit) {
        String term = query == null ? "" : query.strip();
        String lowerTerm = term.toLowerCase(Locale.ROOT);
        String projectFilter = projectId == null ? "" : projectId.strip();
        int max = limit <= 0 ? DEFAULT_SESSION_LIMIT : Math.min(limit, MAX_SESSION_LIMIT);
        Set<String> matchedByBody = collectBodyMatchedSessions(term, projectFilter);
        List<Session> source = projectFilter.isEmpty() ? sessions.list()
            : ("none".equals(projectFilter) ? sessions.listByProject(null) : sessions.listByProject(projectFilter));
        List<Session> result = new ArrayList<>();
        for (Session item : source) {
            if (item.isSide()) continue;
            boolean matched = lowerTerm.isEmpty() || MessageLibrarySearch.matchesSessionMeta(item, lowerTerm)
                || matchedByBody.contains(item.id());
            if (!matched) continue;
            result.add(item);
            if (result.size() >= max) break;
        }
        return List.copyOf(result);
    }

    private Set<String> collectBodyMatchedSessions(String term, String projectFilter) {
        if (term.isEmpty()) return Set.of();
        Set<String> matched = new HashSet<>();
        Page page = search(term, null, false, 0, null, projectFilter.isEmpty() ? null : projectFilter);
        for (Hit hit : page.items()) {
            matched.add(hit.sessionId());
        }
        return matched;
    }

    private Set<Long> bookmarkedSequences(String sessionId) {
        return bookmarks(sessionId).stream().map(Bookmark::sequence).collect(Collectors.toSet());
    }

    private Long sequenceForBlockId(String session, String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return null;
        }
        if (store != null) {
            return store.queryOne("SELECT sequence FROM assistant_blocks WHERE session_id=? AND block_id=? LIMIT 1",
                statement -> {
                    statement.setString(1, session);
                    statement.setString(2, blockId);
                }, rows -> rows.getLong(1), "按块 ID 定位消息失败").orElse(null);
        }
        return sessions.events(session).stream().filter(event -> event.payload() instanceof AssistantBlockEvent block
            && blockId.equals(block.blockId()) && block.settled() && !block.isAborted()).map(EventEnvelope::sequence)
            .findFirst().orElse(null);
    }

    private void require(String id) {
        Checks.isTrue(sessions.find(id).isPresent(), "对话不存在");
    }

    private EventEnvelope event(String id, long sequence) {
        return sessions.eventsPageAfter(id, sequence - 1, 1).stream().filter(event -> event.sequence() == sequence)
            .findFirst().orElse(null);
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
}
