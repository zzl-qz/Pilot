package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.edit.LineFingerprint;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class ReadFileToolTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReadFileToolTest.class);

    @TempDir
    Path workspace;

    private ReadFileTool tool;

    @BeforeEach
    void setUp() {
        tool = new ReadFileTool(new PathValidator(workspace));
    }

    @Test
    void returnsContentWithLineNumbers() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "class App {\n  int x = 1;\n}\n");

        String result = tool.execute(Map.of("path", "App.java"));

        assertEquals("1 | class App {\n2 |   int x = 1;\n3 | }\n… 显示第 1 到第 3 行，文件共 3 行 …", result);
    }

    @Test
    void secondReadOfAnUnchangedFileDoesNotRepeatTheBody() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "class App {}\n");
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), new ReadTracker());

        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("class App"));
        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("未变化"));
        Files.writeString(workspace.resolve("App.java"), "class Changed {}\n");
        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("class Changed"));
    }

    @Test
    void aVersionChangeDuringReadDoesNotUnlockEdits() throws IOException {
        Path file = Files.writeString(workspace.resolve("App.java"), "class App { }\n");
        ReadGuard changing = new ReadGuard() {
            private boolean observed;
            private int calls;

            @Override
            public void observed(Path path) {
                observed = true;
            }

            @Override
            public boolean isObserved(Path path) {
                return observed;
            }

            @Override
            public String observationStamp(Path path) {
                return calls++ == 0 ? "old" : "new";
            }
        };
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), changing);
        String result = tracked.execute(Map.of("path", "App.java"));
        assertTrue(result.startsWith("ERROR") && result.contains("重新"), result);
        assertFalse(changing.isObserved(file));
    }

    @Test
    void editInvalidatesTheReadDedup() throws IOException {
        ReadTracker tracker = new ReadTracker();
        PathValidator paths = new PathValidator(workspace);
        ReadFileTool tracked = new ReadFileTool(paths, tracker);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), tracker);
        Files.writeString(workspace.resolve("App.java"), "class App {}\n");

        tracked.execute(Map.of("path", "App.java"));
        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("未变化"));
        String edited =
            editor.execute(Map.of("path", "App.java", "old_string", "class App {}", "new_string", "class Changed {}"));
        assertFalse(edited.startsWith("ERROR"), edited);
        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("class Changed"));
    }

    @Test
    void largeFileSequentialPaginationPastThreeSlicesAlwaysSucceeds() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 1200; i++) {
            body.append("line-").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("Large.java"), body.toString());
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), new ReadTracker());

        assertTrue(
            tracked.execute(Map.of("path", "Large.java", "start_line", 1, "line_count", 200)).contains("line-1"));
        assertTrue(
            tracked.execute(Map.of("path", "Large.java", "start_line", 201, "line_count", 200)).contains("line-201"));
        assertTrue(
            tracked.execute(Map.of("path", "Large.java", "start_line", 401, "line_count", 200)).contains("line-401"));
        String fourth = tracked.execute(Map.of("path", "Large.java", "start_line", 601, "line_count", 200));
        String fifth = tracked.execute(Map.of("path", "Large.java", "start_line", 801, "line_count", 200));
        String sixth = tracked.execute(Map.of("path", "Large.java", "start_line", 1001, "line_count", 200));

        assertTrue(fourth.contains("line-601"), fourth);
        assertFalse(fourth.startsWith("文件未变化"), fourth);
        assertTrue(fifth.contains("line-801"), fifth);
        assertTrue(sixth.contains("line-1001"), sixth);
    }

    @Test
    void highOverlapRereadIsDedupedWhileSmallOverlapAndCanonicalPathWork() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 500; i++) {
            body.append("row-").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("App.java"), body.toString());
        ReadTracker tracker = new ReadTracker();
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), tracker);

        assertTrue(tracked.execute(Map.of("path", "App.java", "start_line", 1, "line_count", 200)).contains("row-1"));
        // 85%+ 重叠且换一种相对路径写法，仍应命中去重并提示已交付区间
        String overlap = tracked.execute(Map.of("path", "./App.java", "start_line", 15, "line_count", 190));
        assertTrue(overlap.startsWith("文件未变化"), overlap);
        assertTrue(overlap.contains("1-200"), overlap);
        assertTrue(overlap.contains("201 | row-201") && overlap.contains("204 | row-204"), overlap);
        assertFalse(overlap.contains("200 | row-200"), overlap);
        String repeated = tracked.execute(Map.of("path", "App.java", "start_line", 201, "line_count", 4));
        assertTrue(repeated.contains("100%"), repeated);

        // 合法的 10% 上下文衔接分页应放行
        String next = tracked.execute(Map.of("path", "App.java", "start_line", 181, "line_count", 200));
        assertTrue(next.contains("row-380"), next);
        assertFalse(next.startsWith("文件未变化"), next);

        // 上下文压缩触发视图失效后允许重读 1-200
        tracker.invalidateDeliveredViews();
        String rereadAfterCompact = tracked.execute(Map.of("path", "App.java", "start_line", 1, "line_count", 200));
        assertTrue(rereadAfterCompact.contains("row-1"), rereadAfterCompact);
        assertFalse(rereadAfterCompact.startsWith("文件未变化"), rereadAfterCompact);
    }

    @Test
    void repeatedTinySlicesSucceedWithGentleHint() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 300; i++) {
            body.append("tiny-").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("Tiny.java"), body.toString());
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), new ReadTracker());

        String first = tracked.execute(Map.of("path", "Tiny.java", "start_line", 1, "line_count", 80));
        assertTrue(first.contains("tiny-1"), first);
        assertFalse(first.contains("建议增大 line_count"), "首次小窗读取不应误报提示: " + first);

        String second = tracked.execute(Map.of("path", "Tiny.java", "start_line", 81, "line_count", 80));
        assertTrue(second.contains("tiny-81"), second);
        assertTrue(second.contains("建议增大 line_count"), "连续第二次小窗微读应立即给出增大 line_count 提示: " + second);

        // 读到文件末尾的小文件不应触发微读提示
        Files.writeString(workspace.resolve("Small.java"), "s1\ns2\ns3\n");
        String small = tracked.execute(Map.of("path", "Small.java", "start_line", 1, "line_count", 50));
        assertTrue(small.contains("s1"), small);
        assertFalse(small.contains("建议增大 line_count"), small);
    }

    @Test
    void creatingAFileAllowsReadingAgain() throws IOException {
        ReadTracker tracker = new ReadTracker();
        PathValidator paths = new PathValidator(workspace);
        ReadFileTool tracked = new ReadFileTool(paths, tracker);
        Files.writeString(workspace.resolve("App.java"), "class App {}\n");
        assertTrue(tracked.execute(Map.of("path", "App.java")).contains("class App"));

        String created = new CreateFileTool(paths, SnapshotSink.none(), tracker)
            .execute(Map.of("path", "New.java", "content", "class New {}\n"));
        assertTrue(created.contains("已创建"), created);
        assertTrue(tracked.execute(Map.of("path", "New.java")).contains("class New"));
    }

    @Test
    void readsRequestedLineRangeAndReportsFileBounds() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "one\ntwo\nthree\nfour\nfive");

        String result = tool.execute(Map.of("path", "App.java", "start_line", 3, "line_count", 2));

        assertEquals("3 | three\n4 | four\n… 显示第 3 到第 4 行，文件共 5 行，后续内容未显示，从第 5 行继续 …", result);
    }

    @Test
    void rejectsInvalidLineRange() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "one");

        assertTrue(tool.execute(Map.of("path", "App.java", "start_line", 0)).startsWith("ERROR: 参数 start_line"));
        assertTrue(tool.execute(Map.of("path", "App.java", "line_count", 1.5)).startsWith("ERROR: 参数 line_count"));
    }

    @Test
    void reportsMissingFile() {
        String result = tool.execute(Map.of("path", "missing.txt"));

        assertTrue(result.startsWith("ERROR: 文件不存在"), result);
    }

    @Test
    void suggestsSiblingCandidateWhenFileMovedOrWrongPackageGuessed() throws IOException {
        Path realDir = Files.createDirectories(workspace.resolve("gateway/src/main/java/config"));
        Files.writeString(realDir.resolve("GatewayOptions.java"), "class GatewayOptions {}\n");
        Files.writeString(workspace.resolve(".env"), "SECRET=123\n");

        String result = tool.execute(Map.of("path", "gateway/src/main/java/runtime/GatewayOptions.java"));
        assertTrue(result.startsWith("ERROR: 文件不存在"), result);
        assertTrue(result.contains("候选相似文件:"), result);
        assertTrue(result.contains("gateway/src/main/java/config/GatewayOptions.java"), result);
        assertFalse(result.contains(".env"), result);
    }

    @Test
    void rejectsPathOutsideWorkspace() {
        String result = tool.execute(Map.of("path", "../../etc/passwd"));

        assertTrue(result.startsWith("ERROR: 路径超出工作区"), result);
    }

    @Test
    void rejectsDirectory() throws IOException {
        Files.createDirectories(workspace.resolve("src/sub"));
        Files.createDirectories(workspace.resolve("src/target"));
        Files.writeString(workspace.resolve("src/App.java"), "class App {}\n");
        Files.writeString(workspace.resolve("src/.env"), "SECRET=1\n");

        String result = tool.execute(Map.of("path", "src"));

        assertTrue(result.startsWith("ERROR: 不是普通文件"), result);
        assertTrue(result.contains("- sub/"), result);
        assertTrue(result.contains("- App.java"), result);
        assertFalse(result.contains(".env"), "目录预览不得泄露敏感文件：" + result);
        assertFalse(result.contains("target/"), "目录预览应跳过构建目录：" + result);
    }

    @Test
    void reportsBinaryFile() throws IOException {
        Files.write(workspace.resolve("logo.bin"), new byte[] {1, 0, 2, 0});

        String result = tool.execute(Map.of("path", "logo.bin"));

        assertTrue(result.startsWith("ERROR: 二进制文件"), result);
    }

    @Test
    void requiresPathArgument() {
        assertEquals("ERROR: 缺少参数 path", tool.execute(Map.of()));
    }

    @Test
    void acceptsNumericStringsAndReportsPastEnd() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "one\r\ntwo\r\nthree\r\nfour\r\nfive");

        String result = tool.execute(Map.of("path", "App.java", "start_line", "3", "line_count", "2"));

        assertEquals("3 | three\n4 | four\n… 显示第 3 到第 4 行，文件共 5 行，后续内容未显示，从第 5 行继续 …", result);
        assertEquals("请求范围从第 9 行开始，但文件共 5 行（无内容返回）", tool.execute(Map.of("path", "App.java", "start_line", 9)));
    }

    @Test
    void readsPastFormerByteCeilingByLine() throws IOException {
        Path big = workspace.resolve("big.txt");
        try (BufferedWriter writer = Files.newBufferedWriter(big, StandardCharsets.UTF_8)) {
            for (int i = 1; i <= 3000; i++) {
                writer.write("L");
                writer.write(Integer.toString(i));
                writer.write(' ');
                writer.write("x".repeat(200));
                writer.write('\n');
            }
        }

        assertTrue(Files.size(big) > 512 * 1024);
        String result = tool.execute(Map.of("path", "big.txt", "start_line", 1800, "line_count", 1));

        assertTrue(result.startsWith("1800 | L1800 "), result);
        assertTrue(result.contains("… 显示第 1800 到第 1800 行，文件共 3000 行，后续内容未显示，从第 1801 行继续 …"), result);
        assertFalse(result.contains("文件过大"), result);
    }

    @Test
    void truncatesLongLineAndKeepsFollowingLine() throws IOException {
        Files.writeString(workspace.resolve("long.txt"), "a".repeat(2500) + "\ntail\n");

        String result = tool.execute(Map.of("path", "long.txt"));

        assertTrue(result.startsWith("1 | " + "a".repeat(2000) + "…（此行已截断）\n2 | tail\n"), result);
        assertTrue(result.contains("… 显示第 1 到第 2 行，文件共 2 行 …"), result);
    }

    @Test
    void stopsCountingAfterLineCap() throws IOException {
        Path many = workspace.resolve("many.txt");
        try (BufferedWriter writer = Files.newBufferedWriter(many, StandardCharsets.UTF_8)) {
            for (int i = 1; i <= 100_001; i++) {
                writer.write('L');
                writer.write(Integer.toString(i));
                writer.write('\n');
            }
        }

        String result = tool.execute(Map.of("path", "many.txt"));

        assertTrue(result.startsWith("  1 | L1\n"), result);
        assertTrue(result.contains("\n400 | L400\n"), result);
        assertFalse(result.contains("L401"), result);
        assertTrue(result.endsWith("… 显示第 1 到第 400 行，文件共 100001 行，后续内容未显示，从第 401 行继续 …"), result);
    }

    @Test
    void stopsCountingAfterByteCap() throws IOException {
        Path huge = workspace.resolve("huge.txt");
        String line = "y".repeat(1000);
        try (BufferedWriter writer = Files.newBufferedWriter(huge, StandardCharsets.UTF_8)) {
            for (int i = 0; i < 9000; i++) {
                writer.write(line);
                writer.write('\n');
            }
        }

        assertTrue(Files.size(huge) > 8L * 1024 * 1024);
        String result = tool.execute(Map.of("path", "huge.txt", "line_count", 1));

        assertTrue(result.startsWith("1 | " + line + "\n"), result);
        assertTrue(result.endsWith("… 显示第 1 到第 1 行，文件共 9000 行，后续内容未显示，从第 2 行继续 …"), result);
        assertFalse(result.contains("文件过大"), result);
    }

    @Test
    void readsFromTheEnd() throws IOException {
        Files.writeString(workspace.resolve("App.java"), "one\ntwo\nthree\nfour\nfive");

        assertEquals("5 | five\n… 显示第 5 到第 5 行，文件共 5 行 …",
            tool.execute(Map.of("path", "App.java", "start_line", -1, "line_count", 1)));
        assertEquals("3 | three\n4 | four\n… 显示第 3 到第 4 行，文件共 5 行，后续内容未显示，从第 5 行继续 …",
            tool.execute(Map.of("path", "App.java", "start_line", "-3", "line_count", "2")));
        assertEquals("1 | one\n2 | two\n… 显示第 1 到第 2 行，文件共 5 行（负向起点超出文件开头，已从第 1 行读起），后续内容未显示，从第 3 行继续 …",
            tool.execute(Map.of("path", "App.java", "start_line", -100, "line_count", 2)));
    }

    @Test
    void defaultsToFourHundredLines() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 450; i++) {
            body.append("line ").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("long.txt"), body.toString());

        String result = tool.execute(Map.of("path", "long.txt"));

        assertTrue(result.contains("1 | line 1\n"), result);
        assertTrue(result.contains("400 | line 400\n"), result);
        assertFalse(result.contains("401 | line 401"), result);
        assertTrue(result.contains("从第 401 行继续"), result);
    }

    @Test
    void readingEmptyZeroByteFileRecordsObservationForWriteTools() throws IOException {
        Path empty = Files.createFile(workspace.resolve("__init__.py"));
        ReadTracker tracker = new ReadTracker();
        ReadFileTool trackedRead = new ReadFileTool(new PathValidator(workspace), tracker);

        String output = trackedRead.execute(Map.of("path", "__init__.py"));
        assertTrue(output.contains("空文件"), output);
        assertTrue(tracker.isObserved(empty.toRealPath()), "读取 0 字节文件后必须记录观察态，允许后续编辑/删除");
    }

    @Test
    void symlinkToSensitiveEnvStillRequiresExplicitConfirmation() throws IOException {
        Path env = workspace.resolve(".env");
        Files.writeString(env, "API_KEY=secret-123\n");
        Path link = workspace.resolve("alias.txt");
        try {
            Files.createSymbolicLink(link, env.getFileName());
        } catch (UnsupportedOperationException | IOException skipped) {
            return;
        }
        ReadFileTool read = new ReadFileTool(new PathValidator(workspace));
        EditFileTool edit = new EditFileTool(new PathValidator(workspace), SnapshotSink.none(), new ReadTracker());
        assertTrue(read.confirm(Map.of("path", "alias.txt")), "指向 .env 的符号链接读取必须触发确认");
        assertTrue(edit.confirm(Map.of("path", "alias.txt")), "指向 .env 的符号链接编辑必须触发确认");
    }

    @Test
    void rendersLineAnchorsAndReadsSinglePassTailWindow() throws IOException {
        Path file = workspace.resolve("Tail.java");
        StringBuilder body = new StringBuilder("\uFEFF");
        for (int i = 1; i <= 25; i++) {
            body.append("line-").append(i).append('\n');
        }
        Files.writeString(file, body.toString(), StandardCharsets.UTF_8);

        String anchored =
            tool.execute(Map.of("path", "Tail.java", "start_line", 1, "line_count", 2, "show_anchors", true));
        assertTrue(anchored.contains(LineFingerprint.formatLine(1, "line-1")), anchored);
        assertTrue(anchored.contains(LineFingerprint.formatLine(2, "line-2")), anchored);

        String tail =
            tool.execute(Map.of("path", "Tail.java", "start_line", -4, "line_count", 2, "show_anchors", true));
        assertTrue(tail.contains(LineFingerprint.formatLine(22, "line-22")), tail);
        assertTrue(tail.contains(LineFingerprint.formatLine(23, "line-23")), tail);
        assertTrue(tail.contains("显示第 22 到第 23 行，文件共 25 行"), tail);
    }

    @Test
    void refusesSensitiveAndIgnoredFilesWithClearErrorWithoutLeakingContent() throws IOException {
        Files.writeString(workspace.resolve(".env"), "DB_PASS=super-secret-value\n");
        Files.writeString(workspace.resolve(".env.example"), "DB_PASS=changeme\n");
        Files.createDirectories(workspace.resolve("private"));
        Files.writeString(workspace.resolve("private/notes.txt"), "confidential-memo\n");
        Files.writeString(workspace.resolve("cursor-only.txt"), "cursor-hidden-body\n");
        Files.writeString(workspace.resolve(".pilotignore"), "private/\n!.env\n");
        Files.writeString(workspace.resolve(".cursorignore"), "cursor-only.txt\n");

        String envResult = tool.execute(Map.of("path", ".env"));
        assertTrue(envResult.startsWith("ERROR:") && envResult.contains("SensitiveFileGuard"), envResult);
        assertFalse(envResult.contains("super-secret-value"), envResult);

        String privateResult = tool.execute(Map.of("path", "private/notes.txt"));
        assertTrue(privateResult.startsWith("ERROR:") && privateResult.contains(".pilotignore"), privateResult);
        assertFalse(privateResult.contains("confidential-memo"), privateResult);

        String cursorResult = tool.execute(Map.of("path", "cursor-only.txt"));
        assertTrue(cursorResult.startsWith("ERROR:") && cursorResult.contains(".cursorignore"), cursorResult);
        assertFalse(cursorResult.contains("cursor-hidden-body"), cursorResult);

        String exampleResult = tool.execute(Map.of("path", ".env.example"));
        assertTrue(exampleResult.contains("DB_PASS=changeme"), exampleResult);

        Path alias = workspace.resolve("alias-private.txt");
        try {
            Files.createSymbolicLink(alias, workspace.resolve("private/notes.txt"));
            String aliasResult = tool.execute(Map.of("path", "alias-private.txt"));
            assertTrue(aliasResult.startsWith("ERROR:"), aliasResult);
            assertFalse(aliasResult.contains("confidential-memo"), aliasResult);
        } catch (UnsupportedOperationException | IOException symlinkUnsupported) {
            LOGGER.debug("当前环境不支持符号链接，跳过别名穿透校验: {}", symlinkUnsupported.getMessage());
        }
    }

    @Test
    void readsOwnSessionAttachmentsReadOnlyAndBlocksTraversalSymlinksCrossSessionAndWrites(
        @TempDir Path attachmentsRoot) throws IOException {
        Path ownSession = Files.createDirectories(attachmentsRoot.resolve("ses_1"));
        Path otherSession = Files.createDirectories(attachmentsRoot.resolve("ses_2"));
        Path prefixCollisionSession = Files.createDirectories(attachmentsRoot.resolve("ses_10"));
        Path ownFile = Files.writeString(ownSession.resolve("12345678-1234-1234-1234-123456789abc-report.txt"),
            "line-a\nline-b\nline-c\n");
        Path otherFile = Files.writeString(otherSession.resolve("12345678-1234-1234-1234-123456789abc-secret.txt"),
            "other-session-secret\n");
        Path collisionFile = Files.writeString(
            prefixCollisionSession.resolve("12345678-1234-1234-1234-123456789abc-collision.txt"), "collision-secret\n");
        Path outsideSecret = Files.writeString(attachmentsRoot.resolve("outside.txt"), "top-secret\n");

        PathValidator validator = new PathValidator(workspace);
        ReadTracker tracker = new ReadTracker();
        ReadFileTool reader = new ReadFileTool(validator, tracker).withReadOnlyAttachmentRoot(ownSession);

        // 1. 当前会话自己的附件可只读分页读取
        String ok = reader.execute(Map.of("path", ownFile.toString(), "start_line", 2, "line_count", 2));
        assertTrue(ok.contains("2 | line-b") && ok.contains("3 | line-c"), ok);
        assertFalse(ok.contains("1 | line-a"), ok);
        assertFalse(tracker.isObserved(ownFile.toRealPath()), "只读附件读取绝不应登记写工具的 ReadGuard");

        // 2. 严格拒绝其他会话及前缀碰撞会话（ses_10 vs ses_1）
        String cross = reader.execute(Map.of("path", otherFile.toString()));
        assertTrue(cross.startsWith("ERROR:"), cross);
        assertFalse(cross.contains("other-session-secret"), cross);

        String prefixAttack = reader.execute(Map.of("path", collisionFile.toString()));
        assertTrue(prefixAttack.startsWith("ERROR:"), prefixAttack);
        assertFalse(prefixAttack.contains("collision-secret"), prefixAttack);

        // 3. 严格拒绝 .. 路径穿越（即使归一化后落回目录内或逃出目录外）
        String escapeTraversal = reader.execute(Map.of("path", ownSession + "/../ses_2/" + otherFile.getFileName()));
        assertTrue(escapeTraversal.startsWith("ERROR:"), escapeTraversal);
        assertFalse(escapeTraversal.contains("other-session-secret"), escapeTraversal);

        String sneakyTraversal = reader.execute(Map.of("path", ownSession + "/sub/../" + ownFile.getFileName()));
        assertTrue(sneakyTraversal.startsWith("ERROR:"), sneakyTraversal);

        // 4. 严格拒绝符号链接逃逸
        try {
            Path linkFile = ownSession.resolve("12345678-1234-1234-1234-123456789abc-escape.txt");
            Files.createSymbolicLink(linkFile, outsideSecret);
            String linkResult = reader.execute(Map.of("path", linkFile.toString()));
            assertTrue(linkResult.startsWith("ERROR:"), linkResult);
            assertFalse(linkResult.contains("top-secret"), linkResult);

            Path linkDir = ownSession.resolve("linked-dir");
            Files.createSymbolicLink(linkDir, otherSession);
            String dirLinkResult = reader.execute(Map.of("path", linkDir.resolve(otherFile.getFileName()).toString()));
            assertTrue(dirLinkResult.startsWith("ERROR:"), dirLinkResult);
            assertFalse(dirLinkResult.contains("other-session-secret"), dirLinkResult);
        } catch (UnsupportedOperationException | IOException symlinkUnsupported) {
            LOGGER.debug("当前环境不支持符号链接，跳过附件软链逃逸校验: {}", symlinkUnsupported.getMessage());
        }

        // 5. 绝不放宽任何写工具或 PathValidator 边界
        EditFileTool editor = new EditFileTool(validator, SnapshotSink.none(), tracker);
        WriteFileTool writer = new WriteFileTool(validator);
        CreateFileTool creator = new CreateFileTool(validator, SnapshotSink.none(), tracker);
        assertTrue(editor.execute(Map.of("path", ownFile.toString(), "old_string", "line-a", "new_string", "pwned"))
            .startsWith("ERROR:"), "EditFileTool 绝不能修改会话附件目录");
        assertTrue(writer.execute(Map.of("path", ownFile.toString(), "content", "pwned")).startsWith("ERROR:"),
            "WriteFileTool 绝不能覆盖会话附件目录");
        assertTrue(creator.execute(Map.of("path", ownSession.resolve("new.txt").toString(), "content", "pwned"))
            .startsWith("ERROR:"), "CreateFileTool 绝不能在会话附件目录创建文件");
        assertEquals("line-a\nline-b\nline-c\n", Files.readString(ownFile));
    }

    @Test
    void capsOversizedSliceByCharBudgetSoDeliveredRangesStayHonest() throws IOException {
        StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 750; i++) {
            body.append("    public void methodNumber").append(i)
                .append("() { /* realistic java source line padding payload ").append(i).append(" */ }\n");
        }
        Path bigJava = Files.writeString(workspace.resolve("RequestValidationPluginFactory.java"), body.toString());
        ReadTracker tracker = new ReadTracker();
        ReadFileTool tracked = new ReadFileTool(new PathValidator(workspace), tracker);

        // 请求 1..700 行（原文 > 50KB）：必须在字符上限内按整行截停，且 ReadTracker 只登记实际返回的行区间
        String first =
            tracked.execute(Map.of("path", "RequestValidationPluginFactory.java", "start_line", 1, "line_count", 700));
        assertTrue(first.length() < 24_000, "单次切片必须低于 ToolOutputPresenter 压缩阈值，实际 " + first.length());
        assertTrue(first.contains("已达单次读取字符上限"), first);
        assertFalse(first.contains("500 | "), "超出字符上限的中后段行不应声称已返回");

        String stamp = tracker.observationStamp(bigJava);
        var delivered = tracker.deliveredRanges(bigJava, stamp);
        assertEquals(1, delivered.size());
        int firstEnd = delivered.getFirst().end();
        assertTrue(firstEnd > 100 && firstEnd < 490, "首片实际交付行号应在合理范围: " + firstEnd);

        // 随后直接按行读取原本可能被拦腰省略的中段（490..624）：必须正常返回原文，绝不能被去重误拦
        String middle = tracked
            .execute(Map.of("path", "RequestValidationPluginFactory.java", "start_line", 490, "line_count", 135));
        assertFalse(middle.startsWith("文件未变化"), "未交付中段绝不能被去重缓存误拦: " + middle);
        assertTrue(middle.contains("490 |     public void methodNumber490()"), middle);
        assertTrue(middle.contains("600 |     public void methodNumber600()"), middle);

        // 负向尾部大窗口同样遵守单次字符上限
        String tail = tracked
            .execute(Map.of("path", "RequestValidationPluginFactory.java", "start_line", -600, "line_count", 600));
        assertTrue(tail.length() < 24_000, "负向尾部切片同样须低于压缩阈值，实际 " + tail.length());
        assertTrue(tail.contains("151 |     public void methodNumber151()"), tail);

        // show_anchors=true 请求行指纹锚点时不受普通去重阻拦
        String anchored = tracked.execute(Map.of("path", "RequestValidationPluginFactory.java", "start_line", 1,
            "line_count", 2, "show_anchors", true));
        assertFalse(anchored.startsWith("文件未变化"), "显式请求行锚点不应被普通读取去重拦截: " + anchored);
        assertTrue(anchored.contains(LineFingerprint.formatLine(1,
            "    public void methodNumber1() { /* realistic java source line padding payload 1 */ }")), anchored);
    }

    @Test
    void allowsTargetedNarrowRereadAndRereadAfterSeveralTurnsOrUnrelatedEdit() throws IOException {
        StringBuilder jsonRs = new StringBuilder();
        for (int i = 1; i <= 900; i++) {
            jsonRs.append("fn line_").append(i).append("() {}\n");
        }
        Files.writeString(workspace.resolve("json.rs"), jsonRs.toString());
        Files.writeString(workspace.resolve("other1.rs"), "pub const A: i32 = 1;\n");
        Files.writeString(workspace.resolve("other2.rs"), "pub const B: i32 = 2;\n");
        Files.writeString(workspace.resolve("other3.rs"), "pub const C: i32 = 3;\n");

        PathValidator paths = new PathValidator(workspace);
        ReadTracker tracker = new ReadTracker();
        ReadFileTool tracked = new ReadFileTool(paths, tracker);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), tracker);

        // 1. 复现 batch2-rust 场景：先大窗读取 401..800，随后编辑前聚焦重读 720..799，必须返回真实源码
        String wide = tracked.execute(Map.of("path", "json.rs", "start_line", 401, "line_count", 400));
        assertTrue(wide.contains("720 | fn line_720() {}"), wide);

        String targeted = tracked.execute(Map.of("path", "json.rs", "start_line", 720, "line_count", 80));
        assertFalse(targeted.startsWith("文件未变化"), "聚焦窄窗口重读绝不能被去重误拦: " + targeted);
        assertTrue(targeted.contains("720 | fn line_720() {}") && targeted.contains("799 | fn line_799() {}"),
            targeted);

        // 紧接着立刻重复完全相同的 720..799（无其他活动、无写操作），仍应去重避免背靠背刷屏
        String immediateDup = tracked.execute(Map.of("path", "json.rs", "start_line", 720, "line_count", 80));
        assertTrue(immediateDup.startsWith("文件未变化"), immediateDup);

        // 2. 隔了 3 次其他文件观察后，再次重读完全相同的 720..799 必须返回新鲜源码
        assertTrue(tracked.execute(Map.of("path", "other1.rs")).contains("pub const A"));
        assertTrue(tracked.execute(Map.of("path", "other2.rs")).contains("pub const B"));
        assertTrue(tracked.execute(Map.of("path", "other3.rs")).contains("pub const C"));
        String afterTurns = tracked.execute(Map.of("path", "json.rs", "start_line", 720, "line_count", 80));
        assertFalse(afterTurns.startsWith("文件未变化"), "多轮观察后重读必须返回新鲜源码: " + afterTurns);
        assertTrue(afterTurns.contains("720 | fn line_720() {}"), afterTurns);

        // 3. 刚重读完 json.rs 后修改了另一个文件 other1.rs，再次重读 json.rs 必须返回新鲜源码
        String editedOther =
            editor.execute(Map.of("path", "other1.rs", "old_string", "A: i32 = 1;", "new_string", "A: i32 = 10;"));
        assertTrue(editedOther.startsWith("已修改 "), editedOther);
        String afterOtherEdit = tracked.execute(Map.of("path", "json.rs", "start_line", 720, "line_count", 80));
        assertFalse(afterOtherEdit.startsWith("文件未变化"), "发生任意编辑后重读必须返回新鲜源码: " + afterOtherEdit);
        assertTrue(afterOtherEdit.contains("720 | fn line_720() {}"), afterOtherEdit);
    }

    @Test
    void readsLargeTenMegabyteFileFastAndHandlesAsciiPrefixGb18030AndMalformedFallback() throws IOException {
        // 1. 10MB 大文件读前 100 行：走 byte[] 快速计数，精确总行数且耗时远低于传统全文件逐字解码
        Path tenMb = workspace.resolve("ten-mb.log");
        String row = "A".repeat(100) + "\n";
        int totalRows = 105_000; // ~10.6 MB
        try (BufferedWriter writer = Files.newBufferedWriter(tenMb, StandardCharsets.UTF_8)) {
            for (int i = 0; i < totalRows; i++) {
                writer.write(row);
            }
        }
        assertTrue(Files.size(tenMb) > 10L * 1024 * 1024);
        // 预热一次消除测试冷启动抖动后再计时
        String warm = tool.execute(Map.of("path", "ten-mb.log", "start_line", 1, "line_count", 100));
        assertTrue(warm.contains("100 | " + "A".repeat(100)), warm);
        assertTrue(warm.contains("文件共 " + totalRows + " 行"), warm);
        long startNs = System.nanoTime();
        String fast = tool.execute(Map.of("path", "ten-mb.log", "start_line", 1, "line_count", 100));
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(fast.contains("文件共 " + totalRows + " 行"), fast);
        assertTrue(elapsedMs < 100, "10MB 文件读前 100 行耗时异常过高: " + elapsedMs + "ms");

        // 2. 前 80KB 纯 ASCII + 尾部 GB18030 中文文件：detectCharset 正确识别 GB18030，无 MalformedInputException
        Charset gb18030 = Charset.forName("GB18030");
        Path gbLong = workspace.resolve("ascii-then-gb.txt");
        StringBuilder gbBuilder = new StringBuilder();
        for (int i = 1; i <= 1000; i++) {
            gbBuilder.append("ascii-header-line-").append(i).append("-").append("x".repeat(65)).append('\n');
        }
        gbBuilder.append("尾部中文记录：编码探测成功\n");
        Files.write(gbLong, gbBuilder.toString().getBytes(gb18030));
        assertEquals(gb18030, EditableText.detectCharset(gbLong));
        String tailChinese = tool.execute(Map.of("path", "ascii-then-gb.txt", "start_line", 1001, "line_count", 5));
        assertTrue(tailChinese.contains("尾部中文记录：编码探测成功"), tailChinese);

        // 3. 超过 1MB 纯 ASCII 前缀且中段含 GB18030 字节（即便初始探测回退 UTF-8），ReadFileTool 遇 MalformedInputException 自动回退 GB18030
        Path deepMidGb = workspace.resolve("mid-gb.txt");
        StringBuilder mid = new StringBuilder();
        for (int i = 1; i <= 15_000; i++) {
            mid.append("line-").append(i).append("-").append("a".repeat(80)).append('\n');
        }
        mid.append("中段中文回退成功\n");
        for (int i = 1; i <= 1500; i++) {
            mid.append("tail-").append(i).append("-").append("b".repeat(80)).append('\n');
        }
        Files.write(deepMidGb, mid.toString().getBytes(gb18030));
        String midResult = tool.execute(Map.of("path", "mid-gb.txt", "start_line", 15_001, "line_count", 2));
        assertTrue(midResult.contains("中段中文回退成功"), midResult);
    }
}
