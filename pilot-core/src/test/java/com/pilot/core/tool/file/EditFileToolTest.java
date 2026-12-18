package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class EditFileToolTest {
    @TempDir
    Path workspace;

    private EditFileTool tool;

    @BeforeEach
    void setUp() {
        tool = new EditFileTool(new PathValidator(workspace));
    }

    @Test
    void missingOldStringIncludesClosestLines() throws IOException {
        Files.writeString(workspace.resolve("sample.txt"), "header\n  useful target line\nfooter\n");

        String result =
            tool.execute(Map.of("path", "sample.txt", "old_string", "useful target lnie", "new_string", "replacement"));

        assertTrue(result.contains("最接近的文件片段"), result);
        assertTrue(result.contains("2:   useful target line"), result);
    }

    @Test
    void closestExcerptUsesFullMultiLineContextInsteadOfOnlyFirstLine() throws IOException {
        Files.writeString(workspace.resolve("Client.java"), """
            class Client {
                void sync() {
                    try {
                        callSync();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw syncError(e);
                    }
                }
                void stream() {
                    try {
                        callStream();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw streamError(e);
                    } catch (IOException e) {
                        // 流式响应读到一半断开
                        throw ioError(e);
                    }
                }
            }
            """);

        String result = tool.execute(Map.of("path", "Client.java", "old_string",
            "} catch (InterruptedException e) {\n        Thread.currentThread().interrupt();\n        throw streamError(e);\n    } catch (IOException e) {\n        // 流式响应读到一半断开\n        throw wrongName(e);",
            "new_string", "fixed"));

        assertTrue(result.contains("streamError"), "多行失配片段应命中真正所在的 stream 方法而不是第 1 个同名 catch：" + result);
        assertTrue(result.contains("流式响应读到一半断开"), result);
    }

    @Test
    void multiMatchReportsLineNumbersAndSuccessReportsResultLineRanges() throws IOException {
        Files.writeString(workspace.resolve("dup.txt"), "a\nval = 1;\nb\nval = 1;\nc\n");

        String dup = tool.execute(Map.of("path", "dup.txt", "old_string", "val = 1;", "new_string", "val = 2;"));
        assertTrue(dup.contains("匹配到多处") && dup.contains("2、4"), dup);

        String ok = tool.execute(Map.of("path", "dup.txt", "old_string", "b\nval = 1;", "new_string", "b\nval = 2;"));
        assertTrue(ok.contains("L3-L4"), "成功修改后应回传变更行段：" + ok);
    }

    @Test
    void replacesUniqueTailInFileLargerThanFormerCeiling() throws IOException {
        Path file = workspace.resolve("big.txt");
        byte[] prefix = "a".repeat(512 * 1024).getBytes(StandardCharsets.UTF_8);
        Files.write(file, prefix);
        Files.writeString(file, "\nUNIQUE_TAIL\n", StandardOpenOption.APPEND);

        String result = tool.execute(Map.of("path", "big.txt", "old_string", "UNIQUE_TAIL", "new_string", "DONE"));

        assertTrue(result.startsWith("已修改 "), result);
        String updated = Files.readString(file);
        assertTrue(updated.endsWith("\nDONE\n"), updated.substring(updated.length() - 20));
        assertEquals(-1, updated.indexOf("UNIQUE_TAIL"));
    }

    @Test
    void editingToolsShareTheSizeAndBinaryChecks() throws IOException {
        Path file = workspace.resolve("共享 样本.txt");
        var paths = new PathValidator(workspace);
        var patch = new ApplyPatchTool(paths, SnapshotSink.none(), ReadGuard.allowAll());
        var replacement = Map.<String, Object>of("path", file.getFileName().toString(), "old_string", "before",
            "new_string", "after");
        var patchArgs = Map.<String, Object>of("patch", """
            *** Begin Patch
            *** Update File: 共享 样本.txt
            @@
            -before
            +after
            *** End Patch
            """);

        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[] {1}), EditableText.MAX_BYTES);
        }
        assertEquals("ERROR: 文件过大（上限 32MB），无法整份替换。", tool.execute(replacement));
        assertTrue(patch.execute(patchArgs).contains("文件过大（上限 32MB）"));
        assertEquals(EditableText.MAX_BYTES + 1L, Files.size(file));

        byte[] binary = {1, 0, 2};
        Files.write(file, binary);
        assertTrue(tool.execute(replacement).startsWith("ERROR: 二进制文件，无法编辑"));
        assertTrue(patch.execute(patchArgs).startsWith("ERROR: 二进制文件，无法修改"));
        assertArrayEquals(binary, Files.readAllBytes(file));
    }

    /** DSH/Antigravity 语义：唯一 old_string 本身就是定位约束，本次运行没读过的文件也允许精确编辑。 */
    @Test
    void allowsUnreadUniqueEdit() throws IOException {
        Path file = workspace.resolve("sample.txt");
        Files.writeString(file, "header\ntarget line\nfooter\n");
        EditFileTool editor = new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), new ReadTracker());

        String edited =
            editor.execute(Map.of("path", "sample.txt", "old_string", "target line", "new_string", "replaced"));

        assertTrue(edited.startsWith("已修改 "), edited);
        assertEquals("header\nreplaced\nfooter\n", Files.readString(file));
    }

    @Test
    void ambiguousUnreadEditIsRejected() throws IOException {
        Path file = workspace.resolve("sample.txt");
        String original = "target line\ntarget line\n";
        Files.writeString(file, original);
        EditFileTool editor = new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), new ReadTracker());

        String denied =
            editor.execute(Map.of("path", "sample.txt", "old_string", "target line", "new_string", "replaced"));

        assertTrue(denied.startsWith("ERROR"), denied);
        assertTrue(denied.contains("匹配") || denied.contains("唯一") || denied.contains("多处"), denied);
        assertEquals(original, Files.readString(file), "歧义匹配不得改动文件");
    }

    @Test
    void partialReadAllowsMonotonicUniqueEditsWhileKeepingAtomicBatchAndStaleGuard() throws IOException {
        Path file = workspace.resolve("partial.txt");
        String original = "\uFEFFone\r\ntwo\r\nthree\r\nfour\r\n";
        Files.writeString(file, original);
        var paths = new PathValidator(workspace);
        var tracker = new ReadTracker();
        var reader = new ReadFileTool(paths, tracker);
        var editor = new EditFileTool(paths, SnapshotSink.none(), tracker);
        reader.execute(Map.of("path", "partial.txt", "line_count", 2));

        // 含无效 old_string 的批量替换仍保持原子回滚，不写半成品
        var badBatch = Map.<String, Object>of("path", "partial.txt", "edits", List.of(
            Map.of("old_string", "one", "new_string", "start"), Map.of("old_string", "missing", "new_string", "end")));
        assertTrue(editor.execute(badBatch).startsWith("ERROR"));
        assertEquals(original, Files.readString(file));

        // 局部读取后对同文件其他行的唯一 old_string 替换保持单调放行（不比未读文件更受限）
        var batch = Map.<String, Object>of("path", "partial.txt", "edits",
            List.of(Map.of("old_string", "one", "new_string", "start\nmiddle"),
                Map.of("old_string", "four", "new_string", "end")));
        assertTrue(editor.execute(batch).startsWith("已修改"));
        assertEquals("\uFEFFstart\r\nmiddle\r\ntwo\r\nthree\r\nend\r\n", Files.readString(file));
        assertTrue(
            editor.execute(Map.of("path", "partial.txt", "old_string", "end", "new_string", "END")).startsWith("已修改"));
    }

    @Test
    void detectsExternalRewriteAfterTheEditWasPrepared() throws IOException {
        Path file = workspace.resolve("conflict.txt");
        Files.writeString(file, "original\n");
        var paths = new PathValidator(workspace);
        var tracker = new ReadTracker();
        new ReadFileTool(paths, tracker).execute(Map.of("path", "conflict.txt"));
        var editor = new EditFileTool(paths, target -> {
            try {
                Files.writeString(target, "external\n");
            } catch (IOException error) {
                throw new AssertionError(error);
            }
        }, tracker);
        String denied = editor.execute(Map.of("path", "conflict.txt", "old_string", "original", "new_string", "mine"));
        assertTrue(denied.startsWith("ERROR") && denied.contains("read_file"), denied);
        assertEquals("external\n", Files.readString(file));
    }

    /** 刚创建或刚编辑过的文件视为已读：连续编辑不被误伤。 */
    @Test
    void treatsJustWrittenFileAsObserved() throws IOException {
        ReadTracker reads = new ReadTracker();
        CreateFileTool creator = new CreateFileTool(new PathValidator(workspace), SnapshotSink.none(), reads);
        EditFileTool editor = new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), reads);

        assertTrue(creator.execute(Map.of("path", "fresh.txt", "content", "one\ntwo\n")).startsWith("已创建 "));

        String edited = editor.execute(Map.of("path", "fresh.txt", "old_string", "two", "new_string", "TWO"));
        assertTrue(edited.startsWith("已修改 "), edited);

        // 编辑过一次之后，紧接着再改也不需要重读
        String again = editor.execute(Map.of("path", "fresh.txt", "old_string", "TWO", "new_string", "2"));
        assertTrue(again.startsWith("已修改 "), again);
    }

    /** allowAll 是测试与未装配场景的默认值：行为与改造前完全一致。 */
    @Test
    void allowAllGuardKeepsLegacyBehavior() throws IOException {
        Files.writeString(workspace.resolve("legacy.txt"), "before\n");

        String result = new EditFileTool(new PathValidator(workspace))
            .execute(Map.of("path", "legacy.txt", "old_string", "before", "new_string", "after"));

        assertTrue(result.startsWith("已修改 "), result);
    }

    @Test
    void appliesDisjointEditsAgainstOriginalFileInOneWrite() throws IOException {
        Path file = workspace.resolve("sample.txt");
        Files.writeString(file, "\uFEFFfirst\r\nkeep\r\nlast\r\n");

        String result = tool
            .execute(Map.of("path", "sample.txt", "edits", List.of(Map.of("old_string", "last", "new_string", "end"),
                Map.of("old_string", "first", "new_string", "start"))));

        assertTrue(result.contains("替换 2 处"), result);
        assertEquals("\uFEFFstart\r\nkeep\r\nend\r\n", Files.readString(file));
    }

    @Test
    void editWritesCodeCleanlyWithoutBuiltinMagicHint() throws IOException {
        Files.writeString(workspace.resolve("Order.java"), "class Order {\n    int value = 1;\n}\n");

        String result = tool.execute(Map.of("path", "Order.java", "old_string", "int value = 1;", "new_string",
            "int value = 1;\n    int timeout = 86400;"));

        assertTrue(result.contains("已修改"), result);
        assertFalse(result.contains("[代码质量提醒]"), "内置魔法值扫描已迁至 LintGate，编辑工具本身不再附带旧提醒: " + result);
        assertTrue(Files.readString(workspace.resolve("Order.java")).contains("86400"));
    }

    @Test
    void missingPathProvidesMinimalExamplesAndFilesAcceptsCommonPathAliases() throws IOException {
        String missingPath = tool.execute(Map.of("old_string", "before", "new_string", "after"));
        assertTrue(missingPath.contains("缺少参数 path"), missingPath);
        assertTrue(missingPath.contains("\"path\"") && missingPath.contains("\"files\""), missingPath);

        Files.writeString(workspace.resolve("a.txt"), "alpha\n");
        Files.writeString(workspace.resolve("b.txt"), "beta\n");
        String aliased = tool
            .execute(Map.of("files", List.of(Map.of("filename", "a.txt", "old_string", "alpha", "new_string", "ALPHA"),
                Map.of("relative_path", "b.txt", "old_string", "beta", "new_string", "BETA"))));
        assertTrue(aliased.contains("2 个文件"), aliased);
        assertEquals("ALPHA\n", Files.readString(workspace.resolve("a.txt")));
        assertEquals("BETA\n", Files.readString(workspace.resolve("b.txt")));

        String missingInBatch = tool.execute(Map.of("files", List.of(Map.of("old_string", "x", "new_string", "y"))));
        assertTrue(missingInBatch.contains("files[0] 缺少非空 path") && missingInBatch.contains("edits"), missingInBatch);
    }

    @Test
    void rejectedBatchLeavesFileUntouched() throws IOException {
        Path file = workspace.resolve("sample.txt");
        String original = "header\nvalue\nfooter\n";
        Files.writeString(file, original);

        String missing = tool.execute(
            Map.of("path", "sample.txt", "edits", List.of(Map.of("old_string", "header", "new_string", "title"),
                Map.of("old_string", "absent", "new_string", "other"))));
        assertTrue(missing.contains("edits[1] 未找到"), missing);
        assertEquals(original, Files.readString(file));

        String overlap = tool.execute(
            Map.of("path", "sample.txt", "edits", List.of(Map.of("old_string", "header\nvalue", "new_string", "first"),
                Map.of("old_string", "value", "new_string", "second"))));
        assertTrue(overlap.contains("重叠或嵌套"), overlap);
        assertEquals(original, Files.readString(file));
    }

    @Test
    void failedEditReportsExactMismatchColumnAndAllowsImmediateReread() throws IOException {
        Path file = workspace.resolve("regex.ts");
        Files.writeString(file, "const a = 1;\nconst re = /^!\\[[^\\]\\n]*\\]\\([^\\)\\s]+\\)/;\nconst b = 2;\n");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(paths, reads);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), reads);

        assertTrue(reader.execute(Map.of("path", "regex.ts")).contains("const re ="));
        // 故意少写一个反斜杠（[^)\s]+ vs [^\)\s]+）
        String error = editor.execute(Map.of("path", "regex.ts", "old_string",
            "const re = /^!\\[[^\\]\\n]*\\]\\([^)\\s]+\\)/;", "new_string", "const re = /x/;"));
        assertTrue(error.contains("首次不一致：第 2 行"), error);
        assertTrue(error.contains("文件：") && error.contains("传入："), error);
        // 失配后立即重读同一区间，不得被 ReadTracker 去重拦截
        String reread = reader.execute(Map.of("path", "regex.ts", "start_line", 1, "line_count", 10));
        assertFalse(reread.contains("文件未变化"), "编辑失配后应允许立即重读核对原文: " + reread);
        assertTrue(reread.contains("const re ="), reread);
    }

    @Test
    void preservesGb18030AndUtf16LeEncodingOnReadAndEdit() throws IOException {
        Charset gb = Charset.forName("GB18030");
        Path gbFile = workspace.resolve("legacy-gb.txt");
        Files.write(gbFile, "配置项=旧值\n保留中文注释\n".getBytes(gb));

        Path utf16File = workspace.resolve("legacy-u16.txt");
        byte[] u16Body = "title=旧标题\nbody=正文\n".getBytes(StandardCharsets.UTF_16LE);
        byte[] u16WithBom = new byte[2 + u16Body.length];
        u16WithBom[0] = (byte)0xFF;
        u16WithBom[1] = (byte)0xFE;
        System.arraycopy(u16Body, 0, u16WithBom, 2, u16Body.length);
        Files.write(utf16File, u16WithBom);

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(paths, reads);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), reads);

        String gbRead = reader.execute(Map.of("path", "legacy-gb.txt"));
        assertTrue(gbRead.contains("配置项=旧值"), gbRead);
        String gbEdit = editor.execute(Map.of("path", "legacy-gb.txt", "old_string", "旧值", "new_string", "新值"));
        assertTrue(gbEdit.contains("已修改"), gbEdit);
        assertEquals("配置项=新值\n保留中文注释\n", new String(Files.readAllBytes(gbFile), gb));

        String u16Read = reader.execute(Map.of("path", "legacy-u16.txt"));
        assertTrue(u16Read.contains("title=旧标题"), u16Read);
        String u16Edit = editor.execute(Map.of("path", "legacy-u16.txt", "old_string", "旧标题", "new_string", "新标题"));
        assertTrue(u16Edit.contains("已修改"), u16Edit);
        byte[] updatedU16 = Files.readAllBytes(utf16File);
        assertEquals((byte)0xFF, updatedU16[0]);
        assertEquals((byte)0xFE, updatedU16[1]);
        assertEquals("title=新标题\nbody=正文\n",
            new String(updatedU16, 2, updatedU16.length - 2, StandardCharsets.UTF_16LE));
    }

    @Test
    void fuzzyAnchorLocatesLeadingModifierDiffWithGenerousContextAndRejectsUnrelatedSearch() throws IOException {
        StringBuilder lines = new StringBuilder();
        lines.append("package demo;\n\n");
        for (int i = 1; i <= 15; i++) {
            lines.append("    // filler line ").append(i).append("\n");
        }
        lines.append("""
                public void processCheckoutOrder(String orderId, int retries) {
                    int attempt = 0;
                    while (attempt < retries) {
                        attempt++;
                    }
                }
            """);
        for (int i = 1; i <= 15; i++) {
            lines.append("    // trailing line ").append(i).append("\n");
        }
        Files.writeString(workspace.resolve("Checkout.java"), lines.toString());

        // 首词修饰符不同（private vs public），3-gram 相似度仍必须精准命中并回显前后 6 行真实上下文
        String modifierDiff = tool.execute(Map.of("path", "Checkout.java", "old_string",
            "private void processCheckoutOrder(String orderId, int retries) {\n    int attempt = 0;", "new_string",
            "fixed"));
        assertTrue(modifierDiff.contains("最接近的文件片段"), modifierDiff);
        assertTrue(modifierDiff.contains("18:     public void processCheckoutOrder(String orderId, int retries) {"),
            modifierDiff);
        assertTrue(modifierDiff.contains("12:     // filler line 10"), "应回显命中前 6 行上下文：" + modifierDiff);
        assertTrue(modifierDiff.contains("25:     // trailing line 2"), "应回显命中后 6 行上下文：" + modifierDiff);

        // 完全不存在的无关文本不得胡乱推荐第 1 行
        String unrelated = tool.execute(Map.of("path", "Checkout.java", "old_string",
            "quantumEntanglementMatrixSolver(alpha, omega)", "new_string", "x"));
        assertTrue(unrelated.contains("未找到高相似度片段"), unrelated);
        assertFalse(unrelated.contains("1: package demo;"), "低于相似度阈值时绝不盲目回显第 1 行：" + unrelated);
    }

    @Test
    void multiMatchIncludesOneLineDistinguishingContextForEachHit() throws IOException {
        Files.writeString(workspace.resolve("Handlers.java"), """
            class Handlers {
                void first() {
                    runTask();
                }
                void second() {
                    runTask();
                }
            }
            """);

        String dup = tool.execute(
            Map.of("path", "Handlers.java", "old_string", "        runTask();", "new_string", "        runFast();"));
        assertTrue(dup.contains("匹配到多处") && dup.contains("3、6"), dup);
        assertTrue(dup.contains("[命中 1 @ L3]") && dup.contains("2:     void first() {")
            && dup.contains("> 3:         runTask();"), dup);
        assertTrue(dup.contains("[命中 2 @ L6]") && dup.contains("5:     void second() {")
            && dup.contains("> 6:         runTask();"), dup);
    }

    @Test
    void largeFileFuzzyAnchorFinishesQuicklyAndPinpointsDeepTargetLine() throws IOException {
        StringBuilder huge = new StringBuilder();
        for (int i = 1; i <= 5_000; i++) {
            if (i == 4_200) {
                huge.append("    public InvoiceResult reconcileLedgerBalance(AccountId accountId, Money delta) {\n");
            } else {
                huge.append("    int placeholderField").append(i).append(" = ").append(i).append(";\n");
            }
        }
        Files.writeString(workspace.resolve("HugeLedger.java"), huge.toString());

        long started = System.nanoTime();
        String result = tool.execute(Map.of("path", "HugeLedger.java", "old_string",
            "private InvoiceResult reconcileLedgerBalance(AccountId accountId, Money delta) {", "new_string", "fixed"));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertTrue(result.contains("4200:     public InvoiceResult reconcileLedgerBalance"), result);
        assertTrue(elapsedMs < 1_000L, "5000 行大文件模糊锚点定位应在亚秒内完成，实际 " + elapsedMs + "ms");
    }

    @Test
    void commonShortLinesDoNotBypassSimilarityThresholdOnUnrelatedSearch() throws IOException {
        Files.writeString(workspace.resolve("ShortLines.ts"), """
            function init() {
                try {
                    boot();
                } catch (e) {
                    log(e);
                }
                register(() => {
                    noop();
                });
            }
            """);

        String unrelatedTry = tool.execute(Map.of("path", "ShortLines.ts", "old_string",
            "private void unrelatedQuantumDispatch() { try { solveHyperCube(); } }", "new_string", "x"));
        assertTrue(unrelatedTry.contains("未找到高相似度片段"), "短行 try { 不得击穿相似度阈值导致胡乱推荐：" + unrelatedTry);
        assertFalse(unrelatedTry.contains("2:     try {"), unrelatedTry);

        String unrelatedBrace = tool.execute(Map.of("path", "ShortLines.ts", "old_string",
            "dispatchCompletelyDifferentPipeline(alpha, beta, () => { runOther(); });", "new_string", "y"));
        assertTrue(unrelatedBrace.contains("未找到高相似度片段"), "短行 }); 不得击穿相似度阈值导致胡乱推荐：" + unrelatedBrace);
    }

    @Test
    void acceptsPathAliasesMultiFileEditsArrayAndGuidesMisroutedPlanPayload() throws IOException {
        Files.writeString(workspace.resolve("a.txt"), "alpha=1\n");
        Files.writeString(workspace.resolve("b.txt"), "beta=1\n");

        // 别名 targetFile / file
        String aliasRes = tool.execute(Map.of("targetFile", "a.txt", "old_string", "alpha=1", "new_string", "alpha=2"));
        assertTrue(aliasRes.contains("已修改"), aliasRes);
        assertEquals("alpha=2\n", Files.readString(workspace.resolve("a.txt")));

        // 跨文件放在 edits 数组且每项自带 path/file_path
        Map<String, Object> multiFileEdits =
            Map.of("edits", List.of(Map.of("file", "a.txt", "old_string", "alpha=2", "new_string", "alpha=3"),
                Map.of("file_path", "b.txt", "old_string", "beta=1", "new_string", "beta=2")));
        assertEquals(List.of("a.txt", "b.txt"), tool.writtenPaths(multiFileEdits));
        String batchRes = tool.execute(multiFileEdits);
        assertTrue(batchRes.contains("2 个文件") || batchRes.contains("已批量修改"), batchRes);
        assertEquals("alpha=3\n", Files.readString(workspace.resolve("a.txt")));
        assertEquals("beta=2\n", Files.readString(workspace.resolve("b.txt")));

        // 复现 batch1-java 真实误路由载荷：将 update_plan 的 explanation/plan 误传给 edit_file
        String planErr = tool.execute(
            Map.of("explanation", "已定位缺陷", "plan", List.of(Map.of("step", "修复联系方式脱敏", "status", "in_progress"))));
        assertTrue(planErr.contains("update_plan"), planErr);
    }

    @Test
    void allowsEmptyOldStringToInitializeZeroByteFileAndGuidesInsertOnNonEmptyFile() throws IOException {
        Path emptyInit = Files.createFile(workspace.resolve("__init__.py"));
        Path existingNonEmpty = Files.writeString(workspace.resolve("app.py"), "x = 1\n");
        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(paths, reads);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), reads);

        // 1. 先读 0 字节空文件再以 old_string="" 初始化内容，成功落盘且支持后续增量编辑
        assertTrue(reader.execute(Map.of("path", "__init__.py")).contains("空文件"));
        String initResult = editor.execute(
            Map.of("path", "__init__.py", "old_string", "", "new_string", "from .core import run\n__all__ = ['run']\n"));
        assertTrue(initResult.startsWith("已修改 "), initResult);
        assertTrue(initResult.contains("L1-L2"), initResult);
        assertEquals("from .core import run\n__all__ = ['run']\n", Files.readString(emptyInit));

        String followUp = editor.execute(Map.of("path", "__init__.py", "old_string", "__all__ = ['run']",
            "new_string", "__all__ = ['run', 'stop']"));
        assertTrue(followUp.startsWith("已修改 "), followUp);
        assertEquals("from .core import run\n__all__ = ['run', 'stop']\n", Files.readString(emptyInit));

        // 2. 空文件上 old_string="" 且 new_string="" 仍作为空操作拒绝
        Path stillEmpty = Files.createFile(workspace.resolve("blank.txt"));
        String noOp = editor.execute(Map.of("path", "blank.txt", "old_string", "", "new_string", ""));
        assertTrue(noOp.startsWith("ERROR:") && noOp.contains("完全相同"), noOp);
        assertEquals("", Files.readString(stillEmpty));

        // 3. 空文件上不允许在 edits 数组里放多个 old_string="" 项
        String multiEmpty = editor.execute(Map.of("path", "blank.txt", "edits",
            List.of(Map.of("old_string", "", "new_string", "a\n"), Map.of("old_string", "", "new_string", "b\n"))));
        assertTrue(multiEmpty.startsWith("ERROR:") && multiEmpty.contains("单个 old_string=\"\""), multiEmpty);
        assertEquals("", Files.readString(stillEmpty));

        // 4. 非空文件上 old_string="" 返回明确可执行的锚点插入/write_file 提示，绝不修改磁盘
        String nonEmptyErr =
            editor.execute(Map.of("path", "app.py", "old_string", "", "new_string", "y = 2\n"));
        assertTrue(nonEmptyErr.startsWith("ERROR:"), nonEmptyErr);
        assertTrue(nonEmptyErr.contains("1–3 行上下文"), nonEmptyErr);
        assertTrue(nonEmptyErr.contains("write_file"), nonEmptyErr);
        assertEquals("x = 1\n", Files.readString(existingNonEmpty));

        // 5. 跨文件 files 批量编辑同样支持初始化 0 字节文件并容忍空顶层 path=""
        String batchInit = editor.execute(Map.of("path", "", "files",
            List.of(Map.of("path", "blank.txt", "old_string", "", "new_string", "initialized\n"),
                Map.of("path", "app.py", "old_string", "x = 1", "new_string", "x = 2"))));
        assertTrue(batchInit.contains("已原子提交 2 个文件"), batchInit);
        assertEquals("initialized\n", Files.readString(stillEmpty));
        assertEquals("x = 2\n", Files.readString(existingNonEmpty));
    }
}
