package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.code.LspPool;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.LspPoolConfiguration;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.tool.WorkspaceToolFactory;

import tools.jackson.databind.json.JsonMapper;

class LspPoolOwnershipTest {
    @TempDir
    Path workspace;

    @Test
    void sharedBeanSurvivesConsumerCloseAndReleasesTransientRegistries() throws Exception {
        Files.createDirectories(workspace.resolve("wt"));
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        try (LspPool sharedPool = new LspPoolConfiguration().lspPool()) {
            WorkspaceToolFactory factory = new WorkspaceToolFactory(properties,
                new WebSearchProperties(false, "", "", ""), SnapshotSink.none(), JsonMapper.builder().build());
            factory.setLspPool(sharedPool);
            try (IdeIntelligenceService intelligence = new IdeIntelligenceService(sharedPool);
                 IdeLspService lspService = new IdeLspService(sharedPool)) {
                assertSame(sharedPool, intelligence.lspPool());
                try (ToolRegistry transientTools = factory.uncachedRegistryFor(workspace.resolve("wt").toString(),
                    List.of())) {
                    assertEquals(1, sharedPool.countTransientManagers());
                }
                assertEquals(0, sharedPool.countTransientManagers(), "关闭临时工具表应立即回收瞬态 LspManager");
            }
            factory.closeWebClient();
            // 非持有方关闭后，共享 LspPool 仍保持开放可用
            sharedPool.acquireCachedManager(workspace);
            assertEquals(1, sharedPool.countCachedManagers());
        }
    }
}
