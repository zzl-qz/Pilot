package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolCall;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.json.JsonMapper;

class RunCommandToolTest {
    @TempDir
    Path workspace;

    @Test
    void rejectsExecutableOutsideWhitelist() {
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "rm -rf /"));

        assertTrue(result.startsWith("ERROR: ") && result.contains("工作区外"), result);
    }

    @Test
    void missingUnixFileCommandPointsAtFileTools() {
        String text = RunCommandTool
            .launchFailureText("ERROR: 无法启动命令 ls：Cannot run program \"ls\": CreateProcess error=2", "ls", 1);

        assertTrue(text.contains("list_dir / read_file / search_text"), text);
        assertFalse(text.contains("不要原样重试"), "第一次不该升级成「不要重试」: " + text);
    }

    @Test
    void missingWindowsRmSuggestsExplicitPowerShellRemoval() {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));

        String text = RunCommandTool
            .launchFailureText("ERROR: 无法启动命令 rm：Cannot run program \"rm\": CreateProcess error=2", "rm", 1);

        assertTrue(text.contains("PowerShell Remove-Item -LiteralPath"), text);
        assertTrue(text.contains("不要原样重试 rm"), text);
    }

    @Test
    void secondMissingUnixFileCommandAsksToStopRetrying() {
        String text = RunCommandTool
            .launchFailureText("ERROR: 无法启动命令 cat：Cannot run program \"cat\": CreateProcess error=2", "cat", 2);

        assertTrue(text.contains("不要原样重试"), text);
        // Windows 给 PowerShell 等价命令；macOS/Linux 上 cat 本来就有，不能再写「Windows 上」。
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            assertTrue(text.contains("PowerShell 等价命令"), text);
        } else {
            assertFalse(text.contains("Windows"), text);
        }
    }

    /** 缺 rg 在三个系统上都可能发生，纠偏该指向 search_text 而不是只提文件工具。 */
    @Test
    void missingSearchCommandPointsAtSearchText() {
        String text = RunCommandTool
            .launchFailureText("ERROR: 无法启动命令 rg：Cannot run program \"rg\": CreateProcess error=2", "rg", 1);

        assertTrue(text.contains("search_text"), text);
        assertTrue(text.contains("glob_files"), text);
        assertFalse(text.contains("Windows 上 ls"), text);
    }

    @Test
    void onlyMissingUnixFileCommandsCountAsCorrectable() {
        assertTrue(RunCommandTool.missingFileCommand("ls",
            "Cannot run program \"ls\" (in directory \"E:\\work\"): CreateProcess error=2, 系统找不到指定的文件。"));
        assertTrue(
            RunCommandTool.missingFileCommand("rg", "Cannot run program \"rg\": error=2, No such file or directory"));
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        assertEquals(windows,
            RunCommandTool.missingFileCommand("rm", "Cannot run program \"rm\": CreateProcess error=2"));
        assertFalse(RunCommandTool.missingFileCommand("mvn", "Cannot run program \"mvn\": CreateProcess error=2"));
        assertFalse(RunCommandTool.missingFileCommand("cat", "Not a directory"));
    }

    @Test
    void pathCommandIsNotRejectedForItsName() {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "/bin/echo ok"));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("ok"), result);
        assertFalse(result.contains("白名单"), result);
    }

    @Test
    void validatesEverySegmentOfAChain() throws Exception {
        RunCommandTool tool = tool();
        Files.writeString(workspace.resolve("gone.txt"), "x");

        String kept = tool.execute(Map.of("command", "echo ok && rm gone.txt"));
        assertTrue(kept.contains("退出码: 0"), kept);
        assertFalse(kept.contains("白名单"), kept);
        assertFalse(Files.exists(workspace.resolve("gone.txt")));

        String outside = tool.execute(Map.of("command", "echo ok && rm -rf /"));
        assertTrue(outside.startsWith("ERROR: ") && outside.contains("工作区外"), outside);
    }

    /** 不依赖本机装没装 PowerShell 7：安装与否，&& / || 都必须按语义短路。 */
    @Test
    void chainOperatorsKeepTheirMeaningAndNativeExitCode() {
        RunCommandTool tool = tool();
        String failure = "node -e \"process.exit(4)\"";

        String stopped = tool.execute(Map.of("command", failure + " && " + marker("skipped.txt")));
        assertTrue(stopped.contains("退出码: 4"), stopped);
        assertFalse(Files.exists(workspace.resolve("skipped.txt")), stopped);

        String recovered = tool.execute(Map.of("command", failure + " || " + marker("recovered.txt")));
        assertTrue(recovered.contains("退出码: 0"), recovered);
        assertTrue(Files.exists(workspace.resolve("recovered.txt")), recovered);

        String proceeded = tool.execute(Map.of("command", "node -v && " + marker("proceeded.txt")));
        assertTrue(proceeded.contains("退出码: 0"), proceeded);
        assertTrue(Files.exists(workspace.resolve("proceeded.txt")), proceeded);

        // 左结合：a 失败时 a && b 被跳过、|| c 仍要执行
        String fallback =
            tool.execute(Map.of("command", failure + " && " + marker("never.txt") + " || " + marker("fallback.txt")));
        assertTrue(fallback.contains("退出码: 0"), fallback);
        assertFalse(Files.exists(workspace.resolve("never.txt")), fallback);
        assertTrue(Files.exists(workspace.resolve("fallback.txt")), fallback);
    }

    /** 用 node 写标记文件，避免依赖本机有没有 Unix 的 touch。 */
    private static String marker(String name) {
        return "node -e \"require('fs').writeFileSync('" + name + "','x')\"";
    }

    @Test
    void rejectsUnquotedShellSyntax() {
        RunCommandTool tool = tool();

        // 后台符、越界重定向、语法错误、动态命令名、eval 与不安全 ANSI-C 在任何档位都必须硬拒绝
        for (String command : List.of("git status &", "git log < /etc/passwd", "git status ||", "&& git status",
            "eval \"echo hi\"", "$CMD status", "echo $'hello\\nrm -rf /'")) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: "), command + " -> " + result);
            assertFalse(result.contains("退出码"), command + " -> " + result);
        }

        // Tier 4 纯 Java 回退模式下（无原生 AST），命令替换与子 shell 仍 fail-closed 拒绝
        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            for (String command : List.of("git status `whoami`", "echo $(whoami)", "(git status)")) {
                String result = tool.execute(Map.of("command", command));
                assertTrue(result.startsWith("ERROR: "), "Tier 4 fallback: " + command + " -> " + result);
                assertFalse(result.contains("退出码"), command + " -> " + result);
            }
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
    void ordinaryGitMutationsAreNotExtraConfirm() throws Exception {
        RunCommandTool tool = tool();
        // 单独的空仓库，git 不会顺着父目录找到用户正在用的仓库。
        ProcessBuilder init = new ProcessBuilder("git", "init");
        init.directory(workspace.toFile());
        Assumptions.assumeTrue(init.start().waitFor() == 0, "git init");

        for (String command : List.of("git push origin HEAD:master", "git fetch origin", "git reset --hard HEAD",
            "git clean -fd", "git checkout -- src/Main.java")) {
            assertFalse(tool.confirm(Map.of("command", command)), command);
            assertFalse(tool.readOnly(Map.of("command", command)), command);
            String result = tool.execute(Map.of("command", command));
            assertFalse(result.contains("不在允许范围内"), command + " -> " + result);
            assertFalse(result.contains("仍需人工执行"), command + " -> " + result);
        }
        assertFalse(tool.confirm(Map.of("command", "git status")));
        assertTrue(tool.confirm(Map.of("command", "npm publish")));
    }

    @Test
    void requiresCommitMessage() {
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "git commit"));

        assertTrue(result.startsWith("ERROR: git commit 必须带 -m"), result);
    }

    @Test
    void rejectsGitWriteOutsideWorkspace() {
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "git add ../outside.txt"));

        assertTrue(result.startsWith("ERROR: git add 只允许工作区内的相对路径"), result);
    }

    /** mvnw 本身也要映射到工作区 wrapper，而不是去 PATH 里找一个不存在的 mvnw。 */
    @Test
    void mapsMvnwToWorkspaceWrapper() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Files.writeString(workspace.resolve("mvnw.cmd"), "@echo wrapper-ok %1\r\n");
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "mvnw -v", "timeoutSeconds", 60));

        assertTrue(result.contains("wrapper-ok"), result);
        assertFalse(result.contains("ERROR: 无法启动命令"), result);
    }

    @Test
    void runsUnixWrapperWithoutExecutablePermission() throws Exception {
        Assumptions.assumeFalse(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"));
        Path wrapper = workspace.resolve("mvnw");
        Files.writeString(wrapper, "#!/bin/sh\nprintf 'wrapper-ok:%s\\n' \"$1\"\n");
        assertFalse(Files.isExecutable(wrapper));
        String result = tool().execute(Map.of("command", "mvn -v", "timeoutSeconds", 10));
        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("wrapper-ok:-v"), result);
        String conventional = tool().execute(Map.of("command", "./mvnw -v", "timeoutSeconds", 10));
        assertTrue(conventional.contains("退出码: 0"), conventional);
        assertTrue(conventional.contains("wrapper-ok:-v"), conventional);
    }

    @Test
    void fallsBackToSystemMvnWhenJarWrapperIsMissingWrapperJar() throws Exception {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path wrapper = workspace.resolve(win ? "mvnw.cmd" : "mvnw");
        Files.writeString(wrapper, win ? "@echo off\r\nrem MavenWrapperMain maven-wrapper.jar\r\n"
            : "#!/bin/sh\nexec java -cp .mvn/wrapper/maven-wrapper.jar org.apache.maven.wrapper.MavenWrapperMain \"$@\"\n");
        Path systemBin = Files.createDirectory(workspace.resolve("sys-bin"));
        Path systemMvn = Files.writeString(systemBin.resolve(win ? "mvn.cmd" : "mvn"),
            win ? "@echo system-mvn\r\n" : "#!/bin/sh\necho system-mvn\n");
        if (!win) {
            systemMvn.toFile().setExecutable(true);
        }

        RunCommandTool tool = tool();
        // 1. 缺失 maven-wrapper.jar 且 PATH 有系统 mvn：mvn 不应被改写成会崩溃的 mvnw
        List<String> resolvedMvn = tool.withWrapper(List.of("mvn", "test"), systemBin.toString());
        assertTrue(resolvedMvn.stream().anyMatch(part -> part.endsWith(systemMvn.getFileName().toString())),
            resolvedMvn.toString());
        assertFalse(resolvedMvn.stream().anyMatch(part -> part.contains("mvnw")), resolvedMvn.toString());

        // 2. 用户显式调用 mvnw 时仍尊重用户指定的 wrapper
        List<String> explicitWrapper = tool.withWrapper(List.of("mvnw", "test"), systemBin.toString());
        assertTrue(explicitWrapper.stream().anyMatch(part -> part.contains("mvnw")), explicitWrapper.toString());

        // 3. 补齐 maven-wrapper.jar 后，mvn 恢复优先使用工作区 wrapper
        Files.createDirectories(workspace.resolve(".mvn/wrapper"));
        Files.writeString(workspace.resolve(".mvn/wrapper/maven-wrapper.jar"), "jar");
        List<String> withJar = tool.withWrapper(List.of("mvn", "test"), systemBin.toString());
        assertTrue(withJar.stream().anyMatch(part -> part.contains("mvnw")), withJar.toString());

        // 4. PATH 无系统 mvn 时，即便缺少 jar 也仍保留 wrapper 路径让其按原行为处理
        Files.delete(workspace.resolve(".mvn/wrapper/maven-wrapper.jar"));
        List<String> noSystemMvn = tool.withWrapper(List.of("mvn", "test"), "");
        assertTrue(noSystemMvn.stream().anyMatch(part -> part.contains("mvnw")), noSystemMvn.toString());

        // 5. 工作区完全不存在 mvnw 文件但系统 PATH 有 mvn 时，调用 mvnw 自动回退到系统 mvn
        Files.delete(wrapper);
        List<String> missingWrapperFallback = tool.withWrapper(List.of("mvnw", "test"), systemBin.toString());
        assertTrue(missingWrapperFallback.stream().anyMatch(part -> part.endsWith(systemMvn.getFileName().toString())),
            missingWrapperFallback.toString());
        assertFalse(missingWrapperFallback.stream().anyMatch(part -> part.contains("mvnw")),
            missingWrapperFallback.toString());
    }

    @Test
    void runsWhitelistedCommandInsideWorkspace() {
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "java -version", "timeoutSeconds", 60));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("耗时:"), result);
        assertFalse(tool.readOnly());
    }

    /** 结果尾部的 Shell 行要说清这次是怎么执行的；单条命令直接启动，不经过 shell。 */
    @Test
    void reportsTheShellActuallyUsed() {
        String direct = tool().execute(Map.of("command", "java -version", "timeoutSeconds", 60));
        assertTrue(direct.contains("Shell: 直接执行"), direct);

        // 串联必然经过 shell：Windows 是 PowerShell，macOS/Linux 是 /bin/sh。
        String chained = tool().execute(Map.of("command", "echo ok && echo ok", "timeoutSeconds", 30));
        String expected = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
            ? "Shell: PowerShell" : "Shell: /bin/sh";
        assertTrue(chained.contains(expected), chained);
        assertTrue(chained.contains("退出码: 0"), chained);
    }

    /** Shell 行只是附注：不能顶掉结果首行，也不能把「ERROR: 命令执行被中断」这类前缀挤走。 */
    @Test
    void shellNoteDoesNotDisplaceTheResultHeader() {
        String failed = tool().execute(Map.of("command", "java MissingMain", "timeoutSeconds", 60));
        assertFalse(failed.lines().findFirst().orElse("").contains("Shell:"), failed);
        assertTrue(failed.strip().endsWith("Shell: 直接执行"), failed);
    }

    @Test
    void runsInRequestedChildDirectoryAndRejectsEscapes() throws Exception {
        Path child = Files.createDirectory(workspace.resolve("pilot-web"));
        String result = tool().execute(Map.of("command", "node -p process.cwd()", "workdir", "pilot-web"));
        assertTrue(result.contains("退出码: 0"), result);
        // Windows 上临时目录可能以 8.3 短名出现，比较真实路径而不是字符串
        String printed = result.lines().filter(line -> line.contains("工作目录")).findFirst().orElse("")
            .replaceFirst("^.*工作目录[:：]\\s*", "").strip();
        assertEquals(child.toRealPath(), Path.of(printed).toRealPath(), result);
        assertTrue(
            tool().execute(Map.of("command", "node -v", "workdir", "../outside")).startsWith("ERROR: workdir 无效"));
        assertTrue(
            tool().execute(Map.of("command", "node -v", "workdir", "missing")).startsWith("ERROR: workdir 不是现有目录"));
        assertTrue(tool().execute(Map.of("command", "npm --prefix ../outside test"))
            .startsWith("ERROR: --prefix 必须指向工作区内的目录"));
    }

    @Test
    void resolvesBuildToolFromPath() {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path resolved = CommandRuntimeEnvironment.resolveOnPath("mvn", System.getenv("PATH"), windows);

        assertNull(CommandRuntimeEnvironment.resolveOnPath("definitely-not-a-real-binary-xyz", System.getenv("PATH"),
            windows));
        assertTrue(resolved != null && resolved.getFileName().toString().toLowerCase().contains("mvn"),
            String.valueOf(resolved));
    }

    @Test
    void withWrapperPrefersWorkspaceVenvOverGlobalPath() throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path fakeGlobal = Files.createDirectories(workspace.resolve("fake-global-bin"));
        String pyName = windows ? "python.exe" : "python3";
        Files.writeString(fakeGlobal.resolve(pyName), "global");
        Path venvBin = Files.createDirectories(workspace.resolve(windows ? ".venv/Scripts" : ".venv/bin"));
        Path venvPython = Files.writeString(venvBin.resolve(pyName), "venv");

        RunCommandTool tool = tool();
        List<String> resolved =
            tool.withWrapper(List.of(windows ? "python" : "python3", "-m", "pytest"), fakeGlobal.toString(), workspace);
        assertEquals(venvPython.toRealPath(), Path.of(resolved.getFirst()).toRealPath());
    }

    @Test
    void runsBuildToolThroughWindowsShell() {
        RunCommandTool tool = tool();

        String result = tool.execute(Map.of("command", "mvn -v", "timeoutSeconds", 90));

        assertTrue(result.contains("退出码: 0"), result);
    }

    /** 子进程不能沿用系统默认的旧 JDK，否则 mvn test 加载不了 Java 24 的字节码。 */
    @Test
    void childProcessUsesTheSameJdkAsPilot() {
        RunCommandTool tool = tool();

        String result =
            tool.execute(Map.of("command", "java -XshowSettings:properties -version", "timeoutSeconds", 60));

        assertTrue(result.contains("java.home = " + System.getProperty("java.home")), result);
    }

    /** 失败和超时同样要留一行结果：否则「跑过但挂了」在收尾门和界面上都看不见。 */
    @Test
    void commandEvidenceRejectsContradictorySuccessfulTestOutput() {
        RunCommandTool tool = tool();
        var call = new ToolCall("test", "run_command", Map.of("command", "npm test"));
        for (String output : List.of("No tests found, exiting with code 0", "# pass 0\n# fail 0",
            "Tests: 1 failed, 1 total")) {
            String summary = tool.checkSummary(call, "命令: npm test\n退出码: 0\n输出:\n" + output);
            assertFalse(summary.endsWith("→ exit 0"), summary);
        }
        assertEquals("npm test → exit 0", tool.checkSummary(call, "退出码: 0\n输出:\n# pass 1\n# fail 0"));
    }

    @Test
    void reportsCheckSummaryForSuccessAndFailure() {
        ToolCall call = new ToolCall("call_1", "run_command", Map.of("command", "mvn -q test"));
        RunCommandTool tool = tool();

        assertEquals("mvn -q test → exit 0", tool.checkSummary(call, "命令: mvn -q test\n退出码: 0\n耗时: 12 ms"));
        assertEquals("mvn -q test → exit 1", tool.checkSummary(call, "命令: mvn -q test\n退出码: 1\n耗时: 12 ms"));
        String timeout = tool.checkSummary(call, "ERROR: 命令超时（120 秒）已被终止");
        assertTrue(timeout != null && timeout.contains("超时"), String.valueOf(timeout));
        assertNull(tool.checkSummary(call, null));
    }

    @Test
    void packageScriptNameDoesNotTurnAnEchoOrDiscoveryIntoPassingTests() throws Exception {
        Path web = Files.createDirectories(workspace.resolve("项目/web UI"));
        Files.writeString(web.resolve("package.json"), """
            {"scripts":{"test":"echo OK", "test:unit":"vitest --list", "test:real":"vitest run"}}
            """);
        var runner = tool();
        for (String command : List.of("npm test", "npm.cmd run test:unit", "pnpm test:unit", "yarn test")) {
            var scoped = new ToolCall("scoped", "run_command", Map.of("command", command, "workdir", "项目/web UI"));
            String check = runner.checkSummary(scoped, "退出码: 0\nOK");
            assertTrue(check.contains(" → NO_TESTS"), check);
        }
        var scoped =
            new ToolCall("real", "run_command", Map.of("command", "npm run test:real", "workdir", "项目/web UI"));
        assertTrue(runner.checkSummary(scoped, "退出码: 0\n2 passed").endsWith(" → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm --prefix \"项目/web UI\" test"));
    }

    @Test
    void commandEvidenceDistinguishesWorkdirAndHiddenTestSelectors() throws Exception {
        RunCommandTool runner = tool();
        Files.createDirectories(workspace.resolve("项目/web UI"));
        var scoped = new ToolCall("scoped", "run_command", Map.of("command", "npm test", "workdir", "项目/web UI"));
        assertEquals("cd \"项目/web UI\" && npm test → exit 0", runner.checkSummary(scoped, "退出码: 0\n# pass 1"));
        String prefix = "mvn test -Dtest=" + "LongTest,".repeat(25);
        String suffix = ",OtherTest".repeat(22);
        String first = CommandToolSupport.summarizeCommand(prefix + "ATest" + suffix);
        String second = CommandToolSupport.summarizeCommand(prefix + "BTest" + suffix);
        assertFalse(first.equals(second), "截断不能丢掉区分用例的依据");
        String skipped = CommandToolSupport.summarizeCommand(prefix + "XTest -DskipTests -Dextra=" + suffix);
        assertFalse(VerificationCheck.classifyCommand(skipped) == VerificationCheck.Kind.TEST);
    }

    @Test
    void rejectsCommandOutsideScope() {
        AgentScope scope = AgentScope.readOnly(List.of(), List.of()).withTools(List.of("run_command"), List.of())
            .withCommands(List.of("git status"), List.of());
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace, scope));

        String result = tool.execute(Map.of("command", "mvn -v"));

        assertTrue(result.startsWith("ERROR: 命令 mvn -v 不在你的命令白名单内"), result);
        assertTrue(result.contains("git status"), result);
    }

    @Test
    void readOnlyScopeRejectsGitWrite() {
        AgentScope scope = AgentScope.readOnly(List.of(), List.of()).withCommands(List.of("git"), List.of());
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace, scope));

        String commit = tool.execute(Map.of("command", "git commit -m \"test\""));
        String push = tool.execute(Map.of("command", "git push"));

        assertTrue(commit.startsWith("ERROR: 只读任务不允许 git commit"), commit);
        assertTrue(push.startsWith("ERROR: 只读任务不允许 git push"), push);
    }

    @Test
    void readOnlyScopeRejectsRedirectAndGitGlobalOptionEscape() {
        AgentScope scope = AgentScope.readOnly(List.of(), List.of()).withCommands(List.of("git"), List.of());
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace, scope));
        assertTrue(tool.execute(Map.of("command", "echo data > output.txt")).contains("只读任务不允许输出重定向写文件"));
        assertTrue(tool.execute(Map.of("command", "git -C /tmp add .")).startsWith("ERROR: "));
        assertTrue(tool.execute(Map.of("command", "git --git-dir=/tmp/.git status")).startsWith("ERROR: "));
    }

    @Test
    void writableScopeStillAllowsGitWriteChecks() {
        AgentScope scope = AgentScope.readWrite(List.of(), List.of()).withCommands(List.of("git commit"), List.of());
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace, scope));

        String result = tool.execute(Map.of("command", "git commit"));

        assertTrue(result.startsWith("ERROR: git commit 必须带 -m"), result);
    }

    @Test
    void tokenizerKeepsQuotedArguments() {
        assertEquals(List.of("git", "commit", "-m", "带 空格 的说明"),
            CommandChain.parse("git commit -m \"带 空格 的说明\"").segments().getFirst().tokens());
        assertEquals(List.of("grep", "-l", "failures=\"[1-9]\\|errors=\"[1-9]"),
            CommandChain.parse("grep -l \"failures=\\\"[1-9]\\|errors=\\\"[1-9]\"").segments().getFirst().tokens());
        assertEquals(List.of("mvn", "-q", "test"),
            CommandChain.parse("  mvn   -q  test  ").segments().getFirst().tokens());
    }

    @Test
    void runsCommandEvenWhenChangeBaselineCannotBeEstablished() throws Exception {
        CommandChangeTracker broken = new CommandChangeTracker() {
            @Override
            public Handle begin(Path root) {
                throw new IllegalStateException("测试锁文件占用");
            }

            @Override
            public Result finish(Handle handle) {
                return Result.empty();
            }
        };
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace), broken);

        ProcessBuilder init = new ProcessBuilder("git", "init");
        init.directory(workspace.toFile());
        Assumptions.assumeTrue(init.start().waitFor() == 0, "git init");
        String result = tool.execute(Map.of("command", "git add .", "timeoutSeconds", 60));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("未能建立命令前文件基线"), result);
        assertTrue(result.contains("测试锁文件占用"), result);
    }

    @Test
    void refusesToKillPilotSelfWhileAllowingChildProcessAndSignalScripts() {
        RunCommandTool tool = tool();
        long selfPid = ProcessHandle.current().pid();

        String broad = tool.execute(Map.of("command", "taskkill /F /IM java.exe"));
        String nested = tool.execute(Map.of("command", "node -e \"process.kill(process.ppid)\""));
        String directSelf = tool.execute(Map.of("command", "kill -9 " + selfPid));

        assertTrue(broad.contains("stop_command"), broad);
        assertTrue(nested.contains("stop_command"), nested);
        assertTrue(directSelf.contains("stop_command"), directSelf);

        if (nodeRuns()) {
            String cp = tool.execute(
                Map.of("command", "node -e \"const cp = require('child_process'); console.log(typeof cp.execSync)\""));
            assertTrue(cp.contains("退出码: 0") && cp.contains("function"), cp);
        }
    }

    @Test
    void supportsGitAmendNoEditNonFirstCdRedirectsCaretAndHigherTokenCaps() throws Exception {
        RunCommandTool tool = tool();
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

        // 1. git commit --amend --no-edit 与 -am 放行，裸 git commit 仍要求消息
        assertFalse(tool.hardBlocked(Map.of("command", "git commit --amend --no-edit")));
        assertFalse(tool.hardBlocked(Map.of("command", "git commit -am \"fix /api/users and a/../b\"")));
        assertTrue(tool.execute(Map.of("command", "git commit")).startsWith("ERROR: git commit 必须带 -m"));

        // 2. 放宽参数上限至 512（100 个参数正常通过，超过 512 拒绝）
        String manyArgs = "echo " + String.join(" ", Collections.nCopies(100, "x"));
        assertFalse(tool.hardBlocked(Map.of("command", manyArgs)));
        String tooManyArgs = "echo " + String.join(" ", Collections.nCopies(520, "x"));
        assertTrue(tool.execute(Map.of("command", tooManyArgs)).contains("参数过多"));

        // 3. 非首段 cd 仅允许在工作区内，越界仍被拒绝
        Path sub = Files.createDirectories(workspace.resolve("sub"));
        assertTrue(tool.execute(Map.of("command", "echo a && cd ../outside && echo b")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "echo a && cd /etc && echo b")).startsWith("ERROR:"));

        // 4. < 输入重定向、2> 标准错误重定向与未加引号的 ^
        Files.writeString(workspace.resolve("fixture.json"), "{\"ok\":true}\n");
        assertTrue(tool.execute(Map.of("command", "cat < /etc/passwd")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "cat < ../outside.txt")).startsWith("ERROR:"));
        assertTrue(tool.confirm(Map.of("command", "cat < .env")));
        assertTrue(tool.execute(Map.of("command", "ls missing 2> /etc/pwn.log")).startsWith("ERROR:"));

        if (!win) {
            String nonFirstCd = tool.execute(Map.of("command", "echo start && cd sub && pwd"));
            assertTrue(nonFirstCd.contains("退出码: 0") && nonFirstCd.contains(sub.toRealPath().toString()), nonFirstCd);

            String createThenCd = tool.execute(Map.of("command", "mkdir -p nested/dir && cd nested/dir && pwd"));
            assertTrue(createThenCd.contains("退出码: 0") && createThenCd.contains("nested/dir"), createThenCd);

            String stdinRes = tool.execute(Map.of("command", "cat < fixture.json"));
            assertTrue(stdinRes.contains("退出码: 0") && stdinRes.contains("{\"ok\":true}"), stdinRes);

            String stderrRes = tool.execute(Map.of("command", "ls nonexistent-pilot-xyz 2> err.log || echo handled"));
            assertTrue(stderrRes.contains("handled"), stderrRes);
            assertTrue(Files.isRegularFile(workspace.resolve("err.log")));
            assertFalse(Files.readString(workspace.resolve("err.log")).isBlank());

            String caretRes = tool.execute(Map.of("command", "echo HEAD^"));
            assertTrue(caretRes.contains("退出码: 0") && caretRes.contains("HEAD^"), caretRes);
        }
    }

    @Test
    void formatCompletedOutputInlinesUpTo16000CharsWithoutPaging() throws Exception {
        Assumptions.assumeTrue(nodeRuns(), "需要 node 生成确定长度输出");
        Path dataDir = Files.createDirectories(workspace.resolve(".test-output-data"));
        try (CommandTaskManager tasks = new CommandTaskManager(dataDir, JsonMapper.builder().build())) {
            RunCommandTool tool = new RunCommandTool(new PathValidator(workspace), tasks, "sess_large_out")
                .withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);
            String out10k = tool.execute(Map.of("command",
                "node -e \"console.log('HEAD_MARK'); console.log('x'.repeat(10000)); console.log('TAIL_MARK')\""));
            assertTrue(out10k.contains("HEAD_MARK") && out10k.contains("TAIL_MARK"), out10k);
            assertFalse(out10k.contains("中间省略"), "10KB 输出应在 16,000 字符内完整保留: " + out10k);

            String out20k = tool.execute(Map.of("command",
                "node -e \"console.log('HEAD_20K'); console.log('y'.repeat(20000)); console.log('TAIL_20K')\""));
            assertTrue(out20k.contains("HEAD_20K") && out20k.contains("TAIL_20K") && out20k.contains("中间省略"), out20k);
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void macSeatbeltRunsPnpmAndNpmWithoutNpmrcHostCacheDenial() throws Exception {
        Assumptions.assumeTrue(CommandRuntimeEnvironment.resolveOnPath("pnpm", System.getenv("PATH"), false) != null,
            "需要安装 pnpm");
        Files.writeString(workspace.resolve("package.json"), "{\"name\":\"sandbox-smoke\"}\n");
        Files.createDirectories(workspace.resolve("node_modules"));
        RunCommandTool tool =
            new RunCommandTool(new PathValidator(workspace)).withSandboxMode(() -> SandboxMode.WORKSPACE_WRITE);
        String out = tool.execute(Map.of("command", "pnpm config list", "timeoutSeconds", 30));
        Assumptions.assumeFalse(out.contains("sandbox_apply: Operation not permitted"), "外层沙箱禁止嵌套 Seatbelt");
        assertTrue(out.contains("退出码: 0"), out);
        assertFalse(out.contains("EPERM"), "沙箱内 pnpm 不应因读取 ~/.npmrc 报 EPERM: " + out);
        assertFalse(out.contains("[SANDBOX_DENIED]"), out);
    }

    @Test
    void detectsNestedOsSandboxFailuresAcrossPlatformsWithoutFalsePositives() {
        String macSeatbelt =
            CommandToolSupport.nestedSandboxHint("sandbox-exec: sandbox_apply: Operation not permitted", 71);
        assertTrue(macSeatbelt.contains("[环境提示]") && macSeatbelt.contains("嵌套 OS 沙箱"), macSeatbelt);

        String macSandboxInit =
            CommandToolSupport.nestedSandboxHint("sandbox-exec: sandbox_init: Operation not permitted", 71);
        assertTrue(macSandboxInit.contains("[环境提示]"), macSandboxInit);

        // execvp 失败（如 setuid 的 /bin/ps 或缺失命令 ego-browser 退出 71）绝不能误报为嵌套沙箱失败
        assertEquals("", CommandToolSupport
            .nestedSandboxHint("sandbox-exec: execvp() of '/bin/ps' failed: Operation not permitted", 71));
        assertEquals("", CommandToolSupport
            .nestedSandboxHint("sandbox-exec: execvp() of 'ego-browser' failed: No such file or directory", 71));
        assertEquals("", CommandToolSupport.nestedSandboxHint("PID TTY TIME CMD", 71));

        String linuxBwrap = CommandToolSupport.nestedSandboxHint("bwrap: No permissions to creating new namespace", 1);
        assertTrue(linuxBwrap.contains("[环境提示]"), linuxBwrap);

        String electronMac = CommandToolSupport.nestedSandboxHint(
            "sandbox initialization failed: Operation not permitted\nFailed to initialize sandbox.", 1);
        assertTrue(electronMac.contains("[环境提示]"), electronMac);

        String electronLinux = CommandToolSupport.nestedSandboxHint(
            "Failed to move to new namespace: PID namespaces supported, but failed: errno = Operation not permitted",
            1);
        assertTrue(electronLinux.contains("[环境提示]"), electronLinux);

        // 普通测试或编译失败不能误报为嵌套沙箱环境问题
        assertEquals("", CommandToolSupport.nestedSandboxHint("Failed to initialize sandbox: invalid flag", 1));
        assertEquals("", CommandToolSupport.nestedSandboxHint("AssertionFailedError: expected <1> but was <2>", 1));
        assertEquals("", CommandToolSupport.nestedSandboxHint("BUILD SUCCESS", 0));
    }

    @Test
    void detectsNestedSandboxFromFreshSurefireReportsOnlyWhenAllFailuresAreSandboxBlocked() throws Exception {
        Path reports = Files.createDirectories(workspace.resolve("pilot-server/target/surefire-reports"));
        Instant startedAt = Instant.now().minusSeconds(1);
        Path sandboxFail = reports.resolve("TEST-com.example.BackgroundCommandRunTest.xml");
        Files.writeString(sandboxFail, """
            <testsuite name="BackgroundCommandRunTest" tests="1" failures="1" errors="0">
              <testcase name="runs"><failure>sandbox-exec: sandbox_apply: Operation not permitted</failure></testcase>
            </testsuite>
            """);

        String detected = CommandToolSupport.nestedSandboxHintFromTestReports(workspace, startedAt);
        assertTrue(detected.startsWith(ToolResults.NESTED_SANDBOX_HINT_PREFIX), detected);

        // 只要同一次运行中混入真实业务失败报告，就绝不能误判成纯环境限制
        Path realFail = reports.resolve("TEST-com.example.BusinessLogicTest.xml");
        Files.writeString(realFail, """
            <testsuite name="BusinessLogicTest" tests="1" failures="1" errors="0">
              <testcase name="calculates"><failure>expected &lt;2&gt; but was &lt;3&gt;</failure></testcase>
            </testsuite>
            """);
        assertEquals("", CommandToolSupport.nestedSandboxHintFromTestReports(workspace, startedAt));

        // 清理真实失败报告，但将时间锚点设为未来，验证旧历史报告不会被误命中
        Files.delete(realFail);
        assertEquals("", CommandToolSupport.nestedSandboxHintFromTestReports(workspace, Instant.now().plusSeconds(30)));
    }

    @Test
    void toolResultsNestedSandboxCheckOnlyInspectsTrustedHeaderNotCommandOutput() {
        String trusted = "隔离：macOS Seatbelt\n" + CommandToolSupport.NESTED_SANDBOX_HINT + "\nERROR: 命令未成功完成\n输出:\nfail";
        assertTrue(ToolResults.isNestedSandboxFailure(trusted));

        // 命令标准输出里出现相同字样不能伪造外层沙箱环境提示
        String spoofed = "隔离：macOS Seatbelt\nERROR: 命令未成功完成\n输出:\n" + CommandToolSupport.NESTED_SANDBOX_HINT;
        assertFalse(ToolResults.isNestedSandboxFailure(spoofed));
    }

    @Test
    void classifiesRealOsSandboxDenialsIntoStructuredBlocksWithoutFalsePositives() {
        String dockerDenied =
            "Cannot connect to the Docker daemon at unix:///Users/smt/.docker/run/docker.sock: connect: operation not permitted";
        String dockerHint = CommandToolSupport.sandboxEscalationHint(dockerDenied, 1, workspace);
        assertTrue(dockerHint.contains("[SANDBOX_DENIED] resource=docker-socket"), dockerHint);
        assertTrue(dockerHint.contains("manage_service") && dockerHint.contains("unsandboxed=true"), dockerHint);

        // 已脱离沙箱但宿主机 Docker 仍未启动时，引导直接回退本地源码构建，不再建议 unsandboxed=true
        String hostDockerDown = CommandToolSupport.unsandboxedDockerUnavailableHint(
            "Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the docker daemon running?", 1);
        assertTrue(hostDockerDown.contains("[SANDBOX_DENIED] resource=docker-socket"), hostDockerDown);
        assertTrue(hostDockerDown.contains("manage_service"), hostDockerDown);
        assertFalse(hostDockerDown.contains("unsandboxed=true"), hostDockerDown);

        String keychainDenied =
            "security: SecKeychainSearchCopyNext: Operation not permitted (/Users/smt/Library/Keychains)";
        String keychainHint = CommandToolSupport.sandboxEscalationHint(keychainDenied, 1, workspace);
        assertTrue(keychainHint.contains("[SANDBOX_DENIED] resource=keychain"), keychainHint);

        String m2Denied =
            "[ERROR] Could not transfer artifact org.foo:bar:1.0 to /Users/smt/.m2/repository/org/foo (Operation not permitted)";
        String m2Hint = CommandToolSupport.sandboxEscalationHint("mvn test", m2Denied, 1, workspace);
        assertTrue(m2Hint.contains("[SANDBOX_DENIED] resource=host-cache"), m2Hint);
        assertTrue(m2Hint.contains("mvn -o") && m2Hint.contains("-Dmaven.repo.local=.m2"), m2Hint);
        assertTrue(m2Hint.contains("unsandboxed=true"), m2Hint);

        String pnpmDenied =
            "[WARN] Issue while reading \"/Users/smt/.npmrc\". EPERM: operation not permitted, open '/Users/smt/.npmrc'";
        String pnpmHint = CommandToolSupport.sandboxEscalationHint("pnpm exec biome check .", pnpmDenied, 1, workspace);
        assertTrue(pnpmHint.contains("[SANDBOX_DENIED] resource=host-cache"), pnpmHint);
        assertTrue(pnpmHint.contains("--config.verify-deps-before-run=false") && pnpmHint.contains("node_modules/.bin"),
            pnpmHint);
        assertFalse(pnpmHint.contains("mvn -o"), "Node/pnpm 沙箱提示不得出现 Maven 建议: " + pnpmHint);

        String pyDenied = "PermissionError: [Errno 1] Operation not permitted: '/Users/smt/.cache/pip/http'";
        String pyHint = CommandToolSupport.sandboxEscalationHint("pip install -e .", pyDenied, 1, workspace);
        assertTrue(pyHint.contains("[SANDBOX_DENIED] resource=host-cache"), pyHint);
        assertTrue(pyHint.contains(".venv/bin/pytest") && pyHint.contains(".venv\\Scripts\\pytest.exe"), pyHint);
        assertFalse(pyHint.contains("mvn -o"), pyHint);

        String cargoDenied = "error: failed to create directory `/Users/smt/.cargo/registry`: Operation not permitted";
        String cargoHint = CommandToolSupport.sandboxEscalationHint("cargo test", cargoDenied, 101, workspace);
        assertTrue(cargoHint.contains("[SANDBOX_DENIED] resource=host-cache"), cargoHint);
        assertTrue(cargoHint.contains("cargo --offline"), cargoHint);
        assertFalse(cargoHint.contains("mvn -o"), cargoHint);

        String seatbeltOutside = "touch: /Users/smt/Desktop/outside.txt: Operation not permitted";
        String seatbeltHint = CommandToolSupport.sandboxEscalationHint(seatbeltOutside, 1, workspace);
        assertTrue(seatbeltHint.contains("[SANDBOX_DENIED] resource=seatbelt-path"), seatbeltHint);

        String psSetuidDenied = "sandbox-exec: execvp() of '/bin/ps' failed: Operation not permitted";
        assertTrue(CommandToolSupport.sandboxEscalationHint(psSetuidDenied, 71, workspace)
            .contains("[SANDBOX_DENIED] resource=seatbelt-path"));

        // sandbox_apply 由嵌套沙箱路径识别，且结构化分类标记为不可通过 unsandboxed 重试
        CommandToolSupport.SandboxDenial applyDenial = CommandToolSupport
            .classifySandboxDenial("sandbox-exec: sandbox_apply: Operation not permitted", 71, workspace);
        assertNotNull(applyDenial);
        assertEquals("sandbox-apply", applyDenial.resource());
        assertFalse(applyDenial.allowUnsandboxedRetry());

        // 普通命令失败（ps -p 999999、缺失命令、工作区内权限问题、sudo、编译失败、退出码 0）绝不误报为沙箱拒绝
        assertEquals("", CommandToolSupport.sandboxEscalationHint("  PID TTY           TIME CMD\n", 1, workspace));
        assertEquals("", CommandToolSupport.sandboxEscalationHint(
            "sandbox-exec: execvp() of 'ego-browser' failed: No such file or directory", 71, workspace));
        assertEquals("", CommandToolSupport
            .sandboxEscalationHint("cat: " + workspace.resolve("locked.txt") + ": Permission denied", 1, workspace));
        assertEquals("",
            CommandToolSupport.sandboxEscalationHint("sudo: /etc/sudoers: Operation not permitted", 1, workspace));
        assertEquals("", CommandToolSupport.sandboxEscalationHint(dockerDenied, 0, workspace));
    }

    @Test
    void sandboxDenialsIncludeActionableRerouteHintsForFrontendCacheAndOtherResources() {
        // 1) pnpm run tsc 撞 ~/.npmrc 或 .tsbuildinfo 时，立即给出 --incremental false 与 ./node_modules/.bin/tsc 换路提示
        String tsBuildInfoDenied =
            "error TS5033: Could not write file 'node_modules/.tmp/tsconfig.app.tsbuildinfo': EPERM: operation not permitted";
        String tscHint = CommandToolSupport.sandboxEscalationHint("pnpm run tsc", tsBuildInfoDenied, 2, workspace);
        assertTrue(tscHint.contains("[SANDBOX_DENIED] resource=host-cache"), tscHint);
        assertTrue(tscHint.contains("--incremental false")
            && tscHint.contains("./node_modules/.bin/tsc --noEmit --incremental false"), tscHint);
        assertTrue(tscHint.contains("提示：") && tscHint.contains("不要重复原命令"), tscHint);

        // 2) node_modules/.cache（含 Windows 风格路径）或 vite/jest/lint/build 写入被拒同样命中精准换路提示
        String viteCacheDenied = "EACCES: permission denied, mkdir 'C:\\repo\\web\\node_modules\\.cache\\vite'";
        String viteHint = CommandToolSupport.sandboxEscalationHint("npm run build", viteCacheDenied, 1, workspace);
        assertTrue(viteHint.contains("[SANDBOX_DENIED] resource=host-cache"), viteHint);
        assertTrue(viteHint.contains("--incremental false") && viteHint.contains("工作区内"), viteHint);

        String jestCacheDenied = "EPERM: operation not permitted, mkdir '/tmp/app/node_modules/.cache/jest'";
        String jestHint = CommandToolSupport.sandboxEscalationHint("npx jest", jestCacheDenied, 1, workspace);
        assertTrue(jestHint.contains("[SANDBOX_DENIED] resource=host-cache"), jestHint);
        assertTrue(jestHint.contains("--incremental false"), jestHint);

        String lintHint = CommandToolSupport.sandboxEscalationHint("pnpm run lint",
            "EPERM: operation not permitted, open '/Users/smt/.npmrc'", 1, workspace);
        assertTrue(lintHint.contains("[SANDBOX_DENIED] resource=host-cache"), lintHint);
        assertTrue(lintHint.contains("--incremental false"), lintHint);

        // 3) 非前端构建缓存（Cargo/Maven）与其他 SANDBOX_DENIED 资源（network/host-install/seatbelt-path/docker）附通用不原样重试提示
        String cargoBuildHint = CommandToolSupport.sandboxEscalationHint("cargo build",
            "error: failed to create directory `/Users/smt/.cargo/registry`: Operation not permitted", 101, workspace);
        assertTrue(cargoBuildHint.contains("[SANDBOX_DENIED] resource=host-cache"), cargoBuildHint);
        assertTrue(cargoBuildHint.contains("请改用替代参数或工作区内路径，切勿原样重试"), cargoBuildHint);
        assertFalse(cargoBuildHint.contains("--incremental false"), "非前端构建不应给出 tsc 参数建议: " + cargoBuildHint);

        String networkHint = CommandToolSupport.sandboxEscalationHint("curl https://example.com",
            "sandbox-exec: deny(1) network-outbound 93.184.216.34:443", 7, workspace);
        assertTrue(networkHint.contains("[SANDBOX_DENIED] resource=network"), networkHint);
        assertTrue(networkHint.contains("请改用替代参数或工作区内路径，切勿原样重试"), networkHint);

        String seatbeltHint = CommandToolSupport
            .sandboxEscalationHint("touch: /Users/smt/Desktop/outside.txt: Operation not permitted", 1, workspace);
        assertTrue(seatbeltHint.contains("请改用替代参数或工作区内路径，切勿原样重试"), seatbeltHint);

        assertTrue(CommandToolSupport.NESTED_SANDBOX_HINT.contains("请改用替代参数或工作区内路径，切勿原样重试"));
    }

    @Test
    void identifiesDevServerCommandsAndIncludesGuidanceAndOutputTailOnBackgrounding() throws Exception {
        assertTrue(RunCommandTool.isDevServerCommand("npm run start:dev"));
        assertTrue(RunCommandTool.isDevServerCommand("pnpm run dev:ui"));
        assertTrue(RunCommandTool.isDevServerCommand("npx vite --host"));
        assertTrue(RunCommandTool.isDevServerCommand("python3 -m uvicorn app.main:app --port 8000"));
        assertTrue(RunCommandTool.isDevServerCommand("./mvnw spring-boot:run"));
        assertTrue(RunCommandTool.isDevServerCommand("npx next dev -p 3000"));
        assertFalse(RunCommandTool.isDevServerCommand("mvn -q test"));
        assertFalse(RunCommandTool.isDevServerCommand("git status --porcelain"));

        Assumptions.assumeTrue(nodeRuns(), "需要 node 才能运行开发服务脚本");
        Files.writeString(workspace.resolve("server.js"),
            "console.log('DEV_SERVER_BOOT_LINE'); setTimeout(() => {}, 30000);\n");
        Path dataDir = Files.createDirectories(workspace.resolve(".test-cmd-data"));
        try (CommandTaskManager tasks = new CommandTaskManager(dataDir, JsonMapper.builder().build())) {
            RunCommandTool tool = new RunCommandTool(new PathValidator(workspace), tasks, "sess_dev_hint")
                .withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);
            tool.backgroundTestGraceMs = 1_500L;
            String out = tool.execute(Map.of("command", "node server.js", "background", true));
            assertTrue(out.contains("DEV_SERVER_BOOT_LINE"), "后台常驻开发服务应返回已捕获输出尾部: " + out);
            assertTrue(out.contains("manage_service(action=\"start\""), "应提示优先使用 manage_service: " + out);
        }
    }

    @Test
    void runsInExtraRootWhenWorkdirIsAbsolute() throws IOException {
        Assumptions.assumeTrue(nodeRuns(), "需要 node 才能读出命令真实工作目录");
        Path extra = Files.createDirectory(workspace.resolveSibling("extra-" + UUID.randomUUID()));
        try {
            String result = new RunCommandTool(new PathValidator(workspace, List.of(extra)))
                .execute(Map.of("command", "node -e \"console.log(process.cwd())\"", "workdir", extra.toString()));

            assertFalse(result.startsWith("ERROR"), result);
            assertTrue(result.lines().anyMatch(line -> isSameDirectory(line.strip(), extra)), result);
        } finally {
            Files.deleteIfExists(extra);
        }
    }

    /** 输出的每一行都试一次：只有命令自己打印的工作目录那行能对上，短名和长名都算对上。 */
    private static boolean isSameDirectory(String line, Path expected) {
        if (line.isBlank()) {
            return false;
        }
        try {
            return Files.isSameFile(Path.of(line), expected);
        } catch (InvalidPathException | IOException e) {
            return false;
        }
    }

    private static boolean nodeRuns() {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Test
    void synchronousOutputIsBoundedAndDrained() throws IOException {
        Path source = workspace.resolve("Burst.java");
        Files.writeString(source, """
            public class Burst {
                public static void main(String[] args) {
                    byte[] block = new byte[8192];
                    java.util.Arrays.fill(block, (byte)'x');
                    for (int i = 0; i < 160; i++) {
                        System.out.write(block, 0, block.length);
                    }
                    System.out.flush();
                }
            }
            """);
        String javaBin = Path
            .of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java")
            .toString();
        String previous = System.getProperty("pilot.os.sandbox");
        System.setProperty("pilot.os.sandbox", "false");
        try {
            String result = tool().execute(Map.of("command", "\"" + javaBin + "\" Burst.java", "timeoutSeconds", 60));
            assertTrue(result.contains("同步执行上限"), result);
            assertTrue(result.contains("退出码: 0"), result);
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.os.sandbox");
            } else {
                System.setProperty("pilot.os.sandbox", previous);
            }
        }
    }

    @Test
    void timeoutDestroysDescendantProcessTree() throws Exception {
        Path pidFile = workspace.resolve("grandchild.pid");
        Path source = workspace.resolve("SpawnTree.java");
        String javaBin = Path
            .of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java")
            .toString();
        Files.writeString(source, """
            import java.nio.file.*;
            public class SpawnTree {
                public static void main(String[] args) throws Exception {
                    if (args.length > 0 && "child".equals(args[0])) {
                        Thread.sleep(60_000L);
                        return;
                    }
                    Process child = new ProcessBuilder(args[0], args[1], "child").start();
                    Files.writeString(Path.of(args[2]), Long.toString(child.pid()));
                    Thread.sleep(60_000L);
                }
            }
            """);
        String previous = System.getProperty("pilot.os.sandbox");
        System.setProperty("pilot.os.sandbox", "false");
        try {
            String command = "\"" + javaBin + "\" SpawnTree.java \"" + javaBin + "\" SpawnTree.java grandchild.pid";
            String result = tool().execute(Map.of("command", command, "timeoutSeconds", 3));
            assertTrue(result.contains("超时") || result.contains("退出码: -1"), result);
            assertTrue(Files.isRegularFile(pidFile), "父进程应在超时前已拉起子进程并写出 grandchild.pid");
            long childPid = Long.parseLong(Files.readString(pidFile).strip());
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < deadline
                && ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false)) {
                Thread.sleep(50L);
            }
            assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false),
                "超时终止主进程时必须一并清理子孙进程，残留 PID=" + childPid);
        } finally {
            if (previous == null) {
                System.clearProperty("pilot.os.sandbox");
            } else {
                System.setProperty("pilot.os.sandbox", previous);
            }
        }
    }

    @Test
    void recognizesSandboxRunnerFailuresApartFromCommandFailures() {
        String runnerFailure = "隔离：Windows 受限令牌（写入已限制）\n命令: mvn -v\n退出码: 127\n输出:\n"
            + "pilot-sandbox: cannot grant write access to the workspace\n";

        assertTrue(RunCommandTool.sandboxRunnerFailed(runnerFailure));
        assertFalse(RunCommandTool.sandboxRunnerFailed(runnerFailure.replace("退出码: 127", "退出码: 1")));
        assertFalse(RunCommandTool.sandboxRunnerFailed(runnerFailure.replace("pilot-sandbox:", "maven:")));
        assertFalse(RunCommandTool.sandboxRunnerFailed(null));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void sandboxModeDecidesWhetherTheToolMayWriteTheWorkspace() throws Exception {
        Assumptions.assumeTrue(OsSandbox.windowsRunnerPresent(), "未找到 Windows 沙箱运行器");
        String previousSmoke = System.setProperty("pilot.windows.sandbox.smoke", "false");
        try {
            Path blocked = workspace.resolve("read-only-blocked.txt");
            String readOnly = new RunCommandTool(new PathValidator(workspace))
                .withSandboxMode(() -> SandboxMode.READ_ONLY).execute(Map.of("command", "cmd /c echo x>" + blocked));
            assertFalse(Files.exists(blocked), readOnly);
            assertTrue(readOnly.contains("只读") || readOnly.contains("Access is denied") || readOnly.contains("退出码: 1"),
                readOnly);

            Path allowed = workspace.resolve("workspace-write-allowed.txt");
            String writable =
                new RunCommandTool(new PathValidator(workspace)).withSandboxMode(() -> SandboxMode.WORKSPACE_WRITE)
                    .execute(Map.of("command", "cmd /c echo ok>" + allowed));
            assertTrue(Files.exists(allowed), writable);
        } finally {
            if (previousSmoke == null) {
                System.clearProperty("pilot.windows.sandbox.smoke");
            } else {
                System.setProperty("pilot.windows.sandbox.smoke", previousSmoke);
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void environmentAssignmentIsNotResolvedAsAnExecutable() {
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));

        String result =
            tool.execute(Map.of("command", "$env:APP_TEMP_DIR=E:\\Pilot\\.pilot\\tmp\\script-run; echo ok"));

        assertFalse(result.contains("Illegal char"), result);
        assertTrue(result.contains("ok"), result);
        assertTrue(tool.execute(Map.of("command", "$env:PILOT_OS_SANDBOX='false'; echo ok")).startsWith("ERROR:"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void powershellFilesystemBuiltinDoesNotNeedAHostExecutable() {
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace));

        String result = tool.execute(Map.of("command", "mkdir -Force .pilot\\tmp\\script-run"));

        assertTrue(Files.isDirectory(workspace.resolve(".pilot/tmp/script-run")), result);
    }

    @Test
    void executorAwaitPreservesInterruptFlagAndCancelsPendingOutput() {
        AtomicBoolean closed = new AtomicBoolean(false);
        CompletableFuture<RunCommandExecutor.CapturedOutput> pending = new CompletableFuture<>();
        Process stub = new Process() {
            @Override
            public OutputStream getOutputStream() {
                return new ByteArrayOutputStream();
            }

            @Override
            public InputStream getInputStream() {
                return new ByteArrayInputStream(new byte[0]) {
                    @Override
                    public void close() throws IOException {
                        closed.set(true);
                        super.close();
                    }
                };
            }

            @Override
            public InputStream getErrorStream() {
                return InputStream.nullInputStream();
            }

            @Override
            public int waitFor() {
                return 0;
            }

            @Override
            public int exitValue() {
                return 0;
            }

            @Override
            public void destroy() {
            }
        };

        Thread.currentThread().interrupt();
        try {
            RunCommandExecutor.CapturedOutput captured = RunCommandExecutor.await(pending, stub);
            assertTrue(Thread.currentThread().isInterrupted(), "await 捕获 InterruptedException 后必须恢复线程中断位");
            assertTrue(closed.get(), "中断收尾必须关闭子进程输出流");
            assertTrue(pending.isCancelled(), "中断收尾必须取消未完成的输出读取任务");
            assertEquals(0, captured.getBytes().length);
            assertFalse(captured.isTruncated());
        } finally {
            Thread.interrupted();
        }
    }

    private RunCommandTool tool() {
        return new RunCommandTool(new PathValidator(workspace));
    }
}
