package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.file.ApplyPatchTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class ToolExecutorEditFailureHintTest {
    @TempDir
    Path workspace;

    @Test
    void patchOnlySelfCorrectionHintNeverSuggestsDeferredEditFileAndTracksUnifiedDiffPaths() throws Exception {
        Files.writeString(workspace.resolve("App.java"), "class App {\n    int v = 1;\n}\n");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(paths, reads));
        registry.register(new ApplyPatchTool(paths, SnapshotSink.none(), reads));
        // 模拟 PATCH_ONLY：edit_file 处于延迟状态，首轮未暴露
        registry.registerDeferred(new EditFileTool(paths, SnapshotSink.none(), reads));

        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true));

        String badUnifiedPatch = """
            --- a/App.java
            +++ b/App.java
            @@ -1,3 +1,3 @@
             class App {
            -    int v = 999;
            +    int v = 2;
             }
            """;

        ToolExecutor.Outcome first =
            executor.execute(new ToolCall("p1", ToolNames.APPLY_PATCH, Map.of("patch", badUnifiedPatch)), ignored -> {
            });
        assertFalse(first.result().contains("[自纠偏提示]"), first.result());

        ToolExecutor.Outcome second =
            executor.execute(new ToolCall("p2", ToolNames.APPLY_PATCH, Map.of("patch", badUnifiedPatch)), ignored -> {
            });
        assertTrue(second.result().contains("[自纠偏提示]"), second.result());
        assertTrue(second.result().contains("read_file") && second.result().contains("apply_patch"), second.result());
        assertFalse(second.result().contains("edit_file"),
            "PATCH_ONLY 模式下 edit_file 未启用，自纠偏提示绝不能诱导模型调用延迟 edit_file 击穿 KV 缓存：" + second.result());
        assertFalse(registry.names().contains(ToolNames.EDIT_FILE), "edit_file 仍应保持未激活状态");

        // read_file 成功后应按 Unified Diff 提取的 App.java 路径清零连错计数
        executor.execute(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "App.java")), ignored -> {
        });
        ToolExecutor.Outcome afterRead =
            executor.execute(new ToolCall("p3", ToolNames.APPLY_PATCH, Map.of("patch", badUnifiedPatch)), ignored -> {
            });
        assertFalse(afterRead.result().contains("[自纠偏提示]"), "read_file 核对后连错计数应清零：" + afterRead.result());
    }

    @Test
    void editAndCreateSelfCorrectionHintSuggestsFocusedEditFile() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "class Demo {\n    int x = 1;\n}\n");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(paths, reads));
        registry.register(new EditFileTool(paths, SnapshotSink.none(), reads));
        registry.register(new ApplyPatchTool(paths, SnapshotSink.none(), reads));

        ToolExecutor executor = new ToolExecutor(registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, args, structured) -> CompletableFuture.completedFuture(true));

        String badPatch = "*** Begin Patch\n*** Update File: Demo.java\n-int x = 99;\n+int x = 2;\n*** End Patch";
        executor.execute(new ToolCall("p1", ToolNames.APPLY_PATCH, Map.of("patch", badPatch)), ignored -> {
        });
        ToolExecutor.Outcome second =
            executor.execute(new ToolCall("p2", ToolNames.APPLY_PATCH, Map.of("patch", badPatch)), ignored -> {
            });
        assertTrue(second.result().contains("[自纠偏提示]") && second.result().contains("聚焦的 edit_file"), second.result());
    }
}
