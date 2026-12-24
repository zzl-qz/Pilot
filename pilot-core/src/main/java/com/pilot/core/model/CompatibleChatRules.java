package com.pilot.core.model;

import com.pilot.core.model.diagnostics.ModelRequestScope;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 第三方 OpenAI-Compatible 端点（Qwen / Kimi / MiniMax / Groq / Mistral / xAI / OpenRouter）的推理档位与参数投影规则
 */
final class CompatibleChatRules {

    private static final Set<String> OPENAI_EFFORTS = Set.of("minimal", "low", "medium", "high", "xhigh");
    private static final Set<ChatMode> QWEN_HISTORY =
            Set.of(ChatMode.QWEN_PRESERVED, ChatMode.QWEN_FLASH, ChatMode.QWEN_MAX);

    private static final Map<String, Map<String, ChatMode>> CHAT_MODELS = Map.of(
            "kimi", Map.of(
                    "kimi-k3", ChatMode.KIMI_K3,
                    "kimi-k3.1-pro", ChatMode.KIMI_K3,
                    "kimi-k2.5", ChatMode.KIMI_SWITCH,
                    "kimi-k2.6", ChatMode.KIMI_SWITCH),
            "groq", Map.of(
                    "openai/gpt-oss-120b", ChatMode.THREE_LEVELS,
                    "openai/gpt-oss-20b", ChatMode.THREE_LEVELS,
                    "qwen/qwen3-32b", ChatMode.GROQ_QWEN,
                    "qwen/qwen3.8-27b", ChatMode.THREE_OR_OFF,
                    "meta-models/muse-spark-open", ChatMode.FOUR_LEVELS),
            "mistral", Map.of(
                    "mistral-small-2603", ChatMode.OFF_OR_HIGH,
                    "mistral-medium-3-5", ChatMode.OFF_OR_HIGH,
                    "mistral-medium-3.5", ChatMode.OFF_OR_HIGH,
                    "mistral-large-4", ChatMode.THREE_LEVELS,
                    "mistral-large-4-0", ChatMode.THREE_LEVELS,
                    "zai-glm-5-3", ChatMode.LOW_HIGH_MAX,
                    "zai-glm-5-3-flash", ChatMode.LOW_HIGH_MAX),
            "minimax", Map.of(
                    "minimax-m2", ChatMode.MINIMAX_SPLIT,
                    "minimax-m2.1", ChatMode.MINIMAX_SPLIT,
                    "minimax-m2.5", ChatMode.MINIMAX_SPLIT,
                    "minimax-m2.7", ChatMode.MINIMAX_SPLIT,
                    "minimax-m3", ChatMode.MINIMAX_M3,
                    "minimax-m3.1-flash", ChatMode.MINIMAX_EFFORT,
                    "minimax-m4", ChatMode.MINIMAX_EFFORT),
            "xai", Map.of(
                    "grok-4.3", ChatMode.GROK_43,
                    "grok-4.5", ChatMode.THREE_LEVELS,
                    "grok-4.6", ChatMode.FOUR_LEVELS,
                    "grok-4.7", ChatMode.FOUR_LEVELS));

    private enum ChatMode {
        STANDARD,
        UNKNOWN,
        MINIMAX_SPLIT,
        QWEN_SWITCH("off", "high"),
        QWEN_STREAM("off", "high"),
        QWEN_PRESERVED("off", "high"),
        QWEN_FLASH("off", "low", "medium", "xhigh"),
        QWEN_DENSE("off", "low", "medium", "xhigh"),
        QWEN_MAX("off", "low", "high", "xhigh"),
        QWEN_FOUR("off", "low", "high", "xhigh"),
        KIMI_SWITCH("off", "high"),
        KIMI_K3("low", "high", "max"),
        GROQ_QWEN("off", "high"),
        MINIMAX_M3("off", "high"),
        MINIMAX_EFFORT("low", "medium", "high", "xhigh", "max"),
        OPENROUTER("off", "minimal", "low", "medium", "high", "xhigh", "max"),
        GROK_43("off", "low", "medium"),
        OFF_OR_HIGH("off", "high"),
        THREE_OR_OFF("off", "low", "medium", "high"),
        THREE_LEVELS("low", "medium", "high"),
        FOUR_LEVELS("low", "medium", "high", "xhigh"),
        LOW_HIGH_MAX("low", "high", "max");

        private final List<String> levels; // 该模型支持的推理档位列表

        ChatMode(String... values) {
            this.levels = List.of(values);
        }

