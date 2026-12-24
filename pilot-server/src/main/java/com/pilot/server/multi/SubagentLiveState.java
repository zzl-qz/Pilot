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
 * 以及等待、中止与并发槽位同步原语，与 {@link SubagentService} 的业务编排解耦。
 */
@Slf4j
final class SubagentLiveState {

    private SubagentLiveState() {
    }

    static class SlotCancelledException extends Exception {
    }

    record ExecutionPlan(String agentId, String childSessionId, String displayName, String role, AgentProfile profile,
        String mode, String isolation, Path worktreePath, String worktreeBranch, String task, boolean resuming,
        boolean background, boolean sharedWriterAcquired, ModelClient client, SubagentRecord initialRecord,
        List<String> ownedPaths, String downgradeNote) {
    }

    record SubagentOutcome(String status, List<String> changedFiles, List<String> checks, ToolResult toolResult) {
    }

    static class RunSession {
        final AtomicInteger runSpawns = new AtomicInteger(); // 同轮已派生子代理总数
        final AtomicInteger runRequests = new AtomicInteger(); // 同轮累计模型请求计数
        final ConcurrentMap<String, String> reviewedRevisions = new ConcurrentHashMap<>(); // 已审阅 worktree 修订版
        final ConcurrentMap<Integer, Semaphore> depthParallelSlots = new ConcurrentHashMap<>(); // 按嵌套深度隔离的并发槽位
        final Object eventsLock = new Object(); // 父事件流串行写入锁

        /** 每一层单独分配名额，避免上层占满后都在等下层开工。 */
        Semaphore slotsForDepth(int depth) {
            return depthParallelSlots.computeIfAbsent(Math.max(0, depth),
                ignored -> new Semaphore(SpawnAgentTool.MAX_PARALLEL_SUBAGENTS));
        }
    }

    static class LiveAgent {
        final String agentId; // 子代理主键
        final String parentSessionId; // 直接父会话主键
        final String rootSessionId; // 顶层根会话主键
        final String parentRunId; // 所属父运行主键
        final String childSessionId; // 子代理独立对话主键
        final String displayName; // 展示名称
        final AtomicBoolean cancelled = new AtomicBoolean(); // 取消标记
        final AtomicBoolean stopHookFired = new AtomicBoolean(); // 保证 SubagentStop 钩子最多触发一次
        final ConcurrentLinkedQueue<Message> steeringQueue = new ConcurrentLinkedQueue<>(); // 实时纠偏队列
        private final Object steeringLock = new Object(); // 纠偏入队与循环收口共用锁，防投递遗漏
        private boolean acceptingSteering = true; // 当前是否仍接受实时纠偏
        final CompletableFuture<SubagentOutcome> completion = new CompletableFuture<>(); // 执行完成句柄
        private final Object pendingLock = new Object(); // 待审批映射互斥锁
        private final Map<String, PendingSubagentApproval> pendingApprovals = new LinkedHashMap<>(); // 待审批有序表
        final ConcurrentMap<String, CompletableFuture<Boolean>> pendingFutures = new ConcurrentHashMap<>(); // 本地兜底审批 Future
        volatile ApprovalBroker approvalBroker; // 关联审批代理
        volatile boolean forwardApprovals; // 是否将审批转发至父会话
        volatile String currentStep = "启动中"; // 当前执行阶段摘要
        private volatile List<Message> latestMessages = List.of(); // 最新子会话消息快照
        volatile Thread workerThread; // 当前执行工作线程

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

        /** 同一子代理可能同时请求多项审批，按调用编号逐项记录。 */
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

        /** 还有其他审批没处理时继续显示等待状态，最后一项结束才显示审批结果。 */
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

        /** 先交给统一的审批服务，没接住时再尝试唤醒本地等待的工具。 */
        boolean resolveApproval(String namespacedCallId, boolean approved, String reason) {
            ApprovalBroker broker = approvalBroker;
            boolean resolved = broker != null && broker.resolve(namespacedCallId, approved, reason);
            if (!resolved) resolved = completeTrackedApproval(namespacedCallId, approved);
            if (!resolved) return false;
            pendingFutures.remove(namespacedCallId);
            removePendingApproval(namespacedCallId, approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED);
            return true;
        }

