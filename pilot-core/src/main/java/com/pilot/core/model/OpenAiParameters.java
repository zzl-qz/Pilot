package com.pilot.core.model;

import com.pilot.core.model.diagnostics.ModelRequestScope;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OpenAI 型号推理档位与 Chat 参数适配工具，未知别名仅透传兼容力度而不主动切换协议
 */
final class OpenAiParameters {

    private static final Set<String> COMPATIBLE = Set.of("minimal", "low", "medium", "high", "xhigh"); // 未知型号兼容档位集合

    private OpenAiParameters() {
    }

    static List<String> supportedEfforts(String model) {
        String name = model == null ? ""
                : model.strip().toLowerCase(Locale.ROOT).replaceFirst("-[0-9]{4}-[0-9]{2}-[0-9]{2}$", "");
        return switch (name) {
            case "gpt-5" -> List.of("minimal", "low", "medium", "high");
            case "gpt-5.1" -> List.of("off", "low", "medium", "high");
            case "gpt-5.2-codex", "gpt-5.3-codex" -> List.of("low", "medium", "high", "xhigh");
            case "gpt-5.2", "gpt-5.4", "gpt-5.4-mini", "gpt-5.4-nano", "gpt-5.5" ->
                List.of("off", "low", "medium", "high", "xhigh");
            case "gpt-5.6", "gpt-5.6-sol", "gpt-6-sol", "gpt-6.1", "gpt-6.1-sol" ->
                List.of("off", "low", "medium", "high", "xhigh", "max");
            case "gpt-6.3-astra" -> List.of("low", "medium", "high", "xhigh", "max");
            default -> null;
        };
    }

    static String effectiveEffort(String model, String requested) {
        List<String> levels = supportedEfforts(model);
        if (levels == null) {
            return ModelRequestScope.resolveOpenAiEffort(requested, "", COMPATIBLE);
        }
        String desired = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
        if (levels.contains(desired)) {
            return desired;
        }
        return switch (desired) {
            case "off", "none" -> levels.getFirst();
            case "minimal" -> "low";
            case "xhigh", "max" -> levels.getLast();
            default -> "";
        };
    }

    static boolean chatToolsRequireOff(String model) {
        return model != null && model.matches("gpt-6-sol(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?");
    }

    static void applyChat(Map<String, Object> body, String model, String requested) {
        String level = resolveChatEffort(body, model, requested);
        if (!level.isBlank()) body.put("reasoning_effort", "off".equals(level) ? "none" : level);
    }

    private static String resolveChatEffort(Map<String, Object> body, String model, String requested) {
        String level = effectiveEffort(model, requested);
        if (!chatToolsRequireOff(model) || !body.containsKey("tools")) return level;
        if (!level.isBlank() && !"off".equals(level)) {
            throw new IllegalArgumentException("GPT-6 Sol 在 Chat 中使用工具需要关闭思考。请在模型设置中切换到 Responses 或选关闭。");
        }
        return "off";
    }
}
