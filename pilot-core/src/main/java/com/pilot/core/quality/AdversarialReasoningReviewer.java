package com.pilot.core.quality;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 异步对抗性审查 Agent（Devil's Advocate）：
 * 在复杂调试、架构决策与生产排查场景下，脱离主对话历史异步启动，
 * 仅接收「任务目标 + 主 Agent 推理结论摘要 + 客观工具结果」，专门排查相关性当因果、
 * 忽略反证、症状当根因、确认偏误与证据缺口，并以结构化“质疑”回传要求主 Agent 正面回应或修正。
 */
public final class AdversarialReasoningReviewer {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdversarialReasoningReviewer.class);
    private static final ExecutorService ASYNC_POOL =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("pilot-adversarial-review-", 0).factory());
    private static final String SYSTEM_PROMPT =
        PromptLibrary.classpathOnly().get("completion/adversarial-reasoning").strip();

    private static final int MAX_GOAL_CHARS = 1_200;
    private static final int MAX_REASONING_CHARS = 3_500;
    private static final int MAX_TOOL_ENTRIES = 16;
    private static final int MAX_SINGLE_TOOL_CHARS = 1_200;
    private static final int MAX_TOTAL_TOOL_CHARS = 10_000;
    private static final int MAX_CHALLENGES = 3;

    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern FENCED_JSON = Pattern.compile("(?is)```(?:json)?\\s*(\\{.*?\\})\\s*```");
    private static final Pattern COMPLEX_DIAGNOSTIC_SIGNAL =
        Pattern.compile("(排查|根因|定位|诊断|线上|生产|事故|故障|崩溃|死锁|内存泄漏|泄漏|性能瓶颈|慢查询|架构|方案设计|技术选型|重构方案|权衡|复盘|"
            + "debug|root\\s*cause|incident|outage|deadlock|memory\\s*leak|architecture|design\\s*decision|"
            + "trade[-\\s]?off|postmortem|troubleshoot|diagnos)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HIGH_STAKES_DECISION_SIGNAL = Pattern.compile(
        "(架构决策|技术选型|根因分析|故障复盘|生产事故|postmortem|architecture\\s*decision|root\\s*cause)", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPERIMENT_RISK =
        Pattern.compile("并发|竞态|死锁|幂等|双击|重复(提交|请求|消费)|协议|迁移|偶发|反复失败|跨模块|concurren|race condition|deadlock|idempoten"
            + "|double.click|duplicat|migrat|protocol|intermittent|cross.module", Pattern.CASE_INSENSITIVE);

    public enum Verdict {
        PASSED, CHALLENGE_REQUIRED, SKIPPED, FAILED
    }

    public record Challenge(String fallacy, String claim, String challenge, String requiredAction) {
    }

    /** 审查模型只能提出实验，实际执行情况由主循环从工具的结构化结果核对。 */
    public record Experiment(String requirement, String target, String trigger, String expected, String testCommand) {
        private static Experiment parse(JsonNode node) {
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

        public boolean appliesTo(String goal, Collection<String> changes, Collection<String> checks) {
            if (goal == null || !goal.contains(requirement) || VerificationCheck.isRoutineVcsTask(goal)) {
                return false;
            }
            boolean code = VerificationCheck.touchesVerifiableCode(changes);
            if (!changes.isEmpty() && !code) {
                return false;
            }
            return EXPERIMENT_RISK.matcher(goal).find()
                || checks.stream().filter(VerificationCheck::isFailing).limit(2).count() == 2 || (code && checks
                    .stream().noneMatch(line -> VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST));
        }

        public String guidance(Set<String> available) {
            StringBuilder out = new StringBuilder("【待复现反例】尚未证实问题，先用当前版本测试，不能仅凭猜测修改实现。\n");
            out.append("用户要求「").append(requirement).append("」。观察 ").append(target).append("，触发条件为 ").append(trigger)
                .append("，预期 ").append(expected).append("。\n");
            if (available.contains(ToolNames.SPAWN_AGENT)) {
                out.append("用户允许委派时，优先用 spawn_agent(agent=\"verifier\", mode=\"read\", background=false) 在当前工作区独立复测。")
                    .append("确需补测试且有授权时，用隔离 worktree 的 worker 并用 owned_paths 限定测试文件，合入后在主工作区复测。\n");
            }
            if (available.contains(ToolNames.RUN_COMMAND)) {
                out.append("也可用 run_command 在主工作区定向复测，如实标明主线执行。\n");
            }
            return out.append("候选测试 ").append(testCommand).append("。先核对命令、目标和权限，保留原始输出，尽量对照修复前、修复后与正常输入。")
                .append("禁止放宽断言。无法运行时说明缺口和原因。").toString();
        }
    }

    public record ReviewOutcome(Verdict verdict, List<Challenge> challenges, String formattedGuidance,
        String errorDetail, Experiment experiment) {
        public ReviewOutcome(Verdict verdict, List<Challenge> challenges, String formattedGuidance,
            String errorDetail) {
            this(verdict, challenges, formattedGuidance, errorDetail, null);
        }

        public static ReviewOutcome passed() {
            return new ReviewOutcome(Verdict.PASSED, List.of(), "", "");
        }

        public static ReviewOutcome skipped(String reason) {
            return new ReviewOutcome(Verdict.SKIPPED, List.of(), "", reason == null ? "" : reason);
        }

        public static ReviewOutcome failed(String error) {
            return new ReviewOutcome(Verdict.FAILED, List.of(), "", error == null ? "" : error);
        }
    }

    /** 剥离主对话历史后的纯净客观证据包。 */
    public record EvidencePacket(String goal, String reasoningSummary, List<String> toolResults,
        List<String> changedFiles, List<String> checks, String candidateContext) {
        public EvidencePacket(String goal, String reasoningSummary, List<String> toolResults, List<String> changedFiles,
            List<String> checks) {
            this(goal, reasoningSummary, toolResults, changedFiles, checks, "");
        }

        public EvidencePacket forBoost(Map<String, TextChange> changes, Set<String> available) {
            StringBuilder candidate = new StringBuilder();
            candidate.append("可用工具　").append(available.stream().sorted().toList()).append('\n');
            for (String path : changes.keySet().stream().sorted().toList()) {
                if (candidate.length() >= 4_000) {
                    break;
                }
                TextChange change = changes.get(path);
                String patch = UnifiedDiff.create(path, change.before(), change.after());
                candidate.append(clip(SecretScrubber.scrub(patch), 1_500)).append('\n');
            }
            return new EvidencePacket(goal, reasoningSummary, toolResults, changedFiles, checks,
                clip(candidate.toString(), 4_000));
        }
    }

    private final ModelClient modelClient;
    private final BooleanSupplier cancelled;

    public AdversarialReasoningReviewer(ModelClient modelClient, BooleanSupplier cancelled) {
        this.modelClient = Objects.requireNonNull(modelClient, "modelClient must not be null");
        this.cancelled = cancelled == null ? () -> false : cancelled;
    }

    /** 判断本轮任务是否属于复杂调试、架构决策或生产排查场景，避免对简单问答增加额外耗时。 */
    public static boolean shouldReview(String goal, int toolCalls, String candidateAnswer) {
        String text = candidateAnswer == null ? "" : candidateAnswer.strip();
        if (text.length() < 120) {
            return false;
        }
        String normalizedGoal = goal == null ? "" : goal.strip();
        if (VerificationCheck.isRoutineVcsTask(normalizedGoal)) {
            return false;
        }
        if (HIGH_STAKES_DECISION_SIGNAL.matcher(normalizedGoal).find() && text.length() >= 180) {
            return true;
        }
        if (COMPLEX_DIAGNOSTIC_SIGNAL.matcher(normalizedGoal).find() && toolCalls >= 2 && text.length() >= 160) {
            return true;
        }
        // 非排查/架构类的常规问答与轻调研避免误触发额外审查，仅在超长深度调研时兜底介入。
        return toolCalls >= 20 && text.length() >= 600;
    }

    /**
     * 从本轮消息中仅提取「任务目标 + 主 Agent 推理/结论摘要 + 客观工具调用与结果」，
     * 绝不把主对话历史或历史闲聊塞进审查 Agent 的上下文。
     */
    public static EvidencePacket buildPacket(String goal, String candidateAnswer, String reasoning,
        List<Message> runMessages, Collection<String> changedFiles, Collection<String> checks) {
        return buildPacket(goal, candidateAnswer, reasoning, runMessages, changedFiles, checks, "");
    }

    public static EvidencePacket buildPacket(String goal, String candidateAnswer, String reasoning,
        List<Message> runMessages, Collection<String> changedFiles, Collection<String> checks, String hypothesisNotes) {
        String cleanGoal = clip(goal, MAX_GOAL_CHARS);
        StringBuilder reasoningBuilder = new StringBuilder();
        if (reasoning != null && !reasoning.isBlank()) {
            reasoningBuilder.append("### 推理摘要\n").append(clip(reasoning.strip(), 1_400)).append("\n\n");
        }
        reasoningBuilder.append("### 待交付结论\n").append(clip(candidateAnswer, 2_100));

        List<String> toolResults = extractObjectiveToolResults(runMessages);
        List<String> files = changedFiles == null ? List.of() : List.copyOf(changedFiles);
        List<String> checkList = checks == null ? List.of() : List.copyOf(checks);
        String summary = clip(reasoningBuilder.toString().strip(), MAX_REASONING_CHARS);
        if (!hypothesisNotes.isBlank()) {
            summary += "\n\n### 待复核假设与纠偏\n" + clip(hypothesisNotes, 1_600);
        }
        return new EvidencePacket(cleanGoal, summary, toolResults, files, checkList);
    }

    /** 在独立虚拟线程上异步执行干净上下文对抗审查，失败或取消时安全降级（fail-open）。 */
    public CompletableFuture<ReviewOutcome> reviewAsync(EvidencePacket packet) {
        return reviewAsync(packet, null);
    }

    /** 允许调用方附带单次超时取消开关，超时后及时丢弃晚到响应，并透传当前会话/运行作用域用于遥测归因。 */
    public CompletableFuture<ReviewOutcome> reviewAsync(EvidencePacket packet, BooleanSupplier extraCancelled) {
        BooleanSupplier isCancelled =
            extraCancelled == null ? cancelled : () -> cancelled.getAsBoolean() || extraCancelled.getAsBoolean();
        if (packet == null || isCancelled.getAsBoolean()) {
            return CompletableFuture.completedFuture(ReviewOutcome.skipped("cancelled_or_empty"));
        }
        ModelRequestScope.State callerScope = ModelRequestScope.current();
        return CompletableFuture.supplyAsync(() -> review(packet, isCancelled, callerScope), ASYNC_POOL);
    }

    public ReviewOutcome review(EvidencePacket packet) {
        return review(packet, cancelled, ModelRequestScope.current());
    }

    private ReviewOutcome review(EvidencePacket packet, BooleanSupplier isCancelled,
        ModelRequestScope.State callerScope) {
        if (packet == null || isCancelled.getAsBoolean()) {
            return ReviewOutcome.skipped("cancelled_or_empty");
        }
        List<Message> cleanMessages = List.of(Message.system(SYSTEM_PROMPT), Message.user(renderPacket(packet)));
        String sessionId = callerScope == null ? "" : callerScope.sessionId();
        String runId = callerScope == null ? "" : callerScope.runId();
        String effort = resolveReviewerEffort(callerScope == null ? "" : callerScope.reasoningEffort());
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (isCancelled.getAsBoolean()) {
                return ReviewOutcome.skipped("cancelled");
            }
            try {
                ModelResponse response = ModelRequestScope.within("adversarial-review", null, false, sessionId, runId,
                    effort, () -> modelClient.chat(cleanMessages, List.of()));
                if (isCancelled.getAsBoolean()) {
                    return ReviewOutcome.skipped("cancelled");
                }
                return parseResponse(response == null ? "" : response.content());
            } catch (RuntimeException e) {
                lastError = e;
                if (attempt >= 1 || !isTransientReviewerFailure(e) || isCancelled.getAsBoolean()) {
                    break;
                }
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return ReviewOutcome.skipped("interrupted");
                }
            }
        }
        LOGGER.warn("对抗性审查 Agent 调用失败，已安全放行: {}", lastError == null ? "unknown" : lastError.getMessage());
        return ReviewOutcome.failed(lastError == null ? "unknown" : lastError.getMessage());
    }

    /** 审查模型只需要中等深度即可识别逻辑漏洞，避免继承 xhigh/max 后单次审查耗尽超时窗口。 */
    private static String resolveReviewerEffort(String callerEffort) {
        if (callerEffort == null || callerEffort.isBlank()) {
            return "";
        }
        String lower = callerEffort.strip().toLowerCase(Locale.ROOT);
        if ("high".equals(lower) || "xhigh".equals(lower) || "max".equals(lower)) {
            return "medium";
        }
        return lower;
    }

    private static boolean isTransientReviewerFailure(RuntimeException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client) {
                if (client.kind().retryable()) {
                    return true;
                }
                int status = client.statusCode();
                if (status == 408 || status == 429 || status >= 500) {
                    return true;
                }
            }
            if (cause instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    static String renderPacket(EvidencePacket packet) {
        StringBuilder out = new StringBuilder();
        out.append("<task_goal>\n").append(packet.goal().isBlank() ? "（无）" : packet.goal())
            .append("\n</task_goal>\n\n");
        if (!packet.candidateContext().isBlank()) {
            out.append("<boost_candidate>\n").append(packet.candidateContext()).append("\n</boost_candidate>\n\n");
        }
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
        out.append("\n<main_agent_reasoning_and_conclusion>\n").append(packet.reasoningSummary())
            .append("\n</main_agent_reasoning_and_conclusion>");
        return out.toString().strip();
    }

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
            List<Challenge> challenges = new ArrayList<>();
            JsonNode list = root.path("challenges");
            if (root.has("challenges") && !list.isArray()) {
                return ReviewOutcome.failed("invalid_challenges");
            }
            if (list.isArray()) {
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
                    challenges.add(new Challenge(item.path("fallacy").asString("逻辑漏洞").strip(),
                        item.path("claim").asString("").strip(), challengeText, action));
                }
            }
            if (("CHALLENGE_REQUIRED".equals(verdictText) || "CHALLENGE".equals(verdictText)
                || "REJECT".equals(verdictText) || "FAIL".equals(verdictText) || "FAILED".equals(verdictText))
                && !challenges.isEmpty()) {
                // 若附加的 experiment 字段不合规（如非测试命令或字段不完整），安全降级为纯逻辑质疑，绝不丢弃已识别的致命漏洞。
                Experiment experiment = Experiment.parse(root.path("experiment"));
                return new ReviewOutcome(Verdict.CHALLENGE_REQUIRED, List.copyOf(challenges),
                    formatGuidance(challenges), "", experiment);
            }
            if (("PASSED".equals(verdictText) || "PASS".equals(verdictText) || "OK".equals(verdictText)
                || "APPROVED".equals(verdictText)) && list.isEmpty() && !root.hasNonNull("experiment")) {
                return ReviewOutcome.passed();
            }
            return ReviewOutcome.failed("unknown_verdict: " + verdictText);
        } catch (RuntimeException e) {
            return ReviewOutcome.failed("parse_error: " + e.getMessage());
        }
    }

    private static String formatGuidance(List<Challenge> challenges) {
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
        out.append("\n请你在最终答复前先核查上述质疑：若质疑成立，立即调用工具补充验证并修正结论或代码；").append("若质疑不成立，请基于具体工具证据核实关键事实，禁止忽略真实漏洞直接复述错误结论。\n")
            .append("重要表达要求：用户看不到被拦截的上一版草稿，也看不到上述内部审查质疑。").append("你的最终答复必须是一份面向用户原始需求的完整、独立交付汇报（包含改动说明、验证命令与结果、未完成项），")
            .append("仅把已核实的关键证据自然融入对应章节；严禁以「三条都对上了证据」「逐条回应」「针对质疑」「上一版说错了」").append("等对未公开问题逐条答辩的形式开头或替代正式交付总结。");
        return out.toString().strip();
    }

    private static List<String> extractObjectiveToolResults(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        Map<String, ToolCall> callsById = new LinkedHashMap<>();
        for (Message msg : messages) {
            if ("assistant".equals(msg.role()) && msg.toolCalls() != null) {
                for (ToolCall call : msg.toolCalls()) {
                    if (call.callId() != null) {
                        callsById.put(call.callId(), call);
                    }
                }
            }
        }
        List<String> items = new ArrayList<>();
        int totalChars = 0;
        // 从最近的实测结果开始选取，避免早期探索占满预算、遗漏后续反例。
        for (Message msg : messages.reversed()) {
            if (!"tool".equals(msg.role())) {
                continue;
            }
            ToolCall call = callsById.get(msg.toolCallId());
            if (call == null || Set.of(ToolNames.RECORD_HYPOTHESIS, ToolNames.UPDATE_PLAN, ToolNames.SPAWN_AGENT,
                ToolNames.WAIT_AGENTS, ToolNames.RECORD_RESEARCH).contains(call.name())) {
                continue;
            }
            String toolHeader =
                call.name() + " [" + call.callId() + "] (" + Texts.oneLine(String.valueOf(call.args()), 160) + ")";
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

    private static String extractJsonObject(String raw) {
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        var fenced = FENCED_JSON.matcher(cleaned);
        if (fenced.find()) {
            return fenced.group(1).strip();
        }
        int start = cleaned.indexOf('{');
        while (start >= 0) {
            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            for (int i = start; i < cleaned.length(); i++) {
                char c = cleaned.charAt(i);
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
                } else if (!inString) {
                    if (c == '{') {
                        depth++;
                    } else if (c == '}' && --depth == 0) {
                        return cleaned.substring(start, i + 1);
                    }
                }
            }
            start = cleaned.indexOf('{', start + 1);
        }
        return null;
    }

    /** 工具输出保留头尾双向片段（优先保住尾部测试汇总、退出码与失败栈），避免只截头部导致审查模型误判。 */
    private static String clipHeadTail(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        if (trimmed.length() <= max) {
            return trimmed;
        }
        int head = Math.max(1, (max * 2) / 5);
        int tail = Math.max(1, max - head);
        int omitted = trimmed.length() - head - tail;
        if (omitted <= 0) {
            return trimmed;
        }
        return trimmed.substring(0, head).stripTrailing() + "\n…（中间省略 " + omitted + " 字符）…\n"
            + trimmed.substring(trimmed.length() - tail).stripLeading();
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "\n…（已截断）";
    }
}