        private boolean completeTrackedApproval(String namespacedCallId, boolean approved) {
            CompletableFuture<Boolean> tracked = pendingFutures.remove(namespacedCallId);
            return tracked != null && !tracked.isDone() && tracked.complete(approved);
        }

        /** 取消时既要清掉列表里的审批，也要唤醒已经开始等待结果的工具。 */
        void clearPendingApprovals(String reason) {
            Set<String> ids = new LinkedHashSet<>();
            synchronized (pendingLock) {
                ids.addAll(pendingApprovals.keySet());
                pendingApprovals.clear();
            }
            // 先拿齐两边的编号，离开列表锁后再通知等待方。
            ids.addAll(pendingFutures.keySet());
            ApprovalBroker broker = approvalBroker;
            for (String callId : ids) {
                clearBrokerApproval(broker, callId, reason);
                CompletableFuture<Boolean> tracked = pendingFutures.remove(callId);
                if (tracked != null && !tracked.isDone()) tracked.complete(false);
            }
        }

        private void clearBrokerApproval(ApprovalBroker broker, String callId, String reason) {
            if (broker == null) return;
            try {
                broker.resolve(callId, false, reason);
            } catch (RuntimeException e) {
                log.debug("清理子代理 {} 待审批项 {} 失败：{}", agentId, callId, e.getMessage());
            }
        }

        List<PendingSubagentApproval> pendingApprovalsSnapshot() {
            synchronized (pendingLock) {
                return List.copyOf(pendingApprovals.values());
            }
        }

        /** 其他工具可能还在等审批，不能被这次完成的提示盖掉。 */
        void onToolCompleted() {
            boolean hasPending;
            synchronized (pendingLock) {
                hasPending = !pendingApprovals.isEmpty();
            }
            if (!hasPending) {
                currentStep = "整理结果中";
            }
        }

        /** 第一条运行事件到来前，详情页也能看到之前的对话和本轮新任务。 */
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

        /** 先标记取消并拒绝待审批项，再打断仍在等模型响应的线程。 */
        void cancel() {
            cancelled.set(true);
            clearPendingApprovals("子代理已中止");
            Thread thread = workerThread;
            if (thread != null) {
                // 阻塞在模型 HTTP 流上的线程对 interrupt 不敏感，必须显式打断底层连接
                BoundedHttp.abortThread(thread);
                WireClient.abortThread(thread);
                thread.interrupt();
            }
        }

        /**
         * 循环准备收口时调用：队列仍有未消费纠偏时返回 false 以继续消化，仅队列为空时才关闭接收。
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

        /** 原子投递实时纠偏；返回 false 表示本轮循环已收口，调用方需改走持久化恢复分支。 */
        boolean offerSteering(Message message) {
            synchronized (steeringLock) {
                if (!acceptingSteering) {
                    return false;
                }
                steeringQueue.add(message);
                return true;
            }
        }

        /** 循环受限停下时排空未消费纠偏，交给子会话持久化以供下次续跑读取。 */
        List<Message> drainSteering() {
            synchronized (steeringLock) {
                acceptingSteering = false;
                List<Message> rest = new ArrayList<>(steeringQueue);
                steeringQueue.clear();
                return rest;
            }
        }
    }

    /** 多个子任务共享父任务的事件流，同一时刻只允许一个任务往里写。 */
    static void emit(RunSession runSession, Consumer<SessionEvent> sink, SessionEvent event) {
        synchronized (runSession.eventsLock) {
            sink.accept(event);
        }
    }

    /** 等待超时或父任务取消时返回空结果，由调用方决定是否继续等。 */
    static SubagentOutcome awaitOne(LiveAgent live, BooleanSupplier cancelled, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
        // 分段等待，子代理暂时没有响应时也能察觉父任务取消。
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
            // 超时或子代理异常收尾时由调用方统一汇总，此处仅做有界等待
            log.debug("有界等待子代理 {} 收尾结束：{}", live.agentId, waitError.getMessage());
        }
    }

    /** 一边等同层的空位，一边检查自己和父任务是否已经取消。 */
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
