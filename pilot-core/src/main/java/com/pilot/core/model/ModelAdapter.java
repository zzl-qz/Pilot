package com.pilot.core.model;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.model.diagnostics.ModelRequestScope;

/** 只把已识别的模型选项投影到选定协议。调用方负责选择协议、记录拒绝和限定请求预算。 */
public record ModelAdapter(String provider, String model, String protocol, String requested) {
    private static final Set<String> OPENAI_EFFORTS = Set.of("minimal", "low", "medium", "high", "xhigh");
    private static final Map<String, String> PROVIDERS;
    private static final Set<ChatMode> QWEN_HISTORY =
        Set.of(ChatMode.QWEN_PRESERVED, ChatMode.QWEN_FLASH, ChatMode.QWEN_MAX);

    static {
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
        PROVIDERS = Collections.unmodifiableMap(labels);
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

    /** 端点是否走厂商自管思考协议（DeepSeek / GLM），而非 Anthropic 原生思考配置。 */
    public static boolean usesProviderThinking(String provider) {
        return ModelProfile.PROVIDER_DEEPSEEK.equals(provider) || ModelProfile.PROVIDER_GLM.equals(provider);
    }

    /** 当前适配器是否走厂商自管思考协议。 */
    public boolean usesProviderThinking() {
        return usesProviderThinking(provider);
    }

    boolean providerThinking() {
        return usesProviderThinking();
    }

    /** Chat Completions 是否要求严格回传 reasoning_content（缺失时自动关思考并保留空归属）。 */
    boolean requiresStrictReasoningReplay() {
        return ModelProfile.PROVIDER_DEEPSEEK.equals(provider);
    }

    /** Anthropic Messages 在禁工具轮次是否允许保留 tools 定义并配 tool_choice=none 维持缓存前缀。 */
    boolean allowsToolChoiceNoneWithTools() {
        return !ModelProfile.PROVIDER_GLM.equals(provider);
    }

    /** Chat Completions 默认输出上限字段名（OpenAI 与推理模型走 max_completion_tokens）。 */
    String preferredChatOutputParameter(boolean openAiReasoningModel) {
        return ModelProfile.PROVIDER_OPENAI.equals(provider) || openAiReasoningModel ? "max_completion_tokens"
            : "max_tokens";
    }

    boolean preservesThinking(boolean tools) {
        return switch (provider) {
            case ModelProfile.PROVIDER_DEEPSEEK -> tools && DeepSeekParameters.preserved(model);
            case ModelProfile.PROVIDER_GLM -> GlmParameters.preserved(model);
            default -> {
                ChatMode mode = chatMode();
                boolean toolHistory = switch (mode) {
                    case KIMI_SWITCH, MINIMAX_SPLIT, MINIMAX_M3, MINIMAX_EFFORT -> true;
                    default -> QWEN_HISTORY.contains(mode);
                };
                yield mode == ChatMode.KIMI_K3 || (tools && toolHistory && !"off".equals(mode.level(requested)));
            }
        };
    }

    private boolean usesProtocolEfforts() {
        return "gemini-generate-content".equals(protocol)
            || ("anthropic-messages".equals(protocol) && !providerThinking());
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
            return "anthropic-messages".equals(protocol) && claude ? List.of("off", "low", "medium", "high", "max")
                : List.of();
        }
        return switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_GLM ->
                "openai-responses".equals(protocol) ? null : GlmParameters.supportedEfforts(model);
            case ModelProfile.PROVIDER_DEEPSEEK ->
                DeepSeekParameters.preserved(model) ? List.of("off", "low", "high", "max") : null;
            default -> {
                ChatMode mode = chatMode();
                yield mode == ChatMode.STANDARD ? null : mode.levels;
            }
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
            case ModelProfile.PROVIDER_GLM -> "openai-responses".equals(protocol) ? ChatMode.STANDARD.level(requested)
                : GlmParameters.effectiveEffort(model, requested);
            default -> chatMode().level(requested);
        };
        if ("none".equals(level)) {
            return "off";
        }
        return level.isBlank() ? "auto" : level;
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

