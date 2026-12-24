package com.pilot.core.quality;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.AdversarialReasoningReviewer.Challenge;
import com.pilot.core.quality.AdversarialReasoningReviewer.EvidencePacket;
import com.pilot.core.quality.AdversarialReasoningReviewer.Experiment;
import com.pilot.core.quality.AdversarialReasoningReviewer.ReviewOutcome;
import com.pilot.core.quality.AdversarialReasoningReviewer.Verdict;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.wire.Jsons;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 对抗性推理审查的证据包装配、消息渲染与 JSON 质疑响应解析工具
 */
final class AdversarialReviewCodec {

    private static final int MAX_GOAL_CHARS = 1_200; // 任务目标截断上限
    private static final int MAX_REASONING_CHARS = 3_500; // 推理与结论摘要截断上限
    private static final int MAX_TOOL_ENTRIES = 16; // 证据包最多保留的工具输出条数
    private static final int MAX_SINGLE_TOOL_CHARS = 1_200; // 单条工具输出截断上限
    private static final int MAX_TOTAL_TOOL_CHARS = 10_000; // 工具输出总字符预算
    private static final int MAX_CHALLENGES = 3; // 单次审查最多保留的质疑条数
    private static final Set<String> NON_OBJECTIVE_TOOLS = Set.of(
            ToolNames.RECORD_HYPOTHESIS, ToolNames.UPDATE_PLAN, ToolNames.SPAWN_AGENT,
            ToolNames.WAIT_AGENTS, ToolNames.RECORD_RESEARCH); // 非客观观测类元工具
    private static final Set<String> CHALLENGE_VERDICTS = Set.of(
            "CHALLENGE_REQUIRED", "CHALLENGE", "REJECT", "FAIL", "FAILED"); // 质疑拦截结论词
    private static final Set<String> PASS_VERDICTS = Set.of(
            "PASSED", "PASS", "OK", "APPROVED"); // 放行结论词
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>"); // 思考块标签模式
    private static final Pattern FENCED_JSON = Pattern.compile("(?is)```(?:json)?\\s*(\\{.*?\\})\\s*```"); // Markdown JSON 代码块

    private AdversarialReviewCodec() {
    }

    /**
     * 从本轮消息中仅提取任务目标、推理结论摘要与客观工具输出，隔离主对话历史
     */
    static EvidencePacket buildPacket(String goal, String candidateAnswer, String reasoning,
            List<Message> runMessages, Collection<String> changedFiles, Collection<String> checks,
            String hypothesisNotes) {
        // 先截断任务目标，再拼装主 Agent 的推理过程与待交付结论
        String cleanGoal = clip(goal, MAX_GOAL_CHARS);
        StringBuilder reasoningBuilder = new StringBuilder();
        if (reasoning != null && !reasoning.isBlank()) {
            reasoningBuilder.append("### 推理摘要\n").append(clip(reasoning.strip(), 1_400)).append("\n\n");
        }
        reasoningBuilder.append("### 待交付结论\n").append(clip(candidateAnswer, 2_100));

        // 单独抽取客观工具输出，再附加上待复核假设笔记，形成干净的独立审查输入
        List<String> toolResults = extractObjectiveToolResults(runMessages);
        List<String> files = changedFiles == null ? List.of() : List.copyOf(changedFiles);
        List<String> checkList = checks == null ? List.of() : List.copyOf(checks);
        String summary = clip(reasoningBuilder.toString().strip(), MAX_REASONING_CHARS);
        if (hypothesisNotes != null && !hypothesisNotes.isBlank()) {
            summary += "\n\n### 待复核假设与纠偏\n" + clip(hypothesisNotes, 1_600);
        }
        return new EvidencePacket(cleanGoal, summary, toolResults, files, checkList);
    }

    /** 把证据包渲染成带 XML 标签分隔的结构化用户消息，方便审查模型区分客观证据与主观结论 */
    static String renderPacket(EvidencePacket packet) {
        // 先放任务目标和可选的代码 diff 候选上下文
        StringBuilder out = new StringBuilder();
        out.append("<task_goal>\n").append(packet.goal().isBlank() ? "（无）" : packet.goal())
                .append("\n</task_goal>\n\n");
        if (!packet.candidateContext().isBlank()) {
            out.append("<boost_candidate>\n").append(packet.candidateContext()).append("\n</boost_candidate>\n\n");
        }

        // 中间放客观工具输出、变更文件清单和验证检查记录
        out.append("<objective_tool_results>\n");
        if (packet.toolResults().isEmpty()) {
            out.append("（本轮未产生工具输出）\n");
        } else {
            for (String item : packet.toolResults()) {
                out.append(item).append("\n---\n");
            }
        }
        out.append("</objective_tool_results>\n");
        if (!packet.changedFiles().isEmpty()) {
            out.append("\n<changed_files>\n").append(String.join("\n", packet.changedFiles()))
                    .append("\n</changed_files>\n");
        }
        if (!packet.checks().isEmpty()) {
            out.append("\n<verification_checks>\n").append(String.join("\n", packet.checks()))
                    .append("\n</verification_checks>\n");
        }

        // 主 Agent 的主观推理和结论放最后，让审查模型先看证据再审结论
        out.append("\n<main_agent_reasoning_and_conclusion>\n").append(packet.reasoningSummary())
                .append("\n</main_agent_reasoning_and_conclusion>");
        return out.toString().strip();
    }

