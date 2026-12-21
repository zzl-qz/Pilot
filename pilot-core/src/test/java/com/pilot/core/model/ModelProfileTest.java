package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.model.diagnostics.ModelRequestScope;

import tools.jackson.databind.json.JsonMapper;

/** 供应商、缓存、压缩这些取值都存进了用户设置，常量的值和自动识别结果不能变。 */
class ModelProfileTest {

    @Test
    void settingValuesStayStable() {
        assertEquals("auto", ModelProfile.AUTO);
        assertEquals("openai", ModelProfile.PROVIDER_OPENAI);
        assertEquals("deepseek", ModelProfile.PROVIDER_DEEPSEEK);
        assertEquals("anthropic", ModelProfile.PROVIDER_ANTHROPIC);
        assertEquals("anthropic-compatible", ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE);
        assertEquals("generic", ModelProfile.PROVIDER_GENERIC);
        assertEquals("explicit", ModelProfile.CACHE_EXPLICIT);
        assertEquals("none", ModelProfile.CACHE_NONE);
        assertEquals("implicit", ModelProfile.CACHE_IMPLICIT);
        assertEquals("short", ModelProfile.COMPACTION_SHORT);
        assertEquals("prefix", ModelProfile.COMPACTION_PREFIX);
    }

    @Test
    void detectsProviderFromOfficialHost() {
        assertEquals("openai", auto("https://api.openai.com/v1/chat/completions").provider());
        assertEquals("deepseek", auto("https://api.deepseek.com/chat/completions").provider());
        assertEquals("anthropic", auto("https://api.anthropic.com/v1/messages").provider());
        assertEquals("generic", auto("https://llm.example.com/v1/chat/completions").provider());
        assertEquals("generic", ModelProfile.generic().provider());
        assertEquals("prefix", ModelProfile.resolve(URI.create("https://api.deepseek.com/chat/completions"), "m",
            "auto", "auto", "", null, null, null, null).compactionMode());
        assertEquals("short", ModelProfile.resolve(URI.create("https://api.openai.com/v1/chat/completions"), "m",
            "auto", "auto", "", null, null, null, null).compactionMode());
    }

    @Test
    void officialEndpointsAndExplicitOverridesAreIndependentOfGatewayAliases() {
        assertEquals("glm", auto("https://api.z.ai/api/paas/v4").provider());
        assertEquals("glm", auto("https://open.bigmodel.cn/api/coding/paas/v4").provider());
        assertEquals("generic", auto("https://api.z.ai.example.test/api/paas/v4").provider());
        for (String name : List.of("gpt-5.5", "gpt-5.6", "gpt-6", "gpt-6-sol", "gpt-6.2", "gpt-5.3-codex",
            "codex-mini")) {
            ModelProfile direct = ModelProfile.resolve(URI.create("https://api.openai.com/v1"), name, "auto", "auto",
                "", null, null, null, null);
            ModelProfile relay = ModelProfile.resolve(URI.create("https://relay.example.test/v1"), name, "auto", "auto",
                "", null, null, null, null);
            assertTrue(direct.cacheKey(), name);
            Assertions.assertTrue(direct.streamUsage(), name);
            assertTrue(relay.cacheKey(), name + " 经兼容中转应解锁 prompt_cache_key");
            assertTrue(relay.instructionMessages(), name + " 经兼容中转应解锁 developer 角色");
            assertFalse(relay.streamUsage(), name + " 未知自建网关默认仍不盲开 streamUsage");
        }
        assertFalse(ModelProfile.supportsOpenAiCacheKey("alias-gpt-6"));
        assertTrue(ModelProfile.supportsOpenAiCacheKey("openai/gpt-6-sol"));
    }

