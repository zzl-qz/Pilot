package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class WriteFileToolTest {
    @TempDir
    Path workspace;

    @Test
    void createsNewFileAndOverwritesAfterRead() throws Exception {
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        WriteFileTool tool = new WriteFileTool(paths, SnapshotSink.none(), reads, PostEditDiagnostics.none());

        String created = tool.execute(Map.of("path", "src/App.java", "content", "class App {}\n"));
        assertTrue(created.startsWith("已写入"), created);
        assertEquals("class App {}\n", Files.readString(workspace.resolve("src/App.java")));

        new ReadFileTool(paths, reads).execute(Map.of("path", "src/App.java"));
        String overwritten = tool.execute(Map.of("path", "src/App.java", "content", "class App { int x; }\n"));
        assertTrue(overwritten.contains("整文件覆盖"), overwritten);
        assertEquals("class App { int x; }\n", Files.readString(workspace.resolve("src/App.java")));
    }

    @Test
    void rejectsOverwritingExistingFileWithoutRead() throws Exception {
        Path file = workspace.resolve("existing.txt");
        Files.writeString(file, "keep\n");
        WriteFileTool tool = new WriteFileTool(new PathValidator(workspace), SnapshotSink.none(), new ReadTracker(),
            PostEditDiagnostics.none());

        String denied = tool.execute(Map.of("path", "existing.txt", "content", "replace\n"));

        assertTrue(denied.startsWith("ERROR: 本次运行尚未读取过"), denied);
        assertEquals("keep\n", Files.readString(file));
    }

    @Test
    void rejectsOverwritingAfterExternalChange() throws Exception {
        Path file = workspace.resolve("changed.txt");
        Files.writeString(file, "old\n");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        new ReadFileTool(paths, reads).execute(Map.of("path", "changed.txt"));
        Files.writeString(file, "user edit\n");
        WriteFileTool tool = new WriteFileTool(paths, SnapshotSink.none(), reads, PostEditDiagnostics.none());

        String denied = tool.execute(Map.of("path", "changed.txt", "content", "stale\n"));

        assertTrue(denied.contains("已被外部修改"), denied);
        assertEquals("user edit\n", Files.readString(file));
    }
}