    /** 解析审查模型返回的 JSON 结论，严格校验 verdict 与 challenges，不合法时返回 FAILED 而不是误放行 */
    static ReviewOutcome parseResponse(String rawContent) {
        if (rawContent == null || rawContent.isBlank()) {
            return ReviewOutcome.failed("empty_response");
        }
        String candidate = extractJsonObject(rawContent);
        if (candidate == null) {
            return ReviewOutcome.failed("non_json_response");
        }
        try {
            JsonNode root = Jsons.readTree(candidate);
            if (root == null || !root.isObject()) {
                return ReviewOutcome.failed("invalid_json_object");
            }
            String verdictText = root.path("verdict").asString("").strip().toUpperCase(Locale.ROOT);
            JsonNode list = root.path("challenges");
            if (root.has("challenges") && !list.isArray()) {
                return ReviewOutcome.failed("invalid_challenges");
            }
            List<Challenge> challenges = parseChallenges(list);
            if (CHALLENGE_VERDICTS.contains(verdictText) && !challenges.isEmpty()) {
                // 若附加的 experiment 字段不合规，安全降级为纯逻辑质疑，绝不丢弃已识别的致命漏洞
                Experiment experiment = parseExperiment(root.path("experiment"));
                return new ReviewOutcome(Verdict.CHALLENGE_REQUIRED, List.copyOf(challenges),
                        formatGuidance(challenges), "", experiment);
            }
            if (PASS_VERDICTS.contains(verdictText) && list.isEmpty() && !root.hasNonNull("experiment")) {
                return ReviewOutcome.passed();
            }
            return ReviewOutcome.failed("unknown_verdict: " + verdictText);
        } catch (RuntimeException e) {
            return ReviewOutcome.failed("parse_error: " + e.getMessage());
        }
    }

