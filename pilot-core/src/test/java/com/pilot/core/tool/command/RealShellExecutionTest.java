package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.workspace.PathValidator;

/**
 * 真实 Shell（Bash / PowerShell）在 OS 沙箱内的端到端执行回归测试：
 * 验证通配符、变量、命令替换、循环、子 shell、串联 heredoc、here-string、重定向、注释与安全 {@code $'\t'} 均可原生执行。
 */
class RealShellExecutionTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path workspace;

    private RunCommandTool tool;

    @BeforeEach
    void setUp() {
        tool = new RunCommandTool(new PathValidator(workspace));
    }

    @Test
    void expandsWorkspaceGlobsForListingAndDeleting() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        Path sub = Files.createDirectory(workspace.resolve("sub"));
        Files.writeString(sub.resolve("alpha.txt"), "a\n");
        Files.writeString(sub.resolve("beta.txt"), "b\n");

        String listed = tool.execute(Map.of("command", "ls sub/*.txt"));
        assertTrue(listed.contains("退出码: 0"), listed);
        assertTrue(listed.contains("alpha.txt") && listed.contains("beta.txt"), listed);
        assertTrue(tool.readOnly(Map.of("command", "ls sub/*.txt")));

        Path tmp = Files.createDirectory(workspace.resolve("tmp"));
        Files.writeString(tmp.resolve("one.log"), "1");
        Files.writeString(tmp.resolve("two.log"), "2");
        Files.writeString(tmp.resolve("keep.txt"), "k");

        String deleted = tool.execute(Map.of("command", "rm tmp/*.log"));
        assertTrue(deleted.contains("退出码: 0"), deleted);
        assertFalse(Files.exists(tmp.resolve("one.log")));
        assertFalse(Files.exists(tmp.resolve("two.log")));
        assertTrue(Files.exists(tmp.resolve("keep.txt")));
    }

    @Test
    void executesForLoopWithStaticWorkspaceGlobDelete() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        Path tmp = Files.createDirectory(workspace.resolve("tmp"));
        Files.writeString(tmp.resolve("a.log"), "a");
        Files.writeString(tmp.resolve("b.log"), "b");

        String res = tool.execute(Map.of("command", "for f in tmp/*.log; do rm \"$f\"; done"));
        assertTrue(res.contains("退出码: 0"), res);
        assertFalse(Files.exists(tmp.resolve("a.log")));
        assertFalse(Files.exists(tmp.resolve("b.log")));
    }

    @Test
    void executesVariablesCommandSubstitutionAndSubshell() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        Path sub = Files.createDirectory(workspace.resolve("sub"));

        String varRes = tool.execute(Map.of("command", "FOO=bar; echo $FOO"));
        assertTrue(varRes.contains("退出码: 0") && varRes.contains("bar"), varRes);

        String subRes = tool.execute(Map.of("command", "OUT=$(echo hi) && echo $OUT"));
        assertTrue(subRes.contains("退出码: 0") && subRes.contains("hi"), subRes);
        assertTrue(tool.readOnly(Map.of("command", "OUT=$(echo hi) && echo $OUT")));

        String subshell = tool.execute(Map.of("command", "(cd sub && pwd)"));
        assertTrue(subshell.contains("退出码: 0") && subshell.contains(sub.toRealPath().toString()), subshell);
    }

    @Test
    void executesChainedHeredocHerestringRedirectsCommentsAndSafeAnsiCTab() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        String chainedHd = tool.execute(Map.of("command", "cat <<'EOF' > a.txt && cat a.txt\nhello heredoc\nEOF\n"));
        assertTrue(chainedHd.contains("退出码: 0") && chainedHd.contains("hello heredoc"), chainedHd);
        assertTrue(Files.readString(workspace.resolve("a.txt")).contains("hello heredoc"));

        String herestring = tool.execute(Map.of("command", "cat <<< 'hello-herestring'"));
        assertTrue(herestring.contains("退出码: 0") && herestring.contains("hello-herestring"), herestring);

        String nullOut = tool.execute(Map.of("command", "echo ok 1>/dev/null"));
        assertTrue(nullOut.contains("退出码: 0"), nullOut);
        assertTrue(tool.readOnly(Map.of("command", "echo ok 1>/dev/null")));

        String merged = tool.execute(Map.of("command", "echo combined &> combined.log && cat combined.log"));
        assertTrue(merged.contains("退出码: 0") && merged.contains("combined"), merged);

        String comment = tool.execute(Map.of("command", "echo hi # trailing comment"));
        assertTrue(comment.contains("退出码: 0") && comment.contains("hi"), comment);
        assertFalse(comment.substring(comment.indexOf("输出:")).contains("trailing comment"), comment);

        Files.writeString(workspace.resolve("data.tsv"), "col1\tcol2\nval1\tval2\n");
        String tabCut = tool.execute(Map.of("command", "cut -d$'\\t' -f1 data.tsv"));
        assertTrue(tabCut.contains("退出码: 0") && tabCut.contains("col1") && tabCut.contains("val1"), tabCut);
        assertFalse(tabCut.contains("col2"), tabCut);
    }

    @Test
    void executesMultilineScriptProcessSubstitutionSafePathAndTier1Source() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        String multi = tool
            .execute(Map.of("command", "# multiline demo\nCOUNT=0\nfor i in 1 2 3; do\n  echo \"item-$i\"\ndone\n"));
        assertTrue(multi.contains("退出码: 0") && multi.contains("item-1") && multi.contains("item-3"), multi);

        String procSub = tool.execute(Map.of("command", "diff <(echo same) <(echo same)"));
        assertTrue(procSub.contains("退出码: 0"), procSub);

        String safePath = tool.execute(Map.of("command", "export PATH=\"./node_modules/.bin:$PATH\" && echo path-ok"));
        assertTrue(safePath.contains("退出码: 0") && safePath.contains("path-ok"), safePath);

        Path venvBin = Files.createDirectories(workspace.resolve(".venv/bin"));
        Files.writeString(venvBin.resolve("activate"), "export PILOT_TEST_VENV_READY=yes\n");
        // 注意：activate 里不得设置 PILOT_*（受环境变量红线约束），改用普通业务变量验证 source 语义
        Files.writeString(venvBin.resolve("activate"), "export MY_VENV_READY=yes\n");
        RunCommandTool sandboxedTool =
            new RunCommandTool(new PathValidator(workspace)).withSandboxMode(() -> SandboxMode.WORKSPACE_WRITE);
        String sourced =
            sandboxedTool.execute(Map.of("command", "source .venv/bin/activate && echo \"$MY_VENV_READY\""));
        assertTrue(sourced.contains("退出码: 0") && sourced.contains("yes"), sourced);

        // 简单字面量单命令仍保持直接 execve 快路径
        String simple = tool.execute(Map.of("command", "echo direct-fast-path"));
        assertTrue(simple.contains("退出码: 0") && simple.contains("Shell: 直接执行"), simple);
    }

    @Test
    void tier3UnsandboxedAllowsStaticSafeGlobsReadonlySubAndChainedHeredoc() throws Exception {
        Assumptions.assumeFalse(WINDOWS);
        Assumptions.assumeTrue(PilotNativeLibrary.isAvailable(), "需要原生 AST 库");

        Path sub = Files.createDirectory(workspace.resolve("sub"));
        Files.writeString(sub.resolve("item.txt"), "hello\n");
        RunCommandTool unsandboxed =
            new RunCommandTool(new PathValidator(workspace)).withSandboxMode(() -> SandboxMode.DANGER_FULL_ACCESS);

        assertTrue(unsandboxed.execute(Map.of("command", "ls sub/*.txt")).contains("item.txt"));
        assertTrue(unsandboxed.execute(Map.of("command", "FOO=ok; echo $FOO")).contains("ok"));
        assertTrue(unsandboxed.execute(Map.of("command", "OUT=$(echo safe) && echo $OUT")).contains("safe"));
        String chained =
            unsandboxed.execute(Map.of("command", "cat <<'EOF' > out.txt && cat out.txt\ntier3-ok\nEOF\n"));
        assertTrue(chained.contains("退出码: 0") && chained.contains("tier3-ok"), chained);
    }
}
