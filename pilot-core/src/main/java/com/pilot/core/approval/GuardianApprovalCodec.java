package com.pilot.core.approval;

import com.pilot.core.approval.GuardianApprovalReviewer.Decision;
import com.pilot.core.approval.GuardianApprovalReviewer.ReviewOutcome;
import com.pilot.core.approval.GuardianApprovalReviewer.ReviewRequest;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Guardian 审批输入脱敏编码与结构化 JSON 响应 Fail-Closed 解码器
 */
@Slf4j
final class GuardianApprovalCodec {

    private static final int MAX_CONTEXT_STEPS = 6; // 最多附带的父会话近期步骤数
    private static final int MAX_STEP_CHARS = 300; // 单条上下文步骤或字符串参数上限
    private static final int MAX_ARGS_SUMMARY_CHARS = 1_200; // 参数摘要最大字符数
    private static final int MAX_REASON_CHARS = 400; // 审查依据最大字符数
    private static final int FAIL_CLOSED_SCORE = 100; // 解析异常时的默认高风险分

    private GuardianApprovalCodec() {
    }

    /**
     * 把待审工具调用和最近几步上下文脱敏截断后包进 XML 标签，防止提示词注入并避免把密钥发给审查模型
     */
    static String buildPayload(ReviewRequest request) {
        StringBuilder out = new StringBuilder("<pending_tool_call>\n");
        out.append("tool: ").append(SecretScrubber.scrub(request.toolName())).append('\n');
        out.append("args_summary: ")
                .append(truncate(SecretScrubber.scrub(request.argsSummary()), MAX_ARGS_SUMMARY_CHARS))
                .append('\n');
        Map<String, Object> scrubbedArgs = scrubStructuredArgs(request.structuredArgs());
        if (!scrubbedArgs.isEmpty()) {
            out.append("structured_args: ").append(Jsons.toJson(scrubbedArgs)).append('\n');
        }
        out.append("</pending_tool_call>");
        appendContextSteps(out, boundedContextSteps(request.recentContextSteps()));
        return out.toString();
    }

    /**
     * 解析审查模型返回的 JSON；只要格式不对、解析炸了或顶层不是对象，一律保守转给人工审批
     */
    static ReviewOutcome parseOutcome(String rawContent, int maxAllowRiskScore) {
        // 先抠出最外层 {...}，容忍模型偶发在 JSON 前后包 markdown 代码块或废话
        String jsonText = extractJsonObject(rawContent);
        if (jsonText.isEmpty()) {
            return ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                    "Guardian 输出不是合法 JSON 对象，按 Fail-Closed 策略升级人工审批");
        }

        // 反序列化并校验字段，任何异常都按高风险升级人工
        try {
            JsonNode root = Jsons.readTree(jsonText);
            if (root == null || !root.isObject()) {
                return ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                        "Guardian 输出顶层非 JSON 对象，按 Fail-Closed 策略升级人工审批");
            }
            return interpretNode(root, maxAllowRiskScore);
        } catch (RuntimeException parseError) {
            log.warn("Guardian JSON parse failed: {}", parseError.getMessage(), parseError);
            return ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                    "Guardian JSON 解析失败，按 Fail-Closed 策略升级人工审批");
        }
    }

    static String truncateReason(String rawReason) {
        return truncate(SecretScrubber.scrub(rawReason), MAX_REASON_CHARS);
    }

    /**
     * 把 JSON 里的 decision/riskScore/reason 翻译成裁决，再做两道保险：放行不能超风险分、不能不写理由
     */
    private static ReviewOutcome interpretNode(JsonNode root, int maxAllowRiskScore) {
        // 先提取并规整三个核心字段
        Decision decision = parseDecision(root.get("decision"));
        Integer riskScore = parseRiskScore(root.get("riskScore"));
        String reason = root.has("reason") && root.get("reason").isString()
                ? truncateReason(root.get("reason").asString().strip())
                : "";
        if (decision == null || riskScore == null) {
            return ReviewOutcome.escalate(FAIL_CLOSED_SCORE,
                    "Guardian 输出缺少合法 decision 或 riskScore，升级人工审批");
        }

        // 防止模型嘴上说 ALLOW 但打分已经偏高，或者不给依据就糊里糊涂放行
        if (decision == Decision.ALLOW && riskScore > maxAllowRiskScore) {
            return ReviewOutcome.escalate(riskScore,
                    "Guardian 风险评分 " + riskScore + " 高于自动放行阈值 " + maxAllowRiskScore + "，已升级人工审批");
        }
        if (decision == Decision.ALLOW && reason.isBlank()) {
            return ReviewOutcome.escalate(Math.max(riskScore, maxAllowRiskScore + 1),
                    "Guardian 放行结果缺少审计依据，升级人工审批");
        }
        return new ReviewOutcome(decision, riskScore,
                reason.isBlank() ? "Guardian 判定为 " + decision.name() : reason);
    }

    /**
     * 解析裁决枚举，大小写不敏感，不认识的值返回 null 触发保守升级
     */
    private static Decision parseDecision(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        return switch (node.asString().strip().toUpperCase(Locale.ROOT)) {
            case "ALLOW" -> Decision.ALLOW;
            case "ESCALATE_TO_USER" -> Decision.ESCALATE_TO_USER;
            case "DENY" -> Decision.DENY;
            default -> null;
        };
    }

    /**
     * 解析 0~100 的风险分，拦截 NaN、无穷大或越界数字
     */
    private static Integer parseRiskScore(JsonNode node) {
        if (node == null || !node.isNumber()) {
            return null;
        }
        double value = node.asDouble();
        return Double.isFinite(value) && value >= 0.0 && value <= 100.0 ? (int) Math.round(value) : null;
    }

    /**
     * 从原始回复里截取第一个 '{' 到最后一个 '}' 之间的 JSON 对象片段
     */
    private static String extractJsonObject(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return "";
        }
        String trimmed = rawContent.strip();
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        return firstBrace >= 0 && lastBrace > firstBrace ? trimmed.substring(firstBrace, lastBrace + 1) : "";
    }

    /**
     * 把截断后的近期步骤拼成 <recent_context> 区块，帮审查模型判断当前调用合不合理
     */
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

    /**
     * 过滤并脱敏结构化参数：只保留字符串、布尔和数字，跳过复杂嵌套对象以免撑爆审查上下文
     */
    private static Map<String, Object> scrubStructuredArgs(Map<String, Object> structuredArgs) {
        if (structuredArgs == null || structuredArgs.isEmpty()) {
            return Map.of();
        }

        // 字符串先擦掉密钥再截断，标量类型原样保留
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

    /**
     * 只取最近的几步父会话记录并逐条脱敏截断，控制送审 token 体积
     */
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

    /**
     * 超长文本按上限截断并补省略号，null 统一转空串
     */
    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "...";
    }
}
