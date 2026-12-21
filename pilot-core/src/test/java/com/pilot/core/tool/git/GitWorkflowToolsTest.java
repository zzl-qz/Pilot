// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;

class GitWorkflowToolsTest {
    @TempDir
    Path workspace;

    @Test
    void branchCommitAndStashToolsWorkEndToEndWithSafetyGates() throws IOException {
        initGitRepo();
        PathValidator validator = new PathValidator(workspace);
        GitBranchTool branchTool = new GitBranchTool(validator);
        GitCommitTool commitTool = new GitCommitTool(validator);
        GitStashTool stashTool = new GitStashTool(validator);
        assertSafetyGates(branchTool, commitTool, stashTool);

        assertFalse(branchTool.execute(new GitBranchTool.Args("create", "feature/demo", null)).startsWith("ERROR:"));
        Files.writeString(workspace.resolve("notes.txt"), "hello\n", StandardCharsets.UTF_8);
        ToolResult committed =
            commitTool.executeResult(Map.of("message", "添加 notes.txt", "paths", List.of("notes.txt")));
        assertFalse(committed.text().startsWith("ERROR:"), committed.text());
        assertEquals(List.of(), committed.changedPaths());

        Files.writeString(workspace.resolve("notes.txt"), "wip\n", StandardCharsets.UTF_8);
        assertFalse(stashTool.execute(new GitStashTool.Args("push", "wip save", null)).startsWith("ERROR:"));
        assertTrue(stashTool.execute(new GitStashTool.Args("list", null, null)).contains("wip save"));
        assertFalse(stashTool.execute(new GitStashTool.Args("pop", null, null)).startsWith("ERROR:"));
    }

    private static void assertSafetyGates(GitBranchTool branchTool, GitCommitTool commitTool, GitStashTool stashTool) {
        assertTrue(branchTool.readOnly(Map.of("action", "list")));
        assertTrue(branchTool.confirm(Map.of("action", "delete", "name", "feature/demo")));
        assertTrue(commitTool.confirm(Map.of("message", "fix", "amend", "1")));
        assertTrue(stashTool.confirm(Map.of("action", "drop")));
    }

    @Test
    void blocksSwitchFileOverwriteArbitraryStashActionsAndFlagInjection() throws IOException {
        initGitRepo();
        Files.writeString(workspace.resolve("README.md"), "# Modified\n", StandardCharsets.UTF_8);
        PathValidator validator = new PathValidator(workspace);
        GitBranchTool branchTool = new GitBranchTool(validator);
        GitCommitTool commitTool = new GitCommitTool(validator);
        GitStashTool stashTool = new GitStashTool(validator);

        assertTrue(branchTool.execute(new GitBranchTool.Args("switch", "README.md", null)).startsWith("ERROR:"));
        assertEquals("# Modified\n", Files.readString(workspace.resolve("README.md"), StandardCharsets.UTF_8));
        assertTrue(branchTool.execute(new GitBranchTool.Args("create", "--orphan", null)).startsWith("ERROR:"));
        assertTrue(
            commitTool.execute(new GitCommitTool.Args("bad", List.of("../escape.txt"), false)).startsWith("ERROR:"));
        assertTrue(stashTool.execute(new GitStashTool.Args("clear", null, null)).startsWith("ERROR:"));
        assertTrue(stashTool.execute(new GitStashTool.Args("drop", null, "--all")).startsWith("ERROR:"));
    }

    @Test
    void protectsMainMasterAndReleaseBranchesAgainstDeletionAndDirtySwitches() throws IOException {
        initGitRepo();
        assertTrue(GitReadSupport.run(workspace, List.of("checkout", "-B", "main")).ok());
        assertTrue(GitReadSupport.run(workspace, List.of("branch", "release/1.0")).ok());
        assertTrue(GitReadSupport.run(workspace, List.of("checkout", "-b", "feature/work")).ok());

        GitBranchTool branchTool = new GitBranchTool(new PathValidator(workspace));

        // 1. 禁止删除 main / master / release/*（即便 force=true）
        String delMain = branchTool.execute(new GitBranchTool.Args("delete", "main", null, true));
        assertTrue(delMain.startsWith("ERROR:") && delMain.contains("保护分支"), delMain);
        String delRelease = branchTool.execute(new GitBranchTool.Args("delete", "release/1.0", null, false));
        assertTrue(delRelease.startsWith("ERROR:") && delRelease.contains("保护分支"), delRelease);

        // 2. 切回保护分支需确认且执行后带保护分支提醒
        assertTrue(branchTool.confirm(Map.of("action", "switch", "name", "main")));
        assertTrue(branchTool.approvalDescription(Map.of("action", "switch", "name", "main")).contains("保护分支 main"));
        String switchedMain = branchTool.execute(new GitBranchTool.Args("switch", "main", null));
        assertFalse(switchedMain.startsWith("ERROR:"), switchedMain);
        assertTrue(switchedMain.contains("[保护分支提醒]"), switchedMain);

        // 3. 工作区有未提交改动时切换普通分支也触发确认与风险提示
        Files.writeString(workspace.resolve("README.md"), "# Dirty\n", StandardCharsets.UTF_8);
        assertTrue(branchTool.confirm(Map.of("action", "switch", "name", "feature/work")));
        assertTrue(
            branchTool.approvalDescription(Map.of("action", "switch", "name", "feature/work")).contains("未提交改动"));
    }

    @Test
    void permissionRulesMatchNestedAnchoredEditAndGitCommitPaths() throws IOException {
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("*(.env)"), List.of("*(pom.xml)"));
        PermissionRules rules = PermissionRuleStore.loadWorkspace(workspace);
        ToolCall anchoredEnv = new ToolCall("c1", ToolNames.ANCHORED_EDIT,
            Map.of("files", List.of(Map.of("path", ".env", "operations", List.of()))));
        ToolCall commitEnvList =
            new ToolCall("c2", ToolNames.GIT_COMMIT, Map.of("message", "secret", "paths", List.of(".env")));
        ToolCall commitEnvScalar =
            new ToolCall("c3", ToolNames.GIT_COMMIT, Map.of("message", "secret", "paths", ".env"));
        ToolCall anchoredPom = new ToolCall("c4", ToolNames.ANCHORED_EDIT,
            Map.of("files", List.of(Map.of("path", "pom.xml", "operations", List.of()))));

        assertEquals(PermissionDecision.DENY, rules.evaluate(anchoredEnv).decision());
        assertEquals(PermissionDecision.DENY, rules.evaluate(commitEnvList).decision());
        assertEquals(PermissionDecision.DENY, rules.evaluate(commitEnvScalar).decision());
        assertEquals(PermissionDecision.ASK, rules.evaluate(anchoredPom).decision());
    }

    private void initGitRepo() throws IOException {
        assertTrue(GitReadSupport.run(workspace, List.of("init")).ok());
        assertTrue(GitReadSupport.run(workspace, List.of("config", "user.name", "Pilot Test")).ok());
        assertTrue(GitReadSupport.run(workspace, List.of("config", "user.email", "pilot@example.com")).ok());
        Files.writeString(workspace.resolve("README.md"), "# Init\n", StandardCharsets.UTF_8);
        assertTrue(GitReadSupport.run(workspace, List.of("add", "README.md")).ok());
        assertTrue(GitReadSupport.run(workspace, List.of("commit", "-m", "init")).ok());
    }
}
