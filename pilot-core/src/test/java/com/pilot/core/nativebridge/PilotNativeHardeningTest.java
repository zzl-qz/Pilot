package com.pilot.core.nativebridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.tool.file.GlobFilesTool;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

/**
 * 覆盖 FFM 边界防护、并发安全、PTY 二进制帧完整性、探针超时保护、监听生命周期及原生 ON/OFF 严格等价性。
 */
class PilotNativeHardeningTest {
    @TempDir
    Path workspace;

    @Test
    void nativeLibraryRejectsInvalidOpsAndInvalidPathsAndHandlesConcurrentCalls() throws Exception {
        assertTrue(PilotNativeLibrary.call(null, Map.of()).isEmpty());
        assertTrue(PilotNativeLibrary.call("   ", Map.of()).isEmpty());
        assertTrue(PilotNativeLibrary.call("nlp.count_tokens\0evil", Map.of("text", "hi")).isEmpty());
        assertFalse(PilotNativeLibrary.exceedsUtf8ByteLimit("abc", 3));
        assertTrue(PilotNativeLibrary.exceedsUtf8ByteLimit("abcd", 3));
        assertFalse(PilotNativeLibrary.exceedsUtf8ByteLimit("中文字", 9));
        assertTrue(PilotNativeLibrary.exceedsUtf8ByteLimit("中文字", 8));
        assertFalse(PilotNativeLibrary.exceedsUtf8ByteLimit("🚀a", 5));
        assertTrue(PilotNativeLibrary.exceedsUtf8ByteLimit("🚀a", 4));

        String prevLib = System.getProperty(PilotNativeLocator.PROP_NATIVE_LIB);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_LIB, "bad\0path");
        try {
            assertTrue(PilotNativeLocator.findSharedLibrary().isEmpty());
            assertFalse(PilotNativeLibrary.isAvailable());
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_LIB, prevLib);
            PilotNativeLibrary.resetForTests();
        }

        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过并发实测");
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                final int worker = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    int sum = 0;
                    for (int iter = 0; iter < 20; iter++) {
                        sum += PilotNativeNlp.countTokens("worker-" + worker + "-iter-" + iter).orElse(0);
                    }
                    return sum;
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                assertTrue(future.get(15, TimeUnit.SECONDS) > 0);
            }
        }
    }

    @Test
    void framedPtyProcessSerializesConcurrentWritesAndResizesWithoutFrameInterleaving() throws Exception {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        StubProcess stub = new StubProcess(sink);
        FramedPtyProcess framed = new FramedPtyProcess(stub);

        assertTrue(framed.supportsNormalTermination());
        assertThrows(NullPointerException.class, () -> framed.getOutputStream().write(null, 0, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> framed.getOutputStream().write(new byte[4], -1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> framed.getOutputStream().write(new byte[4], 2, 5));

        int writers = 4;
        int resizers = 4;
        int opsPerThread = 25;
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(writers + resizers)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                final int id = w;
                futures.add(pool.submit(() -> {
                    start.await();
                    byte[] payload = ("msg-" + id + "\n").getBytes(StandardCharsets.UTF_8);
                    for (int i = 0; i < opsPerThread; i++) {
                        framed.getOutputStream().write(payload);
                    }
                    return null;
                }));
            }
            for (int r = 0; r < resizers; r++) {
                final int id = r;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        framed.resize(80 + id * 10 + (i % 5), 24 + (i % 10));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }
        framed.getOutputStream().close();
        // 关闭后 resize 应静默忽略，write 必须抛出 IOException
        framed.resize(100, 30);
        assertThrows(IOException.class, () -> framed.getOutputStream().write('a'));

        assertValidFrameStream(sink.toByteArray(), writers * opsPerThread, resizers * opsPerThread);
        stub.complete(0);
        assertEquals(framed, framed.onExit().get(2, TimeUnit.SECONDS));
    }

    private static void assertValidFrameStream(byte[] wire, int expectedDataFrames, int expectedResizeFrames) {
        int cursor = 0;
        int dataFrames = 0;
        int resizeFrames = 0;
        int eofFrames = 0;
        while (cursor < wire.length) {
            int tag = wire[cursor++] & 0xFF;
            if (tag == 0x01) {
                assertTrue(cursor + 4 <= wire.length, "数据帧头截断");
                int len = ((wire[cursor] & 0xFF) << 24) | ((wire[cursor + 1] & 0xFF) << 16)
                    | ((wire[cursor + 2] & 0xFF) << 8) | (wire[cursor + 3] & 0xFF);
                cursor += 4;
                assertTrue(len > 0 && cursor + len <= wire.length, "数据帧长度非法: " + len);
                String text = new String(wire, cursor, len, StandardCharsets.UTF_8);
                assertTrue(text.startsWith("msg-") && text.endsWith("\n"), "帧内容遭到交错破坏: " + text);
                cursor += len;
                dataFrames++;
            } else if (tag == 0x02) {
                assertTrue(cursor + 4 <= wire.length, "resize 帧截断");
                int cols = ((wire[cursor] & 0xFF) << 8) | (wire[cursor + 1] & 0xFF);
                int rows = ((wire[cursor + 2] & 0xFF) << 8) | (wire[cursor + 3] & 0xFF);
                assertTrue(cols >= 20 && cols <= 400);
                assertTrue(rows >= 5 && rows <= 200);
                cursor += 4;
                resizeFrames++;
            } else if (tag == 0x03) {
                eofFrames++;
                assertEquals(wire.length, cursor, "EOF 帧后不得再有残留字节");
            } else {
                throw new AssertionError("出现未知控制帧标记: " + tag);
            }
        }
        assertEquals(expectedDataFrames, dataFrames);
        assertEquals(expectedResizeFrames, resizeFrames);
        assertEquals(1, eofFrames);
    }

    @Test
    void pilotExecProbeRespectsTimeoutEvenWhenBinaryHangs() throws Exception {
        Assumptions.assumeFalse(HostOs.isWindows(), "使用 POSIX shell 脚本模拟卡死探针");
        Path hanging = workspace.resolve("hang-exec");
        Files.writeString(hanging, "#!/bin/sh\nsleep 15\n");
        Files.setPosixFilePermissions(hanging, PosixFilePermissions.fromString("rwxr-xr-x"));

        long started = System.nanoTime();
        boolean[] interrupted = {false};
        PilotExecClient.ProbeInfo info = PilotExecClient.runProbe(hanging, 1L, interrupted);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertNull(info);
        assertFalse(interrupted[0]);
        assertTrue(elapsedMs < 4_500L, "探针必须在超时内中止而非在 readAllBytes 上永久阻塞，实际耗时 " + elapsedMs + "ms");
    }

    @Test
    void codeIndexAndVerifyCoordinatorCloseCleanlyWithoutRespawningWatcher() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Alpha.java"), "public class Alpha { void ping() {} }\n");
        try (CodeIndex index = new CodeIndex(workspace)) {
            assertEquals(1, index.refreshWorkspace(Duration.ofSeconds(5)));
            index.close();
            // 关闭后再次刷新不应抛异常
            assertEquals(0, index.refreshWorkspace(Duration.ofSeconds(5)));
        }
        try (VerifyCoordinator coordinator = VerifyCoordinator.createDefault()) {
            assertTrue(coordinator.suggestIncrementalTests(workspace, List.of("src/Alpha.java"), 6).isEmpty());
        }
    }

    @Test
    void searchGlobAndUnifiedDiffMatchStrictlyBetweenNativeOnAndOff() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过双模式等价实测");

        Files.createDirectories(workspace.resolve("src/nested"));
        Files.createDirectories(workspace.resolve("moduleA"));
        Files.createDirectories(workspace.resolve("moduleB"));
        Files.writeString(workspace.resolve("Root.java"), "class Root { String needle = \"MATCH_ME\"; }\n");
        Files.writeString(workspace.resolve("src/nested/Deep.java"), "class Deep { String needle = \"MATCH_ME\"; }\n");
        Files.writeString(workspace.resolve("moduleA/Allowed.java"), "class Allowed { String k = \"SCOPE_TOKEN\"; }\n");
        Files.writeString(workspace.resolve("moduleB/Blocked.java"), "class Blocked { String k = \"SCOPE_TOKEN\"; }\n");

        PathValidator fullValidator = new PathValidator(workspace);
        PathValidator scopedValidator =
            new PathValidator(workspace, List.of(), AgentScope.readOnly(Set.of("moduleA"), Set.of()));

        String onSingleMismatch =
            new SearchTool(fullValidator).execute(new SearchTool.Args("MATCH_ME", "Root.java", "*.ts", false, 0));
        String onSingleMatch =
            new SearchTool(fullValidator).execute(new SearchTool.Args("MATCH_ME", "Root.java", "*.java", true, 0));
        String onScoped =
            new SearchTool(scopedValidator).execute(new SearchTool.Args("SCOPE_TOKEN", null, null, false, 0));
        String onRootGlob = new GlobFilesTool(fullValidator).execute(new GlobFilesTool.Args("*.java", null, 50));
        String onDeepGlob = new GlobFilesTool(fullValidator).execute(new GlobFilesTool.Args("**/*.java", null, 50));
        String onCrlfDiff = UnifiedDiff.create("a.txt", "line1\r\nline2\r\n", "line1\nline2\n");
        String onEditDiff = UnifiedDiff.create("a.txt", "a\nb\nc\n", "a\nb2\nc\nd\n");

        String prev = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            assertFalse(PilotNativeLibrary.isAvailable());
            String offSingleMismatch =
                new SearchTool(fullValidator).execute(new SearchTool.Args("MATCH_ME", "Root.java", "*.ts", false, 0));
            String offSingleMatch =
                new SearchTool(fullValidator).execute(new SearchTool.Args("MATCH_ME", "Root.java", "*.java", true, 0));
            String offScoped =
                new SearchTool(scopedValidator).execute(new SearchTool.Args("SCOPE_TOKEN", null, null, false, 0));
            String offRootGlob = new GlobFilesTool(fullValidator).execute(new GlobFilesTool.Args("*.java", null, 50));
            String offDeepGlob =
                new GlobFilesTool(fullValidator).execute(new GlobFilesTool.Args("**/*.java", null, 50));
            String offCrlfDiff = UnifiedDiff.create("a.txt", "line1\r\nline2\r\n", "line1\nline2\n");
            String offEditDiff = UnifiedDiff.create("a.txt", "a\nb\nc\n", "a\nb2\nc\nd\n");

            assertEquals(offSingleMismatch, onSingleMismatch, "单文件不匹配 glob 时双模式必须等价");
            assertTrue(onSingleMismatch.contains("未找到匹配项"));
            assertEquals(offSingleMatch, onSingleMatch, "单文件匹配 glob 时 files_only 双模式必须等价");
            assertEquals(offScoped, onScoped, "AgentScope 裁剪下搜索结果必须严格一致");
            assertTrue(onScoped.contains("moduleA/Allowed.java"));
            assertFalse(onScoped.contains("moduleB/Blocked.java"));
            assertEquals(offRootGlob, onRootGlob, "无斜杠根级 glob *.java 双模式必须等价");
            assertTrue(onRootGlob.contains("Root.java"));
            assertFalse(onRootGlob.contains("src/nested/Deep.java"));
            assertTrue(onDeepGlob.contains("src/nested/Deep.java") && offDeepGlob.contains("src/nested/Deep.java"));
            assertEquals(offCrlfDiff, onCrlfDiff, "仅 CRLF 差异时双模式都应返回空 diff");
            assertEquals("", onCrlfDiff);
            assertEquals(offEditDiff, onEditDiff, "标准多行变更双模式 diff 应一致");
        } finally {
            restoreProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, prev);
            PilotNativeLibrary.resetForTests();
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static final class StubProcess extends Process {
        private final OutputStream stdin;
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final CompletableFuture<Process> exitFuture = new CompletableFuture<>();
        private int exitCode;

        StubProcess(OutputStream stdin) {
            this.stdin = stdin;
        }

        void complete(int code) {
            this.exitCode = code;
            this.alive.set(false);
            this.exitFuture.complete(this);
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            return exitCode;
        }

        @Override
        public int exitValue() {
            return exitCode;
        }

        @Override
        public void destroy() {
            complete(143);
        }

        @Override
        public boolean isAlive() {
            return alive.get();
        }

        @Override
        public boolean supportsNormalTermination() {
            return true;
        }

        @Override
        public CompletableFuture<Process> onExit() {
            return exitFuture;
        }
    }
}
