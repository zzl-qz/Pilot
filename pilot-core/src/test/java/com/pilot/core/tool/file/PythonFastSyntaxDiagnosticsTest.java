package com.pilot.core.tool.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

class PythonFastSyntaxDiagnosticsTest {
    @TempDir
    Path workspace;

    @Test
    void editFileReportsPythonIndentationAndSyntaxErrorsWithExactLineAndSnippet() throws IOException {
        Path pyFile = Files.createDirectories(workspace.resolve("src/click")).resolve("_termui_impl.py");
        Files.writeString(pyFile, """
            def choose_color(options):
                for option in options:
                    if option == "-R":
                        return True
                    elif option.startswith("--raw-control-chars"):
                        return True
                return None
            """);
        assumeTrue(PythonSyntaxChecker.resolveExecutable(pyFile) != null, "需要本机或虚拟环境 Python");

        EditFileTool tool = new EditFileTool(new PathValidator(workspace));

        // 1. 引入真实的 IndentationError（复现 batch1-py 的 elif 缩进错位）
        String brokenIndent = tool.execute(Map.of("path", "src/click/_termui_impl.py", "old_string",
            "        elif option.startswith(\"--raw-control-chars\"):", "new_string",
            "    elif option.startswith(\"--raw-control-chars\"):"));
        assertTrue(brokenIndent.startsWith("已修改 src/click/_termui_impl.py"), brokenIndent);
        assertTrue(brokenIndent.contains("[语法诊断]"), brokenIndent);
        assertTrue(brokenIndent.contains("src/click/_termui_impl.py:5:"), brokenIndent);
        assertTrue(brokenIndent.contains("IndentationError") || brokenIndent.contains("SyntaxError"), brokenIndent);
        assertTrue(brokenIndent.contains("错误附近代码（src/click/_termui_impl.py"), brokenIndent);
        assertTrue(brokenIndent.contains("> 5:"), brokenIndent);

        // 2. 修复缩进后无任何语法报错
        String fixed = tool.execute(Map.of("path", "src/click/_termui_impl.py", "old_string",
            "    elif option.startswith(\"--raw-control-chars\"):", "new_string",
            "        elif option.startswith(\"--raw-control-chars\"):"));
        assertTrue(fixed.startsWith("已修改 src/click/_termui_impl.py"), fixed);
        assertFalse(fixed.contains("[语法诊断]"), "修复后不应再报语法错误：" + fixed);
        assertTrue(FastSyntaxDiagnostics.checkFile(pyFile, "src/click/_termui_impl.py").isEmpty());
    }

    @Test
    void writeAndCreateFileAlsoTriggerPythonFastSyntaxDiagnostics() throws IOException {
        Path probe = workspace.resolve("probe.py");
        assumeTrue(PythonSyntaxChecker.resolveExecutable(probe) != null, "需要本机或虚拟环境 Python");

        PathValidator paths = new PathValidator(workspace);
        ReadTracker reads = new ReadTracker();
        CreateFileTool createTool = new CreateFileTool(paths, SnapshotSink.none(), reads);
        String createdBroken = createTool.execute(Map.of("path", "broken_new.py", "content", "def f(:\n    pass\n"));
        assertTrue(createdBroken.contains("[语法诊断]"), createdBroken);
        assertTrue(createdBroken.contains("broken_new.py:1:"), createdBroken);
        assertTrue(createdBroken.contains("> 1:"), createdBroken);

        WriteFileTool writeTool = new WriteFileTool(paths, SnapshotSink.none(), reads, PostEditDiagnostics.none());
        String wroteBroken =
            writeTool.execute(Map.of("path", "written.py", "content", "x = 1\nif x == 1\n    print(x)\n"));
        assertTrue(wroteBroken.contains("[语法诊断]"), wroteBroken);
        assertTrue(wroteBroken.contains("written.py:2:"), wroteBroken);
        assertTrue(wroteBroken.contains("SyntaxError"), wroteBroken);
    }

