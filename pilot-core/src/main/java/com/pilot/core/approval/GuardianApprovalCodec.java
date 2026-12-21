// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.approval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * Guardian 审批输入脱敏编码与结构化 JSON 响应 Fail-Closed 解码器。
 */
final class GuardianApprovalCodec {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardianApprovalCodec.class);
    private static final int MAX_CONTEXT_STEPS = 6;
    private static final int MAX_STEP_CHARS = 300;
    private static final int MAX_ARGS_SUMMARY_CHARS = 1_200;
    private static final int MAX_REASON_CHARS = 400;
    private static final int FAIL_CLOSED_SCORE = 100;

    private GuardianApprovalCodec() {
    }

    static String buildPayload(GuardianApprovalReviewer.ReviewRequest request) {
        StringBuilder out = new StringBuilder("<pending_tool_call>\n");
        out.append("tool: ").append(SecretScrubber.scrub(request.toolName())).append('\n');
        out.append("args_summary: ")
            .append(truncate(SecretScrubber.scrub(request.argsSummary()), MAX_ARGS_SUMMARY_CHARS)).append('\n');
        Map<String, Object> scrubbedArgs = scrubStructuredArgs(request.structuredArgs());
        if (!scrubbedArgs.isEmpty()) {
            out.append("structured_args: ").append(Jsons.toJson(scrubbedArgs)).append('\n');
        }
        out.append("</pending_tool_call>");
        appendContextSteps(out, boundedContextSteps(request.recentContextSteps()));
        return out.toString();
    }

    static GuardianApprovalReviewer.ReviewOutcome parseOutcome(String rawContent, int maxAllowRiskScore) {
        String jsonText = extractJsonObject(rawContent);
        if (jsonText.isEmpty()) {
            return GuardianApprovalReviewer.ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                "Guardian 输出不是合法 JSON 对象，按 Fail-Closed 策略升级人工审批");
        }
        try {
            JsonNode root = Jsons.readTree(jsonText);
            if (root == null || !root.isObject()) {
                return GuardianApprovalReviewer.ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                    "Guardian 输出顶层非 JSON 对象，按 Fail-Closed 策略升级人工审批");
            }
            return interpretNode(root, maxAllowRiskScore);
        } catch (RuntimeException parseError) {
            LOGGER.warn("Guardian JSON parse failed: {}", parseError.getMessage(), parseError);
            return GuardianApprovalReviewer.ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                "Guardian JSON 解析失败，按 Fail-Closed 策略升级人工审批");
        }
    }

    static String truncateReason(String rawReason) {
        return truncate(SecretScrubber.scrub(rawReason), MAX_REASON_CHARS);
    }

    private static GuardianApprovalReviewer.ReviewOutcome interpretNode(JsonNode root, int maxAllowRiskScore) {
        GuardianApprovalReviewer.Decision decision = parseDecision(root.get("decision"));
        Integer riskScore = parseRiskScore(root.get("riskScore"));
        String reason = root.has("reason") && root.get("reason").isString()
            ? truncateReason(root.get("reason").asString().strip()) : "";
        if (decision == null || riskScore == null) {
            return GuardianApprovalReviewer.ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                "Guardian 输出缺少合法 decision 或 riskScore，升级人工审批");
        }
        if (decision == GuardianApprovalReviewer.Decision.ALLOW && riskScore > maxAllowRiskScore) {
            return GuardianApprovalReviewer.ReviewOutcome.escalate(riskScore,
                "Guardian 风险评分 " + riskScore + " 高于自动放行阈值 " + maxAllowRiskScore + "，已升级人工审批");
        }
        if (decision == GuardianApprovalReviewer.Decision.ALLOW && reason.isBlank()) {
            return GuardianApprovalReviewer.ReviewOutcome.escalate(Math.max(riskScore, maxAllowRiskScore + 1),
                "Guardian 放行结果缺少审计依据，升级人工审批");
        }
        return new GuardianApprovalReviewer.ReviewOutcome(decision, riskScore,
            reason.isBlank() ? "Guardian 判定为 " + decision.name() : reason);
    }

    private static GuardianApprovalReviewer.Decision parseDecision(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        return switch (node.asString().strip().toUpperCase(Locale.ROOT)) {
            case "ALLOW" -> GuardianApprovalReviewer.Decision.ALLOW;
            case "ESCALATE_TO_USER" -> GuardianApprovalReviewer.Decision.ESCALATE_TO_USER;
            case "DENY" -> GuardianApprovalReviewer.Decision.DENY;
            default -> null;
        };
    }

    private static Integer parseRiskScore(JsonNode node) {
        if (node == null || !node.isNumber()) {
            return null;
        }
        double value = node.asDouble();
        return Double.isFinite(value) && value >= 0.0 && value <= 100.0 ? (int)Math.round(value) : null;
    }

    private static String extractJsonObject(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return "";
        }
        String trimmed = rawContent.strip();
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        return firstBrace >= 0 && lastBrace > firstBrace ? trimmed.substring(firstBrace, lastBrace + 1) : "";
    }

    private static void appendContextSteps(StringBuilder out, List<String> steps) {
        if (steps.isEmpty()) {
            return;
        }
        out.append("\n\n<recent_context>\n");
        for (String step : steps) {
            out.append("- ").append(step).append('\n');
        }
        out.append("</recent_context>");
    }

    private static Map<String, Object> scrubStructuredArgs(Map<String, Object> structuredArgs) {
        if (structuredArgs == null || structuredArgs.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> scrubbed = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : structuredArgs.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof String text) {
                scrubbed.put(entry.getKey(), truncate(SecretScrubber.scrub(text), MAX_STEP_CHARS));
            } else if (value instanceof Boolean || value instanceof Number) {
                scrubbed.put(entry.getKey(), value);
            }
        }
        return scrubbed;
    }

    private static List<String> boundedContextSteps(List<String> rawSteps) {
        if (rawSteps == null || rawSteps.isEmpty()) {
            return List.of();
        }
        int start = Math.max(0, rawSteps.size() - MAX_CONTEXT_STEPS);
        List<String> result = new ArrayList<>(rawSteps.size() - start);
        for (int i = start; i < rawSteps.size(); i++) {
            String item = rawSteps.get(i);
            if (item != null && !item.isBlank()) {
                result.add(truncate(SecretScrubber.scrub(item.strip()), MAX_STEP_CHARS));
            }
        }
        return result;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "...";
    }
}
