package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class EditFileAtomicBatchAndLineHintTest {
    @TempDir
    Path workspace;

    @Test
    void multiFileAtomicBatchEditsAndCreatesPreservingLineEndingsAndMetadata() throws IOException {
        Path winFile = workspace.resolve("src/Win.java");
        Path posixFile = workspace.resolve("src/Posix.java");
        Files.createDirectories(winFile.getParent());
        Files.writeString(winFile, "\uFEFFclass Win {\r\n    int v = 1;\r\n}\r\n");
        Files.writeString(posixFile, "class Posix {\n    int a = 1;\n    int b = 2;\n}\n");

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        EditFileTool tool = new EditFileTool(paths, SnapshotSink.none(), reads);

        Map<String,
            Object> args = Map.of("files",
                List.of(
                    Map.of("path", "src/Win.java", "edits",
                        List.of(Map.of("old_text", "int v = 1;", "new_text", "int v = 9;"))),
                    Map.of("path", "src/Posix.java", "edits",
                        List.of(Map.of("old_string", "int a = 1;", "new_string", "int a = 10;"),
                            Map.of("old_string", "int b = 2;", "new_string", "int b = 20;"))),
                    Map.of("path", "src/Created.java", "create", true, "content",
                        "class Created {\n    int ok = 1;\n}\n")));

        assertEquals(List.of("src/Win.java", "src/Posix.java", "src/Created.java"), tool.writtenPaths(args));
        assertNull(tool.changedPath(new ToolCall("c1", "edit_file", args)));
        assertFalse(tool.confirm(args));
        Map<String, Object> preview = tool.approvalBinding(args);
        assertTrue(String.valueOf(preview.get("previewDiff")).contains("src/Created.java"), preview.toString());

        ToolResult result = tool.executeResult(args);
        assertTrue(result.text().startsWith("已原子提交 3 个文件"), result.text());
        assertFalse(result.text().contains("[语法诊断]"), "合法代码不应有语法诊断：" + result.text());
        assertEquals(List.of("src/Win.java", "src/Posix.java", "src/Created.java"), result.changedPaths());
        assertEquals("\uFEFFclass Win {\r\n    int v = 9;\r\n}\r\n", Files.readString(winFile));
        assertEquals("class Posix {\n    int a = 10;\n    int b = 20;\n}\n", Files.readString(posixFile));
        assertEquals("class Created {\n    int ok = 1;\n}\n", Files.readString(workspace.resolve("src/Created.java")));
        assertTrue(reads.isObserved(paths.resolve("src/Created.java")));
    }

    @Test
    void acceptsUnambiguousPathAliasesAndSharedPathInsideEdits() throws IOException {
        Path file = workspace.resolve("src/Alias.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "class Alias {\n    int a = 1;\n    int b = 2;\n}\n");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), new ReadTracker());
        String byAlias = tool
            .execute(Map.of("file_path", "src/Alias.java", "old_string", "int a = 1;", "new_string", "int a = 11;"));
        assertTrue(byAlias.startsWith("已修改"), byAlias);

        String byEditPath = tool.execute(Map.of("edits",
            List.of(Map.of("path", "src/Alias.java", "old_string", "int b = 2;", "new_string", "int b = 22;"))));
        assertTrue(byEditPath.startsWith("已修改"), byEditPath);
        assertEquals("class Alias {\n    int a = 11;\n    int b = 22;\n}\n", Files.readString(file));
    }

    @Test
    void multiFileBatchValidationFailureLeavesEarlierFilesUntouched() throws IOException {
        Path first = workspace.resolve("a.txt");
        Path second = workspace.resolve("b.txt");
        Files.writeString(first, "one\n");
        Files.writeString(second, "two\n");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));
        ToolResult failed = tool.executeResult(Map.of("files",
            List.of(Map.of("path", "a.txt", "old_string", "one", "new_string", "ONE"),
                Map.of("path", "created.txt", "create", true, "content", "new\n"),
                Map.of("path", "b.txt", "old_string", "missing", "new_string", "TWO"))));

        assertTrue(failed.text().startsWith("ERROR: [b.txt]"), failed.text());
        assertTrue(failed.changedPaths().isEmpty());
        assertEquals("one\n", Files.readString(first));
        assertEquals("two\n", Files.readString(second));
        assertFalse(Files.exists(workspace.resolve("created.txt")));
    }

    @Test
    void multiFileBatchRollsBackOnConcurrentOverwriteDuringCommit() throws IOException {
        Path first = workspace.resolve("first.txt");
        Path second = workspace.resolve("second.txt");
        Files.writeString(first, "one\n");
        Files.writeString(second, "two\n");

        PathValidator paths = new PathValidator(workspace);
        EditFileTool tool = new EditFileTool(paths, target -> {
            if ("second.txt".equals(target.getFileName().toString())) {
                try {
                    Files.writeString(second, "external change\n");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }, ReadGuard.allowAll());

        ToolResult result = tool.executeResult(Map.of("files",
            List.of(Map.of("path", "first.txt", "old_string", "one", "new_string", "ONE"),
                Map.of("path", "new.txt", "create", true, "content", "temp\n"),
                Map.of("path", "second.txt", "old_string", "two", "new_string", "TWO"))));

        assertTrue(result.text().startsWith("ERROR: 原子提交失败"), result.text());
        assertTrue(result.changedPaths().isEmpty());
        assertEquals("one\n", Files.readString(first));
        assertEquals("external change\n", Files.readString(second));
        assertFalse(Files.exists(workspace.resolve("new.txt")));
    }

    @Test
    void multiFileBatchConfirmsSensitiveTargetsMergesDisjointDuplicatesAndRejectsCreateConflicts() throws IOException {
        Files.writeString(workspace.resolve("a.txt"), "hello\nworld\n");
        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        Map<String, Object> sensitive =
            Map.of("files", List.of(Map.of("path", ".env", "create", true, "content", "SECRET=1\n")));
        assertTrue(tool.confirm(sensitive));

        // 同一文件互斥多处编辑分项传入时自动合并并原子提交
        String merged =
            tool.execute(Map.of("files", List.of(Map.of("path", "a.txt", "old_string", "hello", "new_string", "hi"),
                Map.of("path", "./a.txt", "old_string", "world", "new_string", "pilot"))));
        assertTrue(merged.contains("替换 2 处"), merged);
        assertEquals("hi\npilot\n", Files.readString(workspace.resolve("a.txt")));

        // 同一文件重叠编辑仍拒绝且不落盘
        String overlap =
            tool.execute(Map.of("files", List.of(Map.of("path", "a.txt", "old_string", "hi", "new_string", "yo"),
                Map.of("path", "./a.txt", "old_string", "hi", "new_string", "hey"))));
        assertTrue(overlap.contains("重叠或嵌套"), overlap);
        assertEquals("hi\npilot\n", Files.readString(workspace.resolve("a.txt")));

        // 含 create=true 的重复路径仍明确拒绝
        String createConflict =
            tool.execute(Map.of("files", List.of(Map.of("path", "new.txt", "create", true, "content", "v1\n"),
                Map.of("path", "./new.txt", "old_string", "v1", "new_string", "v2"))));
        assertTrue(createConflict.contains("同一文件出现多次"), createConflict);
    }

    @Test
    void lineHintDisambiguatesMultiMatchAndPrintsThreeLineSnippetsWhenHintMissing() throws IOException {
        Path file = workspace.resolve("Service.java");
        Files.writeString(file, """
            class Service {
                // before-1a
                // before-1b
                // before-1c
                void first() {
                    run();
                }
                // between-a
                // between-b
                // between-c
                void second() {
                    run();
                }
                // tail-a
                // tail-b
                // tail-c
                void third() {
                    run();
                }
            }
            """);

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        // 无行号提示 -> 打印全部匹配行号与 ±3 行上下文及 start_line 建议
        String ambiguous =
            tool.execute(Map.of("path", "Service.java", "old_string", "        run();", "new_string", "        go();"));
        assertTrue(ambiguous.contains("6、12、18"), ambiguous);
        assertTrue(ambiguous.contains("start_line:"), ambiguous);
        assertTrue(ambiguous.contains("3:     // before-1b"), "应包含命中前 3 行上下文：" + ambiguous);
        assertTrue(ambiguous.contains("9:     // between-b"), "应包含命中后 3 行上下文：" + ambiguous);

        // 用 start_line 精准消歧第 2 处（L12）
        String byStartLine = tool.execute(Map.of("path", "Service.java", "old_string", "        run();", "new_string",
            "        runSecond();", "start_line", 12));
        assertTrue(byStartLine.startsWith("已修改"), byStartLine);

        // 用 start_line + end_line 窗口消歧第 3 处（L18）
        String byWindow = tool.execute(Map.of("path", "Service.java", "old_string", "        run();", "new_string",
            "        runThird();", "start_line", 16, "end_line", 19));
        assertTrue(byWindow.startsWith("已修改"), byWindow);

        String updated = Files.readString(file);
        assertTrue(updated.contains("void first() {\n        run();\n    }"), updated);
        assertTrue(updated.contains("void second() {\n        runSecond();\n    }"), updated);
        assertTrue(updated.contains("void third() {\n        runThird();\n    }"), updated);
    }

    @Test
    void replaceAllAndUnicodePunctuationNormalizationWorkAccurately() throws IOException {
        Path file = workspace.resolve("Notes.java");
        Files.writeString(file, "class Notes {\n    String a = “hello”;\n    int x = 1;\n    int y = 1;\n}\n");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        // Unicode 弯引号归一化匹配
        String smartQuotes = tool.execute(Map.of("path", "Notes.java", "old_string", "    String a = \"hello\";",
            "new_string", "    String a = \"world\";"));
        assertTrue(smartQuotes.startsWith("已修改"), smartQuotes);

        // replace_all 批量替换
        String all =
            tool.execute(Map.of("path", "Notes.java", "old_string", "= 1;", "new_string", "= 2;", "replace_all", true));
        assertTrue(all.contains("替换 2 处"), all);
        assertEquals("class Notes {\n    String a = \"world\";\n    int x = 2;\n    int y = 2;\n}\n",
            Files.readString(file));
    }

    @Test
    void fastSyntaxDiagnosticsReportsOnlyNewlyIntroducedErrorsAcrossSixLanguages() throws IOException {
        Files.writeString(workspace.resolve("BrokenPreExisting.java"), "class Broken { int x = ; }\n");
        Files.writeString(workspace.resolve("Clean.java"), "class Clean { int x = 1; }\n");
        Files.writeString(workspace.resolve("config.json"), "{\"ok\": true}\n");
        Files.writeString(workspace.resolve("app.yaml"), "server:\n  port: 8080\n");
        Files.writeString(workspace.resolve("pom.xml"), "<project><name>demo</name></project>\n");
        Files.writeString(workspace.resolve("index.ts"), "export function hi(x: number) {\n  return x + 1;\n}\n");
        Files.writeString(workspace.resolve("App.tsx"),
            "export function App() {\n  return <div>Don't worry</div>;\n}\n");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        // 1. 存量语法错文件编辑其他内容不误报；干净 TSX 含撇号文本不误报
        String tsxOk = tool.execute(Map.of("path", "App.tsx", "old_string", "worry", "new_string", "panic"));
        assertFalse(tsxOk.contains("[语法诊断]"), "合法 TSX 不应误报：" + tsxOk);

        // 2. 跨文件批量引入 Java / JSON / YAML / XML / TS 新语法错 -> 紧凑报告全部新增错误
        ToolResult batchBroken = tool.executeResult(Map.of("files",
            List.of(Map.of("path", "Clean.java", "old_string", "int x = 1;", "new_string", "int x = ;"),
                Map.of("path", "config.json", "old_string", "true", "new_string", "true,"),
                Map.of("path", "app.yaml", "old_string", "  port: 8080", "new_string", "  port: [8080"),
                Map.of("path", "pom.xml", "old_string", "</name>", "new_string", "</wrong>"),
                Map.of("path", "index.ts", "old_string", "return x + 1;\n}", "new_string", "return x + 1;"))));

        assertTrue(batchBroken.text().contains("[语法诊断] 本次新增 5 处语法错误"), batchBroken.text());
        assertTrue(batchBroken.text().contains("Clean.java:"), batchBroken.text());
        assertTrue(batchBroken.text().contains("config.json:"), batchBroken.text());
        assertTrue(batchBroken.text().contains("app.yaml:"), batchBroken.text());
        assertTrue(batchBroken.text().contains("pom.xml:"), batchBroken.text());
        assertTrue(batchBroken.text().contains("index.ts:"), batchBroken.text());

        // 3. 存量坏文件只改注释（错误未新增）-> 零增量噪音
        String preExistingEdit = tool.execute(Map.of("path", "BrokenPreExisting.java", "old_string", "class Broken",
            "new_string", "// comment\nclass Broken"));
        assertFalse(preExistingEdit.contains("[语法诊断]"), "存量语法错不应作为新增报告：" + preExistingEdit);

        // 4. UTF-8 字节写盘后校验存在
        assertTrue(Files.readString(workspace.resolve("app.yaml"), StandardCharsets.UTF_8).contains("[8080"));
    }

    @Test
    void multiFileBatchToleratesBlankOrDotPathWhileRejectingConcreteFilePath() throws IOException {
        Files.writeString(workspace.resolve("One.java"), "class One { int v = 1; }\n");
        Files.writeString(workspace.resolve("Two.java"), "class Two { int v = 2; }\n");
        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        ToolResult withDot = tool.executeResult(Map.of("path", ".", "files",
            List.of(Map.of("path", "One.java", "old_string", "int v = 1;", "new_string", "int v = 10;"),
                Map.of("path", "Two.java", "old_string", "int v = 2;", "new_string", "int v = 20;"))));
        assertTrue(withDot.text().contains("已原子提交 2 个文件"), withDot.text());
        assertTrue(Files.readString(workspace.resolve("One.java")).contains("int v = 10;"));
        assertTrue(Files.readString(workspace.resolve("Two.java")).contains("int v = 20;"));

        ToolResult withDotSlash = tool.executeResult(Map.of("path", "./", "files",
            List.of(Map.of("path", "One.java", "old_string", "int v = 10;", "new_string", "int v = 11;"))));
        assertTrue(withDotSlash.text().contains("已原子提交 1 个文件"), withDotSlash.text());

        ToolResult withBlank = tool.executeResult(Map.of("path", "   ", "files",
            List.of(Map.of("path", "Two.java", "old_string", "int v = 20;", "new_string", "int v = 21;"))));
        assertTrue(withBlank.text().contains("已原子提交 1 个文件"), withBlank.text());

        ToolResult withEmptyAndWinDot = tool.executeResult(Map.of("path", ".\\", "files",
            List.of(Map.of("path", "Two.java", "old_string", "int v = 21;", "new_string", "int v = 22;"))));
        assertTrue(withEmptyAndWinDot.text().contains("已原子提交 1 个文件"), withEmptyAndWinDot.text());

        ToolResult withRealPath = tool.executeResult(Map.of("path", "One.java", "files",
            List.of(Map.of("path", "Two.java", "old_string", "int v = 22;", "new_string", "int v = 99;"))));
        assertTrue(withRealPath.text().contains("ERROR: files 与 path 不能同时提供"), withRealPath.text());
        assertTrue(withRealPath.text().contains("最小纠正示例"), withRealPath.text());
        assertTrue(Files.readString(workspace.resolve("Two.java")).contains("int v = 22;"));

        ToolResult withMatchingSolePath = tool.executeResult(Map.of("path", "./One.java", "files",
            List.of(Map.of("path", "One.java", "old_string", "int v = 11;", "new_string", "int v = 12;"))));
        assertTrue(withMatchingSolePath.text().contains("已原子提交 1 个文件"), withMatchingSolePath.text());
        assertTrue(Files.readString(workspace.resolve("One.java")).contains("int v = 12;"));
    }

    @Test
    void rejectsNoOpEditsInSingleMultiEditAndMultiFileBatchesWithoutTouchingDisk() throws IOException {
        Path mailFile = workspace.resolve("MailComposeDrawer.tsx");
        Path guardFile = workspace.resolve("useMailComposeCloseGuard.tsx");
        Files.writeString(mailFile, "const a = 1;\nawait onSubmitted?.(task);\nconst b = 2;\n");
        Files.writeString(guardFile, "export const active = true;\n");
        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        // 1. 单文件单处空操作直接拒绝（含首行片段与 git_diff 指引）
        String singleNoOp = tool.execute(Map.of("path", "MailComposeDrawer.tsx", "old_string",
            "await onSubmitted?.(task);", "new_string", "await onSubmitted?.(task);"));
        assertTrue(singleNoOp.startsWith("ERROR:"), singleNoOp);
        assertTrue(singleNoOp.contains("MailComposeDrawer.tsx"), singleNoOp);
        assertTrue(singleNoOp.contains("完全相同"), singleNoOp);
        assertTrue(singleNoOp.contains("await onSubmitted?.(task);") && singleNoOp.contains("git_diff"), singleNoOp);

        // 1b. 多行空操作同时展示首/末行片段并引导提供最短唯一片段
        String multiLineNoOp = tool.execute(Map.of("path", "MailComposeDrawer.tsx", "old_string",
            "const a = 1;\nawait onSubmitted?.(task);\nconst b = 2;", "new_string",
            "const a = 1;\nawait onSubmitted?.(task);\nconst b = 2;"));
        assertTrue(multiLineNoOp.contains("首行「const a = 1;」") && multiLineNoOp.contains("末行「const b = 2;」")
            && multiLineNoOp.contains("git_diff") && multiLineNoOp.contains("最短唯一片段"), multiLineNoOp);

        // 2. 同文件 edits 数组含空操作整批拒绝，不静默计入“替换 2 处”，且不落盘
        String multiEditNoOp = tool.execute(Map.of("path", "MailComposeDrawer.tsx", "edits",
            List.of(Map.of("old_string", "const a = 1;", "new_string", "const a = 10;"),
                Map.of("old_string", "await onSubmitted?.(task);", "new_string", "await onSubmitted?.(task);"))));
        assertTrue(multiEditNoOp.startsWith("ERROR:"), multiEditNoOp);
        assertTrue(multiEditNoOp.contains("edits[1]"), multiEditNoOp);
        assertTrue(multiEditNoOp.contains("MailComposeDrawer.tsx"), multiEditNoOp);
        assertEquals("const a = 1;\nawait onSubmitted?.(task);\nconst b = 2;\n", Files.readString(mailFile));

        // 3. 跨文件 files 批量含空操作整批拒绝，不修改前面文件
        ToolResult batchNoOp = tool.executeResult(Map.of("files",
            List.of(Map.of("path", "MailComposeDrawer.tsx", "old_string", "const a = 1;", "new_string", "const a = 9;"),
                Map.of("path", "useMailComposeCloseGuard.tsx", "old_string", "export const active = true;",
                    "new_string", "export const active = true;"))));
        assertTrue(batchNoOp.text().startsWith("ERROR:"), batchNoOp.text());
        assertTrue(batchNoOp.text().contains("files[1]"), batchNoOp.text());
        assertTrue(batchNoOp.text().contains("useMailComposeCloseGuard.tsx"), batchNoOp.text());
        assertTrue(batchNoOp.changedPaths().isEmpty());
        assertEquals("const a = 1;\nawait onSubmitted?.(task);\nconst b = 2;\n", Files.readString(mailFile));
        assertEquals("export const active = true;\n", Files.readString(guardFile));
    }

    @Test
    void matchesAcrossBlankLineDriftInJavaWhilePreservingPythonStrictnessAndSyntaxContext() throws IOException {
        Path javaFile = Files.createDirectories(workspace.resolve("src/pkg")).resolve("Flow.java");
        Files.writeString(javaFile, """
            class Flow {
                int stepOne() {
                    return 1;
                }

                int stepTwo() {
                    return 2;
                }
            }
            """);
        Path pyFile = workspace.resolve("script.py");
        Files.writeString(pyFile, "def a():\n    return 1\n\ndef b():\n    return 2\n");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));
        // 1. Java 文件中 old_string 漏掉方法间空行，仍应通过档位 6 非空行序列唯一匹配成功
        String driftOk = tool.execute(Map.of("path", "src/pkg/Flow.java", "old_string",
            "    int stepOne() {\n        return 1;\n    }\n    int stepTwo() {\n        return 2;\n    }",
            "new_string",
            "    int stepOne() {\n        return 10;\n    }\n\n    int stepTwo() {\n        return 20;\n    }"));
        assertTrue(driftOk.startsWith("已修改"), driftOk);
        assertTrue(Files.readString(javaFile).contains("return 10;"));
        assertTrue(Files.readString(javaFile).contains("return 20;"));

        // 2. Python 对缩进/空行敏感，不得启用空行忽略匹配
        String pyStrict = tool.execute(Map.of("path", "script.py", "old_string",
            "def a():\n    return 1\ndef b():\n    return 2", "new_string", "def a():\n    return 9"));
        assertTrue(pyStrict.startsWith("ERROR:"), pyStrict);

        // 3. 新引入语法错误时直接附带错误附近代码行号窗口（> 标记）
        String broken = tool
            .execute(Map.of("path", "src/pkg/Flow.java", "old_string", "return 20;", "new_string", "return 20; }}}"));
        assertTrue(broken.contains("[语法诊断]"), broken);
        assertTrue(broken.contains("错误附近代码（src/pkg/Flow.java"), broken);
        assertTrue(broken.contains("> "), broken);

        // 4. 猜错包路径时直接附带候选相似文件
        String missing =
            tool.execute(Map.of("path", "src/other/Flow.java", "old_string", "return 10;", "new_string", "return 11;"));
        assertTrue(missing.startsWith("ERROR: 文件不存在"), missing);
        assertTrue(missing.contains("候选相似文件:"), missing);
        assertTrue(missing.contains("src/pkg/Flow.java"), missing);
    }
}
