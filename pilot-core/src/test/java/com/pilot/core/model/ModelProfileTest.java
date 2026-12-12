package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.List;

import org.junit.jupiter.api.Test;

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
            "dashscope-intl.aliyuncs.com", "api.moonshot.cn", "api.moonshot.ai", "open.bigmodel.cn",
            "api.siliconflow.cn", "api.together.xyz", "api.fireworks.ai", "api.minimax.chat", "api.minimaxi.com");

        for (String host : gatewayHosts) {
            ModelProfile resolved = ModelProfile.resolve(URI.create("https://" + host + "/v1/chat/completions"), "m",
                ModelProfile.AUTO, ModelProfile.AUTO, "", null, null, ModelProfile.COMPACTION_SHORT, null);
            assertEquals(ModelProfile.PROVIDER_GENERIC, resolved.provider(), host);
            assertTrue(resolved.streamUsage(), host + " 应默认开启 streamUsage");

            ModelProfile explicitFalse =
                ModelProfile.resolve(URI.create("https://" + host + "/v1/chat/completions"), "m", ModelProfile.AUTO,
                    ModelProfile.AUTO, "", null, Boolean.FALSE, ModelProfile.COMPACTION_SHORT, null);
            assertFalse(explicitFalse.streamUsage(), host + " 显式关闭 streamUsage 必须生效");
        }

        ModelProfile unknown = auto("https://llm.example.com/v1/chat/completions");
        assertEquals(ModelProfile.PROVIDER_GENERIC, unknown.provider());
        assertFalse(unknown.streamUsage());
        assertEquals(ModelProfile.PROVIDER_GEMINI, auto("https://generativelanguage.googleapis.com/v1beta").provider());
    }

    private static ModelProfile auto(String endpoint) {
        return ModelProfile.resolve(URI.create(endpoint), "m", "auto", "auto", "", null, null, "short", null);
    }
}
