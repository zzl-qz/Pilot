package com.pilot.core.model;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.kit.util.Checks;

/** 仅供已确认的 DeepSeek 端点调用。根据已核验型号选择自动档、历史回放和采样参数。 */
public final class DeepSeekParameters {
    private static final String PRO = "deepseek-v4-pro";
    private static final Set<String> FLASH =
        Set.of("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp");

    private DeepSeekParameters() {
    }

    /** 与 DeepSeek 的实际档位一致。未核验的模型别名在自动档沿用服务端默认值。 */
    public static String effectiveEffort(String model, String requested) {
        return switch (requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT)) {
            case "off", "none", "disabled" -> "off";
            case "minimal", "low" -> "low";
            case "medium", "high", "xhigh" -> "high";
            case "max", "ultra" -> "max";
            default -> preserved(model) ? "high" : "";
        };
    }

    /** 已核验型号携带 tools 时需回传全部历史推理，包括没有工具调用的轮次。 */
    public static boolean preserved(String model) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        return PRO.equals(name) || FLASH.contains(name);
    }

    public static void applyChat(Map<String, Object> body, String model, String effort, boolean streaming,
        boolean toolsDisabled) {
        apply(body, model, effort, false, toolsDisabled);
        if (!streaming) {
            body.remove("stream_options");
        }
    }

    public static void applyMessages(Map<String, Object> body, String model, String effort, boolean toolsDisabled) {
        apply(body, model, effort, true, toolsDisabled);
        body.remove("top_k");
    }

    private static void apply(Map<String, Object> body, String model, String effort, boolean messages,
        boolean toolsDisabled) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        String actual = effectiveEffort(name, effort);
        boolean thinking = !actual.isEmpty() && !"off".equals(actual);
        if (!(body.get("tools") instanceof List<?> tools) || tools.isEmpty()) {
            body.remove("tool_choice");
        } else if (toolsDisabled) {
            body.put("tool_choice", messages ? Map.of("type", "none") : "none");
        } else if (thinking && body.get("tool_choice") != null) {
            // 强制调用不能静默放宽成 auto，否则可能执行其他工具。
            Object choice = body.get("tool_choice");
            Object type = choice instanceof Map<?, ?> value ? value.get("type") : choice;
            Checks.isTrue("auto".equals(type) || "none".equals(type),
                () -> new IllegalArgumentException("DeepSeek 思考模式仅支持 auto 或 none，请先关闭思考再指定工具"));
        }
        if (actual.isEmpty()) {
            return;
        }
        body.put("thinking", Map.of("type", thinking ? "enabled" : "disabled"));
        // Flash 仅思考模式支持 top_p，V4 Pro 则仅非思考模式支持。
        if (thinking ? PRO.equals(name) : FLASH.contains(name)) {
            body.remove("top_p");
        }
        if (thinking) {
            body.remove("temperature");
            body.remove("presence_penalty");
            body.remove("frequency_penalty");
            if (messages) {
                body.put("output_config", Map.of("effort", actual));
            } else {
                body.put("reasoning_effort", actual);
            }
        }
    }
}