        // 把用户请求的推理档位折算成当前模型实际支持的档位（不支持关闭的常开模型退回最低档）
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
            // 常开推理模型按最小力度处理关闭请求，设置页也展示实际值
            return switch (requested) {
                case "off", "none", "disabled" -> levels.getFirst();
                case "low", "minimal" -> levels.contains("low") ? "low" : "high";
                case "medium" -> "high";
                case "high", "xhigh", "max" -> levels.getLast();
                default -> "";
            };
        }
    }

    private CompatibleChatRules() {
    }

    // 有的服务收到工具结果时，还要看到模型之前的思考内容
    static boolean preservesThinking(String provider, String model, String protocol, String requested, boolean tools) {
        ChatMode mode = chatMode(provider, model, protocol);
        boolean toolHistory = switch (mode) {
            case KIMI_SWITCH, MINIMAX_SPLIT, MINIMAX_M3, MINIMAX_EFFORT -> true;
            default -> QWEN_HISTORY.contains(mode);
        };
        return mode == ChatMode.KIMI_K3 || (tools && toolHistory && !"off".equals(mode.level(requested)));
    }

    static List<String> supportedEfforts(String provider, String model, String protocol) {
        ChatMode mode = chatMode(provider, model, protocol);
        return mode == ChatMode.STANDARD ? null : mode.levels;
    }

    static String effectiveEffort(String provider, String model, String protocol, String requested) {
        return chatMode(provider, model, protocol).level(requested);
    }

    static String standardEffort(String requested) {
        return ChatMode.STANDARD.level(requested);
    }

    // 同一个思考强度，不同厂商接受的字段名和值可能都不一样
    static void applyChat(String provider, String model, String protocol, String requested, Map<String, Object> body,
            boolean streaming, boolean toolsDisabled) {
        ChatMode mode = chatMode(provider, model, protocol);
        String effort = mode.level(requested);
        boolean off = "off".equals(effort);

        // 1. Qwen 有独立的 tool_stream / preserve_thinking / enable_thinking 组合规则，单独处理
        if ("qwen".equals(provider) && mode != ChatMode.STANDARD) {
            applyQwenChat(body, mode, effort, streaming, toolsDisabled);
            return;
        }

        // 2. MiniMax 开启推理时必须带 reasoning_split 才能把思考和正文分字段返回
        if (!off && (mode == ChatMode.MINIMAX_SPLIT || mode == ChatMode.MINIMAX_M3
                || mode == ChatMode.MINIMAX_EFFORT)) {
            body.put("reasoning_split", true);
        }
        if (effort.isEmpty()) {
            return;
        }

        // 3. 其余兼容网关按协议差异写入对应推理控制字段
        String wire = off ? "none" : effort;
        switch (mode) {
            case OPENROUTER -> body.put("reasoning", Map.of("effort", wire));
            case KIMI_SWITCH -> body.put("thinking", Map.of("type", off ? "disabled" : "enabled"));
            case MINIMAX_M3 -> body.put("thinking", Map.of("type", off ? "disabled" : "adaptive"));
            case GROQ_QWEN -> body.put("reasoning_effort", off ? "none" : "default");
            default -> body.put("reasoning_effort", wire);
        }
    }

    // 同一型号经不同供应商转发，字段和可选档位可能都不同；手动指定其他协议时不带 Chat 专有参数
    private static ChatMode chatMode(String provider, String model, String protocol) {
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

    // 按 Qwen 具体型号区分它支持开关式思考、多档位 effort 还是多轮工具保思考模式
    private static ChatMode qwenMode(String name) {
        // 不同代际 Qwen 的推理参数不兼容（有的只认 enable_thinking，有的认 reasoning_effort）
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

    // 写入 Qwen 专有参数：流式带工具时开 tool_stream，多轮工具思考链开 preserve_thinking
    private static void applyQwenChat(Map<String, Object> body, ChatMode mode, String effort, boolean streaming,
            boolean toolsDisabled) {
        boolean tools = !toolsDisabled && body.get("tools") instanceof List<?> list
                && list.stream().anyMatch(tool -> tool instanceof Map<?, ?> item && "function".equals(item.get("type")));
        boolean off = "off".equals(effort);
        boolean preserve = QWEN_HISTORY.contains(mode);

        // 1. 流式且带函数工具时开启 tool_stream，多轮保思考型号同时打开 preserve_thinking
        if (streaming && tools && (preserve || mode == ChatMode.QWEN_STREAM)) {
            body.put("tool_stream", true);
        }
        if (tools && !off && preserve) {
            body.put("preserve_thinking", true);
        }
        if (effort.isEmpty()) {
            return;
        }

        // 2. 老开关型或显式关闭用 enable_thinking，新一代多档位型号直接传 reasoning_effort
        if (off || mode == ChatMode.QWEN_SWITCH || mode == ChatMode.QWEN_STREAM || mode == ChatMode.QWEN_PRESERVED) {
            body.put("enable_thinking", !off);
        } else {
            body.put("reasoning_effort", effort);
        }
    }
}
