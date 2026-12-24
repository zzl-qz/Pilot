package com.pilot.core.loop;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.pilot.core.event.RunContinued;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.AdversarialReasoningReviewer;
import com.pilot.core.tool.agent.RecordHypothesisTool;

import lombok.extern.slf4j.Slf4j;

/**
 * 异步对抗性审查门禁协作者：独立于主对话历史核对证据漏洞，并在 Boost 模式下驱动反例实验实测验证
 */
@Slf4j
class AgentLoopAdversarialGate {

    private final AgentLoopState state; // 共享循环状态容器
    private final LoopContextFitter contextFitter; // 本轮消息切片提供者
    private final AgentLoopContextSupport contextSupport; // 上下文与草稿撤回支撑

    AgentLoopAdversarialGate(AgentLoopState state, LoopContextFitter contextFitter,
        AgentLoopContextSupport contextSupport) {
        this.state = state;
        this.contextFitter = contextFitter;
        this.contextSupport = contextSupport;
    }

    // 单次对抗复核的推进方案：要么直接放行/停止，要么带质疑引导打回重做
    private static class ChallengePlan {

        private final AgentLoopCompletionEvaluator.PostGateDecision immediate; // 非空时直接结束门禁（放行或取消停机）
        private final String guidance; // 注入给主模型的质疑/反例核验指令
        private final String reason; // 展示在继续事件里的简短打回原因
        private final String challengeBrief; // 首轮质疑摘要，给 Boost 反例引导拼接用

        private ChallengePlan(AgentLoopCompletionEvaluator.PostGateDecision immediate, String guidance, String reason,
            String challengeBrief) {
            this.immediate = immediate;
            this.guidance = guidance;
            this.reason = reason;
            this.challengeBrief = challengeBrief;
        }

        static ChallengePlan immediate(AgentLoopCompletionEvaluator.PostGateDecision decision) {
            return new ChallengePlan(decision, "", "", "");
        }

        static ChallengePlan continueWith(String guidance, String reason, String challengeBrief) {
            return new ChallengePlan(null, guidance, reason, challengeBrief);
        }
    }

    /**
     * 执行对抗性推理审查与 Boost 反例核验；提出有效质疑时撤回草稿注入质疑引导继续下一轮
     */
    AgentLoopCompletionEvaluator.PostGateDecision runAdversarialGate(String content, String reasoning, int step,
        LoopContext context, Message draft) {
        if (state.getAdversarialReviewer() == null) return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
        boolean boostMode = state.isBoostMode();
        int maxAdversarialRounds = boostMode ? 2 : 1;
        int maxSteps = state.getConfig().maxSteps();

        // 还没挂起反例实验时先发起一轮独立审查；已有反例在跑就直接进入反例核验
        ChallengePlan plan = state.getCounterexample() == null
            ? evaluateInitialChallenge(content, reasoning, step, maxSteps, maxAdversarialRounds, boostMode, context,
                draft)
            : ChallengePlan.continueWith("", "", "");
        if (plan.immediate != null) return plan.immediate;

        // Boost 模式下若触发了反例实验，必须等定向测试真跑过才放行
        if (state.getCounterexample() != null) {
            plan = evaluateCounterexample(state.getCounterexample(), step, maxSteps, maxAdversarialRounds,
                plan.challengeBrief);
            if (plan.immediate != null) return plan.immediate;
        }

        // 质疑成立：把刚准备交卷的草稿撤回来，带着质疑指令让主模型重新核验
        int challengeRound = state.incrementAdversarialChallengeRounds();
        state.reopenForFix("对抗性审查提出逻辑质疑，交回规划模型重新核验");
        contextSupport.rejectDraftForContinuation(context, draft, true);
        context.runtimeGuidance().add(plan.guidance);
        context.events().accept(new RunContinued(challengeRound, maxAdversarialRounds, plan.reason));
        state.safeCheckpoint(context.checkpoint(), context.messages());
        return AgentLoopCompletionEvaluator.PostGateDecision.CONTINUE;
    }

