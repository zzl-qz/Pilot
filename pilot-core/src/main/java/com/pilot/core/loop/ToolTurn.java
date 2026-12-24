package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.ToolTurnParallelRunner.BatchResult;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolResults;

import lombok.extern.slf4j.Slf4j;

/**
 * 单轮工具批调度器：编排只读/不冲突写工具的并行批与其余工具的串行执行，遇到取消或用户插话时立即刹停，
 * 并为未执行的 tool_call 补齐跳过回复以保持消息历史协议合法
 */
@Slf4j
class ToolTurn {

    static final int MAX_PARALLEL_READS = 16; // 单批并行工具执行的最大并发数

    record Result(List<ToolExecutor.Outcome> outcomes, boolean interrupted, AgentLoop.Result cancelled) {
    }

    record Callbacks(BiConsumer<ToolCall, ToolExecutor.Outcome> recorded, Consumer<Message> steering,
        Consumer<List<ToolExecutor.Outcome>> finished, Runnable interrupted, Supplier<AgentLoop.Result> cancelled) {
    }

    record ParallelPolicy(boolean precheck, Predicate<ToolCall> parallelSafe,
        Function<ToolCall, Set<String>> writeTargets, Supplier<AutoCloseable> workerScope) {
        static ParallelPolicy readOnly(boolean precheck, Predicate<ToolCall> parallelSafe) {
            return new ParallelPolicy(precheck, parallelSafe, ignored -> Set.of(), () -> () -> {
            });
        }
    }

    record Runtime(ToolExecutor tools, Cancellation cancellation, Supplier<Message> pendingInput,
        ExecutionPolicy policy, ParallelPolicy parallel, Callbacks callbacks) {
    }

    private final Runtime runtime; // 工具批运行期依赖集合
    private final LoopContext context; // 当前循环对话历史与事件上下文
    private final ToolTurnParallelRunner parallelRunner; // 并行工具批执行器

    ToolTurn(Runtime runtime, LoopContext context) {
        this.runtime = runtime;
        this.context = context;
        this.parallelRunner = new ToolTurnParallelRunner(runtime);
    }

    /**
     * 按模型返回顺序跑完本批工具调用：每步先检查取消与用户插话，可合并并行批则并发执行，否则逐个串行执行
     */
    Result run(List<ToolCall> calls) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        ArrayList<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        boolean interrupted = false;
        int index = 0;

        while (index < calls.size() && !interrupted) {
            // 开跑前先检查取消，立即为剩余调用补齐跳过结果
            if (runtime.cancellation().cancelledBeforeTool()) {
                skipCalls(messages, calls, index, "运行已暂停或取消，本次调用未执行。");
                return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
            }

            // 再检查用户是否插话纠正，若已插话则停止旧批次并追加新要求
            Message nextCorrection = runtime.pendingInput().get();
            if (nextCorrection != null && nextCorrection.hasInput()) {
                interruptBatchForSteering(calls, index, nextCorrection);
                interrupted = true;
                break;
            }

            int group = ToolTurnParallelPlanner.parallelRun(calls, index, runtime.parallel());
            BatchStep step = group > 1
                ? runParallelBatch(calls, index, group, messages, events, stepOutcomes)
                : runSingleCall(calls, index, events, stepOutcomes);
            if (step == BatchStep.CANCELLED) {
                return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
            }
            if (step == BatchStep.INTERRUPTED) {
                interrupted = true;
                break;
            }
            index += Math.max(1, group);
        }

