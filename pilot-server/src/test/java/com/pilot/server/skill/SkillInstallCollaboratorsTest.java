package com.pilot.server.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.json.JsonMapper;

/**
 * 技能模块协作者与边界校验单测：覆盖 SkillInstallStaging、SkillGitCloner、SkillPreferencesStore、
 * SkillsController 全部接口路径与构造空参断言（无本地回环端口依赖，跨平台稳定执行）。
 */
class SkillInstallCollaboratorsTest {

    @TempDir
    Path temp;

    @Test
    void repoNameOfExtractsSafeDirectoryNameAcrossUrlAndLocalForms() {
        assertEquals("pilot-skills", SkillInstallStaging
            .repoNameOf(new SkillInstallSource(true, "https://github.com/team/pilot-skills.git", null, "")));
        assertEquals("pilot-skills", SkillInstallStaging
            .repoNameOf(new SkillInstallSource(true, "https://github.com/team/pilot-skills///", null, "")));
        assertEquals("repository",
            SkillInstallStaging.repoNameOf(new SkillInstallSource(true, "https://github.com/", null, "")));
        assertEquals("local-pack", SkillInstallStaging
            .repoNameOf(new SkillInstallSource(false, temp.resolve("local-pack").toString(), null, "")));
    }

    @Test
    void copyTreeStripsGitAndEnforcesByteLimit() throws IOException {
        Path from = Files.createDirectories(temp.resolve("src-skill"));
        Files.createDirectories(from.resolve(".git"));
        Files.writeString(from.resolve(".git/HEAD"), "ref: main");
        Files.writeString(from.resolve("SKILL.md"), "---\ndescription: demo\n---\nbody");

        Path to = temp.resolve("dst-skill");
        SkillInstallStaging.copyTree(from, to, "测试来源", 10, 1024 * 1024);
        assertTrue(Files.isRegularFile(to.resolve("SKILL.md")));
        assertFalse(Files.exists(to.resolve(".git")));

        Path tooLarge = temp.resolve("too-large");
        assertThrows(IOException.class, () -> SkillInstallStaging.copyTree(from, tooLarge, "测试来源", 10, 4));
    }

