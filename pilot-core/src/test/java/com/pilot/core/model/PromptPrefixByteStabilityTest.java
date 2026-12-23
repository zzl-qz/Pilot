package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.event.ToolCompleted;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.loop.RuntimePromptAssembler;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.agent.EnableToolsTool;
import com.pilot.kit.provider.gemini.GeminiGenerateContentAdapter;
import com.pilot.kit.provider.model.WireRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 字节级 KV Cache 前缀防漂移回归门禁（覆盖 Anthropic / OpenAI Chat / OpenAI Responses / Gemini 四协议）。
 *
 * <p>验证多轮对话叠加动态 phaseHint、runtimeGuidance（含 [运行时检查点]）、pathRules 变化与延迟工具 enable_tools
 * 激活时，稳定前缀（system / 核心 tools / 断点前历史消息）在连续轮次间保持 0 字节漂移，且满足各厂商角色交替与思考回放协议。
 */
class PromptPrefixByteStabilityTest {
    private static final URI ANTHROPIC_URI = URI.create("https://api.anthropic.com/v1/messages");
    private static final URI OPENAI_CHAT_URI = URI.create("https://api.openai.com/v1/chat/completions");
    private static final URI OPENAI_RESP_URI = URI.create("https://api.openai.com/v1/responses");
    private static final URI GEMINI_URI = URI.create("https://generativelanguage.googleapis.com/v1beta");

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final RuntimePromptAssembler assembler = new RuntimePromptAssembler();

    private final ModelProfile anthropicExplicit = ModelProfile.resolve(ANTHROPIC_URI, "claude-sonnet-4-6", "anthropic",
        ModelProfile.CACHE_EXPLICIT, "5m", null, null, ModelProfile.COMPACTION_SHORT, null);
    private final ModelProfile anthropicNone = ModelProfile.resolve(ANTHROPIC_URI, "claude-sonnet-4-6", "anthropic",
        ModelProfile.CACHE_NONE, "", null, null, ModelProfile.COMPACTION_SHORT, null);
    private final ModelProfile openaiExplicit =
        ModelProfile.resolve(URI.create("https://compat.test/v1/chat/completions"), "claude-sonnet-4-6",
            "anthropic-compatible", ModelProfile.CACHE_EXPLICIT, "", null, null, ModelProfile.COMPACTION_SHORT, null);
    private final ModelProfile openaiImplicit = ModelProfile.resolve(OPENAI_CHAT_URI, "gpt-5.1", "openai",
        ModelProfile.AUTO, "", true, null, ModelProfile.COMPACTION_SHORT, null);
    private final ModelProfile responsesProfile = ModelProfile.resolve(OPENAI_RESP_URI, "gpt-5.1", "openai",
        ModelProfile.AUTO, "", true, null, ModelProfile.COMPACTION_SHORT, null);

    @Test
    void tailDynamicPhaseHintGuidanceAndPathRulesProduceZeroBytePrefixDriftAcrossAllProtocols() {
        List<ToolDefinition> coreTools = coreDefinitions();
        List<Message> baseTurn1 = List.of(Message.system("主系统指令：严格不可变前缀"), Message.user("定位登录失败原因"));
        List<Message> turn1Req = assembler.assemble(
            new RuntimePromptAssembler.Input(baseTurn1, "控制说明\n\n" + Message.RUNTIME_CHECKPOINT_MARKER + " 优先验证根因",
                "<candidate-targets>\n- auth.ts\n</candidate-targets>", "[路径规则]\n只改 src/auth"));

        String anthThinking = ReasoningEnvelope.encodeAnthropicOutput(mapper,
            List.of(Map.of("type", "thinking", "thinking", "先读 auth.ts", "signature", "sig-1"),
                Map.of("type", "tool_use", "id", "c1")),
            "", List.of(new ToolCall("c1", "read_file", Map.of("path", "auth.ts"))), ReasoningEnvelope
                .source(ANTHROPIC_URI, "anthropic-messages", anthropicExplicit.provider(), "claude-sonnet-4-6", "key"));
        String respThinking = ReasoningEnvelope.encodeOpenAiReasoningItems(mapper,
            List.of(Map.of("type", "reasoning", "id", "rs_1", "summary", List.of(), "encrypted_content", "enc-1")));
        respThinking = ReasoningEnvelope.bind(respThinking,
            ReasoningEnvelope.source(OPENAI_RESP_URI, "responses", responsesProfile.provider(), "gpt-5.1", "key"));

        String gemThinking = ReasoningEnvelope.encodeGeminiThought(mapper, "先读 auth.ts", Map.of("c1", "gem-sig-1"));
        gemThinking = ReasoningEnvelope.bind(gemThinking, ReasoningEnvelope.source(GEMINI_URI,
            "gemini-generate-content", ModelProfile.PROVIDER_GEMINI, "gemini-2.5-pro", "key"));

        List<Message> baseTurn2Anthropic = append(baseTurn1,
            Message.assistant("", List.of(new ToolCall("c1", "read_file", Map.of("path", "auth.ts"))), anthThinking),
            Message.tool("c1", "export function login() {}"));
        List<Message> baseTurn2Responses = append(baseTurn1,
            Message.assistant("", List.of(new ToolCall("c1", "read_file", Map.of("path", "auth.ts"))), respThinking),
            Message.tool("c1", "export function login() {}"));
        List<Message> baseTurn2Generic = append(baseTurn1,
            Message.assistant("", List.of(new ToolCall("c1", "read_file", Map.of("path", "auth.ts"))), "思考过程"),
            Message.tool("c1", "export function login() {}"));
        List<Message> baseTurn2Gemini = append(baseTurn1,
            Message.assistant("", List.of(new ToolCall("c1", "read_file", Map.of("path", "auth.ts"))), gemThinking),
            Message.tool("c1", "export function login() {}"));

        List<Message> turn2ReqAnthropic = assembler.assemble(new RuntimePromptAssembler.Input(baseTurn2Anthropic,
            Message.RUNTIME_CHECKPOINT_MARKER + " 立即修复并跑测试", "", "[路径规则]\n只改 src/auth\n遵守 lint"));
        List<Message> turn2ReqResponses = assembler.assemble(
            new RuntimePromptAssembler.Input(baseTurn2Responses, "第二轮引导", "", "[路径规则]\n只改 src/auth\n遵守 lint"));
        List<Message> turn2ReqGeneric = assembler
            .assemble(new RuntimePromptAssembler.Input(baseTurn2Generic, "第二轮引导", "", "[路径规则]\n只改 src/auth\n遵守 lint"));
        List<Message> turn2ReqGemini = assembler
            .assemble(new RuntimePromptAssembler.Input(baseTurn2Gemini, "第二轮引导", "", "[路径规则]\n只改 src/auth\n遵守 lint"));
        List<Message> turn3ReqAnthropic = append(baseTurn2Anthropic, Message.assistant("候选答复", List.of()));
        List<Message> turn3WithGuidanceAnthropic =
            assembler.assemble(new RuntimePromptAssembler.Input(turn3ReqAnthropic, "补齐验证后再结束", "", ""));

        // 1. Anthropic（explicit & none）
        verifyAnthropic(anthropicExplicit, true, turn1Req, turn2ReqAnthropic, turn3WithGuidanceAnthropic, coreTools);
        verifyAnthropic(anthropicNone, false, turn1Req, turn2ReqAnthropic, turn3WithGuidanceAnthropic, coreTools);

        // 2. OpenAI Chat Compatible（implicit & explicit）
        verifyOpenAiChat(openaiImplicit, false, turn1Req, turn2ReqGeneric, coreTools);
        verifyOpenAiChat(openaiExplicit, true, turn1Req, turn2ReqGeneric, coreTools);

        // 3. OpenAI Responses
        verifyOpenAiResponses(turn1Req, turn2ReqResponses, coreTools);

        // 4. Gemini GenerateContent（含 thoughtSignature 无损回放）
        verifyGemini(turn1Req, turn2ReqGemini, assembler.assemble(new RuntimePromptAssembler.Input(
            append(baseTurn2Gemini, Message.assistant("候选答复", List.of())), "补齐验证", "", "")), coreTools);
    }

