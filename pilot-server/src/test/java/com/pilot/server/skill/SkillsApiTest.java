package com.pilot.server.skill;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.session.SessionService;
import com.pilot.core.util.FileTrees;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlTestConfig;

/**
 * 技能查询与管理 API：按会话工作区解析目录、预览详情、切换启用/预加载状态与安全卸载。
 */
@SpringBootTest(properties = {"pilot.store=memory", "pilot.runtime.provision=false", "pilot.web-search.local=false"})
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class SkillsApiTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-skills-api-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    SkillService skillService;
    @TempDir
    Path workspace;

    @BeforeEach
    void resetSharedDataDir() throws Exception {
        Files.deleteIfExists(DATA.resolve("skills-prefs.json"));
        FileTrees.deleteIfExists(DATA.resolve("skills"));
    }

    @Test
    void listsSessionWorkspaceSkillsWithInstallRoots() throws Exception {
        writeSkill("demo-review", "审阅当前未提交的改动。", "/review");
        Path broken = Files.createDirectories(workspace.resolve(".pilot/skills").resolve("broken"));
        Files.writeString(broken.resolve("SKILL.md"), "---\nname: broken\n---\n没有 description 的技能");
        String session = sessions.createSession("技能测试", workspace.toString()).id();

        mvc.perform(get("/api/skills").param("sessionId", session)).andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'demo-review')].command").value("/review"))
            .andExpect(jsonPath("$.available[?(@.name == 'demo-review')].source").value("project"))
            .andExpect(jsonPath("$.available[?(@.name == 'demo-review')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'demo-review')].eager").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].source").value("builtin"))
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].eager").value(false))
            .andExpect(jsonPath("$.invalid.length()").value(1)).andExpect(jsonPath("$.invalid[0].name").value("broken"))
            .andExpect(jsonPath("$.projectRoot")
                .value(workspace.resolve(".pilot/skills").toAbsolutePath().normalize().toString()))
            .andExpect(jsonPath("$.userRoot").value(DATA.resolve("skills").toString()));

        mvc.perform(get("/api/skills").param("sessionId", "missing")).andExpect(status().isNotFound());
    }

    @Test
    void freshWorkspaceProvidesBuiltinSkillsAndInstallRoots() throws Exception {
        String session = sessions.createSession("内置技能", workspace.toString()).id();
        mvc.perform(get("/api/skills").param("sessionId", session)).andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].source").value("builtin"))
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].eager").value(false))
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].source").value("builtin"))
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].eager").value(false))
            .andExpect(jsonPath("$.available[?(@.name == 'bug-triage')].source").value("builtin"))
            .andExpect(jsonPath("$.available[?(@.name == 'security-audit')].source").value("builtin"))
            .andExpect(jsonPath("$.invalid").isEmpty()).andExpect(jsonPath("$.projectRoot").isNotEmpty())
            .andExpect(jsonPath("$.userRoot").isNotEmpty());
    }

    @Test
    void discoversClaudeAndAgentsSkillsWithPilotShadowingPriority() throws Exception {
        Path claudeSkill = Files.createDirectories(workspace.resolve(".claude/skills/deploy_check"));
        Files.writeString(claudeSkill.resolve("SKILL.md"), "---\ndescription: Claude 生态技能\n---\n来自 claude");
        Path agentsShared = Files.createDirectories(workspace.resolve(".agents/skills/shared_rule"));
        Files.writeString(agentsShared.resolve("SKILL.md"), "---\ndescription: Agents 版本\n---\n来自 agents");
        Path pilotShared = Files.createDirectories(workspace.resolve(".pilot/skills/shared_rule"));
        Files.writeString(pilotShared.resolve("SKILL.md"), "---\ndescription: Pilot 优先版本\n---\n来自 pilot");

        String session = sessions.createSession("多生态技能", workspace.toString()).id();
        mvc.perform(get("/api/skills").param("sessionId", session)).andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'deploy_check')].description").value("Claude 生态技能"))
            .andExpect(jsonPath("$.available[?(@.name == 'shared_rule')].description").value("Pilot 优先版本"));
    }

    @Test
    void detailEndpointReturnsBodyAndFilesAndValidatesInput() throws Exception {
        Path dir = writeSkill("demo-detail", "带参考文档的技能。", "/detail-check");
        Files.createDirectories(dir.resolve("references"));
        Files.writeString(dir.resolve("references/checklist.md"), "- 检查项");
        String session = sessions.createSession("详情测试", workspace.toString()).id();

        mvc.perform(get("/api/skills/detail").param("name", "demo-detail").param("sessionId", session))
            .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("demo-detail"))
            .andExpect(jsonPath("$.source").value("project")).andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.eager").value(true)).andExpect(jsonPath("$.body").value("正文内容"))
            .andExpect(jsonPath("$.files[0]").value("references/checklist.md"));

        mvc.perform(get("/api/skills/detail").param("name", "code-review").param("sessionId", session))
            .andExpect(status().isOk()).andExpect(jsonPath("$.source").value("builtin"))
            .andExpect(jsonPath("$.directory").value("builtin/code-review")).andExpect(jsonPath("$.eager").value(false))
            .andExpect(jsonPath("$.body").isNotEmpty());

        mvc.perform(get("/api/skills/detail").param("name", "human-craft").param("sessionId", session))
            .andExpect(status().isOk()).andExpect(jsonPath("$.source").value("builtin"))
            .andExpect(jsonPath("$.eager").value(false))
            .andExpect(jsonPath("$.files[0]").value("references/data-concurrency.md"));

        mvc.perform(get("/api/skills/detail").param("name", "  ").param("sessionId", session))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/skills/detail").param("name", "unknown-skill").param("sessionId", session))
            .andExpect(status().isNotFound());
    }

    @Test
    void stateEndpointTogglesEnabledAndEagerWithPersistence() throws Exception {
        writeSkill("proj-toggle", "项目可切换技能。", null);
        String session = sessions.createSession("状态切换", workspace.toString()).id();

        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"code-review\",\"eager\":true,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'code-review')].eager").value(true));

        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"human-craft\",\"eager\":true,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].eager").value(true));

        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"human-craft\",\"eager\":false,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'human-craft')].eager").value(false));

        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"bug-triage\",\"enabled\":false,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'bug-triage')].enabled").value(false))
            .andExpect(jsonPath("$.available[?(@.name == 'bug-triage')].eager").value(false));

        assertTrue(skillService.catalogFor(workspace.toString()).find("bug-triage").isEmpty(),
            "禁用后运行期 catalogFor 应隐藏该技能");
        assertTrue(skillService.rawCatalogFor(workspace.toString()).find("bug-triage").isPresent(),
            "rawCatalogFor 仍应保留已禁用技能供设置页恢复");

        // 非内置技能忽略 eager 字段，保持跟随 enabled
        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"proj-toggle\",\"eager\":false,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.available[?(@.name == 'proj-toggle')].enabled").value(true))
            .andExpect(jsonPath("$.available[?(@.name == 'proj-toggle')].eager").value(true));

        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"\",\"enabled\":false,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/skills/state").contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"no-such-skill\",\"enabled\":false,\"sessionId\":\"" + session + "\"}"))
            .andExpect(status().isNotFound());
    }

    @Test
    void deleteEndpointUninstallsProjectAndUserSkillsAndRejectsBuiltinOrTraversal() throws Exception {
        Path projectDir = writeSkill("proj-remove", "待卸载项目技能。", null);
        Path userDir = Files.createDirectories(DATA.resolve("skills").resolve("user-remove"));
        Files.writeString(userDir.resolve("SKILL.md"), "---\nname: user-remove\ndescription: 待卸载用户技能。\n---\n正文");
        String session = sessions.createSession("卸载技能", workspace.toString()).id();

        mvc.perform(
            delete("/api/skills").param("name", "proj-remove").param("source", "project").param("sessionId", session))
            .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("proj-remove"))
            .andExpect(jsonPath("$.source").value("project")).andExpect(jsonPath("$.deleted").value(true));
        assertFalse(Files.exists(projectDir));

        mvc.perform(
            delete("/api/skills").param("name", "proj-remove").param("source", "project").param("sessionId", session))
            .andExpect(status().isNotFound());

        mvc.perform(
            delete("/api/skills").param("name", "user-remove").param("source", "user").param("sessionId", session))
            .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
        assertFalse(Files.exists(userDir));

        mvc.perform(
            delete("/api/skills").param("name", "code-review").param("source", "builtin").param("sessionId", session))
            .andExpect(status().isBadRequest());
        mvc.perform(
            delete("/api/skills").param("name", "../escape").param("source", "project").param("sessionId", session))
            .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/skills").param("name", " ").param("source", "project").param("sessionId", session))
            .andExpect(status().isBadRequest());
    }

    private Path writeSkill(String name, String description, String command) throws Exception {
        Path dir = Files.createDirectories(workspace.resolve(".pilot/skills").resolve(name));
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: " + description
            + (command == null ? "" : "\ncommand: " + command) + "\n---\n正文内容");
        return dir;
    }
}
