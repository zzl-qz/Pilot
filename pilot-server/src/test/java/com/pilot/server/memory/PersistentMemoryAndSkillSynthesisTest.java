package com.pilot.server.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.memory.MemoryStore;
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

        // 第三次执行更新同一自动生成技能（增量合并历史踩坑记录，而非覆盖丢失）
        Path updated =
            synthesizer.observeAndSynthesize(workspace, "s_3", "任务3", flow, List.of("必须切 JDK 25")).orElseThrow();
        assertEquals(created, updated);
        String updatedText = Files.readString(updated);
        assertTrue(updatedText.contains("先清缓存再跑 verify"), "历史踩坑必须跨会话保留合并：" + updatedText);
        assertTrue(updatedText.contains("必须切 JDK 25"), updatedText);

        // 若用户手工改写了该 SKILL.md（移除自动标记），绝不覆盖
        String manual = "---\nname: manual\ndescription: hand-authored\n---\n# 手工维护技能\n";
        Files.writeString(created, manual);
        assertTrue(synthesizer.observeAndSynthesize(workspace, "s_4", "任务4", flow, List.of("新踩坑")).isEmpty());
        assertEquals(manual, Files.readString(created));
    }

    @Test
    void synthesizesValidYamlWithSpecialCharsLongSlugAndScrubbedSecrets() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo3"));
        ObjectMapper mapper = JsonMapper.builder().build();
        MemoryIndexStore indexStore =
            new MemoryIndexStore(new AutomationStore(new SqliteStore(tempDir.resolve("mem3.db"))), mapper);
        WorkflowSkillSynthesizer synthesizer = new WorkflowSkillSynthesizer(indexStore);

        String longExecutable = "/opt/very-long-company-build-toolchain/sub-module-runner/v2/execute-release-pipeline";
        String specialCmd =
            longExecutable + " -H \"Authorization: Bearer sk-secret-token-1234567890\" --tag \"v1: beta\" # release";
        List<Message> flow = List.of(Message.user("执行发布"),
            Message.assistant("s1",
                List.of(new ToolCall("a1", ToolNames.READ_FILE, Map.of("path", "pom.xml")),
                    new ToolCall("a2", ToolNames.RUN_COMMAND, Map.of("command", specialCmd)))),
            Message.tool("a1", "ok"), Message.tool("a2", "退出码: 0"),
            Message.assistant("s2", List.of(new ToolCall("a3", ToolNames.EDIT_FILE, Map.of("path", "README.md")))),
            Message.tool("a3", "ok"), Message.assistant("done", List.of()));

        String goalWithSecret = "部署服务: 含 # 注释\n换行与凭据 postgres://admin:superpass@db.internal/app";
        assertTrue(synthesizer.observeAndSynthesize(workspace, "s_1", goalWithSecret, flow,
            List.of("坑1: 忘记设置 token=ghp_1234567890abcdef")).isEmpty());

        Path skillFile =
            synthesizer.observeAndSynthesize(workspace, "s_2", "第二次执行", flow, List.of("坑2: 需先清理缓存")).orElseThrow();
        String slug = skillFile.getParent().getFileName().toString();
        assertTrue(slug.length() <= 64, "生成的 slug 不得超过 64 字符：" + slug);
        assertFalse(slug.endsWith("-"), "slug 不得含尾部连字符：" + slug);

        String content = Files.readString(skillFile);
        assertFalse(content.contains("sk-secret-token-1234567890"), "密钥必须被脱敏：" + content);
        assertFalse(content.contains("superpass"), "数据库口令必须被脱敏：" + content);
        assertFalse(content.contains("ghp_1234567890abcdef"), "Token 必须被脱敏：" + content);
        assertTrue(content.contains("坑1:") && content.contains("坑2:"), "两次会话踩坑应合并保留：" + content);

        // 第三次无新踩坑时仍保留前两次合并的历史踩坑，且 YAML frontmatter 可被 SkillCatalog 无错解析
        synthesizer.observeAndSynthesize(workspace, "s_3", "第三次执行", flow, List.of()).orElseThrow();
        String afterThird = Files.readString(skillFile);
        assertTrue(afterThird.contains("坑1:") && afterThird.contains("坑2:"), afterThird);

        SkillCatalog catalog =
            SkillCatalog.scan(List.of(new SkillCatalog.Root(workspace.resolve(".pilot/skills"), SkillSource.PROJECT)));
        assertTrue(catalog.invalid().isEmpty(), "特殊字符 YAML frontmatter 必须正确转义：" + catalog.invalid());
        assertEquals(1, catalog.list().size());
    }

    @Test
    void avoidsFalsePositivePitfallsAndRequiresRealRecovery() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo4"));
        ObjectMapper mapper = JsonMapper.builder().build();
        MemoryIndexStore indexStore =
            new MemoryIndexStore(new AutomationStore(new SqliteStore(tempDir.resolve("mem4.db"))), mapper);
        SessionMemoryDistiller distiller =
            new SessionMemoryDistiller(indexStore, new WorkflowSkillSynthesizer(indexStore));

        // 1) read_file / search_text 文本里含 BUILD FAILURE / 退出码: 1 不应误报踩坑；退出码: 0 的日志输出也不应误报
        List<Message> readOnlyNoise = List.of(Message.user("查看构建失败日志代码"),
            Message.assistant("读文件并搜文本",
                List.of(new ToolCall("r1", ToolNames.READ_FILE, Map.of("path", "Distiller.java")),
                    new ToolCall("r2", ToolNames.SEARCH_TEXT, Map.of("query", "BUILD FAILURE")),
                    new ToolCall("r3", ToolNames.RUN_COMMAND, Map.of("command", "cat build.log")))),
            Message.tool("r1", "if (body.contains(\"BUILD FAILURE\"))\n退出码: 1"),
            Message.tool("r2", "Distiller.java:99: BUILD FAILURE\n退出码: 1"),
            Message.tool("r3", "命令: cat build.log\n退出码: 0\n输出:\n退出码: 1\nBUILD FAILURE"),
            Message.assistant("修改注释并测试",
                List.of(new ToolCall("e1", ToolNames.EDIT_FILE, Map.of("path", "Distiller.java")),
                    new ToolCall("t1", ToolNames.RUN_COMMAND, Map.of("command", "mvn test")))),
            Message.tool("e1", "ok"), Message.tool("t1", "命令: mvn test\n退出码: 0\n输出:\nBUILD SUCCESS"),
            Message.assistant("完成", List.of()));
        distiller.distill(workspace, "s_noise", "阅读源码", readOnlyNoise, List.of(), List.of());
        assertTrue(
            indexStore.listMemories(workspace).stream().noneMatch(m -> MemoryIndexStore.TYPE_PITFALL.equals(m.kind())),
            "只读输出与零退出码命令不得误记踩坑");

        // 2) 未修复或仅 edit 未重跑验证、或仅跑 git status 的失败不得记为踩坑
        List<Message> unrecovered = List.of(Message.user("跑单测"),
            Message.assistant("执行", List.of(new ToolCall("c1", ToolNames.RUN_COMMAND, Map.of("command", "mvn test")))),
            Message.tool("c1", "命令: mvn test\n退出码: 2\n输出:\nTest failed"),
            Message.assistant("查看状态并编辑但未重测",
                List.of(new ToolCall("c2", ToolNames.RUN_COMMAND, Map.of("command", "git status")),
                    new ToolCall("e2", ToolNames.EDIT_FILE, Map.of("path", "App.java")))),
            Message.tool("c2", "命令: git status\n退出码: 0\n输出:\nclean"), Message.tool("e2", "ok"),
            Message.assistant("先暂停", List.of()));
        distiller.distill(workspace, "s_unrec", "未恢复失败", unrecovered, List.of(), List.of());
        assertTrue(
            indexStore.listMemories(workspace).stream().noneMatch(m -> MemoryIndexStore.TYPE_PITFALL.equals(m.kind())),
            "未通过真实修复与复测验证不得记录踩坑");

        // 3) 非 0 退出码（如退出码: 2）经 edit_file 修复并重跑通过后，应准确记录踩坑
        List<Message> recovered = List.of(Message.user("修复 pytest"),
            Message.assistant("先跑测试",
                List.of(new ToolCall("p1", ToolNames.RUN_COMMAND, Map.of("command", "pytest -q")))),
            Message.tool("p1", "命令: pytest -q\n退出码: 2\n输出:\nAssertionError: mismatch"),
            Message.assistant("改代码并复测",
                List.of(new ToolCall("p2", ToolNames.EDIT_FILE, Map.of("path", "app.py")),
                    new ToolCall("p3", ToolNames.RUN_COMMAND, Map.of("command", "pytest -q")))),
            Message.tool("p2", "ok"), Message.tool("p3", "命令: pytest -q\n退出码: 0\n输出:\n1 passed"),
            Message.assistant("已修复", List.of()));
        distiller.distill(workspace, "s_rec", "修复 pytest", recovered, List.of("app.py"), List.of("pytest -> 0"));
        assertEquals(1, indexStore.listMemories(workspace).stream()
            .filter(m -> MemoryIndexStore.TYPE_PITFALL.equals(m.kind())).count(), "非零退出码经修复且复测通过后应记录 1 条踩坑记忆");
    }

    @Test
    void retainsLatestExplicitUserDecisionWithoutSavingGuessesTemporaryFailuresOrSecrets() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("decisions"));
        Path database = tempDir.resolve("decisions.db");
        ObjectMapper mapper = JsonMapper.builder().build();
        MemoryIndexStore index = new MemoryIndexStore(new AutomationStore(new SqliteStore(database)), mapper);
        SessionMemoryDistiller distiller = new SessionMemoryDistiller(index, new WorkflowSkillSynthesizer(index));
        String goal = "支付模块 token=sampleGoalValue";
        String command = "mvn test --token sampleCmdValue";
        List<Message> conversation = buildFixAndTestConversation(goal, "src/Pay.java", command, "必须使用 HALF_UP 舍入",
            "退出码: 1\n输出:\n断言失败 password=sampleLogValue", "我猜生产环境端口 8080 被占用");
        distiller.distill(workspace, "older", goal, conversation, List.of("src/Pay.java"),
            List.of(command + " → exit 0"));
        assertTrue(index.listMemories(workspace).stream().anyMatch(m -> m.content().contains("HALF_UP")));

        List<Message> corrected = List.of(Message.user(goal), Message.user("更正，必须使用 HALF_EVEN。secret=sampleUserValue"),
            Message.ephemeralRuntime("必须使用临时分支"), Message.toolImages("必须改成图片路径", List.of()),
            Message.user("这次端口 8080 被占用，暂时不要使用。"), Message.user("顺便解释一下这个类？"),
            Message.assistant("我猜生产环境端口 8080 被占用", List.of()));
        distiller.distill(workspace, "newer", goal, corrected, List.of("src/Pay.java"), List.of(command + " → exit 0"));

        MemoryIndexStore reopened = new MemoryIndexStore(new AutomationStore(new SqliteStore(database)), mapper);
        var memories = reopened.listMemories(workspace);
        String serialized = mapper.writeValueAsString(memories);
        assertTrue(serialized.contains("HALF_EVEN"));
        assertFalse(serialized.contains("HALF_UP"));
        assertFalse(serialized.contains("8080") || serialized.contains("顺便解释") || serialized.contains("图片路径"));
        assertFalse(serialized.contains("sample"));
        assertTrue(memories.stream().anyMatch(m -> MemoryIndexStore.TYPE_PITFALL.equals(m.kind())));
        assertTrue(reopened.listMemories(Files.createDirectories(tempDir.resolve("unrelated"))).isEmpty());
    }

    @Test
    void requiresARealRerunOfTheFailedTargetBeforeLearningAFix() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("retry"));
        MemoryIndexStore index = new MemoryIndexStore(new AutomationStore(new SqliteStore(tempDir.resolve("retry.db"))),
            JsonMapper.builder().build());
        SessionMemoryDistiller distiller = new SessionMemoryDistiller(index, new WorkflowSkillSynthesizer(index));
        String failed = "mvn -Dtest=PayTest test";
        for (String attempt : List.of("命令: mvn -Dtest=TaxTest test\n退出码: 0", "命令: " + failed + "\n状态: RUNNING",
            "命令: " + failed + "\n退出码: 0\n输出:\nNo tests found", "命令: " + failed + "\n退出码: 0\n输出:\n1 failed in 0.5s")) {
            String retry = attempt.lines().findFirst().orElseThrow().substring("命令: ".length());
            List<Message> replay = List.of(Message.user("修复支付"),
                Message.assistant("", List.of(new ToolCall("bad", ToolNames.RUN_COMMAND, Map.of("command", failed)))),
                Message.tool("bad", "命令: " + failed + "\n退出码: 1\n输出:\nAssertionError"),
                Message.assistant("",
                    List.of(new ToolCall("edit", ToolNames.EDIT_FILE, Map.of("path", "src/Pay.java")),
                        new ToolCall("again", ToolNames.RUN_COMMAND, Map.of("command", retry)))),
                Message.tool("edit", "已修改"), Message.tool("again", attempt));
            distiller.distill(workspace, "session", "修复支付", replay, List.of(), List.of());
            assertTrue(index.listMemories(workspace).isEmpty(), attempt);
        }
        List<Message> transientFailure = buildFixAndTestConversation("排查本地开发服务", "src/Pay.java", "npm test", null,
            "退出码: 1\n输出:\nEADDRINUSE: address already in use :::8080", "重试已通过");
        distiller.distill(workspace, "env", "排查本地开发服务", transientFailure, List.of(), List.of());
        assertTrue(index.listMemories(workspace).isEmpty());
    }

    @Test
    void repeatedTextProtocolIdsAreResolvedInConversationOrder() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("reuse"));
        MemoryIndexStore index = new MemoryIndexStore(new AutomationStore(new SqliteStore(tempDir.resolve("reuse.db"))),
            JsonMapper.builder().build());
        SessionMemoryDistiller distiller = new SessionMemoryDistiller(index, new WorkflowSkillSynthesizer(index));
        for (String target : List.of("TaxTest", "PayTest")) {
            String retry = "mvn -Dtest=" + target + " test";
            List<Message> replay = List.of(Message.user("修复支付"), Message.assistant("",
                List.of(
                    new ToolCall("text_call_1", ToolNames.RUN_COMMAND, Map.of("command", "mvn -Dtest=PayTest test")))),
                Message.tool("text_call_1", "命令: mvn -Dtest=PayTest test\n退出码: 1"),
                Message.assistant("", List.of(new ToolCall("edit", ToolNames.EDIT_FILE, Map.of("path", "Pay.java")))),
                Message.tool("edit", "已修改"),
                Message.assistant("",
                    List.of(new ToolCall("text_call_1", ToolNames.RUN_COMMAND, Map.of("command", retry)))),
                Message.tool("text_call_1", "命令: " + retry + "\n退出码: 0"));
            distiller.distill(workspace, target, "修复支付", replay, List.of(), List.of());
            assertEquals(target.equals("PayTest") ? 1 : 0, index.listMemories(workspace).size());
        }
    }

    @Test
    void isolatesWorkspaceEpisodicMemoriesBeyond500AndHandlesLegacyIds() throws Exception {
        Path wsA = Files.createDirectories(tempDir.resolve("wsA"));
        Path wsB = Files.createDirectories(tempDir.resolve("wsB"));
        ObjectMapper mapper = JsonMapper.builder().build();
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("iso.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, mapper);

        MemoryIndexStore.EpisodicMemory kept =
            indexStore.upsertMemory(wsA, "sa", MemoryIndexStore.TYPE_DECISION, "A 项目规范", "内容 A", List.of("a"));
        String projectKeyA = MemoryStore.projectKey(wsA);
        assertTrue(kept.id().startsWith(projectKeyA + ":"), "新建记忆 id 必须带 projectKey 前缀：" + kept.id());

        // 注入一条旧版无前缀 episodic 记忆，验证读写删除均向下兼容
        String legacyId = "mem_legacy1234567890abcd";
        MemoryIndexStore.EpisodicMemory legacy = new MemoryIndexStore.EpisodicMemory(legacyId, projectKeyA, "old",
            MemoryIndexStore.TYPE_FINDING, "旧版记录", "兼容内容", List.of(), 1, Instant.now());
        assertTrue(autoStore.put("episodic-memory", legacyId, 0L, mapper.writeValueAsString(legacy)));

        // 在另一个工作区写入超过 500 条记忆，不应把 wsA 的记忆挤出查询结果
        for (int i = 0; i < 510; i++) {
            indexStore.upsertMemory(wsB, "sb", MemoryIndexStore.TYPE_FINDING, "B 记录 " + i, "内容 " + i, List.of());
        }

        List<MemoryIndexStore.EpisodicMemory> wsAMemories = indexStore.listMemories(wsA);
        assertEquals(2, wsAMemories.size(), "其他工作区写入 >500 条记忆不得挤出当前工作区记忆");
        assertFalse(indexStore.deleteMemory(wsB, kept.id()), "不得跨工作区删除记忆");
        assertTrue(indexStore.deleteMemory(wsA, legacyId), "应支持删除历史无前缀记忆");
        assertEquals(1, indexStore.listMemories(wsA).size());
    }

    @Test
    void retriesOptimisticLockConflictsUpToThreeTimes() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("retry-ws"));
        ObjectMapper mapper = JsonMapper.builder().build();

        AtomicInteger remainingFails = new AtomicInteger(2);
        AutomationStore flakyStore = new AutomationStore((SqliteStore)null) {
            @Override
            public synchronized boolean put(String kind, String id, long expected, String payload) {
                if (remainingFails.getAndDecrement() > 0) {
                    return false;
                }
                return super.put(kind, id, expected, payload);
            }
        };
        MemoryIndexStore recovering = new MemoryIndexStore(flakyStore, mapper);
        MemoryIndexStore.EpisodicMemory saved =
            recovering.upsertMemory(workspace, "s1", MemoryIndexStore.TYPE_FINDING, "冲突重试", "正文", List.of());
        assertEquals(1, recovering.listMemories(workspace).size());
        assertEquals("冲突重试", saved.title());

        AutomationStore alwaysConflicting = new AutomationStore((SqliteStore)null) {
            @Override
            public synchronized boolean put(String kind, String id, long expected, String payload) {
                return false;
            }
        };
        MemoryIndexStore failing = new MemoryIndexStore(alwaysConflicting, mapper);
        assertThrows(IllegalStateException.class,
            () -> failing.upsertMemory(workspace, "s1", MemoryIndexStore.TYPE_FINDING, "持续冲突", "正文", List.of()));
    }

    @Test
    void searchDecaysStalePitfallsSoFreshRelevantDecisionsRankFirst() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo-recency"));
        ObjectMapper mapper = JsonMapper.builder().build();
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("recency.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, mapper);

        // 先写入一条 120 天前的陈旧踩坑（仅弱命中单个短词），再写入一条新鲜的高相关决策
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        Instant staleTime = now.minus(Duration.ofDays(120));
        String projectKey = MemoryStore.projectKey(workspace);
        MemoryIndexStore.EpisodicMemory stalePitfall = new MemoryIndexStore.EpisodicMemory("mem_stale", projectKey,
            "s_old", MemoryIndexStore.TYPE_PITFALL, "旧版构建缓存踩坑", "历史缓存目录异常", List.of("缓存"), 3, staleTime);
        autoStore.put("episodic-memory", projectKey + "::mem_stale", 0L, mapper.writeValueAsString(stalePitfall));

        MemoryIndexStore.EpisodicMemory freshDecision = new MemoryIndexStore.EpisodicMemory("mem_fresh", projectKey,
            "s_new", MemoryIndexStore.TYPE_DECISION, "Prompt Cache 前缀缓存稳定策略", "端点命中热前缀缓存时在 90% 预压线前禁止原地裁剪历史消息",
            List.of("cache", "prefix"), 1, now.minus(Duration.ofDays(1)));
        autoStore.put("episodic-memory", projectKey + "::mem_fresh", 0L, mapper.writeValueAsString(freshDecision));

        List<MemoryIndexStore.MemoryHit> hits = indexStore.search(workspace, null, "前缀缓存 策略", 5, now);
        assertEquals(2, hits.size(), hits.toString());
        assertEquals("mem_fresh", hits.getFirst().id(), "新鲜高相关决策必须排在 120 天前的弱命中旧踩坑之前：" + hits);
        assertTrue(hits.getFirst().score() > hits.get(1).score(), hits.toString());
    }

    @Test
    void filtersStopwordNoiseCapsProjectMemoriesAt200AndSkipsFileOnlyFindingsAndRecallEcho() throws Exception {
        Path workspace = Files.createDirectories(tempDir.resolve("repo-hygiene"));
        ObjectMapper mapper = JsonMapper.builder().build();
        AutomationStore autoStore = new AutomationStore(new SqliteStore(tempDir.resolve("hygiene.db")));
        MemoryIndexStore indexStore = new MemoryIndexStore(autoStore, mapper);
        SessionMemoryDistiller distiller =
            new SessionMemoryDistiller(indexStore, new WorkflowSkillSynthesizer(indexStore));

        // 1) 泛化停用词问句零误召回
        indexStore.upsertMemory(workspace, "s1", MemoryIndexStore.TYPE_DECISION, "按钮样式规范", "管理后台的提交按钮必须走统一主题变量",
            List.of("decision"));
        assertTrue(indexStore.search(workspace, null, "请帮我修复这个按钮问题", 5).isEmpty(), "泛化停用词输入不得误召回不相关记忆");

        // 2) 纯文件改动无验证记录不沉淀流水账 finding，且历史召回块不引发 decision 自激回声
        List<Message> echoTurn =
            List.of(Message.user("修改配置"), Message.user("## 任务前持久记忆召回\n- 必须使用统一变量"), Message.assistant("完成", List.of()));
        var fileOnly =
            distiller.distill(workspace, "s2", "仅改文件", echoTurn, List.of("src/A.java", "src/B.java"), List.of());
        assertEquals(0, fileOnly.savedMemories(), "无验证记录的纯文件流水账及召回块不得产出新记忆");

        // 3) 单项目超过 200 条时按衰减分自动淘汰
        for (int i = 0; i < 205; i++) {
            indexStore.upsertMemory(workspace, "s-cap", MemoryIndexStore.TYPE_FINDING, "条目-" + i, "详情-" + i,
                List.of("tag" + i));
        }
        assertEquals(MemoryIndexStore.MAX_MEMORIES_PER_PROJECT, indexStore.listMemories(workspace).size(),
            "单项目持久化记忆上限必须收敛在 200 条以内");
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