    @Test
    void copyTreeRejectsSymlinksWhenSupported() throws IOException {
        Path linkedFrom = Files.createDirectories(temp.resolve("linked-src"));
        Path external = Files.writeString(temp.resolve("external.txt"), "secret");
        Path symlink = linkedFrom.resolve("leak.txt");
        try {
            Files.createSymbolicLink(symlink, external);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "本机不支持创建符号链接");
            return;
        }
        assertThrows(IOException.class,
            () -> SkillInstallStaging.copyTree(linkedFrom, temp.resolve("linked-dst"), "测试来源", 10, 1024 * 1024));
    }

    @Test
    void gitClonerRejectsLoopbackRemoteBeforeSpawningProcess() {
        SkillGitCloner cloner = new SkillGitCloner();
        var error = assertThrows(SkillInstallService.InstallException.class,
            () -> cloner.clone("http://127.0.0.1/team/repo.git", temp.resolve("cloned"), null, ""));
        assertTrue(error.getMessage().contains("安全策略拒绝"));
    }

    @Test
    void preferencesStoreRoundTripsPojoAndChecksConstructorArguments() {
        assertThrows(IllegalArgumentException.class, () -> new SkillPreferencesStore(null));

        PilotDataDir dataDir = new PilotDataDir(temp.resolve("data").toString());
        SkillPreferencesStore store = new SkillPreferencesStore(dataDir);
        assertEquals(SkillPreferencesStore.SkillPreferences.EMPTY, store.load());

        store.update("Code-Review", true, true);
        store.setEnabled("Legacy-Skill", false);
        SkillPreferencesStore reloaded = new SkillPreferencesStore(dataDir);
        SkillPreferencesStore.SkillPreferences prefs = reloaded.load();
        assertEquals(Set.of("code-review"), prefs.pinnedBuiltins());
        assertEquals(Set.of("legacy-skill"), prefs.disabledSkills());

        assertEquals(prefs, reloaded.remove("not-existing"));
        SkillPreferencesStore.SkillPreferences afterRemove = reloaded.remove("code-review");
        assertTrue(afterRemove.pinnedBuiltins().isEmpty());
        assertEquals(Set.of("legacy-skill"), afterRemove.disabledSkills());
    }

    @Test
    void skillsControllerCoversListDetailStatePreviewInstallAndDelete() throws IOException {
        Path workspace = Files.createDirectories(temp.resolve("ctrl-workspace"));
        Path sourceDir = Files.createDirectories(temp.resolve("ctrl-source/demo-skill"));
        Files.writeString(sourceDir.resolve("SKILL.md"),
            "---\nname: demo-skill\ndescription: 控制器单测技能。\ncommand: /demo\n---\n技能正文");
        PilotDataDir dataDir = new PilotDataDir(temp.resolve("ctrl-data").toString());
        AgentProperties agentProps =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 8, 3, 5, 300, 1, 60_000, false);
        SkillService skills = new SkillService(new SkillProperties(true, null), agentProps, dataDir);
        SkillInstallService installer = new SkillInstallService(skills, dataDir);
        SessionService sessions = new SessionService();
        String sessionId = sessions.createSession("控制器测试", workspace.toString()).id();
        SkillsController controller = new SkillsController(skills, installer, sessions);

        // preview -> install -> list -> detail -> updateState -> delete
        var previewResp = controller.preview(new SkillsController.PreviewRequest(sourceDir.toString(), sessionId));
        assertNotNull(previewResp.getBody());
        assertEquals("local", previewResp.getBody().kind());
        assertEquals(1, previewResp.getBody().candidates().size());

        var installResp = controller.install(new SkillsController.InstallRequest(previewResp.getBody().token(),
            List.of("demo-skill"), "project", sessionId, false));
        assertNotNull(installResp.getBody());
        assertEquals("installed", installResp.getBody().results().getFirst().status());

        var listed = controller.list(sessionId);
        assertTrue(listed.available().stream().anyMatch(item -> "demo-skill".equals(item.name()) && item.enabled()));

        var detail = controller.detail("demo-skill", sessionId);
        assertEquals("demo-skill", detail.name());
        assertEquals("project", detail.source());
        assertTrue(detail.body().contains("技能正文"));

        var updated =
            controller.updateState(new SkillsController.SkillStateRequest("demo-skill", false, false, sessionId));
        assertTrue(updated.available().stream().anyMatch(item -> "demo-skill".equals(item.name()) && !item.enabled()));

        var deleted = controller.delete("demo-skill", "project", sessionId);
        assertTrue(deleted.deleted());
        assertFalse(Files.exists(workspace.resolve(".pilot/skills/demo-skill")));

        // 参数校验分支
        assertEquals(HttpStatus.BAD_REQUEST,
            assertThrows(ResponseStatusException.class, () -> controller.detail(" ", sessionId)).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND,
            assertThrows(ResponseStatusException.class, () -> controller.detail("missing-skill", sessionId))
                .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
            () -> controller.install(new SkillsController.InstallRequest("tok", List.of("x"), "bad", sessionId, false)))
            .getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
            () -> controller.delete("code-review", "builtin", sessionId)).getStatusCode());
    }

    @Test
    void constructorsRejectNullDependenciesWithIllegalArgumentException() {
        PilotDataDir dataDir = new PilotDataDir(temp.resolve("data-check").toString());
        AgentProperties agentProps =
            new AgentProperties(temp.toString(), PermissionMode.READ_ONLY, 8, 3, 5, 300, 1, 60_000, false);
        SkillProperties skillProps = new SkillProperties(true, null);
        SkillService skills = new SkillService(skillProps, agentProps, dataDir);
        SkillInstallService installer = new SkillInstallService(skills, dataDir);

        assertThrows(IllegalArgumentException.class, () -> new SkillService(null, agentProps, dataDir));
        assertThrows(IllegalArgumentException.class, () -> new SkillService(skillProps, null, dataDir));
        assertThrows(IllegalArgumentException.class, () -> new SkillInstallService(null, dataDir));
        assertThrows(IllegalArgumentException.class, () -> new SkillInstallService(skills, null));
        assertThrows(IllegalArgumentException.class,
            () -> new SkillInstallService(skills, dataDir, null, 1000, 10, 1024, 10, 1024));
        assertThrows(IllegalArgumentException.class, () -> new SkillDownloader(null));
        assertThrows(IllegalArgumentException.class, () -> new SkillsController(null, installer, null));
        assertThrows(IllegalArgumentException.class,
            () -> new InstallSkillTool(null, skills, JsonMapper.builder().build(), null));
    }
}
