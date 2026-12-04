package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.block.AssistantBlockPhase;
import com.pilot.core.block.AssistantBlockToolCall;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.AssistantDelta;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.EventStreamLimits;
import com.pilot.core.session.InMemorySessionRepository;
import com.pilot.core.session.PreviewLimits;
import com.pilot.core.session.SessionService;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.store.AssistantBlockStore;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.JdbcSessionRepository;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;

/**
 * {@code pilot-server} 助手消息块对抗性测试：
 * 覆盖乱序 delta/block 的 FTS5 去重、块修订覆盖与作废清理、SQL/FTS 注入防护、
 * 跨会话 IDOR 隔离、混合新旧轮次导出不丢消息、回滚级联清理以及 Codec 向前兼容。
 */
class AssistantBlockServerAdversarialTest {
    @TempDir
    Path tempDir;

    @Test
    void sqliteFtsDeduplicatesWhenDeltaArrivesBeforeBlockAndPrunesSupersededOrAbortedBlocks() {
        SqliteStore store = new SqliteStore(tempDir.resolve("fts-adv.db"));
        ObjectMapper mapper = new ObjectMapper();
        EventCodec codec = new EventCodec(mapper);
        JdbcSessionRepository repo = new JdbcSessionRepository(store, codec);
        try (SessionService sessions =
            new SessionService(Clock.systemUTC(), repo, EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            AssistantBlockStore blockStore = new AssistantBlockStore(store, sessions, mapper);
            MessageLibrary library = new MessageLibrary(store, sessions);

            String sessionId = sessions.createSession("FTS对抗").id();
            String runId = sessions.sendMessage(sessionId, "触发对抗搜索").runId();

            // 攻击 1：assistant.delta 先于 assistant.block 写入（乱序双写）
            sessions.publish(sessionId, runId, new AssistantDelta("唯一锚点文本_ALPHA_999"));
            sessions.publish(sessionId, runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 2, "唯一锚点文本_ALPHA_999", AssistantBlockPhase.FINAL));

            var hits = library.search("唯一锚点文本_ALPHA_999", sessionId, false, 0);
            assertEquals(1, hits.items().size(), "delta 先于 block 入库时 FTS5 不得产生重复命中");
            assertEquals(runId + ":0:0", hits.items().getFirst().blockId());

            // 攻击 2：同一 blockId 被更高 revision 更新，旧文本不得残留命中
            sessions.publish(sessionId, runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 3, "修订后的最终文本_BETA_777", AssistantBlockPhase.FINAL));
            assertEquals(0, library.search("唯一锚点文本_ALPHA_999", sessionId, false, 0).items().size(),
                "被更高 revision 取代的旧文本不得继续命中搜索");
            var revisedHits = library.search("修订后的最终文本_BETA_777", sessionId, false, 0);
            assertEquals(1, revisedHits.items().size());

            // 攻击 3：重放更低 revision 不得回退物化表内容
            sessions.publish(sessionId, runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 1, "过期低版本覆盖攻击", AssistantBlockPhase.FINAL));
            List<AssistantBlockStore.StoredBlock> materialized = blockStore.findByRun(sessionId, runId);
            assertEquals(1, materialized.size());
            assertEquals("修订后的最终文本_BETA_777", materialized.getFirst().block().text(), "低 revision 重放不得覆盖物化表");

