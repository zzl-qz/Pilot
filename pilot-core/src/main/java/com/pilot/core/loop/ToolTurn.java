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
 * 专门负责把模型这一步要调的一批工具跑完：能并行的并行、该串行的串行，中途遇到用户取消或插话就立刻刹住，
 * 并把所有结果严格按模型发来的顺序写回对话历史。
 *
 * <h3>什么时候并行、什么时候串行</h3>
 * <ul>
 *   <li>只读或明确无副作用的工具连续出现时，凑成一批用虚拟线程并行跑（最多 {@value #MAX_PARALLEL_READS} 个）。</li>
 *   <li>写工具连续出现时，只要每个工具都说清了要改哪些路径，且两两不撞同一个文件、也不互为父子目录，同样可以并行跑。</li>
 *   <li>读工具和写工具不会混在同一批里并行，防止一边改文件一边读文件撞车；越界路径或说不清目标的写工具直接退回串行。</li>
 * </ul>
 *
 * <h3>为什么中途打断一定要补齐“已跳过”结果</h3>
 * <p>模型接口有硬规矩：assistant 这一条发了几个 {@code tool_call}，后面就必须按对应 {@code callId} 补齐几个 {@code tool}
 * 回复，少一个下次再发请求就会直接报错。所以不管是在开跑前、等审批时、还是并行跑了一半碰到用户取消或插话，
 * 都会先用 {@link #skipCalls} 把剩下没跑的工具全部填上“已跳过”，然后再追加用户新插的话或结束本轮。
 *
 * <p>这里只管“怎么把工具跑完”；记账（改了哪些文件、图片、收尾检查记录等）都通过回调交回 {@link AgentLoop}。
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
    /** 私有锁：串行化并行工作线程向界面推送事件，避免锁在外部回调对象上。 */
    private final Object eventLock = new Object();
    /** 私有锁：串行化并行工作线程抢占一次性用户插话，避免锁在外部 Supplier 对象上。 */
    private final Object pendingInputLock = new Object();

    ToolTurn(Runtime runtime, LoopContext context) {
        this.runtime = runtime;
        this.context = context;
    }

    /** 按顺序跑完这一批工具调用：每轮先查取消和用户插话，再看能不能凑出连续的并行批，否则就老老实实逐个串行跑。 */
    Result run(List<ToolCall> calls) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        ArrayList<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        boolean interrupted = false;
        int index = 0;
        while (index < calls.size() && !interrupted) {
            // 开跑前先看用户是不是点了取消：是的话把当前和后面没跑的工具全补上“已跳过”，保住对话格式合法。
            if (runtime.cancellation().cancelledBeforeTool()) {
                skipCalls(messages, calls, index, "运行已暂停或取消，本次调用未执行。");
                return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
            }
            // 再看用户有没有趁机插话改要求：有的话不跑剩下的旧工具了，补齐跳过结果后把新要求塞进历史。
            Message nextCorrection = runtime.pendingInput().get();
            if (nextCorrection != null && nextCorrection.hasInput()) {
                interruptBatchForSteering(calls, index, nextCorrection);
                interrupted = true;
                break;
            }
            // 算一下从当前位置开始，后面有几个工具可以安全地一起并行跑。
            int group = parallelRun(calls, index);
            if (group > 1) {
                Parallel batch = executeParallelReads(calls.subList(index, index + group), messages, events);
                stepOutcomes.addAll(batch.outcomes());
                if (batch.cancelled()) {
                    // 并行批内部只补了自己那几条的跳过结果，这里要把这批之后还没轮到的工具也补齐。
                    skipCalls(messages, calls, index + group, "运行已暂停或取消，本次调用未执行。");
                    return new Result(stepOutcomes, true, runtime.callbacks().cancelled().get());
                }
                if (batch.correction() != null && batch.correction().hasInput()) {
                    // 并行批跑的过程中用户插话了：这批结果已写齐，把后面还没跑的补上跳过，再追加用户插话。
                    interruptBatchForSteering(calls, index + group, batch.correction());
                    interrupted = true;
                }
                index += group;
                continue;
            }
            // 凑不成并行批就串行跑这一个；传进 ToolStartGuard，方便工具在等用户审批期间也能第一时间感知取消或插话。
            ToolCall call = calls.get(index);
            ToolStartGuard startGuard = new ToolStartGuard(runtime.cancellation(), runtime.pendingInput());
            ToolExecutor.Outcome outcome = executeSingleTool(call, events, startGuard);
            stepOutcomes.add(outcome);
            runtime.callbacks().recorded().accept(call, outcome);
            if (startGuard.correction() != null && startGuard.correction().hasInput()) {
                // 等审批时用户改主意插话了：必须先把这一批后面没跑的工具都补上跳过结果，再把用户新消息拼在最后。
                interruptBatchForSteering(calls, index + 1, startGuard.correction());
                interrupted = true;
                break;
            }
            index++;
        }
        runtime.callbacks().finished().accept(stepOutcomes);
        return new Result(stepOutcomes, interrupted, null);
    }

    /** 用户中途插话时的固定收尾顺序：先给剩下没跑的工具补齐“已跳过”，再追加用户新消息，最后通知外层本批被打断。 */
    private void interruptBatchForSteering(List<ToolCall> calls, int skipFrom, Message correction) {
        skipCalls(context.messages(), calls, skipFrom, "用户已纠正当前任务，本次调用未执行，请重新规划。");
        runtime.callbacks().steering().accept(correction);
        runtime.callbacks().interrupted().run();
    }

    /** 串行跑单个工具：先问策略允不允许，再调工具；普通异常包成工具报错文字返回给模型，别把整条循环崩掉。 */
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

    /** 从当前下标往后数，最多能把多少个连续工具合并成一批并行跑（只读批和互不冲突的写批分开算，不混在一起）。 */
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

    /** 往后数连续的写工具：记下已占用的路径集合，只要下一个工具没报路径、或和前面已占的路径撞车，就立刻截止。 */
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

    /** 对写目标做跨平台安全词法归一化（不查磁盘）：统一 `/`、小写、折叠 `.`/`//`/`..`；任一路径无法安全判定时返回空集退回串行。 */
    private static Set<String> normalizeTargets(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new HashSet<>(raw.size());
        for (String path : raw) {
            String clean = normalizePath(path);
            if (clean == null) {
                return Set.of();
            }
            normalized.add(clean);
        }
        return normalized;
    }

    /** 安全词法归一化单个路径：统一 `/` 与小写，折叠重复斜杠、`.` 和可消解的 `..`；空路径、越界 `..` 或盘符相对路径返回 {@code null}。 */
    private static String normalizePath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String clean = rawPath.strip().replace('\\', '/');
        if (clean.isEmpty()) {
            return null;
        }
        String root = "";
        int pos = 0;
        if (clean.length() >= 2 && Character.isLetter(clean.charAt(0)) && clean.charAt(1) == ':') {
            if (clean.length() < 3 || clean.charAt(2) != '/') {
                return null;
            }
            root = Character.toLowerCase(clean.charAt(0)) + ":/";
            pos = 3;
        } else if (clean.startsWith("/")) {
            root = "/";
            pos = 1;
        }
        List<String> segments = new ArrayList<>();
        int len = clean.length();
        while (pos < len) {
            while (pos < len && clean.charAt(pos) == '/') {
                pos++;
            }
            if (pos >= len) {
                break;
            }
            int end = clean.indexOf('/', pos);
            if (end < 0) {
                end = len;
            }
            String part = clean.substring(pos, end);
            pos = end + 1;
            if (".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (segments.isEmpty()) {
                    return null;
                }
                segments.removeLast();
                continue;
            }
            segments.add(part.toLowerCase(Locale.ROOT));
        }
        if (segments.isEmpty()) {
            return root.isEmpty() ? null : root;
        }
        return root + String.join("/", segments);
    }

    /** 判断两批目标路径会不会撞车：路径完全相同，或一个是另一个的上级目录（含根目录 `/` 与盘符根 `c:/`），都算冲突。 */
    private static boolean overlapsAny(Set<String> claimed, Set<String> candidates) {
        for (String candidate : candidates) {
            for (String existing : claimed) {
                if (isSameOrAncestor(existing, candidate) || isSameOrAncestor(candidate, existing)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSameOrAncestor(String parent, String child) {
        if (parent.equals(child) || "/".equals(parent)) {
            return true;
        }
        return parent.endsWith("/") ? child.startsWith(parent) : child.startsWith(parent + "/");
    }

    /**
     * 用虚拟线程把这一小批工具同时丢出去跑，但拿结果时严格按 0, 1, 2... 的原顺序逐个等并记账；
     * 中途如果用户点取消，立刻打断所有还在跑的线程，并把当前及后面没收回的工具补齐“已跳过”。
     */
    private Parallel executeParallelReads(List<ToolCall> calls, List<Message> messages, Consumer<SessionEvent> events) {
        List<ToolExecutor.Outcome> stepOutcomes = new ArrayList<>();
        AtomicReference<Message> correctionDuringBatch = new AtomicReference<>();
        // 多个虚拟线程会同时往界面推事件，包一层私有锁防止事件交错写乱。
        Consumer<SessionEvent> serializedEvents = event -> {
            synchronized (eventLock) {
                events.accept(event);
            }
        };
        Supplier<String> parallelStartGuard = buildParallelStartGuard(correctionDuringBatch);
        // 策略检查和记账统一在主线程提前做完，免得多个工作线程并发调非线程安全的 ExecutionPolicy。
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
            // 所有工具刚巧全跑完了，但在最后一个收尾前用户点了取消，也要把取消状态传回上层，免得接着跑后面那批。
            if (!cancelledDuringBatch && runtime.cancellation().cancelled()) {
                cancelledDuringBatch = true;
            }
        } finally {
            shutdownWorkers(workers);
        }
        return new Parallel(stepOutcomes, correctionDuringBatch.get(), cancelledDuringBatch);
    }

    /** 并行线程真正动手前都要过一遍这个闸口：只要有人已经拿到用户插话或看到取消，所有还没动手的线程立刻跳过。 */
    private Supplier<String> buildParallelStartGuard(AtomicReference<Message> correctionDuringBatch) {
        return () -> {
            if (runtime.cancellation().cancelledBeforeTool()) {
                return "运行已暂停或取消，本次调用未执行。";
            }
            // pendingInput 队列里一条插话只能被取走一次，加私有锁保证谁先取到就存进 correctionDuringBatch，其他人共享它。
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

    /** 每 200ms 醒来看一次结果和取消标记，防止某个并行工具卡死时用户点取消没反应。 */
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

    /** 给从 from 开始没跑的工具全部补上“已跳过”的 tool 回复，不然缺了对应的 callId 下次调模型会直接报 400。 */
    static void skipCalls(List<Message> messages, List<ToolCall> calls, int from, String reason) {
        for (int index = from; index < calls.size(); index++) {
            messages.add(Message.tool(calls.get(index).callId(), ToolResults.skipped(reason)));
        }
    }
}
