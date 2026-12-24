package com.pilot.core.prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ToolDefinition;

class PromptLibraryTest {

    private static final Map<String, String> VARS = Map.of("platform", "Windows 11", "today", "2026-10-27", "workspace",
        "pilot", "skills", "- commit-review：审阅未提交改动");

    @Test
    void deepSeekCodingGuidanceKeepsApprovalAndVerificationBeforeCompletion() {
        String guidance = PromptLibrary.classpathOnly().render("model/deepseek-coding", Map.of());
        assertTrue(guidance.contains("只读"));
        assertTrue(guidance.contains("classify_request"));
        assertTrue(guidance.contains("PLANNING"));
        assertTrue(guidance.contains("审批"));
        assertTrue(guidance.contains("验证"));
        assertTrue(guidance.contains("未通过"));
        assertTrue(guidance.contains("直接答复"));
    }

    @Test
    void modelGuidanceFollowsTheActualProviderAndNeedsTheCodingWorkflow() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        var tools = List.of("read_file", "edit_file", "classify_request", "request_plan_approval").stream()
            .map(name -> new ToolDefinition(name, name, Map.of())).toList();
        String base = prompts.system(VARS);
        ModelProfile deepSeek =
            ModelProfile.resolve(null, "relay-model", "deepseek", null, null, null, null, null, null);
        String guided = prompts.withModelGuidance(base, deepSeek, tools);
        assertEquals(base + "\n\n" + prompts.get("model/deepseek-coding").strip(), guided);
        assertEquals(guided, prompts.withModelGuidance(guided, deepSeek, tools));
        assertEquals(base, prompts.withModelGuidance(base, deepSeek, List.of()));
        assertEquals(base, prompts.withModelGuidance(base, deepSeek, tools.subList(0, 2)));
        assertEquals(base, prompts.withModelGuidance(base, deepSeek, null));
        assertEquals(base, prompts.withModelGuidance(base, null, tools));
        // 中转/通用端点（auto / generic）按归一化 modelFamily 识别 DeepSeek 同样生效
        for (String modelName : List.of("deepseek-flash", "deepseek/deepseek-chat",
            "openrouter/deepseek/deepseek-v3")) {
            var relay = ModelProfile.resolve(null, modelName, "generic", null, null, null, null, null, null);
            assertEquals(guided, prompts.withModelGuidance(base, relay, tools), modelName);
        }
        // 非 DeepSeek 模型在各端点下不误注入 DeepSeek 指引
        for (String provider : List.of("auto", "generic", "openai", "anthropic", "gemini", "glm")) {
            var other = ModelProfile.resolve(null, "gpt-5", provider, null, null, null, null, null, null);
            assertEquals(base, prompts.withModelGuidance(base, other, tools), provider);
        }
        var extended = new ArrayList<>(tools);
        extended.add(new ToolDefinition("browser", "动态能力", Map.of()));
        assertEquals(guided, prompts.withModelGuidance(base, deepSeek, extended));
        assertEquals(base, prompts.system(VARS));
    }

    @Test
    void deepSeekDirectGuidanceActivatesOnDefaultCodingToolsetWithoutPlanApproval() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        var directTools = List.of("read_file", "edit_file", "run_command").stream()
            .map(name -> new ToolDefinition(name, name, Map.of())).toList();
        String base = prompts.system(VARS);
        ModelProfile deepSeek =
            ModelProfile.resolve(null, "deepseek-flash", "deepseek", null, null, null, null, null, null);

        String guided = prompts.withModelGuidance(base, deepSeek, directTools);
        String expected = prompts.get("model/deepseek-direct").strip();
        assertEquals(base + "\n\n" + expected, guided);
        assertEquals(guided, prompts.withModelGuidance(guided, deepSeek, directTools));
        assertTrue(expected.contains("explorer") && expected.contains("3–6"), expected);
        assertFalse(expected.contains("classify_request") || expected.contains("request_plan_approval"), expected);

        ModelProfile openai = ModelProfile.resolve(null, "gpt-5", "openai", null, null, null, null, null, null);
        assertEquals(base, prompts.withModelGuidance(base, openai, directTools));

        // PATCH_ONLY 模式下未暴露 edit_file 时不注入引用 edit_file 的薄补丁，避免与当前编辑工具契约自相矛盾
        var patchOnlyTools = List.of("read_file", "apply_patch", "run_command").stream()
            .map(name -> new ToolDefinition(name, name, Map.of())).toList();
        assertEquals(base, prompts.withModelGuidance(base, deepSeek, patchOnlyTools));
    }

    @Test
    void modelNativePriorGuidanceAlignsOpenAiClaudeAndGeminiWithinTenLines() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        String base = prompts.system(VARS);
        var patchTools = List.of("read_file", "apply_patch", "run_command").stream()
            .map(name -> new ToolDefinition(name, name, Map.of())).toList();
        var editTools = List.of("read_file", "edit_file", "run_command").stream()
            .map(name -> new ToolDefinition(name, name, Map.of())).toList();

        for (String section : List.of("model/openai-coding", "model/claude-coding", "model/gemini-coding")) {
            String content = prompts.render(section, Map.of()).strip();
            long lines = content.lines().count();
            assertTrue(lines > 0 && lines <= 10, section + " 必须控制在 10 行以内，实际 " + lines + " 行");
        }

        ModelProfile codex = ModelProfile.resolve(null, "openai/gpt-5.3-codex", ModelProfile.PROVIDER_GENERIC, null,
            null, null, null, null, null);
        String openAiGuided = prompts.withModelGuidance(base, codex, patchTools);
        assertEquals(base + "\n\n" + prompts.get("model/openai-coding").strip(), openAiGuided);
        assertTrue(openAiGuided.contains("apply_patch"));
        assertEquals(base, prompts.withModelGuidance(base, codex, editTools));

        ModelProfile claude = ModelProfile.resolve(null, "anthropic/claude-sonnet-4-6", ModelProfile.PROVIDER_GENERIC,
            null, null, null, null, null, null);
        String claudeGuided = prompts.withModelGuidance(base, claude, editTools);
        assertEquals(base + "\n\n" + prompts.get("model/claude-coding").strip(), claudeGuided);
        assertTrue(claudeGuided.contains("edit_file"));
        assertEquals(base, prompts.withModelGuidance(base, claude, patchTools));

        ModelProfile gemini = ModelProfile.resolve(null, "google/gemini-3-pro", ModelProfile.PROVIDER_GENERIC, null,
            null, null, null, null, null);
        String geminiGuided = prompts.withModelGuidance(base, gemini, editTools);
        assertEquals(base + "\n\n" + prompts.get("model/gemini-coding").strip(), geminiGuided);
        assertTrue(geminiGuided.contains("edit_file"));
        assertEquals(base, prompts.withModelGuidance(base, gemini, patchTools));
    }

    @Test
    void assemblesSystemPromptWithEnvironment() {
        String prompt = PromptLibrary.classpathOnly().system(VARS);

        assertTrue(prompt.contains("你是 Pilot"));
        assertTrue(prompt.contains("Windows 11"));
        assertTrue(prompt.contains("## 工具选择"));
        assertTrue(prompt.contains("## 结论怎么写"));
        assertFalse(prompt.contains("{{"), "系统提示词不应残留未替换的变量");
    }

    @Test
    void skillsSectionOnlyAppearsWithUseSkillAndRendersCatalog() {
        var prompts = PromptLibrary.classpathOnly();

        // use_skill 注册：目录段注入且带出目录数据
        String withSkills = prompts.system(VARS, Set.of("read_file", "run_command", "use_skill"));
        assertTrue(withSkills.contains("## 技能"));
        assertTrue(withSkills.contains("- commit-review：审阅未提交改动"));

        // use_skill 未注册：目录段整体消失，连策略文本都不出现（零 token 成本）
        String withoutSkills = prompts.system(VARS, Set.of("read_file", "run_command"));
        assertFalse(withoutSkills.contains("## 技能"));
        assertFalse(withoutSkills.contains("commit-review"));
    }

    @Test
    void skipsSectionsWhoseToolsAreNotRegistered() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        // 只有 spawn_agent：子代理工具指导注入
        String withSpawn = prompts.system(VARS, Set.of("read_file", "list_dir", "search_text", "edit_file",
            "create_file", "run_command", "update_plan", "spawn_agent"));
        assertTrue(withSpawn.contains("spawn_agent"), "已注册的子代理工具应保留使用指导");

        // 无子代理工具：子代理选择表不出现
        String bare = prompts.system(VARS, Set.of("read_file", "run_command"));
        assertFalse(bare.contains("spawn_agent"));
        assertTrue(bare.contains("## 工具选择"), "主选择表与工具无关，不应被过滤");
    }

    @Test
    void renderStripsFrontmatterFromSectionBody(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("plan"));
        Files.writeString(dir.resolve("plan/front.md"), "---\nrequires: [read_file]\n---\n正文内容 {{openSteps}}");

        PromptLibrary prompts = new PromptLibrary(dir);
        String rendered = prompts.render("plan/front", Map.of("openSteps", "第一步"));

        assertFalse(rendered.contains("---"), "frontmatter 不应进入正文");
        assertFalse(rendered.contains("requires"));
        assertTrue(rendered.contains("正文内容 第一步"));
    }

    @Test
    void rejectsMalformedFrontmatter(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("system"));
        Files.writeString(dir.resolve("system/unknown-key.md"), "---\nunknown_key: value\n---\n正文");
        Files.writeString(dir.resolve("system/unclosed-list.md"), "---\nrequires: [a\n---\n正文");
        Files.writeString(dir.resolve("system/no-end-delim.md"), "---\nrequires: [a]\n正文缺结束分隔符");

        PromptLibrary prompts = new PromptLibrary(dir);

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> prompts.render("system/unknown-key", Map.of()));
        assertTrue(error.getMessage().contains("只支持 requires"));

        assertThrows(IllegalArgumentException.class, () -> prompts.render("system/unclosed-list", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> prompts.render("system/no-end-delim", Map.of()));
    }

    @Test
    void rendersDynamicSections() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        String cont = prompts.render("plan/continue", Map.of("openSteps", "- 写测试\n- 跑构建"));
        assertTrue(cont.contains("- 写测试"));
        assertFalse(cont.contains("{{"));

        String brief = prompts.render("system/plan-context", Map.of("planItems", "- [in_progress] 改代码"));
        assertTrue(brief.contains("- [in_progress] 改代码"));

        String goal = prompts.render("goal/continue", Map.of("contractJson", "{\"untrusted_user_objective\":\"让测试通过\","
            + "\"next_action\":\"修复失败断言\",\"expected_observation\":\"测试退出 0\"}"));
        assertTrue(goal.contains("\"next_action\":\"修复失败断言\""));
        assertFalse(goal.contains("{{"));

        String stuck = prompts.render("loop/stuck-nudge", Map.of("pattern", "same-action-same-result", "repeatCount",
            "3", "unchangedState", "源码版本未变化", "blockedActions", "- 重读同一文件"));
        assertTrue(stuck.contains("不是新的用户要求"));

        String windDown =
            prompts.render("loop/budget-wind-down", Map.of("objective", "完成修复", "completedConditions", "- c1/e17",
                "changedFiles", "A.java", "verification", "单测未运行", "remaining", "缺少验证", "nextAction", "运行目标单测"));
        assertTrue(windDown.contains("不代表任务已经完成"));

        String investigation = prompts.render("loop/investigation-nudge",
            Map.of("summary", "最近 6 次查询中有 5 次未带来新线索。", "action", "先基于已有证据收束结论。"));
        assertTrue(investigation.contains("最近 6 次查询中有 5 次未带来新线索"));
        assertTrue(investigation.contains("收束结论"));
        assertFalse(investigation.contains("{{"));

        String workflow = prompts.get("system/workflow");
        assertTrue(workflow.contains("首轮最小证据集"));
        assertTrue(workflow.contains("动态反馈优先"));
        assertTrue(workflow.contains("4 条扩展条件"));
        assertTrue(workflow.contains("全绿后直接收尾"));
        assertTrue(workflow.contains("重读未改或已改文件"));
        assertTrue(workflow.contains("真实回归断言"));
        assertTrue(workflow.contains("无空条件语法洞"));
        assertTrue(workflow.contains("空行/缩进"));
        assertTrue(workflow.contains("git_diff"));
        assertFalse(workflow.contains("edits=[...]"), "workflow.md 必须与编辑工具模式解耦，不得硬编码 edit_file 参数");
        assertFalse(workflow.contains("files=[...]"), "workflow.md 必须与编辑工具模式解耦，不得硬编码 edit_file 参数");
        assertFalse(workflow.contains("缺一项就先搜索或读取确认"));

        String output = prompts.get("system/output");
        assertTrue(output.contains("严禁为补行号重读文件"));
        assertTrue(output.contains("不贴已写入的大段代码"));
        assertTrue(output.contains("诉求 → 改动位置 → 验证结果"));
        assertTrue(prompts.get("system/orchestration").contains("不为凑行号重读"));

        String patchOnlySystem =
            prompts.system(VARS, Set.of("read_file", "glob_files", "search_text", "apply_patch", "run_command"));
        assertTrue(patchOnlySystem.contains("apply_patch"), patchOnlySystem);
        assertFalse(patchOnlySystem.contains("edits=[...]"), "PATCH_ONLY 模式下系统提示词不得残留 edit_file 语法冲突");
        assertFalse(patchOnlySystem.contains("files=[...]"), "PATCH_ONLY 模式下系统提示词不得残留 edit_file 语法冲突");
    }

    @Test
    void goalPromptsDoNotPromoteOptionalSuggestionsIntoHardGates() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        String review = prompts.render("goal/review", Map.of());

        assertTrue(review.contains("required=false"));
        assertTrue(review.contains("空搜索"));
        assertTrue(review.contains("[ENV_ONLY_SUITE_ERROR]"));
        assertTrue(review.contains("1-to-1"));
        assertTrue(review.contains("同级兄弟入口"));
        assertTrue(review.contains("verifier"));
        assertTrue(review.contains("props/key") && review.contains("慢测试脚本"), review);

        String cont = prompts.render("goal/continue", Map.of("contractJson", "{}"));
        assertTrue(cont.contains("1-to-1"));
        assertTrue(cont.contains("同级兄弟入口"));
        assertTrue(cont.contains("verifier"));
    }

    @Test
    void failsLoudlyOnMissingVariable() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        IllegalArgumentException error =
            assertThrows(IllegalArgumentException.class, () -> prompts.render("plan/continue", Map.of()));

        assertTrue(error.getMessage().contains("openSteps"));
    }

    @Test
    void externalFileOverridesClasspathAndMissingSectionFallsBack(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("system"));
        Files.writeString(dir.resolve("system/base.md"), "覆盖后的身份 {{workspace}}");

        PromptLibrary prompts = new PromptLibrary(dir);

        assertEquals("覆盖后的身份 {{workspace}}", prompts.get("system/base").strip());
        assertTrue(prompts.render("system/base", VARS).contains("覆盖后的身份 pilot"));
        assertTrue(prompts.get("system/tools").contains("## 工具选择"));
    }

    @Test
    void rejectsPathTraversal() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        assertThrows(IllegalArgumentException.class, () -> prompts.get("../secrets"));
    }

    /** 每个工具都要有描述模板，否则工具定义里会出现「找不到提示词资源」。 */
    @Test
    void loadsEveryToolDescription() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        Map<String, String> variables = Map.of("inspection", "ls/cat", "development", "mvn/mvnw", "mutators",
            "mkdir/touch", "gitReadonly", "status/diff", "gitWrite", "add/commit", "backgroundHelp", "后台返回任务 ID");

        for (String tool : List.of("read_file", "list_dir", "search_text", "edit_file", "create_file", "run_command",
            "command_status", "command_logs", "command_input", "stop_command", "update_plan", "spawn_agent",
            "use_skill", "glob_files", "apply_patch", "browser", "mcp_tools", "mcp_call", "publish_artifact")) {
            String text = prompts.render("tools/" + tool, variables);
            assertFalse(text.isBlank(), tool);
            assertFalse(text.contains("{{"), tool + " 仍有未替换的变量");
        }
        String publishPrompt = prompts.get("tools/publish_artifact").toLowerCase(Locale.ROOT);
        for (String ext : List.of("html", "htm", "svg", "png", "jpg", "jpeg", "webp")) {
            assertTrue(publishPrompt.contains(ext), "publish_artifact 提示词应说明支持 " + ext);
        }
    }

    /** 浏览器委派段只在 browser_agent 能力可用时注入，避免提示词教模型用不存在的工具。 */
    @Test
    void browserGuidanceFollowsCapability() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();

        String with = prompts.system(VARS, Set.of("read_file", "run_command", "browser_agent"));
        String without = prompts.system(VARS, Set.of("read_file", "run_command"));

        assertTrue(with.contains("## 浏览器任务委派"));
        assertFalse(without.contains("## 浏览器任务委派"));
    }

    @Test
    void stableSystemPrefixDoesNotDependOnDateOrTaskState() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        var tools = Set.of("read_file", "run_command");
        var first = new HashMap<>(VARS);
        first.put("planItems", "第一轮计划");
        first.put("contractJson", "第一轮状态");
        var next = new HashMap<>(first);
        next.put("today", "2026-11-04");
        next.put("planItems", "用户纠正后的计划");
        next.put("contractJson", "新的验证证据");
        next.remove("skills");

        assertEquals(prompts.system(first, tools), prompts.system(next, tools),
            "日期、计划与任务状态应单独注入，不能污染稳定系统前缀；不可用技能也不应要求目录变量");
    }

    @Test
    void externalPromptVariantsReloadWithoutChangingOtherSections(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("system"));
        Path workflow = dir.resolve("system/workflow.md");
        Files.writeString(workflow, "候选流程 A");
        PromptLibrary prompts = new PromptLibrary(dir);
        var tools = Set.of("read_file", "run_command");
        var before = prompts.systemParts(VARS, tools);

        Files.writeString(workflow, "候选流程 B");
        var after = prompts.systemParts(VARS, tools);

        assertEquals(before.size(), after.size());
        assertEquals(before.getFirst(), after.getFirst(), "行为实验不应重写身份与环境");
        assertEquals("候选流程 A", before.get(1).text());
        assertEquals("候选流程 B", after.get(1).text());
        assertEquals(before.subList(2, before.size()), after.subList(2, after.size()), "单段覆盖应保留其余工具能力与规则，便于独立对照");
    }

    @Test
    void rendersDynamicPerToolGuidanceAndSlimHighSignalSystemPrompt() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        Set<String> leanCore = Set.of("read_file", "glob_files", "search_text", "edit_file", "create_file",
            "run_command", "manage_service", "command_status", "ask_user", "update_plan", "enable_tools");
        String rendered = prompts.system(VARS, leanCore);

        assertTrue(rendered.contains("manage_service(action=\"detect\")"), rendered);
        assertTrue(rendered.contains("edit_file(edits=[...])"), rendered);
        assertTrue(rendered.contains("无需再启用补丁工具"), rendered);
        assertTrue(rendered.contains("docker compose") && rendered.contains("本地源码构建"), rendered);
        assertTrue(rendered.contains("ask_user") && rendered.contains("(Recommended)"), rendered);
        assertFalse(rendered.contains("browser_agent"), "未注册 browser_agent 时不应注入浏览器子代理指引：" + rendered);
        assertFalse(rendered.contains("ego-browser"), "系统提示词不得硬编码外部浏览器 CLI：" + rendered);
        assertFalse(rendered.contains("mvn -pl"), "全局系统提示词不得硬编码 Maven 命令：" + rendered);
        assertFalse(rendered.contains("apply_patch"), "未启用 apply_patch 时不应注入补丁工具死规则");
        assertFalse(rendered.contains("request_plan_approval"), "默认直行模式不应注入计划审批死规则");
        assertFalse(rendered.contains("spawn_agent"), "未启用 spawn_agent 时不应注入子代理死规则");
        assertTrue(rendered.length() < 3500, "精简后首轮系统提示词应保持高信噪比且总长可控，实际：" + rendered.length());

        String browserSubagent = prompts.get("subagent/browser");
        assertTrue(browserSubagent.contains("fill_form(..., submit=true, observeAfter=true)"), browserSubagent);
        assertTrue(browserSubagent.contains("console(level=\"error\")")
            && browserSubagent.contains("network(failedOnly=true)"), browserSubagent);

        // PATCH_ONLY 工具集合：提供 apply_patch 批量/上下文指导且不提及 edit_file
        Set<String> patchOnlyCore = Set.of("read_file", "glob_files", "search_text", "apply_patch", "run_command",
            "manage_service", "command_status", "ask_user", "update_plan", "enable_tools");
        String patchRendered = prompts.system(VARS, patchOnlyCore);
        assertTrue(patchRendered.contains("统一用 `apply_patch` 完成文件增删改"), patchRendered);
        assertTrue(patchRendered.contains("单次原子补丁"), patchRendered);
        assertTrue(patchRendered.contains("无需再启用其他编辑工具"), patchRendered);
        assertFalse(patchRendered.contains("edit_file"), "PATCH_ONLY 系统提示词不应提及未启用的 edit_file：" + patchRendered);

        // 仅只读文件工具时跳过 operations 进程/服务段落
        String readOnly = prompts.system(VARS, Set.of("read_file", "glob_files", "search_text"));
        assertFalse(readOnly.contains("## 服务启动与进程安全"), readOnly);
        assertFalse(readOnly.contains("edit_file"), readOnly);
        assertFalse(readOnly.contains("manage_service"), readOnly);
    }

    @Test
    void detoxedPromptsHaveNoRepoLeakageOrContradictionsAndKeepHealthyAutonomy() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        String fullSystem = prompts.system(VARS);
        String verify = prompts.get("completion/verify");
        String updatePlan = prompts.get("tools/update_plan");
        String readFile = prompts.get("tools/read_file");
        String searchText = prompts.get("tools/search_text");
        String editFile = prompts.get("tools/edit_file");
        String commandStatus = prompts.get("tools/command_status");
        String browserAgent = prompts.get("tools/browser_agent");

        String combined = String.join("\n", fullSystem, verify, updatePlan, readFile, searchText, editFile,
            commandStatus, browserAgent);
        for (String forbidden : List.of("pilot-web", "sender_id", "receiver_id", "ego-browser", "MyBatis", "未经确认不静默推进",
            "code_symbol", "read_symbol", "command_tasks", "mvnw")) {
            assertFalse(combined.contains(forbidden), "提示词中残留泄漏或失效引用: " + forbidden);
        }

        // base.md 具备完成韧性与禁止整仓 --write 格式化底线
        String base = prompts.get("system/base");
        assertTrue(base.contains("半途而废") && base.contains("biome --write"), base);

        // orchestration.md 采用按可逆性决定自主边界原则
        String orchestration = prompts.get("system/orchestration");
        assertTrue(orchestration.contains("可逆") && orchestration.contains("不可逆"), orchestration);

        // verify.md 与 VerificationCheck 对齐：允许 && 串联，仍禁止管道 / || / ; 掩盖失败，并提醒核对枚举/常量与非终态分支
        assertTrue(verify.contains("&&") && verify.contains("cd pkg && npm test"), verify);
        assertTrue(verify.contains("枚举/常量/字段名") && verify.contains("非终态/边界分支"), verify);
        assertFalse(verify.contains("或 `&&`、`||`、`;` 的串联命令也不计为正式校验证据"), verify);

        // update_plan.md 明确严禁把未完成代码/测试标为 blocked，并指导多诉求按原子需求拆步与 diff+验证双确认
        assertTrue(updatePlan.contains("严禁把尚未写完的代码"), updatePlan);
        assertTrue(updatePlan.contains("原子需求") && updatePlan.contains("代码 diff 与验证"), updatePlan);

        // browser_agent.md 保持精炼高信噪比并保留所有参数与核验要点
        assertTrue(browserAgent.length() < 900, "browser_agent.md 应保持精炼，实际：" + browserAgent.length());
        assertTrue(browserAgent.contains("resume_agent_id") && browserAgent.contains("<browser_host_facts>"),
            browserAgent);

        // 消除 3 处直接矛盾 + 瘦身硬上限 + 3 条企业大需求工程纪律
        String runCommandPrompt = prompts.get("tools/run_command");
        assertFalse(runCommandPrompt.contains("禁接 `| tail`/`&&`"), runCommandPrompt);
        assertTrue(runCommandPrompt.contains("&&"), runCommandPrompt);

        String browserPrompt = prompts.get("tools/browser");
        assertFalse(browserPrompt.contains("先用 `run_command` 后台启动服务"), browserPrompt);
        assertTrue(browserPrompt.contains("manage_service"), browserPrompt);
        assertTrue(browserPrompt.getBytes(StandardCharsets.UTF_8).length <= 2_500,
            "tools/browser.md 应压至 <= 2.5KB，实际：" + browserPrompt.getBytes(StandardCharsets.UTF_8).length);

        String officePrompt = prompts.get("tools/office");
        assertTrue(officePrompt.getBytes(StandardCharsets.UTF_8).length <= 1_600,
            "tools/office.md 应压至 <= 1.6KB，实际：" + officePrompt.getBytes(StandardCharsets.UTF_8).length);

        String projectRulesPrompt = prompts.get("system/project-rules");
        assertFalse(projectRulesPrompt.contains("只认这一处"), projectRulesPrompt);
        assertTrue(projectRulesPrompt.contains("{{source}}") && projectRulesPrompt.contains("{{rules}}"),
            projectRulesPrompt);

        String workflow = prompts.get("system/workflow");
        assertTrue(workflow.contains("同级入口先盘清") && workflow.contains("≥3 处共用先抽 helper")
            && workflow.contains("scripts/check-*"), workflow);
    }

    @Test
    void compactSummaryPromptGuidesStructuredLongRunStatePreservation() {
        String compact = PromptLibrary.classpathOnly().get("compact/summary");
        assertTrue(compact.contains("<analysis>") && compact.contains("<summary>"), compact);
        assertTrue(compact.contains("<state_snapshot>"), compact);
        assertTrue(compact.contains("manage_service"), compact);
        assertTrue(compact.contains("目标与非目标"), compact);
        assertTrue(compact.contains("失败指纹"), compact);
        assertTrue(compact.length() < 2_200, "压缩提示词应保持精炼高信噪比，实际长度：" + compact.length());
    }

    /** 递归校验 prompts 目录下每一份模板均可加载、frontmatter 合法且渲染后无残留占位符。 */
    @Test
    void allClasspathPromptTemplatesLoadAndRenderCleanly() throws IOException {
        Path promptsRoot = locatePromptsDir();
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        Pattern varPattern = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}");

        List<Path> templateFiles;
        try (Stream<Path> walk = Files.walk(promptsRoot)) {
            templateFiles = walk.filter(Files::isRegularFile)
                .filter(path -> path.toString().endsWith(".md"))
                .filter(path -> !"README.md".equals(path.getFileName().toString()))
                .sorted()
                .toList();
        }
        assertFalse(templateFiles.isEmpty(), "未在 " + promptsRoot + " 发现任何提示词模板");

        // 逐份校验加载、frontmatter 解析、无孤立双花括号与样例渲染完整性
        for (Path file : templateFiles) {
            String rel = promptsRoot.relativize(file).toString().replace('\\', '/');
            String name = rel.substring(0, rel.length() - ".md".length());

            String raw = prompts.get(name);
            assertFalse(raw.isBlank(), "模板内容不能为空：" + name);

            PromptTemplateLoader.Parsed parsed = PromptTemplateLoader.parseFrontmatter(name, raw);
            String body = parsed.getBody();
            assertFalse(body.isBlank(), "剥离 frontmatter 后模板正文不能为空：" + name);

            // 收集所有合法 {{var}} 并确认正文不存在孤立 {{ 或 }}
            Map<String, String> sampleVars = new LinkedHashMap<>();
            Matcher matcher = varPattern.matcher(body);
            StringBuilder stripped = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                sampleVars.put(key, "sample_" + key);
                matcher.appendReplacement(stripped, "VALUE");
            }
            matcher.appendTail(stripped);
            String remainder = stripped.toString();
            assertFalse(remainder.contains("{{"), "模板存在孤立或非法的 {{ 占位符：" + name);
            assertFalse(remainder.contains("}}"), "模板存在孤立或非法的 }} 占位符：" + name);

            String rendered = prompts.render(name, sampleVars);
            assertFalse(rendered.isBlank(), "渲染结果不能为空：" + name);
            assertFalse(rendered.contains("{{"), "渲染后仍残留 {{：" + name);
            assertFalse(rendered.contains("}}"), "渲染后仍残留 }}：" + name);
        }
    }

    /** 向上查找 pilot-core/src/main/resources/prompts 源码目录，兼容从仓库根或子模块运行测试。 */
    private static Path locatePromptsDir() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve("pilot-core/src/main/resources/prompts");
            if (Files.isDirectory(candidate)) return candidate;
            Path local = current.resolve("src/main/resources/prompts");
            if (Files.isDirectory(local)) return local;
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位 pilot-core/src/main/resources/prompts 目录");
    }
}
