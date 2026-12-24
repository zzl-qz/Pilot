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

    // 构建前端设置页下拉框用的供应商标识与中文显示名映射（按展示顺序排列）
    private static Map<String, String> buildProviderOptions() {
        // 顺序即前端配置下拉框的展示顺序：自动识别放最前，通用兼容端点放最后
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

    // 根据端点官方域名识别厂商标识，未命中已知域名时回落 generic
    static String detectProvider(URI endpoint) {
        // 严格按精确 host 匹配，避免第三方代理把官方域名塞进路径或子域造成误判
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

    // 用户只填厂商根域名时，为非标准 /v1 路径的网关补齐实际 Chat Completions 路径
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

    // 紧凑构造：把请求的推理力度归一成小写，auto 视为未指定
    public ModelAdapter {
        requested = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
        if ("auto".equals(requested)) {
            requested = "";
        }
    }

    // 为单次请求构造适配器：优先采用当前调用栈临时指定的 reasoningEffort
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

    // 判断当前厂商+型号在多轮对话中是否要求把历史推理内容带回给模型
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

    // 枚举当前供应商+协议+模型实际支持的推理档位（返回 null 表示按通用标准档位处理）
    public List<String> supportedEfforts() {
        if (chatToolsRequireOff()) {
            return List.of("off");
        }

        // 1. Gemini 与原生 Claude 走协议层档位规则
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

        // 2. 其余走各厂商专属规则表（OpenAI / GLM / DeepSeek / 兼容第三方）
        return switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_GLM ->
                "openai-responses".equals(protocol) ? null : GlmParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_DEEPSEEK ->
                DeepSeekParameters.preserved(model) ? List.of("off", "low", "high", "max") : null;
            default -> CompatibleChatRules.supportedEfforts(provider, model, protocol);
        };
    }

    // 计算真正发往服务端的生效推理档位，非法或未指定时返回 auto
    public String effectiveEffort() {
        if (chatToolsRequireOff()) {
            return "off";
        }

        // 1. Gemini / 原生 Claude 按协议支持的档位表折算（如 Gemini 把 xhigh/max 降到 high）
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

        // 2. 其他厂商按各自参数类折算，并把协议里的 none 统一对外展示为 off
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

    // 把厂商专属推理/工具流式参数写入 Chat Completions 请求体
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

    // 把 DeepSeek / GLM 专属思考参数写入 Anthropic Messages 兼容请求体
    void applyMessages(Map<String, Object> body, boolean toolsDisabled) {
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            DeepSeekParameters.applyMessages(body, model, requested, toolsDisabled);
        } else if (ModelProfile.PROVIDER_GLM.equals(provider)) {
            GlmParameters.applyMessages(body, model, requested, toolsDisabled);
        }
    }

    // 为 OpenAI Responses 协议写入 reasoning.effort、summary=auto 及加密推理内容回传请求
    void applyResponses(Map<String, Object> body, boolean openAiReasoningModel, String scopedEffort,
            String fallbackEffort, Set<String> fallbackEfforts) {
        // 1. DeepSeek 走 Responses 时只认精简的 reasoning.effort 字段
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            String effort = DeepSeekParameters.effectiveEffort(model, requested);
            if (!effort.isBlank()) {
                body.put("reasoning", Map.of("effort", "off".equals(effort) ? "none" : effort));
            }
            return;
        }

        // 2. OpenAI 与兼容端：计算最终 effort，关闭时显式发 none，开启时申请 encrypted_content 供多轮回放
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

    // 按 Gemini 代际返回支持的思考档位：3/4 代多一个 minimal，2.5 与 thinking 版支持四档
    private List<String> geminiSupportedEfforts() {
        boolean gemini = ModelProfile.PROVIDER_GEMINI.equals(provider)
                || ModelProfile.FAMILY_GEMINI.equals(ModelProfile.detectModelFamily(model));
        if (!gemini) {
            return List.of();
        }

        // 剥掉 models/ 等路径前缀再按系列号匹配
        String normalized = normalizeGeminiModel(model);
        if (normalized.startsWith("gemini-3") || normalized.startsWith("gemini-4")) {
            return List.of("off", "minimal", "low", "medium", "high");
        }
        if (normalized.startsWith("gemini-2.5") || normalized.contains("thinking")) {
            return List.of("off", "low", "medium", "high");
        }
        return List.of();
    }

    // 剥除路由前缀（如 models/）并转小写，方便按 Gemini 型号前缀判定
    private static String normalizeGeminiModel(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        String lower = name.strip().toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        return slash >= 0 && slash + 1 < lower.length() ? lower.substring(slash + 1) : lower;
    }
}
