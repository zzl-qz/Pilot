package com.pilot.server.multi;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.http.BoundedHttp;
import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.multi.profile.AgentProfile;
import com.pilot.core.tool.ToolResult;
import com.pilot.kit.provider.WireClient;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentService.PendingSubagentApproval;

import lombok.extern.slf4j.Slf4j;

/**
 * 子代理运行态容器：封装同轮配额（{@link RunSession}）、在途子代理状态（{@link LiveAgent}）
 * 以及等待/中止/并发槽位同步原语，与 {@link SubagentService} 的业务编排解耦。
 */
@Slf4j
final class SubagentLiveState {
    private SubagentLiveState() {
    }

    static final class SlotCancelledException extends Exception {}

    record ExecutionPlan(String agentId, String childSessionId, String displayName, String role, AgentProfile profile,
        String mode, String isolation, Path worktreePath, String worktreeBranch, String task, boolean resuming,
        boolean background, boolean sharedWriterAcquired, ModelClient client, SubagentRecord initialRecord,
        List<String> ownedPaths, String downgradeNote) {
    }

    record SubagentOutcome(String status, List<String> changedFiles, List<String> checks, ToolResult toolResult) {
    }

    static final class RunSession {
        final AtomicInteger runSpawns = new AtomicInteger();
        final AtomicInteger runRequests = new AtomicInteger();
        final ConcurrentMap<String, String> reviewedRevisions = new ConcurrentHashMap<>();
        final ConcurrentMap<Integer, Semaphore> depthParallelSlots = new ConcurrentHashMap<>();
        final Object eventsLock = new Object();

        Semaphore slotsForDepth(int depth) {
            return depthParallelSlots.computeIfAbsent(Math.max(0, depth),
                ignored -> new Semaphore(SpawnAgentTool.MAX_PARALLEL_SUBAGENTS));
        }
    }

    static final class LiveAgent {
        final String agentId;
        final String parentSessionId;
        final String rootSessionId;
        final String parentRunId;
        final String childSessionId;
        final String displayName;
        final AtomicBoolean cancelled = new AtomicBoolean();
        /** 确保每个子代理执行周期最多触发一次 SubagentStop 钩子。 */
        final AtomicBoolean stopHookFired = new AtomicBoolean();
        final ConcurrentLinkedQueue<Message> steeringQueue = new ConcurrentLinkedQueue<>();
        /** 纠偏入队与循环收口共用这把锁，保证「投递成功」的纠偏一定会被本轮 poll 到。 */
        private final Object steeringLock = new Object();
        private boolean acceptingSteering = true;
        final CompletableFuture<SubagentOutcome> completion = new CompletableFuture<>();
        private final Object pendingLock = new Object();
        private final Map<String, PendingSubagentApproval> pendingApprovals = new LinkedHashMap<>();
        final ConcurrentMap<String, CompletableFuture<Boolean>> pendingFutures = new ConcurrentHashMap<>();
        volatile ApprovalBroker approvalBroker;
        volatile boolean forwardApprovals;
        volatile String currentStep = "启动中";
        private volatile List<Message> latestMessages = List.of();
        volatile Thread workerThread;

        LiveAgent(String agentId, String parentSessionId, String rootSessionId, String parentRunId,
            String childSessionId, String displayName) {
            this.agentId = agentId;
            this.parentSessionId = parentSessionId;
            this.rootSessionId = rootSessionId == null || rootSessionId.isBlank() ? parentSessionId : rootSessionId;
            this.parentRunId = parentRunId;
            this.childSessionId = childSessionId;
            this.displayName = displayName == null ? "" : displayName;
        }

        void configureApprovals(ApprovalBroker broker, boolean forward) {
            this.approvalBroker = broker;
            this.forwardApprovals = forward;
        }

        void recordPendingApproval(ApprovalRequired enriched) {
            if (cancelled.get()) {
                return;
            }
            PendingSubagentApproval item = new PendingSubagentApproval(enriched.callId(), enriched.name(),
                enriched.argsSummary(), enriched.safetyTier(), enriched.reversibilityNote(), Instant.now().toString());
            synchronized (pendingLock) {
                pendingApprovals.put(enriched.callId(), item);
            }
            currentStep = SubagentSupport.approvalStepSummary(enriched);
        }

        void removePendingApproval(String namespacedCallId, ApprovalDecision decision) {
            PendingSubagentApproval remaining;
            synchronized (pendingLock) {
                pendingApprovals.remove(namespacedCallId);
                remaining = pendingApprovals.values().stream().findFirst().orElse(null);
            }
            if (remaining != null) {
                currentStep = "等待审批：" + remaining.toolName();
            } else if (decision == ApprovalDecision.APPROVED) {
                currentStep = "审批通过，继续执行";
            } else {
                currentStep = "审批已拒绝，等待调整";
            }
        }

