package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolResults;

/**
 * 一批工具调用的执行：串行/并行调度、取消与用户纠正的打断、结果按请求顺序写回。
 *
 * <p>只负责“怎么执行”；工具结果的记账（完成门、受影响路径、图片、相位提示）通过回调交回
 * {@link AgentLoop}，避免把循环的共享状态搬进来。
 */
final class ToolTurn {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolTurn.class);
    private static final int MAX_PARALLEL_READS = 10;

    record Result(List<ToolExecutor.Outcome> outcomes, boolean interrupted, AgentLoop.Result cancelled) {
    }

    record Parallel(List<ToolExecutor.Outcome> outcomes, Message correction) {
    }

    record Callbacks(BiConsumer<ToolCall, ToolExecutor.Outcome> recorded, Consumer<Message> steering,
        Consumer<List<ToolExecutor.Outcome>> finished, Runnable interrupted, Supplier<AgentLoop.Result> cancelled) {
    }

    record Runtime(ToolExecutor tools, Cancellation cancellation, Supplier<Message> pendingInput,
        ExecutionPolicy policy, Predicate<ToolCall> parallelSafe, boolean parallelPrecheck, Callbacks callbacks) {
    }

    private final Runtime runtime;
    private final LoopContext context;

    ToolTurn(Runtime runtime, LoopContext context) {
        this.runtime = runtime;
        this.context = context;
    }

    Result run(List<ToolCall> calls) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        ArrayList<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        boolean interrupted = false;
        int index = 0;
        while (index < calls.size() && !interrupted) {
            if (runtime.cancellation().cancelledBeforeTool()) {
                skipCalls(messages, calls, index, "运行已暂停或取消，本次调用未执行。");
                return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
            }
            Message nextCorrection = runtime.pendingInput().get();
            if (nextCorrection != null && nextCorrection.hasInput()) {
                interruptBatchForSteering(calls, index, nextCorrection);
                interrupted = true;
                break;
            }
            int group = parallelRun(calls, index);
            if (group > 1) {
                Parallel batch = executeParallelReads(calls.subList(index, index + group), messages, events);
                stepOutcomes.addAll(batch.outcomes());
                if (batch.correction() != null && batch.correction().hasInput()) {
                    interruptBatchForSteering(calls, index + group, batch.correction());
                    interrupted = true;
                }
                index += group;
                continue;
            }
            ToolCall call = calls.get(index);
            ToolStartGuard startGuard = new ToolStartGuard(runtime.cancellation(), runtime.pendingInput());
            ToolExecutor.Outcome outcome = executeSingleTool(call, events, startGuard);
            stepOutcomes.add(outcome);
            runtime.callbacks().recorded().accept(call, outcome);
            if (startGuard.correction() != null && startGuard.correction().hasInput()) {
                // 审批期间的纠正也要先补齐整批 tool 结果，再追加 user 消息。
                interruptBatchForSteering(calls, index + 1, startGuard.correction());
                interrupted = true;
                break;
            }
            index++;
        }
        runtime.callbacks().finished().accept(stepOutcomes);
        return new Result(stepOutcomes, interrupted, null);
    }

    private void interruptBatchForSteering(List<ToolCall> calls, int skipFrom, Message correction) {
        skipCalls(context.messages(), calls, skipFrom, "用户已纠正当前任务，本次调用未执行，请重新规划。");
        runtime.callbacks().steering().accept(correction);
        runtime.callbacks().interrupted().run();
    }

    private ToolExecutor.Outcome executeSingleTool(ToolCall call, Consumer<SessionEvent> events,
        ToolStartGuard startGuard) {
        ExecutionPolicy policy = runtime.policy();
        if (policy != null && !policy.permits(call)) {
            return new ToolExecutor.Outcome(call.name(), ToolResults.skipped(policy.denialReason(call)), null, null);
        }
        if (policy != null) {
            policy.beforeTool(call);
        }
        try {
            return runtime.tools().execute(call, events, startGuard);
        } catch (Throwable executionError) {
            if (fatal(executionError)) {
                throw (Error)executionError;
            }
            if (runtime.cancellation().cancelled()) {
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            }
            LOGGER.error("Unexpected tool execution error in {}", call.name(), executionError);
            String detail = executionError.getMessage() == null ? executionError.getClass().getSimpleName()
                : executionError.getMessage();
            return new ToolExecutor.Outcome(call.name(),
                ToolResults.ERROR + ": 工具执行异常（" + executionError.getClass().getSimpleName() + "）：" + detail, null,
                null);
        }
    }

    /** 工具边界只隔离普通错误；JVM 级错误仍要终止进程。 */
    private static boolean fatal(Throwable error) {
        return error instanceof VirtualMachineError || error instanceof ThreadDeath;
    }

    /** 从下标开始，连续可并行的调用有几个。写文件、打补丁和命令返回 1，单独执行。 */
    private int parallelRun(List<ToolCall> calls, int from) {
        if (!runtime.parallelPrecheck() || !runtime.parallelSafe().test(calls.get(from))) {
            return 1;
        }
        int count = 0;
        for (int index = from; index < calls.size() && count < MAX_PARALLEL_READS; index++) {
            if (!runtime.parallelSafe().test(calls.get(index))) {
                break;
            }
            count++;
        }
        return count;
    }

    /** 虚拟线程只并行执行只读调用；结果仍按请求顺序记录，保持消息协议顺序。 */
    private Parallel executeParallelReads(List<ToolCall> calls, List<Message> messages, Consumer<SessionEvent> events) {
        List<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        AtomicReference<Message> correctionDuringBatch = new AtomicReference<>();
        Consumer<SessionEvent> serializedEvents = event -> {
            synchronized (events) {
                events.accept(event);
            }
        };
        Supplier<String> parallelStartGuard = () -> {
            if (runtime.cancellation().cancelledBeforeTool()) {
                return "运行已暂停或取消，本次调用未执行。";
            }
            synchronized (runtime.pendingInput()) {
                if (correctionDuringBatch.get() != null && correctionDuringBatch.get().hasInput()) {
                    return "用户已纠正当前任务，本次调用未执行，请重新规划。";
                }
                Message queuedCorrection = runtime.pendingInput().get();
                if (queuedCorrection != null && queuedCorrection.hasInput()) {
                    correctionDuringBatch.set(queuedCorrection);
                    return "用户已纠正当前任务，本次调用未执行，请重新规划。";
                }
            }
            return runtime.cancellation().cancelledBeforeTool() ? "运行已暂停或取消，本次调用未执行。" : null;
        };
        List<Boolean> permitted = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            boolean allow = runtime.policy() == null || runtime.policy().permits(call);
            permitted.add(allow);
            if (allow && runtime.policy() != null) {
                runtime.policy().beforeTool(call);
            }
        }
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ToolExecutor.Outcome>> futures = new ArrayList<>(calls.size());
            for (int index = 0; index < calls.size(); index++) {
                ToolCall call = calls.get(index);
                if (!permitted.get(index)) {
                    futures.add(CompletableFuture.completedFuture(new ToolExecutor.Outcome(call.name(),
                        ToolResults.skipped(runtime.policy().denialReason(call)), null, null)));
                } else {
                    futures
                        .add(workers.submit(() -> runtime.tools().execute(call, serializedEvents, parallelStartGuard)));
                }
            }
            for (int index = 0; index < calls.size(); index++) {
                ToolExecutor.Outcome outcome = awaitParallelOutcome(calls.get(index), futures.get(index), workers);
                stepOutcomes.add(outcome);
                runtime.callbacks().recorded().accept(calls.get(index), outcome);
            }
        } finally {
            workers.shutdownNow();
            try {
                if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                    LOGGER.warn("并行工具线程池在 2s 内未完全退出，已强制放弃等待以避免阻塞主循环");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return new Parallel(stepOutcomes, correctionDuringBatch.get());
    }

    /** 感知取消/暂停并立即中断仍在运行的并行子代理/工具线程，避免 join/close 死等。 */
    private ToolExecutor.Outcome awaitParallelOutcome(ToolCall call, Future<ToolExecutor.Outcome> future,
        ExecutorService workers) {
        while (true) {
            if (runtime.cancellation().cancelled()) {
                workers.shutdownNow();
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("运行已暂停或取消，工具执行已中止。"), null, null);
            }
            try {
                return future.get(200, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // 继续轮询取消/暂停信号
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workers.shutdownNow();
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (CancellationException cancelError) {
                LOGGER.debug("Parallel tool call {} cancelled", call.name(), cancelError);
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (ExecutionException executionError) {
                Throwable cause = executionError.getCause() == null ? executionError : executionError.getCause();
                if (fatal(cause)) {
                    throw (Error)cause;
                }
                if (cause instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
                }
                if (runtime.cancellation().cancelled()) {
                    return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
                }
                LOGGER.error("Parallel tool call {} failed unexpectedly", call.name(), cause);
                String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                return new ToolExecutor.Outcome(call.name(),
                    ToolResults.ERROR + ": 工具执行异常（" + cause.getClass().getSimpleName() + "）：" + detail, null, null);
            }
        }
    }

    /** assistant 的每个 tool_call 都必须有对应结果，否则暂停后继续跑会被模型协议拒绝。 */
    static void skipCalls(List<Message> messages, List<ToolCall> calls, int from, String reason) {
        for (int index = from; index < calls.size(); index++) {
            messages.add(Message.tool(calls.get(index).callId(), ToolResults.skipped(reason)));
        }
    }
}
