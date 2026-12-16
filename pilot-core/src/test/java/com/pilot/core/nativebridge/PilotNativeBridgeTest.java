package com.pilot.core.nativebridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolKind;
import com.pilot.core.model.TokenEstimate;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.file.GlobFilesTool;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.ImageFiles;
import com.pilot.core.workspace.PathValidator;

/**
 * 验证 Rust 原生加速层（JDK 25 FFM 动态库 + {@code pilot-exec} 执行器）的正常流程、边界条件与纯 Java 回退路径。
 */
class PilotNativeBridgeTest {
    @TempDir
    Path workspace;

    @Test
    void nativeLibraryExtractsMultiLanguageAstAndIgnoresCommentsAndStrings() {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过原生实测");
        assertFalse(PilotNativeLibrary.version().isBlank());

        String javaSource = """
            package demo;
            public class Calculator {
                public static final int BASE = 10;
                public Calculator(int seed) {}
                @Test
                public int compute(int value) {
                    String text = \"\"\"
                        // fakeSymbol() inside text block
                        \"\"\";
                    return realHelper(value);
                }
            }
            """;
        var extracted = PilotNativeAst.extract("java", javaSource, true).orElseThrow();
        assertTrue(extracted.supported());
        assertEquals("java", extracted.language());
        assertTrue(
            extracted.symbols().stream().anyMatch(s -> "Calculator".equals(s.name()) && "CLASS".equals(s.kind())));
        assertTrue(extracted.symbols().stream()
            .anyMatch(s -> "Calculator".equals(s.name()) && "CONSTRUCTOR".equals(s.kind())));
        assertTrue(extracted.symbols().stream().anyMatch(s -> "compute".equals(s.name()) && "TEST".equals(s.kind())));
        assertTrue(extracted.identifiers().contains("realHelper"));
        assertFalse(extracted.identifiers().contains("fakeSymbol"));

        String goSource = "package main\ntype Service struct{}\nfunc (s *Service) Serve() {}\n";
        var goAst = PilotNativeAst.extract("go", goSource, false).orElseThrow();
        assertTrue(goAst.symbols().stream().anyMatch(s -> "Service".equals(s.name())));
        assertTrue(
            goAst.symbols().stream().anyMatch(s -> "Serve".equals(s.name()) && "Service".equals(s.containerName())));

        String rustSource = "pub struct Engine;\nimpl Engine { pub fn tick(&self) {} }\n";
        var rustAst = PilotNativeAst.extract("rs", rustSource, false).orElseThrow();
        assertTrue(rustAst.symbols().stream().anyMatch(s -> "Engine".equals(s.name())));
        assertTrue(
            rustAst.symbols().stream().anyMatch(s -> "tick".equals(s.name()) && "Engine".equals(s.containerName())));

        // 未覆盖扩展名应返回 empty，交由 Java 回退
        assertTrue(PilotNativeAst.extract("unknownext", "hello", false).isEmpty());
    }

    @Test
    void nativeSearchGlobWatcherAndSystemHelpersWorkEndToEnd() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过原生实测");

        Files.createDirectories(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve("node_modules/dep"));
        Files.writeString(workspace.resolve("src/Alpha.java"), "class Alpha {\n  void needleToken() {}\n}\n");
        Files.writeString(workspace.resolve("node_modules/dep/index.js"), "needleToken();\n");

        var content = PilotNativeSearch.searchContent(new PilotNativeSearch.ContentSearchSpec(workspace, workspace,
            "needleToken", null, 1, 50, SearchTool.SKIPPED_DIRECTORIES)).orElseThrow();
        assertTrue(content.lines().stream().anyMatch(l -> "src/Alpha.java".equals(l.path()) && !l.context()));
        assertFalse(content.lines().stream().anyMatch(l -> l.path().contains("node_modules")));

        var counts = PilotNativeSearch.searchFiles(new PilotNativeSearch.FilesSearchSpec(workspace, workspace,
            "needleToken", "*.java", SearchTool.SKIPPED_DIRECTORIES)).orElseThrow();
        assertEquals(1, counts.size());
        assertEquals("src/Alpha.java", counts.getFirst().path());

        var ide = PilotNativeSearch.searchIde(new PilotNativeSearch.IdeSearchSpec(workspace, workspace, "needleToken",
            true, true, false, "*.java", 20, 1, SearchTool.SKIPPED_DIRECTORIES, true)).orElseThrow();
        assertEquals(1, ide.totalMatches());
        assertEquals(2, ide.items().getFirst().line());
        assertEquals(8, ide.items().getFirst().column());

