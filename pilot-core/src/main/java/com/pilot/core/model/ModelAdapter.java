package com.pilot.core.model;

import com.pilot.core.model.diagnostics.ModelRequestScope;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 厂商与协议选项投影器：仅将已识别的模型选项投影到选定协议，调用方负责选择协议、记录拒绝和限定请求预算
 */
public record ModelAdapter(String provider, String model, String protocol, String requested) {

    private static final Map<String, String> PROVIDERS = buildProviderOptions();

    private static Map<String, String> buildProviderOptions() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(ModelProfile.AUTO, "自动识别");
        labels.put(ModelProfile.PROVIDER_OPENAI, "OpenAI");
        labels.put(ModelProfile.PROVIDER_DEEPSEEK, "深度求索 DeepSeek");
        labels.put(ModelProfile.PROVIDER_GLM, "智谱 GLM / Z.ai");
        labels.put(ModelProfile.PROVIDER_ANTHROPIC, "Anthropic Claude");
        labels.put(ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE, "Anthropic 兼容");
        labels.put(ModelProfile.PROVIDER_GEMINI, "Google Gemini");
        labels.put("qwen", "通义千问 Qwen");
        labels.put("kimi", "月之暗面 Kimi");
        labels.put("openrouter", "OpenRouter");
        labels.put("groq", "Groq");
        labels.put("mistral", "Mistral AI");
        labels.put("minimax", "稀宇科技 MiniMax");
        labels.put("xai", "xAI Grok");
        labels.put(ModelProfile.PROVIDER_GENERIC, "通用兼容端点");
        return Collections.unmodifiableMap(labels);
    }

    public static Map<String, String> providerOptions() {
        return PROVIDERS;
    }

    static String detectProvider(URI endpoint) {
        String host = endpoint == null || endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
        return switch (host) {
            case ModelProfile.HOST_OPENAI -> ModelProfile.PROVIDER_OPENAI;
            case ModelProfile.HOST_DEEPSEEK -> ModelProfile.PROVIDER_DEEPSEEK;
            case ModelProfile.HOST_ANTHROPIC -> ModelProfile.PROVIDER_ANTHROPIC;
            case ModelProfile.HOST_GEMINI -> ModelProfile.PROVIDER_GEMINI;
            case "api.z.ai", "open.bigmodel.cn" -> ModelProfile.PROVIDER_GLM;
            case "dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com",
                    "cn-hongkong.dashscope.aliyuncs.com" -> "qwen";
            case "api.moonshot.cn", "api.moonshot.ai" -> "kimi";
            case "openrouter.ai" -> "openrouter";
            case "api.groq.com" -> "groq";
            case "api.mistral.ai" -> "mistral";
            case "api.minimax.cn", "api.minimax.io", "api.minimaxi.com" -> "minimax";
            case "api.x.ai" -> "xai";
            default -> ModelProfile.PROVIDER_GENERIC;
        };
    }

    static URI chatEndpoint(URI endpoint) {
        if (endpoint == null || endpoint.getRawPath() == null || !endpoint.getRawPath().matches("/?")) {
            return endpoint;
        }
        return switch (detectProvider(endpoint)) {
            case "qwen" -> ModelCatalog.appendPath(endpoint, "/compatible-mode/v1/chat/completions");
            case "groq" -> ModelCatalog.appendPath(endpoint, "/openai/v1/chat/completions");
            case "openrouter" -> ModelCatalog.appendPath(endpoint, "/api/v1/chat/completions");
            default -> endpoint;
        };
    }

    public ModelAdapter {
        requested = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
        if ("auto".equals(requested)) {
            requested = "";
        }
    }

    static ModelAdapter forRequest(ModelProfile profile, String model, String protocol, String fallback) {
        String scoped = ModelRequestScope.current().reasoningEffort();
        return new ModelAdapter(profile.provider(), model, protocol,
                scoped == null || scoped.isBlank() ? fallback : scoped);
    }

    /**
     * 端点是否走厂商自管思考协议（DeepSeek / GLM），而非 Anthropic 原生思考配置
     */
    public static boolean usesProviderThinking(String provider) {
        return ModelProfile.PROVIDER_DEEPSEEK.equals(provider) || ModelProfile.PROVIDER_GLM.equals(provider);
    }

    /**
     * 当前适配器是否走厂商自管思考协议
     */
    public boolean usesProviderThinking() {
        return usesProviderThinking(provider);
    }

    boolean providerThinking() {
        return usesProviderThinking();
    }

    /**
     * Chat Completions 是否要求严格回传 reasoning_content（缺失时自动关思考并保留空归属）
     */
    boolean requiresStrictReasoningReplay() {
        return ModelProfile.PROVIDER_DEEPSEEK.equals(provider);
    }

    /**
     * Anthropic Messages 在禁工具轮次是否允许保留 tools 定义并配 tool_choice=none 维持缓存前缀
     */
    boolean allowsToolChoiceNoneWithTools() {
        return !ModelProfile.PROVIDER_GLM.equals(provider);
    }

    /**
     * Chat Completions 默认输出上限字段名（OpenAI 与推理模型走 max_completion_tokens）
     */
    String preferredChatOutputParameter(boolean openAiReasoningModel) {
        return ModelProfile.PROVIDER_OPENAI.equals(provider) || openAiReasoningModel
                ? "max_completion_tokens"
                : "max_tokens";
    }

    boolean preservesThinking(boolean tools) {
        return switch (provider) {
            case ModelProfile.PROVIDER_DEEPSEEK -> tools && DeepSeekParameters.preserved(model);
            case ModelProfile.PROVIDER_GLM -> GlmParameters.preserved(model);
            default -> CompatibleChatRules.preservesThinking(provider, model, protocol, requested, tools);
        };
    }

    boolean chatToolsRequireOff() {
        return "chat-completions".equals(protocol) && ModelProfile.PROVIDER_OPENAI.equals(provider)
                && OpenAiParameters.chatToolsRequireOff(model);
    }

    public List<String> supportedEfforts() {
        if (chatToolsRequireOff()) {
            return List.of("off");
        }
        if (usesProtocolEfforts()) {
            if ("gemini-generate-content".equals(protocol)) {
                return geminiSupportedEfforts();
            }
            boolean claude = ModelProfile.PROVIDER_ANTHROPIC.equals(provider)
                    || ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE.equals(provider)
                    || ModelProfile.FAMILY_CLAUDE.equals(ModelProfile.detectModelFamily(model));
            return "anthropic-messages".equals(protocol) && claude
                    ? List.of("off", "low", "medium", "high", "max")
                    : List.of();
        }
        return switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_GLM ->
                "openai-responses".equals(protocol) ? null : GlmParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_DEEPSEEK ->
                DeepSeekParameters.preserved(model) ? List.of("off", "low", "high", "max") : null;
            default -> CompatibleChatRules.supportedEfforts(provider, model, protocol);
        };
    }

    public String effectiveEffort() {
        if (chatToolsRequireOff()) {
            return "off";
        }
        if (usesProtocolEfforts()) {
            List<String> supported = supportedEfforts();
            if (supported.isEmpty()) {
                return "auto";
            }
            String value = "none".equals(requested) ? "off" : requested;
            if ("gemini-generate-content".equals(protocol)) {
                if ("xhigh".equals(value) || "max".equals(value)) {
                    value = "high";
                } else if ("minimal".equals(value) && !supported.contains("minimal")) {
                    value = "low";
                }
            }
            return supported.contains(value) ? value : "auto";
        }
        String level = switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.effectiveEffort(model, requested);
            case ModelProfile.PROVIDER_DEEPSEEK -> DeepSeekParameters.effectiveEffort(model, requested);
            case ModelProfile.PROVIDER_GLM -> "openai-responses".equals(protocol)
                    ? CompatibleChatRules.standardEffort(requested)
                    : GlmParameters.effectiveEffort(model, requested);
            default -> CompatibleChatRules.effectiveEffort(provider, model, protocol, requested);
        };
        if ("none".equals(level)) {
            return "off";
        }
        return level.isBlank() ? "auto" : level;
    }

    void applyChat(Map<String, Object> body, boolean streaming, boolean toolsDisabled) {
        switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.applyChat(body, model, requested);
            case ModelProfile.PROVIDER_DEEPSEEK ->
                DeepSeekParameters.applyChat(body, model, requested, streaming, toolsDisabled);
            case ModelProfile.PROVIDER_GLM -> GlmParameters.applyChat(body, model, requested, streaming, toolsDisabled);
            default -> CompatibleChatRules.applyChat(provider, model, protocol, requested, body, streaming,
                    toolsDisabled);
        }
    }

    void applyMessages(Map<String, Object> body, boolean toolsDisabled) {
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            DeepSeekParameters.applyMessages(body, model, requested, toolsDisabled);
        } else if (ModelProfile.PROVIDER_GLM.equals(provider)) {
            GlmParameters.applyMessages(body, model, requested, toolsDisabled);
        }
    }

    void applyResponses(Map<String, Object> body, boolean openAiReasoningModel, String scopedEffort,
            String fallbackEffort, Set<String> fallbackEfforts) {
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            String effort = DeepSeekParameters.effectiveEffort(model, requested);
            if (!effort.isBlank()) {
                body.put("reasoning", Map.of("effort", "off".equals(effort) ? "none" : effort));
            }
            return;
        }
        boolean openAi = ModelProfile.PROVIDER_OPENAI.equals(provider);
        if (!openAi && ("off".equals(requested) || "none".equals(requested))) {
            return;
        }
        String effort = openAi
                ? OpenAiParameters.effectiveEffort(model, requested)
                : ModelRequestScope.resolveOpenAiEffort(scopedEffort, fallbackEffort, fallbackEfforts);
        if ("off".equals(effort)) {
            body.put("reasoning", Map.of("effort", "none"));
            return;
        }
        if ((openAi && openAiReasoningModel) || !effort.isEmpty()) {
            body.put("include", List.of("reasoning.encrypted_content"));
        }
        if (!effort.isEmpty()) {
            body.put("reasoning", Map.of("effort", effort, "summary", "auto"));
        }
    }

    private boolean usesProtocolEfforts() {
        return "gemini-generate-content".equals(protocol)
                || ("anthropic-messages".equals(protocol) && !providerThinking());
    }

    private List<String> geminiSupportedEfforts() {
        boolean gemini = ModelProfile.PROVIDER_GEMINI.equals(provider)
                || ModelProfile.FAMILY_GEMINI.equals(ModelProfile.detectModelFamily(model));
        if (!gemini) {
            return List.of();
        }
        String normalized = normalizeGeminiModel(model);
        if (normalized.startsWith("gemini-3") || normalized.startsWith("gemini-4")) {
            return List.of("off", "minimal", "low", "medium", "high");
        }
        if (normalized.startsWith("gemini-2.5") || normalized.contains("thinking")) {
            return List.of("off", "low", "medium", "high");
        }
        return List.of();
    }

    private static String normalizeGeminiModel(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        return slash >= 0 && slash + 1 < lower.length() ? lower.substring(slash + 1) : lower;
    }
}
