package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.nativebridge.PilotNativeShell;

class CommandChainTest {
    @Test
    void splitsOnOperatorsOutsideQuotes() {
        CommandChain.Parsed parsed = CommandChain.parse("git diff --stat | head -20 && echo 'a | b && c' ; ls");

        assertNull(parsed.error());
        assertEquals(4, parsed.segments().size());
        assertEquals(List.of("|", "&&", ";"), parsed.operators());
        assertEquals(List.of("echo", "a | b && c"), parsed.segments().get(2).tokens());
    }

    @Test
    void quotedMetaCharactersAreLiterals() {
        CommandChain.Parsed parsed = CommandChain.parse("git commit -m \"fix: a & b > c `d` $(e) (f)\"");

        assertNull(parsed.error());
        assertFalse(parsed.chained());
        assertEquals("fix: a & b > c `d` $(e) (f)", parsed.segments().getFirst().tokens().get(3));
    }

    @Test
    void allowsStdoutStderrAndInputRedirects() {
        CommandChain.Parsed parsed = CommandChain.parse("mvn -q test 2>&1 | tail -5");

        assertNull(parsed.error());
        assertTrue(parsed.segments().getFirst().mergeStderr());
        assertEquals(List.of("mvn", "-q", "test"), parsed.segments().getFirst().tokens());
        CommandChain.Parsed redirected = CommandChain.parse("mvn test > log.txt");
        assertNull(redirected.error());
        assertEquals("log.txt", redirected.segments().getFirst().redirectTo());
        assertFalse(redirected.segments().getFirst().append());
        CommandChain.Parsed appended = CommandChain.parse("mvn test >> log.txt");
        assertNull(appended.error());
        assertTrue(appended.segments().getFirst().append());
        CommandChain.Parsed stderrRedirect = CommandChain.parse("mvn test 2> err.log");
        assertNull(stderrRedirect.error());
        assertEquals("err.log", stderrRedirect.segments().getFirst().stderrRedirectTo());
        assertFalse(stderrRedirect.segments().getFirst().stderrAppend());
        CommandChain.Parsed stderrAppend = CommandChain.parse("mvn test 2>> err.log");
        assertNull(stderrAppend.error());
        assertEquals("err.log", stderrAppend.segments().getFirst().stderrRedirectTo());
        assertTrue(stderrAppend.segments().getFirst().stderrAppend());
        CommandChain.Parsed stdinRedirect = CommandChain.parse("python3 script.py < fixture.json");
        assertNull(stdinRedirect.error());
        assertEquals("fixture.json", stdinRedirect.segments().getFirst().redirectFrom());
        assertEquals(List.of("python3", "script.py"), stdinRedirect.segments().getFirst().tokens());
        CommandChain.Parsed caret = CommandChain.parse("git show HEAD^");
        assertNull(caret.error());
        assertEquals(List.of("git", "show", "HEAD^"), caret.segments().getFirst().tokens());
        assertNotNull(CommandChain.parse("cat <").error());
        assertNotNull(CommandChain.parse("mvn test 2>").error());
    }

    @Test
    void rejectsShellSyntaxThatWouldBeReinterpreted() {
        for (String command : List.of("a `b`", "a $(b)", "a &", "a\nb", "a ||", "&& a", "a && && b",
            "echo 'unterminated", "")) {
            assertNotNull(CommandChain.parse(command).error(), command);
        }
        assertNull(CommandChain.parse("ls ;").error());
    }

    @Test
    void limitsChainLength() {
        assertEquals(32, CommandChain.MAX_SEGMENTS);
        String ok = String.join(" && ", Collections.nCopies(16, "ls"));
        assertNull(CommandChain.parse(ok).error());

        String command = String.join(" && ", Collections.nCopies(CommandChain.MAX_SEGMENTS + 1, "ls"));
        assertNotNull(CommandChain.parse(command).error());
    }

    @Test
    void quotesEmbeddedSingleQuotes() {
        assertEquals("'it'\\''s'", CommandChain.quote("it's"));
        assertEquals("'a b'", CommandChain.quote("a b"));
    }

