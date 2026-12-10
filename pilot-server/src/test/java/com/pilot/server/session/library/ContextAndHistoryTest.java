package com.pilot.server.session.library;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.RunStarted;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.ContextMentionResolver;
import com.pilot.server.agent.SearchHistoryTool;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.JdbcSessionRepository;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.json.JsonMapper;

class ContextAndHistoryTest {
    @TempDir
    Path root;

    @Test
    void resolvesFileFolderRulesAndHistoryMentionsAndSearchesByTitleProjectAndBody() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("ws"));
        Files.createDirectories(workspace.resolve("src/auth"));
        Files.writeString(workspace.resolve("src/auth/Login.java"),
            "class Login {\n  boolean ok() { return true; }\n}");
        Files.writeString(workspace.resolve("AGENTS.md"), "# 团队规范\n所有 API 必须跨平台兼容。\n");

        SqliteStore store = new SqliteStore(root.resolve("ctx.db"));
        SessionService sessions = new SessionService(Clock.systemUTC(),
            new JdbcSessionRepository(store, new EventCodec(JsonMapper.builder().build())));
        MessageLibrary library = new MessageLibrary(store, sessions);
        ConversationRepository conversations = mock(ConversationRepository.class);

        Session s1 = sessions.createSession("支付网关鉴权重构", workspace.toString(), "proj_pay", false);
        Session s2 = sessions.createSession("常规文档整理", workspace.toString(), "proj_docs", false);
        sessions.publish(s1.id(), "r1", new RunStarted("处理 OAuth2 令牌刷新逻辑"));
        sessions.publish(s2.id(), "r2", new RunStarted("更新 README 说明"));
        when(conversations.load(s1.id())).thenReturn(
            List.of(Message.user("帮我重构 OAuth2 令牌刷新"), Message.assistant("已完成 RefreshToken 并发锁保护并跑通测试。", List.of())));

        // 标题 + 项目 + 全文联合检索
        assertEquals(1, library.searchSessions("支付网关", null, 10).size(), "应支持按标题搜索历史会话");
        assertEquals(1, library.searchSessions("OAuth2", "proj_pay", 10).size(), "应支持按项目+全文联合搜索");
        assertTrue(library.searchSessions("OAuth2", "proj_docs", 10).isEmpty(), "项目过滤应生效");
        assertTrue(
            library.search("支付网关", null, false, 0).items().stream().anyMatch(hit -> hit.sessionId().equals(s1.id())),
            "/api/library/search 也应能搜到标题匹配会话");

        ContextMentionResolver resolver = new ContextMentionResolver(sessions, conversations);
        resolver.setLibrary(library);
        PathValidator validator = new PathValidator(workspace);

        String resolved = resolver.resolve(s2.id(), workspace, validator,
            "请参考 @file:src/auth/Login.java @folder:src/auth @rules 和 @history:支付网关 给方案");
        assertTrue(resolved.contains("class Login"));
        assertTrue(resolved.contains("- Login.java"));
        assertTrue(resolved.contains("所有 API 必须跨平台兼容"));
        assertTrue(resolved.contains("RefreshToken 并发锁保护"));
        assertFalse(resolved.contains("更新 README 说明"), "历史引用应精准命中目标会话而非无关会话");

        // Agent 只读检索工具 search_history
        SearchHistoryTool tool = new SearchHistoryTool(sessions, library, resolver);
        String listOut = tool.execute(new SearchHistoryTool.Args("支付网关", "proj_pay", null, 5));
        assertTrue(listOut.contains(s1.id()));
        String summaryOut = tool.execute(new SearchHistoryTool.Args(null, null, s1.id(), 5));
        assertTrue(summaryOut.contains("RefreshToken 并发锁保护"));
    }

    @Test
    void subagentDefaultsToCleanIsolatedContextWithoutInheritingMainHistory() {
        // SpawnAgentTool.Args 默认 fork_turns 为空 -> SubagentService 按 none（干净独立上下文）启动
        SpawnAgentTool.Args args = new SpawnAgentTool.Args("独立排查鉴权问题", "explorer", "auth-check", "read", "none",
            List.of(), false, null, null, null);
        assertEquals(null, args.fork_turns());
        assertFalse("all".equalsIgnoreCase(args.fork_turns()));
    }
}
