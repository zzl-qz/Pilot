package com.pilot.core.tool.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillSource;

class UseSkillToolTest {
    @TempDir
    Path dir;

    private SkillCatalog oneSkill() throws IOException {
        Path root = Files.createDirectories(dir.resolve("skills"));
        Path skill = Files.createDirectories(root.resolve("commit-review"));
        Files.writeString(skill.resolve("SKILL.md"), """
            ---
            name: commit-review
            description: 审阅未提交改动并按风险输出问题清单。
            command: /review
            ---
            ## 流程
            1. 先看 git status
            2. 按 references/risk-checklist.md 检查
            """);
        Files.createDirectories(skill.resolve("references"));
        Files.writeString(skill.resolve("references/risk-checklist.md"), "- 高风险：改动公共接口");
        return SkillCatalog.scan(List.of(new SkillCatalog.Root(root, SkillSource.USER)));
    }

    @Test
    void isReadOnlyToolWithExternalDescription() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        assertEquals("use_skill", tool.name());
        assertTrue(tool.readOnly(), "技能是知识：读知识不需要审批，READ_ONLY 全放行");
        assertFalse(tool.parameters().isEmpty());
        assertFalse(tool.description().isBlank(), "描述来自 prompts/tools/use_skill.md");
    }

    @Test
    void missingNameAndQueryArgsFail() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        assertEquals("ERROR: 请提供 name（加载指定技能）或 query（检索可用技能）参数。", tool.execute(Map.of()));
        assertEquals("ERROR: 请提供 name（加载指定技能）或 query（检索可用技能）参数。",
            tool.execute(new UseSkillTool.Args("  ", null, "  ")));
    }

    @Test
    void twoArgConstructorRemainsCompatible() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        String body = tool.execute(new UseSkillTool.Args("commit-review", null));
        assertTrue(body.contains("## 流程"));
        assertEquals("- 高风险：改动公共接口",
            tool.execute(new UseSkillTool.Args("commit-review", "references/risk-checklist.md")));
    }

    @Test
    void unknownSkillEchoesAvailableNamesOrHintsCandidates() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        String miss = tool.execute(Map.of("name", "no-such-skill"));
        assertTrue(miss.startsWith("ERROR: 未知技能 no-such-skill；可用技能："));
        assertTrue(miss.contains("commit-review"), "错误信息要回显可用名单供模型修正");

        String hint = tool.execute(Map.of("name", "REVIEW"));
        assertTrue(hint.startsWith("ERROR: 未知技能 REVIEW；可能想找："));
        assertTrue(hint.contains("commit-review"), "大小写无关模糊命中时应提示候选技能");
    }

    @Test
    void querySearchesByKeywordAndRanksMatchesAndSources() throws IOException {
        Path project = Files.createDirectories(dir.resolve("project-skills"));
        Path user = Files.createDirectories(dir.resolve("user-skills"));
        writeSkill(project, "deploy-audit", "发布前检查清单与审阅步骤。", "/deploy-check");
        writeSkill(project, "notes-helper", "辅助整理日常会议纪要，偶尔提及 security。", null);
        writeSkill(user, "personal-audit", "个人审阅经验总结。", "/personal-check");

        SkillCatalog catalog = SkillCatalog.scan(
            List.of(new SkillCatalog.Root(project, SkillSource.PROJECT), new SkillCatalog.Root(user, SkillSource.USER)),
            true);
        var tool = new UseSkillTool(catalog);

        String auditResult = tool.execute(Map.of("query", "audit"));
        assertTrue(auditResult.contains("调用 use_skill(name=\"...\") 加载完整指引。"));
        int projectPos = auditResult.indexOf("- deploy-audit（项目，/deploy-check）");
        int userPos = auditResult.indexOf("- personal-audit（用户，/personal-check）");
        int builtinPos = auditResult.indexOf("- security-audit（内置");
        assertTrue(projectPos >= 0 && userPos > projectPos && builtinPos > userPos,
            "同级命中下排序应满足 项目 > 用户 > 内置：\n" + auditResult);

        String securityResult = tool.execute(Map.of("query", "security"));
        int exactPrefixPos = securityResult.indexOf("- security-audit（内置");
        int descOnlyPos = securityResult.indexOf("- notes-helper（项目）");
        assertTrue(exactPrefixPos >= 0 && descOnlyPos > exactPrefixPos, "名称前缀命中应排在仅描述命中之前：\n" + securityResult);

        String commandPrefixResult = tool.execute(Map.of("query", "review"));
        assertTrue(commandPrefixResult.contains("- code-review（内置，/review-code）"),
            "应支持通过快捷命令关键词检索到内置技能：\n" + commandPrefixResult);

        String noMatch = tool.execute(Map.of("query", "nonexistent-keyword-xyz"));
        assertEquals("未找到匹配「nonexistent-keyword-xyz」的技能；可换关键词或传 query=\"*\" 查看全部可用技能。", noMatch);
    }

    @Test
    void queryWildcardListsAllAndCapsAtThirtyLines() throws IOException {
        Path project = Files.createDirectories(dir.resolve("many-skills"));
        for (int i = 0; i < 35; i++) {
            writeSkill(project, String.format("item-%02d", i), "第 " + i + " 个测试技能。", null);
        }
        var tool = new UseSkillTool(SkillCatalog.scan(List.of(new SkillCatalog.Root(project, SkillSource.PROJECT))));

        String star = tool.execute(Map.of("query", "*"));
        long itemLines = star.lines().filter(line -> line.startsWith("- item-")).count();
        assertEquals(30, itemLines, "检索结果最多显示 30 条");
        assertTrue(star.contains("共匹配 35 个技能"));
        assertTrue(star.contains("调用 use_skill(name=\"...\") 加载完整指引。"));

        String all = tool.execute(Map.of("query", "ALL"));
        assertEquals(star, all, "query=\"all\" 与 query=\"*\" 语义一致");
    }

    @Test
    void catalogFilterPreservesInvalidEntriesAndHidesFilteredSkills() throws IOException {
        Path root = Files.createDirectories(dir.resolve("filter-skills"));
        writeSkill(root, "alpha", "保留的技能。", null);
        writeSkill(root, "beta", "待隐藏的技能。", null);
        Path broken = Files.createDirectories(root.resolve("broken"));
        Files.writeString(broken.resolve("SKILL.md"), "---\nname: broken\n---\n缺少 description");

        SkillCatalog raw = SkillCatalog.scan(List.of(new SkillCatalog.Root(root, SkillSource.PROJECT)));
        SkillCatalog filtered = raw.filter(manifest -> !"beta".equals(manifest.name()));

        assertEquals(1, filtered.list().size());
        assertEquals("alpha", filtered.list().getFirst().name());
        assertEquals(raw.invalid(), filtered.invalid(), "filter 必须保留 invalid 诊断清单");

        var tool = new UseSkillTool(filtered);
        assertTrue(tool.execute(Map.of("name", "alpha")).contains("alpha 正文"));
        assertTrue(tool.execute(Map.of("name", "beta")).startsWith("ERROR: 未知技能 beta"));
        assertFalse(tool.execute(Map.of("query", "*")).contains("beta"));
    }

    private void writeSkill(Path root, String name, String description, String command) throws IOException {
        Path skill = Files.createDirectories(root.resolve(name));
        Files.writeString(skill.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: " + description
            + (command == null ? "" : "\ncommand: " + command) + "\n---\n" + name + " 正文");
    }

    @Test
    void loadsBodyWithFileFooter() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        String result = tool.execute(Map.of("name", "commit-review"));
        assertTrue(result.contains("## 流程"));
        assertFalse(result.contains("description:"), "frontmatter 不能进正文");
        assertTrue(result.contains("references/risk-checklist.md"), "正文尾部要附文件清单，作为第三层的发现入口");
    }

    @Test
    void readsReferenceFileAndEchoesFilesOnMiss() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        String result = tool.execute(Map.of("name", "commit-review", "file", "references/risk-checklist.md"));
        assertEquals("- 高风险：改动公共接口", result);
        String missed = tool.execute(Map.of("name", "commit-review", "file", "references/missing.md"));
        assertTrue(missed.startsWith("ERROR:"));
        assertTrue(missed.contains("references/risk-checklist.md"), "文件未命中时回显目录内可用文件");
    }

    @Test
    void traversalOutsideSkillDirectoryIsRejected() throws IOException {
        var tool = new UseSkillTool(oneSkill());
        assertTrue(tool.execute(Map.of("name", "commit-review", "file", "../outside.md")).startsWith("ERROR:"));
        assertTrue(tool.execute(Map.of("name", "commit-review", "file", "/etc/passwd")).startsWith("ERROR:"));
    }

    @Test
    void builtinSkillExposesReferencesAndLoadsThemOnDemand() {
        var tool = new UseSkillTool(SkillCatalog.scan(List.of(), true));
        String body = tool.execute(Map.of("name", "human-craft"));
        assertTrue(body.contains("[禁止]"));
        assertTrue(body.contains("references/java.md"));
        assertTrue(body.contains("references/typescript.md"));
        String tsRef = tool.execute(Map.of("name", "human-craft", "file", "references/typescript.md"));
        assertTrue(tsRef.contains("unknown"));
        assertTrue(tsRef.contains("AbortSignal"));
    }

    @Test
    void emptyCatalogYieldsUnknownSkill() {
        var tool = new UseSkillTool(SkillCatalog.EMPTY);
        assertTrue(tool.execute(Map.of("name", "anything")).contains("（无）"));
    }
}