    @Test
    void handlesEscapedQuotesAndBackslashesInsideDoubleQuotesOnly() {
        // 真实复现场景：grep BRE 正则中同时含转义双引号 \" 与分支 \|，不能提前闭合引号或误拆分管道
        CommandChain.Parsed grep =
            CommandChain.parse("grep -l \"failures=\\\"[1-9]\\|errors=\\\"[1-9]\" target/surefire-reports/*.xml");
        assertNull(grep.error());
        assertFalse(grep.chained());
        assertEquals(List.of("grep", "-l", "failures=\"[1-9]\\|errors=\"[1-9]", "target/surefire-reports/*.xml"),
            grep.segments().getFirst().tokens());

        // Windows 路径与普通正则反斜杠原样保留，仅 \" 与 \\ 生效；末尾 \\ 不误吞闭合引号
        CommandChain.Parsed winAndEscapes =
            CommandChain.parse("echo \"C:\\Users\\alice\\file.txt\" \"dir\\\\\" \"a\\\\\\\"b\"");
        assertNull(winAndEscapes.error());
        assertEquals(List.of("echo", "C:\\Users\\alice\\file.txt", "dir\\", "a\\\"b"),
            winAndEscapes.segments().getFirst().tokens());

        // 单引号内所有字符严格字面量，不解析反斜杠转义
        CommandChain.Parsed single = CommandChain.parse("echo 'a \\\" b \\\\ c'");
        assertNull(single.error());
        assertEquals(List.of("echo", "a \\\" b \\\\ c"), single.segments().getFirst().tokens());

        // 重定向目标的双引号转义同样生效
        CommandChain.Parsed redirect = CommandChain.parse("echo hi > \"out \\\"1\\\".txt\"");
        assertNull(redirect.error());
        assertEquals("out \"1\".txt", redirect.segments().getFirst().redirectTo());

        // 末尾只有转义双引号 \" 时引号仍未闭合，必须报错
        assertNotNull(CommandChain.parse("echo \"unterminated \\\"").error());
    }

