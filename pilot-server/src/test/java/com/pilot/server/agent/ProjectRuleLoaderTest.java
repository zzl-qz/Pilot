package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.memory.MemoryType;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.server.workspace.ProjectRulesFile;

class ProjectRuleLoaderTest {
    @TempDir
    Path root;

    @Test
    void respectsInstructionPriorityFallbackAndIgnoresNonGitParentOrUnknownFiles() throws IOException {
        Path fakeUserPilot = Files.createDirectories(root.resolve("user-pilot"));
        Path workspace = Files.createDirectories(root.resolve("non-git-parent/worktree"));
        Files.writeString(root.resolve("non-git-parent/AGENTS.md"), "非Git上层规则");
        Files.writeString(workspace.resolve("PILOT.md"), "也不认");

        String missing = ProjectRuleLoader.load(workspace, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());
        assertTrue(missing.isEmpty(), missing);

        // 回退到 CLAUDE.md
        Files.writeString(workspace.resolve("CLAUDE.md"), "Claude生态约定");
        String claudeFallback =
            ProjectRuleLoader.load(workspace, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());
        assertTrue(claudeFallback.contains("Claude生态约定"), claudeFallback);
        assertFalse(claudeFallback.contains("非Git上层规则"));
        assertFalse(claudeFallback.contains("也不认"));

        // AGENTS.md 优先于 CLAUDE.md，并叠加 AGENTS.local.md
        Files.writeString(workspace.resolve("AGENTS.md"), "工作区标准规则");
        Files.writeString(workspace.resolve("AGENTS.local.md"), "本机私有补充");
        String agentsWins = ProjectRuleLoader.load(workspace, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());
        assertTrue(agentsWins.contains("工作区标准规则"), agentsWins);
        assertTrue(agentsWins.contains("本机私有补充"), agentsWins);
        assertFalse(agentsWins.contains("Claude生态约定"), "AGENTS.md 存在时不再回退 CLAUDE.md");

        // AGENTS.override.md 优先于 AGENTS.md
        Files.writeString(workspace.resolve("AGENTS.override.md"), "覆盖级工作区规则");
        String overrideWins =
            ProjectRuleLoader.load(workspace, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());
        assertTrue(overrideWins.contains("覆盖级工作区规则"), overrideWins);
        assertTrue(overrideWins.contains("本机私有补充"), overrideWins);
        assertFalse(overrideWins.contains("工作区标准规则"), "AGENTS.override.md 存在时覆盖 AGENTS.md");
    }

    @Test
    void loadsFullHierarchyUserGlobalPluginsGitAncestorWorkspaceAndRecursiveRules() throws IOException {
        Path fakeUserPilot = Files.createDirectories(root.resolve("fake-home/.pilot"));
        Files.writeString(fakeUserPilot.resolve("AGENTS.md"), "USER_GLOBAL_AGENTS");
        Path userSubRules = Files.createDirectories(fakeUserPilot.resolve("rules/nested/deep"));
        Files.writeString(userSubRules.resolve("global-style.md"), "USER_RECURSIVE_RULE");

        Path userPluginRules = Files.createDirectories(fakeUserPilot.resolve("plugins/my-user-plugin/rules"));
        Files.writeString(fakeUserPilot.resolve("plugins/my-user-plugin/plugin.json"),
            "{\"id\":\"my-user-plugin\",\"name\":\"User Plugin\",\"version\":\"1.0.0\"}");
        Files.writeString(userPluginRules.resolve("u-rule.md"), "USER_PLUGIN_RULE");

        Path gitRepo = Files.createDirectories(root.resolve("monorepo"));
        Files.createDirectories(gitRepo.resolve(".git"));
        Files.writeString(gitRepo.resolve("AGENTS.md"), "GIT_ROOT_AGENTS");

        Path workspace = Files.createDirectories(gitRepo.resolve("apps/web"));
        Files.writeString(workspace.resolve("CLAUDE.md"), "WORKSPACE_CLAUDE_RULE");
        Files.writeString(workspace.resolve("AGENTS.local.md"), "WORKSPACE_LOCAL_RULE");
        Path wsNestedRules = Files.createDirectories(workspace.resolve(".pilot/rules/frontend/components"));
        Files.writeString(wsNestedRules.resolve("button.md"), "WORKSPACE_RECURSIVE_RULE");

        String loaded = ProjectRuleLoader.load(workspace, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());

        int iUser = loaded.indexOf("USER_GLOBAL_AGENTS");
        int iUserRule = loaded.indexOf("USER_RECURSIVE_RULE");
        int iUserPlugin = loaded.indexOf("USER_PLUGIN_RULE");
        int iGitRoot = loaded.indexOf("GIT_ROOT_AGENTS");
        int iWs = loaded.indexOf("WORKSPACE_CLAUDE_RULE");
        int iWsLocal = loaded.indexOf("WORKSPACE_LOCAL_RULE");
        int iWsRule = loaded.indexOf("WORKSPACE_RECURSIVE_RULE");

        assertTrue(iUser >= 0, loaded);
        assertTrue(iUserRule > iUser, loaded);
        assertTrue(iUserPlugin > iUserRule, loaded);
        assertTrue(iGitRoot > iUserPlugin, loaded);
        assertTrue(iWs > iGitRoot, loaded);
        assertTrue(iWsLocal > iWs, loaded);
        assertTrue(iWsRule > iWsLocal, loaded);
    }

