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

    /**
     * 执行对抗性推理审查与 Boost 反例核验；提出有效质疑时撤回草稿注入质疑引导继续下一轮
     */
    AgentLoopCompletionEvaluator.PostGateDecision runAdversarialGate(String content, String reasoning, int step,
        LoopContext context, Message draft) {
        if (state.getAdversarialReviewer() == null) {
            return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
        }
        boolean boostMode = state.isBoostMode();
        int maxAdversarialRounds = boostMode ? 2 : 1;
        int maxSteps = state.getConfig().maxSteps();
        String guidance = "";
        String reason = "";
        String challengeBrief = "";

        if (state.getCounterexample() == null) {
            if (state.getAdversarialChallengeRounds() >= maxAdversarialRounds || step >= maxSteps) {
                if (boostMode && step >= maxSteps && state.getAdversarialChallengeRounds() == 0) {
                    state.setAdversarialNote("对抗复核未完成，本轮步骤预算已用尽。");
                }
                return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
            }
            List<Message> runSlice = contextFitter.runMessagesSlice(context.messages());
            int runToolCalls = (int)runSlice.stream().filter(msg -> "tool".equals(msg.role())).count();
            if (!boostMode && !AdversarialReasoningReviewer.shouldReview(state.getActiveGoal(), runToolCalls, content)) {
                return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
            }
            AdversarialReasoningReviewer.ReviewOutcome review =
                runAsyncAdversarialReview(content, reasoning, runSlice, context);
            if (state.getCancellation().cancelled()) {
                state.getRejectedDrafts().add(draft);
                return AgentLoopCompletionEvaluator.PostGateDecision
                    .stop(contextSupport.stopForCancellation(context.messages(), context.events()));
            }
            state.setAdversarialNote("");
            if (review.verdict() != AdversarialReasoningReviewer.Verdict.CHALLENGE_REQUIRED) {
                if (boostMode && review.verdict() != AdversarialReasoningReviewer.Verdict.PASSED) {
                    state.setAdversarialNote(review.verdict() == AdversarialReasoningReviewer.Verdict.SKIPPED
                        ? "对抗复核未完成，等待超时或已中断。" : "对抗复核未完成，未获得有效审查结果。");
                }
                return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
            }
            if (boostMode && review.experiment() != null) {
                int latestInput = Message.lastRealUserTurnIndex(runSlice);
                String requirement = latestInput < 0 ? state.getActiveGoal() : runSlice.get(latestInput).content();
                if (!review.experiment().appliesTo(requirement, context.changedFiles(), context.checks())) {
                    return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
                }
                state.setCounterexample(new CounterexampleTracker(review.experiment()));
                challengeBrief = review.formattedGuidance();
            } else {
                guidance = review.formattedGuidance();
                reason = "对抗性审查提出 " + review.challenges().size() + " 条逻辑质疑，要求回应或修正";
            }
        }

        CounterexampleTracker counterexample = state.getCounterexample();
        if (counterexample != null) {
            String test = counterexample.request.testCommand();
            if (!counterexample.check.isEmpty()
                && state.getCompletionGate().currentPassingTests().contains(counterexample.check)) {
                state.setAdversarialNote(counterexample.source + "　" + counterexample.check);
                return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
            }
            Set<String> available = state.getTools().names();
            boolean canTest = available.contains(ToolNames.SPAWN_AGENT) || available.contains(ToolNames.RUN_COMMAND);
            if (!canTest || step + 2 > maxSteps || state.getAdversarialChallengeRounds() >= maxAdversarialRounds) {
                String gap = !canTest ? "缺少可用验证工具" : "本轮复核预算已用尽";
                String result = counterexample.check.isEmpty() ? "缺少当前版本的定向测试记录 " + test
                    : counterexample.source + "　" + counterexample.check;
                state.setAdversarialNote("反例未通过核验。" + gap + "，" + result + "。");
                return AgentLoopCompletionEvaluator.PostGateDecision.PASS;
            }
            reason = "复核反例，核对当前版本的定向测试记录";
            String probeGuidance = counterexample.request.guidance(available);
            guidance = challengeBrief.isBlank() ? probeGuidance : challengeBrief + "\n\n" + probeGuidance;
            if (state.getAdversarialChallengeRounds() > 0) {
                guidance += counterexample.check.isEmpty() ? "\n尚无匹配的工具检查记录，文字说明不能替代实测。"
                    : "\n上次实测记录　" + counterexample.source + "　" + counterexample.check;
            }
        }

        int challengeRound = state.incrementAdversarialChallengeRounds();
        state.reopenForFix("对抗性审查提出逻辑质疑，交回规划模型重新核验");
        contextSupport.rejectDraftForContinuation(context, draft, true);
        context.runtimeGuidance().add(guidance);
        context.events().accept(new RunContinued(challengeRound, maxAdversarialRounds, reason));
        state.safeCheckpoint(context.checkpoint(), context.messages());
        return AgentLoopCompletionEvaluator.PostGateDecision.CONTINUE;
    }

    private AdversarialReasoningReviewer.ReviewOutcome runAsyncAdversarialReview(String content, String reasoning,
        List<Message> runSlice, LoopContext context) {
        RecordHypothesisTool hypotheses = state.getHypotheses();
        AdversarialReasoningReviewer.EvidencePacket packet = AdversarialReasoningReviewer.buildPacket(
            state.getActiveGoal(), content, reasoning, runSlice, context.changedFiles(), context.checks(),
            hypotheses == null ? "" : hypotheses.reviewNotes());
        if (state.isBoostMode()) {
            packet = packet.forBoost(state.getAdversarialChanges(), state.getTools().names());
        }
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

    private long adversarialReviewTimeoutSeconds() {
        long defaultSeconds = state.isBoostMode() ? 90L : 45L;
        long configured = Long.getLong("pilot.loop.adversarial-timeout-seconds", defaultSeconds);
        return Math.max(5L, Math.min(300L, configured));
    }
}
