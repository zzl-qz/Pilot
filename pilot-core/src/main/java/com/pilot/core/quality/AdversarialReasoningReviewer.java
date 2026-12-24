package com.pilot.core.quality;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.multi.UnifiedDiff;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 异步对抗性审查 Agent（Devil's Advocate）：
 * 在复杂调试、架构决策与生产排查场景下脱离主对话历史异步运行，
 * 仅基于任务目标、主 Agent 推理摘要与客观工具输出核查逻辑漏洞与反证缺口
 */
@Slf4j
public class AdversarialReasoningReviewer {

    private static final ExecutorService ASYNC_POOL = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("pilot-adversarial-review-", 0).factory()); // 独立虚拟线程审查池
    private static final String SYSTEM_PROMPT =
            PromptLibrary.classpathOnly().get("completion/adversarial-reasoning").strip(); // 对抗性审查系统提示词
    private static final Pattern COMPLEX_DIAGNOSTIC_SIGNAL = Pattern.compile(
            "(排查|根因|定位|诊断|线上|生产|事故|故障|崩溃|死锁|内存泄漏|泄漏|性能瓶颈|慢查询|架构|方案设计|技术选型|重构方案|权衡|复盘|"
                    + "debug|root\\s*cause|incident|outage|deadlock|memory\\s*leak|architecture|design\\s*decision|"
                    + "trade[-\\s]?off|postmortem|troubleshoot|diagnos)", Pattern.CASE_INSENSITIVE); // 复杂排障与设计目标信号
    private static final Pattern HIGH_STAKES_DECISION_SIGNAL = Pattern.compile(
            "(架构决策|技术选型|根因分析|故障复盘|生产事故|postmortem|architecture\\s*decision|root\\s*cause)",
            Pattern.CASE_INSENSITIVE); // 高风险架构/事故决策信号
    private static final Pattern EXPERIMENT_RISK = Pattern.compile(
            "并发|竞态|死锁|幂等|双击|重复(提交|请求|消费)|协议|迁移|偶发|反复失败|跨模块|concurren|race condition|deadlock|idempoten"
                    + "|double.click|duplicat|migrat|protocol|intermittent|cross.module", Pattern.CASE_INSENSITIVE); // 需复现反例的高风险场景

    public enum Verdict {
        PASSED, CHALLENGE_REQUIRED, SKIPPED, FAILED
    }

    public record Challenge(String fallacy, String claim, String challenge, String requiredAction) {
    }

    /** 审查模型只能提出实验，实际执行情况由主循环从工具的结构化结果核对 */
    public record Experiment(String requirement, String target, String trigger, String expected, String testCommand) {

        /** 判断这条反例实验是否适用于当前任务与改动，避免在纯文档或例行 git 任务里误触发 */
        public boolean appliesTo(String goal, Collection<String> changes, Collection<String> checks) {
            if (goal == null || !goal.contains(requirement) || VerificationCheck.isRoutineVcsTask(goal)) {
                return false;
            }
            boolean code = VerificationCheck.touchesVerifiableCode(changes);
            if (!changes.isEmpty() && !code) {
                return false;
            }
            return EXPERIMENT_RISK.matcher(goal).find()
                    || checks.stream().filter(VerificationCheck::isFailing).limit(2).count() == 2
                    || (code && checks.stream()
                            .noneMatch(line -> VerificationCheck.passingKind(line) == VerificationCheck.Kind.TEST));
        }

        /** 拼出给主 Agent 的反例复现指引，按当前可用工具提示优先走独立复测还是主线定向命令 */
        public String guidance(Set<String> available) {
            // 先写清楚待复现的用户诉求、观察目标、触发条件和预期行为
            StringBuilder out = new StringBuilder("【待复现反例】尚未证实问题，先用当前版本测试，不能仅凭猜测修改实现。\n");
            out.append("用户要求「").append(requirement).append("」。观察 ").append(target)
                    .append("，触发条件为 ").append(trigger).append("，预期 ").append(expected).append("。\n");

            // 根据手头能用的工具给执行路径建议：能派 verifier 就隔离复测，否则用 run_command 定向跑
            if (available.contains(ToolNames.SPAWN_AGENT)) {
                out.append("用户允许委派时，优先用 spawn_agent(agent=\"verifier\", mode=\"read\", background=false) 在当前工作区独立复测。")
                        .append("确需补测试且有授权时，用隔离 worktree 的 worker 并用 owned_paths 限定测试文件，合入后在主工作区复测。\n");
            }
            if (available.contains(ToolNames.RUN_COMMAND)) {
                out.append("也可用 run_command 在主工作区定向复测，如实标明主线执行。\n");
            }

            // 末尾把候选测试命令和“禁止放宽断言”的红线交代清楚
            return out.append("候选测试 ").append(testCommand)
                    .append("。先核对命令、目标和权限，保留原始输出，尽量对照修复前、修复后与正常输入。")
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

    /** 剥离主对话历史后的纯净客观证据包 */
    public record EvidencePacket(String goal, String reasoningSummary, List<String> toolResults,
            List<String> changedFiles, List<String> checks, String candidateContext) {

        public EvidencePacket(String goal, String reasoningSummary, List<String> toolResults,
                List<String> changedFiles, List<String> checks) {
            this(goal, reasoningSummary, toolResults, changedFiles, checks, "");
        }

        /** 补充可用工具与脱敏后的候选代码 diff，供需要提出复现实验的增强审查使用 */
        public EvidencePacket forBoost(Map<String, TextChange> changes, Set<String> available) {
            StringBuilder candidate = new StringBuilder();
            candidate.append("可用工具　").append(available.stream().sorted().toList()).append('\n');
            for (String path : changes.keySet().stream().sorted().toList()) {
                if (candidate.length() >= 4_000) {
                    break;
                }
                TextChange change = changes.get(path);
                String patch = UnifiedDiff.create(path, change.before(), change.after());
                candidate.append(AdversarialReviewCodec.clip(SecretScrubber.scrub(patch), 1_500)).append('\n');
            }
            return new EvidencePacket(goal, reasoningSummary, toolResults, changedFiles, checks,
                    AdversarialReviewCodec.clip(candidate.toString(), 4_000));
        }
    }

    private final ModelClient modelClient; // 审查调用模型客户端
    private final BooleanSupplier cancelled; // 外部取消信号查询函数

    /** 创建异步对抗审查器，取消查询为空时默认永不取消 */
    public AdversarialReasoningReviewer(ModelClient modelClient, BooleanSupplier cancelled) {
        this.modelClient = Checks.isNotNull(modelClient, "模型客户端不能为空");
        this.cancelled = cancelled == null ? () -> false : cancelled;
    }

    /**
     * 判断本轮任务是否属于复杂调试、架构决策或生产排查场景，避免对简单问答增加额外耗时
     */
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
        // 非排查/架构类的常规问答与轻调研避免误触发额外审查，仅在超长深度调研时兜底介入
        return toolCalls >= 20 && text.length() >= 600;
    }

    /**
     * 从本轮消息中仅提取任务目标、推理结论摘要与客观工具输出，绝不混入主对话历史
     */
    /** 附带待复核假设笔记构建证据包，交给 Codec 统一截断装配 */
    public static EvidencePacket buildPacket(String goal, String candidateAnswer, String reasoning,
            List<Message> runMessages, Collection<String> changedFiles, Collection<String> checks) {
        return buildPacket(goal, candidateAnswer, reasoning, runMessages, changedFiles, checks, "");
    }

    /** 附带待复核假设笔记构建证据包，交给 Codec 统一截断装配 */
    public static EvidencePacket buildPacket(String goal, String candidateAnswer, String reasoning,
            List<Message> runMessages, Collection<String> changedFiles, Collection<String> checks,
            String hypothesisNotes) {
        return AdversarialReviewCodec.buildPacket(goal, candidateAnswer, reasoning, runMessages,
                changedFiles, checks, hypothesisNotes);
    }

    /**
     * 在独立虚拟线程上异步执行干净上下文对抗审查，失败或取消时安全降级（fail-open）
     */
    public CompletableFuture<ReviewOutcome> reviewAsync(EvidencePacket packet) {
        return reviewAsync(packet, null);
    }

    /**
     * 允许调用方附带单次超时取消开关，并透传当前会话/运行作用域用于遥测归因
     */
    public CompletableFuture<ReviewOutcome> reviewAsync(EvidencePacket packet, BooleanSupplier extraCancelled) {
        BooleanSupplier isCancelled = extraCancelled == null ? cancelled
                : () -> cancelled.getAsBoolean() || extraCancelled.getAsBoolean();
        if (packet == null || isCancelled.getAsBoolean()) {
            return CompletableFuture.completedFuture(ReviewOutcome.skipped("cancelled_or_empty"));
        }
        ModelRequestScope.State callerScope = ModelRequestScope.current();
        return CompletableFuture.supplyAsync(() -> review(packet, isCancelled, callerScope), ASYNC_POOL);
    }

    /** 同步执行一次对抗审查，沿用当前线程的模型请求上下文 */
    public ReviewOutcome review(EvidencePacket packet) {
        return review(packet, cancelled, ModelRequestScope.current());
    }

    static String renderPacket(EvidencePacket packet) {
        return AdversarialReviewCodec.renderPacket(packet);
    }

    static ReviewOutcome parseResponse(String rawContent) {
        return AdversarialReviewCodec.parseResponse(rawContent);
    }

    /**
     * 实际发起干净上下文审查调用：构造极简双消息、降档推理强度，遇到瞬时网络/限流错最多重试一次
     */
    private ReviewOutcome review(EvidencePacket packet, BooleanSupplier isCancelled,
            ModelRequestScope.State callerScope) {
        if (packet == null || isCancelled.getAsBoolean()) {
            return ReviewOutcome.skipped("cancelled_or_empty");
        }

        // 只喂系统提示词和客观证据包，彻底隔绝主对话里的自我说服历史；推理强度降到 medium 防止超时
        List<Message> cleanMessages = List.of(
                Message.system(SYSTEM_PROMPT),
                Message.user(AdversarialReviewCodec.renderPacket(packet)));
        String sessionId = callerScope == null ? "" : callerScope.sessionId();
        String runId = callerScope == null ? "" : callerScope.runId();
        String effort = resolveReviewerEffort(callerScope == null ? "" : callerScope.reasoningEffort());

        // 最多跑两次，只有确认是网络/限流/5xx 这类瞬时错才短退避重试，否则立刻 fail-open 放行
        RuntimeException[] lastError = {null};
        for (int attempt = 0; attempt < 2; attempt++) {
            if (isCancelled.getAsBoolean()) return ReviewOutcome.skipped("cancelled");
            ReviewOutcome outcome = runSingleAttempt(cleanMessages, sessionId, runId, effort, isCancelled, lastError);
            if (outcome != null) return outcome;
            if (attempt >= 1 || !isTransientReviewerFailure(lastError[0]) || isCancelled.getAsBoolean()) break;
            if (!sleepRetryDelay()) return ReviewOutcome.skipped("interrupted");
        }
        log.warn("对抗性审查 Agent 调用失败，已安全放行: {}", lastError[0] == null ? "unknown" : lastError[0].getMessage());
        return ReviewOutcome.failed(lastError[0] == null ? "unknown" : lastError[0].getMessage());
    }

    /** 执行单次模型调用并解析 JSON 结论，异常先存进 lastError 交由外层决定是否重试 */
    private ReviewOutcome runSingleAttempt(List<Message> cleanMessages, String sessionId, String runId,
            String effort, BooleanSupplier isCancelled, RuntimeException[] lastError) {
        try {
            ModelResponse response = ModelRequestScope.within("adversarial-review", null, false,
                    sessionId, runId, effort, () -> modelClient.chat(cleanMessages, List.of()));
            if (isCancelled.getAsBoolean()) return ReviewOutcome.skipped("cancelled");
            return AdversarialReviewCodec.parseResponse(response == null ? "" : response.content());
        } catch (RuntimeException e) {
            lastError[0] = e;
            return null;
        }
    }

    /** 重试前短暂休眠 500ms；被中断时立刻恢复线程中断标记并通知上层放弃 */
    private static boolean sleepRetryDelay() {
        try {
            Thread.sleep(500L);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 审查模型只需要中等深度即可识别逻辑漏洞，避免继承 xhigh/max 耗尽超时窗口
     */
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

    /** 沿异常链排查是否属于网络抖动或服务端瞬时故障，决定值不值得重试 */
    private static boolean isTransientReviewerFailure(RuntimeException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelClientException client && isTransientModelClientError(client)) return true;
            if (cause instanceof IOException) return true;
        }
        return false;
    }

    /** 判断模型客户端异常是否可重试（可重试类型、408 超时、429 限流或 5xx 服务端错误） */
    private static boolean isTransientModelClientError(ModelClientException client) {
        if (client.kind().retryable()) return true;
        int status = client.statusCode();
        return status == 408 || status == 429 || status >= 500;
    }
}