    @Test
    void prefersWorkspaceVenvPythonAcrossPosixAndWindowsLayouts() throws IOException {
        Path nestedPy = Files.createDirectories(workspace.resolve("pkg/sub")).resolve("mod.py");
        Files.writeString(nestedPy, "x = 1\n");

        // POSIX .venv/bin/python
        Path posixPython = Files.createDirectories(workspace.resolve(".venv/bin")).resolve("python");
        Files.writeString(posixPython, "#!/bin/sh\n");
        posixPython.toFile().setExecutable(true);
        assertEquals(posixPython.toString(), PythonSyntaxChecker.findWorkspaceVenvPython(nestedPy, false));

        // Windows .venv/Scripts/python.exe
        Path winPython = Files.createDirectories(workspace.resolve(".venv/Scripts")).resolve("python.exe");
        Files.writeString(winPython, "stub");
        assertEquals(winPython.toString(), PythonSyntaxChecker.findWorkspaceVenvPython(nestedPy, true));

        // Windows PATH 解析跳过 Microsoft Store 占位别名，优先选择真实安装
        Path fakeStoreDir = Files.createDirectories(workspace.resolve("Microsoft/WindowsApps"));
        Path storeStub = fakeStoreDir.resolve("python.exe");
        Files.writeString(storeStub, "store");
        Path realWinDir = Files.createDirectories(workspace.resolve("Python312"));
        Path realWinPy = realWinDir.resolve("python.exe");
        Files.writeString(realWinPy, "real");
        String pathEnv = fakeStoreDir + ";" + realWinDir;
        assertEquals(realWinPy.toString(), PythonSyntaxChecker.findPythonOnPath(pathEnv, true));
        assertNull(PythonSyntaxChecker.findPythonOnPath("", false));
    }

    @Test
    void skipsGracefullyWhenPythonIsUnavailableOrTimesOut() {
        List<FastSyntaxDiagnostics.SyntaxError> missing = PythonSyntaxChecker
            .checkWithExecutable("/nonexistent/pilot-no-python-bin", "demo.py", "def broken(:\n", 500L);
        assertTrue(missing.isEmpty(), "无可用 Python 环境时应优雅跳过而不报错");

        List<FastSyntaxDiagnostics.SyntaxError> parsed = PythonSyntaxChecker.parseDiagnosticJson("demo.py",
            "{\"type\":\"IndentationError\",\"line\":12,\"col\":4,\"msg\":\"unexpected indent\"}");
        assertEquals(1, parsed.size());
        assertNotNull(parsed.getFirst());
        assertEquals("demo.py:12:4: IndentationError: unexpected indent", parsed.getFirst().format());

        assertTrue(PythonSyntaxChecker.parseDiagnosticJson("demo.py", "not-json").isEmpty());
    }

    @Test
    void fastSyntaxDiagnosticsAlignsJavaReleaseFiltersJep512AndEscapesUnicodeFileName() throws IOException {
        Path project = Files.createDirectories(workspace.resolve("java17-unicode"));
        Files.writeString(project.resolve("pom.xml"),
            "<project><properties><java.version>17</java.version></properties></project>");
        Path src = Files.createDirectories(project.resolve("src/main/java/com/demo"));
        Path unicodeFile = src.resolve("中文示例.java");
        Files.writeString(unicodeFile, """
            package com.demo;
            public class Demo {
                void ok() {
                }
            }
                void orphan() {
                }
            }
            """);

        List<FastSyntaxDiagnostics.SyntaxError> errors =
            FastSyntaxDiagnostics.checkFile(unicodeFile, "java17-unicode/src/main/java/com/demo/中文示例.java");
        assertFalse(errors.isEmpty(), "中文文件名下应检出真实语法错而不抛 URI 异常");
        assertTrue(errors.stream().noneMatch(e -> e.message().toLowerCase().contains("compact source file")),
            "FastSyntaxDiagnostics 应同步对齐 --release 并过滤 JEP 512 伪错：" + errors);
    }
}
