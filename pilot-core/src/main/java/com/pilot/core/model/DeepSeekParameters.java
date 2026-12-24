package com.pilot.core.model;

import com.pilot.kit.util.Checks;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * DeepSeek 端点参数适配工具，根据已核验型号选择思考档位、历史回放策略和采样参数
 */
public final class DeepSeekParameters {

    private static final String PRO = "deepseek-v4-pro"; // V4 Pro 核验型号名
    private static final Set<String> FLASH =
            Set.of("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp"); // Flash 核验型号集合

    private DeepSeekParameters() {
    }

    /**
     * 计算与 DeepSeek 实际对齐的思考档位，未核验别名在自动档沿用服务端默认值
     */
    public static String effectiveEffort(String model, String requested) {
        return switch (requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT)) {
            case "off", "none", "disabled" -> "off";
            case "minimal", "low" -> "low";
            case "medium", "high", "xhigh" -> "high";
            case "max", "ultra" -> "max";
            default -> preserved(model) ? "high" : "";
        };
    }

    /**
     * 判断已核验型号在携带 tools 时是否需要完整回传全部历史推理内容
     */
    public static boolean preserved(String model) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        return PRO.equals(name) || FLASH.contains(name);
    }

    // 为 Chat Completions 请求注入 DeepSeek 思考参数；非流式场景移除多余的 stream_options
    public static void applyChat(Map<String, Object> body, String model, String effort, boolean streaming,
            boolean toolsDisabled) {
        apply(body, model, effort, false, toolsDisabled);
        if (!streaming) {
            body.remove("stream_options");
        }
    }

    // 为 Anthropic Messages 兼容端点注入 DeepSeek 思考参数，并剔除 DeepSeek 不认的 top_k
    public static void applyMessages(Map<String, Object> body, String model, String effort, boolean toolsDisabled) {
        apply(body, model, effort, true, toolsDisabled);
        body.remove("top_k");
    }

    // 按 DeepSeek 的要求写入思考和采样参数，开着思考时不能强制指定要调用哪个工具
    private static void apply(Map<String, Object> body, String model, String effort, boolean messages,
            boolean toolsDisabled) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        String actual = effectiveEffort(name, effort);
        boolean thinking = !actual.isEmpty() && !"off".equals(actual);

        // 校验工具选择与思考模式的兼容性
        if (!(body.get("tools") instanceof List<?> tools) || tools.isEmpty()) {
            body.remove("tool_choice");
        } else if (toolsDisabled) {
            body.put("tool_choice", messages ? Map.of("type", "none") : "none");
        } else if (thinking && body.get("tool_choice") != null) {
            // 强制调用不能静默放宽成 auto，否则可能执行其他工具
            Object choice = body.get("tool_choice");
            Object type = choice instanceof Map<?, ?> value ? value.get("type") : choice;
            Checks.isTrue("auto".equals(type) || "none".equals(type),
                    "DeepSeek 思考模式仅支持 auto 或 none，请先关闭思考再指定工具");
        }

        if (actual.isEmpty()) {
            return;
        }

        body.put("thinking", Map.of("type", thinking ? "enabled" : "disabled"));
        // Flash 仅思考模式支持 top_p，V4 Pro 则仅非思考模式支持
        if (thinking ? PRO.equals(name) : FLASH.contains(name)) {
            body.remove("top_p");
        }
        if (!thinking) return;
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
