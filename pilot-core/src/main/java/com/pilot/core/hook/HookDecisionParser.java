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
        String trimmed = stdout.strip();
        String candidate = trimmed.startsWith("{") && trimmed.endsWith("}") ? trimmed : lastJsonLine(trimmed);
        if (candidate == null) {
            return Hooks.Decision.NONE;
        }
        try {
            JsonNode node = Jsons.readTree(candidate);
            if (node == null || !node.isObject()) {
                return Hooks.Decision.NONE;
            }
            JsonNode specific = node.path("hookSpecificOutput");
            String decision = Copies.firstNonBlank(node.path("decision").asString(""),
                    specific.path("permissionDecision").asString(""), node.path("permissionDecision").asString(""));
            if (node.has("continue") && !node.path("continue").asBoolean(true) && decision.isEmpty()) {
                decision = "block";
            }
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

    static String resolveDisplayText(Hooks.Decision decision, Hooks.CommandResult result, boolean vetoByExitCode) {
        if ((decision.blocks() || vetoByExitCode) && !decision.reason().isBlank()) {
            return decision.reason();
        }
        if (!decision.additionalContext().isBlank() && isPureJsonObject(result.rawStdout())) {
            return decision.additionalContext();
        }
        return result.output();
    }

    static void appendLine(StringBuilder out, String text) {
        if (out.length() > 0) {
            out.append('\n');
        }
        out.append(text);
    }

    static String clip(String value) {
        String trimmed = value.strip();
        return trimmed.length() <= MAX_OUTPUT_CHARS ? trimmed : trimmed.substring(0, MAX_OUTPUT_CHARS) + "\n…";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readUpdatedInput(JsonNode inputNode) {
        if (!inputNode.isObject()) return Map.of();
        Map<String, Object> converted = Jsons.mapper().convertValue(inputNode, Map.class);
        return converted == null || converted.isEmpty() ? Map.of() : Map.copyOf(converted);
    }

    private static boolean isPureJsonObject(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.strip();
        return trimmed.startsWith("{") && trimmed.endsWith("}");
    }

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
