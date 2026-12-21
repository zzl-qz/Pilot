package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.memory.InMemoryPlanRepository;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelProfileStore;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.workspace.RunSnapshotService;

import tools.jackson.databind.json.JsonMapper;

class HeterogeneousReviewRoutingTest {
    @TempDir
    Path workspace;

    @Test
    void routesReviewClientByExplicitReviewModelThenPhaseRouterThenHeterogeneousFallback() {
        JsonMapper mapper = JsonMapper.builder().build();
        PilotDataDir dataDir = new PilotDataDir(workspace.toString());
        AgentProperties properties = new AgentProperties(workspace.toString(), null, 8, 3, 5, 300, 1, 60_000, false,
            false, null, null, null, null, null, null, null, null, null, null);
        CommandTaskManager commandTasks = new CommandTaskManager(workspace.resolve("commands"), mapper);
        AgentRunPreparation preparation = new AgentRunPreparation(new SessionService(),
            mock(WorkspaceToolFactory.class), properties, new TaskControlService(mapper, dataDir), commandTasks,
            new RunSnapshotService(mapper, dataDir), new InMemoryPlanRepository(), mapper,
            new SkillService(new SkillProperties(false, null), properties, dataDir));
        try {
            InMemorySettingsStore store = new InMemorySettingsStore();
            ModelSettings settings = new ModelSettings(new ModelProperties("k", "https://api.openai.com/v1", "gpt-5.4",
                List.of("gpt-5.4", "claude-sonnet-4-6", "gemini-3-pro")), store);

            ModelSettings.Snapshot claudeBackup =
                new ModelSettings.Snapshot("https://api.anthropic.com/v1/messages", "claude-sonnet-4-6", "k-claude");
            ModelSettings.Snapshot geminiProfile = new ModelSettings.Snapshot(
                "https://generativelanguage.googleapis.com/v1beta", "gemini-3-pro", "k-gemini");

            ModelClientProvider provider = new ModelClientProvider(settings, snapshot -> stubClient(snapshot.model()))
                .withFallback(
                    snap -> Optional.of(new ModelProfileStore.FallbackTarget("fb1", "Claude 兜底", claudeBackup)))
                .withProfileResolver(
                    key -> "gemini-reviewer".equals(key) ? Optional.of(geminiProfile) : Optional.empty());

            ModelClient executionClient = stubClient("gpt-5.4");

            // 1. 未配置显式 reviewModel 时，自动从备用预设链选择跨供应商异构模型（Claude 审阅 GPT）
            ModelClient fallbackSelected =
                preparation.meteredReviewClient(provider, executionClient, settings, "s1", "r1", report -> {
                });
            assertEquals("claude-sonnet-4-6", fallbackSelected.profile().model());
            assertTrue(PhaseRoutingModelClient.isHeterogeneous(executionClient.profile(), fallbackSelected.profile()));

            // 2. 配置了显式 ModelSettings.reviewModel（跨供应商预设名）时优先生效
            settings.updateReviewModel("gemini-reviewer");
            ModelClient explicitSelected =
                preparation.meteredReviewClient(provider, executionClient, settings, "s1", "r2", report -> {
                });
            assertEquals("gemini-3-pro", explicitSelected.profile().model());

            // 3. 清除 ModelSettings.reviewModel，但通过系统属性 pilot.agent.review-model 指定时优先生效
            settings.updateReviewModel("");
            String previousProp = System.getProperty("pilot.agent.review-model");
            System.setProperty("pilot.agent.review-model", "gemini-reviewer");
            try {
                ModelClient propSelected =
                    preparation.meteredReviewClient(provider, executionClient, settings, "s1", "r3", report -> {
                    });
                assertEquals("gemini-3-pro", propSelected.profile().model());
            } finally {
                if (previousProp == null) {
                    System.clearProperty("pilot.agent.review-model");
                } else {
                    System.setProperty("pilot.agent.review-model", previousProp);
                }
            }

            // 4. 若无备用异构模型且无显式配置，回退至当前 executionClient
            ModelClientProvider singleProvider =
                new ModelClientProvider(settings, snapshot -> stubClient(snapshot.model()));
            ModelClient sameClient =
                preparation.meteredReviewClient(singleProvider, executionClient, settings, "s1", "r4", report -> {
                });
            assertSame(executionClient, sameClient);
        } finally {
            commandTasks.close();
        }
    }

    private static ModelClient stubClient(String modelName) {
        ModelProfile profile =
            ModelProfile.resolve(null, modelName, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
        return new ModelClient() {
            @Override
            public ModelProfile profile() {
                return profile;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("ok", List.of(), ModelUsage.unknown(), ModelResponse.FinishReason.STOP);
            }
        };
    }
}
