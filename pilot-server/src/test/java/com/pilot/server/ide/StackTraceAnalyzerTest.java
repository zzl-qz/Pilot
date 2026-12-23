package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StackTraceAnalyzerTest {
    @TempDir
    Path workspace;

    @Test
    void analyzesJavaChainedTraceMapsInnerClassesAndExtractsTop3ContextSnippets() throws Exception {
        Path pkg = Files.createDirectories(workspace.resolve("pilot-core/src/main/java/com/acme/order"));
        Files.writeString(pkg.resolve("OuterOrder.java"), numberedJavaSource("OuterOrder", 60));
        Files.writeString(pkg.resolve("PaymentGate.java"), numberedJavaSource("PaymentGate", 60));
        Files.writeString(pkg.resolve("TaxCalc.java"), numberedJavaSource("TaxCalc", 60));
        Files.writeString(pkg.resolve("ApiEntry.java"), numberedJavaSource("ApiEntry", 60));

        String trace = """
            java.lang.IllegalStateException: Order checkout failed
            \tat org.springframework.web.servlet.DispatcherServlet.doDispatch(DispatcherServlet.java:1089)
            \tat com.acme.order.ApiEntry.handle(ApiEntry.java:12)
            \tat com.acme.order.OuterOrder$InnerWorker.lambda$submit$0(OuterOrder$InnerWorker.java:35)
            Caused by: java.lang.ArithmeticException: division by zero
            \tat java.base/java.util.Objects.requireNonNull(Objects.java:233)
            \tat com.acme.order.TaxCalc.compute(TaxCalc.java:30)
            \tat com.acme.order.PaymentGate.charge(PaymentGate.java:25)
            """;

        StackTraceAnalyzer analyzer = new StackTraceAnalyzer();
        var analysis = analyzer.analyze(workspace, trace);

        assertEquals("java", analysis.language());
        assertEquals(2, analysis.causes().size());
        assertTrue(analysis.summary().contains("Order checkout failed"));
        assertTrue(analysis.summary().contains("Caused by: java.lang.ArithmeticException"));
        assertEquals(4, analysis.inProjectCount());

        // Spring 与 JDK 帧必须标记为非项目帧
        assertTrue(
            analysis.frames().stream().anyMatch(f -> f.symbol().contains("DispatcherServlet") && !f.inProject()));
        assertTrue(
            analysis.frames().stream().anyMatch(f -> f.symbol().contains("Objects.requireNonNull") && !f.inProject()));

        // 匿名/内部类 OuterOrder$InnerWorker.java 精准映射到 OuterOrder.java
        assertTrue(analysis.frames().stream().anyMatch(f -> f.inProject()
            && "pilot-core/src/main/java/com/acme/order/OuterOrder.java".equals(f.path()) && f.line() == 35));

        // 仅截取前 3 个核心项目帧，且优先包含 Caused by 根因段，每段上下各 20 行带 >>> 行号标注
        assertEquals(3, analysis.snippets().size());
        assertEquals("pilot-core/src/main/java/com/acme/order/TaxCalc.java", analysis.snippets().get(0).path());
        assertEquals(30, analysis.snippets().get(0).focusLine());
        assertEquals(10, analysis.snippets().get(0).startLine());
        assertEquals(50, analysis.snippets().get(0).endLine());
        assertTrue(analysis.snippets().get(0).code().contains(">>> 30 |"));

        assertTrue(analysis.aiPrompt().contains("异常摘要"));
        assertTrue(analysis.aiPrompt().contains("TaxCalc.java:30"));
        assertTrue(analysis.aiPrompt().contains("```java"));
    }

    @Test
    void analyzesNodeTypeScriptViteWithAnsiFileUriAndCrossMachinePaths() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("frontend/src"));
        Path appTsx = src.resolve("App.tsx");
        Path apiTs = src.resolve("api.ts");
        Files.writeString(appTsx, "export function renderApp() {\n  return callApi();\n}\n");
        Files.writeString(apiTs, "export function callApi() {\n  throw new Error('boom');\n}\n");

        String fileUri = apiTs.toRealPath().toUri().toString();
        String trace = "\u001B[31mTypeError: Cannot read properties of undefined\u001B[0m\n" + "    at callApi ("
            + fileUri + ":2:9)\n" + "    at renderApp (http://localhost:5173/frontend/src/App.tsx?t=170000:2:10)\n"
            + "    at processTicks (node:internal/process/task_queues:95:5)\n"
            + "    at run (/app/node_modules/vite/dist/node/index.js:120:4)\n";

        StackTraceAnalyzer analyzer = new StackTraceAnalyzer();
        var analysis = analyzer.analyze(workspace, trace);

        assertEquals("typescript", analysis.language());
        assertEquals(2, analysis.inProjectCount());
        assertTrue(analysis.frames().stream().anyMatch(
            f -> f.inProject() && "frontend/src/api.ts".equals(f.path()) && f.line() == 2 && f.column() == 9));
        assertTrue(analysis.frames().stream()
            .anyMatch(f -> f.inProject() && "frontend/src/App.tsx".equals(f.path()) && f.line() == 2));
        assertTrue(analysis.frames().stream().anyMatch(f -> !f.inProject() && f.path().contains("node_modules")));
        assertEquals(2, analysis.snippets().size());
    }

    @Test
    void analyzesPythonGoRustMavenAndTscErrorsIncludingWindowsPaths() throws Exception {
        Files.createDirectories(workspace.resolve("py"));
        Files.writeString(workspace.resolve("py/app.py"), "def handler():\n    return 1 / 0\n");
        Files.createDirectories(workspace.resolve("cmd/server"));
        Files.writeString(workspace.resolve("cmd/server/main.go"),
            "package main\nfunc main() {\n\tpanic(\"boom\")\n}\n");
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/service.rs"), "pub fn run() {\n    panic!(\"boom\");\n}\n");
        Files.createDirectories(workspace.resolve("web/src"));
        Files.writeString(workspace.resolve("web/src/View.tsx"), "export const v: number = 'x';\n");
        Files.createDirectories(workspace.resolve("core/src/main/java"));
        Files.writeString(workspace.resolve("core/src/main/java/Demo.java"), "class Demo {\n  int x = bad;\n}\n");

        StackTraceAnalyzer analyzer = new StackTraceAnalyzer();

        // Python
        var py = analyzer.analyze(workspace, """
            Traceback (most recent call last):
              File "/usr/lib/python3.11/site-packages/uvicorn/main.py", line 99, in run
              File "%s", line 2, in handler
            ZeroDivisionError: division by zero
            """.formatted(workspace.resolve("py/app.py").toAbsolutePath()));
        assertEquals("python", py.language());
        assertEquals(1, py.inProjectCount());
        assertTrue(py.summary().contains("ZeroDivisionError"), py.summary());
        assertEquals("py/app.py", py.snippets().getFirst().path());

        // Go panic（校验排除 Go stdlib 帧并映射项目帧）
        var go = analyzer.analyze(workspace, """
            panic: runtime error: invalid memory address
            runtime.gopanic(...)
            \t/usr/local/go/src/runtime/panic.go:884 +0x213
            main.main()
            \tC:\\ci\\repo\\cmd\\server\\main.go:3 +0x2a
            """);
        assertEquals("go", go.language());
        assertEquals(1, go.inProjectCount());
        assertTrue(go.frames().stream().anyMatch(f -> !f.inProject() && f.path().contains("runtime/panic.go")));
        assertEquals("cmd/server/main.go", go.snippets().getFirst().path());

        // Rust panic + backtrace
        var rust = analyzer.analyze(workspace, """
            thread 'main' panicked at ./src/service.rs:2:5:
               1: my_crate::service::run
                         at ./src/service.rs:2:5
               2: std::rt::lang_start
                         at /rustc/abc123/library/std/src/rt.rs:166:18
            """);
        assertEquals("rust", rust.language());
        assertTrue(rust.inProjectCount() >= 1);
        assertEquals("src/service.rs", rust.snippets().getFirst().path());

        // Maven Windows /C:/... 格式
        var maven = analyzer.analyze(workspace,
            "[ERROR] /C:/workspace/core/src/main/java/Demo.java:[2,11] cannot find symbol\n");
        assertEquals("maven", maven.language());
        assertEquals(1, maven.inProjectCount());
        assertEquals("core/src/main/java/Demo.java", maven.snippets().getFirst().path());

        // tsc 报错格式
        var tsc = analyzer.analyze(workspace,
            "web\\src\\View.tsx(1,14): error TS2322: Type 'string' is not assignable to type 'number'.\n");
        assertEquals("tsc", tsc.language());
        assertEquals(1, tsc.inProjectCount());
        assertEquals("web/src/View.tsx", tsc.snippets().getFirst().path());

        // 空文本拒绝
        assertThrows(IllegalArgumentException.class, () -> analyzer.analyze(workspace, "   "));
    }

    @Test
    void parsesGoCompilerRustArrowAndTscColonFramesViaCollaborators() throws Exception {
        Files.createDirectories(workspace.resolve("pkg/api"));
        Files.writeString(workspace.resolve("pkg/api/handler.go"), "package api\nfunc Handle() {}\n");
        Files.createDirectories(workspace.resolve("crates/core/src"));
        Files.writeString(workspace.resolve("crates/core/src/lib.rs"), "pub fn init() {}\n");
        Files.createDirectories(workspace.resolve("web/src"));
        Files.writeString(workspace.resolve("web/src/index.ts"), "const x = unknownVar;\n");

        StackTraceAnalyzer analyzer = new StackTraceAnalyzer();

        var goCompile = analyzer.analyze(workspace, "pkg/api/handler.go:2:6: undefined: missingFn\n");
        assertEquals("go", goCompile.language());
        assertEquals(1, goCompile.inProjectCount());
        assertEquals("pkg/api/handler.go", goCompile.frames().getFirst().path());
        assertTrue(goCompile.causes().getFirst().contains("Go 编译错误"));

        var rustArrow = analyzer.analyze(workspace, "  --> crates/core/src/lib.rs:1:5\n");
        assertEquals("rust", rustArrow.language());
        assertEquals(1, rustArrow.inProjectCount());
        assertEquals("crates/core/src/lib.rs", rustArrow.frames().getFirst().path());

        var tscColon = analyzer.analyze(workspace,
            "web/src/index.ts:1:11 - error TS2304: Cannot find name 'unknownVar'.\n");
        assertEquals("tsc", tscColon.language());
        assertEquals(1, tscColon.inProjectCount());
        assertEquals("web/src/index.ts", tscColon.frames().getFirst().path());
        assertTrue(tscColon.causes().getFirst().startsWith("TS2304:"));
    }

    private static String numberedJavaSource(String className, int totalLines) {
        List<String> lines = new ArrayList<>(totalLines);
        lines.add("package com.acme.order;");
        lines.add("public class " + className + " {");
        for (int i = 3; i < totalLines; i++) {
            lines.add("    // line " + i + " in " + className);
        }
        lines.add("}");
        return String.join("\n", lines);
    }
}