    @Test
    void rejectsAnsiCQuotingAndProcessSubstitutionEquivalentlyWithNativeOnAndOff() {
        List<String> dangerous = List.of("echo $'hello\\nrm -rf /'", "tee >(cat)", "diff <(ls a) <(ls b)");
        for (String cmd : dangerous) {
            assertNotNull(CommandChain.parse(cmd).error(), "默认模式应拒绝: " + cmd);
        }

        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            for (String cmd : dangerous) {
                assertNotNull(CommandChain.parse(cmd).error(), "纯 Java 回退模式也必须拒绝: " + cmd);
            }
            // 双引号内字面量仍允许
            assertNull(CommandChain.parse("echo \"$'literal' >(ok)\"").error());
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
    void allowsSafeMultilineReadonlyWhenAstVerifiedAndFailsClosedOtherwise() {
        String script = "# inspect repo\ngit status -s\ngit log \\\n  -n 5 --oneline\nrg -n 'TODO' src/\n";
        var safeAst = new PilotNativeShell.ShellAstAnalysis(PilotNativeShell.SHELL_BASH, true, false, false, false,
            false, false, false, false, false, false, false, false, false, true, List.of("git", "rg"));
        CommandChain.Parsed allowed = CommandChain.parseWithAst(script, safeAst);
        assertNull(allowed.error());
        assertEquals(3, allowed.segments().size());
        assertEquals(List.of(";", ";"), allowed.operators());
        assertEquals(List.of("git", "status", "-s"), allowed.segments().get(0).tokens());
        assertEquals(List.of("git", "log", "-n", "5", "--oneline"), allowed.segments().get(1).tokens());
        assertEquals(List.of("rg", "-n", "TODO", "src/"), allowed.segments().get(2).tokens());

        // 任何语法错误、写操作、重定向、变量赋值或非只读命令都必须 fail-closed 拒绝
        var unsafeFlagAst = new PilotNativeShell.ShellAstAnalysis(PilotNativeShell.SHELL_BASH, true, false, false,
            false, false, false, false, false, false, false, false, false, true, true, List.of("git", "rm"));
        assertNotNull(CommandChain.parseWithAst("git status\nrm -rf target", unsafeFlagAst).error());

        var syntaxErrAst = new PilotNativeShell.ShellAstAnalysis(PilotNativeShell.SHELL_BASH, true, false, true, false,
            false, false, false, false, false, false, false, false, false, false, List.of("git"));
        assertNotNull(CommandChain.parseWithAst("git status\nif true; then", syntaxErrAst).error());

        // 即使 AST 声称 safe，单行二次解析若发现文件重定向仍必须拒绝
        assertNotNull(CommandChain.parseWithAst("git status > out.txt\nls", safeAst).error());

        // PowerShell Invoke-Expression / & 调用运算符必须被 AST 守卫拦下
        var psInvokeAst = new PilotNativeShell.ShellAstAnalysis(PilotNativeShell.SHELL_POWERSHELL, true, false, false,
            false, false, false, false, false, true, false, false, true, false, false, List.of("Invoke-Expression"));
        assertNotNull(CommandChain.parseWithAst("Invoke-Expression $x", psInvokeAst).error());
    }

    @Test
    void allowsLineContinuationAndStrictReadonlyMultilineWithoutNativeAstWhileBlockingUnsafeLines() {
        String previous = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            CommandChain.Parsed continued = CommandChain.parse("git log \\\n  -n 5 --oneline");
            assertNull(continued.error(), String.valueOf(continued.error()));
            assertEquals(List.of("git", "log", "-n", "5", "--oneline"), continued.segments().getFirst().tokens());

            CommandChain.Parsed readonlyMulti = CommandChain.parse("git status -s\nls -la\nps aux | head -n 5");
            assertNull(readonlyMulti.error(), String.valueOf(readonlyMulti.error()));
            assertEquals(4, readonlyMulti.segments().size());
            assertEquals(List.of(";", ";", "|"), readonlyMulti.operators());

            // 写操作、命令替换、未知命令与重定向在纯 Java 回退下仍必须拒绝
            assertNotNull(CommandChain.parse("git status\nrm -rf target").error());
            assertNotNull(CommandChain.parse("ls\necho $(whoami)").error());
            assertNotNull(CommandChain.parse("git status > out.txt\nls").error());

            // 回退链支持 heredoc 管线（如 cat <<'EOF' | jq .）
            CommandChain.Parsed pipedHeredoc = CommandChain.parse("cat <<'EOF' | jq .\n{\"a\":1}\nEOF");
            assertNull(pipedHeredoc.error(), String.valueOf(pipedHeredoc.error()));
            assertEquals(2, pipedHeredoc.segments().size());
            assertEquals(List.of("|"), pipedHeredoc.operators());
            assertEquals("{\"a\":1}\n", pipedHeredoc.segments().get(0).stdinText());
            assertNull(pipedHeredoc.segments().get(1).stdinText());

            // 合法的单个工作区内 cd <dir> && <cmd> <<'EOF' 放行（含 2>&1 与 <<- 去 Tab）
            CommandChain.Parsed cdHeredoc = CommandChain.parse("cd sub/nested && python3 - <<'EOF'\nprint(1)\nEOF");
            assertNull(cdHeredoc.error(), String.valueOf(cdHeredoc.error()));
            assertEquals(2, cdHeredoc.segments().size());
            assertEquals(List.of("&&"), cdHeredoc.operators());
            assertEquals(List.of("cd", "sub/nested"), cdHeredoc.segments().get(0).tokens());
            assertEquals(List.of("python3", "-"), cdHeredoc.segments().get(1).tokens());
            assertNull(cdHeredoc.segments().get(0).stdinText());
            assertEquals("print(1)\n", cdHeredoc.segments().get(1).stdinText());

            CommandChain.Parsed cdTabStrip = CommandChain.parse("cd ./sub && cat 2>&1 <<-'EOF'\n\tindented\n\tEOF");
            assertNull(cdTabStrip.error(), String.valueOf(cdTabStrip.error()));
            assertEquals("indented\n", cdTabStrip.segments().get(1).stdinText());
            assertTrue(cdTabStrip.segments().get(1).mergeStderr());

            CommandChain.Parsed cdNormalizedInside = CommandChain.parse("cd a/b/../c && cat <<'EOF'\nok\nEOF");
            assertNull(cdNormalizedInside.error(), String.valueOf(cdNormalizedInside.error()));

            // 严守红线：heredoc 结束标记后拼命令、cd 越出工作区、多级管道或喂入 shell/eval 一律拒绝
            for (String blocked : List.of("cd sub && cat <<'EOF'\nhi\nEOF\necho injected",
                "cd sub && cat <<'EOF'\nhi\nEOF && echo injected", "cd sub && cat <<'EOF'\nhi\nEOF; rm -rf /",
                "cd .. && cat <<'EOF'\nhi\nEOF", "cd a/../../b && cat <<'EOF'\nhi\nEOF",
                "cd /etc && cat <<'EOF'\nhi\nEOF", "cd ~ && cat <<'EOF'\nhi\nEOF",
                "cd C:\\Windows && cat <<'EOF'\nhi\nEOF", "cd $HOME && cat <<'EOF'\nhi\nEOF",
                "cd - && cat <<'EOF'\nhi\nEOF", "cd sub && cat <<'EOF' | grep hi | wc -l\nhi\nEOF",
                "cd sub && cat <<'EOF' && echo extra\nhi\nEOF", "cd a && cd b && cat <<'EOF'\nhi\nEOF",
                "cat <<'EOF' | bash\necho pwn\nEOF", "cat <<'EOF' | sh\necho pwn\nEOF",
                "cat <<'EOF' | grep a | wc -l\na\nEOF")) {
                assertNotNull(CommandChain.parse(blocked).error(), "危险 heredoc 组合必须拦截: " + blocked);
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
}
