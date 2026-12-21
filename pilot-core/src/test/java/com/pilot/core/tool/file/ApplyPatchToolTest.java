package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class ApplyPatchToolTest {
    @TempDir
    Path workspace;

    private final Set<Path> observed = new HashSet<>();
    private final List<String> snapshots = new ArrayList<>();
    private ApplyPatchTool tool;
    private Path realWorkspace;

    @BeforeEach
    void setUp() throws IOException {
        realWorkspace = workspace.toRealPath();
        ReadGuard guard = new ReadGuard() {
            @Override
            public void observed(Path file) {
                observed.add(file.toAbsolutePath().normalize());
            }

            @Override
            public boolean isObserved(Path file) {
                return observed.contains(file.toAbsolutePath().normalize());
            }
        };
        tool =
            new ApplyPatchTool(new PathValidator(workspace),
                file -> snapshots
                    .add(realWorkspace.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/')),
                guard);
    }

    private Path write(String name, String content) throws IOException {
        Path file = workspace.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        observed.add(file.toRealPath());
        return file;
    }

    private ToolResult apply(String patch) {
        return tool.executeResult(Map.of("patch", patch));
    }

    @Test
    void rejectsMultipleMovesToTheSameTargetBeforeWriting() throws IOException {
        write("a.txt", "a\n");
        write("c.txt", "c\n");
        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a.txt
            *** Move to: b.txt
            -a
            +A
            *** Update File: c.txt
            *** Move to: b.txt
            -c
            +C
            *** End Patch
            """);
        assertTrue(result.text().contains("出现多次"), result.text());
        assertEquals("a\n", Files.readString(workspace.resolve("a.txt")));
        assertEquals("c\n", Files.readString(workspace.resolve("c.txt")));
        assertFalse(Files.exists(workspace.resolve("b.txt")));
        assertTrue(snapshots.isEmpty());
    }

    @Test
    void rejectsAddAndMoveTargetCollisionInEitherOrder() throws IOException {
        write("a.txt", "a\n");
        String move = "*** Update File: a.txt\n*** Move to: b.txt\n-a\n+A\n";
        String add = "*** Add File: b.txt\n+B\n";
        for (String operations : List.of(move + add, add + move)) {
            ToolResult result = apply("*** Begin Patch\n" + operations + "*** End Patch");
            assertTrue(result.text().contains("出现多次"), result.text());
            assertEquals("a\n", Files.readString(workspace.resolve("a.txt")));
            assertFalse(Files.exists(workspace.resolve("b.txt")));
        }
    }

    @Test
    void moveDoesNotOverwriteTargetCreatedAfterPlanning() throws IOException {
        write("a.txt", "a\n");
        tool = new ApplyPatchTool(new PathValidator(workspace), file -> {
            if (file.getFileName().toString().equals("b.txt")) {
                try {
                    Files.writeString(file, "concurrent content");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }, ReadGuard.allowAll());
        ToolResult result = apply("*** Begin Patch\n*** Update File: a.txt\n*** Move to: b.txt\n-a\n+A\n*** End Patch");
        assertTrue(result.text().startsWith("ERROR"), result.text());
        assertEquals("concurrent content", Files.readString(workspace.resolve("b.txt")));
        assertEquals("a\n", Files.readString(workspace.resolve("a.txt")));
    }

    @Test
    void updatesAddsAndDeletesAcrossFilesInOnePatch() throws IOException {
        write("src/A.java", "class A {\n  int x = 1;\n  int y = 2;\n}\n");
        write("old/Legacy.java", "legacy\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: src/A.java
            @@ class A
               int x = 1;
            -  int y = 2;
            +  int y = 3;
            +  int z = 4;
            *** Add File: src/B.java
            +class B {}
            *** Delete File: old/Legacy.java
            *** End Patch
            """);

        assertTrue(result.text().startsWith("已应用补丁（3 个文件）"), result.text());
        assertEquals("class A {\n  int x = 1;\n  int y = 3;\n  int z = 4;\n}\n",
            Files.readString(workspace.resolve("src/A.java")));
        assertEquals("class B {}\n", Files.readString(workspace.resolve("src/B.java")));
        assertFalse(Files.exists(workspace.resolve("old/Legacy.java")));
        assertEquals(List.of("src/A.java", "src/B.java", "old/Legacy.java"), result.changedPaths());
        assertTrue(snapshots.containsAll(List.of("src/A.java", "src/B.java", "old/Legacy.java")), snapshots.toString());
    }

    @Test
    void failedHunkLeavesEveryFileUntouched() throws IOException {
        write("a.txt", "one\ntwo\n");
        write("b.txt", "alpha\nbeta\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a.txt
            -one
            +ONE
            *** Update File: b.txt
            -does not exist
            +whatever
            *** End Patch
            """);

        assertTrue(result.text().startsWith("ERROR: "), result.text());
        assertTrue(result.text().contains("补丁未应用"), result.text());
        assertEquals("one\ntwo\n", Files.readString(workspace.resolve("a.txt")));
        assertTrue(result.changedPaths().isEmpty());
        assertTrue(snapshots.isEmpty());
    }

    @Test
    void ambiguousHunkIsRejectedInsteadOfPickingTheFirstMatch() throws IOException {
        write("a.txt", "x = 1\nfoo\nx = 1\nbar\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a.txt
            -x = 1
            +x = 2
            *** End Patch
            """);

        assertTrue(result.text().contains("匹配到多处"), result.text());
        assertTrue(result.text().contains("1、3"), "多处命中应明确列出全部命中行号：" + result.text());
        assertEquals("x = 1\nfoo\nx = 1\nbar\n", Files.readString(workspace.resolve("a.txt")));
    }

    @Test
    void matchesPublicFinalClassHeaderAndUnifiedDiffLineHeader() throws IOException {
        write("src/Demo.java", """
            public final class Demo implements Runnable {
                void first() {
                    int x = 1;
                }
                void second() {
                    int x = 1;
                }
            }
            """);

        ToolResult byClassHeader = apply("""
            *** Begin Patch
            *** Update File: src/Demo.java
            @@ class Demo
            @@ void second()
            -        int x = 1;
            +        int x = 2;
            *** End Patch
            """);
        assertTrue(byClassHeader.text().startsWith("已应用补丁"), byClassHeader.text());
        assertTrue(byClassHeader.text().contains("L6"), "返回摘要应包含变更行段：" + byClassHeader.text());
        assertTrue(Files.readString(workspace.resolve("src/Demo.java")).contains("int x = 2;"));

        ToolResult byUnifiedHeader = apply("""
            *** Begin Patch
            *** Update File: src/Demo.java
            @@ -2,3 +2,3 @@ void first()
            -        int x = 1;
            +        int x = 9;
            *** End Patch
            """);
        assertTrue(byUnifiedHeader.text().startsWith("已应用补丁"), byUnifiedHeader.text());
        assertTrue(Files.readString(workspace.resolve("src/Demo.java")).contains("int x = 9;"));
    }

    @Test
    void headerNarrowsAnOtherwiseAmbiguousHunk() throws IOException {
        write("a.txt", "void one() {\n  x = 1\n}\nvoid two() {\n  x = 1\n}\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a.txt
            @@ void two()
            -  x = 1
            +  x = 2
            *** End Patch
            """);

        assertTrue(result.text().startsWith("已应用补丁"), result.text());
        assertEquals("void one() {\n  x = 1\n}\nvoid two() {\n  x = 2\n}\n",
            Files.readString(workspace.resolve("a.txt")));
    }

    @Test
    void allowsUnreadTargetedPatchWhileGuardingStaleExternalChangesBlindAppendAndUnreadDelete() throws IOException {
        Path unread = workspace.resolve("unread.txt");
        Files.writeString(unread, "a\n");

        // 1. 未读文件但提供唯一上下文锚点：与 EditFileOperation 对齐，直接放行并自动登记观察
        ToolResult targeted = apply("""
            *** Begin Patch
            *** Update File: unread.txt
            -a
            +b
            *** End Patch
            """);
        assertTrue(targeted.text().startsWith("已应用补丁"), targeted.text());
        assertEquals("b\n", Files.readString(unread));
        assertTrue(observed.contains(unread.toRealPath()), "补丁落盘后应登记观察记录");

        // 2. 未读文件上的纯盲追加（无上下文行且无 @@ 定位头）仍拦截
        Path blindTarget = workspace.resolve("blind.txt");
        Files.writeString(blindTarget, "existing\n");
        ToolResult blindAppend = apply("""
            *** Begin Patch
            *** Update File: blind.txt
            +blind-tail
            *** End Patch
            """);
        assertTrue(blindAppend.text().contains("尚未读取过"), blindAppend.text());
        assertEquals("existing\n", Files.readString(blindTarget));

        // 3. 未读源码文件删除仍强制先读
        ToolResult unreadDelete = apply("""
            *** Begin Patch
            *** Delete File: blind.txt
            *** End Patch
            """);
        assertTrue(unreadDelete.text().contains("尚未读取过"), unreadDelete.text());
        assertTrue(Files.exists(blindTarget));

        // 4. 已读文件被外部改写后仍严格拦截（stale check）
        ReadTracker tracker = new ReadTracker();
        PathValidator validator = new PathValidator(workspace);
        Path trackedFile = workspace.resolve("stale.txt");
        Files.writeString(trackedFile, "v1\n");
        new ReadFileTool(validator, tracker).execute(Map.of("path", "stale.txt"));
        Files.writeString(trackedFile, "external-v2\n");
        ApplyPatchTool trackedPatch = new ApplyPatchTool(validator, SnapshotSink.none(), tracker);
        ToolResult stale = trackedPatch.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: stale.txt
            -external-v2
            +v3
            *** End Patch
            """));
        assertTrue(stale.text().contains("已被外部修改"), stale.text());
        assertEquals("external-v2\n", Files.readString(trackedFile));
    }

    @Test
    void renamesAndEditsInOneStep() throws IOException {
        write("a/Old.java", "class Old {}\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a/Old.java
            *** Move to: b/New.java
            @@
            -class Old {}
            +class New {}
            *** End Patch
            """);

        assertTrue(result.text().contains("重命名 a/Old.java → b/New.java"), result.text());
        assertFalse(Files.exists(workspace.resolve("a/Old.java")));
        assertEquals("class New {}\n", Files.readString(workspace.resolve("b/New.java")));
        assertEquals(List.of("a/Old.java", "b/New.java"), result.changedPaths());
    }

    @Test
    void preservesCrLfLineEndingsAndMissingFinalNewline() throws IOException {
        write("win.txt", "a\r\nb\r\nc");

        apply("""
            *** Begin Patch
            *** Update File: win.txt
             a
            -b
            +B
             c
            *** End Patch
            """);

        assertEquals("a\r\nB\r\nc", Files.readString(workspace.resolve("win.txt")));
    }

    @Test
    void toleratesTrailingWhitespaceDifferencesInContext() throws IOException {
        write("a.txt", "keep   \nold\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: a.txt
             keep
            -old
            +new
            *** End Patch
            """);

        assertTrue(result.text().startsWith("已应用补丁"), result.text());
        assertEquals("keep   \nnew\n", Files.readString(workspace.resolve("a.txt")));
    }

    @Test
    void rejectsEscapesExistingTargetsAndMalformedPatches() throws IOException {
        write("exists.txt", "x\n");

        assertTrue(apply("*** Begin Patch\n*** Add File: ../outside.txt\n+x\n*** End Patch").text().contains("超出工作区"));
        assertTrue(apply("*** Begin Patch\n*** Add File: exists.txt\n+x\n*** End Patch").text().contains("文件已存在"));
        assertTrue(apply("not a patch").text().startsWith("ERROR: 补丁格式错误"));
        assertTrue(apply("*** Begin Patch\n*** Frobnicate: x\n*** End Patch").text().contains("无法识别"));
        assertTrue(
            apply("*** Begin Patch\n*** Update File: exists.txt\n-x\n+y\n*** Delete File: exists.txt\n*** End Patch")
                .text().contains("出现多次"));
    }

    @Test
    void mergesDuplicateUpdateSectionsForSameFileInOnePatch() throws IOException {
        Path file = write("src/Multi.java", "class Multi {\n    int a = 1;\n    int b = 2;\n}\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Update File: src/Multi.java
            -    int a = 1;
            +    int a = 10;
            *** Update File: src/Multi.java
            -    int b = 2;
            +    int b = 20;
            *** End Patch
            """);

        assertTrue(result.text().startsWith("已应用补丁（1 个文件）"), result.text());
        assertEquals("class Multi {\n    int a = 10;\n    int b = 20;\n}\n", Files.readString(file));
    }

    @Test
    void rejectsLazyOmissionPlaceholderCommentsInUpdateAndAdd() throws IOException {
        write("src/Service.java", "class Service {\n    void run() {}\n}\n");

        ToolResult updateLazy = apply("""
            *** Begin Patch
            *** Update File: src/Service.java
            -    void run() {}
            +    // ... rest of code ...
            *** End Patch
            """);
        assertTrue(updateLazy.text().startsWith("ERROR:") && updateLazy.text().contains("占位"), updateLazy.text());
        assertTrue(Files.readString(workspace.resolve("src/Service.java")).contains("void run() {}"));

        ToolResult addLazy = apply("""
            *** Begin Patch
            *** Add File: src/NewService.java
            +class NewService {
            +    /* ... existing code ... */
            +}
            *** End Patch
            """);
        assertTrue(addLazy.text().startsWith("ERROR:") && addLazy.text().contains("占位"), addLazy.text());
        assertFalse(Files.exists(workspace.resolve("src/NewService.java")));
    }

    @Test
    void allowsDeletingRuntimeArtifactWithoutReadingFirst() throws IOException {
        Path pid = workspace.resolve(".runtime/server.pid");
        Files.createDirectories(pid.getParent());
        Files.writeString(pid, "999999\n");

        ToolResult result = apply("""
            *** Begin Patch
            *** Delete File: .runtime/server.pid
            *** End Patch
            """);
        assertTrue(result.text().startsWith("已应用补丁（1 个文件）"), result.text());
        assertFalse(Files.exists(pid));
    }

    @Test
    void addedCodeWritesAtomicallyWithoutBuiltinMagicHint() throws IOException {
        ToolResult result = apply("""
            *** Begin Patch
            *** Add File: src/main/Order.java
            +class Order {
            +    int timeout = 86400;
            +}
            *** End Patch
            """);

        assertTrue(result.text().contains("已应用补丁"), result.text());
        assertFalse(result.text().contains("[代码质量提醒]"), "内置魔法值扫描已迁至 LintGate，写工具本身不附带伪质量提醒: " + result.text());
        assertEquals(List.of("src/main/Order.java"), result.changedPaths());
        assertTrue(Files.readString(workspace.resolve("src/main/Order.java")).contains("86400"));
    }

    @Test
    void multiFilePatchAlignsWithEditFileToolWhenPartialSliceRead() throws IOException {
        Path first = write("a.txt", "一\n");
        Path second = write("b.txt", "第一行\n第二行\n");
        ReadTracker reads = new ReadTracker();
        PathValidator paths = new PathValidator(workspace);
        ReadFileTool reader = new ReadFileTool(paths, reads);
        reader.execute(Map.of("path", "a.txt"));
        reader.execute(Map.of("path", "b.txt", "start_line", 1, "line_count", 1));
        tool = new ApplyPatchTool(paths, file -> snapshots.add(file.toString()), reads);
        String patch =
            "*** Begin Patch\n*** Update File: a.txt\n-一\n+二\n*** Update File: b.txt\n-第二行\n+末尾\n*** End Patch";
        // 文件已被观察且唯一 hunk 匹配，不再因局部读片范围未覆到某行而误拒
        ToolResult result = apply(patch);
        assertFalse(result.text().startsWith("ERROR"), result.text());
        assertEquals("二\n", Files.readString(first));
        assertEquals("第一行\n末尾\n", Files.readString(second));
    }

    @Test
    void aConcurrentSaveDuringASecondPatchStepIsPreservedIncludingDuringRollback() throws IOException {
        for (boolean changedEarlierFile : List.of(false, true)) {
            Path first = write("first.txt", "one\n");
            Path second = write("second.txt", "two\n");
            tool = new ApplyPatchTool(new PathValidator(workspace), file -> {
                if (file.endsWith("second.txt")) {
                    try {
                        Files.writeString(second, "user two\n");
                        if (changedEarlierFile) {
                            Files.writeString(first, "user one\n");
                            throw new IllegalStateException("disk full");
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }, ReadGuard.allowAll());
            ToolResult result = apply("""
                *** Begin Patch
                *** Update File: first.txt
                -one
                +ONE
                *** Update File: second.txt
                -two
                +TWO
                *** End Patch
                """);
            assertTrue(result.text().startsWith("ERROR") && result.text().contains("外部"), result.text());
            assertEquals(changedEarlierFile ? "user one\n" : "one\n", Files.readString(first));
            assertEquals("user two\n", Files.readString(second));
            assertEquals(changedEarlierFile, result.text().contains("部分回滚失败"), result.text());
        }
    }

    @Test
    void rollsBackCommittedFilesWhenLaterStepFailsMidPatch() throws IOException {
        write("first.txt", "one\n");
        write("second.txt", "two\n");
        SnapshotSink failOnSecond = new SnapshotSink() {
            @Override
            public void beforeWrite(Path path) {
                if ("second.txt".equals(path.getFileName().toString())) {
                    throw new IllegalStateException("disk full");
                }
            }

            @Override
            public void afterWrite(Path path) {
            }
        };
        ApplyPatchTool failingTool =
            new ApplyPatchTool(new PathValidator(workspace), failOnSecond, ReadGuard.allowAll());
        ToolResult result = failingTool.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: first.txt
            -one
            +ONE
            *** Add File: created.txt
            +temp
            *** Update File: second.txt
            -two
            +TWO
            *** End Patch
            """));

        assertTrue(result.text().contains("已自动回滚"), result.text());
        assertEquals("one\n", Files.readString(workspace.resolve("first.txt")));
        assertEquals("two\n", Files.readString(workspace.resolve("second.txt")));
        assertFalse(Files.exists(workspace.resolve("created.txt")));
        assertTrue(result.changedPaths().isEmpty());
    }

    @Test
    void isNotReadOnlyAndExposesNoSinglePath() {
        assertFalse(tool.readOnly());
        assertEquals(null, tool.changedPath(new ToolCall("1", "apply_patch", Map.of())));
    }

    @Test
    void notifiesAfterWriteAndNoteWriteForDeleteAndRenameSource() throws IOException {
        write("gone.txt", "bye\n");
        write("old.txt", "v1\n");
        List<String> afterWrites = new ArrayList<>();
        int[] writeEvents = {0};
        ReadGuard trackingGuard = new ReadGuard() {
            @Override
            public void observed(Path file) {
                observed.add(file.toAbsolutePath().normalize());
            }

            @Override
            public boolean isObserved(Path file) {
                return observed.contains(file.toAbsolutePath().normalize());
            }

            @Override
            public void noteWrite() {
                writeEvents[0]++;
            }
        };
        SnapshotSink trackingSink = new SnapshotSink() {
            @Override
            public void beforeWrite(Path file) {
                snapshots
                    .add(realWorkspace.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/'));
            }

            @Override
            public void afterWrite(Path file) {
                afterWrites
                    .add(realWorkspace.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/'));
            }
        };
        tool = new ApplyPatchTool(new PathValidator(workspace), trackingSink, trackingGuard);
        ToolResult result = apply("""
            *** Begin Patch
            *** Delete File: gone.txt
            *** Update File: old.txt
            *** Move to: moved.txt
            -v1
            +v2
            *** End Patch
            """);
        assertTrue(result.text().startsWith("已应用补丁"), result.text());
        assertTrue(afterWrites.containsAll(List.of("gone.txt", "old.txt", "moved.txt")), afterWrites.toString());
        assertEquals(2, writeEvents[0]);
    }

    @Test
    void ambiguousHunkIncludesDistinguishingContextAndRelativeIndentReindentsAddedLines() throws IOException {
        write("src/Flow.java", """
            class Flow {
                void alpha() {
                    if (ready) {
                        runStep();
                    }
                }
                void beta() {
                    int marker = 1;
                    runStep();
                }
            }
            """);

        // 多处命中须附带前后 1 行区分上下文
        ToolResult dup = apply("""
            *** Begin Patch
            *** Update File: src/Flow.java
            -runStep();
            +runFast();
            *** End Patch
            """);
        assertTrue(dup.text().contains("匹配到多处") && dup.text().contains("4、9"), dup.text());
        assertTrue(dup.text().contains("if (ready)") && dup.text().contains("int marker = 1;"), dup.text());

        // 整体缩进少 4 格仍能唯一命中并自动按原文件缩进对齐新增行
        ToolResult reindented = apply("""
            *** Begin Patch
            *** Update File: src/Flow.java
                 if (ready) {
            -        runStep();
            +        prepare();
            +        runStep();
                 }
            *** End Patch
            """);
        assertTrue(reindented.text().startsWith("已应用补丁"), reindented.text());
        String updated = Files.readString(workspace.resolve("src/Flow.java"));
        assertTrue(updated.contains("        if (ready) {\n            prepare();\n            runStep();\n        }"),
            updated);
    }

    @Test
    void reportsEarlierLineOrderHintRejectsPythonStripMismatchAndAvoidsHallucinatedExcerpt() throws IOException {
        write("src/Order.java", """
            class Order {
                void first() {
                    int a = 1;
                }
                void second() {
                    int b = 2;
                }
            }
            """);

        // @@ 锚点落在目标行之后：明确提示目标其实在前面第 3 行
        ToolResult wrongOrder = apply("""
            *** Begin Patch
            *** Update File: src/Order.java
            @@ void second()
            -        int a = 1;
            +        int a = 9;
            *** End Patch
            """);
        assertTrue(wrongOrder.text().contains("位于当前 @@ 或上一 hunk 起点之前"), wrongOrder.text());
        assertTrue(wrongOrder.text().contains("第 3 行"), wrongOrder.text());

        // 完全不存在的内容低于相似度阈值，不胡乱回显第 1 行
        ToolResult unrelated = apply("""
            *** Begin Patch
            *** Update File: src/Order.java
            -nonexistentQuantumSignature(x, y, z)
            +nope
            *** End Patch
            """);
        assertTrue(unrelated.text().contains("未找到高相似度片段"), unrelated.text());
        assertFalse(unrelated.text().contains("1: class Order"), unrelated.text());

        // Python 缩进敏感文件禁用粗暴 strip 档位（相对缩进不一致时拒绝误匹配）
        write("app.py", "def run():\n    if ok:\n        return 1\n    return 2\n");
        ToolResult badPythonIndent = apply("""
            *** Begin Patch
            *** Update File: app.py
             if ok:
            -return 1
            +return 9
            *** End Patch
            """);
        assertTrue(badPythonIndent.text().startsWith("ERROR:"), badPythonIndent.text());
        assertTrue(Files.readString(workspace.resolve("app.py")).contains("        return 1"));
    }

    @Test
    void unchangedContextLinesOutsideReadSliceDoNotBlockPatch() throws IOException {
        Path file = write("slice.txt", "line1\nline2\nline3\nline4\n");
        ReadTracker reads = new ReadTracker();
        PathValidator paths = new PathValidator(workspace);
        ReadFileTool reader = new ReadFileTool(paths, reads);
        // 只读取第 2-3 行，未读第 1 行和第 4 行
        reader.execute(Map.of("path", "slice.txt", "start_line", 2, "line_count", 2));
        tool = new ApplyPatchTool(paths, path -> snapshots.add(path.toString()), reads);

        // 上下文包含未读的第 1 行和第 4 行，但真正删改的是已读的第 2 行：应放行
        ToolResult ok = apply("""
            *** Begin Patch
            *** Update File: slice.txt
             line1
            -line2
            +line2_updated
             line3
             line4
            *** End Patch
            """);
        assertFalse(ok.text().startsWith("ERROR"), ok.text());
        assertEquals("line1\nline2_updated\nline3\nline4\n", Files.readString(file));

        // 唯一匹配 hunk 在已观测文件上同样放行（与 EditFileTool 对齐）
        ToolResult allowed = apply("""
            *** Begin Patch
            *** Update File: slice.txt
             line3
            -line4
            +line4_updated
            *** End Patch
            """);
        assertFalse(allowed.text().startsWith("ERROR"), allowed.text());
        assertEquals("line1\nline2_updated\nline3\nline4_updated\n", Files.readString(file));
    }

    @Test
    void appliesOutOfOrderBareHunksAndRejectsOverlappingOutOfOrderHunks() throws IOException {
        Path file = write("src/Multi.java", """
            class Multi {
                int alpha() {
                    return 1;
                }
                int middle() {
                    return 2;
                }
                int beta() {
                    return 3;
                }
            }
            """);

        // 两个裸 @@ hunk 逆序出现（先改 beta 再改 alpha），唯一且互不重叠：应自动按原文件升序成功应用
        ToolResult applied = apply("""
            *** Begin Patch
            *** Update File: src/Multi.java
            @@
                 int beta() {
            -        return 3;
            +        return 30;
                 }
            @@
                 int alpha() {
            -        return 1;
            +        return 10;
                 }
            *** End Patch
            """);
        assertFalse(applied.text().startsWith("ERROR"), applied.text());
        String content = Files.readString(file);
        assertTrue(content.contains("return 10;") && content.contains("return 2;") && content.contains("return 30;"),
            content);

        // 乱序且存在重叠修改区间的两个 hunk 必须严格拒绝且不改动文件
        ToolResult overlapping = apply("""
            *** Begin Patch
            *** Update File: src/Multi.java
            @@
                 int middle() {
            -        return 2;
            +        return 20;
                 }
            @@
                 int alpha() {
                     return 10;
                 }
                 int middle() {
            -        return 2;
            +        return 99;
                 }
            *** End Patch
            """);
        assertTrue(overlapping.text().startsWith("ERROR:"), overlapping.text());
        assertTrue(overlapping.text().contains("重叠"), overlapping.text());
        assertTrue(Files.readString(file).contains("return 2;"), "重叠补丁拒绝后不得修改文件");
    }

    @Test
    void disambiguatesBySymbolScopeAndUnifiedLineHeaderAndReindentsTier4Matches() throws IOException {
        Path demo = write("src/Scope.java", """
            class Scope {
                void first() {
                    int x = 1;
                }
                void second() {
                    int x = 1;
                }
                void third() {
                    String msg = “ok”;
                }
            }
            """);

        // @@ void first() 作用域内唯一命中（即便后面 void second() 也有完全相同的 int x = 1;）
        ToolResult bySymbolScope = apply("""
            *** Begin Patch
            *** Update File: src/Scope.java
            @@ void first()
            -        int x = 1;
            +        int x = 100;
            *** End Patch
            """);
        assertTrue(bySymbolScope.text().startsWith("已应用补丁"), bySymbolScope.text());
        assertTrue(Files.readString(demo).contains("void first() {\n        int x = 100;\n    }"),
            Files.readString(demo));
        assertTrue(Files.readString(demo).contains("void second() {\n        int x = 1;\n    }"),
            Files.readString(demo));

        // 档位 4：Unicode 弯引号归一化 + 自动保留新增行缩进
        ToolResult unicodeAndIndent = apply("""
            *** Begin Patch
            *** Update File: src/Scope.java
            @@
            -String msg = "ok";
            +String msg = "done";
            *** End Patch
            """);
        assertTrue(unicodeAndIndent.text().startsWith("已应用补丁"), unicodeAndIndent.text());
        assertTrue(Files.readString(demo).contains("        String msg = \"done\";"), Files.readString(demo));

        // unified diff 行号头 @@ -L,N +L,N @@ 在多处相同时精准消歧
        StringBuilder repeated = new StringBuilder("class Repeat {\n");
        for (int i = 0; i < 20; i++) {
            repeated.append("    // pad ").append(i).append("\n");
        }
        repeated.append("    void a() {\n        tick();\n    }\n");
        for (int i = 0; i < 20; i++) {
            repeated.append("    // mid ").append(i).append("\n");
        }
        repeated.append("    void b() {\n        tick();\n    }\n}\n");
        Path rep = write("src/Repeat.java", repeated.toString());

        ToolResult byLineHeader = apply("""
            *** Begin Patch
            *** Update File: src/Repeat.java
            @@ -23,1 +23,1 @@
            -        tick();
            +        tickFirst();
            *** End Patch
            """);
        assertTrue(byLineHeader.text().startsWith("已应用补丁"), byLineHeader.text());
        String updatedRep = Files.readString(rep);
        assertTrue(updatedRep.contains("void a() {\n        tickFirst();\n    }"), updatedRep);
        assertTrue(updatedRep.contains("void b() {\n        tick();\n    }"), updatedRep);

        // apply_patch 修改 YAML 引入新语法错时给出紧凑语法诊断
        write("config.yaml", "app:\n  port: 8080\n");
        ToolResult badYaml = apply("""
            *** Begin Patch
            *** Update File: config.yaml
            -  port: 8080
            +  port: [8080
            *** End Patch
            """);
        assertTrue(badYaml.text().startsWith("已应用补丁"), badYaml.text());
        assertTrue(badYaml.text().contains("[语法诊断] 本次新增 1 处语法错误") && badYaml.text().contains("config.yaml:"),
            badYaml.text());
    }

    @Test
    void acceptsStandardUnifiedGitDiffAndMarkdownCodeFences() throws IOException {
        Path existing = write("src/Old.java", "class Old {\n    int v = 1;\n}\n");
        Path toDelete = write("src/Gone.java", "class Gone {}\n");

        ToolResult unified = apply("""
            ```diff
            diff --git a/src/Old.java b/src/Old.java
            index 1111111..2222222 100644
            --- a/src/Old.java
            +++ b/src/Old.java
            @@ -1,3 +1,3 @@
             class Old {
            -    int v = 1;
            +    int v = 42;
             }
            diff --git a/src/New.java b/src/New.java
            new file mode 100644
            --- /dev/null
            +++ b/src/New.java
            @@ -0,0 +1,2 @@
            +class New {
            +}
            diff --git a/src/Gone.java b/src/Gone.java
            deleted file mode 100644
            --- a/src/Gone.java
            +++ /dev/null
            @@ -1 +0,0 @@
            -class Gone {}
            ```
            """);
        assertTrue(unified.text().startsWith("已应用补丁（3 个文件）"), unified.text());
        assertEquals("class Old {\n    int v = 42;\n}\n", Files.readString(existing));
        assertEquals("class New {\n}\n", Files.readString(workspace.resolve("src/New.java")));
        assertFalse(Files.exists(toDelete));
    }

    @Test
    void searchTextContentMatchEnablesDirectApplyPatchWhileKeepingWriteFileStrictAndFreshnessChecked()
        throws IOException {
        Path file = Files.createDirectories(workspace.resolve("src/api")).resolve("Client.java");
        Files.writeString(file, "class Client {\n    void oldApi() {}\n}\n");

        PathValidator validator = new PathValidator(workspace);
        ReadTracker tracker = new ReadTracker();
        SearchTool search = new SearchTool(validator, tracker);
        ApplyPatchTool patchTool = new ApplyPatchTool(validator, SnapshotSink.none(), tracker);
        WriteFileTool writeTool =
            new WriteFileTool(validator, SnapshotSink.none(), tracker, PostEditDiagnostics.none());

        // 1. files_only 仅返回文件名统计，不授予编辑观察权
        String countsOnly = search.execute(Map.of("pattern", "oldApi", "files_only", true));
        assertTrue(countsOnly.contains("Client.java"), countsOnly);
        assertFalse(tracker.isObservedForTargetedEdit(file));

        // 2. 正文搜索返回真实代码片段后，允许直接 apply_patch，但整文件 write_file 仍强制 read_file
        String contentHit = search.execute(Map.of("pattern", "oldApi", "context_lines", 1));
        assertTrue(contentHit.contains("oldApi"), contentHit);
        assertTrue(tracker.isObservedForTargetedEdit(file));
        assertFalse(tracker.isObserved(file));
        assertTrue(writeTool.execute(Map.of("path", "src/api/Client.java", "content", "overwrite")).contains("尚未读取过"));

        ToolResult directPatch = patchTool.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: src/api/Client.java
            -    void oldApi() {}
            +    void newApi() {}
            *** End Patch
            """));
        assertTrue(directPatch.text().startsWith("已应用补丁"), directPatch.text());
        assertTrue(Files.readString(file).contains("void newApi() {}"));

        // 3. 缺文件补丁直接返回候选相似文件
        ToolResult missingTarget = patchTool.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: src/wrong/Client.java
            -    void newApi() {}
            +    void v3() {}
            *** End Patch
            """));
        assertTrue(missingTarget.text().contains("候选相似文件:"), missingTarget.text());
        assertTrue(missingTarget.text().contains("src/api/Client.java"), missingTarget.text());
    }

    @Test
    void unifiedDiffTargetingSensitiveFileNeverBypassesConfirmOrWrittenPaths() {
        String gitDiffEnv = """
            diff --git a/.env b/.env
            --- a/.env
            +++ b/.env
            @@ -1 +1 @@
            -SECRET=old
            +SECRET=new
            """;
        assertEquals(List.of(".env"), tool.writtenPaths(Map.of("patch", gitDiffEnv)));
        assertTrue(tool.confirm(Map.of("patch", gitDiffEnv)), "标准 Git Diff 修改 .env 绝不可绕过 confirm 审批");

        String fencedAddEnv = """
            ```diff
            --- /dev/null
            +++ b/.env.local
            @@ -0,0 +1 @@
            +TOKEN=abc
            ```
            """;
        assertEquals(List.of(".env.local"), tool.writtenPaths(Map.of("patch", fencedAddEnv)));
        assertTrue(tool.confirm(Map.of("patch", fencedAddEnv)), "代码围栏包裹的 Unified Diff 新增 .env.local 必须触发 confirm");

        String renameToEnv = """
            diff --git a/sample.txt b/.env
            rename from sample.txt
            rename to .env
            --- a/sample.txt
            +++ b/.env
            @@ -1 +1 @@
            -a
            +b
            """;
        assertEquals(List.of("sample.txt", ".env"), tool.writtenPaths(Map.of("patch", renameToEnv)));
        assertTrue(tool.confirm(Map.of("patch", renameToEnv)), "Unified Diff 重命名目标为 .env 必须触发 confirm");

        String paddedEnvPath = "./".repeat(160) + ".env";
        String paddedUnified = "--- a/" + paddedEnvPath + "\n+++ b/" + paddedEnvPath + "\n@@ -1 +1 @@\n-a\n+b\n";
        assertTrue(tool.confirm(Map.of("patch", paddedUnified)), "超长填充 Unified Diff 路径仍必须被 PatchParser 复核拦截");

        String normalUnified = """
            --- a/src/App.java
            +++ b/src/App.java
            @@ -1 +1 @@
            -class App {}
            +class App { int x; }
            """;
        assertEquals(List.of("src/App.java"), tool.writtenPaths(Map.of("patch", normalUnified)));
        assertFalse(tool.confirm(Map.of("patch", normalUnified)));
    }

    @Test
    void echoesAnchorWindowOnHeaderLocateFailure() throws IOException {
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            if (i == 20) {
                lines.append("    void targetMethod() {\n");
            } else if (i == 22) {
                lines.append("        int actualValue = 42;\n");
            } else {
                lines.append("    // line-").append(i).append("\n");
            }
        }
        write("src/Big.java", lines.toString());

        // 1. @@ -L,N 失败时回显该行 ±8 行带行号实际内容
        ToolResult lineHeaderFail = apply("""
            *** Begin Patch
            *** Update File: src/Big.java
            @@ -22,3 +22,3 @@
            -        int wrongValue = 999;
            +        int wrongValue = 1;
            *** End Patch
            """);
        assertTrue(lineHeaderFail.text().startsWith("ERROR:"), lineHeaderFail.text());
        assertTrue(lineHeaderFail.text().contains("定位点（@@ -22）附近第 14-30 行实际内容"), lineHeaderFail.text());
        assertTrue(lineHeaderFail.text().contains("> 22: int actualValue = 42;"), lineHeaderFail.text());

        // 2. @@ symbol 失败时同样回显符号行 ±8 行实际内容
        ToolResult symbolHeaderFail = apply("""
            *** Begin Patch
            *** Update File: src/Big.java
            @@ void targetMethod()
            -        completelyUnrelatedStatement();
            +        fixed();
            *** End Patch
            """);
        assertTrue(symbolHeaderFail.text().startsWith("ERROR:"), symbolHeaderFail.text());
        assertTrue(symbolHeaderFail.text().contains("定位点（@@ void targetMethod()）附近"), symbolHeaderFail.text());
        assertTrue(symbolHeaderFail.text().contains("> 20: void targetMethod() {"), symbolHeaderFail.text());
        assertTrue(symbolHeaderFail.text().contains("22: int actualValue = 42;"), symbolHeaderFail.text());
    }

    @Test
    void supportsTier5NonBlankDriftWhileKeepingPythonStrict() throws IOException {
        // 1. 档位 5：Java 空行漂移（>= 3 非空行唯一匹配）成功应用并保留上下文间原空行
        Path javaFile = write("src/Drift.java", """
            class Drift {
                int stepOne() {
                    return 1;
                }

                int stepTwo() {
                    return 2;
                }
            }
            """);
        ToolResult driftOk = apply("""
            *** Begin Patch
            *** Update File: src/Drift.java
                 int stepOne() {
            -        return 1;
            +        return 10;
                 }
                 int stepTwo() {
            -        return 2;
            +        return 20;
                 }
            *** End Patch
            """);
        assertTrue(driftOk.text().startsWith("已应用补丁"), driftOk.text());
        assertEquals("""
            class Drift {
                int stepOne() {
                    return 10;
                }

                int stepTwo() {
                    return 20;
                }
            }
            """, Files.readString(javaFile));

        // 2. Python 缩进敏感文件禁用档位 5 空行漂移匹配
        write("drift.py", "def a():\n    return 1\n\ndef b():\n    return 2\n");
        ToolResult pyDriftRejected = apply("""
            *** Begin Patch
            *** Update File: drift.py
             def a():
            -    return 1
            +    return 9
             def b():
                 return 2
            *** End Patch
            """);
        assertTrue(pyDriftRejected.text().startsWith("ERROR:"), pyDriftRejected.text());
    }

    @Test
    void rejectsEmptyHunksAndAllNoOpUpdatesWhileSupportingBareV4aAndBlankLinesInAddFile() throws IOException {
        Path sample = write("src/Sample.ts", "const a = 1;\nconst b = 2;\n");

        // 1. 拒绝空 hunk（裸 @@ 或末尾悬空 @@）
        ToolResult bareEmpty = apply("*** Begin Patch\n*** Update File: src/Sample.ts\n@@\n*** End Patch");
        assertTrue(bareEmpty.text().startsWith("ERROR: 补丁格式错误") && bareEmpty.text().contains("空 hunk"),
            bareEmpty.text());

        ToolResult trailingEmpty = apply("*** Begin Patch\n*** Update File: src/Sample.ts\n@@ const a\n*** End Patch");
        assertTrue(trailingEmpty.text().startsWith("ERROR: 补丁格式错误") && trailingEmpty.text().contains("空 hunk"),
            trailingEmpty.text());

        // 2. 拒绝全空操作 Update File（相同 -/+ 行或纯上下文 hunk），给出 git_diff 指引
        ToolResult identicalNoOp = apply("""
            *** Begin Patch
            *** Update File: src/Sample.ts
            -const a = 1;
            +const a = 1;
            *** End Patch
            """);
        assertTrue(identicalNoOp.text().startsWith("ERROR:") && identicalNoOp.text().contains("未产生任何实际改动")
            && identicalNoOp.text().contains("git_diff"), identicalNoOp.text());

        ToolResult contextOnlyNoOp = apply("""
            *** Begin Patch
            *** Update File: src/Sample.ts
             const a = 1;
             const b = 2;
            *** End Patch
            """);
        assertTrue(contextOnlyNoOp.text().startsWith("ERROR:") && contextOnlyNoOp.text().contains("未产生任何实际改动"),
            contextOnlyNoOp.text());
        assertEquals("const a = 1;\nconst b = 2;\n", Files.readString(sample));

        // 3. 省略 *** Begin Patch / *** End Patch 的裸 V4A 补丁与 *** Add File: 中的裸空行自动兼容
        ToolResult bareV4a = apply("""
            *** Update File: src/Sample.ts
            -const a = 1;
            +const a = 100;
            *** Add File: src/Added.ts
            +export const x = 1;

            +export const y = 2;
            """);
        assertTrue(bareV4a.text().startsWith("已应用补丁（2 个文件）"), bareV4a.text());
        assertEquals("const a = 100;\nconst b = 2;\n", Files.readString(sample));
        assertEquals("export const x = 1;\n\nexport const y = 2;\n",
            Files.readString(workspace.resolve("src/Added.ts")));

        // 4. 纯重命名（无内容变化）仍合法
        ToolResult pureRename = apply("""
            *** Begin Patch
            *** Update File: src/Added.ts
            *** Move to: src/Renamed.ts
            *** End Patch
            """);
        assertTrue(pureRename.text().startsWith("已应用补丁（1 个文件）"), pureRename.text());
        assertFalse(Files.exists(workspace.resolve("src/Added.ts")));
        assertTrue(Files.exists(workspace.resolve("src/Renamed.ts")));
    }

    @Test
    void ambiguousErrorShowsActionableLineHeaderAndConsecutiveFailureWarningResetsOnSuccess() throws IOException {
        StringBuilder appJs = new StringBuilder();
        for (int i = 1; i <= 5; i++) {
            appJs.append("function block").append(i).append("() {\n");
            appJs.append("  const label = 'b").append(i).append("';\n");
            appJs.append("  const orders = await fetchOrders();\n");
            appJs.append("  renderOrders(orders);\n");
            appJs.append("  logDone('b").append(i).append("');\n");
            appJs.append("}\n\n");
        }
        Path file = write("public/app.js", appJs.toString());
        Path other = write("public/other.js", "const x = 1;\n");

        String bareAmbiguous = """
            *** Begin Patch
            *** Update File: public/app.js
            @@
            -  const orders = await fetchOrders();
            -  renderOrders(orders);
            +  const orders = await fetchOrders({ fresh: true });
            +  renderOrders(orders);
            *** End Patch
            """;

        // 1. 第 1 次歧义失败：展示最多 4 处候选、每处前后 2 行带行号上下文与 @@ -<line> @@ 示例，尚未触发连续失败提示
        ToolResult firstFail = apply(bareAmbiguous);
        assertTrue(firstFail.text().contains("匹配到多处"), firstFail.text());
        assertTrue(firstFail.text().contains("@@ -3 @@"), firstFail.text());
        assertTrue(firstFail.text().contains("前后 2–3 行唯一上下文"), firstFail.text());
        assertTrue(firstFail.text().contains("[命中 1 @ L3]") && firstFail.text().contains("[命中 4 @ L24]"),
            firstFail.text());
        assertFalse(firstFail.text().contains("[命中 5 @"), "多处命中预览应最多展示 4 处：" + firstFail.text());
        assertTrue(firstFail.text().contains("仅展示前 4 处上下文"), firstFail.text());
        assertTrue(firstFail.text().contains("1: function block1() {")
            && firstFail.text().contains("2:   const label = 'b1';"), firstFail.text());
        assertTrue(firstFail.text().contains("5:   logDone('b1');") && firstFail.text().contains("6: }"),
            firstFail.text());
        assertFalse(firstFail.text().contains("[连续补丁失败提示]"), firstFail.text());

        // 2. 第 2 次连续失败：触发 [连续补丁失败提示]，指引 read_file 或 @@ -<line> @@
        ToolResult secondFail = apply(bareAmbiguous);
        assertTrue(secondFail.text().contains("[连续补丁失败提示]"), secondFail.text());
        assertTrue(secondFail.text().contains("已连续 2 次补丁失败"), secondFail.text());
        assertTrue(secondFail.text().contains("read_file") && secondFail.text().contains("@@ -3 @@"),
            secondFail.text());

        // 3. 另一文件独立计数，首次失败不误报连续失败提示
        ToolResult otherFirstFail = apply("""
            *** Begin Patch
            *** Update File: public/other.js
            -const missing = 999;
            +const missing = 0;
            *** End Patch
            """);
        assertFalse(otherFirstFail.text().contains("[连续补丁失败提示]"), otherFirstFail.text());

        // 4. 改用提示中的 @@ -10 @@ 行号头立即唯一定位成功，并清零连续失败计数
        ToolResult resolvedByShortLineHeader = apply("""
            *** Begin Patch
            *** Update File: public/app.js
            @@ -10 @@
            -  const orders = await fetchOrders();
            -  renderOrders(orders);
            +  const orders = await fetchOrders({ fresh: true });
            +  renderOrders(orders);
            *** End Patch
            """);
        assertTrue(resolvedByShortLineHeader.text().startsWith("已应用补丁"), resolvedByShortLineHeader.text());
        String updated = Files.readString(file);
        assertTrue(updated.contains("const label = 'b2';\n  const orders = await fetchOrders({ fresh: true });"),
            updated);
        assertTrue(updated.contains("const label = 'b1';\n  const orders = await fetchOrders();"), updated);
        assertEquals("const x = 1;\n", Files.readString(other));

        // 5. 成功落盘后再次出现单次失败不应立即告警（计数已归零）
        ToolResult freshSingleFail = apply(bareAmbiguous);
        assertTrue(freshSingleFail.text().startsWith("ERROR:"), freshSingleFail.text());
        assertFalse(freshSingleFail.text().contains("[连续补丁失败提示]"), "成功编辑后连续补丁失败计数必须归零：" + freshSingleFail.text());
    }

    @Test
    void toleratesDriftedUnifiedLineHeaderInLargeFileAndDisambiguatesWithinFiftyLines() throws IOException {
        StringBuilder large = new StringBuilder();
        for (int i = 1; i <= 1100; i++) {
            if (i == 320) {
                large.append("    int uniqueTarget = 320;\n");
            } else if (i == 520) {
                large.append("    int dupCall = runTask();\n");
            } else if (i == 680) {
                large.append("    int dupCall = runTask();\n");
            } else {
                large.append("    // filler line ").append(i).append('\n');
            }
        }
        Path file = write("src/Large.java", large.toString());

        // 1. 模型把 @@ -350,3 估偏了 30 行（实际在第 320 行），不应被 lineNum - 15 截断跳过
        ToolResult driftedUnique = apply("""
            *** Begin Patch
            *** Update File: src/Large.java
            @@ -350,3 +350,3 @@
            -    int uniqueTarget = 320;
            +    int uniqueTarget = 3200;
            *** End Patch
            """);
        assertTrue(driftedUnique.text().startsWith("已应用补丁"), driftedUnique.text());
        assertTrue(Files.readString(file).contains("int uniqueTarget = 3200;"));

        // 2. 多处重复命中时，@@ -555 距第 520 行 35 行（<=50）且显著领先第 680 行（距 125 行），应精准消歧
        ToolResult driftedDisambiguated = apply("""
            *** Begin Patch
            *** Update File: src/Large.java
            @@ -555,1 +555,1 @@
            -    int dupCall = runTask();
            +    int dupCall = runFirstTask();
            *** End Patch
            """);
        assertTrue(driftedDisambiguated.text().startsWith("已应用补丁"), driftedDisambiguated.text());
        String updated = Files.readString(file);
        assertTrue(updated.contains("int dupCall = runFirstTask();"), updated);
        assertTrue(updated.contains("int dupCall = runTask();"), "第 680 行的另一处重复调用不应被误改");

        // 3. 当次近命中没有显著领先（距 520 和 540 均在中间），仍保持严格拒绝不猜测
        Path closeDup = write("src/CloseDup.java", "class CloseDup {\n" + "    // pad\n".repeat(18) + "    tick();\n"
            + "    // pad\n".repeat(19) + "    tick();\n}\n");
        ToolResult ambiguousClose = apply("""
            *** Begin Patch
            *** Update File: src/CloseDup.java
            @@ -30,1 +30,1 @@
            -    tick();
            +    tock();
            *** End Patch
            """);
        assertTrue(ambiguousClose.text().contains("匹配到多处"), ambiguousClose.text());
        assertFalse(Files.readString(closeDup).contains("tock();"));
    }

    @Test
    void appliesOutOfOrderHeaderAnchoredHunksAndPreservesFrontmatterUnifiedDiff() throws IOException {
        Path file = write("src/AnchoredOrder.java", """
            class AnchoredOrder {
                int first() {
                    int x = 1;
                    return x;
                }
                int second() {
                    int x = 1;
                    return x;
                }
            }
            """);

        // 带 @@ 符号头的乱序多 hunk（先 second 后 first）应自动回退原文件独立解析并成功应用
        ToolResult symbolOutOfOrder = apply("""
            *** Begin Patch
            *** Update File: src/AnchoredOrder.java
            @@ int second()
            -        int x = 1;
            +        int x = 20;
            @@ int first()
            -        int x = 1;
            +        int x = 10;
            *** End Patch
            """);
        assertTrue(symbolOutOfOrder.text().startsWith("已应用补丁"), symbolOutOfOrder.text());
        String text = Files.readString(file);
        assertTrue(text.contains("int first() {\n        int x = 10;"), text);
        assertTrue(text.contains("int second() {\n        int x = 20;"), text);

        // 带 @@ -L,N unified 行号头的乱序多 hunk 同样成功应用
        ToolResult lineOutOfOrder = apply("""
            *** Begin Patch
            *** Update File: src/AnchoredOrder.java
            @@ -8,1 +8,1 @@
            -        return x;
            +        return x + 2;
            @@ -4,1 +4,1 @@
            -        return x;
            +        return x + 1;
            *** End Patch
            """);
        assertTrue(lineOutOfOrder.text().startsWith("已应用补丁"), lineOutOfOrder.text());
        String updated = Files.readString(file);
        assertTrue(updated.contains("return x + 1;") && updated.contains("return x + 2;"), updated);

        // Unified Diff 内包含 Markdown/YAML frontmatter 的 --- / +++ 变更行不得误切为新文件，且其后真实文件头正常切分
        Path doc = write("docs/guide.md", "-- old header\ntitle: v1\n---\nbody\n");
        Path next = write("docs/next.md", "hello\n");
        ToolResult frontmatterUnified = apply("""
            --- a/docs/guide.md
            +++ b/docs/guide.md
            @@ -1,4 +1,4 @@
            --- old header
            +++ new header
            -title: v1
            +title: v2
             ---
             body
            --- a/docs/next.md
            +++ b/docs/next.md
            @@ -1,1 +1,1 @@
            -hello
            +world
            """);
        assertTrue(frontmatterUnified.text().startsWith("已应用补丁（2 个文件）"), frontmatterUnified.text());
        assertEquals("++ new header\ntitle: v2\n---\nbody\n", Files.readString(doc));
        assertEquals("world\n", Files.readString(next));
    }

    @Test
    void toleratesInternalWhitespaceAndSmartQuotesInUniqueHunkWhileRejectingAmbiguousHits() throws IOException {
        Path javaFile = write("src/Quotes.java",
            "class Quotes {\r\n    String msg = \u201Chello   world\u201D;\r\n    int v = 1;\r\n}\r\n");

        ToolResult ok = apply("""
            *** Begin Patch
            *** Update File: src/Quotes.java
            -    String msg = "hello world";
            +    String msg = "hi pilot";
            *** End Patch
            """);
        assertTrue(ok.text().startsWith("已应用补丁"), ok.text());
        assertEquals("class Quotes {\r\n    String msg = \"hi pilot\";\r\n    int v = 1;\r\n}\r\n",
            Files.readString(javaFile));

        Path dupFile = write("src/DupQuotes.java",
            "class DupQuotes {\n    String a = \u201Chello   world\u201D;\n    String b = \u201Chello world\u201D;\n}\n");
        ToolResult dup = apply("""
            *** Begin Patch
            *** Update File: src/DupQuotes.java
            -    String a = "hello world";
            +    String a = "ok";
            *** End Patch
            """);
        assertTrue(dup.text().startsWith("已应用补丁"), dup.text());
        assertTrue(Files.readString(dupFile).contains("String a = \"ok\";"));

        Path ambigFile = write("src/AmbigQuotes.java",
            "class AmbigQuotes {\n    void run() {\n        log(\u201Chello   world\u201D);\n        log(\u201Chello  world\u201D);\n    }\n}\n");
        ToolResult rejected = apply("""
            *** Begin Patch
            *** Update File: src/AmbigQuotes.java
            -        log("hello world");
            +        log("changed");
            *** End Patch
            """);
        assertTrue(rejected.text().contains("匹配到多处") && rejected.text().contains("3、4"), rejected.text());
        assertFalse(Files.readString(ambigFile).contains("changed"));
    }
}
