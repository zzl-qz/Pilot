package com.pilot.server.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.skill.SkillCatalog;
import com.pilot.core.skill.SkillSource;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.workspace.WorkspaceService;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class PersistentMemoryAndSkillSynthesisTest {
    @TempDir
    Path tempDir;

    @Test
    void distillsSessionMemoriesRecallsBeforeNextTaskAndAutoSynthesizesReusableSkill() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo"));
        ObjectMapper mapper = JsonMapper.builder().build();
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("mem.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, mapper);
        WorkflowSkillSynthesizer synthesizer = new WorkflowSkillSynthesizer(indexStore);
        SessionMemoryDistiller distiller = new SessionMemoryDistiller(indexStore, synthesizer);

        AgentProperties props =
            new AgentProperties(workspace.toString(), PermissionMode.AUTO, 30, 3, 5, 300, 2, 60_000, false);
        MemoryService memoryService =
            new MemoryService(new PilotDataDir(tempDir.resolve("data").toString()), new WorkspaceService(), props);
        memoryService.setIndexStore(indexStore);

        // 会话 1：包含一次命令失败→修复（踩坑）、用户纠偏（决策）与通过验证（发现）
        List<Message> session1 = buildFixAndTestConversation("修复订单结算税率精度问题并跑单测", "src/Tax.java",
            "mvn test -Dtest=TaxTest", "注意：税率计算必须统一使用 BigDecimal HALF_UP 舍入",
            "ERROR: 退出码: 1 TaxTest expected 10.05 but was 10.04", "已改用 BigDecimal HALF_UP 并通过全部 5 项 TaxTest 单测。");

        var firstDistill = distiller.distill(workspace, "ses_1", "修复订单结算税率精度问题", session1, List.of("src/Tax.java"),
            List.of("mvn test -Dtest=TaxTest -> exit 0"));
        assertTrue(firstDistill.savedMemories() >= 3, "应至少提炼踩坑、决策、发现 3 类记忆");
        assertTrue(firstDistill.synthesizedSkillPath().isEmpty(), "仅执行 1 次不应急于生成技能");

        // 新任务开始前主动召回历史记忆 + search_memory 工具检索
        String recalled = memoryService.recallForTask(workspace, "调整税率折扣计算逻辑", 5);
        assertTrue(recalled.contains("任务前持久记忆召回"), recalled);
        assertTrue(recalled.contains("HALF_UP") || recalled.contains("TaxTest"), recalled);

        SearchMemoryTool searchTool = new SearchMemoryTool(memoryService, workspace);
        String toolOut = searchTool.execute(new SearchMemoryTool.Args("TaxTest", 5));
        assertTrue(toolOut.contains("pitfall") || toolOut.contains("TaxTest"), toolOut);

        // 会话 2：跨会话重复同类流程（read_file -> edit_file -> run_command mvn test），自动生成 SKILL.md
        List<Message> repeatedFlow = buildFixAndTestConversation("修复运费结算边界并跑单测", "src/Ship.java",
            "mvn test -Dtest=ShipTest", null, "退出码: 1 fail", "运费修复并验证通过");
        assertFalse(repeatedFlow.isEmpty());

        var secondDistill = distiller.distill(workspace, "ses_2", "修复运费结算边界", repeatedFlow, List.of("src/Ship.java"),
            List.of("mvn test -Dtest=ShipTest -> exit 0"));
        assertTrue(secondDistill.synthesizedSkillPath().isPresent(), "跨会话重复同类流程应自动生成 SKILL.md");
        Path skillFile = secondDistill.synthesizedSkillPath().orElseThrow();
        assertTrue(Files.isRegularFile(skillFile));

        // 验证自动生成的 SKILL.md 符合 SkillCatalog 规范且可被渐进式加载扫描发现
        SkillCatalog catalog =
            SkillCatalog.scan(List.of(new SkillCatalog.Root(workspace.resolve(".pilot/skills"), SkillSource.PROJECT)));
        assertEquals(1, catalog.list().size(), "自动生成的 SKILL.md 必须能直接被 SkillCatalog 识别加载");
        String body = catalog.find(catalog.list().getFirst().name()).orElseThrow().body();
        assertTrue(body.contains("mvn test"), body);
        assertTrue(body.contains("历史踩坑"), body);
    }

    @Test
    void doesNotOverwriteHandAuthoredSkillAndUpdatesAutoSynthesizedSkill() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo2"));
        ObjectMapper mapper = JsonMapper.builder().build();
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("mem2.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, mapper);
        WorkflowSkillSynthesizer synthesizer = new WorkflowSkillSynthesizer(indexStore);

        List<Message> flow = List.of(Message.user("执行发布前校验"),
            Message.assistant("s1",
                List.of(new ToolCall("a1", ToolNames.READ_FILE, Map.of("path", "pom.xml")),
                    new ToolCall("a2", ToolNames.RUN_COMMAND, Map.of("command", "mvn verify")))),
            Message.tool("a1", "ok"), Message.tool("a2", "ok"),
            Message.assistant("s2", List.of(new ToolCall("a3", ToolNames.EDIT_FILE, Map.of("path", "README.md")))),
            Message.tool("a3", "ok"), Message.assistant("done", List.of()));

        assertTrue(synthesizer.observeAndSynthesize(workspace, "s_1", "任务1", flow, List.of()).isEmpty());
        Path created =
            synthesizer.observeAndSynthesize(workspace, "s_2", "任务2", flow, List.of("先清缓存再跑 verify")).orElseThrow();
        String firstText = Files.readString(created);
        assertTrue(firstText.contains("pilot-auto-skill:"), firstText);

        // 第三次执行更新同一自动生成技能（增加新踩坑记录）
        Path updated =
            synthesizer.observeAndSynthesize(workspace, "s_3", "任务3", flow, List.of("必须切 JDK 25")).orElseThrow();
        assertEquals(created, updated);
        assertTrue(Files.readString(updated).contains("必须切 JDK 25"));

        // 若用户手工改写了该 SKILL.md（移除自动标记），绝不覆盖
        String manual = "---\nname: manual\ndescription: hand-authored\n---\n# 手工维护技能\n";
        Files.writeString(created, manual);
        assertTrue(synthesizer.observeAndSynthesize(workspace, "s_4", "任务4", flow, List.of("新踩坑")).isEmpty());
        assertEquals(manual, Files.readString(created));
    }

    private static List<Message> buildFixAndTestConversation(String userPrompt, String filePath, String testCommand,
        String userConstraint, String failureOutput, String finalReply) {
        ArrayList<Message> messages = new ArrayList<>();
        messages.add(Message.user(userPrompt));
        messages.add(
            Message.assistant("先读取文件并修改", List.of(new ToolCall("c1", ToolNames.READ_FILE, Map.of("path", filePath)),
                new ToolCall("c2", ToolNames.EDIT_FILE, Map.of("path", filePath)))));
        messages.add(Message.tool("c1", "class Target {}"));
        messages.add(Message.tool("c2", "已修改 " + filePath));
        if (userConstraint != null) {
            messages.add(Message.user(userConstraint));
        }
        messages.add(Message.assistant("运行测试",
            List.of(new ToolCall("c3", ToolNames.RUN_COMMAND, Map.of("command", testCommand)))));
        messages.add(Message.tool("c3", failureOutput));
        messages
            .add(Message.assistant("修正后重跑", List.of(new ToolCall("c4", ToolNames.EDIT_FILE, Map.of("path", filePath)),
                new ToolCall("c5", ToolNames.RUN_COMMAND, Map.of("command", testCommand)))));
        messages.add(Message.tool("c4", "已修改 " + filePath));
        messages.add(Message.tool("c5", "退出码: 0 Tests run: 5, Failures: 0"));
        messages.add(Message.assistant(finalReply, List.of()));
        return List.copyOf(messages);
    }
}
