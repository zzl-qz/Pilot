package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.workspace.PathValidator;

class DedicatedToolGuardTest {
    @TempDir
    Path workspace;

    @Test
    void interceptsShellReadEditSearchAndDiscoveryCommandsAcrossPlatforms() {
        for (String readCmd : new String[] {"cat README.md", "head -n 20 pom.xml", "tail -n 50 app.log",
            "Get-Content README.md", "type pom.xml", "cd sub && cat a.java"}) {
            String msg = DedicatedToolGuard.check(readCmd);
            assertNotNull(msg, "应拦截读文件命令: " + readCmd);
            assertTrue(msg.contains("read_file"), readCmd + " -> " + msg);
        }
        for (String editCmd : new String[] {"sed -i 's/foo/bar/g' a.txt", "sed 's/a/b/' a.txt",
            "awk '{print $1}' a.txt", "perl -pi -e 's/a/b/' a.txt"}) {
            String msg = DedicatedToolGuard.check(editCmd);
            assertNotNull(msg, "应拦截改文件命令: " + editCmd);
            assertTrue(msg.contains("edit_file") && msg.contains("apply_patch"), editCmd + " -> " + msg);
        }
        for (String searchCmd : new String[] {"grep -rn TODO src", "rg Pattern src", "Select-String foo README.md",
            "findstr /s foo *.java"}) {
            String msg = DedicatedToolGuard.check(searchCmd);
            assertNotNull(msg, "应拦截搜索命令: " + searchCmd);
            assertTrue(msg.contains("search_text"), searchCmd + " -> " + msg);
        }
        for (String findCmd : new String[] {"find . -name '*.java'", "tree src"}) {
            String msg = DedicatedToolGuard.check(findCmd);
            assertNotNull(msg, "应拦截查找/列举命令: " + findCmd);
            assertTrue(msg.contains("glob_files") && msg.contains("list_dir"), findCmd + " -> " + msg);
        }
    }

    @Test
    void allowsLegitimateBuildGitProcessPipelinesAndHeredoc() {
        for (String allowed : new String[] {"mvn -q test", "git status --porcelain", "git diff --stat | head -20",
            "git log --oneline -10 | grep fix", "ps aux | grep java", "ps -p 999999", "lsof -nP -iTCP:3456",
            "ls -la src", "cd sub && ls -la", "node --version", "cat <<'EOF'\nhello\nEOF",
            "git status --short && ls -la target", "mvn -q test && tail -n 20 target/run.log",
            "mvn -q test 2>&1 | tail -n 80", "cat data.json | jq '.items | length'", "cat app.log | grep ERROR | wc -l",
            "cat logs/service.log | grep -E -i 'error|cookie|json'",
            "tail -n 200 logs/service.log | grep -E -i 'error|cookie'",
            "head -n 100 logs/service.log | awk '{print $2}' | sort | uniq -c",
            "cat data.csv | cut -d, -f1 | tr 'a-z' 'A-Z'", "cat list.txt | sort | uniq -c", "grep ERROR app.log | wc -l",
            "curl -sS -c cookies.txt -b cookies.txt http://127.0.0.1:9090/api/auth/status | jq .",
            "NODE_ENV=test mvn test && tail -n 20 target/run.log"}) {
            assertNull(DedicatedToolGuard.check(allowed), "不应误拦合理命令: " + allowed);
        }
        // 纯 cd + 读/查找文件、纯读管道与环境变量前缀包装的读/改命令仍会被拦截
        assertNotNull(DedicatedToolGuard.check("cd sub && find . -name '*.java'"));
        assertNotNull(DedicatedToolGuard.check("cat README.md | head -n 20"));
        assertNotNull(DedicatedToolGuard.check("tail -n 50 app.log | head -n 10"));
        assertNotNull(DedicatedToolGuard.check("cat README.md | head -n 5 && echo done"));
        assertNotNull(DedicatedToolGuard.check("FOO=1 cat README.md"));
        assertNotNull(DedicatedToolGuard.check("FOO=1 sed -i 's/a/b/' a.txt"));
    }

    @Test
    void runCommandToolBlocksWhenEnforcementEnabledAndDoesNotAdvertiseCoveredCommands() {
        RunCommandTool tool = new RunCommandTool(new PathValidator(workspace)).withDedicatedToolEnforcement(true);
        String blocked = tool.execute(Map.of("command", "rg secret src"));
        assertTrue(blocked.startsWith("ERROR:") && blocked.contains("search_text"), blocked);

        String desc = tool.description();
        assertTrue(desc.contains("专用工具优先"), desc);
        assertTrue(desc.contains("read_file") && desc.contains("edit_file") && desc.contains("search_text"), desc);
    }
}