            // 攻击 4：块被标记 aborted 后必须从 FTS5 与 assistant_blocks 同步清除
            sessions.publish(sessionId, runId,
                AssistantBlockEvent.aborted(runId + ":0:0", 0, AssistantBlockKind.TEXT, 4));
            assertEquals(0, library.search("修订后的最终文本_BETA_777", sessionId, false, 0).items().size(), "作废块不得继续出现在搜索结果中");
            assertTrue(blockStore.findByRun(sessionId, runId).isEmpty(), "作废块必须从物化表中清除");
            assertTrue(store.quickCheck());
        }
    }

    @Test
    void memoryMessageLibraryMatchesSqliteDeduplicationAndAbortedFiltering() {
        try (SessionService sessions = new SessionService(Clock.systemUTC(), new InMemorySessionRepository(),
            EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            MessageLibrary library = new MessageLibrary((SqliteStore)null, sessions);
            String sessionId = sessions.createSession("内存搜索对抗").id();
            String runId = sessions.sendMessage(sessionId, "查询内存模式").runId();

            sessions.publish(sessionId, runId, new AssistantDelta("内存去重词_MEM_111"));
            sessions.publish(sessionId, runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 2, "内存去重词_MEM_111", AssistantBlockPhase.FINAL));
            assertEquals(1, library.search("内存去重词_MEM_111", sessionId, false, 0).items().size());

            sessions.publish(sessionId, runId,
                AssistantBlockEvent.settledText(runId + ":0:0", 0, 3, "内存修订词_MEM_222", AssistantBlockPhase.FINAL));
            assertEquals(0, library.search("内存去重词_MEM_111", sessionId, false, 0).items().size());
            assertEquals(1, library.search("内存修订词_MEM_222", sessionId, false, 0).items().size());

            sessions.publish(sessionId, runId,
                AssistantBlockEvent.aborted(runId + ":0:0", 0, AssistantBlockKind.TEXT, 4));
            assertEquals(0, library.search("内存修订词_MEM_222", sessionId, false, 0).items().size());
        }
    }

    @Test
    void crossSessionIsolationAndSqlAndFtsInjectionResistanceHoldUnderHostileIdsAndQueries() {
        SqliteStore store = new SqliteStore(tempDir.resolve("sqli-adv.db"));
        ObjectMapper mapper = new ObjectMapper();
        JdbcSessionRepository repo = new JdbcSessionRepository(store, new EventCodec(mapper));
        try (SessionService sessions =
            new SessionService(Clock.systemUTC(), repo, EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            MessageLibrary library = new MessageLibrary(store, sessions);

            String sessionA = sessions.createSession("会话A").id();
            String sessionB = sessions.createSession("会话B").id();
            String runA = sessions.sendMessage(sessionA, "A提问").runId();
            String runB = sessions.sendMessage(sessionB, "B提问").runId();

            String hostileBlockId = "blk' OR 1=1; DROP TABLE assistant_blocks; --";
            sessions.publish(sessionA, runA, AssistantBlockEvent.settledText(hostileBlockId, 0, 1,
                "机密内容_ONLY_SESSION_A", AssistantBlockPhase.FINAL));
            sessions.publish(sessionA, runA,
                AssistantBlockEvent.settledText("shared:0:0", 1, 1, "同名块A正文_SECRET_A", AssistantBlockPhase.FINAL));
            sessions.publish(sessionB, runB,
                AssistantBlockEvent.settledText("shared:0:0", 0, 1, "同名块B正文_PUBLIC_B", AssistantBlockPhase.FINAL));

            // 跨会话 IDOR 防护：B 不能收藏只属于 A 的 blockId
            assertThrows(IllegalArgumentException.class, () -> library.saveByBlockId(sessionB, hostileBlockId));

            // 同名 blockId 在不同会话完全隔离，删除 B 的书签不影响 A
            var bmA = library.saveByBlockId(sessionA, "shared:0:0");
            var bmB = library.saveByBlockId(sessionB, "shared:0:0");
            assertTrue(bmA.preview().contains("SECRET_A"));
            assertTrue(bmB.preview().contains("PUBLIC_B"));
            library.deleteByBlockId(sessionB, "shared:0:0");
            assertEquals(1, library.bookmarks(sessionA).size(), "删除会话 B 的同名块书签不得影响会话 A");
            assertEquals(0, library.bookmarks(sessionB).size());

            // 含 SQL 注入字符的 blockId 可正常安全读写与删除，不破坏表结构
            var hostileBm = library.saveByBlockId(sessionA, hostileBlockId);
            assertEquals(hostileBlockId, hostileBm.blockId());
            library.deleteByBlockId(sessionA, hostileBlockId);

            // 恶意 FTS5 语法字符查询不得抛异常或跨会话泄露
            for (String hostileQuery : List.of("\" OR 1=1 --", "*NEAR/0*", "foo\"bar'baz", "NOT (a OR b)", ";--")) {
                var page = library.search(hostileQuery, sessionB, false, 0);
                assertTrue(page.items().stream().allMatch(h -> sessionB.equals(h.sessionId())));
            }
            assertTrue(store.quickCheck());
        }
    }

    @Test
    void mixedEraSessionExportPreservesLegacyRunsInterleavedBlocksAndRedactsSecrets() {
        SqliteStore store = new SqliteStore(tempDir.resolve("export-adv.db"));
        ObjectMapper mapper = new ObjectMapper();
        JdbcSessionRepository repo = new JdbcSessionRepository(store, new EventCodec(mapper));
        try (SessionService sessions =
            new SessionService(Clock.systemUTC(), repo, EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            var session = sessions.createSession("混合时代导出");
            String sid = session.id();

            // 第 1 轮：升级前旧轮次（只有 assistant.delta，没有任何 assistant.block）
            String run1 = sessions.sendMessage(sid, "旧轮提问").runId();
            sessions.publish(sid, run1, new AssistantDelta("旧轮历史答复_LEGACY_RUN1"));
            sessions.publish(sid, run1, new RunCompleted("done1", List.of(), List.of()));

            // 第 2 轮：升级后块轮次（含过程说明、主工具、子代理工具、作废草稿和敏感密钥）
            String run2 = sessions.sendMessage(sid, "新轮提问").runId();
            sessions.publish(sid, run2,
                AssistantBlockEvent.settledText(run2 + ":0:0", 0, 1, "先检查配置。", AssistantBlockPhase.COMMENTARY));
            sessions.publish(sid, run2, AssistantBlockEvent.settledTool(run2 + ":0:1", 1, 1,
                new AssistantBlockToolCall("c1", "read_file", "config.yml", "ok", "ok", "2 ms", null)));
            sessions.publish(sid, run2, AssistantBlockEvent.settledTool(run2 + ":0:2", 2, 1,
                new AssistantBlockToolCall("c_sub", "sub_tool", "sub", "ok", "ok", "1 ms", "agent-1")));
            sessions.publish(sid, run2, AssistantBlockEvent.aborted(run2 + ":0:3", 3, AssistantBlockKind.TEXT, 2));
            sessions.publish(sid, run2, AssistantBlockEvent.settledText(run2 + ":1:3", 3, 1,
                "新轮结论，密钥 sk-proj-abcdef1234567890 不应泄露。", AssistantBlockPhase.FINAL));
            sessions.publish(sid, run2, new RunCompleted("done2", List.of(), List.of()));

            // 第 3 轮：灰度关闭开关后的旧模式轮次
            String run3 = sessions.sendMessage(sid, "回退轮提问").runId();
            sessions.publish(sid, run3, new ToolStarted("c3", "grep", "needle"));
            sessions.publish(sid, run3, new ToolCompleted("c3", "matched", 3));
            sessions.publish(sid, run3, new AssistantDelta("回退轮答复_LEGACY_RUN3"));

            String md = SessionExport.markdown(session, List.of(), sessions.events(sid), Instant.now());
            assertTrue(md.contains("旧轮历史答复_LEGACY_RUN1"), "混合会话导出不得丢失升级前的旧轮次正文");
            assertTrue(md.contains("先检查配置。"), "应保留块轮次过程说明");
            assertTrue(md.contains("> 工具调用：read_file config.yml"), "应保留主工具调用摘要");
            assertFalse(md.contains("sub_tool"), "主对话导出应跳过子智能体内部工具以与前端一致");
            assertTrue(md.contains("新轮结论"), "应保留块轮次最终结论");
            assertFalse(md.contains("sk-proj-abcdef1234567890"), "导出必须脱敏密钥");
            assertTrue(md.contains("回退轮答复_LEGACY_RUN3"), "灰度关闭后的旧模式轮次也不得丢失");
        }
    }

    @Test
    void rollbackDropEventsCascadesAcrossBlocksSearchAndBookmarksAndCodecHandlesUnknownFields() {
        SqliteStore store = new SqliteStore(tempDir.resolve("cascade-adv.db"));
        ObjectMapper mapper = new ObjectMapper();
        EventCodec codec = new EventCodec(mapper);
        JdbcSessionRepository repo = new JdbcSessionRepository(store, codec);
        try (SessionService sessions =
            new SessionService(Clock.systemUTC(), repo, EventStreamLimits.defaults(), PreviewLimits.defaults())) {
            AssistantBlockStore blockStore = new AssistantBlockStore(store, sessions, mapper);
            MessageLibrary library = new MessageLibrary(store, sessions);

            String sid = sessions.createSession("回滚级联").id();
            String run1 = sessions.sendMessage(sid, "保留轮").runId();
            sessions.publish(sid, run1,
                AssistantBlockEvent.settledText(run1 + ":0:0", 0, 1, "保留内容_KEEP_100", AssistantBlockPhase.FINAL));

            String run2 = sessions.sendMessage(sid, "将被回滚轮").runId();
            var rollbackStart = sessions.events(sid).getLast().sequence();
            sessions.publish(sid, run2,
                AssistantBlockEvent.settledText(run2 + ":0:0", 0, 1, "回滚内容_DROP_200", AssistantBlockPhase.FINAL));
            library.saveByBlockId(sid, run2 + ":0:0");
            assertEquals(1, library.bookmarks(sid).size());

            // 回滚第二轮所有事件
            repo.dropEventsFrom(sid, rollbackStart);
            assertTrue(blockStore.findByRun(sid, run2).isEmpty(), "回滚后物化块必须级联删除");
            assertEquals(0, library.bookmarks(sid).size(), "回滚后书签必须级联删除");
            assertEquals(0, library.search("回滚内容_DROP_200", sid, false, 0).items().size(), "回滚后 FTS 索引必须级联删除");
            assertEquals(1, library.search("保留内容_KEEP_100", sid, false, 0).items().size(), "保留轮次不受影响");
        }

        // Codec 向前兼容：忽略未知扩展字段，拒绝损坏 JSON
        String futurePayload =
            """
                {"blockId":"r:0:0","ordinal":0,"kind":"text","revision":2,"text":"hello","settled":true,"phase":"final","futureField":"ignored","nested":{"x":1}}
                """;
        var decoded = codec.decode("assistant.block", futurePayload);
        assertTrue(decoded instanceof AssistantBlockEvent);
        assertEquals("hello", ((AssistantBlockEvent)decoded).text());
        assertThrows(RuntimeException.class, () -> codec.decode("assistant.block", "{broken json"));
    }
}
