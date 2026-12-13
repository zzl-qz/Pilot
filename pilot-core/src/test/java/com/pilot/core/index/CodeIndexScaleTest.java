package com.pilot.core.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 大仓库缩比场景：数百文件首次建索引、二次增量、改一个文件、删一个文件，符号仍可查。 */
class CodeIndexScaleTest {
    @TempDir
    Path workspace;

    @Test
    void indexesHundredsOfFilesAndRefreshesIncrementally() throws Exception {
        int files = 300;
        for (int index = 0; index < files; index++) {
            Path directory = Files.createDirectories(workspace.resolve("pkg" + (index % 10)));
            String name = "Type" + index;
            Files.writeString(directory.resolve(name + ".java"), "package pkg" + (index % 10) + ";\n" + "public class "
                + name + " {\n  public int value() { return " + index + "; }\n}\n");
        }

        CodeIndex index = new CodeIndex(workspace);
        long started = System.nanoTime();
        assertEquals(files, index.refreshWorkspace());
        long firstRefreshMs = (System.nanoTime() - started) / 1_000_000;
        assertEquals(files, index.countIndexedFiles());

        long incrementalStart = System.nanoTime();
        assertEquals(0, index.refreshWorkspace(), "内容没变时不应重新解析");
        long incrementalMs = (System.nanoTime() - incrementalStart) / 1_000_000;

        Files.writeString(workspace.resolve("pkg2/Type42.java"), "package pkg2;\npublic class Type42 {\n"
            + "  public int value() { return 42; }\n  public int extra() { return 1; }\n}\n");
        assertEquals(1, index.refreshWorkspace(), "只改一个文件时只应更新一个");

        Files.delete(workspace.resolve("pkg3/Type73.java"));
        index.refreshWorkspace();
        assertEquals(files - 1, index.countIndexedFiles(), "删除的文件要移出索引");
        assertFalse(
            index.findDefinitions("Type73").stream().anyMatch(entry -> entry.relativePath().contains("Type73")));

        long lookupStart = System.nanoTime();
        assertTrue(index.findDefinitions("Type42").stream().anyMatch(entry -> entry.relativePath().contains("Type42")));
        long lookupMicros = (System.nanoTime() - lookupStart) / 1_000;
        System.out.printf("CodeIndex scale: files=%d firstRefresh=%dms incremental=%dms lookup=%dus%n", files,
            firstRefreshMs, incrementalMs, lookupMicros);
    }
}
