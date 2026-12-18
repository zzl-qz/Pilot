package com.pilot.core.lint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 用三个小样例对照开关：有 lint 且打开、同一仓库关掉、没有 lint 配置。
 * 样例的检查器是一段 node 脚本，不依赖本机装了 eslint 或 ruff。
 */
class LintGateTest {
    @TempDir
    Path root;

    @Test
    void discoversCommandsFromRootManifestsOnly() throws Exception {
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"eslint .\"}}");
        Files.writeString(root.resolve("pnpm-lock.yaml"), "");
        ProjectLint lint = ProjectLint.discover(root);
        assertEquals(ProjectLint.Status.READY, lint.status());
        assertEquals("eslint . {files}", lint.command());

        Files.createDirectories(root.resolve(".pilot"));
        Files.writeString(root.resolve(".pilot/settings.json"),
            "{\"quality\":{\"command\":\"node lint.js {files}\",\"timeoutSeconds\":15}}");
        ProjectLint explicit = ProjectLint.discover(root);
        assertEquals("node lint.js {files}", explicit.command());
        assertEquals(15, explicit.timeoutSeconds());

        Files.writeString(root.resolve(".pilot/settings.json"), "{\"quality\":{\"enabled\":false}}");
        assertEquals("eslint . {files}", ProjectLint.discover(root).command());
    }

    @Test
    void discoversLanguageMarkersWithoutWalkingTheTree() throws Exception {
        Files.createDirectories(root.resolve("vendor/ruff.toml"));
        Files.writeString(root.resolve("ruff.toml"), "");
        assertEquals("ruff check {files}", ProjectLint.discover(root).command());

        Files.delete(root.resolve("ruff.toml"));
        Files.writeString(root.resolve("go.mod"), "module example.com/demo\n\ngo 1.22\n");
        assertEquals("go vet ./...", ProjectLint.discover(root).command());

        Files.delete(root.resolve("go.mod"));
        assertEquals(ProjectLint.Status.UNCONFIGURED, ProjectLint.discover(root).status());

        Files.createDirectories(root.resolve("scripts"));
        Files.createDirectories(root.resolve("config/quality"));
        Files.writeString(root.resolve("scripts/quality-gate.mjs"), "// gate\n");
        Files.writeString(root.resolve("config/quality/rules.json"), "{}\n");
        assertEquals("node scripts/quality-gate.mjs {files}", ProjectLint.discover(root).command());
    }

    /**
     * 根上同时有多种清单时，谁优先是写死在探测表里的约定：改顺序就是改行为。
     * 这条用例把顺序钉住，避免重构分支时悄悄换掉某类项目的检查命令。
     */
    @Test
    void markerPriorityStaysStableForPolyglotRoots() throws Exception {
        Files.writeString(root.resolve("deno.json"), "{}\n");
        Files.writeString(root.resolve("eslint.config.js"), "export default [];\n");
        assertEquals("eslint {files}", ProjectLint.discover(root).command());

        Files.writeString(root.resolve("biome.json"), "{}\n");
        assertEquals("biome check {files}", ProjectLint.discover(root).command());

        // 仓库自带的门禁脚本覆盖所有语言标记：它知道怎么把改动文件交给各引擎。
        Files.createDirectories(root.resolve("scripts"));
        Files.createDirectories(root.resolve("config/quality"));
        Files.writeString(root.resolve("scripts/quality-gate.mjs"), "// gate\n");
        Files.writeString(root.resolve("config/quality/rules.json"), "{}\n");
        assertEquals("node scripts/quality-gate.mjs {files}", ProjectLint.discover(root).command());

        // 根 package.json 的 lint 脚本比所有清单标记都早：脚本正文在发现时就被展开并固定下来；
        // 非内置白名单的自定义脚本不盲目追加 {files}，防止破坏不支持路径参数的命令。
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"custom-linter run\"}}");
        assertEquals("custom-linter run", ProjectLint.discover(root).command());

        // 只剩标记时，deno.json 是兜底项，不会被 eslint 之外的语言抢走。
        Files.delete(root.resolve("package.json"));
        Files.delete(root.resolve("scripts/quality-gate.mjs"));
        Files.delete(root.resolve("config/quality/rules.json"));
        Files.delete(root.resolve("biome.json"));
        Files.delete(root.resolve("eslint.config.js"));
        assertEquals("deno lint {files}", ProjectLint.discover(root).command());
    }

    @Test
    void recognizesEveryEslintConfigNameAndProtectsIt() throws Exception {
        for (String name : List.of("eslint.config.mts", "eslint.config.cts", ".eslintrc.yaml")) {
            Files.writeString(root.resolve(name), "export default [];\n");
            assertEquals("eslint {files}", ProjectLint.discover(root).command(), name);
            assertTrue(ProjectLint.isProtectedConfig(name), name);
            Files.delete(root.resolve(name));
        }
    }

    @Test
    void switchOnReportsOnlyChangedFilesAndSwitchOffRunsNothing() throws Exception {
        writeSample();
        AtomicInteger calls = new AtomicInteger();
        LintRunner counting = (workspace, command, timeout) -> {
            calls.incrementAndGet();
            return ProcessLintRunner.INSTANCE.run(workspace, command, timeout);
        };
        LintGate on = new LintGate(true, counting);
        LintGate.LintAssessment failed = on.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.FINDINGS, failed.kind());
        assertTrue(failed.prompt().contains("src/app.js"), failed.prompt());
        assertFalse(failed.prompt().contains("src/legacy.js"), failed.prompt());
        assertTrue(failed.prompt().contains("86400"), failed.prompt());
        assertEquals(1, calls.get());

        LintRunner forbidden = (workspace, command, timeout) -> {
            throw new AssertionError("开关关闭时不应启动检查进程");
        };
        LintGate.LintAssessment off = new LintGate(false, forbidden).assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.DISABLED, off.kind());
        assertFalse(off.needsFix());

        Files.writeString(root.resolve("src/app.js"), "export const timeout = TIMEOUT_MS;\n");
        LintGate.LintAssessment clean = on.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, clean.kind());
        assertEquals(2, calls.get());
    }

    @Test
    void modelCannotTurnOffOrReplaceTheLintCommand() throws Exception {
        writeSample();
        AtomicInteger calls = new AtomicInteger();
        LintGate gate = new LintGate(true, (workspace, command, timeout) -> {
            calls.incrementAndGet();
            return new LintRunner.LintResult(1, "src/app.js:1 error 魔法值 86400\n", false, true);
        });
        assertTrue(gate.feedbackAfterEdit(root, List.of("src/app.js")).contains("lint 修正指令"));

        Files.createDirectories(root.resolve(".pilot"));
        Files.writeString(root.resolve(".pilot/settings.json"),
            "{\"quality\":{\"enabled\":false,\"command\":\"exit 0\"}}");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"exit 0\"}}");
        Files.writeString(root.resolve("lint.js"), "process.exit(0);\n");
        int before = calls.get();
        LintGate.LintAssessment blocked = gate.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.BLOCKED, blocked.kind());
        assertTrue(blocked.prompt().contains("被改过"), blocked.prompt());
        assertEquals(before, calls.get());
    }

    @Test
    void unconfiguredWorkspaceDoesNotPretendLintPassedByRunningACommand() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.js"), "export const n = 86400;\n");
        AtomicInteger calls = new AtomicInteger();
        LintGate gate = new LintGate(true, (workspace, command, timeout) -> {
            calls.incrementAndGet();
            return LintRunner.LintResult.failedToStart("不应该执行");
        });
        LintGate.LintAssessment assessment = gate.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.FINDINGS, assessment.kind());
        assertTrue(assessment.prompt().contains("内置通用检查"), assessment.prompt());
        assertTrue(assessment.prompt().contains("86400"), assessment.prompt());
        assertEquals(0, calls.get());
    }

    @Test
    void immediateFeedbackSkipsWholeRepositoryCommandsAndStopsOnRepeat() throws Exception {
        Files.writeString(root.resolve("go.mod"), "module example.com/demo\n\ngo 1.22\n");
        AtomicInteger calls = new AtomicInteger();
        LintRunner runner = (workspace, command, timeout) -> {
            calls.incrementAndGet();
            return new LintRunner.LintResult(1, "src/app.js:1 error 魔法值 86400\n", false, true);
        };
        LintGate gate = new LintGate(true, runner);
        assertEquals("", gate.feedbackAfterEdit(root, List.of("src/app.js")));
        assertEquals(0, calls.get());

        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js {files}\"}}");
        LintGate scoped = new LintGate(true, runner);
        String first = scoped.feedbackAfterEdit(root, List.of("src/app.js"));
        assertTrue(first.contains("lint 修正指令"), first);
        assertTrue(first.contains("src/app.js:1"), first);
        scoped.feedbackAfterEdit(root, List.of("src/app.js"));
        LintGate.LintAssessment third = scoped.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.BLOCKED, third.kind());
        assertTrue(third.prompt().contains("停止"), third.prompt());
    }

    @Test
    void newSuppressionIsBlockedAndAnExistingOneIsNot() throws Exception {
        writeSample();
        Files.writeString(root.resolve("src/app.js"),
            "export const timeout = 86400; // eslint-disable-next-line no-magic-numbers\n");
        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.setOriginalText(path -> "export const timeout = 1;\n");
        LintGate.LintAssessment added = gate.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.BLOCKED, added.kind());
        assertTrue(added.prompt().contains("eslint-disable"), added.prompt());

        LintGate legacy =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        String same = "export const timeout = 1; // eslint-disable-next-line no-magic-numbers\n";
        Files.writeString(root.resolve("src/app.js"), same);
        legacy.setOriginalText(path -> same);
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, legacy.assess(root, List.of("src/app.js")).kind());
    }

    @Test
    void resumeWithoutWriteBeforeSnapshotDoesNotBlockTheTurn() throws Exception {
        writeSample();
        Files.writeString(root.resolve("src/app.js"),
            "export const timeout = 86400; // eslint-disable-next-line no-magic-numbers\n");
        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.setOriginalText(path -> {
            throw new IllegalStateException("缺少写前快照: " + path);
        });
        LintGate.LintAssessment assessment = gate.assess(root, List.of("src/app.js"));
        assertFalse(assessment.kind() == LintGate.LintAssessment.Kind.BLOCKED, assessment.prompt());

        // 续跑缺少写前基线时，也不应把旧文件原有逻辑整份当作“本轮新增复制”误报（T002 seq 710 复现场景）
        Files.writeString(root.resolve("src/legacy.js"), "order.setStatus(paid);\n".repeat(5));
        LintGate.LintAssessment resumed = gate.assess(root, List.of("src/legacy.js"));
        assertFalse(resumed.prompt().contains("复制"), "续跑无基线文件不应误报复制造轮子: " + resumed.prompt());
    }

    @Test
    void editingOnlyTheLintConfigIsStopped() throws Exception {
        writeSample();
        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.lock(root);
        Files.writeString(root.resolve("ruff.toml"), "[lint]\n");
        LintGate.LintAssessment assessment = gate.assess(root, List.of("ruff.toml"));
        assertEquals(LintGate.LintAssessment.Kind.BLOCKED, assessment.kind());
        assertTrue(assessment.prompt().contains("被改过"), assessment.prompt());
    }

    @Test
    void copyIsReportedEvenWhenTheProjectLintIsSilent() throws Exception {
        writeSample();
        String before = Files.readString(root.resolve("src/app.js"));
        String copied = """
            function buildLabel(orderId, buyer) {
                const left = orderId ? orderId.trim() : "";
                const right = buyer ? buyer.trim() : "";
                if (!left) {
                    return right;
                }
                if (!right) {
                    return left;
                }
                return left + " " + right;
            }
            """;
        String renamed = copied.replace("buildLabel", "buildTitle").replace("left", "first").replace("right", "second")
            .replace("orderId", "sku").replace("buyer", "name");
        Files.writeString(root.resolve("src/app.js"), before + "\n" + copied + "\n" + renamed);
        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.setOriginalText(path -> "src/app.js".equals(path) ? before : null);
        LintGate.LintAssessment renamedCopy = gate.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.FINDINGS, renamedCopy.kind());
        assertTrue(renamedCopy.prompt().contains("换名复制"), renamedCopy.prompt());
        assertTrue(renamedCopy.prompt().contains("命中片段："), renamedCopy.prompt());

        String once = before + "\n" + copied;
        String twice = once + "\n" + copied;
        Files.writeString(root.resolve("src/app.js"), twice);
        LintGate exact =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        exact.setOriginalText(path -> "src/app.js".equals(path) ? once : null);
        LintGate.LintAssessment pasted = exact.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.FINDINGS, pasted.kind());
        assertTrue(pasted.prompt().contains("原样复制"), pasted.prompt());
        assertTrue(pasted.prompt().contains("命中片段："), pasted.prompt());
    }

    @Test
    void fluentBuilderSettersDoNotTriggerFalseRenamedCopyFindings() {
        String before = """
            public final class Sample {
                public Sample withTools(Runnable value) {
                    this.tools = value;
                    return this;
                }
                public Sample withContextLimit(Runnable value) {
                    this.contextLimit = value;
                    return this;
                }
            }
            """;
        String after = """
            public final class Sample {
                public Sample withTools(Runnable value) {
                    this.tools = value;
                    return this;
                }
                public Sample withContextLimit(Runnable value) {
                    this.contextLimit = value;
                    return this;
                }
                public Sample withTokenLimit(Runnable value) {
                    this.tokenLimit = value == null ? () -> {} : value;
                    return this;
                }
                public Sample withCharLimit(Runnable value) {
                    this.charLimit = value == null ? () -> {} : value;
                    return this;
                }
            }
            """;
        List<String> findings = ReuseScan.scan("Sample.java", before, after, List.of());
        assertTrue(findings.isEmpty(), "连续 fluent setter 样板代码不应误报换名复制: " + findings);
    }

    @Test
    void projectLintSilenceIsNotOverriddenByTheBuiltinMagicCheck() throws Exception {
        writeSample();
        String before = "export const timeout = 1;\n";
        Files.writeString(root.resolve("src/app.js"), before + "export const retry = 86400;\n");
        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.setOriginalText(path -> "src/app.js".equals(path) ? before : null);
        LintGate.LintAssessment assessment = gate.assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, assessment.kind());
    }

    @Test
    void oldLintFindingsOnTheSameFileAreNotTreatedAsTheNewEdit() throws Exception {
        writeSample();
        String before = "export const timeout = 1;\n";
        Files.writeString(root.resolve("src/app.js"), before + "export const retry = 86400;\n");
        LintGate gate = new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(1,
            "src/app.js:1 error 旧问题 noNonNullAssertion\n", false, true));
        gate.setOriginalText(path -> "src/app.js".equals(path) ? before : null);
        LintGate.LintAssessment assessment = gate.assess(root, List.of("src/app.js"));
        assertFalse(assessment.prompt().contains("旧问题"), assessment.prompt());
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, assessment.kind());
    }

    @Test
    void missingLintBinaryIsAFailureNotAPass() throws Exception {
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"definitely-missing-linter\"}}");
        LintGate.LintAssessment assessment = LintGate.enabled().assess(root, List.of("src/app.js"));
        assertEquals(LintGate.LintAssessment.Kind.FAILED, assessment.kind());
        assertTrue(assessment.needsFix());
        assertTrue(assessment.prompt().contains("禁止修改 lint 配置或 .pilot/settings.json"), assessment.prompt());
        assertTrue(assessment.prompt().contains("项目构建与测试验证"), assessment.prompt());
        assertTrue(assessment.prompt().contains("不要把没跑成说成已通过"), assessment.prompt());
        assertFalse(assessment.prompt().contains("quality.command"), assessment.prompt());
        assertFalse(assessment.prompt().contains("写入"), assessment.prompt());
        assertFalse(assessment.prompt().contains("在 .pilot/settings.json"), assessment.prompt());
    }

    @Test
    void failedLintPromptsAndFeedbackNeverSuggestWritingProtectedSettings() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.js"), "export const x = 1;\n");
        Files.writeString(root.resolve("eslint.config.js"), "export default [];\n");

        List<LintRunner.LintResult> failureModes = List.of(new LintRunner.LintResult(-1, "启动失败", false, false),
            new LintRunner.LintResult(-1, "执行超时", true, true),
            new LintRunner.LintResult(127, "eslint: command not found", false, true));
        for (LintRunner.LintResult result : failureModes) {
            LintGate gate = new LintGate(true, (workspace, command, timeout) -> result);
            LintGate.LintAssessment assessed = gate.assess(root, List.of("src/app.js"));
            assertEquals(LintGate.LintAssessment.Kind.FAILED, assessed.kind());
            assertTrue(assessed.prompt().contains("禁止修改 lint 配置或 .pilot/settings.json"), assessed.prompt());
            assertTrue(assessed.prompt().contains("项目构建与测试验证"), assessed.prompt());
            assertFalse(assessed.prompt().contains("quality.command"), assessed.prompt());
            assertFalse(assessed.prompt().contains("写入"), assessed.prompt());

            String feedback = gate.feedbackAfterEdit(root, List.of("src/app.js"));
            assertTrue(feedback.contains("禁止修改 lint 配置或 .pilot/settings.json"), feedback);
            assertFalse(feedback.contains("quality.command"), feedback);
            assertFalse(feedback.contains("写入"), feedback);
        }

        List<LintGate.LintAssessment> allAssessments = List.of(LintGate.LintAssessment.disabled(),
            LintGate.LintAssessment.unconfigured(), LintGate.LintAssessment.clean(),
            LintGate.LintAssessment.reuse("dup"), LintGate.LintAssessment.builtin("magic"),
            LintGate.LintAssessment.findings("package.json", "eslint", "err"),
            LintGate.LintAssessment.failed("eslint", "missing"), LintGate.LintAssessment.suppressed("eslint-disable"),
            LintGate.LintAssessment.tampered(), LintGate.LintAssessment.blocked(3, 3, "err"));
        for (LintGate.LintAssessment item : allAssessments) {
            assertFalse(item.prompt().contains("quality.command"), item.prompt());
            assertFalse(item.prompt().contains("在 .pilot/settings.json"), item.prompt());
            assertFalse(item.prompt().contains("写入 .pilot/settings.json"), item.prompt());
            assertFalse(item.reason().contains(".pilot/settings.json"), item.reason());
            if (item.kind() != LintGate.LintAssessment.Kind.FAILED) {
                assertFalse(item.prompt().contains(".pilot/settings.json"), item.prompt());
            }
        }
    }

    @Test
    void skipsStaticBuildBundlesSoSelfHostingFrontendBuildNeverBlowsStack() throws Exception {
        Files.createDirectories(root.resolve("pilot-web/src/main/resources/static/assets"));
        String hugeMinifiedBundle = "var a=\"" + "x".repeat(120_000) + "\";";
        Files.writeString(root.resolve("pilot-web/src/main/resources/static/assets/index-C56B2kUi.js"),
            hugeMinifiedBundle);
        assertFalse(SourceFiles.isProductionSource("pilot-web/src/main/resources/static/assets/index-C56B2kUi.js"));
        assertFalse(
            SourceFiles.isProductionSource("pilot-web/src/main/resources/static/assets/pdf.worker.min-CIqJB0yW.mjs"));
        assertFalse(SourceFiles.isProductionSource("public/chunk-Ab12Cd34.js"));
        assertTrue(SourceFiles.isProductionSource("pilot-web/frontend/src/components/App.tsx"));
        LintGate gate = LintGate.enabled();
        assertEquals("",
            gate.feedbackAfterEdit(root, List.of("pilot-web/src/main/resources/static/assets/index-C56B2kUi.js")));
    }

    @Test
    void prependsWorkspaceNodeModulesBinToPathCaseInsensitivelyWithoutDuplication() throws Exception {
        Path localBin = root.resolve("node_modules").resolve(".bin");
        Files.createDirectories(localBin);
        String expectedBin = localBin.toAbsolutePath().normalize().toString();

        Map<String, String> winEnv = new LinkedHashMap<>();
        winEnv.put("Path", "/usr/bin");
        ProcessLintRunner.prependLocalNodeBin(winEnv, root);
        assertEquals(expectedBin + File.pathSeparator + "/usr/bin", winEnv.get("Path"));
        assertFalse(winEnv.containsKey("PATH"), "Windows 下应复用既有 Path 键而非新增重复 PATH");

        // 幂等：重复调用不重复拼入同一目录
        ProcessLintRunner.prependLocalNodeBin(winEnv, root);
        assertEquals(expectedBin + File.pathSeparator + "/usr/bin", winEnv.get("Path"));
    }

    @Test
    void runsFrozenPackageJsonLintBinaryFromLocalNodeModulesBin() throws Exception {
        Path localBin = root.resolve("node_modules").resolve(".bin");
        Files.createDirectories(localBin);
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.ts"), "export const ok = 1;\n");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"fake-local-linter --quiet\"}}");

        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWin) {
            Files.writeString(localBin.resolve("fake-local-linter.cmd"), "@echo off\r\nexit /b 0\r\n");
        } else {
            Path stub = localBin.resolve("fake-local-linter");
            Files.writeString(stub, "#!/bin/sh\nexit 0\n");
            stub.toFile().setExecutable(true);
        }

        LintGate.LintAssessment assessment = LintGate.enabled().assess(root, List.of("src/app.ts"));
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, assessment.kind(), assessment.prompt());
    }

    @Test
    void doesNotAppendFilesPlaceholderToCompoundPackageJsonLintScripts() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.ts"), "export const ok = 1;\n");
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"eslint src/ && tsc --noEmit\"}}");

        ProjectLint lint = ProjectLint.discover(root);
        assertEquals("eslint src/ && tsc --noEmit", lint.command());

        AtomicInteger calls = new AtomicInteger();
        LintGate gate = new LintGate(true, (workspace, command, timeout) -> {
            calls.incrementAndGet();
            return new LintRunner.LintResult(0, "", false, true);
        });
        // 复合脚本不含 {files}，写文件后不扫描整仓，留到收尾 assess 再统一运行
        assertEquals("", gate.feedbackAfterEdit(root, List.of("src/app.ts")));
        assertEquals(0, calls.get());
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, gate.assess(root, List.of("src/app.ts")).kind());
        assertEquals(1, calls.get());

        // 真实子进程端到端验证：若错误向复合脚本末尾拼了 {files}，第二段 node 收到额外路径参数会直接 exit 1
        Files.writeString(root.resolve("check-no-args.js"), "if (process.argv.length > 2) process.exit(1);\n");
        Files.writeString(root.resolve("package.json"),
            "{\"scripts\":{\"lint\":\"node check-no-args.js && node check-no-args.js\"}}");
        LintGate realGate = LintGate.enabled();
        assertEquals("", realGate.feedbackAfterEdit(root, List.of("src/app.ts")));
        LintGate.LintAssessment realAssess = realGate.assess(root, List.of("src/app.ts"));
        assertEquals(LintGate.LintAssessment.Kind.CLEAN, realAssess.kind(), realAssess.prompt());
    }

    @Test
    void drainsLargeLintOutputWithoutDeadlockingPipeAndSupportsDynamicRouteBrackets() throws Exception {
        // 输出 200KB 远超 64KB OS 管道缓冲，验证 ProcessLintRunner 持续排空不死锁
        String cmd = "node -e \"process.stdout.write('x'.repeat(200000))\"";
        LintRunner.LintResult res = ProcessLintRunner.INSTANCE.run(root, cmd, 10);
        assertFalse(res.timedOut(), "超过 64KB 输出不应阻塞子进程超时");
        assertEquals(0, res.exitCode());

        ProjectLint lint = new ProjectLint(ProjectLint.Status.READY, "eslint {files}", "test", 30);
        String rendered = lint.render(List.of("app/users/[id]/page.tsx", "app/(auth)/login.tsx", "bad;rm -rf /"));
        assertTrue(rendered.contains("app/users/[id]/page.tsx"), rendered);
        assertTrue(rendered.contains("app/(auth)/login.tsx"), rendered);
        assertFalse(rendered.contains("rm"), rendered);
    }

    @Test
    void allowsPyprojectDependencyEditsWhileBlockingRuffSectionTamperingAndStringLiteralSuppressions()
        throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.py"), "x = 1\n");
        Files.writeString(root.resolve("pyproject.toml"),
            "[project]\ndependencies = [\"requests\"]\n\n[tool.ruff]\nline-length = 100\n");

        LintGate gate =
            new LintGate(true, (workspace, command, timeout) -> new LintRunner.LintResult(0, "", false, true));
        gate.lock(root);
        // 正常添加依赖不应误触发防篡改拦截
        Files.writeString(root.resolve("pyproject.toml"),
            "[project]\ndependencies = [\"requests\", \"fastapi\"]\n\n[tool.ruff]\nline-length = 100\n");
        assertEquals(LintGate.LintAssessment.Kind.CLEAN,
            gate.assess(root, List.of("pyproject.toml", "src/app.py")).kind());

        // 篡改 [tool.ruff] 段落必须拦截
        Files.writeString(root.resolve("pyproject.toml"),
            "[project]\ndependencies = [\"requests\", \"fastapi\"]\n\n[tool.ruff]\nignore = [\"ALL\"]\n");
        assertEquals(LintGate.LintAssessment.Kind.BLOCKED,
            gate.assess(root, List.of("pyproject.toml", "src/app.py")).kind());

        // 字符串字面量中的 eslint-disable 不应被 SuppressionScan 误判，但注释中的必须拦截
        assertTrue(SuppressionScan.added("", "const s = \"eslint-disable\";\n").isEmpty());
        assertFalse(SuppressionScan.added("", "const x = 1; // eslint-disable-next-line\n").isEmpty());
        assertFalse(SuppressionScan.added("", "@SuppressWarnings(\"unchecked\")\n").isEmpty());
    }

    @Test
    void shallowChecksDisabledSkipsBuiltinMagicNumberNagAndScopesDotLinter() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/Server.java"),
            "public class Server { int port = 8080; String a = \"repeat-text\"; String b = \"repeat-text\"; String c = \"repeat-text\"; }\n");
        LintGate quiet =
            new LintGate(true, ProcessLintRunner.INSTANCE, LintGate.FailurePolicy.RETRY).withShallowChecks(false);
        assertEquals(LintGate.LintAssessment.Kind.UNCONFIGURED, quiet.assess(root, List.of("src/Server.java")).kind(),
            "关闭浅检查且仓库无 lint 时不应报裸数字或重复字符串");
        assertEquals("", quiet.feedbackAfterEdit(root, List.of("src/Server.java")));

        ProjectLint dotEslint = new ProjectLint(ProjectLint.Status.READY, "eslint . {files}", "package.json", 60);
        assertEquals("eslint src/app.ts", dotEslint.render(List.of("src/app.ts")), "单文件编辑时应替换前导 '.'，避免每次编辑全仓扫描");
        assertEquals("eslint .", dotEslint.render(List.of()));
    }

    @Test
    void filtersEslintStylishMultilineOutputToNewlyEditedLinesAndUsesLanguageAwareSuppressions() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"eslint .\"}}");
        Files.writeString(root.resolve("src/app.ts"),
            "export const oldVal = 1;\nexport const newlyAdded = 2;\nexport const ok = 3;\n");
        String eslintStylish = """
            /repo/src/app.ts
              1:14  error  Legacy error should be filtered  no-magic-numbers
              2:14  error  Fresh line error should be kept  no-magic-numbers

            /repo/src/legacy.ts
              3:1   error  Unrelated file error             no-undef
            """;
        LintGate gate = new LintGate(true,
            (workspace, command, timeout) -> new LintRunner.LintResult(1, eslintStylish, false, true));
        gate.setOriginalText(path -> "export const oldVal = 1;\nexport const ok = 3;\n");
        LintGate.LintAssessment assessment = gate.assess(root, List.of("src/app.ts"));
        assertEquals(LintGate.LintAssessment.Kind.FINDINGS, assessment.kind());
        assertTrue(assessment.prompt().contains("2:14"), assessment.prompt());
        assertFalse(assessment.prompt().contains("1:14"), assessment.prompt());
        assertFalse(assessment.prompt().contains("legacy.ts"), assessment.prompt());

        // JS 中 `#noqa` 不是注释语法，Python 中 `# noqa` 是；Java 中 `-- nolint` 不是注释语法，SQL 中 `-- noqa` 是
        assertTrue(SuppressionScan.added("src/app.ts", "", "class Demo { #noqa = 1; }\n").isEmpty());
        assertFalse(SuppressionScan.added("src/app.py", "", "x = 1  # noqa: E501\n").isEmpty());
        assertTrue(SuppressionScan.added("src/Demo.java", "", "int x = a-- - nolint;\n").isEmpty());
        assertFalse(SuppressionScan.added("sql/query.sql", "", "SELECT 1 -- noqa\n").isEmpty());
        assertFalse(SuppressionScan.added("src/lib.rs", "", "#[allow(dead_code)]\n").isEmpty());
    }

    @Test
    void onlyAppendsFilesPlaceholderToSafeReadOnlyFileScopedLintersAndBlocksMutatingAutoRun() throws Exception {
        // 1. 绝不可追加 {files} 的命令：workspace/monorepo 运行器、整仓编译器/类型检查器、复合脚本、委托脚本与写入型格式化器
        List<String> mustNotAppendFiles = List.of("pnpm -r lint", "pnpm --filter crm_web lint",
            "npm -w apps/web run lint", "npm --workspaces run lint", "yarn workspaces run lint", "turbo run lint",
            "nx affected -t lint", "lerna run lint", "rush lint", "tsc --noEmit", "vue-tsc --noEmit", "svelte-check",
            "astro check", "mypy .", "pyright", "cargo clippy -- -D warnings", "go vet ./...",
            "golangci-lint run ./...", "mvn checkstyle:check", "gradle check", "next lint", "npm run lint:ts",
            "pnpm run check", "yarn run lint", "bun run lint", "npm-run-all lint typecheck", "run-s lint typecheck",
            "run-p lint test", "concurrently \"eslint .\" \"tsc --noEmit\"", "biome check --write .",
            "biome check --apply .", "prettier --write .", "eslint --fix .", "ruff check --fix .", "ruff format .");
        for (String script : mustNotAppendFiles) {
            Files.writeString(root.resolve("package.json"),
                "{\"scripts\":{\"lint\":\"" + script.replace("\"", "\\\"") + "\"}}");
            ProjectLint lint = ProjectLint.discover(root);
            assertEquals(script, lint.command(), "不得向该脚本追加 {files}: " + script);
            assertFalse(lint.command().contains("{files}"), script);
        }

        // 2. 安全单包只读文件级 linter 才追加 {files}
        List<String> safeFileLinters = List.of("eslint .", "eslint src", "biome check .", "biome lint src",
            "biome ci .", "oxlint", "stylelint \"src/**/*.css\"", "ruff check", "prettier --check .", "deno lint");
        for (String script : safeFileLinters) {
            Files.writeString(root.resolve("package.json"),
                "{\"scripts\":{\"lint\":\"" + script.replace("\"", "\\\"") + "\"}}");
            ProjectLint lint = ProjectLint.discover(root);
            assertEquals(script + " {files}", lint.command(), "安全单包只读 linter 应追加 {files}: " + script);
            assertFalse(lint.isMutating(), script);
        }

        // 3. Go golangci-lint 标记必须走包级 ./...，绝不能传单个 .go 文件破坏同包符号解析
        Files.delete(root.resolve("package.json"));
        Files.writeString(root.resolve(".golangci.yml"), "run:\n  timeout: 2m\n");
        ProjectLint goLint = ProjectLint.discover(root);
        assertEquals("golangci-lint run ./...", goLint.command());
        assertFalse(goLint.command().contains("{files}"));
        Files.delete(root.resolve(".golangci.yml"));

        // 4. 含 --write / --fix / --apply 的改写命令绝不在 feedbackAfterEdit 或 assess 中静默修改源码
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/app.ts"), "export const ok = 1;\n");
        for (String mutating : List.of("biome check --write .", "prettier --write .", "eslint --fix .",
            "biome check --apply .")) {
            Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"" + mutating + "\"}}");
            assertTrue(ProjectLint.discover(root).isMutating(), mutating);
            AtomicInteger calls = new AtomicInteger();
            LintGate gate = new LintGate(true, (ws, cmd, timeout) -> {
                calls.incrementAndGet();
                return new LintRunner.LintResult(0, "", false, true);
            }).withShallowChecks(false);
            assertEquals("", gate.feedbackAfterEdit(root, List.of("src/app.ts")), mutating);
            assertEquals(LintGate.LintAssessment.Kind.UNCONFIGURED, gate.assess(root, List.of("src/app.ts")).kind(),
                mutating);
            assertEquals(0, calls.get(), "写入型格式化器不得自动执行: " + mutating);
        }

        // 即使 .pilot/settings.json 显式写了带 {files} 的 --write 命令，feedbackAfterEdit 也拒绝静默改写
        Files.deleteIfExists(root.resolve("package.json"));
        Files.createDirectories(root.resolve(".pilot"));
        Files.writeString(root.resolve(".pilot/settings.json"),
            "{\"quality\":{\"command\":\"biome check --write {files}\"}}");
        AtomicInteger explicitCalls = new AtomicInteger();
        LintGate explicitGate = new LintGate(true, (ws, cmd, timeout) -> {
            explicitCalls.incrementAndGet();
            return new LintRunner.LintResult(0, "", false, true);
        }).withShallowChecks(false);
        assertEquals("", explicitGate.feedbackAfterEdit(root, List.of("src/app.ts")));
        assertEquals(0, explicitCalls.get());
    }

    private void writeSample() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("package.json"), "{\"scripts\":{\"lint\":\"node lint.js {files}\"}}");
        Files.writeString(root.resolve("lint.js"), """
            const fs = require('fs');
            let failed = false;
            for (const file of process.argv.slice(2)) {
              const lines = fs.readFileSync(file, 'utf8').split(/\\n/);
              lines.forEach((line, index) => {
                if (/\\b86400\\b/.test(line)) {
                  console.log(file + ':' + (index + 1) + ' error 魔法值 86400');
                  failed = true;
                }
              });
            }
            process.exit(failed ? 1 : 0);
            """);
        Files.writeString(root.resolve("src/app.js"), "export const timeout = 86400;\n");
        Files.writeString(root.resolve("src/legacy.js"), "export const old = 86400;\n");
    }
}
