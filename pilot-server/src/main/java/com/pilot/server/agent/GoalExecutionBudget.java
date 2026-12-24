package com.pilot.server.agent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import com.pilot.core.event.RunFailureCode;
import com.pilot.core.loop.ExecutionPolicy.Stop;
import com.pilot.core.message.Message;
import com.pilot.core.model.DelegatingModelClient;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.SpawnAgentTool;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;

/**
 * 统计主任务和子任务一共用了多少请求、时间和输入输出额度。
 * 普通执行、核验和最后一次总结各有自己的限额，避免任务做完却没法告诉用户结果。
 */
class GoalExecutionBudget {

    static final int DEFAULT_DIRECT_MAX_REQUESTS = 120; // 普通执行默认最大请求数
    static final long DEFAULT_DIRECT_MAX_INPUT_TOKENS = 8_000_000L; // 普通执行默认累计输入 token 上限
    static final long DEFAULT_DIRECT_MAX_OUTPUT_TOKENS = 500_000L; // 普通执行默认累计输出 token 上限
    static final long DEFAULT_DIRECT_MAX_ACTIVE_MILLIS = 2 * 60 * 60_000L; // 普通执行默认活跃时长上限（2 小时）
    static final long DEFAULT_MAX_ACTIVE_MILLIS = 4 * 60 * 60_000L; // Goal 模式默认活跃时长上限（4 小时）
    private static final long CACHED_INPUT_WEIGHT_DIVISOR = 10L; // 缓存命中输入 token 的折算权重分母
    private static final int REVIEWER_RESERVED_REQUESTS = 2; // 核验器额外预留请求配额

    private final ModelClient model; // 底层模型客户端
    private final BooleanSupplier cancelled; // 外部取消信号
    private final PromptLibrary prompts; // 提示词模板库
    private final Supplier<TaskControlService.TaskContract> taskSupplier; // 读取最新任务契约
    private final Supplier<TaskControlService.Execution> stateSupplier; // 读取当前执行状态
    private final Consumer<UnaryOperator<TaskControlService.Execution>> stateCommitter; // CAS 提交状态更新
    private final Runnable updateNotifier; // 推送执行状态变更回调
    private final int requestBudget; // Goal 模式单段请求上限
    private final int directMaxRequests; // 普通执行单段请求上限
    private final long directMaxInputTokens; // 普通执行输入 token 上限
    private final long directMaxOutputTokens; // 普通执行输出 token 上限
    private final long directMaxActiveMillis; // 普通执行活跃时长上限
    private final long maxInputTokens; // Goal 模式累计输入 token 上限
    private long maxEffectiveInputTokens; // Goal 模式有效加权输入 token 上限
    private final long maxOutputTokens; // Goal 模式累计输出 token 上限
    private final long maxActiveMillis; // Goal 模式活跃时长上限
    private boolean finalizing; // 是否已进入最终收尾请求阶段
    private boolean finalizationUsed; // 唯一一次收尾请求是否已消耗
    private boolean reviewing; // 当前是否处于独立核验器调用中

    GoalExecutionBudget(ModelClient model, BooleanSupplier cancelled, PromptLibrary prompts,
        Supplier<TaskControlService.TaskContract> taskSupplier, Supplier<TaskControlService.Execution> stateSupplier,
        Consumer<UnaryOperator<TaskControlService.Execution>> stateCommitter, Runnable updateNotifier,
        int requestBudget, int directMaxRequests, long directMaxInputTokens, long directMaxOutputTokens,
        long directMaxActiveMillis, long maxInputTokens, long maxOutputTokens, long maxActiveMillis) {
        this.model = Checks.isNotNull(model, "model 不能为空");
        this.cancelled = Checks.isNotNull(cancelled, "cancelled 不能为空");
        this.prompts = Checks.isNotNull(prompts, "prompts 不能为空");
        this.taskSupplier = Checks.isNotNull(taskSupplier, "taskSupplier 不能为空");
        this.stateSupplier = Checks.isNotNull(stateSupplier, "stateSupplier 不能为空");
        this.stateCommitter = Checks.isNotNull(stateCommitter, "stateCommitter 不能为空");
        this.updateNotifier = Checks.isNotNull(updateNotifier, "updateNotifier 不能为空");
        // 普通任务和目标任务各有一组限额，过小的配置留出最低执行空间。
        this.requestBudget = requestBudget <= 0 ? GoalExecutionPolicy.DEFAULT_GOAL_MAX_REQUESTS : requestBudget;
        this.directMaxRequests = Math.max(4, Math.min(this.requestBudget, directMaxRequests));
        this.directMaxInputTokens = Math.max(50_000L, directMaxInputTokens);
        this.directMaxOutputTokens = Math.max(5_000L, directMaxOutputTokens);
        this.directMaxActiveMillis = Math.max(60_000L, directMaxActiveMillis);
        this.maxInputTokens = Math.max(10_000L, maxInputTokens);
        // 目标任务还限制折算后的输入，这个上限不能高于原始输入总额。
        this.maxEffectiveInputTokens =
            Math.min(this.maxInputTokens, GoalExecutionPolicy.DEFAULT_MAX_EFFECTIVE_INPUT_TOKENS);
        this.maxOutputTokens = Math.max(1_000L, maxOutputTokens);
        this.maxActiveMillis = Math.max(60_000L, maxActiveMillis);
    }

