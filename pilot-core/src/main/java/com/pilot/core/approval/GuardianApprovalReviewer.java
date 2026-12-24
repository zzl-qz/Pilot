package com.pilot.core.approval;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Guardian 只读审批子代理（Opt-in、Fail-Closed）：仅做纯只读风险审查并输出结构化决策
 * <p>
 * 任何解析失败、超时、模型异常、违规工具调用或超阈值风险评分一律升级人工审批，且永远位于工具硬红线之后。
 */
@Slf4j
public class GuardianApprovalReviewer {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(8); // 默认审查超时
    public static final int DEFAULT_MAX_ALLOW_RISK_SCORE = 35; // 默认自动放行最高风险分

    private static final long MIN_TIMEOUT_MILLIS = 100L; // 最小允许审查超时（毫秒）
    private static final long MAX_TIMEOUT_MILLIS = 30_000L; // 最大允许审查超时（毫秒）
    private static final int IRREVERSIBLE_RISK_SCORE = 85; // 人工专属或不可逆高危操作风险分
    private static final int HARD_BLOCK_RISK_SCORE = 100; // 硬红线与 Fail-Closed 兜底风险分
    private static final Set<String> HUMAN_ONLY_TOOLS = Set.of(
            ToolNames.REQUEST_PLAN_APPROVAL, ToolNames.ASK_USER, ToolNames.RUN_PIPELINE);