    /**
     * 发起首轮对抗审查：检查预算与触发门槛，异步等审查结果并决定放行、打回或启动反例实验
     */
    private ChallengePlan evaluateInitialChallenge(String content, String reasoning, int step, int maxSteps,
        int maxAdversarialRounds, boolean boostMode, LoopContext context, Message draft) {
        // 超过复核轮数或步数见底就不再强行拉起对抗，免得把最后一步耗死
        if (state.getAdversarialChallengeRounds() >= maxAdversarialRounds || step >= maxSteps) {
            recordBudgetExhaustedNote(boostMode, step, maxSteps);
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }

        // 普通模式按启发式门槛过滤掉简单问答，Boost 模式全量复核
        List<Message> runSlice = contextFitter.runMessagesSlice(context.messages());
        int runToolCalls = (int)runSlice.stream().filter(msg -> "tool".equals(msg.role())).count();
        if (!boostMode && !AdversarialReasoningReviewer.shouldReview(state.getActiveGoal(), runToolCalls, content)) {
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }

        // 跑异步审查，期间如果用户点了取消，立刻把草稿作废并退出
        AdversarialReasoningReviewer.ReviewOutcome review =
            runAsyncAdversarialReview(content, reasoning, runSlice, context);
        if (state.getCancellation().cancelled()) {
            state.getRejectedDrafts().add(draft);
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision
                .stop(contextSupport.stopForCancellation(context.messages(), context.events())));
        }