    @Test
    void explicitCacheKeepsPrefixZeroByteDriftAcrossEphemeralToggleTurns() {
        List<ToolDefinition> coreTools = coreDefinitions();
        List<Message> base = List.of(Message.system("稳定系统指令"), Message.user("分析入口"));
        List<Message> withEphemeral1 =
            assembler.assemble(new RuntimePromptAssembler.Input(base, "首次引导", "<candidate-targets/>", ""));
        List<Message> baseTurn2 = append(base, Message.assistant("已定位入口", List.of()), Message.user("继续修复"));
        List<Message> withoutEphemeral2 = assembler.assemble(new RuntimePromptAssembler.Input(baseTurn2, "", "", ""));
        List<Message> baseTurn3 = append(baseTurn2, Message.assistant("已修复代码", List.of()), Message.user("核对结果"));
        List<Message> withEphemeral3 =
            assembler.assemble(new RuntimePromptAssembler.Input(baseTurn3, "再次附加引导", "", "[路径规则]\n保持精简"));

        // Anthropic explicit: 有瞬态 → 无瞬态 → 再次有瞬态，稳定前缀零漂移且断点绝不落在瞬态块上
        JsonNode a1 = anthropicNode(anthropicExplicit, withEphemeral1, coreTools);
        JsonNode a2 = anthropicNode(anthropicExplicit, withoutEphemeral2, coreTools);
        JsonNode a3 = anthropicNode(anthropicExplicit, withEphemeral3, coreTools);
        assertZeroByteDrift(a1.path("system"), a2.path("system"), "Anthropic toggle system 1→2");
        assertZeroByteDrift(a2.path("system"), a3.path("system"), "Anthropic toggle system 2→3");
        assertZeroByteDrift(stripCacheControl(a1.path("messages").get(0).path("content").get(0)),
            a2.path("messages").get(0).path("content").get(0), "Anthropic toggle user0 1→2");
        assertZeroByteDrift(a2.path("messages").get(0), a3.path("messages").get(0), "Anthropic toggle msg0 2→3");
        assertZeroByteDrift(a2.path("messages").get(1), a3.path("messages").get(1), "Anthropic toggle msg1 2→3");
        assertZeroByteDrift(stripCacheControl(a2.path("messages").get(2).path("content").get(0)),
            a3.path("messages").get(2).path("content").get(0), "Anthropic toggle msg2 2→3");
        JsonNode a3TailBlocks = a3.path("messages").get(4).path("content");
        assertTrue(a3TailBlocks.get(0).has("cache_control"));
        assertFalse(a3TailBlocks.get(a3TailBlocks.size() - 1).has("cache_control"));

        // OpenAI Chat explicit: 有瞬态 → 无瞬态 → 再次有瞬态，断点永远落在稳定消息上
        JsonNode o1 = openAiChatNode(openaiExplicit, withEphemeral1, coreTools);
        JsonNode o2 = openAiChatNode(openaiExplicit, withoutEphemeral2, coreTools);
        JsonNode o3 = openAiChatNode(openaiExplicit, withEphemeral3, coreTools);
        assertZeroByteDrift(o1.path("messages").get(0), o2.path("messages").get(0), "OpenAI toggle system 1→2");
        assertZeroByteDrift(o2.path("messages").get(0), o3.path("messages").get(0), "OpenAI toggle system 2→3");
        assertZeroByteDrift(o2.path("messages").get(1), o3.path("messages").get(1), "OpenAI toggle user0 2→3");
        assertZeroByteDrift(o2.path("messages").get(2), o3.path("messages").get(2), "OpenAI toggle assistant1 2→3");
        assertTrue(o2.path("messages").get(3).toString().contains("cache_control"));
        assertTrue(o3.path("messages").get(5).toString().contains("cache_control"));
        assertFalse(o3.path("messages").get(o3.path("messages").size() - 1).toString().contains("cache_control"));
    }

