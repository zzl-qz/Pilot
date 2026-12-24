package com.pilot.core.hook;

import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * 钩子标准输出协议解析与文本汇总辅助（兼容 Claude Code 与 Pilot JSON 决策协议）
 */
final class HookDecisionParser {

    private static final int MAX_OUTPUT_CHARS = 8_000; // 单次钩子回注文本上限，防止撑爆模型上下文

    private HookDecisionParser() {
    }

    /**
     * 解析钩子标准输出中的结构化 JSON 决策（整段 JSON 对象或末尾一行 JSON 对象）
     */
    @SuppressWarnings("unchecked")
    static Hooks.Decision parse(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return Hooks.Decision.NONE;
        }

        // 先尝试把整段当 JSON 对象；若前面夹杂了普通日志，就退回去捞末尾那一行 JSON
        String trimmed = stdout.strip();
        String candidate = trimmed.startsWith("{") && trimmed.endsWith("}") ? trimmed : lastJsonLine(trimmed);
        if (candidate == null) {
            return Hooks.Decision.NONE;
        }

        // 兼容 Pilot 顶层字段和 Claude Code 的 hookSpecificOutput 嵌套字段，解析失败当普通文本忽略
        try {
            JsonNode node = Jsons.readTree(candidate);
            if (node == null || !node.isObject()) {
                return Hooks.Decision.NONE;
            }
            JsonNode specific = node.path("hookSpecificOutput");
            String decision = Copies.firstNonBlank(node.path("decision").asString(""),
                    specific.path("permissionDecision").asString(""), node.path("permissionDecision").asString(""));
            // 钩子只回了 continue=false 且没写 decision 时，等价按 block 阻断处理
            if (node.has("continue") && !node.path("continue").asBoolean(true) && decision.isEmpty()) {
                decision = "block";
            }

            // 依次抽出阻断原因、附加注入上下文和改写后的工具入参
            String reason = Copies.firstNonBlank(node.path("reason").asString(""),
                    specific.path("permissionDecisionReason").asString(""), node.path("systemMessage").asString(""));
            String additionalContext = Copies.firstNonBlank(node.path("additionalContext").asString(""),
                    specific.path("additionalContext").asString(""));
            JsonNode inputNode = node.has("updatedInput") ? node.path("updatedInput") : specific.path("updatedInput");
            Map<String, Object> updatedInput = readUpdatedInput(inputNode);
            if (decision.isEmpty() && reason.isEmpty() && additionalContext.isEmpty() && updatedInput.isEmpty()) {
                return Hooks.Decision.NONE;
            }
            return new Hooks.Decision(decision, reason, additionalContext, updatedInput);
        } catch (RuntimeException ignored) {
            return Hooks.Decision.NONE;
        }
    }

    /**
     * 决定最终展示给模型的文本：阻断优先报原因，纯 JSON 决策优先展示 additionalContext，否则原样输出
     */
    static String resolveDisplayText(Hooks.Decision decision, Hooks.CommandResult result, boolean vetoByExitCode) {
        if ((decision.blocks() || vetoByExitCode) && !decision.reason().isBlank()) {
            return decision.reason();
        }
        if (!decision.additionalContext().isBlank() && isPureJsonObject(result.rawStdout())) {
            return decision.additionalContext();
        }
        return result.output();
    }

    /**
     * 按行拼接多条钩子输出，首行前不加多余换行
     */
    static void appendLine(StringBuilder out, String text) {
        if (out.length() > 0) {
            out.append('\n');
        }
        out.append(text);
    }

    /**
     * 对超长钩子输出做硬截断，避免撑爆后续模型上下文
     */
    static String clip(String value) {
        String trimmed = value.strip();
        return trimmed.length() <= MAX_OUTPUT_CHARS ? trimmed : trimmed.substring(0, MAX_OUTPUT_CHARS) + "\n…";
    }

    /**
     * 将 JSON 里的 updatedInput 节点转成不可变 Map，非对象或空对象直接返回空 Map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readUpdatedInput(JsonNode inputNode) {
        if (!inputNode.isObject()) return Map.of();
        Map<String, Object> converted = Jsons.mapper().convertValue(inputNode, Map.class);
        return converted == null || converted.isEmpty() ? Map.of() : Map.copyOf(converted);
    }

    /**
     * 判断钩子原始输出是不是一个完整的纯 JSON 对象（不含多余前缀日志）
     */
    private static boolean isPureJsonObject(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.strip();
        return trimmed.startsWith("{") && trimmed.endsWith("}");
    }

    /**
     * 从多行输出末尾往前找最后一条形如 {...} 的 JSON 行
     */
    private static String lastJsonLine(String text) {
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (line.startsWith("{") && line.endsWith("}")) {
                return line;
            }
        }
        return null;
    }
}