        // 审查没挑出毛病就放行；Boost 模式若附带了反例实验方案，先登记下来等下一段核验
        state.setAdversarialNote("");
        if (review.verdict() != AdversarialReasoningReviewer.Verdict.CHALLENGE_REQUIRED) {
            recordNonChallengeNote(boostMode, review.verdict());
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }
        if (boostMode && review.experiment() != null) {
            return activateBoostCounterexample(runSlice, context, review);
        }
        String reason = "对抗性审查提出 " + review.challenges().size() + " 条逻辑质疑，要求回应或修正";
        return ChallengePlan.continueWith(review.formattedGuidance(), reason, "");
    }

    /**
     * Boost 模式因步数用尽跳过了首次对抗时，记一条提示贴在最终答复末尾
     */
    private void recordBudgetExhaustedNote(boolean boostMode, int step, int maxSteps) {
        if (boostMode && step >= maxSteps && state.getAdversarialChallengeRounds() == 0) {
            state.setAdversarialNote("对抗复核未完成，本轮步骤预算已用尽。");
        }
    }

    /**
     * Boost 模式对抗审查超时或失败（非通过）时，补记一条透明说明免得用户误以为已复核
     */
    private void recordNonChallengeNote(boolean boostMode, AdversarialReasoningReviewer.Verdict verdict) {
        if (!boostMode || verdict == AdversarialReasoningReviewer.Verdict.PASSED) return;
        state.setAdversarialNote(verdict == AdversarialReasoningReviewer.Verdict.SKIPPED
            ? "对抗复核未完成，等待超时或已中断。" : "对抗复核未完成，未获得有效审查结果。");
    }

    /**
     * 校验审查器给出的反例实验是否切题，切题则挂上 CounterexampleTracker 准备追踪实测
     */
    private ChallengePlan activateBoostCounterexample(List<Message> runSlice, LoopContext context,
        AdversarialReasoningReviewer.ReviewOutcome review) {
        int latestInput = Message.lastRealUserTurnIndex(runSlice);
        String requirement = latestInput < 0 ? state.getActiveGoal() : runSlice.get(latestInput).content();
        if (!review.experiment().appliesTo(requirement, context.changedFiles(), context.checks())) {
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }
        state.setCounterexample(new CounterexampleTracker(review.experiment()));
        return ChallengePlan.continueWith("", "", review.formattedGuidance());
    }

    /**
     * 核对挂起的反例实验是否已有当前版本通过记录；没通过且还有工具和步数预算，就继续催主模型实测
     */
    private ChallengePlan evaluateCounterexample(CounterexampleTracker counterexample, int step, int maxSteps,
        int maxAdversarialRounds, String challengeBrief) {
        // 对应的定向测试已在当前版本通过，记下实测来源后直接放行
        String test = counterexample.request.testCommand();
        if (!counterexample.check.isEmpty()
            && state.getCompletionGate().currentPassingTests().contains(counterexample.check)) {
            state.setAdversarialNote(counterexample.source + "　" + counterexample.check);
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }

        // 缺执行工具或步数至少不够“跑一次命令+给一次答复”时，不再卡死，直接标明未核验并放行
        Set<String> available = state.getTools().names();
        boolean canTest = available.contains(ToolNames.SPAWN_AGENT) || available.contains(ToolNames.RUN_COMMAND);
        if (!canTest || step + 2 > maxSteps || state.getAdversarialChallengeRounds() >= maxAdversarialRounds) {
            String gap = !canTest ? "缺少可用验证工具" : "本轮复核预算已用尽";
            String result = counterexample.check.isEmpty() ? "缺少当前版本的定向测试记录 " + test
                : counterexample.source + "　" + counterexample.check;
            state.setAdversarialNote("反例未通过核验。" + gap + "，" + result + "。");
            return ChallengePlan.immediate(AgentLoopCompletionEvaluator.PostGateDecision.PASS);
        }

        // 拼出反例实测引导；如果是第二次催办，顺带把上次缺记录或旧实测贴上去防模型光靠嘴硬
        String probeGuidance = counterexample.request.guidance(available);
        String guidance = challengeBrief.isBlank() ? probeGuidance : challengeBrief + "\n\n" + probeGuidance;
        if (state.getAdversarialChallengeRounds() > 0) {
            guidance += counterexample.check.isEmpty() ? "\n尚无匹配的工具检查记录，文字说明不能替代实测。"
                : "\n上次实测记录　" + counterexample.source + "　" + counterexample.check;
        }
        return ChallengePlan.continueWith(guidance, "复核反例，核对当前版本的定向测试记录", challengeBrief);
    }

    /**
     * 打包证据并异步执行对抗审查，采用 50ms 短轮询等待以便用户取消或超时能立刻中止
     */
    private AdversarialReasoningReviewer.ReviewOutcome runAsyncAdversarialReview(String content, String reasoning,
        List<Message> runSlice, LoopContext context) {
        // 先组装证据包（目标、草稿、工具历史、改动和假设），Boost 模式再带上完整 diff 和可用工具列表
        RecordHypothesisTool hypotheses = state.getHypotheses();
        AdversarialReasoningReviewer.EvidencePacket packet = AdversarialReasoningReviewer.buildPacket(
            state.getActiveGoal(), content, reasoning, runSlice, context.changedFiles(), context.checks(),
            hypotheses == null ? "" : hypotheses.reviewNotes());
        if (state.isBoostMode()) {
            packet = packet.forBoost(state.getAdversarialChanges(), state.getTools().names());
        }

        // 启动异步审查并按 50ms 切片轮询，避免阻塞主循环线程无法响应用户取消
        AtomicBoolean timedOut = new AtomicBoolean(false);
        CompletableFuture<AdversarialReasoningReviewer.ReviewOutcome> future =
            state.getAdversarialReviewer().reviewAsync(packet, timedOut::get);
        long timeoutSeconds = adversarialReviewTimeoutSeconds();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!future.isDone()) {
            if (state.getCancellation().cancelled() || System.nanoTime() >= deadlineNanos) {
                timedOut.set(true);
                future.cancel(true);
                return AdversarialReasoningReviewer.ReviewOutcome.skipped("cancelled_or_timeout");
            }
            try {
                future.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                // 短超时轮询以保证用户取消时立即退出
                log.trace("对抗性审查等待中: {}", timeout.getClass().getSimpleName());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                timedOut.set(true);
                future.cancel(true);
                return AdversarialReasoningReviewer.ReviewOutcome.skipped("interrupted");
            } catch (ExecutionException error) {
                return AdversarialReasoningReviewer.ReviewOutcome.failed(error.getMessage());
            }
        }
        return future.getNow(AdversarialReasoningReviewer.ReviewOutcome.skipped("empty"));
    }

    /**
     * 读取对抗审查超时秒数（默认普通 45s、Boost 90s），钳位在 5s~300s 之间防配坏
     */
    private long adversarialReviewTimeoutSeconds() {
        long defaultSeconds = state.isBoostMode() ? 90L : 45L;
        long configured = Long.getLong("pilot.loop.adversarial-timeout-seconds", defaultSeconds);
        return Math.max(5L, Math.min(300L, configured));
    }
}
