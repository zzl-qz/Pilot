package com.pilot.core.nativebridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.SymbolKind;
import com.pilot.core.tool.code.CodeSymbolTool;
import com.pilot.core.tool.file.GlobFilesTool;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.HostOs;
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

        var content = PilotNativeSearch
            .searchContent(workspace, "needleToken", null, 1, 50, SearchTool.SKIPPED_DIRECTORIES).orElseThrow();
        assertTrue(content.lines().stream().anyMatch(l -> "src/Alpha.java".equals(l.path()) && !l.context()));
        assertFalse(content.lines().stream().anyMatch(l -> l.path().contains("node_modules")));

        var counts = PilotNativeSearch.searchFiles(workspace, "needleToken", "*.java", SearchTool.SKIPPED_DIRECTORIES)
            .orElseThrow();
        assertEquals(1, counts.size());
        assertEquals("src/Alpha.java", counts.getFirst().path());

        var ide = PilotNativeSearch
            .searchIde(workspace, "needleToken", true, true, false, "*.java", 20, 1, SearchTool.SKIPPED_DIRECTORIES)
            .orElseThrow();
        assertEquals(1, ide.totalMatches());
        assertEquals(2, ide.items().getFirst().line());
        assertEquals(8, ide.items().getFirst().column());

        var globs =
            PilotNativeSearch.globFiles(workspace, "**/*.java", 20, SearchTool.SKIPPED_DIRECTORIES).orElseThrow();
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
}