        runtime.callbacks().finished().accept(stepOutcomes);
        return new Result(stepOutcomes, interrupted, null);
    }

    private enum BatchStep {
        CONTINUE,
        INTERRUPTED,
        CANCELLED
    }

    /**
     * 跑一组可并行的连续工具调用；遇到取消或插话时给后面没排进这批的调用补 skipped
     */
    private BatchStep runParallelBatch(List<ToolCall> calls, int index, int group, List<Message> messages,
        Consumer<SessionEvent> events, List<ToolExecutor.Outcome> stepOutcomes) {
        BatchResult batch = parallelRunner.executeBatch(calls.subList(index, index + group), messages, events);
        stepOutcomes.addAll(batch.getOutcomes());
        if (batch.isCancelled()) {
            skipCalls(messages, calls, index + group, "运行已暂停或取消，本次调用未执行。");
            return BatchStep.CANCELLED;
        }
        if (batch.getCorrection() != null && batch.getCorrection().hasInput()) {
            interruptBatchForSteering(calls, index + group, batch.getCorrection());
            return BatchStep.INTERRUPTED;
        }
        return BatchStep.CONTINUE;
    }

    /**
     * 串行跑单个工具调用并记账；若执行前刚抓到用户插话，立刻给后面剩余调用补跳过并中断本批
     */
    private BatchStep runSingleCall(List<ToolCall> calls, int index, Consumer<SessionEvent> events,
        List<ToolExecutor.Outcome> stepOutcomes) {
        ToolCall call = calls.get(index);
        ToolStartGuard startGuard = new ToolStartGuard(runtime.cancellation(), runtime.pendingInput());
        ToolExecutor.Outcome outcome = executeSingleTool(call, events, startGuard);
        stepOutcomes.add(outcome);
        runtime.callbacks().recorded().accept(call, outcome);
        if (startGuard.correction() != null && startGuard.correction().hasInput()) {
            interruptBatchForSteering(calls, index + 1, startGuard.correction());
            return BatchStep.INTERRUPTED;
        }
        return BatchStep.CONTINUE;
    }

    /**
     * 为从指定下标起未执行的工具补齐跳过回复，避免缺失对应 tool_call_id 导致后续模型请求报错
     */
    static void skipCalls(List<Message> messages, List<ToolCall> calls, int from, String reason) {
        for (int index = from; index < calls.size(); index++) {
            messages.add(Message.tool(calls.get(index).callId(), ToolResults.skipped(reason)));
        }
    }

    /**
     * 工具边界仅隔离普通异常；JVM 级致命错误必须向外传播
     */
    static boolean isFatal(Throwable error) {
        return error instanceof VirtualMachineError || error instanceof ThreadDeath;
    }

    /**
     * 收到用户插话后三步收场：给未跑的工具补 skipped、把插话追加进历史、重置旧路线的重复计数
     */
    private void interruptBatchForSteering(List<ToolCall> calls, int skipFrom, Message correction) {
        skipCalls(context.messages(), calls, skipFrom, "用户已纠正当前任务，本次调用未执行，请重新规划。");
        runtime.callbacks().steering().accept(correction);
        runtime.callbacks().interrupted().run();
    }

    /**
     * 跑单次工具调用并兜底隔离非致命异常：策略拒绝直接 skipped，JVM 致命错透传，取消按中断跳过
     */
    private ToolExecutor.Outcome executeSingleTool(ToolCall call, Consumer<SessionEvent> events,
        ToolStartGuard startGuard) {
        // 先过执行策略放行检查，不让跑就直接返回 skipped 并带上策略理由
        ExecutionPolicy policy = runtime.policy();
        if (policy != null && !policy.permits(call)) {
            return new ToolExecutor.Outcome(call.name(), ToolResults.skipped(policy.denialReason(call)), null, null);
        }
        if (policy != null) {
            policy.beforeTool(call);
        }

        // 真正调工具并兜底异常：OOM 等 JVM 致命错放行上抛，取消中断转 skipped，其余转 ERROR 文本回喂模型
        try {
            return runtime.tools().execute(call, events, startGuard);
        } catch (Throwable executionError) {
            if (isFatal(executionError)) {
                throw (Error)executionError;
            }
            if (runtime.cancellation().cancelled()) {
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            }
            log.error("Unexpected tool execution error in {}", call.name(), executionError);
            String detail = executionError.getMessage() == null ? executionError.getClass().getSimpleName()
                : executionError.getMessage();
            return new ToolExecutor.Outcome(call.name(),
                ToolResults.ERROR + ": 工具执行异常（" + executionError.getClass().getSimpleName() + "）：" + detail, null,
                null);
        }
    }
}
