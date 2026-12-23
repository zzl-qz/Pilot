package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
        assertEquals(List.of("tsc", "--noEmit", "--pretty", "false"), checker.resolvePlanForTest("").getCommand());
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
        Files.writeString(workspace.resolve("pom.xml"),
            "<project><modules><module>pilot-core</module></modules></project>");
        Path moduleFile = workspace.resolve("pilot-core/src/main/java/Foo.java");
        Files.createDirectories(moduleFile.getParent());
        Files.writeString(workspace.resolve("pilot-core/pom.xml"), "<project/>");
        Files.writeString(moduleFile, "class Foo {}\n");

        List<String> captured = new ArrayList<>();
        String mavenOut = "[INFO] Compiling 1 source file\n" + "[ERROR] " + moduleFile.toAbsolutePath()
            + ":[12,9] cannot find symbol\n" + "  symbol:   variable bar\n" + "  location: class Foo\n"
            + "[ERROR] BUILD FAILURE\n";
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> {
            captured.addAll(cmd);
            return mavenOut;
        });

        CodeDiagnosticsTool tool = new CodeDiagnosticsTool(() -> checker.available() ? "ready" : "", checker::diagnose);
        String result = tool.execute(Map.of("path", "pilot-core/src/main/java/Foo.java"));

        assertEquals(List.of("mvn", "test-compile", "-B", "-pl", "pilot-core", "-am"), captured);
        assertTrue(result.contains(
            "pilot-core/src/main/java/Foo.java:12: cannot find symbol (symbol:   variable bar; location: class Foo)"),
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
        assertEquals(List.of("cargo", "check", "--tests", "--message-format=short"), rustPlan.getCommand());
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
        assertEquals(List.of("gradle", "compileTestJava", "--console=plain"), plan.getCommand());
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
        assertEquals(List.of("tsc", "-b", "--noEmit", "--pretty", "false"), tsPlan.getCommand());

        // Gradle 多模块仓库：针对子模块文件限定 :services:billing:compileTestJava
        Path gradleRoot = Files.createDirectories(workspace.resolve("gradle-mono"));
        Files.writeString(gradleRoot.resolve("settings.gradle.kts"), "include(\":services:billing\")\n");
        Path billingSrc = Files.createDirectories(gradleRoot.resolve("services/billing/src/main/java"));
        Files.writeString(gradleRoot.resolve("services/billing/build.gradle.kts"), "");
        Files.writeString(billingSrc.resolve("Bill.java"), "class Bill {}\n");

        LocalCodeChecker gradle = new LocalCodeChecker(gradleRoot, "gradle"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan gPlan = gradle.resolvePlanForTest("services/billing/src/main/java/Bill.java");
        assertNotNull(gPlan);
        assertEquals(List.of("gradle", ":services:billing:compileTestJava", "--console=plain"), gPlan.getCommand());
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
        assertEquals(List.of("node", "--check", "public/app.js"), plan.getCommand());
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
        assertEquals(backend.toAbsolutePath().normalize(), plan.getWorkingDir());
        assertEquals(List.of("mvn", "test-compile", "-B", "-pl", "service-a", "-am"), plan.getCommand());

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

    @Test
    void supportsMonorepoHoistedTscSolutionReferencesWithoutFilesKeyAndSkipsDoomedInlineTs() throws Exception {
        // 1. monorepo 根目录提升安装的 node_modules/.bin/tsc 应能被子包 apps/crm_web 复用
        Path rootBin = Files.createDirectories(workspace.resolve("node_modules/.bin"));
        Files.writeString(rootBin.resolve(tscShim()), "#!/bin/sh\n");
        Path crmWeb = Files.createDirectories(workspace.resolve("apps/crm_web/src"));
        // 含 "references" 但没有显式 "files": [] 的 tsconfig.json（且带 JSONC 注释与尾逗号）也必须走 -b --noEmit
        Files.writeString(workspace.resolve("apps/crm_web/tsconfig.json"), """
            {
              // solution config without explicit empty files array
              "references": [{ "path": "./tsconfig.app.json" },],
            }
            """);
        Path appFile = crmWeb.resolve("App.tsx");
        Files.writeString(appFile, "export const x: number = 1;\n");

        LocalCodeChecker checker = new LocalCodeChecker(workspace, name -> false, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan fullPlan = checker.resolvePlanForTest("apps/crm_web/src/App.tsx");
        assertNotNull(fullPlan);
        assertEquals(workspace.resolve("apps/crm_web").toAbsolutePath().normalize(), fullPlan.getWorkingDir());
        String resolvedTsc = HostOs.isWindows() ? fullPlan.getCommand().get(2) : fullPlan.getCommand().getFirst();
        if (HostOs.isWindows()) {
            assertEquals(List.of("cmd", "/c"), fullPlan.getCommand().subList(0, 2));
        }
        assertTrue(resolvedTsc.replace('\\', '/').endsWith("node_modules/.bin/" + tscShim()),
            fullPlan.getCommand().toString());
        assertEquals(List.of("-b", "--noEmit", "--pretty", "false"),
            fullPlan.getCommand().subList(fullPlan.getCommand().size() - 4, fullPlan.getCommand().size()));
        // 内联 3s 快速路径跳过含 references 的 solution tsconfig，避免每次编辑白烧 3.07s 静默超时
        assertEquals(null, checker.resolvePlanForFile(appFile));

        // 2. 大型 TS 子包（>60 个 TS 源码文件）：内联 3s 路径直接跳过，但显式 code_diagnostics 仍完整执行
        Path bigPkg = Files.createDirectories(workspace.resolve("apps/large_web/src"));
        Files.writeString(workspace.resolve("apps/large_web/tsconfig.json"), "{\"compilerOptions\":{\"strict\":true}}");
        for (int i = 0; i < 65; i++) {
            Files.writeString(bigPkg.resolve("File" + i + ".tsx"), "export const v" + i + " = " + i + ";\n");
        }
        assertEquals(null, checker.resolvePlanForFile(bigPkg.resolve("File0.tsx")));
        LocalCodeChecker.CheckPlan bigFullPlan = checker.resolvePlanForTest("apps/large_web/src/File0.tsx");
        assertNotNull(bigFullPlan);
        assertEquals(workspace.resolve("apps/large_web").toAbsolutePath().normalize(), bigFullPlan.getWorkingDir());

        // 3. 小型 TS 子包：正常走内联；一旦真实超时熔断则跳过同项目后续内联，但显式 code_diagnostics 仍可用
        Path smallPkg = Files.createDirectories(workspace.resolve("apps/small_web/src"));
        Files.writeString(workspace.resolve("apps/small_web/tsconfig.json"), "{}");
        Path smallA = Files.writeString(smallPkg.resolve("a.ts"), "export const a = 1;\n");
        Path smallB = Files.writeString(smallPkg.resolve("b.ts"), "export const b = 2;\n");
        assertNotNull(checker.resolvePlanForFile(smallA));
        checker.markInlineTypeScriptTimedOutForTest(workspace.resolve("apps/small_web"));
        assertEquals(null, checker.resolvePlanForFile(smallB));
        assertNotNull(checker.resolvePlanForTest("apps/small_web/src/b.ts"));
    }

    @Test
    void prefersLocalDotVenvAndVenvPythonCheckersCrossPlatformBeforeGlobalPath() throws Exception {
        // .venv 优先于全局 PATH
        Path dotVenvProj = Files.createDirectories(workspace.resolve("py-dotvenv"));
        Files.writeString(dotVenvProj.resolve("pyproject.toml"), "[project]\nname='a'\n");
        Path appA = Files.writeString(dotVenvProj.resolve("app.py"), "x = 1\n");
        Path posixBin = Files.createDirectories(dotVenvProj.resolve(".venv/bin"));
        Path posixPyright = Files.writeString(posixBin.resolve("pyright"), "#!/bin/sh\n");
        Path winBin = Files.createDirectories(dotVenvProj.resolve(".venv/Scripts"));
        Path winPyright = Files.writeString(winBin.resolve("pyright.exe"), "exe");

        LocalCodeChecker checkerA = new LocalCodeChecker(dotVenvProj, name -> true, (dir, cmd) -> "");
        assertEquals(posixPyright.toAbsolutePath().normalize(),
            checkerA.findLocalPythonBinary(dotVenvProj, "pyright", false).toAbsolutePath().normalize());
        assertEquals(winPyright.toAbsolutePath().normalize(),
            checkerA.findLocalPythonBinary(dotVenvProj, "pyright", true).toAbsolutePath().normalize());
        LocalCodeChecker.CheckPlan planA = checkerA.resolvePlanForTest("app.py");
        assertNotNull(planA);
        assertEquals("pyright", planA.getLabel());
        assertTrue(planA.getCommand().getFirst().replace('\\', '/').contains(".venv/"), planA.getCommand().toString());
        assertTrue(Files.isRegularFile(appA));

        // venv/ 内的 ruff 也优先于全局 pyright/ruff
        Path venvProj = Files.createDirectories(workspace.resolve("py-venv"));
        Files.writeString(venvProj.resolve("pyproject.toml"), "[project]\nname='b'\n");
        Files.writeString(venvProj.resolve("main.py"), "y = 2\n");
        Path venvPosixBin = Files.createDirectories(venvProj.resolve("venv/bin"));
        Path venvPosixRuff = Files.writeString(venvPosixBin.resolve("ruff"), "#!/bin/sh\n");
        Path venvWinBin = Files.createDirectories(venvProj.resolve("venv/Scripts"));
        Path venvWinRuff = Files.writeString(venvWinBin.resolve("ruff.exe"), "exe");

        LocalCodeChecker checkerB = new LocalCodeChecker(venvProj, name -> true, (dir, cmd) -> "");
        assertEquals(venvPosixRuff.toAbsolutePath().normalize(),
            checkerB.findLocalPythonBinary(venvProj, "ruff", false).toAbsolutePath().normalize());
        assertEquals(venvWinRuff.toAbsolutePath().normalize(),
            checkerB.findLocalPythonBinary(venvProj, "ruff", true).toAbsolutePath().normalize());
        LocalCodeChecker.CheckPlan planB = checkerB.resolvePlanForTest("main.py");
        assertNotNull(planB);
        assertEquals("ruff", planB.getLabel());
        assertTrue(planB.getCommand().getFirst().replace('\\', '/').contains("venv/"), planB.getCommand().toString());
    }

    @Test
    void javaSyntaxCheckDetectsProjectReleaseAndNeverEmitsJdk25CompactSourceErrorForJava17() throws Exception {
        // 1. 多模块 Maven 项目在父 pom.xml 中声明 <java.version>17</java.version>（含注释与属性间接引用）
        Path srmRoot = Files.createDirectories(workspace.resolve("srm-api"));
        Files.writeString(srmRoot.resolve("pom.xml"), """
            <project>
              <properties>
                <!-- <java.version>11</java.version> -->
                <java.version>17</java.version>
                <maven.compiler.release>${java.version}</maven.compiler.release>
              </properties>
            </project>
            """);
        Path moduleSrc = Files.createDirectories(srmRoot.resolve("srm-auth/src/main/java/com/example/auth"));
        Files.writeString(srmRoot.resolve("srm-auth/pom.xml"), "<project><parent/></project>");
        // 模拟编辑中途出现多余闭合花括号（在 JDK 25 无 --release 时会误触发 JEP 512 compact source file 错误）
        Path brokenJava17 = moduleSrc.resolve("AuthFilter.java");
        Files.writeString(brokenJava17, """
            package com.example.auth;

            public class AuthFilter {
                void init() {
                }
            }
                void cleanup() {
                }
            }
            """);

        assertEquals(17, LocalCodeChecker.detectProjectJavaRelease(brokenJava17));
        List<LocalCodeChecker.DiagnosticEntry> errors = LocalCodeChecker.checkJavaSyntax(brokenJava17,
            "srm-api/srm-auth/src/main/java/com/example/auth/AuthFilter.java");
        assertFalse(errors.isEmpty(), "真实语法错误（多余花括号）必须被检出");
        assertTrue(errors.stream().noneMatch(e -> e.message().toLowerCase().contains("compact source file")),
            "Java 17 项目绝不能报 JDK 25 JEP 512 的 compact source file 错误：" + errors);
        assertTrue(errors.stream().noneMatch(e -> e.line() == 1), "错误应指向真正出错的行，而非第 1 行 package 声明：" + errors);

        // Java 17 项目应按 --release 17 解析：正常 Java 17 文件无错，但 Java 22+ 未命名变量应被按 Java 17 语法拦截
        Path validJava17 = Files.writeString(moduleSrc.resolve("Valid17.java"),
            "package com.example.auth;\npublic record Valid17(String id) {}\n");
        assertTrue(LocalCodeChecker.checkJavaSyntax(validJava17, "Valid17.java").isEmpty());
        Path java22SyntaxIn17 = Files.writeString(moduleSrc.resolve("UnnamedVar.java"),
            "package com.example.auth;\npublic class UnnamedVar { void f() { int _ = 1; } }\n");
        assertFalse(LocalCodeChecker.checkJavaSyntax(java22SyntaxIn17, "UnnamedVar.java").isEmpty(),
            "Java 17 项目启用 --release 17 后应拒绝 Java 22+ 未命名变量语法");

        // 2. Maven <maven.compiler.source>1.8</maven.compiler.source> 应归一化为 8
        Path java8Dir = Files.createDirectories(workspace.resolve("legacy-maven/src/main/java/com/legacy"));
        Files.writeString(workspace.resolve("legacy-maven/pom.xml"),
            "<project><properties><maven.compiler.source>1.8</maven.compiler.source></properties></project>");
        Path legacyFile = Files.writeString(java8Dir.resolve("Legacy.java"), "package com.legacy;\nclass Legacy {}\n");
        assertEquals(8, LocalCodeChecker.detectProjectJavaRelease(legacyFile));

        // 3. Gradle Kotlin DSL / Groovy DSL 支持 JavaLanguageVersion.of / jvmToolchain / sourceCompatibility
        Path gradleKts = Files.createDirectories(workspace.resolve("gradle-kts/src/main/java/com/g"));
        Files.writeString(workspace.resolve("gradle-kts/build.gradle.kts"), """
            // sourceCompatibility = JavaVersion.VERSION_11
            java {
                toolchain {
                    languageVersion.set(JavaLanguageVersion.of(17))
                }
            }
            """);
        Path ktsJava = Files.writeString(gradleKts.resolve("App.java"), "package com.g;\nclass App {}\n");
        assertEquals(17, LocalCodeChecker.detectProjectJavaRelease(ktsJava));

        Path gradleGroovy = Files.createDirectories(workspace.resolve("gradle-groovy/src/main/java/com/g"));
        Files.writeString(workspace.resolve("gradle-groovy/build.gradle"),
            "sourceCompatibility = JavaVersion.VERSION_11\n");
        Path groovyJava = Files.writeString(gradleGroovy.resolve("App.java"), "package com.g;\nclass App {}\n");
        assertEquals(11, LocalCodeChecker.detectProjectJavaRelease(groovyJava));
    }

    @Test
    void testTargetReportsMainCompileAbortInsteadOfCleanAndMavenLombokAppendsProcFull() throws Exception {
        Path project = Files.createDirectories(workspace.resolve("lombok-app"));
        Files.writeString(project.resolve("pom.xml"), """
            <project>
              <properties><java.version>25</java.version></properties>
              <dependencies>
                <dependency><groupId>org.projectlombok</groupId><artifactId>lombok</artifactId></dependency>
              </dependencies>
            </project>
            """);
        Path mainFile = Files.createDirectories(project.resolve("src/main/java/com/demo")).resolve("User.java");
        Path testFile = Files.createDirectories(project.resolve("src/test/java/com/demo")).resolve("UserTest.java");
        Files.writeString(mainFile, "class User {}\n");
        Files.writeString(testFile, "class UserTest {}\n");

        // 1. JDK 23+ 且含 Lombok 未显式配 annotationProcessorPaths 时自动附加 -Dmaven.compiler.proc=full
        Map<String, String> env = new LinkedHashMap<>();
        List<String> augmented =
            LocalCodeChecker.prepareProcessEnvironmentAndCommand(project, List.of("mvn", "test-compile", "-B"), env);
        assertTrue(augmented.contains("-Dmaven.compiler.proc=full"), augmented.toString());

        // 2. 主源码编译中止时，查 src/test 目标严禁报“当前文件无诊断错误”
        String mavenMainAbort = "[INFO] --- compiler:3.11.0:compile (default-compile) ---\n" + "[ERROR] "
            + mainFile.toAbsolutePath() + ":[5,12] cannot find symbol\n  symbol:   method getName()\n"
            + "  location: class com.demo.User\n[ERROR] BUILD FAILURE\n";
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> mavenMainAbort);
        LocalCodeChecker.StructuredResult testRes =
            checker.diagnoseStructured("lombok-app/src/test/java/com/demo/UserTest.java");
        assertFalse(testRes.rawSummary().contains("当前文件无诊断错误"), testRes.rawSummary());
        assertTrue(testRes.rawSummary().contains("主源码编译失败，目标测试文件尚未编译校验"), testRes.rawSummary());
        assertFalse(testRes.entries().isEmpty(), "主编译失败阻塞测试编译时应保留诊断条目");
        assertTrue(testRes.entries().getFirst().message().contains("location: class com.demo.User"),
            testRes.entries().toString());
    }

    @Test
    void fixesRustWorkspacePathsNestedGradleTsRefsGoDirsMavenNonAggregatorAndPythonToolchain() throws Exception {
        // 1. Rust workspace member crate 输出相对 workspace 根路径时正确映射，不双重拼接
        Path rustWs = Files.createDirectories(workspace.resolve("pilot-native"));
        Files.writeString(rustWs.resolve("Cargo.toml"), "[workspace]\nmembers = [\"crates/ast\"]\n");
        Path crateSrc = Files.createDirectories(rustWs.resolve("crates/ast/src"));
        Files.writeString(rustWs.resolve("crates/ast/Cargo.toml"), "[package]\nname = \"ast\"\n");
        Files.writeString(crateSrc.resolve("lib.rs"), "pub fn ok() {}\n");
        LocalCodeChecker rustChecker = new LocalCodeChecker(workspace, "cargo"::equals,
            (dir, cmd) -> "crates/ast/src/lib.rs:1:10: error[E0308]: mismatched types\n");
        LocalCodeChecker.StructuredResult rustRes =
            rustChecker.diagnoseStructured("pilot-native/crates/ast/src/lib.rs");
        assertEquals(1, rustRes.entries().size(), rustRes.rawSummary());
        assertEquals("pilot-native/crates/ast/src/lib.rs", rustRes.entries().getFirst().path());

        // 2. 嵌套 Gradle 工程（如 pilot-mobile/app）向上找 settings.gradle.kts 与 .kt 任务
        Path mobile = Files.createDirectories(workspace.resolve("pilot-mobile"));
        Files.writeString(mobile.resolve("settings.gradle.kts"), "include(\":app\")\n");
        Path appKt = Files.createDirectories(mobile.resolve("app/src/main/kotlin")).resolve("Main.kt");
        Files.writeString(mobile.resolve("app/build.gradle.kts"), "");
        Files.writeString(appKt, "fun main() {}\n");
        LocalCodeChecker gradleChecker = new LocalCodeChecker(workspace, "gradle"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan ktPlan =
            gradleChecker.resolvePlanForTest("pilot-mobile/app/src/main/kotlin/Main.kt");
        assertNotNull(ktPlan);
        assertEquals(mobile.toAbsolutePath().normalize(), ktPlan.getWorkingDir());
        assertEquals(List.of("gradle", ":app:compileTestKotlin", "--console=plain"), ktPlan.getCommand());

        // 3. TS solution tsconfig 引用具体子配置时走 -p <ref> --noEmit
        Path tsProj = Files.createDirectories(workspace.resolve("web-ref"));
        Files.createDirectories(tsProj.resolve("src"));
        Files.writeString(tsProj.resolve("tsconfig.json"),
            "{\"files\":[],\"references\":[{\"path\":\"./tsconfig.app.json\"},{\"path\":\"./tsconfig.node.json\"}]}");
        Files.writeString(tsProj.resolve("tsconfig.app.json"), "{\"include\":[\"src\"]}");
        Files.writeString(tsProj.resolve("tsconfig.node.json"), "{\"include\":[\"vite.config.ts\"]}");
        Files.writeString(tsProj.resolve("src/App.jsx"), "export const App = () => null;\n");
        LocalCodeChecker tsChecker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan jsxPlan = tsChecker.resolvePlanForTest("web-ref/src/App.jsx");
        assertNotNull(jsxPlan);
        assertEquals(List.of("tsc", "-p", "tsconfig.app.json", "--noEmit", "--pretty", "false"), jsxPlan.getCommand());

        // 4. Go 目录参数自动补 /...
        Path goProj = Files.createDirectories(workspace.resolve("go-app"));
        Files.writeString(goProj.resolve("go.mod"), "module example.com/app\n");
        Files.createDirectories(goProj.resolve("internal/auth"));
        LocalCodeChecker goChecker = new LocalCodeChecker(workspace, "go"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan goDirPlan = goChecker.resolvePlanForTest("go-app/internal");
        assertNotNull(goDirPlan);
        assertEquals(List.of("go", "vet", "./internal/..."), goDirPlan.getCommand());

        // 5. Maven 祖先 pom.xml 不含 <modules> 时不误判为聚合根
        Path nonAggRoot = Files.createDirectories(workspace.resolve("non-agg"));
        Files.writeString(nonAggRoot.resolve("pom.xml"), "<project><artifactId>unrelated</artifactId></project>");
        Path childMod = Files.createDirectories(nonAggRoot.resolve("standalone/src/main/java"));
        Files.writeString(nonAggRoot.resolve("standalone/pom.xml"),
            "<project><artifactId>child</artifactId></project>");
        Files.writeString(childMod.resolve("A.java"), "class A {}\n");
        LocalCodeChecker mvnChecker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> "");
        LocalCodeChecker.CheckPlan standalonePlan =
            mvnChecker.resolvePlanForTest("non-agg/standalone/src/main/java/A.java");
        assertNotNull(standalonePlan);
        assertEquals(nonAggRoot.resolve("standalone").toAbsolutePath().normalize(), standalonePlan.getWorkingDir());
        assertEquals(List.of("mvn", "test-compile", "-B"), standalonePlan.getCommand());

        // 6. Python 支持 basedpyright、mypy 与 python -m py_compile 兜底
        Path pyProj = Files.createDirectories(workspace.resolve("py-chain"));
        Files.writeString(pyProj.resolve("pyproject.toml"), "[project]\nname='p'\n");
        Files.writeString(pyProj.resolve("mod.py"), "def f(:\n");
        LocalCodeChecker based = new LocalCodeChecker(workspace, "basedpyright"::equals, (dir, cmd) -> "");
        assertEquals("basedpyright", based.resolvePlanForTest("py-chain/mod.py").getLabel());
        LocalCodeChecker mypy = new LocalCodeChecker(workspace, "mypy"::equals, (dir, cmd) -> "");
        assertEquals("mypy", mypy.resolvePlanForTest("py-chain/mod.py").getLabel());
        LocalCodeChecker pyCompile =
            new LocalCodeChecker(workspace, name -> "python3".equals(name) || "python".equals(name),
                (dir, cmd) -> "Sorry: IndentationError: unexpected indent (mod.py, line 1)\n");
        LocalCodeChecker.CheckPlan compilePlan = pyCompile.resolvePlanForTest("py-chain/mod.py");
        assertEquals("py_compile", compilePlan.getLabel());
        assertEquals("py-chain/mod.py:1: IndentationError: unexpected indent", pyCompile.diagnose("py-chain/mod.py"));
    }

    /** npm 在 Windows 上装的是 {@code tsc.cmd}；只写无后缀 sh 脚本时调度器认不到。 */
    private static String tscShim() {
        return HostOs.isWindows() ? "tsc.cmd" : "tsc";
    }
}
