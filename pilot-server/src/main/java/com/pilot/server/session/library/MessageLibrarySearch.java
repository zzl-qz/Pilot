package com.pilot.server.session.library;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.RunSteered;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.store.SqliteStore;

import lombok.Getter;

/**
 * 消息检索协作者：承接 SQLite FTS5/字面量双路径查询、内存回放检索、修订块胜出归并与标题匹配补全。
 */
class MessageLibrarySearch {

    private static final int FTS_MIN_CODE_POINTS = 3; // 启用 FTS5 trigram 的最小码点数
    private static final int FETCH_LIMIT = 51; // 单页多取 1 条用于判定 hasMore
    private static final int SNIPPET_BEFORE_CHARS = 70; // 命中词前保留的上下文字符数
    private static final int SNIPPET_MAX_CHARS = 300; // 搜索摘要片段最大字符数
    private static final Set<String> RUN_START_TYPES =
        Set.of(EventType.RUN_STARTED.wireName(), EventType.RUN_STEERED.wireName()); // 视为用户轮次锚点的事件类型

    private final SqliteStore store; // SQLite 存储（内存模式为 null）
    private final SessionService sessions; // 会话与事件服务

    @Getter
    private static class MemoryQuery {

        private final String term; // 原始去空白搜索词
        private final String lowerTerm; // 小写搜索词
        private final boolean saved; // 是否仅筛选已收藏消息
        private final String roleFilter; // 角色筛选（"" / "user" / "assistant"）

        private MemoryQuery(String term, String lowerTerm, boolean saved, String roleFilter) {
            this.term = term;
            this.lowerTerm = lowerTerm;
            this.saved = saved;
            this.roleFilter = roleFilter;
        }
    }