    void applyChat(Map<String, Object> body, boolean streaming, boolean toolsDisabled) {
        switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> OpenAiParameters.applyChat(body, model, requested);
            case ModelProfile.PROVIDER_DEEPSEEK ->
                DeepSeekParameters.applyChat(body, model, requested, streaming, toolsDisabled);
            case ModelProfile.PROVIDER_GLM -> GlmParameters.applyChat(body, model, requested, streaming, toolsDisabled);
            default -> applyCompatibleChat(body, streaming, toolsDisabled);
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
        String effort = openAi ? OpenAiParameters.effectiveEffort(model, requested)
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

    private static final Map<String, Map<String, ChatMode>> CHAT_MODELS = Map.of("kimi",
        Map.of("kimi-k3", ChatMode.KIMI_K3, "kimi-k3.1-pro", ChatMode.KIMI_K3, "kimi-k2.5", ChatMode.KIMI_SWITCH,
            "kimi-k2.6", ChatMode.KIMI_SWITCH),
        "groq",
        Map.of("openai/gpt-oss-120b", ChatMode.THREE_LEVELS, "openai/gpt-oss-20b", ChatMode.THREE_LEVELS,
            "qwen/qwen3-32b", ChatMode.GROQ_QWEN, "qwen/qwen3.8-27b", ChatMode.THREE_OR_OFF,
            "meta-models/muse-spark-open", ChatMode.FOUR_LEVELS),
        "mistral",
        Map.of("mistral-small-2603", ChatMode.OFF_OR_HIGH, "mistral-medium-3-5", ChatMode.OFF_OR_HIGH,
            "mistral-medium-3.5", ChatMode.OFF_OR_HIGH, "mistral-large-4", ChatMode.THREE_LEVELS, "mistral-large-4-0",
            ChatMode.THREE_LEVELS, "zai-glm-5-3", ChatMode.LOW_HIGH_MAX, "zai-glm-5-3-flash", ChatMode.LOW_HIGH_MAX),
        "minimax",
        Map.of("minimax-m2", ChatMode.MINIMAX_SPLIT, "minimax-m2.1", ChatMode.MINIMAX_SPLIT, "minimax-m2.5",
            ChatMode.MINIMAX_SPLIT, "minimax-m2.7", ChatMode.MINIMAX_SPLIT, "minimax-m3", ChatMode.MINIMAX_M3,
            "minimax-m3.1-flash", ChatMode.MINIMAX_EFFORT, "minimax-m4", ChatMode.MINIMAX_EFFORT),
        "xai", Map.of("grok-4.3", ChatMode.GROK_43, "grok-4.5", ChatMode.THREE_LEVELS, "grok-4.6", ChatMode.FOUR_LEVELS,
            "grok-4.7", ChatMode.FOUR_LEVELS));

    // 同一型号经不同供应商转发，字段和可选档位可能都不同。手动指定其他协议时不带 Chat 专有参数。
    private ChatMode chatMode() {
        if (!"chat-completions".equals(protocol)) {
            return ChatMode.STANDARD;
        }
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        return switch (provider) {
            case "qwen" -> qwenMode(name);
            case "openrouter" -> ChatMode.OPENROUTER;
            default -> {
                Map<String, ChatMode> models = CHAT_MODELS.get(provider);
                yield models == null ? ChatMode.STANDARD : models.getOrDefault(name, ChatMode.UNKNOWN);
            }
        };
    }

    private static ChatMode qwenMode(String name) {
        return switch (name) {
            case "qwen4-max" -> ChatMode.QWEN_MAX;
            case "qwen4-35b-a3b" -> ChatMode.QWEN_FOUR;
            case "qwen3.8-max", "qwen3.8-max-0902", "qwen3.8-flash", "qwen3.6-flash" -> ChatMode.QWEN_FLASH;
            case "qwen3.8-27b", "qwen3.8-2.4t-a95b" -> ChatMode.QWEN_DENSE;
            case "qwen3.7-max", "qwen3.7-plus", "qwen3.7-flash", "qwen3.6-plus", "qwen3.7-max-2026-05-20",
                "qwen3.7-plus-2026-05-26", "qwen3.7-flash-2026-07-15", "qwen3.6-plus-2026-04-02",
                "qwen3.6-flash-2026-04-16" -> ChatMode.QWEN_PRESERVED;
            case "qwen3.5-plus", "qwen3.5-flash" -> ChatMode.QWEN_STREAM;
            case "qwen3-32b", "qwen3-30b-a3b", "qwen3-235b-a22b", "qwen3-14b", "qwen3-8b", "qwen3.5-397b-a17b",
                "qwen3.5-122b-a10b", "qwen3.5-27b", "qwen3.5-35b-a3b" -> ChatMode.QWEN_SWITCH;
            default -> ChatMode.UNKNOWN;
        };
    }

    private enum ChatMode {
        STANDARD, UNKNOWN, MINIMAX_SPLIT, QWEN_SWITCH("off", "high"), QWEN_STREAM("off", "high"),
        QWEN_PRESERVED("off", "high"), QWEN_FLASH("off", "low", "medium", "xhigh"),
        QWEN_DENSE("off", "low", "medium", "xhigh"), QWEN_MAX("off", "low", "high", "xhigh"),
        QWEN_FOUR("off", "low", "high", "xhigh"), KIMI_SWITCH("off", "high"), KIMI_K3("low", "high", "max"),
        GROQ_QWEN("off", "high"), MINIMAX_M3("off", "high"), MINIMAX_EFFORT("low", "medium", "high", "xhigh", "max"),
        OPENROUTER("off", "minimal", "low", "medium", "high", "xhigh", "max"), GROK_43("off", "low", "medium"),
        OFF_OR_HIGH("off", "high"), THREE_OR_OFF("off", "low", "medium", "high"), THREE_LEVELS("low", "medium", "high"),
        FOUR_LEVELS("low", "medium", "high", "xhigh"), LOW_HIGH_MAX("low", "high", "max");

        private final List<String> levels;

        ChatMode(String... values) {
            levels = List.of(values);
        }

        String level(String requested) {
            if (this == STANDARD) {
                return ModelRequestScope.resolveOpenAiEffort(requested, "", OPENAI_EFFORTS);
            }
            if (levels.isEmpty() || requested.isBlank()) {
                return "";
            }
            if (levels.contains(requested)) {
                return requested;
            }
            // 常开推理模型按最小力度处理关闭请求，设置页也展示实际值。
            return switch (requested) {
                case "off", "none", "disabled" -> levels.getFirst();
                case "low", "minimal" -> levels.contains("low") ? "low" : "high";
                case "medium" -> "high";
                case "high", "xhigh", "max" -> levels.getLast();
                default -> "";
            };
        }
    }

    private void applyCompatibleChat(Map<String, Object> body, boolean streaming, boolean toolsDisabled) {
        ChatMode mode = chatMode();
        String effort = mode.level(requested);
        boolean off = "off".equals(effort);
        if ("qwen".equals(provider) && mode != ChatMode.STANDARD) {
            applyQwenChat(body, mode, effort, streaming, toolsDisabled);
            return;
        }
        if (!off
            && (mode == ChatMode.MINIMAX_SPLIT || mode == ChatMode.MINIMAX_M3 || mode == ChatMode.MINIMAX_EFFORT)) {
            body.put("reasoning_split", true);
        }
        if (effort.isEmpty()) {
            return;
        }
        String wire = off ? "none" : effort;
        switch (mode) {
            case OPENROUTER -> body.put("reasoning", Map.of("effort", wire));
            case KIMI_SWITCH -> body.put("thinking", Map.of("type", off ? "disabled" : "enabled"));
            case MINIMAX_M3 -> body.put("thinking", Map.of("type", off ? "disabled" : "adaptive"));
            case GROQ_QWEN -> body.put("reasoning_effort", off ? "none" : "default");
            default -> body.put("reasoning_effort", wire);
        }
    }

    private static void applyQwenChat(Map<String, Object> body, ChatMode mode, String effort, boolean streaming,
        boolean toolsDisabled) {
        boolean tools = !toolsDisabled && body.get("tools") instanceof List<?> list
            && list.stream().anyMatch(tool -> tool instanceof Map<?, ?> item && "function".equals(item.get("type")));
        boolean off = "off".equals(effort);
        boolean preserve = QWEN_HISTORY.contains(mode);
        if (streaming && tools && (preserve || mode == ChatMode.QWEN_STREAM)) {
            body.put("tool_stream", true);
        }
        if (tools && !off && preserve) {
            body.put("preserve_thinking", true);
        }
        if (effort.isEmpty()) {
            return;
        }
        if (off || mode == ChatMode.QWEN_SWITCH || mode == ChatMode.QWEN_STREAM || mode == ChatMode.QWEN_PRESERVED) {
            body.put("enable_thinking", !off);
        } else {
            body.put("reasoning_effort", effort);
        }
    }
}