    private static final ExecutorService REVIEW_EXECUTOR = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("pilot-guardian-", 0).factory());

    public enum Decision {
        ALLOW, ESCALATE_TO_USER, DENY
    }

    /**
     * 待审批上下文输入（送审前由 Guardian 强制脱敏并裁剪边界）
     */
    public record ReviewRequest(
            String toolName,
            String argsSummary,
            Map<String, Object> structuredArgs,
            List<String> recentContextSteps,
            boolean isHardBlocked) {

        // 规范化输入字段，防止 null 集合在后续脱敏和读取时抛空指针
        public ReviewRequest {
            toolName = Copies.trimmed(toolName);
            argsSummary = Copies.text(argsSummary);
            structuredArgs = Copies.map(structuredArgs);
            recentContextSteps = Copies.list(recentContextSteps);
        }

        public ReviewRequest(String toolName, String argsSummary, List<String> recentContextSteps) {
            this(toolName, argsSummary, Map.of(), recentContextSteps, false);
        }
    }

    /**
     * Guardian 结构化审查结果
     */
    public record ReviewOutcome(Decision decision, int riskScore, String reason) {

        // 风险分强行钳制在 0~100 之间，避免调用方传出离谱数值
        public ReviewOutcome {
            decision = Checks.isNotNull(decision, "decision 不能为空");
            riskScore = Math.max(0, Math.min(100, riskScore));
            reason = Copies.trimmed(reason);
        }

        public static ReviewOutcome escalate(int riskScore, String reason) {
            return new ReviewOutcome(Decision.ESCALATE_TO_USER, riskScore, reason);
        }

        public static ReviewOutcome deny(int riskScore, String reason) {
            return new ReviewOutcome(Decision.DENY, riskScore, reason);
        }

        public static ReviewOutcome allow(int riskScore, String reason) {
            return new ReviewOutcome(Decision.ALLOW, riskScore, reason);
        }
    }

    private final ModelClient modelClient; // 只读审查模型客户端
    private final Duration timeout; // 单次审查限时
    private final int maxAllowRiskScore; // 自动放行允许的最高风险分
    private final Function<ReviewRequest, String> hardRedlineChecker; // 前置硬红线检查回调
    private final PromptLibrary prompts; // 提示词模板库

    public GuardianApprovalReviewer(ModelClient modelClient) {
        this(modelClient, DEFAULT_TIMEOUT, DEFAULT_MAX_ALLOW_RISK_SCORE, ignored -> "", null);
    }

    /**
     * 构造审查器并限制超时范围，避免超时设太短频繁误退回，或设太长把审批卡死
     */
    public GuardianApprovalReviewer(ModelClient modelClient, Duration timeout, int maxAllowRiskScore,
                                    Function<ReviewRequest, String> hardRedlineChecker) {
        this(modelClient, timeout, maxAllowRiskScore, hardRedlineChecker, null);
    }

    /**
     * 构造审查器并支持注入自定义提示词库（为空时回落默认标准库）
     */
    public GuardianApprovalReviewer(ModelClient modelClient, Duration timeout, int maxAllowRiskScore,
                                    Function<ReviewRequest, String> hardRedlineChecker, PromptLibrary prompts) {
        this.modelClient = Checks.isNotNull(modelClient, "modelClient 不能为空");
        long rawMillis = (timeout == null ? DEFAULT_TIMEOUT : timeout).toMillis();
        this.timeout = Duration.ofMillis(Math.max(MIN_TIMEOUT_MILLIS, Math.min(MAX_TIMEOUT_MILLIS, rawMillis)));
        Checks.isTrue(maxAllowRiskScore >= 0 && maxAllowRiskScore <= 100,
                "maxAllowRiskScore 必须在 [0, 100] 范围内，当前值：" + maxAllowRiskScore);
        this.maxAllowRiskScore = maxAllowRiskScore;
        this.hardRedlineChecker = hardRedlineChecker == null ? ignored -> "" : hardRedlineChecker;
        this.prompts = prompts == null ? PromptLibrary.standard() : prompts;
    }

    /**
     * 对单次待审批调用执行只读、禁工具、限时、Fail-Closed 审查
     */
    public ReviewOutcome review(ReviewRequest request) {
        if (request == null || request.toolName().isBlank()) {
            return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "待审批请求缺少工具名，升级人工审批");
        }

        // 1. 前置硬红线与人工专属工具检查（永不绕过）
        ReviewOutcome precheck = evaluateHardPrechecks(request);
        if (precheck != null) {
            return precheck;
        }

        // 2. 脱敏封装载荷并在禁工具作用域内限时调用审查模型
        String systemPrompt = prompts.render("approval/guardian", Map.of()).strip();
        List<Message> messages = List.of(
                Message.system(systemPrompt),
                Message.user(GuardianApprovalCodec.buildPayload(request)));
        return invokeReadOnlyWithTimeout(messages, request.toolName());
    }

    /**
     * 调模型之前先跑确定性安全拦截：硬红线直接拒，人工专属或不可逆高危操作直接升级人工
     */
    private ReviewOutcome evaluateHardPrechecks(ReviewRequest request) {
        // 已经被上游标为硬阻断，或者命中前置红线规则，直接拒绝，不给模型讨价还价的机会
        if (request.isHardBlocked() || Boolean.TRUE.equals(request.structuredArgs().get("hardBlocked"))) {
            return ReviewOutcome.deny(HARD_BLOCK_RISK_SCORE, "调用已命中硬红线拦截，Guardian 禁止放行");
        }
        String redlineReason = hardRedlineChecker.apply(request);
        if (redlineReason != null && !redlineReason.isBlank()) {
            return ReviewOutcome.deny(HARD_BLOCK_RISK_SCORE,
                    "命中前置硬红线（" + GuardianApprovalCodec.truncateReason(redlineReason) + "），Guardian 禁止放行");
        }

        // 计划审批、向用户提问和超出沙箱的不可逆操作必须让人亲自点头
        if (HUMAN_ONLY_TOOLS.contains(request.toolName())) {
            return ReviewOutcome.escalate(IRREVERSIBLE_RISK_SCORE, "该工具必须由人工显式确认，Guardian 不自动放行");
        }
        Object safetyTier = request.structuredArgs().get("safetyTier");
        if (safetyTier != null && "OUT_OF_SANDBOX_IRREVERSIBLE".equalsIgnoreCase(String.valueOf(safetyTier))) {
            return ReviewOutcome.escalate(IRREVERSIBLE_RISK_SCORE, "不可逆且超出沙箱的高危操作，必须升级人工审批");
        }
        return null;
    }

    /**
     * 在虚拟线程里限时调用只读审查模型；超时、中断或报错一律保守转人工审批
     */
    private ReviewOutcome invokeReadOnlyWithTimeout(List<Message> messages, String toolName) {
        // 传入空工具列表并在专用作用域内发起请求，从根源上不让审查模型调任何工具
        CompletableFuture<ModelResponse> future = CompletableFuture.supplyAsync(
                () -> ModelRequestScope.within("guardian-approval", null, true,
                        () -> modelClient.chat(messages, List.of())),
                REVIEW_EXECUTOR);

        // 等待模型返回，一旦超时、被中断或抛错，立刻取消任务并降级人工审批
        try {
            return evaluateResponse(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException timeoutError) {
            future.cancel(true);
            log.warn("Guardian review timed out after {}ms for tool={}", timeout.toMillis(), toolName, timeoutError);
            return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "Guardian 审查超时，按 Fail-Closed 策略升级人工审批");
        } catch (InterruptedException interruptedError) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            log.warn("Guardian review interrupted for tool={}", toolName, interruptedError);
            return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "Guardian 审查被中断，按 Fail-Closed 策略升级人工审批");
        } catch (ExecutionException | RuntimeException callError) {
            return failClosedOnCallError(toolName, callError);
        }
    }

    /**
     * 拆出底层真实异常打告警，再按保守策略转给人工审批
     */
    private static ReviewOutcome failClosedOnCallError(String toolName, Exception callError) {
        Throwable cause = callError instanceof ExecutionException && callError.getCause() != null
                ? callError.getCause()
                : callError;
        log.warn("Guardian approval review failed for tool={}: {}", toolName, cause.getMessage(), cause);
        return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "Guardian 审查异常，按 Fail-Closed 策略升级人工审批");
    }

    /**
     * 验收模型响应：空响应或违规吐出 tool_calls 直接转人工，正常文本再交给解码器判分
     */
    private ReviewOutcome evaluateResponse(ModelResponse response) {
        if (response == null) {
            return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "Guardian 返回空响应，按 Fail-Closed 策略升级人工审批");
        }
        if (response.toolCalls() != null && !response.toolCalls().isEmpty()) {
            return ReviewOutcome.escalate(HARD_BLOCK_RISK_SCORE, "Guardian 违规尝试调用工具，已按 Fail-Closed 策略升级人工审批");
        }
        return GuardianApprovalCodec.parseOutcome(response.content(), maxAllowRiskScore);
    }
}
