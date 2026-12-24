package com.pilot.core.model;

import com.pilot.kit.util.Checks;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * 端点能力快照：记录供应商、模型、缓存与压缩策略及计价信息；模型别名不能作为发送厂商专有参数的授权
 */
public record ModelProfile(String provider, String model, String cacheMode, String cacheTtl,
        boolean instructionMessages, boolean streamUsage, boolean cacheKey, String compactionMode,
        ModelPricing pricing) {

    // 供应商类型和缓存策略均可填 auto，表示由 Pilot 按端点自动判定
    public static final String AUTO = "auto";

    public static final String PROVIDER_OPENAI = "openai";
    public static final String PROVIDER_DEEPSEEK = "deepseek";
    public static final String PROVIDER_GLM = "glm";
    public static final String PROVIDER_ANTHROPIC = "anthropic";
    public static final String PROVIDER_ANTHROPIC_COMPATIBLE = "anthropic-compatible";
    public static final String PROVIDER_GEMINI = "gemini";
    public static final String PROVIDER_OPENROUTER = "openrouter";
    public static final String PROVIDER_GENERIC = "generic";

    // 归一化模型家族标识（独立于中转端点供应商），用于解锁缓存、developer 角色与推理档位
    public static final String FAMILY_CLAUDE = "claude";
    public static final String FAMILY_GPT_5 = "gpt-5";
    public static final String FAMILY_GPT_6 = "gpt-6";
    public static final String FAMILY_CODEX = "codex";
    public static final String FAMILY_GEMINI = "gemini";
    public static final String FAMILY_DEEPSEEK = "deepseek";
    public static final String FAMILY_QWEN = "qwen";
    public static final String FAMILY_UNKNOWN = "unknown";

    // 官方接口主机名，用于自动识别供应商
    public static final String HOST_OPENAI = "api.openai.com";
    public static final String HOST_DEEPSEEK = "api.deepseek.com";
    public static final String HOST_ANTHROPIC = "api.anthropic.com";
    public static final String HOST_GEMINI = "generativelanguage.googleapis.com";

    // 缓存策略：显式打缓存标记、不发缓存参数、靠服务端自动缓存
    public static final String CACHE_EXPLICIT = "explicit";
    public static final String CACHE_NONE = "none";
    public static final String CACHE_IMPLICIT = "implicit";

    // 压缩策略：纯本地提取，或通过短摘录、历史前缀生成模型摘要
    public static final String COMPACTION_LOCAL = "local";
    public static final String COMPACTION_SHORT = "short";
    public static final String COMPACTION_PREFIX = "prefix";

    // 默认支持 OpenAI 兼容 stream_options.include_usage 的主流多模型网关主机名
    private static final Set<String> STREAM_USAGE_GATEWAYS = Set.of("openrouter.ai", "api.groq.com", "api.x.ai",
            "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "api.moonshot.cn", "api.moonshot.ai",
            "api.siliconflow.cn", "api.together.xyz", "api.fireworks.ai", "api.minimax.chat", "api.minimaxi.com");

    public ModelProfile {
        pricing = pricing == null ? ModelPricing.unknown() : pricing;
    }

    public static ModelProfile generic() {
        return resolve(null, "", AUTO, AUTO, "", null, null, COMPACTION_SHORT, null);
    }

    /**
     * 同一端点的另一份缓存策略快照；端点拒绝缓存参数时用其降级
     */
    public ModelProfile withCacheMode(String mode) {
        return new ModelProfile(provider, model, mode, cacheTtl, instructionMessages, streamUsage, cacheKey,
                compactionMode, pricing);
    }

    /**
     * 同一端点的另一份缓存键开关快照
     */
    public ModelProfile withCacheKey(boolean enabled) {
        return new ModelProfile(provider, model, cacheMode, cacheTtl, instructionMessages, streamUsage, enabled,
                compactionMode, pricing);
    }

    /**
     * 同一端点的另一份流式用量开关快照
     */
    public ModelProfile withStreamUsage(boolean enabled) {
        return new ModelProfile(provider, model, cacheMode, cacheTtl, instructionMessages, enabled, cacheKey,
                compactionMode, pricing);
    }

    public static boolean glmHost(URI endpoint) {
        return PROVIDER_GLM.equals(ModelAdapter.detectProvider(endpoint));
    }

    /**
     * 返回底层 HTTP 端点供应商标识（如 openai / openrouter / generic）
     */
    public String endpointProvider() {
        return provider;
    }

    /**
     * 返回归一化后的模型家族标识（如 claude / gpt-5 / gpt-6 / codex / gemini）
     */
    public String modelFamily() {
        return detectModelFamily(model);
    }

    /**
     * 仅通用兼容端点允许自动降级到文本标签工具协议，避免覆盖官方端点的原生工具能力
     */
    public boolean supportsTextToolFallback() {
        return PROVIDER_GENERIC.equals(provider);
    }

    // 同一型号可能接在不同的中转服务后面，要把服务地址、型号和用户配置放在一起判断
    public static ModelProfile resolve(URI endpoint, String model, String provider, String cacheMode, String ttl,
            Boolean instructionMessages, Boolean streamUsage, String compactionMode, ModelPricing pricing) {
        // 1. 判定最终生效的端点供应商（auto 时按精确域名自动探测）
        String host = endpoint == null || endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        String detected = ModelAdapter.detectProvider(endpoint);
        String actual = provider == null || provider.equals(AUTO) ? detected : provider;
        Checks.isTrue(!AUTO.equals(actual) && ModelAdapter.providerOptions().containsKey(actual), "不支持的模型端点类型");

        // 2. 确定缓存模式与 TTL：仅 Anthropic、Anthropic 兼容或中转 Claude 家族允许显式 cache_control
        String family = detectModelFamily(model);
        boolean relay = isRelayProvider(actual);
        boolean explicitCacheAllowed = actual.equals(PROVIDER_ANTHROPIC) || actual.equals(PROVIDER_ANTHROPIC_COMPATIBLE)
                || (relay && FAMILY_CLAUDE.equals(family));

        String mode = cacheMode == null ? AUTO : cacheMode;
        Checks.isTrue(Set.of(AUTO, CACHE_EXPLICIT, CACHE_NONE).contains(mode), "不支持的缓存策略");
        Checks.isTrue(!mode.equals(CACHE_EXPLICIT) || explicitCacheAllowed,
                "显式缓存需要 Anthropic 或已确认支持 Anthropic 缓存格式的兼容端点");
        if (mode.equals(AUTO)) {
            mode = explicitCacheAllowed ? CACHE_EXPLICIT : CACHE_IMPLICIT;
        }

        String lifetime = ttl == null ? "" : ttl;
        Checks.isTrue(Set.of("", "5m", "1h").contains(lifetime), "显式缓存有效期只支持默认、5m 或 1h");
        Checks.isTrue(lifetime.isBlank() || mode.equals(CACHE_EXPLICIT), "当前端点不支持显式缓存有效期");

        // 3. 选定上下文压缩策略（DeepSeek 保思考版走本地压缩避免丢推理链）
        String compact = compactionMode;
        if (AUTO.equals(compact) || compact == null) {
            compact = PROVIDER_DEEPSEEK.equals(actual)
                    ? (DeepSeekParameters.preserved(model) ? COMPACTION_LOCAL : COMPACTION_PREFIX)
                    : COMPACTION_SHORT;
        }
        Checks.isTrue(Set.of(COMPACTION_SHORT, COMPACTION_PREFIX, COMPACTION_LOCAL).contains(compact), "不支持的压缩策略");

        // 4. 推导 prompt_cache_key、developer 指令消息与流式 include_usage 开关默认值
        boolean openAiModel = supportsOpenAiCacheKey(model);
        boolean key = (actual.equals(PROVIDER_OPENAI) || relay) && openAiModel;
        boolean defaultInstructionMessages = actual.equals(PROVIDER_OPENAI) || (relay && openAiModel);
        boolean defaultStreamUsage = actual.equals(PROVIDER_OPENAI) || actual.equals(PROVIDER_DEEPSEEK)
                || (!actual.equals(PROVIDER_ANTHROPIC) && !actual.equals(PROVIDER_ANTHROPIC_COMPATIBLE)
                        && !actual.equals(PROVIDER_GEMINI) && STREAM_USAGE_GATEWAYS.contains(host));
        return new ModelProfile(actual, model == null ? "" : model, mode, lifetime,
                instructionMessages == null ? defaultInstructionMessages : instructionMessages,
                streamUsage == null ? defaultStreamUsage : streamUsage, key && !mode.equals(CACHE_NONE), compact,
                pricing);
    }

    /**
     * 按归一化模型 ID 识别模型家族（自动剥离 openai/、anthropic/、google/ 等中转前缀）
     */
    public static String detectModelFamily(String model) {
        // 先剥掉 openai/、anthropic/ 等网关前缀，再按家族前缀依次归类
        String normalized = normalizeModelId(model);
        if (normalized.isEmpty()) {
            return FAMILY_UNKNOWN;
        }
        if (normalized.equals("claude") || normalized.startsWith("claude-")) {
            return FAMILY_CLAUDE;
        }
        if (isCodexModel(normalized)) {
            return FAMILY_CODEX;
        }
        if (normalized.startsWith("gpt-6")) {
            return FAMILY_GPT_6;
        }
        if (normalized.startsWith("gpt-5")) {
            return FAMILY_GPT_5;
        }
        if (normalized.startsWith("gemini")) {
            return FAMILY_GEMINI;
        }
        if (normalized.startsWith("deepseek")) {
            return FAMILY_DEEPSEEK;
        }
        if (normalized.startsWith("qwen") || normalized.startsWith("qwq")) {
            return FAMILY_QWEN;
        }
        return FAMILY_UNKNOWN;
    }

    /**
     * 判断当前模型是否原生偏好 apply_patch 补丁编辑协议（GPT-5 / GPT-6 / Codex 系列），不依赖端点供应商
     */
    public boolean prefersPatchEdit() {
        return prefersPatchEdit(model);
    }

    /**
     * 判断模型名是否属于原生偏好补丁编辑的 OpenAI GPT-5/6/Codex 系列（自动剥离中转前缀并忽略大小写）
     */
    public static boolean prefersPatchEdit(String model) {
        String normalized = normalizeModelId(model);
        if (normalized.isEmpty()) {
            return false;
        }
        return normalized.startsWith("gpt-5") || normalized.startsWith("gpt-6") || isCodexModel(normalized);
    }

    /**
     * 判断模型名是否属于支持 OpenAI prompt_cache_key 路由亲和的模型家族（GPT-4/5/6、o1/o3/o4、Codex）
     */
    public static boolean supportsOpenAiCacheKey(String model) {
        String normalized = normalizeModelId(model);
        if (normalized.isEmpty()) {
            return false;
        }

        // 匹配 GPT-4/5/6、Codex 以及 o1/o3/o4 推理系列（带边界检查防止误伤 o100 等非 OpenAI 名字）
        if (normalized.startsWith("gpt-4") || normalized.startsWith("gpt-5") || normalized.startsWith("gpt-6")) {
            return true;
        }
        if (isCodexModel(normalized)) {
            return true;
        }
        if (normalized.length() >= 2 && normalized.charAt(0) == 'o') {
            char gen = normalized.charAt(1);
            if (gen == '1' || gen == '3' || gen == '4') {
                return normalized.length() == 2 || isModelDelimiter(normalized.charAt(2));
            }
        }
        return false;
    }

    private static boolean isRelayProvider(String provider) {
        return PROVIDER_OPENROUTER.equals(provider) || PROVIDER_GENERIC.equals(provider);
    }

    // 匹配 codex* 或 *-codex* 命名，要求前后落在分隔符边界上
    private static boolean isCodexModel(String normalized) {
        if (normalized.startsWith("codex")) {
            return normalized.length() == 5 || isModelDelimiter(normalized.charAt(5));
        }
        int codexTag = normalized.indexOf("-codex");
        if (codexTag > 0) {
            int after = codexTag + "-codex".length();
            return after == normalized.length() || isModelDelimiter(normalized.charAt(after));
        }
        return false;
    }

    // 去空白转小写并剥除最后一个斜杠前的厂商中转前缀（如 openai/gpt-5 -> gpt-5）
    private static String normalizeModelId(String model) {
        if (model == null || model.isBlank()) {
            return "";
        }
        String normalized = model.strip().toLowerCase(Locale.ROOT);
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static boolean isModelDelimiter(char c) {
        return c == '-' || c == '.' || c == '_';
    }
}
