package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestReport;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.AgentRunPrepModeResolver.ResolvedModes;
import com.pilot.server.agent.AgentRunPreparation.PreparationInput;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.run.RunRegistry;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.QueuedMessageRepository;

/** 补充验证 3Q-3 拆分协作类与边界兜底行为。 */
class AgentRunPrepModulesTest {

    @TempDir
    Path tempDir;

    @Test
    void modeResolverHandlesSideSessionPrecedenceEgoBrowserAndAttachmentDeferredTools() {
        PreparationInput sideInput = new PreparationInput("s1", "r1", "/boost /goal 改动文件", null, false, List.of(),
            false, null, false, Set.of(), List.of());
        ResolvedModes sideModes = AgentRunPrepModeResolver.resolveModes(sideInput, true, false, true);
        assertTrue(sideModes.isPlanMode());
        assertFalse(sideModes.isBoostActive());
        assertFalse(sideModes.isGoalModeActive());

        PreparationInput egoInput = new PreparationInput("s1", "r2", "/ego-browser 打开页面", null, false,
            List.of(Message.assistant("",
                List.of(new ToolCall("c1", "enable_tools", Map.of("names", List.of("git_log", "  ")))))),
            false, null, false, Set.of(), null, true);
        ResolvedModes egoModes = AgentRunPrepModeResolver.resolveModes(egoInput, false, false, false);
        assertTrue(egoModes.isBrowserModeActive());
        assertTrue(egoModes.isEgoBrowserModeActive());
        List<String> deferred = AgentRunPrepModeResolver.resolveModeDeferredTools(egoInput, egoModes);
        assertTrue(deferred.contains("git_log"));
        assertTrue(deferred.contains(ToolNames.BROWSER_AGENT));
        assertTrue(deferred.contains("read_attachment"));

        ToolRegistry registry = new ToolRegistry();
        registry.register(stubTool("read_file"));
        registry.registerDeferred(stubTool("publish_artifact"));
        registry.registerDeferred(stubTool("git_log"));
        Set<String> stableAct = AgentRunPrepModeResolver.stablePromptTools(registry, false, true, true);
        assertTrue(stableAct.containsAll(List.of("read_file", "publish_artifact", ToolNames.SPAWN_AGENT,
            ToolNames.BROWSER_AGENT)));
        assertFalse(stableAct.contains("git_log"));

        Set<String> stablePlan = AgentRunPrepModeResolver.stablePromptTools(registry, true, true, false);
        assertTrue(stablePlan.contains("read_file"));
        assertFalse(stablePlan.contains("publish_artifact"));
        assertFalse(stablePlan.contains(ToolNames.BROWSER_AGENT));
    }

    @Test
    void contextMentionResolverSkipsOversizedBinaryAndSensitiveFilesAndTrimsTrailingPunctuation() throws IOException {
        Path ws = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(ws.resolve("note.txt"), "hello world\nsecond line");
        Files.write(ws.resolve("big.txt"), new byte[513 * 1024]);
        Files.write(ws.resolve("bin.dat"), new byte[] {1, 2, 0, 4});
        Files.writeString(ws.resolve(".env"), "SECRET=123");

        ContextMentionResolver resolver = new ContextMentionResolver(null, null);
        PathValidator validator = new PathValidator(ws);
        String out = resolver.resolve("s1", ws, validator,
            "请看 @file:note.txt，以及 @file:big.txt @file:bin.dat @file:.env 和 foo@bar.com。");

        assertTrue(out.contains("1: hello world"), out);
        assertTrue(out.contains("### @file:big.txt\n（二进制或大文件，已跳过正文内联）"), out);
        assertTrue(out.contains("### @file:bin.dat\n（二进制或大文件，已跳过正文内联）"), out);
        assertTrue(out.contains("疑似敏感凭据或密钥文件"), out);
        assertFalse(out.contains("SECRET=123"), out);
    }

    @Test
    void sessionContextMaintenanceNormalizesSuggestionsTracksWarmCacheAndPrefixSnapshot() {
        SessionService sessions = new SessionService();
        ConversationRepository conversations = mock(ConversationRepository.class);
        when(conversations.load("s1")).thenReturn(List.of(Message.user("检查端口配置"), Message.assistant("已完成检查", List.of())));
        ModelClient client = (msgs, defs) -> new ModelResponse("\"运行回归测试\n确认无误\"", List.of());
        AgentProperties properties = new AgentProperties(tempDir.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        ModelSettings settings = new ModelSettings(
            new ModelProperties("k", "https://api.example.com/v1", "gpt-test", List.of()), new InMemorySettingsStore());
        SessionContextMaintenance maintenance = new SessionContextMaintenance(
            new SessionContextMaintenance.ContextDeps(sessions, conversations, new RunRegistry(),
                new SessionQueue(new QueuedMessageRepository(), sid -> false)),
            new SessionContextMaintenance.ModelDeps(client, properties, settings), mock(AgentRunPreparation.class),
            new DeferredToolRegistry(), (sid, rid, ev) -> {
            });

        var suggestion = maintenance.suggestNextStep("s1", true);
        assertFalse(suggestion.skipped());
        assertEquals("运行回归测试 确认无误", suggestion.suggestion());

        ModelUsage cachedUsage = new ModelUsage(10, 5, 0, 10, 0, true, true, false);
        assertFalse(SessionContextMaintenance.isWarmCacheReport(null));
        assertFalse(SessionContextMaintenance.isWarmCacheReport(new RequestReport("r1", "compaction", "m", "p", 0L,
            100L, 10L, "ok", cachedUsage, null, null, null, null, null)));
        assertTrue(SessionContextMaintenance.isWarmCacheReport(
            new RequestReport("r2", "main", "m", "p", 0L, 100L, 10L, "ok", cachedUsage, null, null, null, null, null)));

        SessionPrefixSnapshot snap = new SessionPrefixSnapshot(tempDir.toString(), null, null, null, false);
        assertEquals("", snap.getSystemPrompt());
        assertNotNull(snap.getPromptSources());
        assertNotNull(snap.getTools());
    }

    @Test
    void preflightTelemetryHandlesNullCollectionsSafely() {
        AgentRunPrepPreflight preflight = new AgentRunPrepPreflight(null);
        PreFlightLocator.Result hit =
            new PreFlightLocator.Result(List.of(new PreFlightLocator.Candidate("src/App.java", 10, "exact")), 5L, 2,
                false, null);
        preflight.logPreflightTelemetry("run-1", hit, null, null);
        preflight.logPreflightTelemetry("run-2", null, Set.of(), List.of());
    }

    private static Tool stubTool(String name) {
        return new Tool() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return name;
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                return "ok";
            }
        };
    }
}