    @Test
    void deferredToolActivationAppendsWithoutShiftingCoreToolsBytesAcrossAllProtocols() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(stubTool(ToolNames.READ_FILE, "读文件"));
        registry.register(stubTool(ToolNames.SEARCH_TEXT, "搜代码"));
        registry.register(stubTool(ToolNames.RUN_COMMAND, "跑命令"));
        registry.registerDeferred(stubTool("git_status", "查看 git 状态"));
        registry.register(stubTool("command_tasks", "查询后台任务"));

        List<ToolDefinition> beforeEnable = registry.definitions();
        assertEquals(3, beforeEnable.size(), "延迟工具默认不进入首轮 schema");

        registry.enable(List.of("git_status"));
        List<ToolDefinition> afterOne = registry.definitions();
        assertEquals(4, afterOne.size());
        // 重复启用不改序
        registry.enable(List.of("git_status", "command_tasks"));
        List<ToolDefinition> afterTwo = registry.definitions();
        assertEquals(5, afterTwo.size());

        List<Message> messages = List.of(Message.system("稳定系统提示"), Message.user("检查仓库"));

        // Anthropic（cache=none，确保 core tool 本身无 cache_control 移位干扰）
        JsonNode anthBefore = anthropicNode(anthropicNone, messages, beforeEnable);
        JsonNode anthAfter = anthropicNode(anthropicNone, messages, afterTwo);
        assertZeroByteDrift(anthBefore.path("system"), anthAfter.path("system"), "Anthropic system");
        assertArrayPrefixZeroByteDrift(anthBefore.path("tools"), anthAfter.path("tools"), beforeEnable.size(),
            "Anthropic core tools");

        // OpenAI Chat
        JsonNode chatBefore = openAiChatNode(openaiImplicit, messages, beforeEnable);
        JsonNode chatAfter = openAiChatNode(openaiImplicit, messages, afterTwo);
        assertArrayPrefixZeroByteDrift(chatBefore.path("tools"), chatAfter.path("tools"), beforeEnable.size(),
            "OpenAI Chat core tools");

        // OpenAI Responses
        JsonNode respBefore = openAiResponsesNode(messages, beforeEnable);
        JsonNode respAfter = openAiResponsesNode(messages, afterTwo);
        assertArrayPrefixZeroByteDrift(respBefore.path("tools"), respAfter.path("tools"), beforeEnable.size(),
            "OpenAI Responses core tools");

