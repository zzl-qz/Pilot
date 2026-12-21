package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.tool.ToolRegistry;

class CodeDiagnosticsToolTest {
    @Test
    void reportsAtMostFiftyLines() {
        StringBuilder raw = new StringBuilder();
        for (int i = 1; i <= 60; i++) {
            raw.append("src/A.java:").append(i).append(": 错误\n");
        }
        String result = new CodeDiagnosticsTool(raw::toString).execute(Map.of());
        assertTrue(result.contains("src/A.java:1: 错误"), result);
        assertTrue(result.contains("已截断到 50 条"), result);
        assertFalse(result.contains("src/A.java:51:"));
    }

    @Test
    void zeroDiagnosticsReturnsCleanPassInsteadOfUnavailableError() {
        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> "ready", path -> "");
        assertEquals(CodeDiagnosticsTool.NO_DIAGNOSTICS, tool.execute(Map.of()));
    }

    @Test
    void explicitCheckerErrorIsPreserved() {
        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> "ready", path -> "ERROR: 代码检查超时");
        assertEquals("ERROR: 代码检查超时", tool.execute(Map.of()));
    }

    @Test
    void unavailableCheckerStillReturnsErrorOnDirectExecute() {
        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> "", path -> "");
        assertTrue(tool.execute(Map.of()).startsWith("ERROR:"));
    }

    @Test
    void missingCheckerIsHiddenUntilItExists() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new CodeDiagnosticsTool(() -> ""));
        assertTrue(registry.names().isEmpty());
        assertFalse(registry.names().contains(CodeDiagnosticsTool.NAME));
    }

    @Test
    void presentCheckerIsVisibleImmediatelyAsCoreTool() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new CodeDiagnosticsTool(() -> "src/A.java:2: 缺少分号"));
        assertTrue(registry.names().contains(CodeDiagnosticsTool.NAME));
        assertTrue(new CodeDiagnosticsTool(() -> "ready").parallelSafe());
    }

    @Test
    void preservesStructuredSummaryHeaderAndRootCauseLinesWithoutColons() {
        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> "ready", path -> """
            主源码编译失败，目标测试文件尚未编译校验（同项目主源码存在 2 处诊断）：
            src/main/java/Foo.java:10: cannot find symbol (symbol: method getName(); location: class Foo)
            """);
        String result = tool.execute(Map.of("path", "src/test/java/FooTest.java"));
        assertTrue(result.contains("主源码编译失败，目标测试文件尚未编译校验"), result);
        assertTrue(result.contains("location: class Foo"), result);

        CodeDiagnosticsTool rootCauseOnly =
            new CodeDiagnosticsTool(() -> "ready", path -> "BUILD FAILURE\ncannot find symbol\n");
        String causeOut = rootCauseOnly.execute(Map.of());
        assertTrue(causeOut.contains("BUILD FAILURE"), causeOut);
        assertTrue(causeOut.contains("cannot find symbol"), causeOut);
    }
}
