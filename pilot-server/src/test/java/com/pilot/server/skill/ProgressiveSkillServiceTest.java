package com.pilot.server.skill;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.skill.Skill;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.store.PilotDataDir;

class ProgressiveSkillServiceTest {
    @TempDir
    Path root;

    @Test
    void discoversAgentSkillsDirectoryAndIncludesScriptsOnSlashActivation() throws Exception {
        Path workspace = Files.createDirectories(root.resolve("ws"));
        Path skillDir = Files.createDirectories(workspace.resolve(".agent/skills/release-check/scripts"));
        Files.writeString(workspace.resolve(".agent/skills/release-check/SKILL.md"), """
            ---
            name: release-check
            description: 发布前自动化检查：准备发版或打标签前使用。
            command: /release-check
            ---
            运行 scripts/verify.mjs 完成发布检查。
            """);
        Files.writeString(skillDir.resolve("verify.mjs"), "console.log('verified');\n");

        SkillService service = new SkillService(new SkillProperties(true, null),
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false),
            new PilotDataDir(root.resolve("data").toString()));

        SkillCatalog catalog = service.catalogFor(workspace.toString());
        Skill found = catalog.find("release-check").orElseThrow();
        assertFalse(found.isBodyLoaded(), "仅列出目录时不应提前把 SKILL.md 正文灌入内存");
        assertFalse(found.isFilesLoaded(), "仅列出目录时不应提前扫描 scripts/ 目录");

        String catalogPrompt = service.catalogText(catalog);
        assertTrue(catalogPrompt.contains("release-check"));
        assertFalse(catalogPrompt.contains("运行 scripts/verify.mjs"), "系统提示词目录段只能注入元数据，不得全量注入正文");

        String activated = service.activateText(catalog, "release-check");
        assertNotNull(activated);
        assertTrue(activated.contains("运行 scripts/verify.mjs"));
        assertTrue(activated.contains("scripts/verify.mjs"), "显式激活技能时应带出附属 scripts/ 资源清单");
    }
}
