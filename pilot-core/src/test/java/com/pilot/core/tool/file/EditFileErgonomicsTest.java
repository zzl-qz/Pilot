package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class EditFileErgonomicsTest {
    @TempDir
    Path workspace;

    @Test
    void editFileAndApplyPatchAppendCompactLineNumberedPostEditPreview() throws IOException {
        Path file = workspace.resolve("Sample.java");
        Files.writeString(file, """
            class Sample {
                @Test
                void first() {
                    int value = 1;
                }
                void second() {
                    int other = 2;
                }
            }
            """);
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        new ReadFileTool(paths, reads).execute(Map.of("path", "Sample.java"));
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), reads);
        ApplyPatchTool patcher = new ApplyPatchTool(paths, SnapshotSink.none(), reads);

        // 1. edit_file 成功后保留首行摘要，并回显 ±2 行更新后带行号片段
        String editOut = editor.execute(Map.of("path", "Sample.java", "old_string", "        int value = 1;",
            "new_string", "        int value = 42;"));
        assertTrue(editOut.startsWith("已修改 Sample.java："), editOut);
        assertTrue(editOut.contains("修改后片段："), editOut);
        assertTrue(editOut.contains("2:     @Test"), editOut);
        assertTrue(editOut.contains("4:         int value = 42;"), editOut);
        assertTrue(editOut.contains("6:     void second() {"), editOut);

        // 2. apply_patch 成功后同样回显紧凑带行号片段
        ToolResult patchOut = patcher.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: Sample.java
            -        int other = 2;
            +        int other = 99;
            *** End Patch
            """));
        assertTrue(patchOut.text().startsWith("已应用补丁（1 个文件）"), patchOut.text());
        assertTrue(patchOut.text().contains("修改后片段（Sample.java）："), patchOut.text());
        assertTrue(patchOut.text().contains("7:         int other = 99;"), patchOut.text());
        assertTrue(patchOut.text().contains("9: }"), patchOut.text());
    }

    @Test
    void postEditPreviewCapsLinesAcrossLargeAndMultiFileEditsAndHandlesEmptyDeletion() throws IOException {
        Path big = workspace.resolve("Big.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            sb.append("line-").append(i).append('\n');
        }
        Files.writeString(big, sb.toString());

        PathValidator paths = new PathValidator(workspace);
        EditFileTool editor = new EditFileTool(paths);

        // 大段替换超过单文件 24 行上限时自动截断并提示
        StringBuilder oldBlock = new StringBuilder();
        StringBuilder newBlock = new StringBuilder();
        for (int i = 10; i <= 45; i++) {
            oldBlock.append("line-").append(i).append('\n');
            newBlock.append("updated-").append(i).append('\n');
        }
        String bigOut = editor
            .execute(Map.of("path", "Big.txt", "old_string", oldBlock.toString(), "new_string", newBlock.toString()));
        assertTrue(bigOut.contains("修改后片段："), bigOut);
        assertTrue(bigOut.contains("…（其余修改片段已省略，可用 read_file 查看）"), bigOut);
        assertFalse(bigOut.contains("40: updated-40"), "超过 24 行预算后不得继续输出后续行：" + bigOut);

        // 多文件原子修改共享 32 行总预算
        Path f1 = workspace.resolve("Multi1.txt");
        Path f2 = workspace.resolve("Multi2.txt");
        StringBuilder block20 = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            block20.append("item-").append(i).append('\n');
        }
        Files.writeString(f1, block20.toString());
        Files.writeString(f2, block20.toString());
        ToolResult multiOut = editor.executeResult(Map.of("files",
            List.of(
                Map.of("path", "Multi1.txt", "old_string", block20.toString(), "new_string",
                    block20.toString().replace("item-", "m1-")),
                Map.of("path", "Multi2.txt", "old_string", block20.toString(), "new_string",
                    block20.toString().replace("item-", "m2-")))));
        assertTrue(multiOut.text().contains("修改后片段（Multi1.txt）："), multiOut.text());
        assertTrue(multiOut.text().contains("修改后片段（Multi2.txt）："), multiOut.text());
        assertTrue(multiOut.text().contains("…（其余修改片段已省略，可用 read_file 查看）"), multiOut.text());

        // 删除全部内容变成空文件时不抛异常
        Path tiny = workspace.resolve("Tiny.txt");
        Files.writeString(tiny, "only\n");
        String cleared = editor.execute(Map.of("path", "Tiny.txt", "old_string", "only\n", "new_string", ""));
        assertTrue(cleared.startsWith("已修改 Tiny.txt"), cleared);
        assertEquals("", Files.readString(tiny));
    }

    @Test
    void inheritsTopLevelLineRangeForSingleItemEditsAndNamesIndexedFieldsOnAmbiguity() throws IOException {
        Path file = workspace.resolve("Handlers.java");
        Files.writeString(file, """
            class Handlers {
                void first() {
                    dispatch();
                }
                void second() {
                    dispatch();
                }
                void third() {
                    dispatch();
                }
            }
            """);
        EditFileTool editor = new EditFileTool(new PathValidator(workspace));

        // 1. 单项 edits[] 省略 start_line/end_line 时自动继承顶层 start_line/end_line（复现 G5 seq=433->434）
        String inherited = editor.execute(Map.of("path", "Handlers.java", "start_line", 5, "end_line", 7, "edits",
            List.of(Map.of("old_string", "        dispatch();", "new_string", "        dispatchSecond();"))));
        assertTrue(inherited.startsWith("已修改 Handlers.java"), inherited);
        assertTrue(Files.readString(file).contains("void second() {\n        dispatchSecond();\n    }"));

        // 2. 单项 edits[] 自身显式传入 start_line 时优先使用子项自己的行号，不被顶层覆盖
        String itemWins = editor.execute(Map.of("path", "Handlers.java", "start_line", 2, "edits", List.of(
            Map.of("old_string", "        dispatch();", "new_string", "        dispatchThird();", "start_line", 9))));
        assertTrue(itemWins.startsWith("已修改 Handlers.java"), itemWins);
        assertTrue(Files.readString(file).contains("void third() {\n        dispatchThird();\n    }"));

        // 3. edits[] 中某一项命中多处时，明确提示 edits[i].start_line / edits[i].end_line
        Path dupFile = workspace.resolve("Dup.java");
        Files.writeString(dupFile,
            "class Dup {\n    int ok = 1;\n    void a() {\n        run();\n    }\n    void b() {\n        run();\n    }\n}\n");
        String indexedAmbiguous = editor.execute(Map.of("path", "Dup.java", "edits",
            List.of(Map.of("old_string", "int ok = 1;", "new_string", "int ok = 2;"),
                Map.of("old_string", "        run();", "new_string", "        go();"))));
        assertTrue(indexedAmbiguous.startsWith("ERROR:"), indexedAmbiguous);
        assertTrue(indexedAmbiguous.contains("edits[1].start_line"), indexedAmbiguous);
        assertTrue(indexedAmbiguous.contains("edits[1].end_line"), indexedAmbiguous);
    }

    @Test
    void showsActualCurrentLinesAroundStartLineWhenHintWindowMisses() throws IOException {
        StringBuilder content = new StringBuilder();
        for (int i = 1; i <= 80; i++) {
            if (i == 10 || i == 30) {
                content.append("    callTarget();\n");
            } else if (i == 60) {
                content.append("    alreadyRewrittenAtLine60();\n");
            } else {
                content.append("    // line ").append(i).append('\n');
            }
        }
        Files.writeString(workspace.resolve("Drawer.tsx"), content.toString());
        EditFileTool editor = new EditFileTool(new PathValidator(workspace));

        // 1. 其他行存在多处命中，但 start_line=60 处已改过 -> 必须回显 L60 附近实际内容（复现 G2 seq=533/539）
        String missedWindow = editor.execute(Map.of("path", "Drawer.tsx", "old_string", "    callTarget();",
            "new_string", "    callNew();", "start_line", 60));
        assertTrue(missedWindow.contains("在 start_line=60 附近未命中"), missedWindow);
        assertTrue(missedWindow.contains("start_line=60 附近实际内容"), missedWindow);
        assertTrue(missedWindow.contains("> 60:     alreadyRewrittenAtLine60();"), missedWindow);
        assertTrue(missedWindow.contains("[命中 1 @ L10]"), missedWindow);

        // 2. 全文件 0 命中但传入了 start_line=60 -> 同样回显 L60 附近实际内容
        String zeroMatch = editor.execute(Map.of("path", "Drawer.tsx", "old_string", "totallyMissingCall();",
            "new_string", "x();", "start_line", 60));
        assertTrue(zeroMatch.contains("start_line=60 附近实际内容"), zeroMatch);
        assertTrue(zeroMatch.contains("> 60:     alreadyRewrittenAtLine60();"), zeroMatch);

        // 3. start_line 超出文件总行数 -> 优雅回显末尾行并注明总行数
        String pastEof = editor.execute(Map.of("path", "Drawer.tsx", "old_string", "    callTarget();", "new_string",
            "    callNew();", "start_line", 200));
        assertTrue(pastEof.contains("超出文件总行数 80"), pastEof);
        assertTrue(pastEof.contains("80:     // line 80"), pastEof);

        // 4. replace_all=true 在指定行范围未命中时同样回显目标附近实际内容
        String replaceAllMiss = editor.execute(Map.of("path", "Drawer.tsx", "old_string", "    callTarget();",
            "new_string", "    callNew();", "start_line", 55, "end_line", 65, "replace_all", true));
        assertTrue(replaceAllMiss.contains("start_line=55 附近实际内容"), replaceAllMiss);
        assertTrue(replaceAllMiss.contains("60:     alreadyRewrittenAtLine60();"), replaceAllMiss);
    }

    @Test
    void retryHintNeverSuggestsWriteFileOnLargeFilesAndAllowsItOnSmallFiles() throws IOException {
        StringBuilder large = new StringBuilder();
        for (int i = 1; i <= 160; i++) {
            large.append("const line").append(i).append(" = ").append(i).append(";\n");
        }
        Files.writeString(workspace.resolve("Large.tsx"), large.toString());

        StringBuilder boundary = new StringBuilder();
        for (int i = 1; i <= 150; i++) {
            boundary.append("const b").append(i).append(" = ").append(i).append(";\n");
        }
        Files.writeString(workspace.resolve("Boundary150.tsx"), boundary.toString());

        EditFileTool editor = new EditFileTool(new PathValidator(workspace));

        // 超过 150 行的大文件（单文件与 files[] 批量）：绝不建议 write_file，统一建议 read_file
        String largeErr =
            editor.execute(Map.of("path", "Large.tsx", "old_string", "const nonexistent = 0;", "new_string", "x"));
        assertTrue(largeErr.contains("160 行") && largeErr.contains("read_file"), largeErr);
        assertFalse(largeErr.contains("write_file"), "超过 150 行的大文件绝不能提示改用 write_file：" + largeErr);

        ToolResult batchLargeErr = editor.executeResult(Map.of("files",
            List.of(Map.of("path", "Large.tsx", "old_string", "const nonexistent = 0;", "new_string", "x"))));
        assertTrue(batchLargeErr.text().contains("read_file"), batchLargeErr.text());
        assertFalse(batchLargeErr.text().contains("write_file"), batchLargeErr.text());

        // <= 150 行的小文件：保留 read_file 与小文件 write_file 选项
        String smallErr = editor
            .execute(Map.of("path", "Boundary150.tsx", "old_string", "const nonexistent = 0;", "new_string", "x"));
        assertTrue(smallErr.contains("read_file") && smallErr.contains("write_file"), smallErr);
    }

    @Test
    void emptyOldStringErrorRespectsFileSizeThreshold() throws IOException {
        StringBuilder small = new StringBuilder();
        for (int i = 1; i <= 150; i++) {
            small.append("const s").append(i).append(" = ").append(i).append(";\n");
        }
        Files.writeString(workspace.resolve("Small150.ts"), small.toString());

        StringBuilder boundaryLarge = new StringBuilder(small);
        boundaryLarge.append("const s151 = 151;\n");
        Files.writeString(workspace.resolve("Large151.ts"), boundaryLarge.toString());

        EditFileTool editor = new EditFileTool(new PathValidator(workspace));

        // <= 150 行：保留整文件重写可改用 write_file 的引导
        String smallEmptyErr =
            editor.execute(Map.of("path", "Small150.ts", "old_string", "", "new_string", "// header\n"));
        assertTrue(smallEmptyErr.startsWith("ERROR:"), smallEmptyErr);
        assertTrue(smallEmptyErr.contains("1–3 行上下文作为锚点"), smallEmptyErr);
        assertTrue(smallEmptyErr.contains("如需整文件重写，请改用 write_file。"), smallEmptyErr);

        // > 150 行（单文件与 files[] 批量）：只引导 read_file + 1-3 行锚点，绝不建议 write_file
        String largeEmptyErr =
            editor.execute(Map.of("path", "Large151.ts", "old_string", "", "new_string", "// header\n"));
        assertTrue(largeEmptyErr.startsWith("ERROR:"), largeEmptyErr);
        assertTrue(largeEmptyErr.contains("151 行"), largeEmptyErr);
        assertTrue(largeEmptyErr.contains("read_file"), largeEmptyErr);
        assertTrue(largeEmptyErr.contains("1–3 行上下文作为锚点"), largeEmptyErr);
        assertFalse(largeEmptyErr.contains("write_file"),
            "超过 150 行文件的空 old_string 报错绝不能建议 write_file：" + largeEmptyErr);

        ToolResult batchLargeEmptyErr = editor.executeResult(
            Map.of("files", List.of(Map.of("path", "Large151.ts", "old_string", "", "new_string", "// header\n"))));
        assertTrue(batchLargeEmptyErr.text().contains("read_file"), batchLargeEmptyErr.text());
        assertFalse(batchLargeEmptyErr.text().contains("write_file"), batchLargeEmptyErr.text());
    }

    @Test
    void detectsOscillationAcrossApplyPatchAndEditFileWithoutFalsePositivesOnFailedEdits() throws IOException {
        Path target = workspace.resolve("src/Filter.java");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "class Filter {\n    String glob = \"/*.txt\";\n}\n");

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        new ReadFileTool(paths, reads).execute(Map.of("path", "src/Filter.java"));
        // 共享同一个 ReadTracker 时，EditFileTool 与 ApplyPatchTool 自动共享同一个 EditOscillationTracker
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), reads);
        ApplyPatchTool patcher = new ApplyPatchTool(paths, SnapshotSink.none(), reads);

        String toB = """
            *** Begin Patch
            *** Update File: src/Filter.java
            -    String glob = "/*.txt";
            +    String glob = "*.txt";
            *** End Patch
            """;
        String toA = """
            *** Begin Patch
            *** Update File: src/Filter.java
            -    String glob = "*.txt";
            +    String glob = "/*.txt";
            *** End Patch
            """;

        // 1: A -> B（无告警）
        ToolResult step1 = patcher.executeResult(Map.of("patch", toB));
        assertFalse(step1.text().contains(EditOscillationTracker.OSCILLATION_MARKER), step1.text());

        // 2: B -> A（单次撤销，无告警）
        ToolResult step2 = patcher.executeResult(Map.of("patch", toA));
        assertFalse(step2.text().contains(EditOscillationTracker.OSCILLATION_MARKER), step2.text());

        // 失败编辑不污染振荡历史
        String failed =
            editor.execute(Map.of("path", "src/Filter.java", "old_string", "no such line", "new_string", "x"));
        assertTrue(failed.startsWith("ERROR:"), failed);

        // 3: 跨工具用 edit_file 再次 A -> B（构成 A->B->A->B，触发精确告警！）
        String step3 = editor.execute(Map.of("path", "src/Filter.java", "old_string", "String glob = \"/*.txt\";",
            "new_string", "String glob = \"*.txt\";"));
        assertTrue(step3.contains(EditOscillationTracker.OSCILLATION_MARKER), step3);
        assertTrue(step3.contains("文件 src/Filter.java 的内容在最近几次编辑中反复在相同版本间来回切换（A→B→A→B）"), step3);

        // 4: 再用 apply_patch 切回 A（持续振荡，继续告警）
        ToolResult step4 = patcher.executeResult(Map.of("patch", toA));
        assertTrue(step4.text().contains(EditOscillationTracker.OSCILLATION_MARKER), step4.text());

        // 5: 改成新版本 C（跳出振荡循环，告警消除）
        String step5 = editor.execute(Map.of("path", "src/Filter.java", "old_string", "String glob = \"/*.txt\";",
            "new_string", "String glob = \"**/*.txt\";"));
        assertFalse(step5.contains(EditOscillationTracker.OSCILLATION_MARKER), step5);

        // 6: 显式注入自定义 tracker 在多文件批量编辑中同样生效
        EditOscillationTracker custom = new EditOscillationTracker();
        EditFileTool batchTool =
            new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), PostEditDiagnostics.none(), custom);
        Path other = workspace.resolve("src/Other.java");
        Files.writeString(other, "class Other { int n = 1; }\n");
        assertFalse(batchTool
            .execute(Map.of("files",
                List.of(Map.of("path", "src/Other.java", "old_string", "int n = 1;", "new_string", "int n = 2;"))))
            .contains(EditOscillationTracker.OSCILLATION_MARKER));
        assertFalse(batchTool
            .execute(Map.of("files",
                List.of(Map.of("path", "src/Other.java", "old_string", "int n = 2;", "new_string", "int n = 1;"))))
            .contains(EditOscillationTracker.OSCILLATION_MARKER));
        String batchOsc = batchTool.execute(Map.of("files",
            List.of(Map.of("path", "src/Other.java", "old_string", "int n = 1;", "new_string", "int n = 2;"))));
        assertTrue(
            batchOsc.contains(EditOscillationTracker.OSCILLATION_MARKER) && batchOsc.contains("文件 src/Other.java"),
            batchOsc);
    }

    @Test
    void adaptiveLineHintDisambiguatesDriftedStartLineAndSurfacesLineShiftDelta() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 140; i++) {
            if (i == 10 || i == 35 || i == 110) {
                sb.append("    performAction();\n");
            } else {
                sb.append("    // pad ").append(i).append('\n');
            }
        }
        Path file = workspace.resolve("Adaptive.java");
        Files.writeString(file, sb.toString());
        EditFileTool editor = new EditFileTool(new PathValidator(workspace));

        // 1. 两个候选均在 30 行内（L10 与 L35），start_line=14 距 L10=4、距 L35=21（>=2x 且 >=15 行差）-> 精准命中 L10
        String adaptiveWithin30 = editor.execute(Map.of("path", "Adaptive.java", "old_string", "    performAction();",
            "new_string",
            "    performFirst();\n    extra1();\n    extra2();\n    extra3();\n    extra4();\n    extra5();\n    extra6();",
            "start_line", 14));
        assertTrue(adaptiveWithin30.startsWith("已修改 Adaptive.java"), adaptiveWithin30);
        assertTrue(adaptiveWithin30.contains("（下游行号偏移 +6）"), "行数增加应明示下游行号偏移 +6：" + adaptiveWithin30);

        // 2. 上次新增 6 行后，原 L110 实际在 L116；模型仍给旧行号 start_line=96（距 L116=20<=30，距 L41=55>=40且差35>=15）-> 命中 L116
        String driftedBy20 = editor.execute(Map.of("path", "Adaptive.java", "old_string", "    performAction();",
            "new_string", "    performLast();", "start_line", 96));
        assertTrue(driftedBy20.startsWith("已修改 Adaptive.java"), driftedBy20);
        assertFalse(driftedBy20.contains("下游行号偏移"), "行数不变不应输出行号偏移：" + driftedBy20);

        // 3. 缩减 4 行时明示（下游行号偏移 -4）
        String shrunk = editor.execute(Map.of("path", "Adaptive.java", "old_string",
            "    extra1();\n    extra2();\n    extra3();\n    extra4();\n    extra5();", "new_string",
            "    extraCombined();"));
        assertTrue(shrunk.startsWith("已修改 Adaptive.java"), shrunk);
        assertTrue(shrunk.contains("（下游行号偏移 -4）"), "行数减少应明示下游行号偏移 -4：" + shrunk);

        // 4. 两个近距离命中无法按 2x + 15 行拉开差距时仍严格报歧义，绝不猜测
        Path closeFile = workspace.resolve("Close.java");
        StringBuilder close = new StringBuilder();
        for (int i = 1; i <= 50; i++) {
            close.append(i == 10 || i == 35 ? "    dup();\n" : "    // line " + i + "\n");
        }
        Files.writeString(closeFile, close.toString());
        String ambiguous = editor.execute(
            Map.of("path", "Close.java", "old_string", "    dup();", "new_string", "    one();", "start_line", 18));
        assertTrue(ambiguous.startsWith("ERROR:") && ambiguous.contains("仍匹配到多处"), ambiguous);
    }
}