    @Test
    void boundsLongRuleWithoutReadingWholeFile() throws IOException {
        Path fakeUserPilot = Files.createDirectories(root.resolve("empty-user-pilot"));
        Files.writeString(root.resolve("AGENTS.md"), "A".repeat(20_000));

        String rules = ProjectRuleLoader.load(root, fakeUserPilot, PromptLibrary.classpathOnly(), List.of());

        assertTrue(rules.contains("约定文件过长，已截断"));
        assertTrue(rules.length() > 16_000, "单文件预算应提升至 16K：" + rules.length());
        assertTrue(rules.length() < 17_500, "单文件截断后不应远超 16K：" + rules.length());
    }

    @Test
    void editorAndPromptIgnoreSymlinkedRules() throws IOException {
        Path other = Files.writeString(root.resolve("other.md"), "不应注入");
        Path file = ProjectRulesFile.path(root);
        try {
            Files.createSymbolicLink(file, other);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.assumeTrue(false, "当前系统不能创建符号链接: " + e);
        }
        assertTrue(ProjectRulesFile.read(file).text().isEmpty());
        assertTrue(ProjectRuleLoader.load(root, PromptLibrary.classpathOnly()).isEmpty());
    }

    @Test
    void stripsBomAndDoesNotSplitEmojiAtLimit() throws IOException {
        Path file = ProjectRulesFile.path(root);
        String prefix = "A".repeat(ProjectRulesFile.MAX_CHARS - 1);
        Files.writeString(file, "\uFEFF" + prefix + "B");
        var exact = ProjectRulesFile.read(file);
        Assertions.assertEquals(prefix + "B", exact.text());
        assertFalse(exact.truncated());

        Files.writeString(file, "\uFEFF" + prefix + "😀");
        var clipped = ProjectRulesFile.read(file);
        Assertions.assertEquals(prefix, clipped.text());
        assertTrue(clipped.truncated());
    }

    // ---- 记忆注入：独立于约定的通道 ----

    @Test
    void loadsMemoryPerLevelAndKeepsItSeparateFromRules() throws IOException {
        Path workspace = Files.createDirectories(root.resolve("repo/worktree"));
        Files.writeString(root.resolve("MEMORY.md"), "上层记忆：浏览器工具只开回环地址");
        Files.writeString(workspace.resolve("MEMORY.md"), "工作区记忆：mvnw 先 install core 再编 server");
        Files.writeString(workspace.resolve("AGENTS.md"), "约定内容");

        String rules = ProjectRuleLoader.load(workspace, PromptLibrary.classpathOnly());
        String memory = ProjectRuleLoader.loadMemory(workspace, PromptLibrary.classpathOnly());

        // 记忆走独立通道：约定里不混入记忆，记忆里也不混入约定
        assertTrue(rules.contains("约定内容"));
        assertFalse(rules.contains("回环地址"));
        assertTrue(memory.contains("项目记忆"));
        assertTrue(memory.contains("回环地址"));
        assertTrue(memory.contains("先 install"));
        assertTrue(memory.indexOf("上层记忆") < memory.indexOf("工作区记忆"), "上层在前、工作区在后");
        assertFalse(memory.contains("约定内容"));
    }

    @Test
    void draftFileIsDeliberatelyNotInjected() throws IOException {
        Path workspace = Files.createDirectories(root.resolve("repo"));
        Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(workspace.resolve(".pilot").resolve("memory-draft.md"), "- [2026-10-31] 候选条目");

        String memory = ProjectRuleLoader.loadMemory(workspace, PromptLibrary.classpathOnly());

        assertFalse(memory.contains("候选条目"), "remember 的候选区刻意不注入：未经人工审阅");
    }

    @Test
    void boundsLongMemoryWithItsOwnBudget() throws IOException {
        Files.writeString(root.resolve("MEMORY.md"), "记".repeat(6_000));

        String memory = ProjectRuleLoader.loadMemory(root, PromptLibrary.classpathOnly());

        assertTrue(memory.contains("记忆文件过长，已截断"));
        assertTrue(memory.length() < 5_500, "记忆预算独立（4k），不与约定共用 24k");
    }

    @Test
    void loadsExternalMemoryStoreIndexAndRejectsSymlinkedLegacyMemory() throws IOException {
        Path workspace = Files.createDirectories(root.resolve("repo"));
        Path memoryRoot = root.resolve("pilot-data/memory");
        MemoryStore store = new MemoryStore(memoryRoot);
        store.addDraft(workspace, MemoryType.PROJECT, "未审草稿", "绝不能注入未审候选", "防污染");
        store.saveEntry(workspace, MemoryStore.SCOPE_PROJECT, null, MemoryType.PROJECT, "Test Rule",
            "Run mvnw verify before merge", "Keep build green");
        store.saveEntry(workspace, MemoryStore.SCOPE_USER, null, MemoryType.USER, "Lang", "Communicate in Chinese", "");

        Path outside = Files.writeString(root.resolve("secret.md"), "符号链接泄露内容");
        try {
            Files.createSymbolicLink(workspace.resolve("MEMORY.md"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            Assumptions.assumeTrue(false, "当前系统不能创建符号链接: " + e);
        }

        String memory = ProjectRuleLoader.loadMemory(workspace, memoryRoot, PromptLibrary.classpathOnly());
        assertTrue(memory.contains("test-rule"), memory);
        assertTrue(memory.contains("lang"), memory);
        assertFalse(memory.contains("绝不能注入未审候选"));
        assertFalse(memory.contains("符号链接泄露内容"));
    }
}
