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
        boolean cancelledDuringBatch;
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ToolExecutor.Outcome>> futures =
                submitParallelTasks(calls, permitted, workers, serializedEvents, parallelStartGuard);
            cancelledDuringBatch = collectBatchOutcomes(calls, messages, futures, workers, stepOutcomes);
        } finally {
            shutdownWorkers(workers);
        }
        return new BatchResult(stepOutcomes, correctionDuringBatch.get(), cancelledDuringBatch);
    }

    /**
     * 按原始调用下标顺序逐个回收并行结果并记账；一旦察觉取消立刻打断在途虚拟线程并给剩余调用补 skipped
     */
    private boolean collectBatchOutcomes(List<ToolCall> calls, List<Message> messages,
        List<Future<ToolExecutor.Outcome>> futures, ExecutorService workers, List<ToolExecutor.Outcome> stepOutcomes) {
        for (int index = 0; index < calls.size(); index++) {
            // 每回收一项前先查取消，取消了就马上关线程池并把从当前项往后的调用全部补跳过
            if (runtime.cancellation().cancelled()) {
                workers.shutdownNow();
                ToolTurn.skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
                return true;
            }

            // 轮询等待第 index 项完成；若在等待期间被取消同样补齐跳过并返回，否则按序记账
            AtomicBoolean cancelledWait = new AtomicBoolean(false);
            ToolExecutor.Outcome outcome =
                awaitParallelOutcome(calls.get(index), futures.get(index), workers, cancelledWait);
            if (cancelledWait.get()) {
                ToolTurn.skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
                return true;
            }
            stepOutcomes.add(outcome);
            runtime.callbacks().recorded().accept(calls.get(index), outcome);
        }
        return runtime.cancellation().cancelled();
    }

    /**
     * 构造供多个虚拟线程共用的启动看门哨：用私有锁保证一次性用户插话只被消费一次、然后拦住整批未开工工具
     */
    private Supplier<String> buildParallelStartGuard(AtomicReference<Message> correctionDuringBatch) {
        return () -> {
            if (runtime.cancellation().cancelledBeforeTool()) {
                return "运行已暂停或取消，本次调用未执行。";
            }
            // 加锁抢占 pendingInput：谁先摸到用户插话就存进 AtomicReference，其余并发工具直接看到并跳过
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

    /**
     * 在主线程上统一跑完本批工具的 ExecutionPolicy 放行检查与 beforeTool 登记
     */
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

    /**
     * 把本批工具提交到虚拟线程池：策略拒绝的直接封装成已完成 skipped Future，放行的才真正异步执行
     */
    private List<Future<ToolExecutor.Outcome>> submitParallelTasks(List<ToolCall> calls, List<Boolean> permitted,
        ExecutorService workers, Consumer<SessionEvent> serializedEvents, Supplier<String> parallelStartGuard) {
        Supplier<AutoCloseable> workerScope =
            runtime.parallel() == null || runtime.parallel().workerScope() == null ? () -> () -> {
            } : runtime.parallel().workerScope();
        List<Future<ToolExecutor.Outcome>> futures = new ArrayList<>(calls.size());
        // 按原始下标逐一提交，保持 futures 与 calls 索引一一对应
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            if (!permitted.get(index)) {
                futures.add(CompletableFuture.completedFuture(new ToolExecutor.Outcome(call.name(),
                    ToolResults.skipped(runtime.policy().denialReason(call)), null, null)));
                continue;
            }
            futures.add(workers.submit(() -> executeInWorkerScope(call, workerScope, serializedEvents,
                parallelStartGuard)));
        }
        return futures;
    }

    /**
     * 在宿主机提供的线程上下文作用域（如 MDC/租户上下文）内执行单次工具并自动关闭作用域
     */
    private ToolExecutor.Outcome executeInWorkerScope(ToolCall call, Supplier<AutoCloseable> workerScope,
        Consumer<SessionEvent> serializedEvents, Supplier<String> parallelStartGuard) throws Exception {
        try (AutoCloseable scope = workerScope.get()) {
            return runtime.tools().execute(call, serializedEvents, parallelStartGuard);
        }
    }

    // 单次 200ms 轮询步的结果：要么超时继续等，要么拿到最终 outcome
    private static class PollStep {

        static final PollStep TIMED_OUT = new PollStep(true, null);

        private final boolean timedOut; // 本轮 200ms 等待是否仍未就绪
        private final ToolExecutor.Outcome outcome; // 已拿到的工具结果（被取消时可为 null）

        private PollStep(boolean timedOut, ToolExecutor.Outcome outcome) {
            this.timedOut = timedOut;
            this.outcome = outcome;
        }
    }

    /**
     * 循环短超时等待单个并发工具结果，确保用户点击取消后最多 200ms 就能感知并打断整批线程
     */
    private ToolExecutor.Outcome awaitParallelOutcome(ToolCall call, Future<ToolExecutor.Outcome> future,
        ExecutorService workers, AtomicBoolean cancelledWait) {
        while (true) {
            if (runtime.cancellation().cancelled()) {
                workers.shutdownNow();
                cancelledWait.set(true);
                return null;
            }
            PollStep step = pollOnce(call, future, workers, cancelledWait);
            if (!step.timedOut) return step.outcome;
        }
    }

    /**
     * 执行一次 200ms 有界等待，分类处理超时、中断、取消与异步执行异常
     */
    private PollStep pollOnce(ToolCall call, Future<ToolExecutor.Outcome> future, ExecutorService workers,
        AtomicBoolean cancelledWait) {
        // 超时说明工具还在正常跑，返回 TIMED_OUT 回到外层复查取消标记；中断/取消/异常则立即收口
        try {
            return new PollStep(false, future.get(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS));
        } catch (TimeoutException timeout) {
            log.trace("Waiting for parallel tool call {}", call.name(), timeout);
            return PollStep.TIMED_OUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
            return new PollStep(false, interruptedOrCancelledOutcome(call, cancelledWait));
        } catch (CancellationException cancelError) {
            log.debug("Parallel tool call {} cancelled", call.name(), cancelError);
            return new PollStep(false, interruptedOrCancelledOutcome(call, cancelledWait));
        } catch (ExecutionException executionError) {
            return new PollStep(false, handleExecutionFailure(call, executionError, cancelledWait));
        }
    }

    /**
     * 拆包并发工具抛出的 ExecutionException：致命错照常上抛，中断与取消按中止处理，普通异常转错误文本
     */
    private ToolExecutor.Outcome handleExecutionFailure(ToolCall call, ExecutionException executionError,
        AtomicBoolean cancelledWait) {
        // 先剥壳拿到真实根因：JVM 致命错误不能吞，中断要恢复线程中断位
        Throwable cause = executionError.getCause() == null ? executionError : executionError.getCause();
        if (ToolTurn.isFatal(cause)) throw (Error)cause;
        if (cause instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return interruptedOrCancelledOutcome(call, cancelledWait);
        }
        if (runtime.cancellation().cancelled()) {
            cancelledWait.set(true);
            return null;
        }
        // 非取消引起的意外异常记错误日志，并包成 ERROR 文本回喂给模型自行处理
        log.error("Parallel tool call {} failed unexpectedly", call.name(), cause);
        String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return new ToolExecutor.Outcome(call.name(),
            ToolResults.ERROR + ": 工具执行异常（" + cause.getClass().getSimpleName() + "）：" + detail, null, null);
    }

    /**
     * 区分“整个 run 已被取消”和“单条线程意外中断”，前者置位 cancelledWait 交由外层统一补跳过
     */
    private ToolExecutor.Outcome interruptedOrCancelledOutcome(ToolCall call, AtomicBoolean cancelledWait) {
        if (runtime.cancellation().cancelled()) {
            cancelledWait.set(true);
            return null;
        }
        return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
    }

    /**
     * 退出批次时强关虚拟线程池并最多等 2 秒，防卡死线程拖住主循环
     */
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
