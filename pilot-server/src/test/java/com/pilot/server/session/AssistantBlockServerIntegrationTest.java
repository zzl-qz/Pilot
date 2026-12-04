package com.pilot.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.pilot.core.event.AssistantBlockPreview;
import com.pilot.core.event.AssistantDelta;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.session.SessionService;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.store.AssistantBlockStore;
import com.pilot.server.store.EventCodec;
import com.pilot.server.store.JdbcSessionRepository;
import com.pilot.server.store.SqliteStore;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class AssistantBlockServerIntegrationTest {
    @TempDir
    Path root;

    @Test
    void codecRoundTripsBlockAndPreviewEvents() {
        ObjectMapper mapper = JsonMapper.builder().build();
        EventCodec codec = new EventCodec(mapper);
        AssistantBlockEvent textBlock =
            AssistantBlockEvent.settledText("run_1:0:1", 1, 3, "最终结论", AssistantBlockPhase.FINAL);
        AssistantBlockEvent toolBlock = AssistantBlockEvent.settledTool("run_1:0:2", 2, 2,
            new AssistantBlockToolCall("c1", "read_file", "path=a.java", "ok", "1 | class A {}", "12 ms", null));
        AssistantBlockPreview preview =
            AssistantBlockPreview.textDelta("run_1:0:1", 1, 2, "片段", AssistantBlockPhase.COMMENTARY);

        assertEquals(textBlock, codec.decode("assistant.block", codec.encode(textBlock)));
        assertEquals(toolBlock, codec.decode("assistant.block", codec.encode(toolBlock)));
        assertEquals(preview, codec.decode("assistant.block.preview", codec.encode(preview)));
    }

    @Test
    void materializesSettledBlocksDeduplicatesSearchBookmarksAndCascadesDelete() {
        ObjectMapper mapper = JsonMapper.builder().build();
        SqliteStore store = new SqliteStore(root.resolve("blocks.db"));
        JdbcSessionRepository repo = new JdbcSessionRepository(store, new EventCodec(mapper));
        SessionService sessions = new SessionService(Clock.systemUTC(), repo);
        AssistantBlockStore blockStore = new AssistantBlockStore(store, sessions, mapper);
        MessageLibrary library = new MessageLibrary(store, sessions);

        String sessionId = sessions.createSession("块模型验收").id();
        sessions.publish(sessionId, "r1", new RunStarted("分析块模型架构"));
        // 过程说明块 + 工具块 + 最终正文块 + 双写 assistant.delta
        EventEnvelope comment = sessions.publish(sessionId, "r1",
            AssistantBlockEvent.settledText("r1:0:0", 0, 2, "先检查持久化触发器", AssistantBlockPhase.COMMENTARY));
        sessions.publish(sessionId, "r1", new ToolStarted("c1", "read_file", "path=SqliteStore.java"));
        sessions.publish(sessionId, "r1", new ToolCompleted("c1", "OK", 15));
        sessions.publish(sessionId, "r1", AssistantBlockEvent.settledTool("r1:0:1", 1, 2,
            new AssistantBlockToolCall("c1", "read_file", "path=SqliteStore.java", "ok", "OK", "15 ms", null)));
        EventEnvelope finalBlock = sessions.publish(sessionId, "r1",
            AssistantBlockEvent.settledText("r1:0:2", 2, 3, "块模型唯一锚点已落地完成", AssistantBlockPhase.FINAL));
        // 双写旧 delta（同 runId）：搜索不应重复命中！
        sessions.publish(sessionId, "r1", new AssistantDelta("块模型唯一锚点已落地完成"));
        // 另加一条旧会话风格（无 assistant.block）的运行，验证兼容搜索！
        sessions.publish(sessionId, "r_legacy", new RunStarted("旧会话问题"));
        sessions.publish(sessionId, "r_legacy", new AssistantDelta("旧会话专属关键字命中"));

        List<AssistantBlockStore.StoredBlock> stored = blockStore.findBySession(sessionId);
        assertEquals(3, stored.size());
        assertEquals("r1:0:0", stored.get(0).block().blockId());
        assertEquals(AssistantBlockKind.TOOL, stored.get(1).block().kind());
        assertEquals("r1:0:2", stored.get(2).block().blockId());
        assertTrue(blockStore.findByBlockId(sessionId, "r1:0:2").isPresent());

        // 双写期搜索不重复，且命中携带 blockId
        var hits = library.search("块模型唯一锚点", sessionId, false, 0, "assistant", null).items();
        assertEquals(1, hits.size());
        assertEquals("r1:0:2", hits.getFirst().blockId());
        assertEquals(finalBlock.sequence(), hits.getFirst().sequence());
        assertEquals(1L, hits.getFirst().anchor());

        // 中间过程说明块同样可搜到并定位到块
        var commentHits = library.search("持久化触发器", sessionId, false, 0, "assistant", null).items();
        assertEquals(1, commentHits.size());
        assertEquals("r1:0:0", commentHits.getFirst().blockId());
        assertEquals(comment.sequence(), commentHits.getFirst().sequence());

        // 旧会话 delta-only 仍正常命中且 blockId 为 null
        var legacyHits = library.search("旧会话专属关键字", sessionId, false, 0, "assistant", null).items();
        assertEquals(1, legacyHits.size());
        assertNull(legacyHits.getFirst().blockId());

        // 按 blockId 收藏与删除书签
        var bookmark = library.saveByBlockId(sessionId, "r1:0:2");
        assertEquals("r1:0:2", bookmark.blockId());
        assertEquals(finalBlock.sequence(), bookmark.sequence());
        assertEquals(1, library.bookmarks(sessionId).size());
        assertEquals("r1:0:2", library.bookmarks(sessionId).getFirst().blockId());
        library.deleteByBlockId(sessionId, "r1:0:2");
        assertTrue(library.bookmarks(sessionId).isEmpty());

        // dropEventsFrom 级联清理 assistant_blocks 与搜索索引
        repo.dropEventsFrom(sessionId, finalBlock.sequence());
        assertTrue(blockStore.findByBlockId(sessionId, "r1:0:2").isEmpty());
        assertTrue(library.search("块模型唯一锚点", sessionId, false, 0, "assistant", null).items().isEmpty());
    }

    @Test
    void blockExportRendersOrderedCommentaryToolsAndFinalReply() {
        ObjectMapper mapper = JsonMapper.builder().build();
        SqliteStore store = new SqliteStore(root.resolve("export.db"));
        SessionService sessions =
            new SessionService(Clock.systemUTC(), new JdbcSessionRepository(store, new EventCodec(mapper)));
        var session = sessions.createSession("导出对照");
        String sid = session.id();
        sessions.publish(sid, "r1", new RunStarted("请检查配置"));
        sessions.publish(sid, "r1",
            AssistantBlockEvent.settledText("r1:0:0", 0, 1, "先读取配置文件。", AssistantBlockPhase.COMMENTARY));
        sessions.publish(sid, "r1", new ToolStarted("c1", "read_file", "path=application.yaml"));
        sessions.publish(sid, "r1", new ToolCompleted("c1", "OK", 10));
        sessions.publish(sid, "r1", AssistantBlockEvent.settledTool("r1:0:1", 1, 2,
            new AssistantBlockToolCall("c1", "read_file", "path=application.yaml", "ok", "OK", "10 ms", null)));
        sessions.publish(sid, "r1",
            AssistantBlockEvent.settledText("r1:0:2", 2, 1, "配置正常，无需修改。", AssistantBlockPhase.FINAL));
        sessions.publish(sid, "r1", new RunCompleted("配置正常", List.of(), List.of()));

        String md = SessionExport.markdown(sessions.find(sid).orElseThrow(), List.of(), sessions.events(sid),
            Instant.parse("2026-12-04T01:00:00Z"));
        assertNotNull(md);
        int userPos = md.indexOf("### 你\n\n请检查配置");
        int commentPos = md.indexOf("### Pilot\n\n先读取配置文件。");
        int toolPos = md.indexOf("> 工具调用：read_file path=application.yaml");
        int finalPos = md.indexOf("### Pilot\n\n配置正常，无需修改。");
        assertTrue(userPos > 0 && commentPos > userPos && toolPos > commentPos && finalPos > toolPos, md);
        assertFalse(md.contains("这次会话还没有消息。"));
    }
}
