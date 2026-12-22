package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class ExactEditTolerantAndFileOpsTest {

    @Test
    void tolerantTrailingWhitespaceAndRelativeIndentReindentsReplacementSafely() {
        String source = """
            public class Demo {
                void run() {
                    int a = 1;  \s
                    if (a > 0) {
                        System.out.println(a);
                    }
                }
            }
            """;

        // 1. 忽略行尾空白唯一命中（带换行，不会退化成精确子串匹配）
        ExactEditBatch.Applied trailing = ExactEditBatch.apply(source,
            List.of(new ExactEditBatch.Edit("        int a = 1;\n", "        int a = 2;\n")));
        assertEquals(1, trailing.tolerantMatches());
        assertTrue(trailing.content().contains("        int a = 2;\n"));

        // 2. 整体缩进少 4 格仍唯一命中，且 new_string 按原文件缩进自动重排
        ExactEditBatch.Applied reindented = ExactEditBatch.apply(source,
            List.of(new ExactEditBatch.Edit("    if (a > 0) {\n        System.out.println(a);\n    }",
                "    if (a >= 0) {\n        System.out.println(a + 1);\n        return;\n    }")));
        assertEquals(1, reindented.tolerantMatches());
        assertTrue(reindented.content().contains(
            "        if (a >= 0) {\n            System.out.println(a + 1);\n            return;\n        }\n"));
    }

    @Test
    void tolerantMatchStillRejectsAmbiguousMultiHitBlocks() {
        String duplicated = """
            class Dup {
                void one() {
                    step();
                }
                void two() {
                    step();
                }
            }
            """;
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> ExactEditBatch.apply(duplicated, List.of(new ExactEditBatch.Edit("  step();\n", "  next();\n"))));
        assertTrue(ex.getMessage().contains("匹配到多处"));
    }

    @Test
    void tolerantMatchPreservesCrlfAndUtf8Bom() {
        String original = "\uFEFFclass A {\r\n    int x = 1;  \r\n}\r\n";
        ExactEditBatch.Applied applied =
            ExactEditBatch.apply(original, List.of(new ExactEditBatch.Edit("  int x = 1;\n", "  int x = 42;\n")));
        assertEquals("\uFEFFclass A {\r\n    int x = 42;\r\n}\r\n", applied.content());
    }

    @Test
    void deleteFileEnforcesReadGuardSnapshotsAndSafetyBoundaries(@TempDir Path root) throws Exception {
        Path file = root.resolve("old.txt");
        Files.writeString(file, "legacy", StandardCharsets.UTF_8);
        Path dir = root.resolve("sub");
        Files.createDirectories(dir);

        PathValidator paths = new PathValidator(root);
        ReadTracker reads = new ReadTracker();
        List<Path> snapshotted = new ArrayList<>();
        SnapshotSink snapshots = snapshotted::add;
        DeleteFileTool deleteTool = new DeleteFileTool(paths, snapshots, reads);

        // 未先 read_file 拒绝删除
        assertTrue(deleteTool.execute(Map.of("path", "old.txt")).startsWith("ERROR: 本次运行尚未读取过"));
        assertTrue(Files.exists(file));

        // 拒绝目录与越界路径
        assertTrue(deleteTool.execute(Map.of("path", "sub")).contains("仅支持删除普通文件"));
        assertTrue(deleteTool.execute(Map.of("path", "../escape.txt")).startsWith("ERROR:"));

        // 读取后正常删除，并写入快照
        reads.observed(paths.resolve("old.txt"));
        ToolResult ok = deleteTool.executeResult(Map.of("path", "old.txt"));
        assertFalse(ok.text().startsWith("ERROR:"));
        assertFalse(Files.exists(file));
        assertEquals(List.of("old.txt"), ok.changedPaths());
        assertEquals(List.of(paths.resolve("old.txt").normalize()), snapshotted.stream().map(Path::normalize).toList());

        // 非文本/运行态产物（.png / .pid / .lock / .tmp）无需先 read_file 即可直接删除
        Path png = root.resolve("shot.png");
        Path pid = root.resolve("server.pid");
        Path lock = root.resolve("app.lock");
        Path tmp = root.resolve("cache.tmp");
        Files.write(png, new byte[] {(byte)0x89, 'P', 'N', 'G', 0, 1});
        Files.writeString(pid, "999999", StandardCharsets.UTF_8);
        Files.writeString(lock, "locked", StandardCharsets.UTF_8);
        Files.writeString(tmp, "scratch", StandardCharsets.UTF_8);
        for (String artifact : List.of("shot.png", "server.pid", "app.lock", "cache.tmp")) {
            ToolResult removed = deleteTool.executeResult(Map.of("path", artifact));
            assertFalse(removed.text().startsWith("ERROR:"), artifact + " 应允许免 read_file 删除: " + removed.text());
            assertFalse(Files.exists(root.resolve(artifact)));
        }
    }

    @Test
    void trimmedLineFallbackMatchesUniqueBlockRejectsPlaceholdersAndReturnsTenLineContext() {
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            big.append("    int line").append(i).append(" = ").append(i).append(";\n");
        }
        String source = big.toString();

        // 1. 逐行忽略首尾空白（内部相对缩进有差异但唯一命中）自动对齐替换
        ExactEditBatch.Applied trimmed =
            ExactEditBatch.apply(source, List.of(new ExactEditBatch.Edit("int line15 = 15;\n        int line16 = 16;\n",
                "int line15 = 150;\nint line16 = 160;\n")), "Demo.java");
        assertEquals(1, trimmed.tolerantMatches());
        assertTrue(trimmed.content().contains("    int line15 = 150;\n    int line16 = 160;\n"), trimmed.content());

        // Python 缩进敏感文件禁用逐行 strip 兜底
        assertThrows(IllegalArgumentException.class,
            () -> ExactEditBatch.apply("def f():\n    if ok:\n        return 1\n",
                List.of(new ExactEditBatch.Edit("if ok:\nreturn 1\n", "if ok:\n    return 2\n")), "app.py"));

        // 2. 失配时返回 ±10 行带行号片段
        IllegalArgumentException mismatch =
            assertThrows(IllegalArgumentException.class, () -> ExactEditBatch.apply(source,
                List.of(new ExactEditBatch.Edit("    int line15 = 999;\n    int line16 = 16;\n", "x\n")), "Demo.java"));
        assertTrue(mismatch.getMessage().contains("5:     int line5 = 5;"), mismatch.getMessage());
        assertTrue(mismatch.getMessage().contains("25:     int line25 = 25;"), mismatch.getMessage());

        // 3. 拒绝懒惰省略占位注释
        IllegalArgumentException lazy = assertThrows(IllegalArgumentException.class, () -> ExactEditBatch.apply(source,
            List.of(new ExactEditBatch.Edit("    int line15 = 15;\n", "    // ... rest of code ...\n")), "Demo.java"));
        assertTrue(lazy.getMessage().contains("占位"), lazy.getMessage());

        // 原文已存在的同类注释不受误伤
        String withExisting = "    // ... rest of code ...\n    int x = 1;\n";
        ExactEditBatch.Applied kept = ExactEditBatch.apply(withExisting,
            List.of(new ExactEditBatch.Edit("    // ... rest of code ...\n    int x = 1;\n",
                "    // ... rest of code ...\n    int x = 2;\n")),
            "Demo.java");
        assertTrue(kept.content().contains("int x = 2;"));
    }

    @Test
    void moveFileCreatesParentsProtectsOverwriteAndRecordsBothPaths(@TempDir Path root) throws Exception {
        Path src = root.resolve("a.txt");
        Files.writeString(src, "hello", StandardCharsets.UTF_8);
        Path existing = root.resolve("existing.txt");
        Files.writeString(existing, "keep", StandardCharsets.UTF_8);

        PathValidator paths = new PathValidator(root);
        ReadTracker reads = new ReadTracker();
        List<Path> snapshotted = new ArrayList<>();
        MoveFileTool moveTool = new MoveFileTool(paths, snapshotted::add, reads);

        // 默认不覆盖已存在文件
        assertTrue(moveTool.execute(Map.of("source", "a.txt", "destination", "existing.txt")).contains("目标文件已存在"));
        assertTrue(Files.exists(src));

        // 移动到深层目录（自动建父目录）
        reads.observed(paths.resolve("a.txt"));
        ToolResult moved = moveTool.executeResult(Map.of("source", "a.txt", "destination", "nested/dir/b.txt"));
        assertFalse(moved.text().startsWith("ERROR:"));
        assertFalse(Files.exists(src));
        assertEquals("hello", Files.readString(root.resolve("nested/dir/b.txt"), StandardCharsets.UTF_8));
        assertEquals(List.of("a.txt", "nested/dir/b.txt"), moved.changedPaths());
        assertTrue(reads.isObserved(paths.resolve("nested/dir/b.txt")));
        assertEquals(2, snapshotted.size());

        // 显式 overwrite=true 允许覆盖
        reads.observed(paths.resolve("existing.txt"));
        ToolResult overwritten = moveTool
            .executeResult(Map.of("source", "nested/dir/b.txt", "destination", "existing.txt", "overwrite", true));
        assertFalse(overwritten.text().startsWith("ERROR:"));
        assertEquals("hello", Files.readString(existing, StandardCharsets.UTF_8));
    }

    @Test
    void collapsedWhitespaceNewlineAndSmartQuotesMatchesStrictlyUniqueAndRejectsMultiHit(@TempDir Path root)
        throws Exception {
        String source = """
            class Formatter {
                String greeting = \u201Chello   world\u201D; // keep comment
                void invoke(
                    String alpha,
                    String beta
                ) {
                    run(alpha,   beta);
                }
            }
            """;

        // 1. 换行折叠 + 多空格 + 智能引号组合严格唯一命中：计入 tolerantMatches 并正确回传变更行段
        ExactEditBatch.Applied wrapped = ExactEditBatch.apply(source,
            List.of(new ExactEditBatch.Edit("void invoke( String alpha, String beta ) {\n    run(alpha, beta);\n}",
                "void invoke(String alpha, String beta) {\n    runFast(alpha, beta);\n}")),
            "Formatter.java");
        assertEquals(1, wrapped.tolerantMatches());
        assertEquals(List.of("L3-L5"), wrapped.lineRanges());
        assertTrue(
            wrapped.content()
                .contains("    void invoke(String alpha, String beta) {\n        runFast(alpha, beta);\n    }"),
            wrapped.content());

        // 2. 行内片段含 Unicode 智能引号与多余空白严格唯一命中：保留同行尾部注释并回显行段
        Path file = root.resolve("Formatter.java");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        EditFileTool editor = new EditFileTool(new PathValidator(root));
        String inlineOut = editor.execute(Map.of("path", "Formatter.java", "old_string",
            "String greeting = \"hello world\";", "new_string", "String greeting = \"hi pilot\";"));
        assertTrue(inlineOut.startsWith("已修改 Formatter.java"), inlineOut);
        assertTrue(inlineOut.contains("行段 L2") && inlineOut.contains("1 处缩进/行尾空白自动对齐"), inlineOut);
        assertTrue(Files.readString(file).contains("    String greeting = \"hi pilot\"; // keep comment"));

        // 3. 归一化后多处命中必须严格拒收，绝不猜测
        String duplicated = """
            class Dup {
                String first = \u201Chello   world\u201D;
                String second = \u201Chello world\u201D;
            }
            """;
        IllegalArgumentException ambiguous = assertThrows(IllegalArgumentException.class, () -> ExactEditBatch
            .apply(duplicated, List.of(new ExactEditBatch.Edit("\"hello world\"", "\"changed\"")), "Dup.java"));
        assertTrue(ambiguous.getMessage().contains("匹配到多处") && ambiguous.getMessage().contains("2、3"),
            ambiguous.getMessage());

        // 4. 宽容接收字符串化的 start_line / replace_all / create 布尔值，同时保留混合 CRLF 写回
        Path winFile = root.resolve("Win.java");
        Files.writeString(winFile, "class Win {\r\n    run();\r\n    run();\r\n}\r\n");
        String stringifiedArgs = editor.execute(Map.of("path", "Win.java", "old_string", "run();", "new_string",
            "go();", "start_line", "3", "replace_all", "false"));
        assertTrue(stringifiedArgs.startsWith("已修改 Win.java"), stringifiedArgs);
        assertEquals("class Win {\r\n    run();\r\n    go();\r\n}\r\n", Files.readString(winFile));

        String batchCreate = editor
            .execute(Map.of("files", List.of(Map.of("path", "Created.txt", "create", "true", "content", "ok\n"))));
        assertTrue(batchCreate.startsWith("已原子提交 1 个文件"), batchCreate);
        assertEquals("ok\n", Files.readString(root.resolve("Created.txt")));
    }
}