        // Gemini
        JsonNode gemBefore = geminiNode(messages, beforeEnable);
        JsonNode gemAfter = geminiNode(messages, afterTwo);
        assertZeroByteDrift(gemBefore.path("systemInstruction"), gemAfter.path("systemInstruction"), "Gemini system");
        assertArrayPrefixZeroByteDrift(gemBefore.path("tools").get(0).path("functionDeclarations"),
            gemAfter.path("tools").get(0).path("functionDeclarations"), beforeEnable.size(), "Gemini core tools");
    }

    @Test
    void compactionReuseKeepsPrefixZeroByteDriftAcrossAllProtocols() {
        List<ToolDefinition> coreTools = coreDefinitions();
        List<Message> history = List.of(Message.system("稳定系统前缀"), Message.user("第一问"),
            Message.assistant("第一答", List.of()), Message.user("第二问"));
        List<Message> compaction = append(history, Message.user("请压缩以上历史"));

        JsonNode anthMain = anthropicNode(anthropicExplicit, history, coreTools);
        JsonNode anthComp = ModelRequestScope.within("compaction", "ses-1", true,
            () -> anthropicNode(anthropicExplicit, compaction, coreTools));
        assertZeroByteDrift(anthMain.path("system"), anthComp.path("system"), "Anthropic compaction system");
        assertZeroByteDrift(anthMain.path("tools"), anthComp.path("tools"), "Anthropic compaction tools");
        assertEquals("none", anthComp.path("tool_choice").path("type").asString());

        JsonNode respMain =
            ModelRequestScope.within("main", "ses-1", false, () -> openAiResponsesNode(history, coreTools));
        JsonNode respComp =
            ModelRequestScope.within("compaction", "ses-1", true, () -> openAiResponsesNode(compaction, coreTools));
        assertZeroByteDrift(respMain.path("tools"), respComp.path("tools"), "Responses compaction tools");
        assertArrayPrefixZeroByteDrift(respMain.path("input"), respComp.path("input"), history.size(),
            "Responses compaction input prefix");
        assertEquals("none", respComp.path("tool_choice").asString());

        JsonNode gemMain = geminiNode(history, coreTools);
        JsonNode gemComp =
            ModelRequestScope.within("compaction", "ses-1", true, () -> geminiNode(compaction, coreTools));
        assertZeroByteDrift(gemMain.path("systemInstruction"), gemComp.path("systemInstruction"), "Gemini compaction");
        assertZeroByteDrift(gemMain.path("tools"), gemComp.path("tools"), "Gemini compaction tools");
        assertEquals("NONE", gemComp.path("toolConfig").path("functionCallingConfig").path("mode").asString());
    }

    @Test
    void crossSessionSystemPromptHasZeroByteDriftAcrossWorkspacesAndNoJavaBiasInCoreTools() {
        PromptLibrary prompts = PromptLibrary.classpathOnly();
        Set<String> coreNames = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR, ToolNames.GLOB_FILES,
            ToolNames.SEARCH_TEXT, ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.APPLY_PATCH,
            ToolNames.RUN_COMMAND, ToolNames.UPDATE_PLAN, ToolNames.ASK_USER, ToolNames.SPAWN_AGENT);

        String promptWsA = prompts.system(PromptLibrary.environment("/tmp/node-service-alpha"), coreNames);
        String promptWsB = prompts.system(PromptLibrary.environment("/var/projects/python-ml-beta"), coreNames);
        assertArrayEquals(promptWsA.getBytes(StandardCharsets.UTF_8), promptWsB.getBytes(StandardCharsets.UTF_8),
            "不同工作区的静态顶层系统提示词必须 0 字节漂移，才能命中跨会话首轮 KV Cache");

        // 即使两个工作区启用了 use_skill 且拥有不同项目级技能目录，skills 段位于全部纯静态段之后，
        // 不会打断前面完整的跨会话静态前缀。
        Set<String> withSkills = new LinkedHashSet<>(coreNames);
        withSkills.add(ToolNames.USE_SKILL);
        Map<String, String> varsA = new LinkedHashMap<>(PromptLibrary.environment("/tmp/node-service-alpha"));
        varsA.put("skills", "- frontend-audit：前端审计");
        Map<String, String> varsB = new LinkedHashMap<>(PromptLibrary.environment("/var/projects/python-ml-beta"));
        varsB.put("skills", "- ml-eval：模型评测");
        String withSkillsA = prompts.system(varsA, withSkills);
        String withSkillsB = prompts.system(varsB, withSkills);
        assertTrue(withSkillsA.startsWith(promptWsA), "含工作区技能目录的系统提示词必须完整复用全部静态前缀");
        assertTrue(withSkillsB.startsWith(promptWsB), "不同工作区技能目录必须后置在全部静态段之后，不得打断前缀");

        assertFalse(prompts.get("tools/glob_files").contains(".java"), "glob_files 示例不得硬编码 .java 偏置");
        assertFalse(prompts.get("tools/search_text").contains(".java"), "search_text 示例不得硬编码 .java 偏置");
        assertFalse(prompts.get("tools/apply_patch").contains(".java"), "apply_patch 示例不得硬编码 .java 偏置");
    }

    @Test
    void deepSeekGuidanceSurvivesToolActivationButNotPhaseRoutingOrCheckpoints() {
        String system = "稳定系统指令";
        String guidance = PromptLibrary.classpathOnly().get("model/deepseek-coding").strip();
        var deepSeek = ModelProfile.resolve(null, "deepseek-flash", ModelProfile.PROVIDER_DEEPSEEK, null, null, null,
            null, null, null);
        ToolRegistry registry = new ToolRegistry();
        for (String name : List.of(ToolNames.READ_FILE, ToolNames.EDIT_FILE, ToolNames.CLASSIFY_REQUEST,
            ToolNames.REQUEST_PLAN_APPROVAL, ToolNames.BROWSER)) {
            registry.register(stubTool(name, name));
        }
        registry.register(new EnableToolsTool(registry));
        List<JsonNode> requests = new ArrayList<>();
        ModelClient planner = new ModelClient() {
            @Override
            public ModelProfile profile() {
                return deepSeek;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                requests.add(openAiChatNode(deepSeek, messages, tools));
                var call = requests.size() == 1
                    ? new ToolCall("open", EnableToolsTool.NAME, Map.of("names", List.of(ToolNames.BROWSER)))
                    : new ToolCall("read", ToolNames.READ_FILE, Map.of("path", "src/index.ts"));
                return new ModelResponse("", List.of(call));
            }
        };
        ModelClient executor = (messages, tools) -> {
            requests.add(openAiChatNode(ModelProfile.generic(), messages, tools));
            return new ModelResponse("已查证", List.of());
        };
        var router = new PhaseRoutingModelClient(planner, executor);
        var loop = new AgentLoop(router, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(6, 0, 5, system, List::of, 100_000, false)).withPhaseRouter(router);
        List<List<Message>> checkpoints = new ArrayList<>();
        var result = loop.run("查证入口", List.of(), event -> {
            if (event instanceof ToolCompleted done && "read".equals(done.callId())) {
                router.switchToExecution("切换到其他供应商");
            }
        }, history -> checkpoints.add(List.copyOf(history)));

        assertNull(result.failureCode());
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());
        assertEquals(3, requests.size());
        JsonNode first = requests.getFirst();
        JsonNode second = requests.get(1);
        assertEquals(system + "\n\n" + guidance, first.path("messages").get(0).path("content").asString());
        assertZeroByteDrift(first.path("messages").get(0), second.path("messages").get(0), "DeepSeek system");
        int coreCount = first.path("tools").size();
        assertEquals(5, coreCount);
        assertEquals(coreCount + 1, second.path("tools").size());
        assertArrayPrefixZeroByteDrift(first.path("tools"), second.path("tools"), coreCount, "DeepSeek core tools");
        assertEquals(ToolNames.BROWSER, second.path("tools").get(coreCount).path("function").path("name").asString());
        assertEquals(system, requests.getLast().path("messages").get(0).path("content").asString());
        assertFalse(checkpoints.isEmpty());
        assertTrue(checkpoints.stream().flatMap(List::stream).noneMatch(m -> m.content().contains(guidance)));
        assertTrue(result.conversation().stream().noneMatch(m -> m.content().contains(guidance)));
    }

    @Test
    void meteredAgentLoopReportsAppendOnlyAcrossEphemeralGuidanceWithoutPollutingHistory() {
        List<RequestReport> reports = new ArrayList<>();
        ModelClient raw = new ModelClient() {
            private int turn;

            @Override
            public ModelProfile profile() {
                return openaiImplicit;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return switch (++turn) {
                    case 1 -> new ModelResponse("", List.of(new ToolCall("c1", ToolNames.LIST_DIR, Map.of())));
                    case 2 -> new ModelResponse("",
                        List.of(new ToolCall("c2", ToolNames.READ_FILE, Map.of("path", "src/index.ts"))));
                    default -> new ModelResponse("全部完成", List.of());
                };
            }
        };
        MeteredModelClient metered = new MeteredModelClient(raw, "ses-meter", "main", List.of(), reports::add);
        ToolRegistry registry = new ToolRegistry();
        registry.register(stubTool(ToolNames.LIST_DIR, "列目录"));
        registry.register(stubTool(ToolNames.READ_FILE, "读文件"));

        AgentLoop loop = new AgentLoop(metered, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(6, 0, 5, "稳定系统前缀", List::of, 100_000, false))
            .withInitialPhaseHint("<candidate-targets>\n- src/index.ts\n</candidate-targets>", Set.of("src/index.ts"))
            .withScopedRules(paths -> paths.isEmpty() ? "" : "仅修改 src 目录");

        AgentLoop.Result result = loop.run("排查入口逻辑", List.of(), ignored -> {
        });
        assertNull(result.failureCode());
        assertEquals(3, reports.size());
        assertEquals("initial", reports.get(0).prefix().change());
        assertEquals("append_only", reports.get(1).prefix().change(),
            "首轮 phaseHint 退场与 pathRules 出现不应将稳定前缀误判为 history_changed 或 instructions_changed");
        assertEquals("append_only", reports.get(2).prefix().change());
        assertFalse(result.conversation().stream().anyMatch(Message::isEphemeralRuntimeContext), "瞬态尾部上下文绝不能进入持久化会话历史");
    }

    @Test
    void tenTurnGpt6SolRunKeepsSystemPrefixCacheKeyAndSpilledOutputsByteIdentical(@TempDir Path spillDir)
        throws Exception {
        ModelProfile gpt6Sol = ModelProfile.resolve(OPENAI_RESP_URI, "gpt-6-sol", "openai", ModelProfile.AUTO, "", true,
            null, ModelProfile.COMPACTION_SHORT, null);
        OpenAiResponsesModelClient responsesEncoder = new OpenAiResponsesModelClient(http, mapper, OPENAI_RESP_URI,
            "key", "gpt-6-sol", Duration.ofSeconds(10), gpt6Sol, Set.of());
        OpenAiCompatibleModelClient chatEncoder =
            new OpenAiCompatibleModelClient(http, mapper, OPENAI_CHAT_URI, "key", "gpt-6-sol").withProfile(gpt6Sol);
        AnthropicMessagesModelClient anthropicEncoder = new AnthropicMessagesModelClient(http, mapper, ANTHROPIC_URI,
            "key", "claude-sonnet-4-6", Duration.ofSeconds(10), anthropicExplicit, Set.of());

        String bigFile = "line-code-payload-0123456789\n".repeat(950);
        String bigSearch = "src/App.java:42: match-entry-payload\n".repeat(450);
        String bigCmd = "任务ID: cmd_9\n状态: COMPLETED\n退出码: 0\n命令: mvn test\n输出:\n"
            + "[INFO] test-progress-line-0123456789\n".repeat(600)
            + "Tests run: 24, Failures: 0\n[INFO] BUILD SUCCESS\n";
        ToolRegistry registry = buildTenTurnRegistry(bigFile, bigSearch, bigCmd);

        List<JsonNode> respBodies = new ArrayList<>();
        List<JsonNode> chatBodies = new ArrayList<>();
        List<JsonNode> anthBodies = new ArrayList<>();
        List<List<Message>> rawRequests = new ArrayList<>();
        List<RequestReport> reports = new ArrayList<>();
        ModelClient scripted = new ModelClient() {
            private int turn;

            @Override
            public ModelProfile profile() {
                return gpt6Sol;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                rawRequests.add(List.copyOf(messages));
                respBodies.add(canonicalNode(responsesEncoder.requestBody(messages, tools, true)));
                chatBodies.add(canonicalNode(chatEncoder.requestBody(messages, tools, true)));
                anthBodies.add(canonicalNode(anthropicEncoder.requestBody(messages, tools, true)));
                return scriptedTenTurnResponse(++turn);
            }
        };

        String systemPrompt = "静态系统主指令：严格不可变前缀\n\n" + ContextComposition.DYNAMIC_SYSTEM_BOUNDARY + "\n技能目录：- audit";
        AtomicReference<String> frozenTaskCtx = new AtomicReference<>("当前工作区：roverSuite\n今天：2026-12-17");
        MeteredModelClient metered = new MeteredModelClient(scripted, "ses-10turn", "main", List.of(), reports::add);
        AgentLoop loop = new AgentLoop(metered, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            new AgentLoop.Config(14, 0, 12, systemPrompt, List::of, 200_000, false)).withSpilloverDir(spillDir)
            .withTaskContext(frozenTaskCtx::get)
            .withInitialPhaseHint("<candidate-targets>\n- src/Big.java\n</candidate-targets>", Set.of("src/Big.java"))
            .withScopedRules(paths -> paths.isEmpty() ? "" : "遵循 roverSuite 规范");

        AgentLoop.Result result = loop.run("执行 10 轮开发与验证任务", List.of(), ignored -> {
        });
        assertNull(result.failureCode());
        assertTenTurnPrefixInvariants(respBodies, chatBodies, anthBodies, rawRequests, reports);
        assertTenTurnSpilloverInvariants(rawRequests.getLast(), spillDir, bigFile, bigSearch, bigCmd);
    }

    private ToolRegistry buildTenTurnRegistry(String bigFile, String bigSearch, String bigCmd) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(stubTool(ToolNames.READ_FILE, "读文件", bigFile));
        registry.register(stubTool(ToolNames.SEARCH_TEXT, "搜代码", bigSearch));
        registry.register(stubTool(ToolNames.RUN_COMMAND, "跑命令", bigCmd));
        registry.register(stubTool(ToolNames.MANAGE_SERVICE, "管理本地服务", "service=web status=RUNNING port=3000"));
        registry.register(stubTool(ToolNames.UPDATE_PLAN, "更新计划", "计划已更新（2/4 完成）"));
        registry.register(new EnableToolsTool(registry));
        registry.registerDeferred(stubTool("git_diff", "查看 git 差异", "diff --git a/App.java b/App.java"));
        return registry;
    }

    private static ModelResponse scriptedTenTurnResponse(int turn) {
        return switch (turn) {
            case 1 -> new ModelResponse("", List.of(new ToolCall("c1", ToolNames.UPDATE_PLAN, Map.of("step", "1"))));
            case 2 ->
                new ModelResponse("", List.of(new ToolCall("c2", ToolNames.READ_FILE, Map.of("path", "src/Big.java"))));
            case 3 ->
                new ModelResponse("", List.of(new ToolCall("c3", ToolNames.SEARCH_TEXT, Map.of("pattern", "match"))));
            case 4 ->
                new ModelResponse("", List.of(new ToolCall("c4", ToolNames.MANAGE_SERVICE, Map.of("action", "start"))));
            case 5 -> new ModelResponse("",
                List.of(new ToolCall("c5", ToolNames.RUN_COMMAND, Map.of("command", "mvn test"))));
            case 6 -> new ModelResponse("", List.of(new ToolCall("c6", ToolNames.UPDATE_PLAN, Map.of("step", "2"))));
            case 7 -> new ModelResponse("",
                List.of(new ToolCall("c7", EnableToolsTool.NAME, Map.of("names", List.of("git_diff")))));
            case 8 -> new ModelResponse("", List.of(new ToolCall("c8", "git_diff", Map.of())));
            case 9 -> new ModelResponse("", List.of(new ToolCall("c9", ToolNames.UPDATE_PLAN, Map.of("step", "3"))));
            default -> new ModelResponse("10 轮验证全部完成", List.of());
        };
    }

    private static void assertTenTurnPrefixInvariants(List<JsonNode> respBodies, List<JsonNode> chatBodies,
        List<JsonNode> anthBodies, List<List<Message>> rawRequests, List<RequestReport> reports) {
        assertEquals(10, respBodies.size(), "应完整跑满 10 轮模型调用");
        String expectedCacheKey = respBodies.getFirst().path("prompt_cache_key").asString();
        assertTrue(expectedCacheKey.startsWith("pilot-"), "gpt-6-sol 必须发送非空 prompt_cache_key");

        int coreToolCount = respBodies.getFirst().path("tools").size();
        for (int t = 0; t < 10; t++) {
            JsonNode resp = respBodies.get(t);
            JsonNode chat = chatBodies.get(t);
            JsonNode anth = anthBodies.get(t);
            assertZeroByteDrift(respBodies.getFirst().path("input").get(0), resp.path("input").get(0),
                "Responses system T1→T" + (t + 1));
            assertZeroByteDrift(chatBodies.getFirst().path("messages").get(0), chat.path("messages").get(0),
                "Chat system T1→T" + (t + 1));
            assertZeroByteDrift(anthBodies.getFirst().path("system"), anth.path("system"),
                "Anthropic system T1→T" + (t + 1));
            assertEquals(expectedCacheKey, resp.path("prompt_cache_key").asString(), "Responses cache key T" + (t + 1));
            assertEquals(expectedCacheKey, chat.path("prompt_cache_key").asString(), "Chat cache key T" + (t + 1));
            assertArrayPrefixZeroByteDrift(respBodies.getFirst().path("tools"), resp.path("tools"), coreToolCount,
                "Responses core tools T" + (t + 1));
            assertArrayPrefixZeroByteDrift(chatBodies.getFirst().path("tools"), chat.path("tools"), coreToolCount,
                "Chat core tools T" + (t + 1));
        }

        for (int t = 1; t < 7; t++) {
            assertZeroByteDrift(respBodies.get(0).path("tools"), respBodies.get(t).path("tools"),
                "Responses tools unchanged T1→T" + (t + 1));
        }
        assertEquals(coreToolCount + 1, respBodies.get(7).path("tools").size());
        assertEquals("git_diff", respBodies.get(7).path("tools").get(coreToolCount).path("name").asString());
        for (int t = 8; t < 10; t++) {
            assertZeroByteDrift(respBodies.get(7).path("tools"), respBodies.get(t).path("tools"),
                "Responses tools stable after enable T8→T" + (t + 1));
        }

        for (int t = 1; t < 10; t++) {
            int prevStableLen = stableMessageCount(rawRequests.get(t - 1));
            assertArrayPrefixZeroByteDrift(respBodies.get(t - 1).path("input"), respBodies.get(t).path("input"),
                prevStableLen, "Responses history prefix T" + t + "→T" + (t + 1));
        }
        assertEquals("initial", reports.get(0).prefix().change());
        for (int t = 1; t < 10; t++) {
            String expected = (t == 7) ? "tools_changed" : "append_only";
            assertEquals(expected, reports.get(t).prefix().change(), "Turn " + (t + 1) + " prefix change");
        }
    }

    private static void assertTenTurnSpilloverInvariants(List<Message> finalTurn, Path spillDir, String bigFile,
        String bigSearch, String bigCmd) throws Exception {
        for (Message message : finalTurn) {
            if (!"tool".equals(message.role())) {
                continue;
            }
            int limit =
                "c2".equals(message.toolCallId()) ? 23_500 : ("c5".equals(message.toolCallId()) ? 16_500 : 7_800);
            assertTrue(message.content().length() <= limit, "工具输出首写定型后超限（callId=" + message.toolCallId() + "，上限 "
                + limit + "，实际 " + message.content().length() + "）");
        }
        assertEquals(bigFile, Files.readString(spillDir.resolve("run").resolve("read_file-c2.txt")));
        assertEquals(bigSearch, Files.readString(spillDir.resolve("run").resolve("search_text-c3.txt")));
        assertEquals(bigCmd, Files.readString(spillDir.resolve("run").resolve("run_command-c5.txt")));
    }

    private static int stableMessageCount(List<Message> messages) {
        int end = messages.size();
        while (end > 0 && messages.get(end - 1).isEphemeralRuntimeContext()) {
            end--;
        }
        return end;
    }

    private void verifyAnthropic(ModelProfile profile, boolean explicit, List<Message> turn1, List<Message> turn2,
        List<Message> turn3AssistantTail, List<ToolDefinition> tools) {
        JsonNode b1 = anthropicNode(profile, turn1, tools);
        JsonNode b2 = anthropicNode(profile, turn2, tools);
        JsonNode b3 = anthropicNode(profile, turn3AssistantTail, tools);

        assertZeroByteDrift(b1.path("system"), b2.path("system"), "Anthropic system T1→T2");
        assertZeroByteDrift(b2.path("system"), b3.path("system"), "Anthropic system T2→T3");
        assertZeroByteDrift(b1.path("tools"), b2.path("tools"), "Anthropic tools T1→T2");

        assertAnthropicAlternates(b1.path("messages"));
        assertAnthropicAlternates(b2.path("messages"));
        assertAnthropicAlternates(b3.path("messages"));

        // 稳定首条 user 块（去掉 cache_control 比较正文结构）字节恒等
        assertZeroByteDrift(stripCacheControl(b1.path("messages").get(0).path("content").get(0)),
            b2.path("messages").get(0).path("content").get(0), "Anthropic first user block");
        // 本轮 thinking 完整回放（未被尾部瞬态 user 误剥离）
        assertEquals("thinking", b2.path("messages").get(1).path("content").get(0).path("type").asString());

        if (explicit) {
            // Turn 1 断点落在稳定 user 文本块上，绝不落在末尾瞬态 block 上
            JsonNode t1Blocks = b1.path("messages").get(0).path("content");
            assertTrue(t1Blocks.get(0).has("cache_control"));
            assertFalse(t1Blocks.get(t1Blocks.size() - 1).has("cache_control"), "瞬态尾块不得携带 cache_control");
            // Turn 2 断点落在 tool_result 上，绝不落在末尾 [运行时检查点]/pathRules 上
            JsonNode t2Blocks = b2.path("messages").get(2).path("content");
            assertEquals("tool_result", t2Blocks.get(0).path("type").asString());
            assertTrue(t2Blocks.get(0).has("cache_control"));
            assertFalse(t2Blocks.get(t2Blocks.size() - 1).has("cache_control"));
            // Turn 3 尾部为 assistant + 瞬态 guidance：断点落在 assistant，瞬态独立成 user 且无断点
            JsonNode t3Msgs = b3.path("messages");
            assertEquals("assistant", t3Msgs.get(t3Msgs.size() - 2).path("role").asString());
            assertTrue(t3Msgs.get(t3Msgs.size() - 2).path("content").get(0).has("cache_control"));
            assertEquals("user", t3Msgs.get(t3Msgs.size() - 1).path("role").asString());
            assertFalse(t3Msgs.get(t3Msgs.size() - 1).path("content").get(0).has("cache_control"));
        }
    }

    private void verifyOpenAiChat(ModelProfile profile, boolean explicit, List<Message> turn1, List<Message> turn2,
        List<ToolDefinition> tools) {
        JsonNode b1 = openAiChatNode(profile, turn1, tools);
        JsonNode b2 = openAiChatNode(profile, turn2, tools);

        assertZeroByteDrift(b1.path("tools"), b2.path("tools"), "OpenAI Chat tools");
        assertZeroByteDrift(b1.path("messages").get(0), b2.path("messages").get(0), "OpenAI Chat system");
        assertEquals("思考过程", b2.path("messages").get(2).path("reasoning_content").asString(),
            "尾部瞬态上下文不得剥离当前轮 reasoning_content");
        if (!explicit) {
            assertArrayPrefixZeroByteDrift(b1.path("messages"), b2.path("messages"), 2, "OpenAI Chat implicit prefix");
        } else {
            // 显式缓存断点：Turn 1 断点在 messages[1]（稳定 user），Turn 2 断点在 messages[3]（tool），瞬态尾消息不标断点
            assertFalse(b1.path("messages").get(b1.path("messages").size() - 1).toString().contains("cache_control"));
            assertFalse(b2.path("messages").get(b2.path("messages").size() - 1).toString().contains("cache_control"));
            assertTrue(b1.path("messages").get(1).toString().contains("cache_control"));
            assertTrue(b2.path("messages").get(3).toString().contains("cache_control"));
        }
    }

    private void verifyOpenAiResponses(List<Message> turn1, List<Message> turn2, List<ToolDefinition> tools) {
        JsonNode b1 = ModelRequestScope.within("main", "ses-resp", false, () -> openAiResponsesNode(turn1, tools));
        JsonNode b2 = ModelRequestScope.within("main", "ses-resp", false, () -> openAiResponsesNode(turn2, tools));

        assertZeroByteDrift(b1.path("tools"), b2.path("tools"), "OpenAI Responses tools");
        assertZeroByteDrift(b1.path("prompt_cache_key"), b2.path("prompt_cache_key"), "OpenAI Responses cache key");
        assertArrayPrefixZeroByteDrift(b1.path("input"), b2.path("input"), 2, "OpenAI Responses input prefix");
        // 本轮 encrypted_content 推理项完整回放
        assertEquals("reasoning", b2.path("input").get(2).path("type").asString());
        assertEquals("enc-1", b2.path("input").get(2).path("encrypted_content").asString());
    }

    private void verifyGemini(List<Message> turn1, List<Message> turn2, List<Message> turn3AssistantTail,
        List<ToolDefinition> tools) {
        JsonNode b1 = geminiNode(turn1, tools);
        JsonNode b2 = geminiNode(turn2, tools);
        JsonNode b3 = geminiNode(turn3AssistantTail, tools);

        assertZeroByteDrift(b1.path("systemInstruction"), b2.path("systemInstruction"), "Gemini system T1→T2");
        assertZeroByteDrift(b2.path("systemInstruction"), b3.path("systemInstruction"), "Gemini system T2→T3");
        assertZeroByteDrift(b1.path("tools"), b2.path("tools"), "Gemini tools");
        assertGeminiAlternates(b1.path("contents"));
        assertGeminiAlternates(b2.path("contents"));
        assertGeminiAlternates(b3.path("contents"));
        assertZeroByteDrift(b1.path("contents").get(0).path("parts").get(0),
            b2.path("contents").get(0).path("parts").get(0), "Gemini first user part");
        assertZeroByteDrift(b2.path("contents").get(0), b3.path("contents").get(0), "Gemini T2→T3 contents[0]");
        assertZeroByteDrift(b2.path("contents").get(1), b3.path("contents").get(1), "Gemini T2→T3 contents[1]");
        assertEquals("gem-sig-1", b2.path("contents").get(1).path("parts").get(0).path("thoughtSignature").asString(),
            "尾部瞬态上下文不得丢失 Gemini functionCall.thoughtSignature");
        assertZeroByteDrift(b2.path("contents").get(2).path("parts").get(0),
            b3.path("contents").get(2).path("parts").get(0), "Gemini T2→T3 functionResponse");
    }

    private JsonNode anthropicNode(ModelProfile profile, List<Message> messages, List<ToolDefinition> tools) {
        var client = new AnthropicMessagesModelClient(http, mapper, ANTHROPIC_URI, "key", "claude-sonnet-4-6",
            Duration.ofSeconds(10), profile, Set.of());
        return canonicalNode(client.requestBody(messages, tools, true));
    }

    private JsonNode openAiChatNode(ModelProfile profile, List<Message> messages, List<ToolDefinition> tools) {
        var client =
            new OpenAiCompatibleModelClient(http, mapper, OPENAI_CHAT_URI, "key", profile.model()).withProfile(profile);
        return canonicalNode(client.requestBody(messages, tools, true));
    }

    private JsonNode openAiResponsesNode(List<Message> messages, List<ToolDefinition> tools) {
        var client = new OpenAiResponsesModelClient(http, mapper, OPENAI_RESP_URI, "key", "gpt-5.1",
            Duration.ofSeconds(10), responsesProfile, Set.of());
        return canonicalNode(client.requestBody(messages, tools, true));
    }

    private JsonNode geminiNode(List<Message> messages, List<ToolDefinition> tools) {
        GeminiGenerateContentAdapter adapter = new GeminiGenerateContentAdapter(mapper, GEMINI_URI, "key");
        WireModelClient client =
            WireModelClient.gemini(http, mapper, GEMINI_URI, "key", "gemini-2.5-pro", Duration.ofSeconds(10));
        WireRequest wire = client.toWireRequest(messages, tools);
        return mapper.readTree(adapter.encodeRequestJson(wire));
    }

    private JsonNode canonicalNode(Map<String, Object> body) {
        return mapper.readTree(mapper.writeValueAsString(CanonicalJson.ordered(body)));
    }

    private JsonNode stripCacheControl(JsonNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        node.properties().forEach(e -> {
            if (!"cache_control".equals(e.getKey())) {
                map.put(e.getKey(), mapper.convertValue(e.getValue(), Object.class));
            }
        });
        return canonicalNode(map);
    }

    private static void assertZeroByteDrift(JsonNode expected, JsonNode actual, String label) {
        assertArrayEquals(expected.toString().getBytes(StandardCharsets.UTF_8),
            actual.toString().getBytes(StandardCharsets.UTF_8), label + " 发生字节级前缀漂移");
    }

    private static void assertArrayPrefixZeroByteDrift(JsonNode first, JsonNode second, int prefixLength,
        String label) {
        assertTrue(first.isArray() && second.isArray());
        assertTrue(first.size() >= prefixLength && second.size() >= prefixLength);
        for (int i = 0; i < prefixLength; i++) {
            assertZeroByteDrift(first.get(i), second.get(i), label + "[" + i + "]");
        }
    }

    private static void assertAnthropicAlternates(JsonNode messages) {
        String prev = "";
        for (JsonNode msg : messages) {
            String role = msg.path("role").asString();
            assertTrue("user".equals(role) || "assistant".equals(role), "非法角色：" + role);
            assertFalse(role.equals(prev), "Anthropic messages 出现连续同角色：" + messages);
            prev = role;
        }
    }

    private static void assertGeminiAlternates(JsonNode contents) {
        String prev = "";
        for (JsonNode item : contents) {
            String role = item.path("role").asString();
            assertTrue("user".equals(role) || "model".equals(role), "非法角色：" + role);
            assertFalse(role.equals(prev), "Gemini contents 出现连续同角色：" + contents);
            prev = role;
        }
    }

    private static List<ToolDefinition> coreDefinitions() {
        return List.of(
            new ToolDefinition(ToolNames.READ_FILE, "读取文件",
                Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")))),
            new ToolDefinition(ToolNames.RUN_COMMAND, "运行命令",
                Map.of("type", "object", "properties", Map.of("command", Map.of("type", "string")))));
    }

    private static List<Message> append(List<Message> base, Message... extra) {
        List<Message> out = new ArrayList<>(base);
        out.addAll(List.of(extra));
        return List.copyOf(out);
    }

    private static Tool stubTool(String name, String description) {
        return stubTool(name, description, "ok");
    }

    private static Tool stubTool(String name, String description, String output) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return output;
            }
        };
    }
}
