package com.pilot.core.model;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智谱 GLM 端点参数适配工具，按模型代际决定可发送的思考档位和协议字段位置
 */
public final class GlmParameters {

    private static final Pattern MODEL_SUFFIX = Pattern.compile("(?:-\\d{6,8})?(?:\\[1m\\])?$"); // 日期快照与长上下文后缀

    private enum Series {
        UNKNOWN, GLM_45, GLM_46, GLM_47_TO_51, GLM_52, GLM_53_54
    }

    private GlmParameters() {
    }

    // 去掉厂商路由前缀、日期快照与 [1m] 长上下文后缀后，精确映射 GLM 代际枚举
    private static Series resolveSeries(String model) {
        String name = model == null ? "" : model.strip().toLowerCase(Locale.ROOT);
        String id = name.substring(name.lastIndexOf('/') + 1);
        // 路由前缀、日期快照和长上下文标记不改变代际，精确匹配避免把 5.10 当成 5.1
        return switch (MODEL_SUFFIX.matcher(id).replaceFirst("")) {
            case "glm-4.5", "glm-4.5-air", "glm-4.5-x", "glm-4.5-airx", "glm-4.5-flash" -> Series.GLM_45;
            case "glm-4.6" -> Series.GLM_46;
            case "glm-4.7", "glm-4.7-flash", "glm-4.7-flashx", "glm-5", "glm-5-turbo", "glm-5v-turbo", "glm-5.1",
                 "glm-5.1-highspeed" -> Series.GLM_47_TO_51;
            case "glm-5.2" -> Series.GLM_52;
            case "glm-5.3", "glm-5.3-flash", "glm-5.3-flashx", "glm-5.3-flashx-legal", "glm-5.4" -> Series.GLM_53_54;
            default -> Series.UNKNOWN;
        };
    }

    /**
     * 返回实际生效的思考档位，未知代际返回空字符串
     */
    public static String effectiveEffort(String model, String requested) {
        return resolveEffort(resolveSeries(model), requested);
    }

    /**
     * 返回互不等价且接口直接接受的思考档位列表
     */
    public static List<String> supportedEfforts(String model) {
        return switch (resolveSeries(model)) {
            case UNKNOWN -> List.of();
            case GLM_45, GLM_46, GLM_47_TO_51 -> List.of("off", "high");
            case GLM_52 -> List.of("off", "high", "max");
            case GLM_53_54 -> List.of("low", "high", "max");
        };
    }

    // 把用户请求的档位折算成对应 GLM 代际能接受的线上传输值（GLM-5.3/5.4 常开推理，关不掉则落 low）
    private static String resolveEffort(Series series, String requested) {
        String level = requested == null ? "" : requested.strip().toLowerCase(Locale.ROOT);
        boolean disabled = "off".equals(level) || "none".equals(level) || "disabled".equals(level);

        // 老代际只认开/关两档；5.2 支持关/高/满，5.3/5.4 强制常开最低落到 low
        return switch (series) {
            case UNKNOWN -> "";
            case GLM_45, GLM_46, GLM_47_TO_51 -> disabled ? "none" : "enabled";
            case GLM_52, GLM_53_54 -> {
                boolean forced = series == Series.GLM_53_54;
                if (disabled || "minimal".equals(level)) {
                    yield forced ? "low" : "none";
                }
                yield switch (level) {
                    case "low" -> forced ? "low" : "high";
                    case "medium", "high" -> "high";
                    default -> "max";
                };
            }
        };
    }

    /**
     * 判断该型号是否支持完整回传历史推理内容
     */
    public static boolean preserved(String model) {
        return supportsPreservedThinking(resolveSeries(model));
    }

    private static boolean supportsPreservedThinking(Series series) {
        return series == Series.GLM_47_TO_51 || series == Series.GLM_52 || series == Series.GLM_53_54;
    }

    /**
     * 为 Chat Completions 请求设置思考参数与工具流式增量开关
     */
    public static void applyChat(Map<String, Object> body, String model, String effort, boolean streaming,
            boolean toolsDisabled) {
        Series series = resolveSeries(model);
        if (toolsDisabled) {
            removeTools(body);
        } else if (streaming && series != Series.UNKNOWN && series != Series.GLM_45
                && body.get("tools") instanceof List<?> tools && tools.stream()
                .anyMatch(tool -> tool instanceof Map<?, ?> entry && "function".equals(entry.get("type")))) {
            body.put("tool_stream", true);
        }
        applyThinking(body, series, effort, true);
    }

    /**
     * 为 Messages 请求写入原生思考开关与输出力度字段
     */
    public static void applyMessages(Map<String, Object> body, String model, String effort, boolean toolsDisabled) {
        if (toolsDisabled) {
            removeTools(body);
        }
        applyThinking(body, resolveSeries(model), effort, false);
    }

    // 禁工具轮次直接把 tools/tool_choice/tool_stream 整组摘掉，防 GLM 忽略 tool_choice=none
    private static void removeTools(Map<String, Object> body) {
        // Chat 仅接受 auto，保留定义并发送 none 可能被兼容层忽略
        body.remove("tools");
        body.remove("tool_choice");
        body.remove("tool_stream");
    }

    // 按 Chat 与 Messages 协议差异写入 thinking（含 clear_thinking=false）与 effort 字段
    private static void applyThinking(Map<String, Object> body, Series series, String effort, boolean chat) {
        String level = resolveEffort(series, effort);
        if (level.isEmpty()) {
            return;
        }
        if ("none".equals(level)) {
            body.put("thinking", Map.of("type", "disabled"));
            return;
        }
        // 普通 API 与 Coding Plan 的默认清理策略不同，Chat 显式保留而 Messages 只接受开关
        body.put("thinking", chat && supportsPreservedThinking(series)
                ? Map.of("type", "enabled", "clear_thinking", false)
                : Map.of("type", "enabled"));
        if ("enabled".equals(level)) return;
        if (chat) {
            body.put("reasoning_effort", level);
        } else {
            body.put("output_config", Map.of("effort", level));
        }
    }
}