        var globs = PilotNativeSearch.globFiles(
            new PilotNativeSearch.GlobSearchSpec(workspace, workspace, "**/*.java", 20, SearchTool.SKIPPED_DIRECTORIES))
            .orElseThrow();
        assertEquals(1, globs.files().size());
        assertEquals("src/Alpha.java", globs.files().getFirst().path());

        // 原生文件监听器
        try (PilotNativeWatcher watcher = PilotNativeWatcher.start(workspace).orElseThrow()) {
            Thread.sleep(100);
            Files.writeString(workspace.resolve("src/Beta.java"), "class Beta {}\n");
            boolean observed = false;
            for (int i = 0; i < 25; i++) {
                Thread.sleep(80);
                var drained = watcher.drain();
                if (drained.changedPaths().contains("src/Beta.java") || drained.overflowed()) {
                    observed = true;
                    break;
                }
            }
            assertTrue(observed, "原生文件监听器应捕获新建的 src/Beta.java");
        }

        // 原生端口监听探测与防休眠断言
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = socket.getLocalPort();
            var occ = PilotNativeSystem.inspectPort(port).orElseThrow();
            assertTrue(occ.found(), "原生端口探测应识别当前测试进程绑定的端口 " + port);
            assertEquals(ProcessHandle.current().pid(), occ.pid());
        }

        var awake = PilotNativeSystem.acquireAwake();
        if (awake.isPresent()) {
            assertTrue(awake.get().active());
            var released = PilotNativeSystem.releaseAwake().orElseThrow();
            assertFalse(released.active());
        }
    }

    @Test
    void pilotExecProbeAndFramedPtySupportLiveResizeAndOutput() throws Exception {
        Assumptions.assumeTrue(PilotExecClient.binary().isPresent(), "未构建 pilot-exec 二进制时跳过实测");

        var probe = PilotExecClient.probe().orElseThrow();
        assertFalse(probe.version().isBlank());
        assertTrue(probe.ptySupported());

        List<String> shellCmd = HostOs.isWindows() ? List.of("cmd.exe", "/c", "echo pilot-pty-ok")
            : List.of("/bin/sh", "-c", "stty size; echo pilot-pty-ok");
        FramedPtyProcess pty = PilotExecClient.launchFramedPty(shellCmd, workspace, null, 100, 30).orElseThrow();
        pty.resize(120, 40);
        try (OutputStream out = pty.getOutputStream()) {
            out.flush();
        }
        String output = new String(pty.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(pty.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, pty.exitValue());
        assertTrue(output.contains("pilot-pty-ok"), output);
    }

    @Test
    void codeIndexAndToolsGracefullyFallbackWhenNativeDisabled() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/FallbackDemo.java"),
            "package demo;\npublic class FallbackDemo {\n  public void ping() {}\n}\n");

        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        PilotExecClient.resetForTests();
        try {
            assertFalse(PilotNativeLibrary.isAvailable());
            assertTrue(PilotExecClient.binary().isEmpty());

            try (CodeIndex index = new CodeIndex(workspace)) {
                assertEquals(1, index.refreshWorkspace());
                assertTrue(index.findDefinitions("FallbackDemo").stream().anyMatch(e -> e.kind() == SymbolKind.CLASS));
                assertTrue(index.findDefinitions("ping").stream().anyMatch(e -> e.kind() == SymbolKind.METHOD));
            }

            PathValidator validator = new PathValidator(workspace);
            String outline = new CodeSymbolTool(validator).execute(Map.of("path", "src/FallbackDemo.java"));
            assertTrue(outline.contains("FallbackDemo"), outline);

            String found = new SearchTool(validator).execute(new SearchTool.Args("ping", null, "*.java", false, 0));
            assertTrue(found.contains("FallbackDemo.java"), found);

            String globbed = new GlobFilesTool(validator).execute(new GlobFilesTool.Args("**/*.java", null, 20));
            assertTrue(globbed.contains("FallbackDemo.java"), globbed);
        } finally {
            if (previous == null) {
                System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
            } else {
                System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
            }
            PilotNativeLibrary.resetForTests();
            PilotExecClient.resetForTests();
        }
    }

    @Test
    void nativeSearchFiltersSensitiveAndPilotIgnoredFilesBeforeBudgetLimit() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过原生实测");

        Files.createDirectories(workspace.resolve("vault"));
        Files.createDirectories(workspace.resolve("src"));
        String spam = "NEEDLE_TOKEN\n".repeat(250);
        Files.writeString(workspace.resolve(".env"), spam);
        Files.writeString(workspace.resolve(".pilotignore"), "vault/\n");
        Files.writeString(workspace.resolve("vault/leak.txt"), spam);
        Files.writeString(workspace.resolve("src/App.java"), "class App { String k = \"NEEDLE_TOKEN\"; }\n");

        PathValidator validator = new PathValidator(workspace);
        String toolResult =
            new SearchTool(validator).execute(new SearchTool.Args("NEEDLE_TOKEN", null, null, false, 0));
        assertTrue(toolResult.contains("src/App.java"), toolResult);
        assertFalse(toolResult.contains(".env"), toolResult);
        assertFalse(toolResult.contains("vault/leak.txt"), toolResult);

        var ide = PilotNativeSearch.searchIde(new PilotNativeSearch.IdeSearchSpec(workspace, workspace, "NEEDLE_TOKEN",
            true, false, false, null, 200, 0, SearchTool.SKIPPED_DIRECTORIES, false)).orElseThrow();
        assertEquals(1, ide.totalMatches());
        assertFalse(ide.truncated());
        assertEquals("src/App.java", ide.items().getFirst().path());
    }

    @Test
    void macosNativeSandboxEnforcesDenyReadAndWorkspaceWriteAcrossSymlinkedTmp() throws Exception {
        Assumptions.assumeTrue(HostOs.isMac(), "仅在 macOS Seatbelt 沙箱下执行");
        Assumptions.assumeTrue(PilotExecClient.binary().isPresent(), "未构建 pilot-exec 二进制时跳过实测");

        Path tmpRoot = Path.of("/tmp");
        Assumptions.assumeTrue(Files.isDirectory(tmpRoot), "/tmp 不存在时跳过");
        Path dir = Files.createTempDirectory(tmpRoot, "pilot-sb-test-");
        try {
            Path secret = dir.resolve("secret.txt");
            Files.writeString(secret, "TOP_SECRET");

            List<
                String> denyCmd =
                    PilotExecClient
                        .buildSandboxCommand(new PilotExecClient.SandboxSpec(dir, null, null, List.of(), List.of(),
                            List.of(secret), Set.of(), true, true, List.of("/bin/cat", secret.toString())))
                        .orElseThrow();
            Process denyProc = new ProcessBuilder(denyCmd).redirectErrorStream(true).start();
            String denyOut = new String(denyProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(denyProc.waitFor(10, TimeUnit.SECONDS));
            assertTrue(denyProc.exitValue() != 0, "Seatbelt 应拒绝读取通过 /tmp 符号链接传入的 deny-read 文件: " + denyOut);
            assertFalse(denyOut.contains("TOP_SECRET"), denyOut);

            Path writableOut = dir.resolve("out.txt");
            List<String> writeCmd = PilotExecClient
                .buildSandboxCommand(new PilotExecClient.SandboxSpec(dir, null, null, List.of(dir), List.of(),
                    List.of(), Set.of(), true, false, List.of("/bin/sh", "-c", "echo ok > \"" + writableOut + "\"")))
                .orElseThrow();
            Process writeProc = new ProcessBuilder(writeCmd).redirectErrorStream(true).start();
            String writeOut = new String(writeProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(writeProc.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, writeProc.exitValue(), "Seatbelt 应允许写入 /tmp 符号链接下的工作区: " + writeOut);
            assertEquals("ok", Files.readString(writableOut).trim());
        } finally {
            Files.deleteIfExists(dir.resolve("secret.txt"));
            Files.deleteIfExists(dir.resolve("out.txt"));
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void locatorRejectsNonDevBuildClassesDirectoryAndLibraryNegativeCachesInvalidPath() throws Exception {
        assertFalse(PilotNativeLocator.isDevBuildClassesDirectory(workspace));
        Path fakeJarDir = Files.createDirectories(workspace.resolve("lib"));
        assertFalse(PilotNativeLocator.isDevBuildClassesDirectory(fakeJarDir));
        Path fakeClasses = Files.createDirectories(workspace.resolve("target/classes"));
        assertTrue(PilotNativeLocator.isDevBuildClassesDirectory(fakeClasses));

        Path bogusLib = workspace.resolve("not-a-real-lib.dylib");
        Files.writeString(bogusLib, "corrupt");
        String prevLib = System.getProperty(PilotNativeLocator.PROP_NATIVE_LIB);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_LIB, bogusLib.toString());
        PilotNativeLibrary.resetForTests();
        try {
            assertFalse(PilotNativeLibrary.isAvailable());
            assertFalse(PilotNativeLibrary.isAvailable(), "损坏动态库路径二次调用应命中负缓存并继续返回不可用");
        } finally {
            if (prevLib == null) {
                System.clearProperty(PilotNativeLocator.PROP_NATIVE_LIB);
            } else {
                System.setProperty(PilotNativeLocator.PROP_NATIVE_LIB, prevLib);
            }
            PilotNativeLibrary.resetForTests();
        }
    }

    @Test
    void nativeGitDiffNlpShellAstAndMediaSimdWorkEndToEnd() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过原生实测");

        // 1. Rust imara-diff Histogram unified diff
        String diff = UnifiedDiff.create("src/Demo.java", "a\nb\nc\n", "a\nb2\nc\nd\n");
        assertTrue(diff.contains("diff --git a/src/Demo.java b/src/Demo.java"), diff);
        assertTrue(diff.contains("-b\n+b2\n"), diff);
        assertTrue(diff.contains("+d\n"), diff);

        // 2. Rust tiktoken BPE + Okapi BM25
        int exactTokens = TokenEstimate.exactBpe("public class Engine { /* 支付超时重试策略 */ }");
        assertTrue(exactTokens > 5 && exactTokens < 35, "tiktoken 精确计数应在合理区间内: " + exactTokens);
        var bm25 =
            PilotNativeNlp.bm25Rank("支付超时重试", List.of(new PilotNativeNlp.Bm25Doc("other", "主题色配置", "使用纯炭灰语义 Token"),
                new PilotNativeNlp.Bm25Doc("pay", "支付网关超时重试", "网络超时自动退避重试")), 5).orElseThrow();
        assertEquals(1, bm25.size());
        assertEquals("pay", bm25.getFirst().id());

        // 3. Rust tree-sitter-bash 真 AST 安全分析
        var ansiAst = PilotNativeShell.analyze("echo $'hello\\nrm -rf /'").orElseThrow();
        assertTrue(ansiAst.parsed());
        assertTrue(ansiAst.hasAnsiCString());
        var procSubAst = PilotNativeShell.analyze("diff <(ls a) <(ls b)").orElseThrow();
        assertTrue(procSubAst.hasProcessSubstitution());
        var safeAst = PilotNativeShell.analyze("git status -s && rg TODO src").orElseThrow();
        assertFalse(safeAst.hasCommandSubstitution());
        assertFalse(safeAst.hasAnsiCString());
        assertFalse(safeAst.depthExceeded());
        assertTrue(safeAst.commandNames().contains("git"));
        var deepAst = PilotNativeShell.analyze("(".repeat(280) + "echo hi" + ")".repeat(280)).orElseThrow();
        assertTrue(deepAst.depthExceeded(), "超深 Shell AST 必须标记 depthExceeded 触发 fail-closed");

        // 4. Rust SIMD image inspect & normalize
        var img = new BufferedImage(240, 120, BufferedImage.TYPE_INT_RGB);
        var baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        byte[] pngBytes = baos.toByteArray();
        var inspected = PilotNativeMedia.inspect(pngBytes).orElseThrow();
        assertTrue(inspected.valid());
        assertEquals("image/png", inspected.detectedMime());
        assertEquals(240, inspected.width());
        var normalized = ImageFiles.normalize(pngBytes, 100, 500_000, 1_000_000);
        assertTrue(normalized.ok());
        assertEquals(100, normalized.width());
        assertEquals(50, normalized.height());

        // 5. Rust POSIX 进程信号系统调用（零 ps/kill 子进程，拒绝发给自身）
        var selfSignal =
            PilotNativeSystem.signalProcess(ProcessHandle.current().pid(), "TERM", true, false).orElseThrow();
        assertFalse(selfSignal.delivered(), "原生信号接口绝不允许向当前进程发送信号");
        if (!HostOs.isWindows()) {
            assertTrue(selfSignal.supported());
            Process sleeper = new ProcessBuilder("/bin/sleep", "30").start();
            try {
                var childSig = PilotNativeSystem.signalProcess(sleeper.pid(), "TERM", false, false).orElseThrow();
                assertTrue(childSig.supported());
                assertTrue(childSig.delivered());
                assertTrue(sleeper.waitFor(5, TimeUnit.SECONDS));
            } finally {
                sleeper.destroyForcibly();
            }
        }
    }

    @Test
    void phase2GitNlpAndShellBridgesFallbackCleanlyWhenNativeDisabled() {
        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            assertTrue(PilotNativeGit.statusPorcelain(workspace, 50).isEmpty());
            assertTrue(PilotNativeGit.logRecent(workspace, 10).isEmpty());
            assertTrue(PilotNativeGit.worktrees(workspace).isEmpty());
            assertTrue(PilotNativeGit.workingDiff(workspace, List.of(), "head", 3).isEmpty());
            assertTrue(PilotNativeNlp
                .indexUpsert(workspace, "ns", List.of(new PilotNativeNlp.IndexDoc("id1", "title", "body"))).isEmpty());
            assertTrue(PilotNativeNlp.indexDelete(workspace, "ns", List.of("id1")).isEmpty());
            assertTrue(PilotNativeNlp.hybridSearch(workspace, "ns", "query", 10).isEmpty());
            assertTrue(PilotNativeShell.analyze("Get-Location", PilotNativeShell.SHELL_POWERSHELL).isEmpty());
        } finally {
            if (previous == null) {
                System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
            } else {
                System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, previous);
            }
            PilotNativeLibrary.resetForTests();
        }
    }

    @Test
    void phase2GitNlpAndShellBridgesWorkEndToEndOverFfm() throws Exception {
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "未构建 pilot_core_native 动态库时跳过 Phase-2 原生实测");

        // 1. Phase-2 in-process Git ops: status_porcelain / log_recent / worktrees / working_diff
        Path repoDir = Path.of("").toAbsolutePath().normalize();
        var status = PilotNativeGit.statusPorcelain(repoDir, 200, true).orElseThrow();
        assertTrue(status.gitRepo());
        assertTrue(status.hasHead());
        var log = PilotNativeGit.logRecent(repoDir, 5).orElseThrow();
        assertTrue(log.gitRepo());
        assertFalse(log.commits().isEmpty());
        var worktrees = PilotNativeGit.worktrees(repoDir).orElseThrow();
        assertTrue(worktrees.gitRepo());
        assertFalse(worktrees.worktrees().isEmpty());
        var workingDiff = PilotNativeGit.workingDiff(repoDir, List.of(), "head", 3).orElseThrow();
        assertTrue(workingDiff.gitRepo());

        // 2. Phase-2 Tantivy persistent hybrid index ops: index_upsert / hybrid_search / index_delete
        Path idxDir = workspace.resolve("tantivy-e2e");
        int indexed = PilotNativeNlp
            .indexUpsert(idxDir, "bridge-e2e",
                List.of(new PilotNativeNlp.IndexDoc("doc-pay", "PaymentGateway 超时重试策略",
                    "Handling retrying network timeouts with exponential backoff.", "project", "2026-12-16")))
            .orElseThrow();
        assertEquals(1, indexed);
        var hits = PilotNativeNlp.hybridSearch(idxDir, "bridge-e2e", "gateway retry 超时", 5, "project").orElseThrow();
        assertEquals(1, hits.size());
        assertEquals("doc-pay", hits.getFirst().id());
        assertTrue(hits.getFirst().score() > 0.0);
        int deleted = PilotNativeNlp.indexDelete(idxDir, "bridge-e2e", List.of("doc-pay")).orElseThrow();
        assertEquals(1, deleted);
        var afterDelete = PilotNativeNlp.hybridSearch(idxDir, "bridge-e2e", "gateway retry", 5).orElseThrow();
        assertTrue(afterDelete.isEmpty());

        // 3. Phase-2 PowerShell AST + safe multiline readonly ops
        var psSafe = PilotNativeShell
            .analyze("Get-Location\nGet-ChildItem src\ngit status -s", PilotNativeShell.SHELL_POWERSHELL).orElseThrow();
        assertEquals(PilotNativeShell.SHELL_POWERSHELL, psSafe.shell());
        assertTrue(psSafe.parsed());
        assertTrue(psSafe.safeMultilineReadonly());
        var psUnsafe =
            PilotNativeShell.analyze("Invoke-Expression $payload", PilotNativeShell.SHELL_POWERSHELL).orElseThrow();
        assertTrue(psUnsafe.parsed());
        assertTrue(psUnsafe.hasEvalOrSource());
        assertFalse(psUnsafe.safeMultilineReadonly());
        var bashSafe = PilotNativeShell.analyze("git status -s\ngit log -n 3 --oneline").orElseThrow();
        assertTrue(bashSafe.safeMultilineReadonly());
        var bashUnsafe = PilotNativeShell.analyze("git status -s\nrm -rf target").orElseThrow();
        assertFalse(bashUnsafe.safeMultilineReadonly());
    }
}
