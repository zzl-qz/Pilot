package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.message.ToolCall;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.ReadTracker;
import com.pilot.core.workspace.PathValidator;

/** run_command 的按命令判定：只读放行、审批、拒绝，以及串联命令的执行语义。 */
class RunCommandPolicyTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path workspace;

    @TempDir
    Path outside;

    private RunCommandTool tool;

    @BeforeEach
    void setUp() {
        tool = new RunCommandTool(new PathValidator(workspace));
    }

    private boolean readOnly(String command) {
        return tool.readOnly(Map.of("command", command));
    }

    @Test
    void inspectionCommandsAreReadOnly() {
        for (String command : new String[] {"ls -la", "cat README.md", "rg foo src", "git status --porcelain",
            "git diff --stat | head -20", "git log -5 --oneline", "node --version", "mvn -v", "find . -name '*.java'",
            "wc -l a.txt && echo done", "curl -sS -i http://localhost:3000/health", "git branch --list",
            "git remote -v", "grep -rn \"/api\" src"}) {
            assertTrue(readOnly(command), command);
        }
    }

    @Test
    void commandsWithSideEffectsAreNotReadOnly() {
        for (String command : new String[] {"mvn -q test", "npm test", "node app.js", "python3 -c print(1)",
            "git add .", "git commit -m x", "git branch feature", "git remote add o url", "mkdir build", "cp a b",
            "curl -X POST -d x http://localhost:3000/a", "git diff --output=out.patch", "ls && mvn test"}) {
            assertFalse(readOnly(command), command);
        }
    }

    /** 必然失败的命令不该让用户先点一次审批再看到报错。 */
    @Test
    void invalidCommandsPassThroughToReportTheirError() {
        assertTrue(readOnly("rm -rf /"));
        String rm = tool.execute(Map.of("command", "rm -rf /"));
        assertTrue(rm.startsWith("ERROR: ") && rm.contains("工作区外"), rm);
    }

    @Test
    void permissionGateUsesThePerCallClassification() {
        Map<String, Object> inspect = Map.of("command", "git status");
        Map<String, Object> build = Map.of("command", "mvn test");
        for (PermissionMode mode : new PermissionMode[] {PermissionMode.READ_ONLY, PermissionMode.ASK}) {
            PolicyPermissionGate gate = new PolicyPermissionGate(mode);
            assertEquals(PermissionDecision.ALLOW,
                gate.check(new ToolCall("1", "run_command", inspect), tool).decision(), mode.name());
        }
        assertEquals(PermissionDecision.DENY, new PolicyPermissionGate(PermissionMode.READ_ONLY)
            .check(new ToolCall("2", "run_command", build), tool).decision());
        assertEquals(PermissionDecision.ASK, new PolicyPermissionGate(PermissionMode.ASK)
            .check(new ToolCall("3", "run_command", build), tool).decision());
        assertEquals(PermissionDecision.ASK, new PolicyPermissionGate(PermissionMode.AUTO_EDIT)
            .check(new ToolCall("4", "run_command", build), tool).decision());
    }

    @Test
    void fileCommandsCannotLeaveTheWorkspace() {
        for (String command : new String[] {"cat /etc/passwd", "cat ../secret.txt", "head -n 5 /etc/hosts",
            "cp a.txt /tmp/a.txt", "cp --target-directory=/tmp a.txt", "rg -f /etc/passwd src", "ls -t/etc"}) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: ") && result.contains("工作区内"), command + " -> " + result);
        }
    }

    @Test
    void searchPatternIsNotTreatedAsAPath() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("routes.txt"), "GET /api/users\nGET /health\n");

        String result = tool.execute(Map.of("command", "grep -n /api/users routes.txt"));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("1:GET /api/users"), result);
        assertTrue(tool.execute(Map.of("command", "grep -n -e /api/users routes.txt")).contains("退出码: 0"));
    }

    @Test
    void relativeSymlinksCannotEscapeTheWorkspace() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(outside.resolve("secret.txt"), "secret");
        Files.writeString(workspace.resolve("local.txt"), "local");
        Files.createSymbolicLink(workspace.resolve("external"), outside);

        for (String command : new String[] {"cat external/secret.txt", "cp local.txt external/new.txt"}) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: ") && result.contains("工作区内"), command + " -> " + result);
        }
        assertFalse(Files.exists(outside.resolve("new.txt")));
    }

    @Test
    void safeEnvPrefixRunsAndDangerousPrefixIsRejected() {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(CommandRuntimeEnvironment.resolveOnPath("node", System.getenv("PATH"), WINDOWS) != null);

        String result = tool.execute(Map.of("command", "NODE_ENV=from-prefix node -p process.env.NODE_ENV"));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains("from-prefix"), result);
        String devPrefix = tool.execute(Map.of("command",
            "PORT=3001 DEBUG=app:* RUST_LOG=debug PYTHONPATH=src NODE_OPTIONS=--max-old-space-size=4096 MAVEN_OPTS=-Xmx2g GRADLE_OPTS=-Xmx1g GIT_PAGER=cat CARGO_HOME=.cargo MAKEFLAGS=-j4 SPRING_PROFILES_ACTIVE=test node -p \"[process.env.PORT,process.env.DEBUG,process.env.RUST_LOG,process.env.PYTHONPATH,process.env.NODE_OPTIONS,process.env.MAVEN_OPTS,process.env.GRADLE_OPTS,process.env.GIT_PAGER,process.env.CARGO_HOME,process.env.MAKEFLAGS,process.env.SPRING_PROFILES_ACTIVE].join(',')\""));
        assertTrue(devPrefix.contains("退出码: 0"), devPrefix);
        assertTrue(
            devPrefix.contains("3001,app:*,debug,src,--max-old-space-size=4096,-Xmx2g,-Xmx1g,cat,.cargo,-j4,test"),
            devPrefix);
        assertTrue(tool.execute(Map.of("command", "LD_PRELOAD=/bad.so ls")).contains("LD_PRELOAD"));
        assertTrue(tool.execute(Map.of("command", "DYLD_INSERT_LIBRARIES=/bad.dylib ls")).contains("DYLD_"));
        assertTrue(tool.execute(Map.of("command", "PATH=/tmp ls")).contains("PATH"));
        assertTrue(tool.execute(Map.of("command", "BASH_ENV=/tmp/x.sh ls")).contains("BASH_ENV"));
        assertTrue(tool.execute(Map.of("command", "ENV=/tmp/x.sh ls")).contains("ENV"));
        assertTrue(tool.execute(Map.of("command", "IFS=; ls")).contains("IFS"));
        assertTrue(tool.execute(Map.of("command", "PILOT_LOCAL_TOKEN=fake ls")).contains("PILOT_LOCAL_TOKEN"));
        assertTrue(tool.execute(Map.of("command", "sudo ls")).contains("提权"));
    }

    @Test
    void workspaceRedirectWritesAndOutsideRedirectIsRejected() throws Exception {
        Assumptions.assumeFalse(WINDOWS);

        String inside = tool.execute(Map.of("command", "echo hello > note.txt"));
        assertTrue(inside.contains("退出码: 0"), inside);
        assertTrue(Files.readString(workspace.resolve("note.txt")).contains("hello"));

        String outsideFile = outside.resolve("nope.txt").toString().replace("\"", "");
        String outsideResult = tool.execute(Map.of("command", "echo hi > \"" + outsideFile + "\""));
        assertTrue(outsideResult.contains("工作区内"), outsideResult);
        assertFalse(Files.exists(outside.resolve("nope.txt")));

        String nullRedirect = tool.execute(Map.of("command", "echo discarded > /dev/null 2>&1"));
        assertTrue(nullRedirect.contains("退出码: 0"), nullRedirect);
        assertFalse(nullRedirect.substring(nullRedirect.indexOf("输出:")).contains("discarded"), nullRedirect);
        assertTrue(RunCommandTool.isNullDeviceRedirect("/dev/null"));
        assertTrue(RunCommandTool.isNullDeviceRedirect("NUL"));
        assertTrue(RunCommandTool.isNullDeviceRedirect("$null"));
        assertFalse(RunCommandTool.isNullDeviceRedirect("/tmp/null"));
    }

    @Test
    void deletingOutsideTheWorkspaceIsRejected() {
        String result = tool.execute(Map.of("command", "rm \"" + outside.resolve("secret.txt") + "\""));

        assertTrue(result.contains("工作区外"), result);
        assertFalse(result.contains("白名单"), result);
    }

    @Test
    void repeatedReadOnlyCommandIsNotRunAgain() {
        Assumptions.assumeFalse(WINDOWS);
        String first = tool.execute(Map.of("command", "echo same"));
        assertTrue(first.contains("退出码: 0"), first);

        String second = tool.execute(Map.of("command", "echo same"));

        assertTrue(second.contains("未再执行"), second);
        assertFalse(second.contains("退出码"));
    }

    @Test
    void deletingInsideTheWorkspaceRuns() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("gone.txt"), "x");

        String result = tool.execute(Map.of("command", "rm gone.txt"));

        assertTrue(result.contains("退出码: 0"), result);
        assertFalse(Files.exists(workspace.resolve("gone.txt")));
    }

    @Test
    void dangerousFlagsAreRejected() {
        for (String command : new String[] {"find . -exec cat {} ;", "find . -delete", "rg --pre cat foo",
            "sort -o out.txt a.txt", "tree -o out.txt", "uniq in.txt out.txt"}) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: "), command + " -> " + result);
        }
        assertTrue(tool.confirm(Map.of("command", "npm publish")));
        assertTrue(tool.confirm(Map.of("command", "npm install -g typescript")));
    }

    @Test
    void blocksSortTreeFindAndInterpreterInspectionFlagBypasses() {
        for (String command : new String[] {"sort -oout.txt input.txt", "sort -uoout.txt input.txt",
            "sort -roout.txt input.txt", "tree -aoout.txt", "find -L /etc -name passwd", "jq . /etc/passwd",
            "jq -f /etc/passwd data.json", "git -C /etc status", "BASH_ENV=/tmp/evil.sh ls",
            "LD_LIBRARY_PATH=/tmp ls"}) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: "), command + " -> " + result);
        }
        for (String command : new String[] {"sh help", "bash --version", "python3 help", "node help",
            "./evil.sh --version", "./node --version", "./mvnw --version", "git -c core.fsmonitor=evil status"}) {
            assertFalse(readOnly(command), command);
        }
        assertTrue(readOnly("git --version"));
        assertTrue(readOnly("node --version"));
        assertTrue(readOnly("python3 --help"));
        for (String command : new String[] {"pytest --version", "python3 -V", "python3 -m pytest --version",
            "python3 -m pip --version", "python3 -m pip list", "python3 -m site", "pip list", "pip show click",
            "uv pip list", "uv python list", "pnpm list --depth 0", "npm ls", "command -v python3", "where python",
            "printenv", "env"}) {
            assertTrue(readOnly(command), "安全只读诊断命令应放行: " + command);
        }
        for (String command : new String[] {"python3 -c \"print(1)\"", "pip install click", "python3 -m pip install x",
            "command mkdir sub", "env FOO=1 mkdir sub", "./.venv/bin/pytest --version", "uv run pytest"}) {
            assertFalse(readOnly(command), "可执行任意脚本或修改工作区的命令不得判为只读: " + command);
        }
    }

    @Test
    void curlOnlyReachesLoopbackAndAllowsSafeWorkspaceOrTempFiles() {
        for (String command : new String[] {"curl https://example.com", "curl -o /etc/out.html http://localhost:3000",
            "curl -o ../escape.html http://localhost:3000", "curl -o .git/config http://localhost:3000",
            "curl -o .env http://localhost:3000", "curl -o /tmp/evil.sh http://127.0.0.1:8080/health",
            "curl --output /tmp/evil.sh http://127.0.0.1:8080/", "curl --output=/tmp/evil.sh http://127.0.0.1:8080/",
            "curl -o/tmp/evil.sh http://127.0.0.1:8080/", "curl -o /dev/null/../tmp/evil.sh http://127.0.0.1:8080/",
            "curl -d @/etc/passwd http://localhost:3000", "curl -d @.env http://localhost:3000",
            "curl -F file=@/etc/passwd http://localhost:3000", "curl -F file=@~/.ssh/id_rsa http://localhost:3000",
            "curl -x http://proxy http://localhost:3000", "curl", "curl http://user:pw@localhost:3000",
            "curl http://127.0.0.1.evil.com/"}) {
            String result = tool.execute(Map.of("command", command));
            assertTrue(result.startsWith("ERROR: curl"), command + " -> " + result);
        }
        PathValidator validator = new PathValidator(workspace);
        assertEquals(null, CommandPolicy.curl(List.of("curl", "-sS", "localhost:8080/health")));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "http://[::1]:8080/")));
        assertEquals(null, CommandPolicy
            .curl(List.of("curl", "-sS", "-o", "/dev/null", "-w", "%{http_code}", "http://127.0.0.1:8080/health")));
        assertEquals(null,
            CommandPolicy.curl(List.of("curl", "--output", "/dev/null", "http://127.0.0.1:8080/health")));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "-o", "NUL", "http://127.0.0.1:8080/health")));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "--output=nul", "http://127.0.0.1:8080/health")));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "-u", "admin:devpass", "http://localhost:8080/api/me"),
            workspace, validator));
        assertEquals(null, CommandPolicy
            .curl(List.of("curl", "-F", "file=@fixture.json", "http://127.0.0.1:8080/upload"), workspace, validator));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "-d", "@payload.json", "http://127.0.0.1:8080/api"),
            workspace, validator));
        assertEquals(null, CommandPolicy.curl(List.of("curl", "-o", "response.json", "http://127.0.0.1:8080/api"),
            workspace, validator));
        assertTrue(readOnly("curl -sS -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/health"));
        assertTrue(readOnly("curl -sS -o NUL http://127.0.0.1:8080/health"));
        assertTrue(readOnly("curl -sS -u admin:devpass http://127.0.0.1:8080/api/me"));
        assertFalse(readOnly("curl -sS -o response.json http://127.0.0.1:8080/api"));
        assertFalse(readOnly("curl -sS -F file=@fixture.json http://127.0.0.1:8080/upload"));
        assertFalse(readOnly("curl -sS -d @payload.json http://127.0.0.1:8080/api"));
    }

    @Test
    void leadingCdBecomesWorkdirInsideTheWorkspace() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Path child = Files.createDirectory(workspace.resolve("web"));

        String result = tool.execute(Map.of("command", "cd web && node -p process.cwd()"));

        assertTrue(result.contains("退出码: 0"), result);
        assertTrue(result.contains(child.toRealPath().toString()), result);
        assertTrue(tool.execute(Map.of("command", "cd ../.. && ls")).startsWith("ERROR: cd 目标无效"));
        assertTrue(tool.execute(Map.of("command", "cd web")).startsWith("ERROR: cd 只能写成"));
    }

    @Test
    void chainedCommandsRunSequentiallyWithPipesAndConnectors() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\nthree\n");

        String piped = tool.execute(Map.of("command", "cat a.txt | head -2"));
        assertTrue(piped.contains("退出码: 0"), piped);
        assertTrue(piped.contains("one\ntwo") && !piped.contains("three"), piped);

        String and = tool.execute(Map.of("command", "ls a.txt && echo after"));
        assertTrue(and.contains("after"), and);

        String stops = tool.execute(Map.of("command", "ls missing-file && echo after"));
        assertFalse(stops.substring(stops.indexOf("输出:")).contains("after"), stops);

        String fallback = tool.execute(Map.of("command", "ls missing-file 2>&1 || echo fallback"));
        assertTrue(fallback.contains("fallback"), fallback);
    }

    @Test
    void chainedArgumentsAppearExactlyOnceIncludingTailAndQuotedWords() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("a.txt"), "one\ntwo\nthree\n");
        String piped = tool.execute(Map.of("command", "cat a.txt | tail -n 2"));
        assertTrue(piped.contains("退出码: 0"), piped);
        assertEquals("two\nthree", chainedOutputBody(piped));
        String sequence = tool.execute(Map.of("command", "echo 'a b' && echo 'c;d'"));
        assertEquals("a b\nc;d", chainedOutputBody(sequence));
    }

    private static String chainedOutputBody(String text) {
        String tail = text.substring(text.indexOf("输出:\n") + "输出:\n".length());
        assertTrue(tail.endsWith("\nShell: /bin/sh"), text);
        return tail.substring(0, tail.length() - "\nShell: /bin/sh".length());
    }

    @Test
    void chainedWordsAreNeverExpandedByTheShell() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("a.txt"), "x");

        // 真实 Bash 沙箱下：单引号字面量与注入字符串永不被解释执行，同时合法 glob（*.txt）真实展开
        String astResult = tool.execute(Map.of("command", "echo '$HOME' *.txt && echo '; touch pwned'"));
        assertTrue(astResult.contains("$HOME a.txt"), astResult);
        assertTrue(astResult.contains("; touch pwned"), astResult);
        assertFalse(Files.exists(workspace.resolve("pwned")));

        // Tier 4 纯 Java 回退模式下：所有词均重新加单引号，连 glob 也不展开
        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            String fallback =
                tool.execute(Map.of("command", "echo '$HOME' \"$(whoami)\" *.txt && echo '; touch pwned'"));
            assertTrue(fallback.contains("$HOME $(whoami) *.txt"), fallback);
            assertTrue(fallback.contains("; touch pwned"), fallback);
            assertFalse(Files.exists(workspace.resolve("pwned")));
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
    void readOnlyCommandsDoNotReportWorkspaceChanges() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Files.writeString(workspace.resolve("a.txt"), "x");
        ToolResult result = tool.executeResult(Map.of("command", "cat a.txt"));

        assertTrue(result.changedPaths().isEmpty());
        assertTrue(result.text().contains("退出码: 0"), result.text());
    }

    @Test
    void liveProbesAreNotCached() {
        assertFalse(RunCommandTool.cachesReadOnlyCommand("curl -sS http://localhost:5185/"));
        assertFalse(RunCommandTool.cachesReadOnlyCommand("lsof -nP -iTCP:5185"));
        assertFalse(RunCommandTool.cachesReadOnlyCommand("ps aux"));
        assertTrue(RunCommandTool.cachesReadOnlyCommand("git status --porcelain"));
    }

    @Test
    void workspaceWriteInvalidatesTheReadOnlyCommandCache() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        ReadTracker tracker = new ReadTracker();
        RunCommandTool cached = new RunCommandTool(new PathValidator(workspace)).withReads(tracker);

        String first = cached.execute(Map.of("command", "echo same"));
        assertTrue(first.contains("退出码: 0"), first);
        Files.writeString(workspace.resolve("note.txt"), "changed");
        tracker.observed(workspace.resolve("note.txt"));
        String again = cached.execute(Map.of("command", "echo same"));

        assertTrue(again.contains("退出码: 0"), again);
        assertFalse(again.contains("未再执行"));
    }

    @Test
    void readOnlyCommandCacheExpires() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        tool.readOnlyCacheTtlMs = -1L;

        String first = tool.execute(Map.of("command", "echo same"));
        String second = tool.execute(Map.of("command", "echo same"));

        assertTrue(first.contains("退出码: 0"), first);
        assertTrue(second.contains("退出码: 0"), second);
        assertFalse(second.contains("未再执行"));
    }

    @Test
    void catOfFullyDeliveredFileIsDedupedButPartialOrPostCompactReadIsAllowed() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        ReadTracker tracker = new ReadTracker();
        PathValidator validator = new PathValidator(workspace);
        ReadFileTool reader = new ReadFileTool(validator, tracker);
        RunCommandTool command = new RunCommandTool(validator).withReads(tracker);
        Files.writeString(workspace.resolve("App.java"), "one\ntwo\nthree\nfour\n");

        // 仅读了前 2 行时，不应拦截命令行查看剩余内容
        reader.execute(Map.of("path", "App.java", "start_line", 1, "line_count", 2));
        String partial = command.execute(Map.of("command", "cat App.java"));
        assertTrue(partial.contains("退出码: 0"), partial);

        // 完整交付后，重复 cat 被提示复用已交付内容
        reader.execute(Map.of("path", "App.java", "start_line", 3, "line_count", 2));
        String dumped = command.execute(Map.of("command", "cat -n App.java | sed -n '1,4p'"));
        assertTrue(dumped.contains("未变化"), dumped);
        assertTrue(dumped.contains("1-4"), dumped);
        assertFalse(dumped.contains("退出码"));

        // 上下文压缩失效视图后，重新允许读取
        tracker.invalidateDeliveredViews();
        String afterCompact = command.execute(Map.of("command", "cat -n App.java | sed -n '1,4p'"));
        assertTrue(afterCompact.contains("退出码: 0"), afterCompact);
    }

    @Test
    void distinctGitHistoryCommandsAreNotBlockedByHardCapWhileIdenticalCommandStillDedups() {
        Assumptions.assumeFalse(WINDOWS);
        String fifth = "";
        for (int i = 1; i <= 5; i++) {
            fifth = tool.execute(Map.of("command", "git log --oneline -" + i));
        }
        assertFalse(fifth.contains("提交历史已经看过"), fifth);
        assertFalse(fifth.startsWith("与上次相同，未再执行"), fifth);

        // 相同只读命令在 TTL 内仍走缓存去重（非 git 仓库返回非 0 退出码不缓存，用 echo 锁定）
        String first = tool.execute(Map.of("command", "echo git-cache-check"));
        String second = tool.execute(Map.of("command", "echo git-cache-check"));
        assertTrue(first.contains("退出码: 0"), first);
        assertTrue(second.startsWith("与上次相同，未再执行"), second);
    }

    @Test
    void longMavenTestCommandPreservesTrailingGoalForVerificationClassification() {
        String longCmd =
            "mvnw -q -pl pilot-server -Dtest=AgentPropertiesBindingTest,AgentPropertiesTest -Dsurefire.failIfNoSpecifiedTests=false test";
        String summary = CommandToolSupport.summarizeCommand(longCmd) + " → exit 0";
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(summary), summary);

        String hugeCmd = "mvnw -q -pl pilot-server -Dtest=" + "VeryLongTestClassName,".repeat(15)
            + "AgentPropertiesBindingTest -Dsurefire.failIfNoSpecifiedTests=false test";
        String hugeSummary = CommandToolSupport.summarizeCommand(hugeCmd) + " → exit 0";
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(hugeSummary), hugeSummary);
    }

    @Test
    void gitNoIndexIsNeitherReadOnlyNorAllowedToReadOutsideWorkspace() {
        assertFalse(tool.readOnly(Map.of("command", "git diff --no-index a.txt b.txt")));
        assertFalse(tool.readOnly(Map.of("command", "git grep --no-index pattern a.txt")));

        String diffOut = tool.execute(Map.of("command", "git diff --no-index /dev/null /etc/passwd"));
        assertTrue(diffOut.startsWith("ERROR:") && diffOut.contains("--no-index"), diffOut);

        String homeOut = tool.execute(Map.of("command", "git diff --no-index /dev/null ~/.ssh/id_rsa"));
        assertTrue(homeOut.startsWith("ERROR:") && homeOut.contains("--no-index"), homeOut);

        String grepOut = tool.execute(Map.of("command", "git grep --no-index root /etc/passwd"));
        assertTrue(grepOut.startsWith("ERROR:") && grepOut.contains("--no-index"), grepOut);
    }

    @Test
    void curlRejectsRedirectFlagAndProtectedLocalPorts() {
        String redirectOut = tool.execute(Map.of("command", "curl -sL http://127.0.0.1:8080/health"));
        assertTrue(redirectOut.startsWith("ERROR:") && redirectOut.contains("curl"), redirectOut);

        OsSandbox.protectLocalPort(59991);
        try {
            String controlOut = tool.execute(Map.of("command", "curl -s http://127.0.0.1:59991/api/settings"));
            assertTrue(controlOut.startsWith("ERROR:") && controlOut.contains("59991"), controlOut);
        } finally {
            OsSandbox.unprotectLocalPort(59991);
        }
    }

    @Test
    void loopbackCurlAllowsCookieJarsHeadersAndCommonFlagsWhileBlockingEscapesAndSsrf() throws Exception {
        PathValidator validator = new PathValidator(workspace);
        String tempCookie = Path.of(System.getProperty("java.io.tmpdir"), "pilot-test-cookies.txt").toString();

        // 回环 cookie jar、header dump、--data-urlencode 与常见选项均通过静态校验
        List<List<String>> allowed =
            List.of(List.of("curl", "-sS", "-c", tempCookie, "-b", tempCookie, "http://127.0.0.1:9090/api/auth/status"),
                List.of("curl", "-sS", "-c", "cookies.txt", "-b", "cookies.txt",
                    "http://localhost:9090/api/auth/login"),
                List.of("curl", "-sS", "-b", "JSESSIONID=abc123", "http://127.0.0.1:9090/api/me"),
                List.of("curl", "-sS", "-D", "-", "http://127.0.0.1:9090/api/auth/status"),
                List.of("curl", "-sS", "-D", "/dev/null", "http://127.0.0.1:9090/api/auth/status"),
                List.of("curl", "-sS", "-D", tempCookie, "http://[::1]:9090/api/auth/status"),
                List.of("curl", "-sSkG", "--max-time=5", "--data-urlencode", "email=user@example.com",
                    "http://127.0.0.1:9090/api/search"),
                List.of("curl", "-sSg", "-XPOST", "-H", "Content-Type: application/json", "-d", "{\"ok\":true}",
                    "http://127.0.0.1:9090/api/items?filter[status]=active"));
        for (List<String> tokens : allowed) {
            assertEquals(null, CommandPolicy.curl(tokens, workspace, validator), String.join(" ", tokens));
        }

        // 只读判定：-b 读 cookie / -D - 打到 stdout 算只读；-c 写 cookie jar / -D 写文件 / -XPOST 不算只读
        assertTrue(readOnly("curl -sS -b \"JSESSIONID=abc123\" http://127.0.0.1:9090/api/me"));
        assertTrue(readOnly("curl -sS -D - http://127.0.0.1:9090/api/auth/status"));
        assertFalse(readOnly("curl -sS -c cookies.txt -b cookies.txt http://127.0.0.1:9090/api/auth/status"));
        assertFalse(readOnly("curl -sS -D headers.txt http://127.0.0.1:9090/api/auth/status"));
        assertFalse(readOnly("curl -sS -XPOST http://127.0.0.1:9090/api/auth/logout"));

        // 越界路径、敏感文件、重定向 SSRF、代理、@文件读取与外网地址均必须硬拒绝
        List<String> blocked = List.of("curl -sS -c /etc/pwn http://127.0.0.1:9090/api",
            "curl -sS -b /etc/passwd http://127.0.0.1:9090/api", "curl -sS -D /etc/hosts http://127.0.0.1:9090/api",
            "curl -sS -c ~/.ssh/authorized_keys http://127.0.0.1:9090/api",
            "curl -sS -b .env http://127.0.0.1:9090/api", "curl -sS -c .git/config http://127.0.0.1:9090/api",
            "curl -sS -c ../outside.txt http://127.0.0.1:9090/api",
            "curl -sS -c /tmp/../etc/passwd http://127.0.0.1:9090/api",
            "curl -sS --data-urlencode @/etc/passwd http://127.0.0.1:9090/api",
            "curl -sS --data-urlencode field@/etc/passwd http://127.0.0.1:9090/api",
            "curl -sS -H @/etc/passwd http://127.0.0.1:9090/api", "curl -sS -w @/etc/passwd http://127.0.0.1:9090/api",
            "curl -sSL http://127.0.0.1:9090/api", "curl --proxy http://127.0.0.1:8888 http://127.0.0.1:9090/api",
            "curl -sS -c cookies.txt https://example.com/api");
        for (String cmd : blocked) {
            String result = tool.execute(Map.of("command", cmd));
            assertTrue(result.startsWith("ERROR: curl"), cmd + " -> " + result);
        }

        if (!WINDOWS) {
            assertEquals(null, CommandPolicy.curl(List.of("curl", "-sS", "-c", "/tmp/cookies", "-b", "/tmp/cookies",
                "http://127.0.0.1:9090/api/auth/status"), workspace, validator));
            assertEquals(null, CommandPolicy.curl(
                List.of("curl", "-sS", "-o", "/tmp/rover-admin-status.json", "http://127.0.0.1:9090/api/auth/status"),
                workspace, validator));
            assertFalse(readOnly("curl -sS -o /tmp/rover-admin-status.json http://127.0.0.1:9090/api/auth/status"));
            assertTrue(tool.execute(Map.of("command", "curl -sS -o /tmp/.env http://127.0.0.1:9090/api"))
                .startsWith("ERROR: curl"));
            assertTrue(tool.execute(Map.of("command", "curl -sS -o /tmp/out.json https://example.com/api"))
                .startsWith("ERROR: curl"));
            Path link = workspace.resolve("escape-link");
            Files.createSymbolicLink(link, outside);
            String symlinkWrite =
                tool.execute(Map.of("command", "curl -sS -c escape-link/c.txt http://127.0.0.1:9090/api"));
            assertTrue(symlinkWrite.startsWith("ERROR: curl"), symlinkWrite);
        }
    }

    @Test
    void valuedInspectionFlagsAndTempScratchReadsDoNotTriggerFalsePathErrorsWhileKeepingWorkspaceBounds() {
        PathValidator validator = new PathValidator(workspace);
        String tempJson = Path.of(System.getProperty("java.io.tmpdir"), "pilot-resp.json").toString();
        String tempA = Path.of(System.getProperty("java.io.tmpdir"), "pilot-a.txt").toString();
        String tempB = Path.of(System.getProperty("java.io.tmpdir"), "pilot-b.txt").toString();
        for (String allowed : new String[] {"grep -A 5 -B 2 \"/api/users\" routes.txt",
            "rg -C 3 -t java \"/api/auth\" src", "rg --max-filesize 5M \"/api/auth\" src",
            "rg --max-filesize=5M \"/api/auth\" src", "sort -t / -k 2 data.txt", "uniq -f 1 -s 2 data.txt",
            "head -n 20 routes.txt", "tail -n 50 routes.txt", "tree -L 3 -I \"node_modules|target\" src",
            "stat -f \"%z %N\" routes.txt", "jq --indent 2 '.items[] | select(.url == \"/health\")' data.json",
            "jq -r '.status' \"" + tempJson + "\"", "diff -u \"" + tempA + "\" \"" + tempB + "\"",
            "diff -u /dev/null routes.txt"}) {
            List<String> tokens = CommandChain.parse(allowed).segments().getFirst().tokens();
            assertEquals(null, CommandPolicy.arguments(tokens, workspace, validator), allowed);
        }
        if (!WINDOWS) {
            for (String unixTmp : new String[] {"jq . /tmp/resp.json", "diff /tmp/a /tmp/b",
                "head -n 20 /tmp/app.log"}) {
                List<String> tokens = CommandChain.parse(unixTmp).segments().getFirst().tokens();
                assertEquals(null, CommandPolicy.arguments(tokens, workspace, validator), unixTmp);
            }
            String sensitiveTmp = tool.execute(Map.of("command", "cat /tmp/.env"));
            assertTrue(sensitiveTmp.startsWith("ERROR: "), sensitiveTmp);
        }
        for (String blocked : new String[] {"grep -A 5 foo /etc/passwd", "sort -t / /etc/passwd",
            "uniq -f 1 in.txt out.txt", "jq -L /etc . data.json", "cp a.txt /tmp/a.txt",
            "cp --target-directory=/tmp a.txt"}) {
            String result = tool.execute(Map.of("command", blocked));
            assertTrue(result.startsWith("ERROR: "), blocked + " -> " + result);
        }
    }

    @Test
    void readOnlyGitSubcommandsAllowInspectionWhileBlockingSymbolicRefMutation() {
        assertTrue(readOnly("git merge-base --is-ancestor abc123 HEAD"));
        assertTrue(readOnly("git show-ref --heads"));
        assertTrue(readOnly("git for-each-ref refs/heads"));
        assertTrue(readOnly("git symbolic-ref --short -q HEAD"));
        assertTrue(readOnly("git diff-tree --no-commit-id --name-only -r HEAD"));
        assertTrue(readOnly("git check-ignore -v target/app.jar"));
        assertFalse(readOnly("git symbolic-ref HEAD refs/heads/other"));
        assertFalse(readOnly("git symbolic-ref -d HEAD"));
    }
}