    /** 缓存命中的部分按较低权重计入，最多只能抵扣这次实际输入的量。 */
    static long effectiveInputTokens(long inputTokens, long cachedInputTokens) {
        long total = Math.max(0L, inputTokens);
        long cached = Math.clamp(cachedInputTokens, 0L, total);
        return (total - cached) + cached / CACHED_INPUT_WEIGHT_DIVISOR;
    }

    synchronized void setMaxEffectiveInputTokens(long maxEffectiveInputTokens) {
        this.maxEffectiveInputTokens = Math.max(10_000L, maxEffectiveInputTokens);
    }

    synchronized void beginFinalization() {
        this.finalizing = true;
    }

    synchronized boolean isFinalizing() {
        return finalizing;
    }

    synchronized void setReviewing(boolean reviewing) {
        this.reviewing = reviewing;
    }

    int requestBudget() {
        return requestBudget;
    }

    boolean hasRemainingBudgetForVerifier(TaskControlService.Execution state) {
        return (state.requests() - state.requestAllowance()) < requestBudget;
    }

    /** 审查能否再试一次取决于本段剩余请求数，也要尊重用户取消。 */
    boolean canRetryReviewer(TaskControlService.Execution state) {
        long used = state.requests() - state.requestAllowance();
        return !cancelled.getAsBoolean() && used < requestBudget;
    }

    /** 还剩最后几次请求时提醒模型先做验证，已经在收尾就不用再提醒。 */
    String approachingBudgetReminder(TaskControlService.Execution state) {
        long limit = ExecutionMode.GOAL.is(state.mode()) ? requestBudget : directMaxRequests;
        long remaining = limit - (state.requests() - state.requestAllowance());
        if (!isFinalizing() && remaining > 0 && remaining <= Math.min(2, Math.max(1, limit / 4))) {
            return prompts.render("loop/budget-approaching", Map.of()).strip();
        }
        return null;
    }

    /** 按本段实际消耗逐项检查，任意一项用完都先保存进度再等继续。 */
    synchronized void checkBudget() {
        Checks.isTrue(!cancelled.getAsBoolean(), () -> new Stop(RunFailureCode.CANCELLED, "任务已暂停或取消"));
        TaskControlService.Execution state = stateSupplier.get();
        TaskControlService.Usage usage = state.usage();
        boolean goal = ExecutionMode.GOAL.is(state.mode());
        // 开新一段不会清掉历史累计值，算本段用量要减去开段时已有的部分。
        long requests = state.requests() - state.requestAllowance();
        long active = state.activeMillis() - state.timeAllowanceMillis();
        long input = Math.max(0L, usage.inputTokens() - usage.inputAllowance());
        long cachedInput =
            Math.clamp(usage.cache().cachedInputTokens() - usage.cache().cachedInputAllowance(), 0L, input);
        long effectiveInput = effectiveInputTokens(input, cachedInput);
        long output = Math.max(0L, usage.outputTokens() - usage.outputAllowance());
        // 普通执行和目标模式共用计数，但停下来的门槛不同。
        long requestLimit = goal ? requestBudget : directMaxRequests;
        long activeLimit = goal ? maxActiveMillis : directMaxActiveMillis;
        long inputLimit = goal ? maxInputTokens : directMaxInputTokens;
        long outputLimit = goal ? maxOutputTokens : directMaxOutputTokens;
        String mode = goal ? "Goal" : "普通执行";
        if (requests >= requestLimit) {
            throw budgetStop(mode, "模型请求", requests, requestLimit);
        }
        if (active >= activeLimit) {
            throw budgetStop(mode, "模型活跃时间(ms)", active, activeLimit);
        }
        // 命中缓存能减少折算后的输入，原始总量依然有上限。
        if (goal && effectiveInput >= maxEffectiveInputTokens && maxEffectiveInputTokens < inputLimit) {
            throw budgetStop(mode, "累计有效输入 token", effectiveInput, maxEffectiveInputTokens);
        }
        if (input >= inputLimit) {
            throw budgetStop(mode, "累计输入 token", input, inputLimit);
        }
        if (output >= outputLimit) {
            throw budgetStop(mode, "累计输出 token", output, outputLimit);
        }
    }

    /** 普通请求、核验和最后总结各有额度限制，检查通过再记一次请求。 */
    synchronized void chargeRequest(boolean child) {
        if (finalizing) {
            // 最后一次请求只留给主任务写总结，不能再派给子任务。
            Checks.isTrue(!child, () -> new Stop(RunFailureCode.BUDGET_LIMITED, "主任务已进入收尾，停止派生请求"));
            Checks.isTrue(!finalizationUsed, () -> new Stop(RunFailureCode.BUDGET_LIMITED, "收尾请求已使用"));
            finalizationUsed = true;
        } else if (reviewing && !child) {
            // 主任务核验可以用预留次数，普通子任务仍按原来的预算算。
            TaskControlService.Execution state = stateSupplier.get();
            long used = state.requests() - state.requestAllowance();
            long normalLimit = ExecutionMode.GOAL.is(state.mode()) ? requestBudget : directMaxRequests;
            Checks.isTrue(used < normalLimit + REVIEWER_RESERVED_REQUESTS,
                () -> budgetStop("Goal 核验", "模型请求", used, normalLimit + REVIEWER_RESERVED_REQUESTS));
        } else {
            checkBudget();
        }
        stateCommitter.accept(current -> current.withRequests(current.requests() + 1));
    }

