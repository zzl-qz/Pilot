package com.pilot.core.tool.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ApplyPatchTool;
import com.pilot.core.tool.file.CreateFileTool;
import com.pilot.core.tool.file.EditFileTool;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** 验证写盘后内联增量诊断：增量对比、暖 LSP 刷新、多文件去重、重构建跳过、超时冷却与权限隔离。 */
class InlineCodeDiagnosticsTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    Path workspace;

    @Test
    void editFileCoReturnsOnlyNewErrorsEvenWhenPreExistingErrorLineShifts() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        Path file = workspace.resolve("app.ts");
        Files.writeString(file, "const a: number = 'old';\nconst ok = 1;\n");

        AtomicInteger step = new AtomicInteger();
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> {
            int call = step.incrementAndGet();
            if (call == 1) {
                return "app.ts(1,7): error TS2322: Type 'string' is not assignable to type 'number'.\n";
            }
            if (call == 2) {
                // 上方插行后旧错误从第 1 行平移到第 3 行，同时第 4 行新引入 TS2304
                return "app.ts(3,7): error TS2322: Type 'string' is not assignable to type 'number'.\n"
                    + "app.ts(4,12): error TS2304: Cannot find name 'brokenVar'.\n";
            }
            // 第 3 次编辑修复了新错误，仅剩存量错误
            return "app.ts(3,7): error TS2322: Type 'string' is not assignable to type 'number'.\n";
        });

        PathValidator paths = new PathValidator(workspace);
        InlineCodeDiagnostics.SharedState state = new InlineCodeDiagnostics.SharedState();
        InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, checker, null, state);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), inline);

        // 第 1 次编辑（尚无基线）：诚实报告当前文件存在错误并建立基线
        String first =
            editor.execute(Map.of("path", "app.ts", "old_string", "const ok = 1;", "new_string", "const ok = 2;"));
        assertTrue(first.contains("[内联诊断] 本文件存在 1 处错误："), first);
        assertTrue(first.contains("app.ts:1:7: error TS2322"), first);

        // 第 2 次编辑：插入两行导致存量错误下移至第 3 行，同时引入第 4 行新错 -> 只报净新增的第 4 行
        String second = editor.execute(Map.of("path", "app.ts", "old_string", "const a: number = 'old';\nconst ok = 2;",
            "new_string", "// pad1\n// pad2\nconst a: number = 'old';\nconst x = brokenVar;"));
        assertTrue(second.contains("[内联诊断] 本次新增 1 处错误："), second);
        assertTrue(second.contains("app.ts:4:12: error TS2304: Cannot find name 'brokenVar'."), second);
        assertFalse(second.contains("TS2322"), "行号平移的存量错误不应被误报为新增：" + second);

        // 第 3 次编辑：修复新错，仅剩存量错误 -> 零噪音静默返回
        String third = editor
            .execute(Map.of("path", "app.ts", "old_string", "const x = brokenVar;", "new_string", "const x = 1;"));
        assertTrue(third.startsWith("已修改 "), third);
        assertFalse(third.contains("[内联诊断]"), "无新增错误时不应刷冗余噪音：" + third);
    }

    @Test
    void createFileCapsTopFiveErrorsAndSurvivesDiagnosticsFailure() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        StringBuilder manyErrors = new StringBuilder();
        for (int i = 1; i <= 7; i++) {
            manyErrors.append("fresh.ts(").append(i).append(",1): error TS2304: Cannot find name 'v").append(i)
                .append("'.\n");
        }
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> manyErrors.toString());
        PathValidator paths = new PathValidator(workspace);
        CreateFileTool creator = new CreateFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, checker, null));

        String created = creator.execute(Map.of("path", "fresh.ts", "content", "const a = v1;\n"));
        assertTrue(created.startsWith("已创建 fresh.ts"), created);
        assertTrue(created.contains("[内联诊断] 本次新增 7 处错误（显示前 5 条）："), created);
        assertTrue(created.contains("fresh.ts:1:1: error TS2304"), created);
        assertTrue(created.contains("fresh.ts:5:1: error TS2304"), created);
        assertFalse(created.contains("fresh.ts:6:1:"), "最多展示前 5 条阻塞错误：" + created);

        // 诊断钩子抛异常时，新创建文件不得被误删且工具返回成功
        PostEditDiagnostics exploding = files -> {
            throw new IllegalStateException("diag boom");
        };
        CreateFileTool resilient = new CreateFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), exploding);
        String safe = resilient.execute(Map.of("path", "safe.ts", "content", "export const ok = 1;\n"));
        assertTrue(safe.startsWith("已创建 safe.ts"), safe);
        assertTrue(Files.exists(workspace.resolve("safe.ts")), "诊断异常绝不能删除已创建的文件");
    }

    @Test
    void applyPatchDeduplicatesCheckerRunsSkipsDeletesAndIgnoresRolledBackPatches() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        Files.writeString(workspace.resolve("a.ts"), "export const a = 1;\n");
        Files.writeString(workspace.resolve("b.ts"), "export const b = 1;\n");
        Files.writeString(workspace.resolve("dead.ts"), "export const d = 1;\n");

        AtomicInteger runs = new AtomicInteger();
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> {
            runs.incrementAndGet();
            return "b.ts(1,14): error TS2322: Type 'string' is not assignable to type 'number'.\n";
        });
        PathValidator paths = new PathValidator(workspace);
        ApplyPatchTool patch = new ApplyPatchTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, checker, null));

        ToolResult applied = patch.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: a.ts
            -export const a = 1;
            +export const a = 2;
            *** Update File: b.ts
            -export const b = 1;
            +export const b: number = 'bad';
            *** Delete File: dead.ts
            *** End Patch
            """));
        assertTrue(applied.text().startsWith("已应用补丁（3 个文件）"), applied.text());
        assertEquals(1, runs.get(), "同项目多文件 patch 应合并去重只调用 1 次 tsc");
        assertTrue(applied.text().contains("[内联诊断]"), applied.text());
        assertTrue(applied.text().contains("b.ts:1:14: error TS2322"), applied.text());

        // 失败补丁绝不触发内联诊断
        int beforeFail = runs.get();
        ToolResult failed = patch.executeResult(Map.of("patch", """
            *** Begin Patch
            *** Update File: a.ts
            -nonexistent
            +x
            *** End Patch
            """));
        assertTrue(failed.text().startsWith("ERROR:"), failed.text());
        assertEquals(beforeFail, runs.get(), "校验失败的补丁不得触发内联诊断");
    }

    @Test
    void skipsHeavyBuildToolsNonCodeFilesAndFiltersRuffWarnings() throws Exception {
        // Maven 重构建在无热 LSP 时 0ms 跳过，不强杀 mvn 进程
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("App.java"), "class App {}\n");
        AtomicInteger mvnCalls = new AtomicInteger();
        LocalCodeChecker mvnChecker = new LocalCodeChecker(workspace, "mvn"::equals, (dir, cmd) -> {
            mvnCalls.incrementAndGet();
            return "[ERROR] App.java:[1,1] should not run inline\n";
        });
        PathValidator paths = new PathValidator(workspace);
        EditFileTool javaEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, mvnChecker, null));
        String javaOut =
            javaEditor.execute(Map.of("path", "App.java", "old_string", "class App {}", "new_string", "class App { }"));
        assertEquals(0, mvnCalls.get(), "Maven 重构建不得在内联短预算中启动");
        assertFalse(javaOut.contains("[内联诊断]"), javaOut);

        // 非代码文件跳过
        Files.writeString(workspace.resolve("notes.md"), "# Hi\n");
        String mdOut = javaEditor.execute(Map.of("path", "notes.md", "old_string", "# Hi", "new_string", "# Hello"));
        assertEquals(0, mvnCalls.get());
        assertFalse(mdOut.contains("[内联诊断]"), mdOut);

        // Ruff：过滤风格告警 F401/E501，仅上报阻塞级 E999/F821
        Files.writeString(workspace.resolve("pyproject.toml"), "[project]\nname='demo'\n");
        Files.writeString(workspace.resolve("worker.py"), "x = 1\n");
        AtomicInteger pyStep = new AtomicInteger();
        LocalCodeChecker pyChecker = new LocalCodeChecker(workspace, "ruff"::equals, (dir, cmd) -> {
            if (pyStep.incrementAndGet() == 1) {
                return "worker.py:1:1: F401 `os` imported but unused\nworker.py:2:89: E501 Line too long\n";
            }
            return "worker.py:1:1: F401 `os` imported but unused\nworker.py:2:5: F821 Undefined name `ghost`\n";
        });
        EditFileTool pyEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, pyChecker, null));

        String warningsOnly =
            pyEditor.execute(Map.of("path", "worker.py", "old_string", "x = 1", "new_string", "import os\nx = 2"));
        assertFalse(warningsOnly.contains("[内联诊断]"), "非阻塞 ruff 风格告警应静默过滤：" + warningsOnly);

        String blocking =
            pyEditor.execute(Map.of("path", "worker.py", "old_string", "x = 2", "new_string", "x = ghost"));
        assertTrue(blocking.contains("[内联诊断] 本次新增 1 处错误："), blocking);
        assertTrue(blocking.contains("worker.py:2:5: F821 Undefined name `ghost`"), blocking);
        assertFalse(blocking.contains("F401"), blocking);
    }

    @Test
    void timeoutEntersCooldownCircuitBreakerAndRecoversAfterWindow() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        Files.writeString(workspace.resolve("slow.ts"), "export const v = 1;\n");

        AtomicInteger calls = new AtomicInteger();
        AtomicLong now = new AtomicLong(10_000L);
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> {
            int c = calls.incrementAndGet();
            if (c == 1) {
                return "__PILOT_CHECKER_TIMEOUT__";
            }
            return "slow.ts(1,14): error TS2304: Cannot find name 'oops'.\n";
        });
        PathValidator paths = new PathValidator(workspace);
        InlineCodeDiagnostics.SharedState state = new InlineCodeDiagnostics.SharedState(now::get);
        InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, checker, null, state, 500L, 60_000L);
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), inline);

        // 第 1 次超时 -> 静默返回并进入 60s 冷却
        String first = editor.execute(Map.of("path", "slow.ts", "old_string", "v = 1", "new_string", "v = 2"));
        assertTrue(first.startsWith("已修改 "), first);
        assertFalse(first.contains("[内联诊断]"), first);
        assertEquals(1, calls.get());

        // 冷却期内第 2 次编辑 -> 0ms 跳过，不调用检查器
        now.addAndGet(30_000L);
        String second = editor.execute(Map.of("path", "slow.ts", "old_string", "v = 2", "new_string", "v = 3"));
        assertTrue(second.startsWith("已修改 "), second);
        assertEquals(1, calls.get(), "冷却期内不得再次触发超时检查器");

        // 超过冷却期 -> 恢复检查
        now.addAndGet(35_000L);
        String third = editor.execute(Map.of("path", "slow.ts", "old_string", "v = 3", "new_string", "v = oops"));
        assertEquals(2, calls.get());
        assertTrue(third.contains("slow.ts:1:14: error TS2304"), third);
    }

    @Test
    void projectLevelBackoffCoolsDownSameProjectWithoutBlindingOtherProjectsAndChecksJsonAndJs() throws Exception {
        // 1. 项目级 (kind, workingDir) 超时冷却：同项目 slow.ts 超时后冷却 fast.ts，但不影响其他子项目 other/other.ts
        Files.writeString(workspace.resolve("tsconfig.json"), "{ /* comment allowed */ \"strict\": true, }");
        Files.writeString(workspace.resolve("slow.ts"), "export const a = 1;\n");
        Files.writeString(workspace.resolve("fast.ts"), "export const b = 1;\n");
        Path otherPkg = Files.createDirectories(workspace.resolve("other-pkg"));
        Files.writeString(otherPkg.resolve("tsconfig.json"), "{}");
        Files.writeString(otherPkg.resolve("other.ts"), "export const c = 1;\n");
        AtomicLong now = new AtomicLong(1_000L);
        AtomicInteger tscCalls = new AtomicInteger();
        LocalCodeChecker tsChecker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> {
            tscCalls.incrementAndGet();
            if (dir.equals(workspace.toAbsolutePath().normalize())) {
                return "__PILOT_CHECKER_TIMEOUT__";
            }
            return "other.ts(1,14): error TS2304: Cannot find name 'badOther'.\n";
        });
        PathValidator paths = new PathValidator(workspace);
        InlineCodeDiagnostics.SharedState state = new InlineCodeDiagnostics.SharedState(now::get);
        EditFileTool tsEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, tsChecker, null, state, 500L, 15_000L));
        tsEditor.execute(Map.of("path", "slow.ts", "old_string", "a = 1", "new_string", "a = 2"));
        assertEquals(1, tscCalls.get());
        tsEditor.execute(Map.of("path", "fast.ts", "old_string", "b = 1", "new_string", "b = 2"));
        assertEquals(1, tscCalls.get(), "同项目超时冷却期内不应重复触发 tsc");
        String otherProjectOut =
            tsEditor.execute(Map.of("path", "other-pkg/other.ts", "old_string", "c = 1", "new_string", "c = badOther"));
        assertTrue(otherProjectOut.contains("other-pkg/other.ts:1:14: error TS2304"),
            "项目级冷却不应盲掉其他子项目：" + otherProjectOut);

        // 2. 进程内 JSON 语法检查 + 写前/写后增量（含 JSONC 放行 tsconfig.json）
        Files.writeString(workspace.resolve("config.json"), "{\"port\": 3000}\n");
        String badJson = tsEditor.execute(Map.of("path", "config.json", "old_string", "3000", "new_string", "3000,"));
        assertTrue(badJson.contains("[内联诊断] 本次新增 1 处错误：") && badJson.contains("JSON syntax error"), badJson);
        String fixedJson = tsEditor.execute(Map.of("path", "config.json", "old_string", "3000,", "new_string", "3456"));
        assertFalse(fixedJson.contains("[内联诊断]"), fixedJson);
        String tsconfigEdit =
            tsEditor.execute(Map.of("path", "tsconfig.json", "old_string", "true,", "new_string", "false,"));
        assertFalse(tsconfigEdit.contains("[内联诊断]"), "tsconfig.json 允许注释与尾逗号：" + tsconfigEdit);

        // 3. JavaScript node --check 写前/写后增量（首次编辑已有语法错文件改其他行不误报，新引入语法错立即报告）
        Files.writeString(workspace.resolve("app.mjs"), "const ok = 1;\nexport default ok;\n");
        AtomicInteger nodeStep = new AtomicInteger();
        LocalCodeChecker jsChecker = new LocalCodeChecker(workspace, "node"::equals, (dir, cmd) -> {
            assertEquals("node", cmd.get(0));
            assertEquals("--check", cmd.get(1));
            if (nodeStep.incrementAndGet() == 1) {
                return "";
            }
            return workspace.resolve("app.mjs")
                + ":1\nconst ok = {;\n            ^\n\nSyntaxError: Unexpected token ';'\n";
        });
        EditFileTool jsEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, jsChecker, null));
        String brokenJs =
            jsEditor.execute(Map.of("path", "app.mjs", "old_string", "const ok = 1;", "new_string", "const ok = {;"));
        assertTrue(brokenJs.contains("[内联诊断] 本次新增 1 处错误："), brokenJs);
        assertTrue(brokenJs.contains("app.mjs:1:13: SyntaxError: Unexpected token ';'"), brokenJs);
    }

    @Test
    void warmLspProvidesFreshDeltaAfterDidChangeWithoutStaleSnapshotAndRespectsScope() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("src"));
        Path file = src.resolve("live.ts");
        Files.writeString(file, "export const v = 1;\n");
        String fileUri = file.toRealPath().toUri().toString();

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 65536);

        Thread server = Thread.ofVirtual().name("mock-inline-lsp")
            .start(() -> runDynamicDiagnosticServer(serverIn, serverToClient, fileUri));
        try (LspClient client = LspClient.connectStreams(workspace, clientIn, clientToServer, Duration.ofSeconds(5));
            LspManager manager = new LspManager(workspace, lang -> List.of("mock-ts"), Duration.ofSeconds(5))) {
            manager.registerClientForTest("typescript", client);
            // 预热打开，收到 v1 存量错误 + 1 条 warning
            List<JsonNode> initial = client.diagnostics(file, "typescript");
            assertEquals(2, initial.size());

            PathValidator paths = new PathValidator(workspace);
            InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, null, manager);
            EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), inline);

            // 编辑后服务器响应 didChange(v2)：保留旧错误，新增第 2 行错误 + warning
            String edited = editor.execute(Map.of("path", "src/live.ts", "old_string", "export const v = 1;",
                "new_string", "export const v = 1;\nexport const bad: number = 'x';"));
            assertTrue(edited.contains("[内联诊断] 本次新增 1 处错误："), edited);
            assertTrue(edited.contains("src/live.ts:2:14: Type 'string' is not assignable"), edited);
            assertFalse(edited.contains("pre-existing error"), "存量 LSP 错误应被增量抵消：" + edited);
            assertFalse(edited.contains("unused warning"), "severity=2 警告不应出现在内联阻塞诊断中：" + edited);

            // AgentScope 拒绝该路径时，内联诊断严格不输出任何信息
            AgentScope deniedScope = AgentScope.readOnly(List.of("other/**"), List.of());
            InlineCodeDiagnostics scopedInline =
                new InlineCodeDiagnostics(new PathValidator(workspace, deniedScope), null, manager);
            assertEquals("", scopedInline.diagnoseAfterWrite(List.of(file)));
        } finally {
            server.interrupt();
        }
    }

    @Test
    void failedOrInterruptedCheckerPreservesExistingBaselineAndTruncatedHeaderMatchesActualLines() throws Exception {
        Files.writeString(workspace.resolve("tsconfig.json"), "{}");
        Files.writeString(workspace.resolve("keep.ts"), "const a: number = 'old';\nconst x = 1;\n");

        AtomicInteger call = new AtomicInteger();
        LocalCodeChecker checker = new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> {
            int n = call.incrementAndGet();
            if (n == 1) {
                return "keep.ts(1,7): error TS2322: Type 'string' is not assignable to type 'number'.\n";
            }
            if (n == 2) {
                // 模拟检查器启动失败或崩溃（非零退出且无结构化错误）
                return "ERROR: 无法启动检查器进程: synthetic crash";
            }
            // 第 3 次正常返回同一个存量错误 -> 仍应与第 1 次建立的基线抵消，绝不误报为“本次新增”
            return "keep.ts(1,7): error TS2322: Type 'string' is not assignable to type 'number'.\n";
        });
        PathValidator paths = new PathValidator(workspace);
        InlineCodeDiagnostics.SharedState state = new InlineCodeDiagnostics.SharedState();
        EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, checker, null, state));

        assertTrue(
            editor.execute(Map.of("path", "keep.ts", "old_string", "x = 1", "new_string", "x = 2")).contains("TS2322"));
        assertFalse(
            editor.execute(Map.of("path", "keep.ts", "old_string", "x = 2", "new_string", "x = 3")).contains("[内联诊断]"));
        String afterRecovery = editor.execute(Map.of("path", "keep.ts", "old_string", "x = 3", "new_string", "x = 4"));
        assertFalse(afterRecovery.contains("[内联诊断]"), "检查器异常失败绝不能清空已建立基线：" + afterRecovery);

        // 长错误信息触发 900 字符截断时，标题“显示前 N 条”必须与实际输出行数严格一致
        String longMsg = "error TS2322: " + "veryLongTypeSignatureSegment".repeat(8);
        StringBuilder fiveLong = new StringBuilder();
        for (int i = 1; i <= 5; i++) {
            fiveLong.append("long.ts(").append(i).append(",1): ").append(longMsg).append(" #").append(i).append("\n");
        }
        Files.writeString(workspace.resolve("long.ts"), "export const v = 1;\n");
        LocalCodeChecker longChecker =
            new LocalCodeChecker(workspace, "tsc"::equals, (dir, cmd) -> fiveLong.toString());
        EditFileTool longEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(),
            new InlineCodeDiagnostics(paths, longChecker, null));
        String truncated = longEditor.execute(Map.of("path", "long.ts", "old_string", "v = 1", "new_string", "v = 2"));
        long printedDiagLines = truncated.lines().filter(l -> l.startsWith("long.ts:")).count();
        assertTrue(printedDiagLines >= 1 && printedDiagLines < 5, truncated);
        assertTrue(truncated.contains("显示前 " + printedDiagLines + " 条"),
            "标题条数必须与实际截断后输出行数一致（实际 " + printedDiagLines + " 行）：\n" + truncated);
    }

    @Test
    void lspClientDoesNotReturnStaleVersionOneDiagnosticsAfterSyncingVersionTwo() throws Exception {
        Path src = Files.createDirectories(workspace.resolve("src"));
        Path file = src.resolve("stale.ts");
        Files.writeString(file, "export const v = 1;\n");
        String fileUri = file.toRealPath().toUri().toString();

        PipedOutputStream clientToServer = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientToServer, 65536);
        PipedOutputStream serverToClient = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverToClient, 65536);

        // 模拟服务器仅对 didOpen(v1) 推送诊断，而对 didChange(v2) 暂不回推
        Thread server = Thread.ofVirtual().name("mock-stale-lsp").start(() -> {
            BufferedInputStream bin = new BufferedInputStream(serverIn);
            try {
                while (true) {
                    JsonNode req = readFrame(bin);
                    if (req == null) {
                        break;
                    }
                    String method = req.path("method").asText("");
                    int id = req.path("id").asInt(-1);
                    if ("initialize".equals(method)) {
                        writeFrame(serverToClient,
                            Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
                    } else if ("textDocument/didOpen".equals(method)) {
                        writeFrame(serverToClient,
                            Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                                Map.of("uri", fileUri, "version", 1, "diagnostics",
                                    List.of(diag(1, 0, 0, "stale v1 error")))));
                    } else if ("exit".equals(method)) {
                        break;
                    }
                }
            } catch (IOException ignored) {
                // 测试结束关闭管道
            }
        });
        try (LspClient client = LspClient.connectStreams(workspace, clientIn, clientToServer, Duration.ofSeconds(5))) {
            assertEquals(1, client.diagnostics(file, "typescript").size());
            // 改写磁盘并先经 syncDocument 同步到 v2，但服务器未推 v2 诊断
            Files.writeString(file, "export const v = 2;\n");
            client.syncDocument(file, "typescript");
            // 再查 diagnostics（此时内容未再变更）：必须返回 Optional.empty()，绝不能冒充返回陈旧 v1 诊断
            assertTrue(client.diagnostics(file, "typescript", Duration.ofMillis(80)).isEmpty(),
                "v2 尚未收到新诊断推送时，绝不能返回 v1 陈旧快照");
        } finally {
            server.interrupt();
        }
    }

    private static void runDynamicDiagnosticServer(InputStream in, OutputStream out, String fileUri) {
        BufferedInputStream bin = new BufferedInputStream(in);
        try {
            while (true) {
                JsonNode req = readFrame(bin);
                if (req == null) {
                    break;
                }
                String method = req.path("method").asText("");
                int id = req.path("id").asInt(-1);
                if ("initialize".equals(method)) {
                    writeFrame(out, Map.of("jsonrpc", "2.0", "id", id, "result", Map.of("capabilities", Map.of())));
                } else if ("textDocument/didOpen".equals(method)) {
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                            Map.of("uri", fileUri, "version", 1, "diagnostics",
                                List.of(diag(1, 0, 0, "pre-existing error"), diag(2, 0, 5, "unused warning")))));
                } else if ("textDocument/didChange".equals(method)) {
                    int version = req.path("params").path("textDocument").path("version").asInt(2);
                    writeFrame(out,
                        Map.of("jsonrpc", "2.0", "method", "textDocument/publishDiagnostics", "params",
                            Map.of("uri", fileUri, "version", version, "diagnostics",
                                List.of(diag(1, 0, 0, "pre-existing error"),
                                    diag(1, 1, 13, "Type 'string' is not assignable"),
                                    diag(2, 1, 0, "unused warning")))));
                } else if ("exit".equals(method)) {
                    break;
                }
            }
        } catch (IOException ignored) {
            // 测试结束关闭管道
        }
    }

    private static Map<String, Object> diag(int severity, int line, int character, String message) {
        return Map.of("severity", severity, "message", message, "range", Map.of("start",
            Map.of("line", line, "character", character), "end", Map.of("line", line, "character", character + 4)));
    }

    private static JsonNode readFrame(BufferedInputStream in) throws IOException {
        int length = -1;
        while (true) {
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') {
                    break;
                }
                if (b != '\r') {
                    lineBuf.write(b);
                }
            }
            if (b == -1 && lineBuf.size() == 0) {
                return null;
            }
            String line = lineBuf.toString(StandardCharsets.US_ASCII);
            if (line.isEmpty()) {
                if (length >= 0) {
                    break;
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && "content-length".equals(line.substring(0, colon).strip().toLowerCase(Locale.ROOT))) {
                length = Integer.parseInt(line.substring(colon + 1).strip());
            }
        }
        byte[] body = in.readNBytes(length);
        return body.length < length ? null : MAPPER.readTree(body);
    }

    @Test
    void reportsCodeGraphSemanticImpactDeltaOnSignatureChangeAndSkipsNoNoiseOrZeroBudget() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src/main/java/demo"));
        Path testDir = Files.createDirectories(workspace.resolve("src/test/java/demo"));
        Path service = srcDir.resolve("PriceService.java");
        Path caller = srcDir.resolve("OrderController.java");
        Path serviceTest = testDir.resolve("PriceServiceTest.java");

        Files.writeString(service, """
            package demo;
            public class PriceService {
                public int computeTotal(int qty) {
                    return qty * 10;
                }
            }
            """);
        Files.writeString(caller, """
            package demo;
            public class OrderController {
                int run(PriceService svc) {
                    return svc.computeTotal(2);
                }
            }
            """);
        Files.writeString(serviceTest, """
            package demo;
            class PriceServiceTest {
                void checksTotal() {
                    new PriceService().computeTotal(3);
                }
            }
            """);

        try (CodeIndex index = new CodeIndex(workspace)) {
            index.refreshWorkspace();
            PathValidator paths = new PathValidator(workspace);
            InlineCodeDiagnostics.SharedState state = new InlineCodeDiagnostics.SharedState();
            InlineCodeDiagnostics inline = new InlineCodeDiagnostics(paths, null, null, state, index);
            EditFileTool editor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), inline);

            // 1. 纯方法体修改（签名未变）：零语义影响噪音
            String bodyOnly = editor.execute(Map.of("path", "src/main/java/demo/PriceService.java", "old_string",
                "return qty * 10;", "new_string", "return qty * 20;"));
            assertFalse(bodyOnly.contains("[语义影响]"), "方法签名未变化时不应产生语义影响噪音：" + bodyOnly);

            // 2. 更改方法签名：应立即返回受影响调用方与关联测试 Delta（不超过 5 行）
            String sigChanged = editor.execute(Map.of("path", "src/main/java/demo/PriceService.java", "old_string",
                "public int computeTotal(int qty)", "new_string", "public int computeTotal(int qty, int discount)"));
            assertTrue(sigChanged.contains("[语义影响]"), sigChanged);
            assertTrue(sigChanged.contains("computeTotal"), sigChanged);
            assertTrue(sigChanged.contains("OrderController.java"), sigChanged);
            assertTrue(sigChanged.contains("PriceServiceTest.java"), sigChanged);

            // 3. 语义预算为 0ms 时优雅跳过，不报错不拖慢编辑
            InlineCodeDiagnostics zeroBudget = new InlineCodeDiagnostics(paths, null, null,
                new InlineCodeDiagnostics.SharedState(), index, new InlineCodeDiagnostics.Budgets(1_000L, 15_000L, 0L));
            EditFileTool fastEditor = new EditFileTool(paths, SnapshotSink.none(), ReadGuard.allowAll(), zeroBudget);
            String skipped = fastEditor.execute(Map.of("path", "src/main/java/demo/PriceService.java", "old_string",
                "public int computeTotal(int qty, int discount)", "new_string", "public int computeTotal(int qty)"));
            assertTrue(skipped.startsWith("已修改 "), skipped);
            assertFalse(skipped.contains("[语义影响]"), "超预算/0 预算时应优雅跳过语义影响：" + skipped);
        }
    }

    private static void writeFrame(OutputStream out, Object payload) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(payload);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        out.write(header);
        out.write(body);
        out.flush();
    }
}
