package com.pilot.server.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillManifest;
import com.pilot.core.skill.SkillSource;
import com.pilot.core.tool.agent.UseSkillTool;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.store.PilotDataDir;

class SkillServiceTest {
    @TempDir
    Path workspace;
    @TempDir
    Path dataRoot;
    @TempDir
    Path externalDir;

    private PilotDataDir dataDir;

    @BeforeEach
    void setUp() {
        dataDir = new PilotDataDir(dataRoot.toString());
    }

    private SkillService service(boolean includeBuiltins) {
        var agent = new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false);
        return new SkillService(new SkillProperties(true, null, includeBuiltins), agent, dataDir);
    }

    private Path writeSkill(Path root, String name, String description, String command) throws IOException {
        Path dir = Files.createDirectories(root.resolve(name));
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: " + description
            + (command == null ? "" : "\ncommand: " + command) + "\n---\n正文：" + name, StandardCharsets.UTF_8);
        return dir;
    }

    @Test
    void builtinsAreOnDemandByDefaultAndCatalogTextStaysCompact() throws IOException {
        writeSkill(workspace.resolve(".pilot").resolve("skills"), "proj-lint", "项目代码检查。", "/proj-lint");
        writeSkill(dataDir.file("skills"), "user-notes", "个人笔记整理。", null);

        SkillService skills = service(true);
        SkillCatalog catalog = skills.catalogFor(workspace.toString());
        long onDemandBuiltins =
            catalog.list().stream().filter(m -> m.source() == SkillSource.BUILTIN && !m.defaultEager()).count();
        assertTrue(onDemandBuiltins > 0, "应包含默认按需内置技能");

        SkillManifest projectManifest = catalog.find("proj-lint").orElseThrow().manifest();
        SkillManifest userManifest = catalog.find("user-notes").orElseThrow().manifest();
        SkillManifest builtinManifest = catalog.find("code-review").orElseThrow().manifest();
        SkillManifest humanCraftManifest = catalog.find("human-craft").orElseThrow().manifest();

        assertTrue(skills.isEnabled(projectManifest));
        assertTrue(skills.isEager(projectManifest));
        assertTrue(skills.isEnabled(userManifest));
        assertTrue(skills.isEager(userManifest));
        assertTrue(skills.isEnabled(builtinManifest));
        assertFalse(skills.isEager(builtinManifest), "未声明 eager 的内置技能默认按需发现，不常驻系统提示词");
        assertFalse(skills.isEager(humanCraftManifest), "human-craft 默认按需加载，不常驻系统提示词");

        String text = skills.catalogText(catalog);
        assertTrue(text.contains("- proj-lint：项目代码检查。（快捷命令 /proj-lint）"));
        assertTrue(text.contains("- user-notes：个人笔记整理。"));
        assertFalse(text.contains("- human-craft："), "默认按需内置技能不应逐行展开");
        assertFalse(text.contains("[禁止]"), "系统提示词目录段不得提前注入正文");
        assertFalse(text.contains("- code-review："), "未置顶内置技能不应逐行展开");
        assertTrue(text.contains("- （内置技能库另有 " + onDemandBuiltins + " 个按需技能未预加载；"), text);

        var tool = new UseSkillTool(() -> skills.catalogFor(workspace.toString()));
        assertTrue(tool.execute(Map.of("query", "security")).contains("security-audit"));
        assertTrue(tool.execute(Map.of("name", "code-review")).contains("代码审阅"));
    }

    @Test
    void catalogTextMatchesOriginalFormatWhenNoOnDemandSkillsExist() throws IOException {
        writeSkill(workspace.resolve(".pilot").resolve("skills"), "demo", "项目演示。", "/demo");
        SkillService skills = service(false);
        String text = skills.catalogText(skills.catalogFor(workspace.toString()));
        assertEquals("- demo：项目演示。（快捷命令 /demo）", text);
    }

    @Test
    void pinningBuiltinMakesItEagerAndPersistsAcrossReload() {
        SkillService skills = service(true);
        SkillCatalog before = skills.catalogFor(workspace.toString());
        long onDemandBuiltins =
            before.list().stream().filter(m -> m.source() == SkillSource.BUILTIN && !m.defaultEager()).count();

        skills.skillState("code-review", null, true);

        SkillService reloaded = service(true);
        SkillCatalog after = reloaded.catalogFor(workspace.toString());
        assertTrue(reloaded.isEager(after.find("code-review").orElseThrow().manifest()), "置顶状态应持久化并在重启后保留");
        String text = reloaded.catalogText(after);
        assertTrue(text.contains("- code-review："), "置顶后内置技能应进入常驻目录");
        assertTrue(text.contains("内置技能库另有 " + (onDemandBuiltins - 1) + " 个按需技能未预加载"), text);

        reloaded.skillState("code-review", null, false);
        SkillService unpinned = service(true);
        assertFalse(
            unpinned.isEager(unpinned.catalogFor(workspace.toString()).find("code-review").orElseThrow().manifest()));
    }

    @Test
    void defaultEagerBuiltinCanBeUnpinnedRepinnedAndSupportsLegacyPrefsJson() throws IOException {
        // 兼容旧版 skills-prefs.json（无 unpinnedBuiltins 字段）
        Files.createDirectories(dataDir.root());
        Files.writeString(dataDir.file("skills-prefs.json"),
            "{\"pinnedBuiltins\":[\"code-review\"],\"disabledSkills\":[]}", StandardCharsets.UTF_8);

        SkillService skills = service(true);
        SkillCatalog initial = skills.catalogFor(workspace.toString());
        assertFalse(skills.isEager(initial.find("human-craft").orElseThrow().manifest()), "human-craft 默认按需加载");
        assertTrue(skills.isEager(initial.find("code-review").orElseThrow().manifest()));

        SkillManifest defaultEagerManifest = new SkillManifest("custom-eager", "默认常驻技能。", null, null, List.of(),
            List.of(), List.of(), null, SkillSource.BUILTIN, true);
        assertTrue(skills.isEager(defaultEagerManifest));

        // 用户取消默认常驻并落盘持久化
        skills.skillState("custom-eager", null, false);
        SkillService afterUnpin = service(true);
        assertFalse(afterUnpin.isEager(defaultEagerManifest));

        // 用户可重新置顶恢复常驻
        afterUnpin.skillState("custom-eager", null, true);
        SkillService afterRepin = service(true);
        assertTrue(afterRepin.isEager(defaultEagerManifest));

        // 默认按需的 human-craft 仍支持用户手动置顶并持久化，再取消回按需
        long onDemandBefore =
            initial.list().stream().filter(m -> m.source() == SkillSource.BUILTIN && !skills.isEager(m)).count();
        afterRepin.skillState("human-craft", null, true);
        SkillService afterPinHumanCraft = service(true);
        SkillCatalog pinnedCatalog = afterPinHumanCraft.catalogFor(workspace.toString());
        assertTrue(afterPinHumanCraft.isEager(pinnedCatalog.find("human-craft").orElseThrow().manifest()));
        String pinnedText = afterPinHumanCraft.catalogText(pinnedCatalog);
        assertTrue(pinnedText.contains("- human-craft："));
        assertTrue(pinnedText.contains("内置技能库另有 " + (onDemandBefore - 1) + " 个按需技能未预加载"), pinnedText);

        afterPinHumanCraft.skillState("human-craft", null, false);
        SkillService afterUnpinHumanCraft = service(true);
        SkillCatalog reloaded = afterUnpinHumanCraft.catalogFor(workspace.toString());
        assertFalse(afterUnpinHumanCraft.isEager(reloaded.find("human-craft").orElseThrow().manifest()));
        assertFalse(afterUnpinHumanCraft.catalogText(reloaded).contains("- human-craft："));
    }

    @Test
    void disablingHidesFromCatalogForAndUseSkillWhileVisibleInRawCatalog() throws IOException {
        writeSkill(workspace.resolve(".pilot").resolve("skills"), "team-check", "团队自检。", null);
        SkillService skills = service(true);
        long onDemandBuiltins = skills.rawCatalogFor(workspace.toString()).list().stream()
            .filter(m -> m.source() == SkillSource.BUILTIN && !m.defaultEager()).count();

        skills.skillState("bug-triage", false, null);
        skills.skillState("team-check", false, null);

        SkillCatalog raw = skills.rawCatalogFor(workspace.toString());
        assertTrue(raw.find("bug-triage").isPresent());
        assertTrue(raw.find("team-check").isPresent());
        assertFalse(skills.isEnabled("bug-triage"));
        assertFalse(skills.isEnabled("team-check"));
        assertFalse(skills.isEager(raw.find("team-check").orElseThrow().manifest()));

        SkillCatalog active = skills.catalogFor(workspace.toString());
        assertTrue(active.find("bug-triage").isEmpty());
        assertTrue(active.find("team-check").isEmpty());
        assertTrue(skills.catalogText(active).contains("内置技能库另有 " + (onDemandBuiltins - 1) + " 个按需技能未预加载"));

        var tool = new UseSkillTool(() -> skills.catalogFor(workspace.toString()));
        assertTrue(tool.execute(Map.of("name", "bug-triage")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("name", "team-check")).startsWith("ERROR:"));
        assertFalse(tool.execute(Map.of("query", "*")).contains("bug-triage"));

        // 对已禁用的内置技能开启 eager=true 会自动恢复启用并置顶
        skills.skillState("bug-triage", null, true);
        assertTrue(skills.isEnabled("bug-triage"));
        assertTrue(skills.isEager(skills.catalogFor(workspace.toString()).find("bug-triage").orElseThrow().manifest()));
    }

    @Test
    void corruptPreferencesFileFallsBackGracefully() throws IOException {
        Files.createDirectories(dataDir.root());
        Files.writeString(dataDir.file("skills-prefs.json"), "{broken-json", StandardCharsets.UTF_8);

        SkillPreferencesStore store = new SkillPreferencesStore(dataDir);
        assertEquals(SkillPreferencesStore.SkillPreferences.EMPTY, store.load());

        SkillService skills = service(true);
        assertTrue(skills.isEnabled("code-review"));
        assertFalse(
            skills.isEager(skills.catalogFor(workspace.toString()).find("code-review").orElseThrow().manifest()));
    }

    @Test
    void uninstallDeletesProjectAltProjectAndUserSkillsAndCleansPrefs() throws IOException {
        Path projectSkill = writeSkill(workspace.resolve(".pilot").resolve("skills"), "proj-one", "项目一。", null);
        Files.createDirectories(projectSkill.resolve("references"));
        Files.writeString(projectSkill.resolve("references").resolve("guide.md"), "doc", StandardCharsets.UTF_8);
        Path claudeSkill = writeSkill(workspace.resolve(".claude").resolve("skills"), "claude-one", "兼容目录技能。", null);
        Path userSkill = writeSkill(dataDir.file("skills"), "user-one", "用户技能。", null);

        SkillService skills = service(true);
        skills.skillState("proj-one", false, null);
        assertFalse(skills.isEnabled("proj-one"));

        assertTrue(skills.uninstall(workspace.toString(), "proj-one", "project"));
        assertFalse(Files.exists(projectSkill));
        assertTrue(skills.isEnabled("proj-one"), "卸载后应清理残留偏好记录");
        assertFalse(skills.uninstall(workspace.toString(), "proj-one", "project"));

        assertTrue(skills.uninstall(workspace.toString(), "claude-one", "project"));
        assertFalse(Files.exists(claudeSkill));

        assertTrue(skills.uninstall(workspace.toString(), "user-one", "user"));
        assertFalse(Files.exists(userSkill));
    }

    @Test
    void uninstallRejectsBuiltinsInvalidNamesAndPreservesSymlinkTarget() throws IOException {
        SkillService skills = service(true);
        assertThrows(IllegalArgumentException.class,
            () -> skills.uninstall(workspace.toString(), "code-review", "builtin"));
        assertThrows(IllegalArgumentException.class, () -> skills.uninstall(workspace.toString(), "demo", "unknown"));
        assertThrows(IllegalArgumentException.class,
            () -> skills.uninstall(workspace.toString(), "../outside", "project"));
        assertThrows(IllegalArgumentException.class, () -> skills.uninstall(workspace.toString(), "a/b", "project"));
        assertThrows(IllegalArgumentException.class, () -> skills.uninstall(workspace.toString(), "BadName", "user"));

        Path outsideSkill = writeSkill(externalDir, "real-target", "外部技能。", null);
        Path outsideSecret = outsideSkill.resolve("keep.txt");
        Files.writeString(outsideSecret, "must-survive", StandardCharsets.UTF_8);

        Path projectSkillsRoot = Files.createDirectories(workspace.resolve(".pilot").resolve("skills"));
        Path link = projectSkillsRoot.resolve("linked_skill");
        try {
            Files.createSymbolicLink(link, outsideSkill);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "本机不支持创建符号链接");
            return;
        }

        assertTrue(skills.uninstall(workspace.toString(), "linked_skill", "project"));
        assertFalse(Files.exists(link));
        assertTrue(Files.isRegularFile(outsideSecret), "卸载符号链接技能时不得穿透删除外部目标目录");
    }

    @Test
    void discoversUserCompatSkillsWithPilotUserAndProjectPriority() throws IOException {
        Path fakeHome = externalDir.resolve("fake-home");
        writeSkill(fakeHome.resolve(".agents").resolve("skills"), "ego-browser", "外部 Ego Lite 技能。", null);
        writeSkill(fakeHome.resolve(".claude").resolve("skills"), "claude-global", "Claude 全局技能。", null);
        writeSkill(fakeHome.resolve(".agents").resolve("skills"), "shared-skill", "来自 ~/.agents/skills。", null);
        writeSkill(dataDir.file("skills"), "shared-skill", "来自 Pilot 用户库。", null);

        var agent = new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false);
        SkillService compatEnabled = new SkillService(new SkillProperties(true, null, true, true), agent, dataDir,
            new SkillPreferencesStore(dataDir), fakeHome);
        SkillCatalog catalog = compatEnabled.catalogFor(workspace.toString());

        assertEquals(SkillSource.USER, catalog.find("ego-browser").orElseThrow().manifest().source());
        assertEquals("外部 Ego Lite 技能。", catalog.find("ego-browser").orElseThrow().manifest().description());
        assertEquals(SkillSource.USER, catalog.find("claude-global").orElseThrow().manifest().source());
        assertEquals("来自 Pilot 用户库。", catalog.find("shared-skill").orElseThrow().manifest().description(),
            "Pilot 自身用户目录应优先于 ~/.agents/skills");
        assertFalse(compatEnabled.isEager(catalog.find("ego-browser").orElseThrow().manifest()),
            "外部兼容目录技能默认按需发现，不得在首轮常驻展开");
        assertFalse(compatEnabled.isEager(catalog.find("claude-global").orElseThrow().manifest()),
            "外部 ~/.claude/skills 技能默认按需发现，不得在首轮常驻展开");
        assertTrue(compatEnabled.isEager(catalog.find("shared-skill").orElseThrow().manifest()),
            "Pilot 自身用户目录技能仍保持默认常驻");
        String catalogText = compatEnabled.catalogText(catalog);
        assertFalse(catalogText.contains("- ego-browser："), "首轮技能目录不得展开外部 ego-browser 描述");
        assertFalse(catalogText.contains("- claude-global："), "首轮技能目录不得展开外部 claude-global 描述");
        assertTrue(catalogText.contains("- shared-skill："), catalogText);
        assertTrue(catalogText.contains("本机兼容目录另有 2 个扩展技能未预加载"), catalogText);
        assertFalse(compatEnabled.uninstall(workspace.toString(), "claude-global", "user"),
            "卸载用户技能不得误删外部 ~/.claude/skills 中的全局技能");

        SkillService compatDisabled = new SkillService(new SkillProperties(true, null, false, false), agent, dataDir,
            new SkillPreferencesStore(dataDir), fakeHome);
        assertTrue(compatDisabled.catalogFor(workspace.toString()).find("claude-global").isEmpty(),
            "关闭 discoverUserCompat 时不应扫描外部全局技能目录");
    }
}