    /** 按上限单向截断文本，超出时在末尾标明已截断 */
    static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "\n…（已截断）";
    }

    /** 从 JSON 数组里提取最多 3 条有效质疑项，兼容下划线和驼峰两种 requiredAction 字段名 */
    private static List<Challenge> parseChallenges(JsonNode list) {
        List<Challenge> challenges = new ArrayList<>();
        if (!list.isArray()) {
            return challenges;
        }

        // 跳过空质疑并把缺失的动作文案兜底成通用核查要求，最多保留 MAX_CHALLENGES 条防提示词刷屏
        for (JsonNode item : list) {
            if (challenges.size() >= MAX_CHALLENGES) {
                break;
            }
            String challengeText = item.path("challenge").asString("").strip();
            if (challengeText.isEmpty()) {
                continue;
            }
            String action = item.path("required_action").asString("").strip();
            if (action.isEmpty()) {
                action = item.path("requiredAction").asString("请补充客观证据验证或修正原结论").strip();
            }
            challenges.add(new Challenge(
                    item.path("fallacy").asString("逻辑漏洞").strip(),
                    item.path("claim").asString("").strip(),
                    challengeText,
                    action));
        }
        return challenges;
    }

    /** 解析可选的反例复现实验字段；命令超长、含密钥特征或不是合法测试命令时直接丢弃 */
    private static Experiment parseExperiment(JsonNode node) {
        String requirement = node.path("requirement").asString("").strip();
        String target = node.path("target").asString("").strip();
        String trigger = node.path("trigger").asString("").strip();
        String expected = node.path("expected").asString("").strip();
        String command = node.path("test_command").asString("").strip();
        if (requirement.isBlank() || target.isBlank() || trigger.isBlank() || expected.isBlank()
                || command.length() > 240 || command.contains("…") || SecretScrubber.containsSecretPattern(command)
                || VerificationCheck.classifyCommand(command) != VerificationCheck.Kind.TEST) {
            return null;
        }
        return new Experiment(requirement, target, trigger, expected, command);
    }

    /** 把结构化质疑列表渲染成回灌给主 Agent 的纠偏提示，同时严禁主 Agent 对用户暴露内部审查过程 */
    private static String formatGuidance(List<Challenge> challenges) {
        // 先逐条列出漏洞类型、原主张、质疑点和必须执行的核查动作
        StringBuilder out = new StringBuilder();
        out.append("【对抗性审查质疑】独立审查 Agent 审核了你的推理摘要与客观工具结果，发现以下逻辑或证据漏洞：\n");
        for (int i = 0; i < challenges.size(); i++) {
            Challenge item = challenges.get(i);
            out.append(i + 1).append(". [").append(item.fallacy()).append("] ");
            if (!item.claim().isEmpty()) {
                out.append("针对「").append(Texts.oneLine(item.claim(), 120)).append("」：");
            }
            out.append(item.challenge()).append("\n   → 必须动作：").append(item.requiredAction()).append('\n');
        }

        // 再强调表达边界：用户看不到审查质疑，最终答复必须是一份面向原始需求的完整独立汇报
        out.append("\n请你在最终答复前先核查上述质疑：若质疑成立，立即调用工具补充验证并修正结论或代码；")
                .append("若质疑不成立，请基于具体工具证据核实关键事实，禁止忽略真实漏洞直接复述错误结论。\n")
                .append("重要表达要求：用户看不到被拦截的上一版草稿，也看不到上述内部审查质疑。")
                .append("你的最终答复必须是一份面向用户原始需求的完整、独立交付汇报（包含改动说明、验证命令与结果、未完成项），")
                .append("仅把已核实的关键证据自然融入对应章节；严禁以「三条都对上了证据」「逐条回应」「针对质疑」「上一版说错了」")
                .append("等对未公开问题逐条答辩的形式开头或替代正式交付总结。");
        return out.toString().strip();
    }

    /** 倒序抽取本轮客观工具输出（跳过规划/派发等元工具），预算内尽量保住最近实测结果 */
    private static List<String> extractObjectiveToolResults(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        Map<String, ToolCall> callsById = new LinkedHashMap<>();
        for (Message msg : messages) {
            indexToolCalls(msg, callsById);
        }
        List<String> items = new ArrayList<>();
        int totalChars = 0;
        // 从最近的实测结果开始选取，避免早期探索占满预算、遗漏后续反例
        for (Message msg : messages.reversed()) {
            if (!"tool".equals(msg.role())) {
                continue;
            }
            ToolCall call = callsById.get(msg.toolCallId());
            if (call == null || NON_OBJECTIVE_TOOLS.contains(call.name())) {
                continue;
            }
            String toolHeader = call.name() + " [" + call.callId() + "] ("
                    + Texts.oneLine(String.valueOf(call.args()), 160) + ")";
            String body = clipHeadTail(msg.content(), MAX_SINGLE_TOOL_CHARS);
            String entry = toolHeader + "\n" + body;
            if (totalChars + entry.length() > MAX_TOTAL_TOOL_CHARS || items.size() >= MAX_TOOL_ENTRIES) {
                break;
            }
            items.add(entry);
            totalChars += entry.length();
        }
        return List.copyOf(items.reversed());
    }

    /** 为 assistant 消息里的工具调用建立 callId 索引，方便后续反查工具名与入参 */
    private static void indexToolCalls(Message msg, Map<String, ToolCall> callsById) {
        if (!"assistant".equals(msg.role()) || msg.toolCalls() == null) return;
        for (ToolCall call : msg.toolCalls()) {
            if (call.callId() != null) callsById.put(call.callId(), call);
        }
    }

    /** 剥掉思考块后优先提取 Markdown 代码块里的 JSON，没包代码块就退回括号配平扫描 */
    private static String extractJsonObject(String raw) {
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        Matcher fenced = FENCED_JSON.matcher(cleaned);
        if (fenced.find()) return fenced.group(1).strip();
        int start = cleaned.indexOf('{');
        while (start >= 0) {
            int end = findBalancedJsonEnd(cleaned, start);
            if (end >= 0) return cleaned.substring(start, end + 1);
            start = cleaned.indexOf('{', start + 1);
        }
        return null;
    }

    /** 从指定左花括号开始扫描配平的右花括号位置，跳过字符串字面量里的转义和括号 */
    private static int findBalancedJsonEnd(String text, int start) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        // 逐字符维护字符串状态与花括号嵌套深度，直到最外层对象闭合
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && inString) {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            if (inString) continue;
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i;
        }
        return -1;
    }

    /**
     * 工具输出保留头尾双向片段（优先保住尾部测试汇总、退出码与失败栈），避免只截头部导致审查误判
     */
    private static String clipHeadTail(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        if (trimmed.length() <= max) {
            return trimmed;
        }

        // 前 2/5 留给头部命令上下文，后 3/5 留给尾部失败堆栈和退出汇总
        int head = Math.max(1, (max * 2) / 5);
        int tail = Math.max(1, max - head);
        int omitted = trimmed.length() - head - tail;
        if (omitted <= 0) {
            return trimmed;
        }
        return trimmed.substring(0, head).stripTrailing() + "\n…（中间省略 " + omitted + " 字符）…\n"
                + trimmed.substring(trimmed.length() - tail).stripLeading();
    }
}
