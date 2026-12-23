package com.pilot.server.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.memory.MemoryType;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.workspace.WorkspaceService;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class MemorySearchRankerTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    @Test
    void tokenizesMixedCjkAndAsciiWhileFilteringStopwordsAndFillers() {
        assertTrue(MemorySearchRanker.tokenizeQuery(null).isEmpty());
        assertTrue(MemorySearchRanker.tokenizeQuery("   ").isEmpty());
        assertTrue(MemorySearchRanker.tokenizeQuery("the and for fix bug 请帮 一下 修复 问题").isEmpty());

        List<String> tokens = MemorySearchRanker.tokenizeQuery("修复 Prompt-Cache 前缀缓存策略");
        assertTrue(tokens.contains("prompt-cache"));
        assertTrue(tokens.contains("前缀"));
        assertTrue(tokens.contains("缓存"));
        assertTrue(tokens.contains("策略"));
        assertFalse(tokens.contains("修复"));
    }

    @Test
    void computesRecencyDecayRetentionScoreAndClippedText() {
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        assertEquals(0, MemorySearchRanker.recencyAdjustment(null, now));
        assertEquals(3, MemorySearchRanker.recencyAdjustment(now.minus(Duration.ofDays(7)), now));
        assertEquals(1, MemorySearchRanker.recencyAdjustment(now.minus(Duration.ofDays(30)), now));
        assertEquals(-2, MemorySearchRanker.recencyAdjustment(now.minus(Duration.ofDays(90)), now));
        assertEquals(-5, MemorySearchRanker.recencyAdjustment(now.minus(Duration.ofDays(91)), now));

        MemoryIndexStore.EpisodicMemory finding = new MemoryIndexStore.EpisodicMemory("id1", "p1", "s1",
            MemoryIndexStore.TYPE_FINDING, "t", "c", List.of(), 1, now);
        MemoryIndexStore.EpisodicMemory pitfall = new MemoryIndexStore.EpisodicMemory("id2", "p1", "s1",
            MemoryIndexStore.TYPE_PITFALL, "t", "c", List.of(), 10, now);
        assertEquals(3, MemorySearchRanker.retentionScore(finding, now));
        assertEquals(9, MemorySearchRanker.retentionScore(pitfall, now));

        assertEquals("", MemorySearchRanker.clip(null, 10));
        assertEquals("a b c", MemorySearchRanker.clip("  a \n\t b   c  ", 10));
        assertEquals("abcde…", MemorySearchRanker.clip("abcdefgh", 5));
    }

    @Test
    void shortCircuitsStopwordQueriesAndCombinesEpisodicWithMarkdownHits() throws Exception {
        AtomicBoolean loaderCalled = new AtomicBoolean(false);
        List<MemoryIndexStore.MemoryHit> empty = MemorySearchRanker.search(() -> {
            loaderCalled.set(true);
            return List.of();
        }, null, null, "the and for fix bug 请帮 修复 问题", 5, Instant.parse("2026-12-20T00:00:00Z"));
        assertTrue(empty.isEmpty());
        assertFalse(loaderCalled.get(), "全停用词查询应短路，不得触发存储读取");

        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        MemoryStore markdownStore = new MemoryStore(tempDir.resolve("md"));
        markdownStore.saveEntry(workspace, MemoryStore.SCOPE_PROJECT, null, MemoryType.PROJECT, "税率配置",
            "订单结算税率使用 BigDecimal HALF_UP", "统一精度");

        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        MemoryIndexStore.EpisodicMemory episodic = new MemoryIndexStore.EpisodicMemory("ep1",
            MemoryStore.projectKey(workspace), "s1", MemoryIndexStore.TYPE_DECISION, "订单税率规则",
            "BigDecimal HALF_UP 舍入", List.of("tax"), 2, now);

        List<MemoryIndexStore.MemoryHit> hits =
            MemorySearchRanker.search(() -> List.of(episodic), workspace, markdownStore, "BigDecimal HALF_UP", 0, now);
        assertEquals(2, hits.size());
        assertTrue(hits.stream().anyMatch(h -> "episodic".equals(h.source())));
        assertTrue(hits.stream().anyMatch(h -> "markdown:project".equals(h.source())));
    }

    @Test
    void validatesRequiredArgumentsWithChecks() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("checks-ws"));
        PilotDataDir dataDir = new PilotDataDir(tempDir.resolve("checks-data").toString());
        WorkspaceService workspaces = new WorkspaceService();
        AgentProperties props =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 20, null, null, 30, 1, null, null);
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("checks.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, JSON);
        MemoryService memoryService = new MemoryService(dataDir, workspaces, props);
        WorkflowSkillSynthesizer synthesizer = new WorkflowSkillSynthesizer(indexStore);

        assertThrows(IllegalArgumentException.class, () -> new MemoryIndexStore(null, JSON));
        assertThrows(IllegalArgumentException.class, () -> new MemoryIndexStore(autoStore, null));
        assertThrows(IllegalArgumentException.class, () -> indexStore.upsertWorkflow(workspace, null));
        assertThrows(IllegalArgumentException.class, () -> indexStore.markWorkflowSkill(null, "a/SKILL.md"));
        assertThrows(IllegalArgumentException.class, () -> indexStore.deleteMemory(workspace, "  "));

        assertThrows(IllegalArgumentException.class, () -> new MemoryService(null, workspaces, props));
        assertThrows(IllegalArgumentException.class, () -> new MemoryService(dataDir, null, props));
        assertThrows(IllegalArgumentException.class, () -> new MemoryService(dataDir, workspaces, null));

        assertThrows(IllegalArgumentException.class, () -> new MemoryController(null));
        assertThrows(IllegalArgumentException.class, () -> new SearchMemoryTool(null, workspace));
        assertThrows(IllegalArgumentException.class, () -> new SearchMemoryTool(memoryService, null));
        assertThrows(IllegalArgumentException.class, () -> new WorkflowSkillSynthesizer(null));
        assertThrows(IllegalArgumentException.class, () -> new SessionMemoryDistiller(null, synthesizer));
        assertThrows(IllegalArgumentException.class, () -> new SessionMemoryDistiller(indexStore, null));
    }
}
