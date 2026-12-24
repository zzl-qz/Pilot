package com.pilot.server.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.message.ToolNames;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.library.MessageLibrary;

/**
 * {@code search_history} 工具：按标题、项目或消息全文搜索历史对话，并读取指定历史会话的精炼摘要。
 */
@ToolMeta(name = ToolNames.SEARCH_HISTORY, readOnly = true, parallelSafe = true)
public class SearchHistoryTool extends BoundTool.ParallelReadOnly<SearchHistoryTool.Args> {

    private static final int DEFAULT_LIMIT = 10; // 默认返回条数
    private static final int MAX_LIMIT = 25; // 单次查询返回条数硬上限

    public record Args(@Param(desc = "搜索关键词（匹配历史对话标题、项目路径与消息全文）", required = false) String query,
        @Param(desc = "可选：按项目 ID 过滤", required = false) String project_id,
        @Param(desc = "可选：直接查看指定历史会话 ID 的精炼摘要", required = false) String session_id,
        @Param(desc = "返回条数上限（默认 10，最大 25）", required = false) Integer limit) {
    }

    private final SessionService sessions; // 会话列表与单会话查询服务
    private final MessageLibrary library; // 历史消息全文检索库
    private final ContextMentionResolver resolver; // 历史会话摘要格式化器

    public SearchHistoryTool(SessionService sessions, MessageLibrary library, ContextMentionResolver resolver) {
        super(Args.class);
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.library = Checks.isNotNull(library, "library 不能为空");
        this.resolver = Checks.isNotNull(resolver, "resolver 不能为空");
    }

    /** 传了会话编号就直接看指定对话，按关键词搜时同时展示会话和命中原文。 */
    @Override
    public String execute(Args args) {
        if (args == null) {
            return "ERROR: 请提供 query 或 session_id";
        }
        // 1. 指定 session_id 时直接返回该历史会话的精炼摘要
        if (args.session_id() != null && !args.session_id().isBlank()) {
            Session found = sessions.find(args.session_id().strip()).orElse(null);
            if (found == null) {
                return "ERROR: 未找到历史对话：" + args.session_id();
            }
            return resolver.formatSessionSummary(found);
        }

        // 2. 按关键词检索消息全文与会话标题/工作区路径
        String query = args.query() == null ? "" : args.query().strip();
        int max = args.limit() == null || args.limit() <= 0 ? DEFAULT_LIMIT : Math.min(args.limit(), MAX_LIMIT);
        MessageLibrary.Page hits = query.isBlank() ? new MessageLibrary.Page(List.of(), false, 0)
            : library.search(query, null, false, 0, null, args.project_id());
        List<Session> matched = query.isBlank() ? library.searchSessions("", args.project_id(), max)
            : resolveMatchedSessions(query, args.project_id(), hits.items(), max);
        if (matched.isEmpty() && hits.items().isEmpty()) {
            return "未找到匹配的历史对话或消息记录。";
        }

        // 3. 拼装会话列表与匹配片段展示
        return renderSearchResult(matched, hits.items(), max);
    }

    /** 会话列表帮用户定位对话，片段再说明具体是哪句话匹配上了。 */
    private String renderSearchResult(List<Session> matched, List<MessageLibrary.Hit> hitItems, int max) {
        StringBuilder out = new StringBuilder("## 历史对话搜索结果\n");
        appendMatchedSessions(out, matched);
        if (hitItems.isEmpty()) return out.toString().strip();
        out.append("\n### 匹配内容片段（前 ").append(Math.min(max, hitItems.size())).append(" 条）\n");
        for (MessageLibrary.Hit hit : hitItems.stream().limit(max).toList()) {
            out.append("- `").append(hit.sessionId()).append("`《").append(hit.title()).append("》[")
                .append(hit.role()).append("]：").append(hit.text().replace('\n', ' ')).append('\n');
        }
        return out.toString().strip();
    }

    private static void appendMatchedSessions(StringBuilder out, List<Session> matched) {
        if (matched.isEmpty()) return;
        out.append("\n### 匹配会话（").append(matched.size()).append(" 条）\n");
        for (Session item : matched) {
            out.append("- `").append(item.id()).append("` 《").append(item.title()).append("》");
            if (item.projectId() != null && !item.projectId().isBlank()) {
                out.append(" [project=").append(item.projectId()).append(']');
            }
            out.append('\n');
        }
    }

    /** 复用单次 FTS5 命中与会话标题匹配，避免重复执行两次全文检索。 */
    private List<Session> resolveMatchedSessions(String query, String projectId, List<MessageLibrary.Hit> hits,
        int max) {
        Map<String, Session> byId = new LinkedHashMap<>();
        String needle = query.toLowerCase(Locale.ROOT);
        // 优先展示标题或工作区直接匹配的会话，仍需遵守用户选的项目范围。
        for (Session item : sessions.list()) {
            if (projectId != null && !projectId.isBlank() && !projectId.equals(item.projectId())) {
                continue;
            }
            String title = item.title() == null ? "" : item.title().toLowerCase(Locale.ROOT);
            String ws = item.workspace() == null ? "" : item.workspace().toLowerCase(Locale.ROOT);
            if (title.contains(needle) || ws.contains(needle)) {
                byId.putIfAbsent(item.id(), item);
            }
        }
        // 再从正文命中的消息补足名额，哪怕命中多条也只列一次该会话。
        for (MessageLibrary.Hit hit : hits) {
            if (byId.size() >= max) {
                break;
            }
            sessions.find(hit.sessionId()).ifPresent(found -> byId.putIfAbsent(found.id(), found));
        }
        return byId.values().stream().limit(max).toList();
    }
}
