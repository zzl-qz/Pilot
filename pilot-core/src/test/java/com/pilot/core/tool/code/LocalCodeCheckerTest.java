package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.util.HostOs;

class LocalCodeCheckerTest {
    @TempDir
    Path workspace;

    @Test
    void runsTheInstalledCheckerAndHidesSymbolsWithoutOne() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        Files.writeString(workspace.resolve("App.ts"), "function save() {}\n");
        LocalCodeChecker checker =
            new LocalCodeChecker(workspace, "tsc"::equals, (dir, command) -> "App.ts:1: 类型不匹配\nnoise\n");
        CodeDiagnosticsTool diagnostics =
            new CodeDiagnosticsTool(() -> checker.available() ? "ready" : "", checker::diagnose);
        CodeSymbolTool symbols = new CodeSymbolTool(checker::available, checker::outline);

        assertTrue(checker.available());
        assertEquals(List.of("tsc", "--noEmit", "--pretty", "false"), checker.resolvePlanForTest("").command());
        assertTrue(diagnostics.execute(Map.of()).contains("App.ts:1: 类型不匹配"));
        assertTrue(symbols.execute(Map.of("path", "App.ts")).contains("App.ts:1: save"));

        LocalCodeChecker missing = new LocalCodeChecker(workspace, name -> false, (dir, command) -> "");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new CodeDiagnosticsTool(() -> missing.available() ? "ready" : ""));
        registry.register(new CodeSymbolTool(missing::available, missing::outline));
        assertFalse(registry.names().contains(CodeSymbolTool.NAME));
        assertFalse(registry.names().contains(CodeDiagnosticsTool.NAME));
    }

    @Test
    void mavenMultiModuleRunsTestCompileAndParsesErrors() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Path moduleFile = workspace.resolve("pilot-core/src/main/java/Foo.java");
        Files.createDirectories(moduleFile.getParent());
        Files.writeString(workspace.resolve("pilot-core/pom.xml"), "<project/>");
        Files.writeString(moduleFile, "class Foo {}\n");

        List<String> captured = new ArrayList<>();
        String mavenOut = "[INFO] Compiling 1 source file\n" + "[ERROR] " + moduleFile.toAbsolutePath()
            + ":[12,9] cannot find symbol\n" + "  symbol:   variable bar\n" + "[ERROR] BUILD FAILURE\n";
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> {
            captured.addAll(cmd);
            return mavenOut;
        });

        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> checker.available() ? "ready" : "", checker::diagnose);
        String result = tool.execute(Map.of("path", "pilot-core/src/main/java/Foo.java"));

        assertEquals(List.of("mvn", "test-compile", "-B", "-pl", "pilot-core", "-am"), captured);
        assertTrue(result.contains("pilot-core/src/main/java/Foo.java:12: cannot find symbol (symbol:   variable bar)"),
            result);
    }

    @Test
    void monorepoTypeScriptSubdirUsesLocalTscAndNormalizesParenDiagnostics() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Path frontend = workspace.resolve("pilot-web/frontend");
        Files.createDirectories(frontend.resolve("src"));
        Path bin = Files.createDirectories(frontend.resolve("node_modules/.bin"));
        Files.writeString(frontend.resolve("tsconfig.json"), "{}");
        Files.writeString(bin.resolve(tscShim()), "#!/bin/sh\n");
        Files.writeString(frontend.resolve("src/App.tsx"), "export const x = 1;\n");
        Files.writeString(frontend.resolve("src/Other.tsx"), "export const y = 2;\n");

        List<Path> dirs = new ArrayList<>();
        LocalCodeChecker checker = new LocalCodeChecker(workspace, name -> false, (dir, cmd) -> {
            dirs.add(dir);
            return "src/App.tsx(8,3): error TS2322: Type 'string' is not assignable to type 'number'.\n"
                + "src/Other.tsx(2,1): error TS2304: Cannot find name 'foo'.\n";
        });

        assertTrue(checker.available());
        String appOnly = checker.diagnose("pilot-web/frontend/src/App.tsx");
        assertEquals(List.of(frontend.toAbsolutePath().normalize()), dirs);
        assertTrue(appOnly.contains("pilot-web/frontend/src/App.tsx:8: error TS2322"), appOnly);
        assertFalse(appOnly.contains("Other.tsx"), appOnly);

        Files.writeString(frontend.resolve("src/Clean.tsx"), "export const ok = true;\n");
        String cleanNote = checker.diagnose("pilot-web/frontend/src/Clean.tsx");
        assertTrue(cleanNote.startsWith("当前文件无诊断错误"), cleanNote);
        assertTrue(cleanNote.contains("pilot-web/frontend/src/App.tsx:8:"), cleanNote);
    }

    @Test
    void supportsRustGoPythonGradleAndRejectsEscapingPath() throws Exception {
        Files.writeString(workspace.resolve("Cargo.toml"), "[package]\nname='demo'\n");
        LocalCodeChecker rust = new LocalCodeChecker(workspace, "cargo"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan rustPlan = rust.resolvePlanForTest("");
        assertNotNull(rustPlan);
        assertEquals(List.of("cargo", "check", "--message-format=short"), rustPlan.command());
        assertEquals("", rust.diagnose(""));

        assertTrue(rust.diagnose("../outside.rs").startsWith("ERROR:"));
    }

    @Test
    void zeroErrorRunReportsCleanViaDiagnosticsTool() throws Exception {
        Files.writeString(workspace.resolve("go.mod"), "module example.com/demo\n");
        Files.writeString(workspace.resolve("main.go"), "package main\n");
        LocalCodeChecker goChecker = new LocalCodeChecker(workspace, "go"::equals, (dir, cmd) -> "");
        CodeDiagnosticsTool tool =
            new CodeDiagnosticsTool(() -> goChecker.available() ? "ready" : "", goChecker::diagnose);

        assertEquals(CodeDiagnosticsTool.NO_DIAGNOSTICS, tool.execute(Map.of("path", "main.go")));
    }

    @Test
    void parsesPyrightAndSupportsGradleWrapper() throws Exception {
        Files.writeString(workspace.resolve("pyproject.toml"), "[project]\nname='demo'\n");
        Files.writeString(workspace.resolve("app.py"), "x: int = 'bad'\n");
        LocalCodeChecker py = new LocalCodeChecker(workspace, "pyright"::equals,
            (dir, cmd) -> workspace.resolve("app.py") + ":1:10 - error: Type mismatch\n");
        String diag = py.diagnose("app.py");
        assertEquals("app.py:1: error: Type mismatch", diag);

        Path gradleDir = workspace.resolve("gradle-sub");
        Files.createDirectories(gradleDir);
        Files.writeString(gradleDir.resolve("build.gradle.kts"), "");
        LocalCodeChecker gradle = new LocalCodeChecker(gradleDir, "gradle"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan plan = gradle.resolvePlanForTest("");
        assertNotNull(plan);
        assertEquals(List.of("gradle", "compileTestJava", "--console=plain"), plan.command());
    }

    @Test
    void mavenNonLineBuildFailureReportsErrorInsteadOfCleanPass() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        LocalCodeChecker maven = new LocalCodeChecker(workspace, "mvn"::equals,
            (dir, cmd) -> "[ERROR] Failed to execute goal: dependency missing\n");
        String diag = maven.diagnose("");
        assertTrue(diag.startsWith("ERROR: Maven 检查失败"), diag);
        assertTrue(diag.contains("dependency missing"), diag);
    }

    @Test
    void avoidsCrossLanguageMisroutingAndSupportsGradleSubmoduleAndTsSolution() throws Exception {
        // 多语言仓库：有 pom.xml 且 mvn 可用，但前端没有 tsc，查 .ts 文件不得误路由到 mvn
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Path tsDir = Files.createDirectories(workspace.resolve("web/src"));
        Files.writeString(workspace.resolve("web/tsconfig.json"),
            "{\"files\": [], \"references\": [{\"path\": \"./tsconfig.app.json\"}]}");
        Files.writeString(tsDir.resolve("app.ts"), "export const x: number = 1;\n");

        LocalCodeChecker noTsc = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> "SHOULD_NOT_RUN");
        assertEquals(null, noTsc.resolvePlanForTest("web/src/app.ts"));
        assertTrue(noTsc.diagnose("web/src/app.ts").startsWith("ERROR: 没有可用的代码检查器"));

        // 有 tsc 时，solution 风格 tsconfig.json（files: [] + references）必须带 -b --noEmit
        LocalCodeChecker withTsc = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan tsPlan = withTsc.resolvePlanForTest("web/src/app.ts");
        assertNotNull(tsPlan);
        assertEquals(List.of("tsc", "-b", "--noEmit", "--pretty", "false"), tsPlan.command());

        // Gradle 多模块仓库：针对子模块文件限定 :services:billing:compileTestJava
        Path gradleRoot = Files.createDirectories(workspace.resolve("gradle-mono"));
        Files.writeString(gradleRoot.resolve("settings.gradle.kts"), "include(\":services:billing\")\n");
        Path billingSrc = Files.createDirectories(gradleRoot.resolve("services/billing/src/main/java"));
        Files.writeString(gradleRoot.resolve("services/billing/build.gradle.kts"), "");
        Files.writeString(billingSrc.resolve("Bill.java"), "class Bill {}\n");

        LocalCodeChecker gradle = new LocalCodeChecker(gradleRoot, "gradle"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan gPlan = gradle.resolvePlanForTest("services/billing/src/main/java/Bill.java");
        assertNotNull(gPlan);
        assertEquals(List.of("gradle", ":services:billing:compileTestJava", "--console=plain"), gPlan.command());
    }

    @Test
    void diagnoseStructuredReturnsEntriesMetadataAndKeepsLegacySummaryIdentical() throws Exception {
        Path frontend = Files.createDirectories(workspace.resolve("web/src"));
        Files.writeString(workspace.resolve("web/tsconfig.json"), "{}");
        Files.writeString(frontend.resolve("App.tsx"), "export const a: number = 'bad';\n");
        Files.writeString(frontend.resolve("Other.tsx"), "export const b = 1;\n");

        String tscOut = "src/App.tsx(1,14): error TS2322: Type 'string' is not assignable to type 'number'.\n"
            + "src/Other.tsx(1,7): warning TS6133: 'b' is declared but its value is never read.\n";
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> tscOut);

        LocalCodeChecker.StructuredResult all = checker.diagnoseStructured("");
        assertTrue(all.available());
        assertFalse(all.timedOut());
        assertEquals("tsc", all.checker());
        assertEquals(2, all.entries().size());
        assertEquals("web/src/App.tsx", all.entries().get(0).path());
        assertEquals(1, all.entries().get(0).line());
        assertEquals(14, all.entries().get(0).column());
        assertEquals(LocalCodeChecker.Severity.ERROR, all.entries().get(0).severity());
        assertEquals(LocalCodeChecker.Severity.WARNING, all.entries().get(1).severity());
        assertEquals(checker.diagnose(""), all.rawSummary());

        LocalCodeChecker.StructuredResult singleFile = checker.diagnoseStructured("web/src/App.tsx");
        assertEquals(1, singleFile.entries().size());
        assertEquals("web/src/App.tsx", singleFile.entries().get(0).path());
        assertEquals(checker.diagnose("web/src/App.tsx"), singleFile.rawSummary());

        LocalCodeChecker.StructuredResult escaped = checker.diagnoseStructured("../escape.ts");
        assertFalse(escaped.available());
        assertTrue(escaped.entries().isEmpty());
        assertTrue(escaped.rawSummary().startsWith("ERROR:"));
    }

    @Test
    void checksJavaScriptFilesWithNodeCheckAndParsesCaretColumn() throws Exception {
        Path js = workspace.resolve("public/app.js");
        Files.createDirectories(js.getParent());
        Files.writeString(js, "const a = {;\n");
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "node"::equals, (dir, cmd) -> js.toAbsolutePath()
            + ":1\nconst a = {;\n           ^\n\nSyntaxError: Unexpected token ';'\n");
        LocalCodeChecker.CheckPlan plan = checker.resolvePlanForTest("public/app.js");
        assertNotNull(plan);
        assertEquals(List.of("node", "--check", "public/app.js"), plan.command());
        LocalCodeChecker.StructuredResult res = checker.diagnoseStructured("public/app.js");
        assertEquals(1, res.entries().size());
        assertEquals("public/app.js", res.entries().getFirst().path());
        assertEquals(1, res.entries().getFirst().line());
        assertEquals(12, res.entries().getFirst().column());
        assertTrue(res.entries().getFirst().message().contains("SyntaxError"));
    }

    @Test
    void nestedMultiModuleMavenResolvesAggregatorRootAndInProcessJavaSyntaxCheckAvoidsSiblingFalsePositives()
        throws Exception {
        Path backend = Files.createDirectories(workspace.resolve("backend"));
        Files.writeString(backend.resolve("pom.xml"),
            "<project><modules><module>service-a</module></modules></project>");
        Path serviceA = Files.createDirectories(backend.resolve("service-a/src/main/java/com/demo"));
        Files.writeString(backend.resolve("service-a/pom.xml"), "<project/>");
        Path validJava = serviceA.resolve("ServiceA.java");
        Files.writeString(validJava,
            "package com.demo;\nimport com.sibling.UnknownExternalType;\npublic class ServiceA { UnknownExternalType ref; }\n");

        LocalCodeChecker checker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan plan =
            checker.resolvePlanForTest("backend/service-a/src/main/java/com/demo/ServiceA.java");
        assertNotNull(plan);
        assertEquals(backend.toAbsolutePath().normalize(), plan.workingDir());
        assertEquals(List.of("mvn", "test-compile", "-B", "-pl", "service-a", "-am"), plan.command());

        // 进程内 Java 语法检查不因引用兄弟模块符号误报，但立即捕获真实语法错误
        assertTrue(LocalCodeChecker.checkJavaSyntax(validJava, "backend/service-a/src/main/java/com/demo/ServiceA.java")
            .isEmpty());

        Path brokenJava = serviceA.resolve("Broken.java");
        Files.writeString(brokenJava, "package com.demo;\npublic class Broken {\n    void run( {\n}\n");
        List<LocalCodeChecker.DiagnosticEntry> syntaxErrors =
            LocalCodeChecker.checkJavaSyntax(brokenJava, "backend/service-a/src/main/java/com/demo/Broken.java");
        assertFalse(syntaxErrors.isEmpty(), "应立即捕获 Java 语法错误");
        assertEquals(LocalCodeChecker.Severity.ERROR, syntaxErrors.getFirst().severity());
        assertEquals(3, syntaxErrors.getFirst().line());
    }

    /** npm 在 Windows 上装的是 {@code tsc.cmd}；只写无后缀 sh 脚本时调度器认不到。 */
    private static String tscShim() {
        return HostOs.isWindows() ? "tsc.cmd" : "tsc";
    }
}
