package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

class DedicatedToolGuardTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path workspace;

    @Test
    void doesNotHardBlockStandardPosixAndCrossPlatformInspectionOrTextCommands() {
        for (String cmd : new String[] {"cat README.md", "head -n 20 pom.xml", "tail -n 50 app.log", "nl -ba a.txt",
            "bat README.md", "less README.md", "more README.md", "Get-Content README.md", "type pom.xml",
            "cd sub && cat a.java", "sed -i 's/foo/bar/g' a.txt", "sed -n '1,20p' a.txt", "awk '{print $1}' a.txt",
            "gawk '{print $2}' a.txt", "grep -rn TODO src", "egrep 'foo|bar' src", "rg Pattern src",
            "Select-String foo README.md", "findstr /s foo *.java", "find . -name '*.java'", "fd java src", "tree src",
            "cat README.md | head -n 20", "tail -n 50 app.log | head -n 10", "cat README.md | head -n 5 && echo done",
            "FOO=1 cat README.md", "FOO=1 sed -i 's/a/b/' a.txt", "cd sub && find . -name '*.java'", "mvn -q test",
            "git diff --stat | head -20", "cat <<'EOF'\nhello\nEOF"}) {
            assertNull(DedicatedToolGuard.check(cmd), "不再硬拦截常规查看/文本处理命令: " + cmd);
        }
    }

    @Test
    void runCommandToolAllowsInspectionWhileKeepingSoftGuidanceAndTrueSecurityRedlines() throws Exception {
        Files.writeString(workspace.resolve("README.md"), "line1\nline2\nline3\n");
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace)).withDedicatedToolEnforcement(true);

        // 工具描述仍保留专用工具优先的软引导
        String desc = tool.description();
        assertTrue(desc.contains("专用工具优先"), desc);
        assertTrue(desc.contains("read_file") && desc.contains("edit_file") && desc.contains("search_text"), desc);

        if (!WINDOWS) {
            String piped = tool.execute(Map.of("command", "cat README.md | head -n 2"));
            assertTrue(piped.contains("退出码: 0"), piped);
            assertTrue(piped.contains("line1\nline2") && !piped.contains("line3"), piped);
        }

        // 真正安全红线依然严格拦截，绝不因移除保姆拦截而削弱
        assertTrue(tool.execute(Map.of("command", "cat /etc/passwd")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "cat ../outside.txt")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "find . -exec cat {} ;")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "find . -delete")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "rm -rf /")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("command", "sudo ls")).startsWith("ERROR:"));
        assertTrue(tool.confirm(Map.of("command", "cat .env")), "敏感凭据文件仍须二次确认");
        assertFalse(tool.readOnly(Map.of("command", "sed -i 's/a/b/' README.md")), "原地编辑命令不得判为只读");
        Assumptions.assumeFalse(WINDOWS);
    }
}