    MessageLibrarySearch(SqliteStore store, SessionService sessions) {
        this.store = store;
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    /** 长关键词走全文检索，短词直接查子串，顺便带回命中消息所属的那轮输入。 */
    List<MessageLibrary.Hit> searchSqlite(String term, String session, boolean saved, int offset, String roleFilter,
        String projectFilter) {
        // MATCH 仅处理转义后的字面短语，避免用户的引号、星号或布尔词变成查询语法
        boolean fts = term.codePointCount(0, term.length()) >= FTS_MIN_CODE_POINTS;
        String roleSql = "assistant".equals(roleFilter) ? "AND e.type = 'assistant.block' "
            : "user".equals(roleFilter) ? "AND e.type IN ('run.started','run.steered') " : "";
        String sql =
            "SELECT m.session_id,m.sequence,m.text,s.title,e.type,b.sequence AS saved,ab.block_id AS block_id, "
                + "COALESCE((SELECT MAX(u.sequence) FROM events u WHERE u.session_id=m.session_id "
                + "AND u.sequence<=m.sequence AND u.type IN ('run.started','run.steered')),m.sequence) AS anchor "
                + "FROM message_search m JOIN sessions s ON s.id=m.session_id "
                + "JOIN events e ON e.session_id=m.session_id AND e.sequence=m.sequence "
                + "LEFT JOIN message_bookmarks b ON b.session_id=m.session_id AND b.sequence=m.sequence "
                + "LEFT JOIN assistant_blocks ab ON ab.session_id=m.session_id AND ab.sequence=m.sequence "
                + "WHERE (s.parent_session_id IS NULL OR s.parent_session_id='') "
                + (fts ? "AND message_search MATCH ? " : "AND instr(lower(m.text),lower(?))>0 ")
                + (session != null && !session.isBlank() ? "AND m.session_id=? " : "")
                + (!projectFilter.isEmpty() ? "AND s.project_id=? " : "") + roleSql
                + (saved ? "AND b.sequence IS NOT NULL " : "")
                + "ORDER BY e.created_at DESC,m.session_id,m.sequence DESC LIMIT " + FETCH_LIMIT + " OFFSET ?";
        return store.query(sql, statement -> {
            int index = 1;
            statement.setString(index++, fts ? '"' + term.replace("\"", "\"\"") + '"' : term);
            if (session != null && !session.isBlank()) {
                statement.setString(index++, session);
            }
            if (!projectFilter.isEmpty()) {
                statement.setString(index++, projectFilter);
            }
            statement.setInt(index, offset);
        }, rows -> new MessageLibrary.Hit(rows.getString("session_id"), rows.getString("title"),
            rows.getLong("sequence"), rows.getLong("anchor"),
            isAssistantEvent(rows.getString("type")) ? "assistant" : "user", snippet(rows.getString("text"), term),
            rows.getObject("saved") != null, blankToNull(rows.getString("block_id"))), "搜索消息失败");
    }

    /** 没开数据库时从会话事件还原搜索结果，先筛选会话再读取消息。 */
    List<MessageLibrary.Hit> searchMemory(String term, String session, boolean saved, int offset, String roleFilter,
        String projectFilter, Function<String, Set<Long>> bookmarkedSequences) {
        List<MessageLibrary.Hit> all = new ArrayList<>();
        MemoryQuery query = new MemoryQuery(term, term.toLowerCase(Locale.ROOT), saved, roleFilter);
        for (Session item : sessions.list()) {
            if (item.isSide() || (session != null && !session.isBlank() && !session.equals(item.id()))) {
                continue;
            }
            if (!projectFilter.isEmpty() && !projectFilter.equals(item.projectId())) {
                continue;
            }
            Set<Long> bookmarks = bookmarkedSequences.apply(item.id());
            List<EventEnvelope> events = sessions.events(item.id());
            // 同一个回复可能修改或撤回过，先挑出最终还能展示的版本。
            Set<Long> winningBlockSequences = indexWinningBlockSequences(events);
            collectSessionHits(item, events, bookmarks, winningBlockSequences, query, all);
        }
        // 合并所有会话的命中后再分页，避免每个会话都跳过一遍前几条。
        return all.stream()
            .sorted(Comparator.comparing(MessageLibrary.Hit::sessionId)
                .thenComparing(Comparator.comparingLong(MessageLibrary.Hit::sequence).reversed()))
            .skip(offset).limit(FETCH_LIMIT).toList();
    }

    /** 补上只在标题等会话信息中命中的结果，正文里已出现的会话不重复列。 */
    List<MessageLibrary.Hit> appendTitleMatches(List<MessageLibrary.Hit> bodyHits, String term, String projectFilter) {
        String lower = term.toLowerCase(Locale.ROOT);
        Set<String> seenSessions = bodyHits.stream().map(MessageLibrary.Hit::sessionId).collect(Collectors.toSet());
        List<MessageLibrary.Hit> merged = new ArrayList<>(bodyHits);
        for (Session item : sessions.list()) {
            if (item.isSide() || seenSessions.contains(item.id())) {
                continue;
            }
            if (!projectFilter.isEmpty() && !projectFilter.equals(item.projectId())) {
                continue;
            }
            if (matchesSessionMeta(item, lower)) {
                // 序号零表示命中的是会话本身，没有具体消息可跳转。
                merged.add(new MessageLibrary.Hit(item.id(), item.title(), 0L, 0L, "session", "标题匹配：" + item.title(),
                    false, null));
            }
        }
        return merged;
    }

    static boolean matchesSessionMeta(Session session, String lowerTerm) {
        String title = session.title() == null ? "" : session.title().toLowerCase(Locale.ROOT);
        String workspace = session.workspace() == null ? "" : session.workspace().toLowerCase(Locale.ROOT);
        return title.contains(lowerTerm) || workspace.contains(lowerTerm);
    }

    /** 一个消息块只让最终生效的文本参与搜索，不能搜出旧草稿。 */
    private static Set<Long> indexWinningBlockSequences(List<EventEnvelope> events) {
        Map<String, EventEnvelope> latestByBlock = new LinkedHashMap<>();
        Set<String> aborted = new HashSet<>();
        for (EventEnvelope event : events) {
            if (!(event.payload() instanceof AssistantBlockEvent block)) {
                continue;
            }
            // 撤回后既要移除已收集的内容，也不能再让后到的消息把它补回来。
            if (block.isAborted()) {
                aborted.add(block.blockId());
                latestByBlock.remove(block.blockId());
                continue;
            }
            if (!block.settled() || aborted.contains(block.blockId()) || block.kind() != AssistantBlockKind.TEXT) {
                continue;
            }
            // 同一块有多个完成版本时按修订号挑最新的。
            EventEnvelope previous = latestByBlock.get(block.blockId());
            if (previous == null || ((AssistantBlockEvent)previous.payload()).revision() < block.revision()) {
                latestByBlock.put(block.blockId(), event);
            }
        }
        Set<Long> winningSequences = new HashSet<>();
        for (EventEnvelope event : latestByBlock.values()) {
            winningSequences.add(event.sequence());
        }
        return winningSequences;
    }

    /** 保留命中消息和这一轮用户输入的两个位置，方便跳转后一起阅读上下文。 */
    private static void collectSessionHits(Session session, List<EventEnvelope> events, Set<Long> bookmarks,
        Set<Long> winningBlockSequences, MemoryQuery query, List<MessageLibrary.Hit> out) {
        long anchor = 0;
        for (EventEnvelope event : events) {
            // 即便当前只搜助手的回复，也得先记下前面的用户输入。
            if (RUN_START_TYPES.contains(event.type())) {
                anchor = event.sequence();
            }
            if (!isSearchableEvent(event, winningBlockSequences)) {
                continue;
            }
            String hitRole = isAssistantEvent(event.type()) ? "assistant" : "user";
            if (!query.getRoleFilter().isEmpty() && !query.getRoleFilter().equals(hitRole)) {
                continue;
            }
            // 角色匹配后再查正文和收藏状态，最后只截取需要展示的片段。
            String content = eventText(event);
            boolean marked = bookmarks.contains(event.sequence());
            if ((query.isSaved() && !marked) || !content.toLowerCase(Locale.ROOT).contains(query.getLowerTerm())) {
                continue;
            }
            String blockId = event.payload() instanceof AssistantBlockEvent block ? block.blockId() : null;
            out.add(new MessageLibrary.Hit(session.id(), session.title(), event.sequence(),
                anchor == 0 ? event.sequence() : anchor, hitRole, snippet(content, query.getTerm()), marked, blockId));
        }
    }

    /** 用户输入按轮次起点查，助手消息只查最后保留下来的版本，免得搜出已撤回的内容。 */
    private static boolean isSearchableEvent(EventEnvelope event, Set<Long> winningBlockSequences) {
        if (RUN_START_TYPES.contains(event.type())) {
            return true;
        }
        return event.payload() instanceof AssistantBlockEvent && winningBlockSequences.contains(event.sequence());
    }

    static boolean isAssistantEvent(String type) {
        return EventType.ASSISTANT_BLOCK.wireName().equals(type);
    }

    /** 用户中途追加的指令也参与搜索，助手一侧取已经写入的文本。 */
    static String eventText(EventEnvelope event) {
        if (event.payload() instanceof RunStarted started) {
            return Copies.text(started.input());
        }
        if (event.payload() instanceof RunSteered steered) {
            return Copies.text(steered.input());
        }
        if (event.payload() instanceof AssistantBlockEvent block) {
            return Copies.text(block.text());
        }
        return "";
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static String clip(String value, int limit) {
        return value.substring(0, Math.min(value.length(), limit));
    }

    /** 从第一个命中位置稍前面开始摘取原文，保留一点上下文帮助辨认消息。 */
    private static String snippet(String value, String term) {
        int at = value.toLowerCase(Locale.ROOT).indexOf(term.toLowerCase(Locale.ROOT));
        int start = Math.max(0, at - SNIPPET_BEFORE_CHARS);
        return (start > 0 ? "…" : "") + clip(value.substring(start), SNIPPET_MAX_CHARS)
            + (value.length() > start + SNIPPET_MAX_CHARS ? "…" : "");
    }
}
