package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class MoveFileToolTest {
    @TempDir
    Path root;

    @Test
    void allowsCaseOnlyRenameAndUpdatesActualFilename() throws Exception {
        Path source = Files.writeString(root.resolve("foo.ts"), "content");
        PathValidator paths = new PathValidator(root);
        ReadTracker reads = new ReadTracker();
        reads.observed(source);
        MoveFileTool tool = new MoveFileTool(paths, SnapshotSink.none(), reads);
        var result = tool.executeResult(Map.of("source", "foo.ts", "destination", "Foo.ts"));
        assertFalse(result.text().startsWith("ERROR:"), result.text());
        Path target = root.resolve("Foo.ts");
        assertTrue(Files.exists(target));
        assertEquals("Foo.ts", target.toRealPath().getFileName().toString());
        assertEquals("content", Files.readString(target));
    }

    @Test
    void rejectsIdenticalPathAndMissingSourceBeforeSameFileCheck() throws Exception {
        Files.writeString(root.resolve("existing.ts"), "keep");
        MoveFileTool tool = new MoveFileTool(new PathValidator(root), SnapshotSink.none(), new ReadTracker());

        var same = tool.executeResult(Map.of("source", "existing.ts", "destination", "existing.ts"));
        assertTrue(same.text().contains("源路径与目标路径相同"), same.text());

        var missing = tool.executeResult(Map.of("source", "missing.ts", "destination", "existing.ts"));
        assertTrue(missing.text().contains("源文件不存在"), missing.text());
    }

    @Test
    void requiresFreshReadForSourceAndOverwrittenDestination() throws Exception {
        Path src = Files.writeString(root.resolve("src.ts"), "v1");
        Path dst = Files.writeString(root.resolve("dst.ts"), "old");
        PathValidator paths = new PathValidator(root);
        ReadTracker reads = new ReadTracker();
        MoveFileTool tool = new MoveFileTool(paths, SnapshotSink.none(), reads);

        String unreadSrc =
            tool.executeResult(Map.of("source", "src.ts", "destination", "dst.ts", "overwrite", true)).text();
        assertTrue(unreadSrc.contains("请先读取源文件"), unreadSrc);

        reads.observed(src);
        String unreadDst =
            tool.executeResult(Map.of("source", "src.ts", "destination", "dst.ts", "overwrite", true)).text();
        assertTrue(unreadDst.contains("覆盖已有目标文件前请先读取"), unreadDst);

        reads.observed(dst);
        Files.writeString(src, "v2-modified-externally");
        String staleSrc =
            tool.executeResult(Map.of("source", "src.ts", "destination", "dst.ts", "overwrite", true)).text();
        assertTrue(staleSrc.contains("已发生外部变更"), staleSrc);

        reads.observed(src);
        String ok = tool.executeResult(Map.of("source", "src.ts", "destination", "dst.ts", "overwrite", true)).text();
        assertFalse(ok.startsWith("ERROR:"), ok);
        assertEquals("v2-modified-externally", Files.readString(dst));
        assertFalse(Files.exists(src));
    }

    @Test
    void allowsNonDestructiveAndBinaryMovesWithoutPriorReadWhileGuardingObservedStaleSource() throws Exception {
        Path dbFile = root.resolve("config/state.mv.db");
        Files.createDirectories(dbFile.getParent());
        Files.write(dbFile, new byte[] {0x48, 0x32, 0x00, 0x01, 0x02, 0x00});
        Path note = Files.writeString(root.resolve("note.txt"), "hello");
        PathValidator paths = new PathValidator(root);
        ReadTracker reads = new ReadTracker();
        MoveFileTool tool = new MoveFileTool(paths, SnapshotSink.none(), reads);

        // 1. 非覆盖移动二进制文件（无法通过 read_file 读取）应直接成功
        String movedDb = tool
            .executeResult(Map.of("source", "config/state.mv.db", "destination", ".tmp/backup/state.mv.db")).text();
        assertFalse(movedDb.startsWith("ERROR:"), movedDb);
        assertTrue(Files.exists(root.resolve(".tmp/backup/state.mv.db")));
        assertFalse(Files.exists(dbFile));

        // 2. 已观察过的源文件若外部变更，非覆盖移动仍需阻止
        reads.observed(note);
        Files.writeString(note, "externally-changed");
        String staleMove = tool.executeResult(Map.of("source", "note.txt", "destination", "note-moved.txt")).text();
        assertTrue(staleMove.contains("已发生外部变更"), staleMove);
        assertTrue(Files.exists(note));
    }
}