    @Test
    void distinguishesEndpointProviderFromModelFamilyAndUnlocksRelayCapabilities() {
        assertEquals(ModelProfile.FAMILY_CLAUDE, ModelProfile.detectModelFamily("anthropic/claude-sonnet-4-6"));
        assertEquals(ModelProfile.FAMILY_GPT_5, ModelProfile.detectModelFamily("openrouter/openai/gpt-5.4"));
        assertEquals(ModelProfile.FAMILY_GPT_6, ModelProfile.detectModelFamily("openai/gpt-6-sol"));
        assertEquals(ModelProfile.FAMILY_CODEX, ModelProfile.detectModelFamily("gpt-5.3-codex"));
        assertEquals(ModelProfile.FAMILY_GEMINI, ModelProfile.detectModelFamily("google/gemini-3-pro"));
        assertEquals(ModelProfile.FAMILY_DEEPSEEK, ModelProfile.detectModelFamily("deepseek/deepseek-reasoner"));
        assertEquals(ModelProfile.FAMILY_QWEN, ModelProfile.detectModelFamily("qwen/qwen3.6-plus"));

        ModelProfile openRouterClaude = ModelProfile.resolve(
            URI.create("https://openrouter.ai/api/v1/chat/completions"), "anthropic/claude-sonnet-4-6",
            ModelProfile.AUTO, ModelProfile.AUTO, "5m", null, null, ModelProfile.COMPACTION_SHORT, null);
        assertEquals("openrouter", openRouterClaude.endpointProvider());
        assertEquals(ModelProfile.FAMILY_CLAUDE, openRouterClaude.modelFamily());
        assertEquals(ModelProfile.CACHE_EXPLICIT, openRouterClaude.cacheMode());
        assertEquals("5m", openRouterClaude.cacheTtl());

        ModelProfile openRouterGpt5 =
            ModelProfile.resolve(URI.create("https://openrouter.ai/api/v1/chat/completions"), "openai/gpt-5.4",
                ModelProfile.AUTO, ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        assertEquals("openrouter", openRouterGpt5.endpointProvider());
        assertEquals(ModelProfile.FAMILY_GPT_5, openRouterGpt5.modelFamily());
        assertTrue(openRouterGpt5.cacheKey());
        assertTrue(openRouterGpt5.instructionMessages());
        assertTrue(openRouterGpt5.streamUsage());

        ModelProfile relayClaude = ModelProfile.resolve(URI.create("https://relay.example.test/v1"), "claude-opus-4-6",
            ModelProfile.AUTO, ModelProfile.CACHE_EXPLICIT, "", null, null, ModelProfile.COMPACTION_SHORT, null);
        assertEquals(ModelProfile.PROVIDER_GENERIC, relayClaude.endpointProvider());
        assertEquals(ModelProfile.FAMILY_CLAUDE, relayClaude.modelFamily());
        assertEquals(ModelProfile.CACHE_EXPLICIT, relayClaude.cacheMode());
    }

    @Test
    void rejectionRequiresAnExplicitFieldAndPermanentParameterError() {
        var refusal = ModelClientException.httpError(ModelFailureKind.PERMANENT, 422, 0,
            "{\"param\":\"thinking.clear_thinking\",\"message\":\"unsupported parameter for thinking\"}");
        Assertions.assertTrue(ModelHttp.rejectsParameter(refusal, "thinking.clear_thinking"));
        for (var other : List.of("thinking", "clear_thinking", "tool_stream")) {
            Assertions.assertFalse(ModelHttp.rejectsParameter(refusal, other));
        }
        for (int status : new int[] {401, 403, 429, 503}) {
            Assertions.assertFalse(ModelHttp.rejectsParameter(
                ModelClientException.httpError(ModelFailureKind.PERMANENT, status, 0, "unsupported tool_stream"),
                "tool_stream"));
        }
        Assertions.assertFalse(ModelHttp
            .rejectsParameter(new ModelClientException("HTTP 400 invalid value for tool_choice"), "tool_choice"));
        Assertions.assertTrue(ModelHttp.rejectsParameter(
            new ModelClientException("HTTP 400 'stream_options' is not supported"), "stream_options"));
    }

    @Test
    void gptEffortAndCatalogDependOnTheSelectedProviderAndGeneration() {
        for (String name : List.of("gpt-5", "gpt-5.1")) {
            assertEquals("high", OpenAiParameters.effectiveEffort(name, "max"));
        }
        assertEquals("low", OpenAiParameters.effectiveEffort("gpt-5.3-codex", "off"));
        assertEquals("xhigh", OpenAiParameters.effectiveEffort("gpt-5.4", "max"));
        assertEquals("max", OpenAiParameters.effectiveEffort("gpt-5.6", "max"));
        assertEquals("max", OpenAiParameters.effectiveEffort("gpt-6-sol", "max"));
        assertEquals("max", OpenAiParameters.effectiveEffort("gpt-6.1-sol", "max"));
        assertEquals("xhigh", OpenAiParameters.effectiveEffort("alias-gpt-5.6", "max"));
        assertEquals("https://api.groq.com/openai/v1/models",
            ModelCatalog.resolveModelsUri(URI.create("https://api.groq.com")).toString());
        assertEquals("https://api.z.ai/api/paas/v4/models",
            ModelCatalog.resolveModelsUri(URI.create("https://api.z.ai")).toString());
        assertEquals("https://openrouter.ai/api/v1/models",
            ModelCatalog.resolveModelsUri(URI.create("https://openrouter.ai")).toString());
        var body = new LinkedHashMap<String, Object>();
        OpenAiParameters.applyChat(body, "gpt-5.5", "off");
        assertEquals("none", body.get("reasoning_effort"));
        body.put("tools", List.of("search"));
        OpenAiParameters.applyChat(body, "gpt-6-sol", "");
        assertEquals("none", body.get("reasoning_effort"));
        Assertions.assertThrows(IllegalArgumentException.class,
            () -> OpenAiParameters.applyChat(body, "gpt-6-sol", "high"));
    }

    @Test
    void toolsRequireAnAcceptedEffortAndUnverifiedResponsesUseGenericLevels() {
        var glm = new ModelAdapter("glm", "glm-5.4", "openai-responses", "max");
        assertEquals("xhigh", glm.effectiveEffort());
        var client = new OpenAiCompatibleModelClient(HttpClient.newHttpClient(), new JsonMapper(),
            URI.create("https://api.openai.com/v1"), "k", "gpt-6-sol");
        var tool = new ToolDefinition("inspect", "read", Map.of("type", "object"));
        var request = client.requestBody(List.of(), List.of(tool), true);
        assertEquals("none", request.get("reasoning_effort"));
        Assertions.assertFalse(
            client.disableRejectedCache(new ModelClientException("HTTP 400 unsupported reasoning_effort")));
    }

    @Test
    void glmBasesKeepPlanAndQueryWhenResolvingChat() {
        for (String path : List.of("/api/coding/paas/v4", "/api/paas/v4")) {
            assertEquals("https://api.z.ai" + path + "/chat/completions?region=global", OpenAiCompatibleModelClient
                .resolveEndpoint(URI.create("https://api.z.ai" + path + "/?region=global")).toString());
        }
        var custom = URI.create("https://gateway.invalid/custom/paas/v4");
        assertEquals(custom, OpenAiCompatibleModelClient.resolveEndpoint(custom));
    }

    @Test
    void autoCacheModeFollowsProvider() {
        assertEquals("implicit", auto("https://api.openai.com/v1/chat/completions").cacheMode());
        assertEquals("explicit", auto("https://api.anthropic.com/v1/messages").cacheMode());
        assertEquals("explicit", ModelProfile.resolve(URI.create("https://llm.example.com/v1"), "m",
            "anthropic-compatible", "auto", "", null, null, "short", null).cacheMode());
        assertEquals("1h", ModelProfile.resolve(URI.create("https://api.anthropic.com/v1/messages"), "m", "auto",
            "explicit", "1h", null, null, "short", null).cacheTtl());
        assertEquals("none", ModelProfile.resolve(URI.create("https://api.anthropic.com/v1/messages"), "m", "auto",
            "none", "", null, null, "short", null).cacheMode());
    }

    @Test
    void rejectsUnknownSettingValues() {
        URI endpoint = URI.create("https://llm.example.com/v1");
        assertThrows(IllegalArgumentException.class,
            () -> ModelProfile.resolve(endpoint, "m", "azure", "auto", "", null, null, "short", null));
        assertThrows(IllegalArgumentException.class,
            () -> ModelProfile.resolve(endpoint, "m", "auto", "always", "", null, null, "short", null));
        assertThrows(IllegalArgumentException.class,
            () -> ModelProfile.resolve(endpoint, "m", "auto", "auto", "", null, null, "long", null));
        assertThrows(IllegalArgumentException.class,
            () -> ModelProfile.resolve(endpoint, "m", "generic", "explicit", "", null, null, "short", null));
    }

    @Test
    void enablesStreamUsageByDefaultForMainstreamGatewaysWhileKeepingGenericProviderAndExplicitOverride() {
        List<String> gatewayHosts = List.of("openrouter.ai", "api.groq.com", "api.x.ai", "dashscope.aliyuncs.com",
            "dashscope-intl.aliyuncs.com", "api.moonshot.cn", "api.moonshot.ai", "api.siliconflow.cn",
            "api.together.xyz", "api.fireworks.ai", "api.minimax.chat", "api.minimaxi.com");

        for (String host : gatewayHosts) {
            ModelProfile resolved = ModelProfile.resolve(URI.create("https://" + host + "/v1/chat/completions"), "m",
                ModelProfile.AUTO, ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
            assertFalse(ModelProfile.PROVIDER_OPENAI.equals(resolved.provider()), host);
            assertTrue(resolved.streamUsage(), host + " 应默认开启 streamUsage");

            ModelProfile explicitFalse =
                ModelProfile.resolve(URI.create("https://" + host + "/v1/chat/completions"), "m", ModelProfile.AUTO,
                    ModelProfile.AUTO, "", null, Boolean.FALSE, ModelProfile.COMPACTION_SHORT, null);
            assertFalse(explicitFalse.streamUsage(), host + " 显式关闭 streamUsage 必须生效");
        }
        assertEquals("openrouter", auto("https://openrouter.ai/v1/chat/completions").provider());
        assertEquals(ModelProfile.PROVIDER_GENERIC, auto("https://api.siliconflow.cn/v1/chat/completions").provider());

        ModelProfile unknown = auto("https://llm.example.com/v1/chat/completions");
        assertEquals(ModelProfile.PROVIDER_GENERIC, unknown.provider());
        assertFalse(unknown.streamUsage());
        assertEquals(ModelProfile.PROVIDER_GEMINI, auto("https://generativelanguage.googleapis.com/v1beta").provider());
    }

    @Test
    void centralizedCapabilityPredicatesMatchProviderSemantics() {
        assertTrue(ModelProfile.generic().supportsTextToolFallback());
        assertFalse(auto("https://api.openai.com/v1/chat/completions").supportsTextToolFallback());
        assertFalse(auto("https://api.deepseek.com/chat/completions").supportsTextToolFallback());
        assertTrue(ModelAdapter.usesProviderThinking(ModelProfile.PROVIDER_DEEPSEEK));
        assertTrue(ModelAdapter.usesProviderThinking(ModelProfile.PROVIDER_GLM));
        assertFalse(ModelAdapter.usesProviderThinking(ModelProfile.PROVIDER_OPENAI));
        assertFalse(ModelAdapter.usesProviderThinking(ModelProfile.PROVIDER_ANTHROPIC));
        assertTrue(ModelProfile.glmHost(URI.create("https://api.z.ai/api/paas/v4")));
        assertTrue(ModelProfile.glmHost(URI.create("https://open.bigmodel.cn/api/coding/paas/v4")));
        assertFalse(ModelProfile.glmHost(URI.create("https://api.openai.com/v1")));

        ModelProfile glm = auto("https://api.z.ai/api/paas/v4");
        ModelProfile openai = auto("https://api.openai.com/v1/chat/completions");
        var blocked429 = ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0,
            "{\"error\":{\"code\":\"1113\",\"message\":\"quota\"}}");
        var rateLimit429 = ModelClientException.httpError(ModelFailureKind.TRANSIENT, 429, 0,
            "{\"error\":{\"code\":\"1302\",\"message\":\"concurrency\"}}");
        assertEquals(ModelFailureKind.PERMANENT, ModelFailureSignals.classifyClientFailure(blocked429, glm));
        assertEquals(ModelFailureKind.TRANSIENT, ModelFailureSignals.classifyClientFailure(blocked429, openai));
        assertEquals(ModelFailureKind.TRANSIENT, ModelFailureSignals.classifyClientFailure(rateLimit429, glm));
    }

    @Test
    void wireClientsDelegateProtocolCompatAndReasoningToModelAdapter() {
        var http = HttpClient.newHttpClient();
        var mapper = new JsonMapper();
        var tool = new ToolDefinition("read_file", "read", Map.of("type", "object"));
        var messages = List.of(Message.system("sys"), Message.user("hi"));

        // 1. OpenAiResponsesModelClient 通过 ModelAdapter.applyResponses 投影 DeepSeek 与 OpenAI 思考参数
        var dsResponses = new OpenAiResponsesModelClient(http, mapper, URI.create("https://api.deepseek.com/v1"), "k",
            "deepseek-flash", Duration.ofSeconds(10), ModelProfile.resolve(URI.create("https://api.deepseek.com/v1"),
                "deepseek-flash", null, null, "", null, null, null, null),
            Set.of()).withReasoningEffort("max");
        var dsBody = dsResponses.requestBody(messages, List.of(tool), false);
        assertEquals(Map.of("effort", "max"), dsBody.get("reasoning"));
        assertFalse(dsBody.containsKey("include"));

        var openAiResponses = new OpenAiResponsesModelClient(
            http, mapper, URI.create("https://api.openai.com/v1"), "k", "gpt-5.4", Duration.ofSeconds(10), ModelProfile
                .resolve(URI.create("https://api.openai.com/v1"), "gpt-5.4", null, null, "", null, null, null, null),
            Set.of()).withReasoningEffort("max");
        var openAiBody = openAiResponses.requestBody(messages, List.of(tool), false);
        assertEquals(Map.of("effort", "xhigh", "summary", "auto"), openAiBody.get("reasoning"));
        assertEquals(List.of("reasoning.encrypted_content"), openAiBody.get("include"));

        // 2. AnthropicMessagesModelClient 通过 ModelAdapter.allowsToolChoiceNoneWithTools 决定禁工具轮次是否保留 tools
        var glmProfile = auto("https://api.z.ai/api/anthropic/v1/messages");
        var claudeProfile = auto("https://api.anthropic.com/v1/messages");
        var glmAnthropic =
            new AnthropicMessagesModelClient(http, mapper, URI.create("https://api.z.ai/api/anthropic/v1/messages"),
                "k", "glm-5.3", Duration.ofSeconds(10), glmProfile, Set.of());
        var claudeAnthropic =
            new AnthropicMessagesModelClient(http, mapper, URI.create("https://api.anthropic.com/v1/messages"), "k",
                "claude-sonnet-4-6", Duration.ofSeconds(10), claudeProfile, Set.of());
        var glmDisabled = ModelRequestScope.within("compaction", null, true,
            () -> glmAnthropic.requestBody(messages, List.of(tool), false));
        var claudeDisabled = ModelRequestScope.within("compaction", null, true,
            () -> claudeAnthropic.requestBody(messages, List.of(tool), false));
        assertFalse(glmDisabled.containsKey("tools"), "GLM 禁工具轮次应移除 tools");
        assertTrue(claudeDisabled.containsKey("tools"), "Claude 禁工具轮次应保留 tools + tool_choice=none 维护缓存前缀");
        assertEquals(Map.of("type", "none"), claudeDisabled.get("tool_choice"));

        // 3. OpenAiCompatibleModelClient 通过 ModelAdapter.preferredChatOutputParameter 决定输出上限字段名
        var genericChat = new OpenAiCompatibleModelClient(http, mapper, URI.create("https://llm.example.com/v1"), "k",
            "custom-model");
        var openAiChat =
            new OpenAiCompatibleModelClient(http, mapper, URI.create("https://api.openai.com/v1"), "k", "gpt-5.4");
        assertTrue(genericChat.requestBody(messages, List.of(tool), false).containsKey("max_tokens"));
        assertTrue(openAiChat.requestBody(messages, List.of(tool), false).containsKey("max_completion_tokens"));
    }

    private static ModelProfile auto(String endpoint) {
        return ModelProfile.resolve(URI.create(endpoint), "m", "auto", "auto", "", null, null, "short", null);
    }
}