    /** 只有提供方明确报告了缓存命中量才把它记进累计值。 */
    synchronized void addUsage(long elapsedMillis, ModelUsage delta) {
        ModelUsage usage = delta == null ? ModelUsage.unknown() : delta;
        long cachedDelta = usage.cacheReadObserved() ? usage.cachedInputTokens() : 0L;
        stateCommitter.accept(current -> {
            TaskControlService.Usage old = current.usage();
            TaskControlService.CacheUsage nextCache = new TaskControlService.CacheUsage(
                old.cache().cachedInputTokens() + cachedDelta, old.cache().cachedInputAllowance());
            TaskControlService.Usage next = new TaskControlService.Usage(old.inputTokens() + usage.inputTokens(),
                old.outputTokens() + usage.outputTokens(), old.reasoningTokens() + usage.reasoningTokens(),
                old.inputAllowance(), old.outputAllowance(), old.continuationRounds(), nextCache);
            return current.withUsage(current.activeMillis() + elapsedMillis, next);
        });
    }

    /** 所有对话入口都在真正发请求前扣次数，失败了也要算已经花掉的时间。 */
    ModelClient budgetedClient() {
        // 能力与降级由 DelegatingModelClient 统一转发，预算拦截由本包装的 chat/chargeRequest 负责
        return new DelegatingModelClient(model) {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return chat(messages, tools, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> delta) {
                return chat(messages, tools, delta, null);
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> delta,
                Consumer<String> reasoning) {
                chargeRequest(false);
                updateNotifier.run();
                long started = System.nanoTime();
                ModelResponse response = null;
                try {
                    String purpose =
                        ModelRequestScope.current().purpose().isBlank() && isFinalizing() ? "finalization" : null;
                    response = ModelRequestScope.within(purpose, null, false,
                        () -> model.chat(messages, tools, delta, reasoning));
                    return response;
                } finally {
                    // 请求抛错时拿不到用量，计时仍然有效。
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    addUsage(elapsed, response == null ? ModelUsage.unknown() : response.usage());
                }
            }
        };
    }

    /** 子代理复用父任务普通执行预算，不占用 reviewer/finalization 额外预留。 */
    SpawnAgentTool.UsageSink subagentUsageSink() {
        return new SpawnAgentTool.UsageSink() {
            @Override
            public void beforeRequest() {
                chargeRequest(true);
                updateNotifier.run();
            }

            @Override
            public void afterRequest(long activeMillis, ModelUsage usage) {
                addUsage(activeMillis, usage == null ? ModelUsage.unknown() : usage);
            }
        };
    }

    /** 告诉用户具体是哪一项用完了，以及继续后怎么算额度。 */
    private Stop budgetStop(String mode, String metric, long actual, long limit) {
        String reason = mode + "本段" + metric + "已达到 " + actual + "/" + limit + "；已有进度和证据已保存。继续执行会开启新一段额度。";
        return new Stop(RunFailureCode.BUDGET_LIMITED, reason + "\n\n" + budgetWindDown(stateSupplier.get(), reason));
    }

    /** 预算用完时交代做到哪一步、还缺什么，方便下一段接手。 */
    private String budgetWindDown(TaskControlService.Execution state, String reason) {
        TaskControlService.TaskContract task = taskSupplier.get();
        // 把实际跑过的检查单列出来，不把一份计划当成已完成的工作。
        String verification = state.evidence().stream().filter(GoalEvidence::isVerificationAttempt)
            .map(e -> "- " + Objects.toString(e.check(), e.tool()) + " [" + e.status() + "]")
            .reduce((left, right) -> left + "\n" + right).orElse("- 暂无可确认的验证记录");
        String completed = ExecutionPhase.VERIFIED.is(state.phase()) ? "- 当前执行状态已通过核验" : "- 尚无可以宣称完成的必需条件";
        // 有明确缺项就优先交代缺项，避免只留下“预算用完了”。
        String remaining = state.gap().isBlank() ? reason : state.gap();
        String next = state.nextAction().isBlank() ? "继续后先对照缺口执行一个能产生新证据的动作" : state.nextAction();
        return prompts.render("loop/budget-wind-down",
            Map.of("objective", task == null ? "当前任务" : task.originalGoal(), "completedConditions", completed,
                "changedFiles",
                state.changedPaths().isEmpty() ? "- 无"
                    : state.changedPaths().stream().map(path -> "- " + path).collect(Collectors.joining("\n")),
                "verification", verification, "remaining", remaining, "nextAction", next))
            .strip();
    }
}
