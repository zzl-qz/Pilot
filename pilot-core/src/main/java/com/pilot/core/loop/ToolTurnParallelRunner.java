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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.ToolResults;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 并行工具批执行器：在虚拟线程中并发运行互不冲突的工具批，使用私有锁串行化事件投递与插话抢占，并严格按原始调用顺序回填结果
 */
@Slf4j
class ToolTurnParallelRunner {

    /**
     * 单批并行执行的汇总结果
     */
    @Getter
    static class BatchResult {

        private final List<ToolExecutor.Outcome> outcomes; // 已按序记录的各工具执行结果
        private final Message correction; // 并行期间捕获到的用户插话消息（可空）
        private final boolean cancelled; // 本批执行是否因取消而终止

        BatchResult(List<ToolExecutor.Outcome> outcomes, Message correction, boolean cancelled) {
            this.outcomes = outcomes;
            this.correction = correction;
            this.cancelled = cancelled;
        }
    }

    private static final long POLL_INTERVAL_MS = 200L; // 等待单个并发结果时轮询取消标记的间隔毫秒数
    private static final long SHUTDOWN_AWAIT_SECONDS = 2L; // 强制关闭虚拟线程池时的最大等待秒数

    private final ToolTurn.Runtime runtime; // 工具批运行期依赖集合
    private final Object eventLock = new Object(); // 私有锁：串行化并行工作线程推送会话事件
    private final Object pendingInputLock = new Object(); // 私有锁：串行化并行工作线程抢占一次性用户插话

    ToolTurnParallelRunner(ToolTurn.Runtime runtime) {
        this.runtime = runtime;
    }

    /**
     * 并发提交整批工具调用，按原始顺序回收并记账；遇到取消立即中断在途任务并补齐跳过消息
     */
    BatchResult executeBatch(List<ToolCall> calls, List<Message> messages, Consumer<SessionEvent> events) {
        List<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        AtomicReference<Message> correctionDuringBatch = new AtomicReference<>();
        Consumer<SessionEvent> serializedEvents = event -> {
            synchronized (eventLock) {
                events.accept(event);
            }
        };
        Supplier<String> parallelStartGuard = buildParallelStartGuard(correctionDuringBatch);
        // 策略预检在主线程统一完成，避免并发调用非线程安全的 ExecutionPolicy
        List<Boolean> permitted = evaluatePolicyForBatch(calls);
        boolean cancelledDuringBatch = false;
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ToolExecutor.Outcome>> futures =
                submitParallelTasks(calls, permitted, workers, serializedEvents, parallelStartGuard);
            for (int index = 0; index < calls.size(); index++) {
                if (runtime.cancellation().cancelled()) {
                    workers.shutdownNow();
                    ToolTurn.skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
                    cancelledDuringBatch = true;
                    break;
                }
                AtomicBoolean cancelledWait = new AtomicBoolean(false);
                ToolExecutor.Outcome outcome =
                    awaitParallelOutcome(calls.get(index), futures.get(index), workers, cancelledWait);
                if (cancelledWait.get()) {
                    ToolTurn.skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
                    cancelledDuringBatch = true;
                    break;
                }
                stepOutcomes.add(outcome);
                runtime.callbacks().recorded().accept(calls.get(index), outcome);
            }
            if (!cancelledDuringBatch && runtime.cancellation().cancelled()) {
                cancelledDuringBatch = true;
            }
        } finally {
            shutdownWorkers(workers);
        }
        return new BatchResult(stepOutcomes, correctionDuringBatch.get(), cancelledDuringBatch);
    }

    private Supplier<String> buildParallelStartGuard(AtomicReference<Message> correctionDuringBatch) {
        return () -> {
            if (runtime.cancellation().cancelledBeforeTool()) {
                return "运行已暂停或取消，本次调用未执行。";
            }
            synchronized (pendingInputLock) {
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
    }

    private List<Boolean> evaluatePolicyForBatch(List<ToolCall> calls) {
        List<Boolean> permitted = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            boolean allow = runtime.policy() == null || runtime.policy().permits(call);
            permitted.add(allow);
            if (allow && runtime.policy() != null) {
                runtime.policy().beforeTool(call);
            }
        }
        return permitted;
    }

    private List<Future<ToolExecutor.Outcome>> submitParallelTasks(List<ToolCall> calls, List<Boolean> permitted,
        ExecutorService workers, Consumer<SessionEvent> serializedEvents, Supplier<String> parallelStartGuard) {
        Supplier<AutoCloseable> workerScope =
            runtime.parallel() == null || runtime.parallel().workerScope() == null ? () -> () -> {
            } : runtime.parallel().workerScope();
        List<Future<ToolExecutor.Outcome>> futures = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            if (!permitted.get(index)) {
                futures.add(CompletableFuture.completedFuture(new ToolExecutor.Outcome(call.name(),
                    ToolResults.skipped(runtime.policy().denialReason(call)), null, null)));
            } else {
                futures.add(workers.submit(() -> {
                    try (AutoCloseable scope = workerScope.get()) {
                        return runtime.tools().execute(call, serializedEvents, parallelStartGuard);
                    }
                }));
            }
        }
        return futures;
    }

    private ToolExecutor.Outcome awaitParallelOutcome(ToolCall call, Future<ToolExecutor.Outcome> future,
        ExecutorService workers, AtomicBoolean cancelledWait) {
        while (true) {
            if (runtime.cancellation().cancelled()) {
                workers.shutdownNow();
                cancelledWait.set(true);
                return null;
            }
            try {
                return future.get(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                log.trace("Waiting for parallel tool call {}", call.name(), timeout);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workers.shutdownNow();
                if (runtime.cancellation().cancelled()) {
                    cancelledWait.set(true);
                    return null;
                }
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (CancellationException cancelError) {
                log.debug("Parallel tool call {} cancelled", call.name(), cancelError);
                if (runtime.cancellation().cancelled()) {
                    cancelledWait.set(true);
                    return null;
                }
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (ExecutionException executionError) {
                Throwable cause = executionError.getCause() == null ? executionError : executionError.getCause();
                if (ToolTurn.isFatal(cause)) {
                    throw (Error)cause;
                }
                if (cause instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    if (runtime.cancellation().cancelled()) {
                        cancelledWait.set(true);
                        return null;
                    }
                    return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
                }
                if (runtime.cancellation().cancelled()) {
                    cancelledWait.set(true);
                    return null;
                }
                log.error("Parallel tool call {} failed unexpectedly", call.name(), cause);
                String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                return new ToolExecutor.Outcome(call.name(),
                    ToolResults.ERROR + ": 工具执行异常（" + cause.getClass().getSimpleName() + "）：" + detail, null, null);
            }
        }
    }

    private static void shutdownWorkers(ExecutorService workers) {
        workers.shutdownNow();
        try {
            if (!workers.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("并行工具线程池在 2s 内未完全退出，已强制放弃等待以避免阻塞主循环");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
