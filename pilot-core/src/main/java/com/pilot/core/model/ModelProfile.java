package com.pilot.core.model;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

import com.pilot.kit.util.Checks;

/** 端点能力快照。模型别名不能作为发送厂商专有参数的授权。 */
public record ModelProfile(String provider, String model, String cacheMode, String cacheTtl,
    boolean instructionMessages, boolean streamUsage, boolean cacheKey, String compactionMode, ModelPricing pricing) {
    /** 供应商类型和缓存策略都可以填它，表示交给 Pilot 按端点自己判断。 */
    public static final String AUTO = "auto";

    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_DEEPSEEK = "deepseek";
    public static final String PROVIDER_ANTHROPIC = "anthropic";
    public static final String PROVIDER_ANTHROPIC_COMPATIBLE = "anthropic-compatible";
    public static final String PROVIDER_GEMINI = "gemini";
    public static final String PROVIDER_GENERIC = "generic";

    /** 官方接口的主机名，用来认出供应商。 */
    public static final String HOST_OPENAI = "api.openai.com";
    public static final String HOST_DEEPSEEK = "api.deepseek.com";
    public static final String HOST_ANTHROPIC = "api.anthropic.com";
    public static final String HOST_GEMINI = "generativelanguage.googleapis.com";

    /** 缓存策略：显式打缓存标记、不发缓存参数、靠服务端自动缓存。 */
    public static final String CACHE_EXPLICIT = "explicit";
    public static final String CACHE_NONE = "none";
    public static final String CACHE_IMPLICIT = "implicit";

    /** 压缩策略：整体重写成短摘要，或保留前缀以命中缓存。 */
    public static final String COMPACTION_SHORT = "short";
    public static final String COMPACTION_PREFIX = "prefix";

    private static final Set<String> PROVIDERS = Set.of(PROVIDER_OPENAI, PROVIDER_DEEPSEEK, PROVIDER_ANTHROPIC,
        PROVIDER_ANTHROPIC_COMPATIBLE, PROVIDER_GEMINI, PROVIDER_GENERIC);
    /** 默认支持 OpenAI 兼容 {@code stream_options.include_usage} 的主流多模型网关主机名。 */
    private static final Set<String> STREAM_USAGE_GATEWAYS =
        Set.of("openrouter.ai", "api.groq.com", "api.x.ai", "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com",
            "api.moonshot.cn", "api.moonshot.ai", "open.bigmodel.cn", "api.siliconflow.cn", "api.together.xyz",
            "api.fireworks.ai", "api.minimax.chat", "api.minimaxi.com");

    public ModelProfile {
        pricing = pricing == null ? ModelPricing.unknown() : pricing;
    }

    public static ModelProfile generic() {
        return resolve(null, "", AUTO, AUTO, "", null, null, COMPACTION_SHORT, null);
    }

    /** 同一端点的另一份缓存策略快照；端点拒绝缓存参数时用它降级，不必逐字段重建。 */
    public ModelProfile withCacheMode(String mode) {
        return new ModelProfile(provider, model, mode, cacheTtl, instructionMessages, streamUsage, cacheKey,
            compactionMode, pricing);
    }

    /** 同一端点的另一份缓存键开关快照。 */
    public ModelProfile withCacheKey(boolean enabled) {
        return new ModelProfile(provider, model, cacheMode, cacheTtl, instructionMessages, streamUsage, enabled,
            compactionMode, pricing);
    }

    /** 同一端点的另一份流式用量开关快照。 */
    public ModelProfile withStreamUsage(boolean enabled) {
        return new ModelProfile(provider, model, cacheMode, cacheTtl, instructionMessages, enabled, cacheKey,
            compactionMode, pricing);
    }

    public static ModelProfile resolve(URI endpoint, String model, String provider, String cacheMode, String ttl,
        Boolean instructionMessages, Boolean streamUsage, String compactionMode, ModelPricing pricing) {
        String host = endpoint == null || endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        String detected = HOST_OPENAI.equals(host) ? PROVIDER_OPENAI
            : HOST_DEEPSEEK.equals(host) ? PROVIDER_DEEPSEEK : HOST_ANTHROPIC.equals(host) ? PROVIDER_ANTHROPIC
                : HOST_GEMINI.equals(host) ? PROVIDER_GEMINI : PROVIDER_GENERIC;
        String actual = provider == null || provider.equals(AUTO) ? detected : provider;
        Checks.isTrue(PROVIDERS.contains(actual), () -> new IllegalArgumentException("不支持的模型端点类型"));
        String mode = cacheMode == null ? AUTO : cacheMode;
        Checks.isTrue(Set.of(AUTO, CACHE_EXPLICIT, CACHE_NONE).contains(mode),
            () -> new IllegalArgumentException("不支持的缓存策略"));
        Checks.isTrue(
            !mode.equals(CACHE_EXPLICIT) || actual.equals(PROVIDER_ANTHROPIC)
                || actual.equals(PROVIDER_ANTHROPIC_COMPATIBLE),
            () -> new IllegalArgumentException("显式缓存需要 Anthropic 或已确认支持 Anthropic 缓存格式的兼容端点"));
        if (mode.equals(AUTO)) {
            mode = actual.equals(PROVIDER_ANTHROPIC) || actual.equals(PROVIDER_ANTHROPIC_COMPATIBLE) ? CACHE_EXPLICIT
                : CACHE_IMPLICIT;
        }
        String lifetime = ttl == null ? "" : ttl;
        Checks.isTrue(Set.of("", "5m", "1h").contains(lifetime),
            () -> new IllegalArgumentException("显式缓存有效期只支持默认、5m 或 1h"));
        Checks.isTrue(lifetime.isBlank() || mode.equals(CACHE_EXPLICIT),
            () -> new IllegalArgumentException("当前端点不支持显式缓存有效期"));
        String compact = compactionMode == null
            ? (PROVIDER_DEEPSEEK.equals(actual) ? COMPACTION_PREFIX : COMPACTION_SHORT) : compactionMode;
        Checks.isTrue(Set.of(COMPACTION_SHORT, COMPACTION_PREFIX).contains(compact),
            () -> new IllegalArgumentException("不支持的压缩策略"));
        boolean key = actual.equals(PROVIDER_OPENAI) && model != null
            && model.matches("(?:gpt-4.*|gpt-5(?:[.-](?:[0-5](?:[.-].*)?|mini|nano|codex).*)?|o[134].*)");
        boolean defaultStreamUsage = actual.equals(PROVIDER_OPENAI) || actual.equals(PROVIDER_DEEPSEEK)
            || (actual.equals(PROVIDER_GENERIC) && STREAM_USAGE_GATEWAYS.contains(host));
        return new ModelProfile(actual, model == null ? "" : model, mode, lifetime,
            instructionMessages == null ? actual.equals(PROVIDER_OPENAI) : instructionMessages,
            streamUsage == null ? defaultStreamUsage : streamUsage, key && !mode.equals(CACHE_NONE), compact, pricing);
    }
}
