package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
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

    @Test
    void preservesGb18030Utf16Utf8BomAndCrLfWhenOverwritingExistingFiles() throws Exception {
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(paths, reads);
        WriteFileTool writer = new WriteFileTool(paths, SnapshotSink.none(), reads, PostEditDiagnostics.none());

        // 1. GB18030 + CRLF
        Charset gb18030 = Charset.forName("GB18030");
        Path gbFile = workspace.resolve("legacy-gb.txt");
        Files.write(gbFile, "旧标题\r\n旧正文\r\n".getBytes(gb18030));
        assertTrue(reader.execute(Map.of("path", "legacy-gb.txt")).contains("旧标题"));
        String gbRes = writer.execute(Map.of("path", "legacy-gb.txt", "content", "新标题\n新正文\n"));
        assertTrue(gbRes.startsWith("已写入"), gbRes);
        assertArrayEquals("新标题\r\n新正文\r\n".getBytes(gb18030), Files.readAllBytes(gbFile));

        // 2. UTF-8 with BOM + CRLF
        Path bomFile = workspace.resolve("with-bom.txt");
        byte[] utf8Bom = new byte[] {(byte)0xEF, (byte)0xBB, (byte)0xBF};
        byte[] body = "line1\r\nline2\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] initialBomBytes = new byte[utf8Bom.length + body.length];
        System.arraycopy(utf8Bom, 0, initialBomBytes, 0, utf8Bom.length);
        System.arraycopy(body, 0, initialBomBytes, utf8Bom.length, body.length);
        Files.write(bomFile, initialBomBytes);
        assertTrue(reader.execute(Map.of("path", "with-bom.txt")).contains("line1"));
        String bomRes = writer.execute(Map.of("path", "with-bom.txt", "content", "alpha\nbeta\n"));
        assertTrue(bomRes.startsWith("已写入"), bomRes);
        byte[] actualBomBytes = Files.readAllBytes(bomFile);
        assertEquals((byte)0xEF, actualBomBytes[0]);
        assertEquals((byte)0xBB, actualBomBytes[1]);
        assertEquals((byte)0xBF, actualBomBytes[2]);
        assertEquals("alpha\r\nbeta\r\n",
            new String(actualBomBytes, 3, actualBomBytes.length - 3, StandardCharsets.UTF_8));

        // 3. UTF-16LE with BOM + CRLF
        Path utf16File = workspace.resolve("win-utf16.txt");
        byte[] leBom = new byte[] {(byte)0xFF, (byte)0xFE};
        byte[] leBody = "你好\r\n世界\r\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] initialLe = new byte[leBom.length + leBody.length];
        System.arraycopy(leBom, 0, initialLe, 0, leBom.length);
        System.arraycopy(leBody, 0, initialLe, leBom.length, leBody.length);
        Files.write(utf16File, initialLe);
        assertTrue(reader.execute(Map.of("path", "win-utf16.txt")).contains("你好"));
        String utf16Res = writer.execute(Map.of("path", "win-utf16.txt", "content", "更新\n完成\n"));
        assertTrue(utf16Res.startsWith("已写入"), utf16Res);
        byte[] actualLe = Files.readAllBytes(utf16File);
        assertEquals((byte)0xFF, actualLe[0]);
        assertEquals((byte)0xFE, actualLe[1]);
        assertEquals("更新\r\n完成\r\n", new String(actualLe, 2, actualLe.length - 2, StandardCharsets.UTF_16LE));
    }
}
