package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelResponse;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@link GoalExecutionPolicy} 拆分协作者与构造参数守卫的补充单元测试。
 */
class GoalExecutionSupportTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectsNullRequiredDependenciesWithChineseIllegalArgumentMessage() {
        JsonMapper mapper = JsonMapper.builder().build();
        TaskControlService tasks = new TaskControlService(mapper, new PilotDataDir(tempDir.resolve("data").toString()));

        IllegalArgumentException controllerErr =
            assertThrows(IllegalArgumentException.class, () -> new E2eReportController(null));
        assertTrue(controllerErr.getMessage().contains("sessions"));

        IllegalArgumentException modelErr = assertThrows(IllegalArgumentException.class,
            () -> new GoalExecutionPolicy(null, mapper, tasks, "s1", tempDir, () -> false));
        assertTrue(modelErr.getMessage().contains("model"));

        IllegalArgumentException rootErr = assertThrows(IllegalArgumentException.class,
            () -> new GoalExecutionPolicy((msgs, tools) -> new ModelResponse("ok", List.of()), mapper, tasks, "s1",
                null, () -> false));
        assertTrue(rootErr.getMessage().contains("root"));
    }

    @Test
    void workspaceTrackerFiltersRestoredPathsAndIgnoresBlankEntries() throws Exception {
        Path src = tempDir.resolve("App.java");
        Files.writeString(src, "class App {}");
        GoalExecutionWorkspaceTracker tracker = new GoalExecutionWorkspaceTracker(tempDir, null);
        String baseline = tracker.sourceVersion();

        tracker.addChangedPaths(List.of("App.java", "   ", ""));
        String modified = tracker.sourceVersion();
        assertNotEquals(baseline, modified);
        assertEquals(List.of("App.java"), tracker.snapshotChangedPaths());

        tracker.setRestoredPaths(() -> Set.of("App.java"));
        assertEquals(baseline, tracker.sourceVersion(), "写前快照净零还原路径不应推进源码版本指纹");
    }

    @Test
    void revertGuardEscalatesGuidanceAndStopsAtThirdCycle() {
        GoalExecutionRevertGuard guard = new GoalExecutionRevertGuard();
        guard.ensureBaseline("v0");
        ToolCall editCall = new ToolCall("c1", ToolNames.EDIT_FILE, Map.of("path", "src/Main.java"));
        ToolExecutor.Outcome editOutcome = new ToolExecutor.Outcome(ToolNames.EDIT_FILE, "ok", "src/Main.java", null);
        ToolCall revertCall = new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "git checkout -- ."));
        ToolExecutor.Outcome revertOutcome = new ToolExecutor.Outcome(ToolNames.RUN_COMMAND, "ok", null, null);

        guard.track("ses", editCall, editOutcome, "src/Main.java", "", "v0", "v1", List.of(), false);
        guard.track("ses", revertCall, revertOutcome, ".", "git checkout -- .", "v1", "v0", List.of(), false);
        GoalExecutionRevertGuard.GuidanceResult first = guard.consumeGuidance();
        assertNotNull(first.getGuidance());
        assertNull(first.getStopReason());

        guard.track("ses", editCall, editOutcome, "src/Main.java", "", "v0", "v2", List.of(), false);
        guard.track("ses", revertCall, revertOutcome, ".", "git checkout -- .", "v2", "v0", List.of(), false);
        GoalExecutionRevertGuard.GuidanceResult second = guard.consumeGuidance();
        assertTrue(second.getGuidance().contains("第 2 次"));
        assertNull(second.getStopReason());

        guard.track("ses", editCall, editOutcome, "src/Main.java", "", "v0", "v3", List.of(), false);
        guard.track("ses", revertCall, revertOutcome, ".", "git checkout -- .", "v3", "v0", List.of(), false);
        GoalExecutionRevertGuard.GuidanceResult third = guard.consumeGuidance();
        assertNull(third.getGuidance());
        assertNotNull(third.getStopReason());
        assertTrue(third.getStopReason().contains("连续 3 次"));
    }
}