        boolean resolveApproval(String namespacedCallId, boolean approved, String reason) {
            ApprovalBroker broker = approvalBroker;
            boolean resolved = broker != null && broker.resolve(namespacedCallId, approved, reason);
            if (!resolved) {
                CompletableFuture<Boolean> tracked = pendingFutures.remove(namespacedCallId);
                if (tracked != null && !tracked.isDone()) {
                    resolved = tracked.complete(approved);
                }
            }
            if (resolved) {
                pendingFutures.remove(namespacedCallId);
                removePendingApproval(namespacedCallId, approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED);
            }
            return resolved;
        }

        void clearPendingApprovals(String reason) {
            Set<String> ids = new LinkedHashSet<>();
            synchronized (pendingLock) {
                ids.addAll(pendingApprovals.keySet());
                pendingApprovals.clear();
            }
            ids.addAll(pendingFutures.keySet());
            ApprovalBroker broker = approvalBroker;
            for (String callId : ids) {
                if (broker != null) {
                    try {
                        broker.resolve(callId, false, reason);
                    } catch (RuntimeException e) {
                        log.debug("清理子代理 {} 待审批项 {} 失败：{}", agentId, callId, e.getMessage());
                    }
                }
                CompletableFuture<Boolean> tracked = pendingFutures.remove(callId);
                if (tracked != null && !tracked.isDone()) {
                    tracked.complete(false);
                }
            }
        }

        List<PendingSubagentApproval> pendingApprovalsSnapshot() {
            synchronized (pendingLock) {
                return List.copyOf(pendingApprovals.values());
            }
        }

        void onToolCompleted() {
            boolean hasPending;
            synchronized (pendingLock) {
                hasPending = !pendingApprovals.isEmpty();
            }
            if (!hasPending) {
                currentStep = "整理结果中";
            }
        }

        void seedMessages(List<Message> prior, String prompt) {
            List<Message> combined = new ArrayList<>();
            if (prior != null) {
                combined.addAll(prior);
            }
            if (prompt != null && !prompt.isBlank()) {
                combined.add(Message.user(prompt));
            }
            latestMessages = List.copyOf(combined);
        }

        void updateMessages(List<Message> messages) {
            if (messages != null && !messages.isEmpty()) {
                latestMessages = List.copyOf(messages);
            }
        }

        List<Message> latestMessagesSnapshot() {
            return latestMessages;
        }

        void cancel() {
            cancelled.set(true);
            clearPendingApprovals("子代理已中止");
            Thread thread = workerThread;
            if (thread != null) {
                // 阻塞在模型 HTTP 流上的线程对 interrupt 不敏感，必须显式打断底层连接，否则取消要等到下一次读超时。
                BoundedHttp.abortThread(thread);
                WireClient.abortThread(thread);
                thread.interrupt();
            }
        }

        /**
         * 循环准备收口时调用：队列里还有没被 poll 到的纠偏就返回 false，让循环继续把它消费掉；
         * 只有确认队列为空才停止接收，此后 {@link #offerSteering} 一律返回 false，调用方改走恢复分支。
         */
        boolean claimCompletion() {
            synchronized (steeringLock) {
                if (cancelled.get() || !steeringQueue.isEmpty()) {
                    return false;
                }
                acceptingSteering = false;
                return true;
            }
        }

        /** 原子投递实时纠偏；返回 false 表示本轮循环已收口，调用方必须改走持久化恢复分支。 */
        boolean offerSteering(Message message) {
            synchronized (steeringLock) {
                if (!acceptingSteering) {
                    return false;
                }
                steeringQueue.add(message);
                return true;
            }
        }

        /** 循环被步数/预算上限强制停下时取出没被 poll 到的纠偏，交给子会话持久化，下一次续跑必然读到。 */
        List<Message> drainSteering() {
            synchronized (steeringLock) {
                acceptingSteering = false;
                List<Message> rest = new ArrayList<>(steeringQueue);
                steeringQueue.clear();
                return rest;
            }
        }
    }

    static void emit(RunSession runSession, Consumer<SessionEvent> sink, SessionEvent event) {
        synchronized (runSession.eventsLock) {
            sink.accept(event);
        }
    }

    static SubagentOutcome awaitOne(LiveAgent live, BooleanSupplier cancelled, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
        while (!live.completion.isDone() && System.nanoTime() < deadline) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return live.completion.getNow(null);
    }

    static void awaitQuietly(LiveAgent live, long millis) {
        try {
            live.completion.get(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception waitError) {
            // 超时或子 Agent 以异常收尾时结果由调用方统一汇总，这里只做有界等待。
            log.debug("有界等待子代理 {} 收尾结束：{}", live.agentId, waitError.getMessage());
        }
    }

    static void acquireDepthSlot(Semaphore depthSlots, LiveAgent live, BooleanSupplier parentCancelled)
        throws InterruptedException, SlotCancelledException {
        while (!live.cancelled.get() && (parentCancelled == null || !parentCancelled.getAsBoolean())) {
            if (depthSlots.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                return;
            }
        }
        throw new SlotCancelledException();
    }
}
