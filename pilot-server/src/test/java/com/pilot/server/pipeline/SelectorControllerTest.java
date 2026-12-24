package com.pilot.server.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;
import com.pilot.server.pipeline.SelectorController.SaveRequest;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;

class SelectorControllerTest {

    @Test
    void managesSelectorsAndPreviewsMatches(@TempDir Path tempDir) throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("ws"));
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Demo.java"), "class Demo { void call() { System.exit(1); } }\n");

        SelectorStore store = new SelectorStore(new PilotDataDir(tempDir.resolve("data").toString()));
        DeterministicSelectorEngine engine = new DeterministicSelectorEngine();
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        when(toolFactory.resolve(workspace.toString())).thenReturn(workspace);

        assertThrows(IllegalArgumentException.class, () -> new SelectorController(null, engine, toolFactory));
        assertThrows(IllegalArgumentException.class, () -> new SelectorController(store, null, toolFactory));
        assertThrows(IllegalArgumentException.class, () -> new SelectorController(store, engine, null));

        SelectorController controller = new SelectorController(store, engine, toolFactory);
        assertThrows(IllegalArgumentException.class, () -> controller.save(null));

        SelectorDefinition saved = controller.save(new SaveRequest(
            "exit-scan", "1.0.0", "检测 System.exit", SelectorDefinition.KIND_REGEX, "java",
            List.of("src/**"), List.of(), "System\\.exit", null, null, null, "project", workspace.toString()));
        assertEquals("exit-scan", saved.name());
        assertEquals(SelectorDefinition.DEFAULT_CONTEXT_LINES, saved.contextLines());
        assertEquals(SelectorDefinition.DEFAULT_MAX_CANDIDATES, saved.maxCandidates());
        assertTrue(controller.list(workspace.toString()).stream().anyMatch(d -> "exit-scan".equals(d.name())));

        SelectionResult preview = controller.preview("exit-scan", workspace.toString());
        assertEquals(1, preview.candidates().size());
        assertEquals("src/Demo.java", preview.candidates().getFirst().file());

        assertThrows(IllegalArgumentException.class, () -> controller.preview("does-not-exist", workspace.toString()));

        controller.delete("exit-scan", "project", workspace.toString());
        assertFalse(controller.list(workspace.toString()).stream().anyMatch(d -> "exit-scan".equals(d.name())));
    }

    @Test
    void findingParserHandlesEmptyOrNullShardSafely() {
        List<AgenticMapReduceRunner.Finding> fromPlainText = MapReduceFindingParser.parseFindings("发现疑似并发竞争", List.of());
        assertEquals(1, fromPlainText.size());
        assertEquals("", fromPlainText.getFirst().file());
        assertEquals(1, fromPlainText.getFirst().line());

        List<AgenticMapReduceRunner.Finding> fromJson = MapReduceFindingParser.parseFindings(
            "[{\"summary\":\"缺少空值检查\",\"severity\":\"HIGH\"}]", null);
        assertEquals(1, fromJson.size());
        assertEquals("", fromJson.getFirst().file());
        assertEquals(1, fromJson.getFirst().line());
        assertEquals("HIGH", fromJson.getFirst().severity());
    }
}
