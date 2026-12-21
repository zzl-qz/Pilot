package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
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
    static final int MAX_PARALLEL_READS = 16;

    record Result(List<ToolExecutor.Outcome> outcomes, boolean interrupted, AgentLoop.Result cancelled) {
    }

    record Parallel(List<ToolExecutor.Outcome> outcomes, Message correction, boolean cancelled) {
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
                if (batch.cancelled()) {
                    skipCalls(messages, calls, index + group, "运行已暂停或取消，本次调用未执行。");
                    return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
                }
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

    /** 从下标开始，计算可并行的连续调用数量：支持只读/并行安全批与目标路径两两不相交的写工具批。 */
    private int parallelRun(List<ToolCall> calls, int from) {
        ParallelPolicy policy = runtime.parallel();
        if (policy == null || !policy.precheck()) {
            return 1;
        }
        if (policy.parallelSafe().test(calls.get(from))) {
            return countParallelSafe(calls, from, policy.parallelSafe());
        }
        return countDisjointWrites(calls, from, policy.writeTargets());
    }

    private static int countParallelSafe(List<ToolCall> calls, int from, Predicate<ToolCall> parallelSafe) {
        int count = 0;
        for (int index = from; index < calls.size() && count < MAX_PARALLEL_READS; index++) {
            if (!parallelSafe.test(calls.get(index))) {
                break;
            }
            count++;
        }
        return count;
    }

    private static int countDisjointWrites(List<ToolCall> calls, int from,
        Function<ToolCall, Set<String>> writeTargets) {
        if (writeTargets == null) {
            return 1;
        }
        Set<String> first = normalizeTargets(writeTargets.apply(calls.get(from)));
        if (first.isEmpty()) {
            return 1;
        }
        Set<String> claimed = new HashSet<>(first);
        int count = 1;
        for (int index = from + 1; index < calls.size() && count < MAX_PARALLEL_READS; index++) {
            Set<String> next = normalizeTargets(writeTargets.apply(calls.get(index)));
            if (next.isEmpty() || overlapsAny(claimed, next)) {
                break;
            }
            claimed.addAll(next);
            count++;
        }
        return count;
    }

    private static Set<String> normalizeTargets(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new HashSet<>(raw.size());
        for (String path : raw) {
            if (path == null) {
                return Set.of();
            }
            String clean = path.replace('\\', '/').strip();
            while (clean.startsWith("./")) {
                clean = clean.substring(2);
            }
            while (clean.endsWith("/") && clean.length() > 1) {
                clean = clean.substring(0, clean.length() - 1);
            }
            if (clean.isEmpty() || clean.equals("..") || clean.contains("/../") || clean.startsWith("../")
                || clean.endsWith("/..")) {
                return Set.of();
            }
            normalized.add(clean.toLowerCase(Locale.ROOT));
        }
        return normalized;
    }

    private static boolean overlapsAny(Set<String> claimed, Set<String> candidates) {
        for (String candidate : candidates) {
            for (String existing : claimed) {
                if (existing.equals(candidate) || existing.startsWith(candidate + "/")
                    || candidate.startsWith(existing + "/")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 虚拟线程并行执行可并发批；结果严格按请求顺序记录，并在取消时立即截断避免污染状态。 */
    private Parallel executeParallelReads(List<ToolCall> calls, List<Message> messages, Consumer<SessionEvent> events) {
        List<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        AtomicReference<Message> correctionDuringBatch = new AtomicReference<>();
        Consumer<SessionEvent> serializedEvents = event -> {
            synchronized (events) {
                events.accept(event);
            }
        };
        Supplier<String> parallelStartGuard = buildParallelStartGuard(correctionDuringBatch);
        List<Boolean> permitted = evaluatePolicyForBatch(calls);
        boolean cancelledDuringBatch = false;
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<ToolExecutor.Outcome>> futures =
                submitParallelTasks(calls, permitted, workers, serializedEvents, parallelStartGuard);
            for (int index = 0; index < calls.size(); index++) {
                if (runtime.cancellation().cancelled()) {
                    workers.shutdownNow();
                    skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
                    cancelledDuringBatch = true;
                    break;
                }
                AtomicBoolean cancelledWait = new AtomicBoolean(false);
                ToolExecutor.Outcome outcome =
                    awaitParallelOutcome(calls.get(index), futures.get(index), workers, cancelledWait);
                if (cancelledWait.get()) {
                    skipCalls(messages, calls, index, "运行已暂停或取消，工具执行已中止。");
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
        return new Parallel(stepOutcomes, correctionDuringBatch.get(), cancelledDuringBatch);
    }

    private Supplier<String> buildParallelStartGuard(AtomicReference<Message> correctionDuringBatch) {
        return () -> {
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

    private static void shutdownWorkers(ExecutorService workers) {
        workers.shutdownNow();
        try {
            if (!workers.awaitTermination(2, TimeUnit.SECONDS)) {
                LOGGER.warn("并行工具线程池在 2s 内未完全退出，已强制放弃等待以避免阻塞主循环");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 感知取消/暂停并立即中断仍在运行的并行子代理/工具线程，避免 join/close 死等。 */
    private ToolExecutor.Outcome awaitParallelOutcome(ToolCall call, Future<ToolExecutor.Outcome> future,
        ExecutorService workers, AtomicBoolean cancelledWait) {
        while (true) {
            if (runtime.cancellation().cancelled()) {
                workers.shutdownNow();
                cancelledWait.set(true);
                return null;
            }
            try {
                return future.get(200, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                LOGGER.trace("Waiting for parallel tool call {}", call.name(), timeout);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                workers.shutdownNow();
                if (runtime.cancellation().cancelled()) {
                    cancelledWait.set(true);
                    return null;
                }
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (CancellationException cancelError) {
                LOGGER.debug("Parallel tool call {} cancelled", call.name(), cancelError);
                if (runtime.cancellation().cancelled()) {
                    cancelledWait.set(true);
                    return null;
                }
                return new ToolExecutor.Outcome(call.name(), ToolResults.skipped("工具执行被中断，没有写回结果。"), null, null);
            } catch (ExecutionException executionError) {
                Throwable cause = executionError.getCause() == null ? executionError : executionError.getCause();
                if (fatal(cause)) {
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
