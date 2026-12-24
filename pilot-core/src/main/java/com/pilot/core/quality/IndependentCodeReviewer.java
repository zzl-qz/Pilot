package com.pilot.core.quality;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.PhaseRoutingModelClient;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.quality.ReviewDiffBudgeter.FileDiff;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 收尾阶段的轻量独立对抗式代码审查器：
 * 仅在本轮产生实质生产代码改动且构建/测试通过后触发，基于剥离作者辩解的客观证据包独立核验缺陷、约束与验证缺口，
 * 异常时返回显式 {@link Verdict#FAILED}，绝不把故障伪装为通过
 */
@Slf4j
public class IndependentCodeReviewer {

    public enum Verdict {
        PASSED, SKIPPED, REFACTOR_REQUIRED, FAILED
    }

    /** 结构化审查结论：区分通过、未达门槛跳过、需重构与审查异常 */
    public record ReviewOutcome(Verdict verdict, String guidance, String errorDetail) {

        public static ReviewOutcome passed() {
            return new ReviewOutcome(Verdict.PASSED, null, null);
        }

        public static ReviewOutcome skipped() {
            return new ReviewOutcome(Verdict.SKIPPED, null, null);
        }

        public static ReviewOutcome refactorRequired(String guidance) {
            return new ReviewOutcome(Verdict.REFACTOR_REQUIRED, guidance, null);
        }

        public static ReviewOutcome failed(String errorDetail) {
            return new ReviewOutcome(Verdict.FAILED, null, errorDetail);
        }
    }

    /** 单条实测构建/测试命令的客观观察记录（不含任何 assistant 主观描述） */
    public record CommandObservation(String command, String status, String outputTail) {

        public CommandObservation {
            command = Copies.text(command);
            status = Copies.text(status);
            outputTail = Copies.text(outputTail);
        }
    }

    /** 独立审查器的客观证据包（隔离 assistant 正文与模型摘要） */
    public record ReviewEvidence(boolean provided, List<String> userConstraints, Set<String> changedFiles,
            List<String> verificationChecks, List<CommandObservation> commandOutputs) {

        public static final ReviewEvidence EMPTY = new ReviewEvidence(false, List.of(), Set.of(), List.of(), List.of());

        public ReviewEvidence {
            userConstraints = Copies.list(userConstraints);
            changedFiles = Copies.set(changedFiles);
            verificationChecks = Copies.list(verificationChecks);
            commandOutputs = Copies.list(commandOutputs);
        }

        /**
         * 从运行历史、全量变更文件与检查摘要中确定性萃取客观证据
         */
        public static ReviewEvidence from(List<Message> messages, Set<String> changedFiles, List<String> checks) {
            return ReviewEvidenceCollector.collect(messages, changedFiles, checks);
        }
    }

    public static final int MIN_CODE_FILES = 2; // 触发审查的最小实质生产源码文件数
    public static final int MIN_ADDED_CODE_LINES = 35; // 单文件触发审查的最小实质变更行数

    private static final int MAX_REVIEW_RETRIES = 2; // 瞬时失败最大重试次数
    private static final long DEFAULT_RETRY_BASE_BACKOFF_MS = 400L; // 瞬时失败重试基础退避毫秒数

    private final ModelClient model; // 主审阅模型客户端
    private final ModelClient fallbackModel; // 主审阅端不可用时的兜底模型客户端
    private final ModelProfile authorProfile; // 代码作者模型画像（用于判定异构对抗审阅）
    private final Path workspaceRoot; // 工作区根目录
    private final PromptLibrary prompts; // 提示词模板库
    private final BooleanSupplier cancelled; // 取消信号查询函数
    private final Supplier<ReviewEvidence> evidenceSupplier; // 惰性客观证据提供器

    public IndependentCodeReviewer(ModelClient model, Path workspaceRoot, BooleanSupplier cancelled) {
        this(model, null, null, workspaceRoot, PromptLibrary.standard(), cancelled, () -> ReviewEvidence.EMPTY);
    }

    public IndependentCodeReviewer(ModelClient model, ModelClient fallbackModel, Path workspaceRoot,
            BooleanSupplier cancelled) {
        this(model, fallbackModel, null, workspaceRoot, PromptLibrary.standard(), cancelled, () -> ReviewEvidence.EMPTY);
    }

    public IndependentCodeReviewer(ModelClient model, Path workspaceRoot, PromptLibrary prompts,
            BooleanSupplier cancelled) {
        this(model, null, null, workspaceRoot, prompts, cancelled, () -> ReviewEvidence.EMPTY);
    }

    private IndependentCodeReviewer(ModelClient model, ModelClient fallbackModel, ModelProfile authorProfile,
            Path workspaceRoot, PromptLibrary prompts, BooleanSupplier cancelled,
            Supplier<ReviewEvidence> evidenceSupplier) {
        this.model = Checks.isNotNull(model, "审阅模型客户端不能为空");
        this.fallbackModel = fallbackModel;
        this.authorProfile = authorProfile;
        this.workspaceRoot = workspaceRoot;
        this.prompts = Checks.isNotNull(prompts, "提示词库不能为空");
        this.cancelled = cancelled == null ? () -> false : cancelled;
        this.evidenceSupplier = evidenceSupplier == null ? () -> ReviewEvidence.EMPTY : evidenceSupplier;
    }

    public Path workspaceRoot() {
        return workspaceRoot;
    }

    /**
     * 返回绑定兜底审阅模型的不可变派生审查器
     */
    public IndependentCodeReviewer withFallbackModel(ModelClient fallback) {
        return new IndependentCodeReviewer(model, fallback, authorProfile, workspaceRoot, prompts, cancelled,
                evidenceSupplier);
    }

    /**
     * 返回绑定作者模型画像的不可变派生审查器，用于识别跨家族对抗审阅
     */
    public IndependentCodeReviewer withAuthorProfile(ModelProfile author) {
        return new IndependentCodeReviewer(model, fallbackModel, author, workspaceRoot, prompts, cancelled,
                evidenceSupplier);
    }

    /**
     * 判断当前主审阅模型与代码作者模型是否构成跨模型家族异构对抗审阅
     */
    public boolean isHeterogeneousReview() {
        return PhaseRoutingModelClient.isHeterogeneous(authorProfile, model.profile());
    }

    /**
     * 返回绑定本次客观证据包的不可变派生审查器（线程安全）
     */
    public IndependentCodeReviewer withEvidence(ReviewEvidence reviewEvidence) {
        ReviewEvidence safe = reviewEvidence == null ? ReviewEvidence.EMPTY : reviewEvidence;
        return new IndependentCodeReviewer(model, fallbackModel, authorProfile, workspaceRoot, prompts, cancelled,
                () -> safe);
    }

    /**
     * 返回惰性求值客观证据包的不可变派生审查器：仅当确实发起审查时才扫描历史
     */
    public IndependentCodeReviewer withEvidence(Supplier<ReviewEvidence> supplier) {
        return new IndependentCodeReviewer(model, fallbackModel, authorProfile, workspaceRoot, prompts, cancelled,
                supplier);
    }

    /**
     * 判断本轮代码变更规模是否值得触发独立审查
     */
    public static boolean shouldReview(Map<String, TextChange> changes) {
        return ReviewDiffBudgeter.shouldReview(changes);
    }

    /**
     * 执行一次独立对抗审查；需修复时返回具体指引文本，其余情况返回 null
     */
    public String review(String goal, Map<String, TextChange> changes) {
        return reviewDetailed(goal, changes).guidance();
    }

    /**
     * 使用显式传入的客观证据包执行一次独立对抗审查
     */
    public String review(String goal, Map<String, TextChange> changes, ReviewEvidence reviewEvidence) {
        return reviewDetailed(goal, changes, reviewEvidence).guidance();
    }

    /**
     * 执行独立对抗审查并返回结构化结论
     */
    public ReviewOutcome reviewDetailed(String goal, Map<String, TextChange> changes) {
        if (cancelled.getAsBoolean() || changes == null || changes.isEmpty()) {
            return ReviewOutcome.skipped();
        }
        return runReview(goal, changes, evidenceSupplier);
    }

    /**
     * 使用显式证据包执行独立对抗审查并返回结构化结论
     */
    public ReviewOutcome reviewDetailed(String goal, Map<String, TextChange> changes, ReviewEvidence reviewEvidence) {
        if (cancelled.getAsBoolean() || changes == null || changes.isEmpty()) {
            return ReviewOutcome.skipped();
        }
        ReviewEvidence safe = reviewEvidence == null ? ReviewEvidence.EMPTY : reviewEvidence;
        return runReview(goal, changes, () -> safe);
    }

    private ReviewOutcome runReview(String goal, Map<String, TextChange> changes, Supplier<ReviewEvidence> supplier) {
        try {
            // 1. 采集生产源码 diff 并校验变更门槛与预算渲染
            List<FileDiff> diffs = ReviewDiffBudgeter.collectProductionDiffs(changes);
            if (!ReviewDiffBudgeter.meetsThreshold(diffs)) {
                return ReviewOutcome.skipped();
            }
            String diffSection = ReviewDiffBudgeter.formatProductionDiffs(diffs);
            if (diffSection.isBlank()) {
                return ReviewOutcome.skipped();
            }

            // 2. 装配隔离后的系统提示与客观证据载荷，发起带重试/兜底的审阅调用
            ReviewEvidence activeEvidence = supplier.get();
            if (activeEvidence == null) {
                activeEvidence = ReviewEvidence.EMPTY;
            }
            String systemPrompt = ReviewPromptAndVerdict.systemPrompt(prompts);
            String userPayload = ReviewPromptAndVerdict.buildEvidencePayload(goal, diffs, diffSection, activeEvidence);
            List<Message> messages = List.of(Message.system(systemPrompt), Message.user(userPayload));
            ToolDefinition tool = ReviewPromptAndVerdict.reviewToolDefinition();
            ModelResponse response = invokeModelWithRetry(messages, List.of(tool));
            if (cancelled.getAsBoolean()) {
                return ReviewOutcome.skipped();
            }

            // 3. 校验工具调用结构并解析最终审查结论
            if (response == null || response.toolCalls() == null || response.toolCalls().size() != 1) {
                log.warn("Independent code review returned malformed response without submit_code_review tool call");
                return ReviewOutcome.failed("malformed review response");
            }
            ToolCall call = response.toolCalls().getFirst();
            if (!ReviewPromptAndVerdict.TOOL_NAME.equals(call.name()) || call.args() == null) {
                log.warn("Independent code review invoked unexpected tool: {}", call.name());
                return ReviewOutcome.failed("unexpected review tool: " + call.name());
            }
            return ReviewPromptAndVerdict.parseReviewOutcome(call.args());
        } catch (RuntimeException reviewError) {
            if (!cancelled.getAsBoolean()) {
                // 非用户主动取消导致的异常放行时清理线程中断位，避免污染池化工作线程
                Thread.interrupted();
            }
            log.warn("Independent code review failed; will not treat review as passed", reviewError);
            String detail = reviewError.getMessage() == null
                    ? reviewError.getClass().getSimpleName() : reviewError.getMessage();
            return ReviewOutcome.failed(detail);
        }
    }

    private ModelResponse invokeModelWithRetry(List<Message> messages, List<ToolDefinition> tools) {
        ModelProfile reviewerProfile = model.profile();
        log.info("Invoking independent code review: reviewerModel={} heterogeneous={}",
                reviewerProfile == null ? "" : reviewerProfile.model(), isHeterogeneousReview());
        try {
            return invokeClientWithRetry(model, messages, tools);
        } catch (RuntimeException primaryError) {
            if (fallbackModel == null || fallbackModel == model || cancelled.getAsBoolean()) {
                throw primaryError;
            }
            ModelProfile fallbackProfile = fallbackModel.profile();
            log.warn("Primary independent review model failed ({}); falling back to model={}",
                    primaryError.getMessage(), fallbackProfile == null ? "" : fallbackProfile.model(), primaryError);
            return invokeClientWithRetry(fallbackModel, messages, tools);
        }
    }

    private ModelResponse invokeClientWithRetry(ModelClient target, List<Message> messages,
            List<ToolDefinition> tools) {
        RuntimeException[] lastError = {null};
        for (int attempt = 0; attempt <= MAX_REVIEW_RETRIES; attempt++) {
            if (cancelled.getAsBoolean()) return null;
            ModelResponse response = invokeClientOnce(target, messages, tools, lastError);
            if (lastError[0] == null) return response;
            RuntimeException error = lastError[0];
            if (cancelled.getAsBoolean() || attempt >= MAX_REVIEW_RETRIES || !isRetryableReviewError(error)) {
                throw error;
            }
            long delayMs = retryBackoffMillis(attempt);
            log.warn("Independent code review transient failure on attempt {}/{}; retrying in {}ms: {}",
                    attempt + 1, MAX_REVIEW_RETRIES + 1, delayMs, error.getMessage());
            sleepRetryBackoff(delayMs, error);
        }
        throw lastError[0];
    }

    private ModelResponse invokeClientOnce(ModelClient target, List<Message> messages, List<ToolDefinition> tools,
            RuntimeException[] lastError) {
        lastError[0] = null;
        try {
            return ModelRequestScope.within("code-review", null, false, () -> target.chat(messages, tools));
        } catch (RuntimeException error) {
            lastError[0] = error;
            return null;
        }
    }

    private static void sleepRetryBackoff(long delayMs, RuntimeException error) {
        if (delayMs <= 0L) return;
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw error;
        }
    }

    private static boolean isRetryableReviewError(RuntimeException error) {
        if (error instanceof ModelClientException modelError && modelError.kind() != null) {
            ModelFailureKind kind = modelError.kind();
            return kind == ModelFailureKind.TRANSIENT || kind == ModelFailureKind.NETWORK
                    || kind == ModelFailureKind.INCOMPLETE;
        }
        String msg = error.getMessage();
        if (msg == null || msg.isBlank()) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("429") || lower.contains("502") || lower.contains("503") || lower.contains("504")
                || lower.contains("rate limit") || lower.contains("overloaded") || lower.contains("bad gateway")
                || lower.contains("temporarily unavailable");
    }

    private static long retryBackoffMillis(int attempt) {
        long base = Long.getLong("pilot.review.retry-backoff-ms", DEFAULT_RETRY_BASE_BACKOFF_MS);
        return Math.max(0L, base) * (attempt + 1L);
    }
}
