package com.pilot.server.multi;

import static com.pilot.server.multi.SubagentLiveState.awaitQuietly;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

import com.pilot.core.message.Message;
import com.pilot.core.workspace.AgentScope;
import com.pilot.kit.util.Checks;
import com.pilot.server.multi.JdbcSubagentStore.SubagentRecord;
import com.pilot.server.multi.SubagentLiveState.LiveAgent;
import com.pilot.server.multi.SubagentLiveState.RunSession;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 子代理运行态注册与并发协调器：统一维护在途子代理、同轮配额会话、按深度解耦的读写并发槽位、
 * 父运行取消信号、非隔离共享写锁、协调者通知路由、实时纠偏及后代子树中止。
 */
@Slf4j
class SubagentServiceRegistry {

    private final JdbcSubagentStore store; // 子代理元数据存储（用于生成可用候选提示）
    private final ExecutorService backgroundPool = Executors.newVirtualThreadPerTaskExecutor(); // 后台子代理虚拟线程池
    private final ConcurrentMap<String, RunSession> runSessions = new ConcurrentHashMap<>(); // 父 run 级配额与审阅修订表
    private final ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> readDepthSlots = new ConcurrentHashMap<>(); // 按 (run, depth) 管理的只读并发槽位（6 路）
    private final ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> writeDepthSlots = new ConcurrentHashMap<>(); // 按 (run, depth) 管理的可写并发槽位（4 路）
    private final ConcurrentMap<String, CompletableFuture<Void>> runCancelSignals = new ConcurrentHashMap<>(); // 父 run 级事件取消信号（驱动 wait_agents 零延迟唤醒）
    private final ConcurrentMap<String, LiveAgent> liveAgents; // 当前在途子代理注册表（与门面共享实例）
    private final ConcurrentMap<String, CoordinatorBinding> coordinatorNotifiers = new ConcurrentHashMap<>(); // 根会话协调者蜂群通知回调表
    private final Object sharedWriterLock = new Object(); // 非隔离写子代理同会话互斥锁
    private final Map<String, List<ActiveWriter>> activeSharedWriters = new LinkedHashMap<>(); // 按根会话记录的非隔离活跃写子代理

    SubagentServiceRegistry(JdbcSubagentStore store, ConcurrentMap<String, LiveAgent> liveAgents) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.liveAgents = Checks.isNotNull(liveAgents, "liveAgents 不能为空");
    }

    RunSession sessionFor(String parentRunId) {
        String key = parentRunId == null || parentRunId.isBlank() ? "_default" : parentRunId;
        return runSessions.computeIfAbsent(key, ignored -> new RunSession());
    }

    /** 父任务、嵌套层数和读写模式分别计数，避免上层占满名额后下层无法执行。 */
    Semaphore slotsFor(String parentRunId, int depth, boolean writable) {
        String key = parentRunId == null || parentRunId.isBlank() ? "_default" : parentRunId;
        ConcurrentMap<String, ConcurrentMap<Integer, Semaphore>> table = writable ? writeDepthSlots : readDepthSlots;
        int permits =
            writable ? SpawnAgentTool.MAX_PARALLEL_WRITE_SUBAGENTS : SpawnAgentTool.MAX_PARALLEL_READ_SUBAGENTS;
        return table.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>()).computeIfAbsent(Math.max(0, depth),
            ignored -> new Semaphore(permits));
    }

    /** 同一次父任务下的等待者共用一个取消信号，取消时可以一起唤醒。 */
    CompletableFuture<Void> cancelSignalFor(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return new CompletableFuture<>();
        }
        return runCancelSignals.computeIfAbsent(parentRunId, ignored -> new CompletableFuture<>());
    }

    void completeCancelSignal(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        CompletableFuture<Void> signal = runCancelSignals.remove(parentRunId);
        if (signal != null) {
            signal.complete(null);
        }
    }

    void registerLive(String agentId, LiveAgent live) {
        // 同一 agentId 续跑可能紧接上一轮（先 close 再 send）：旧任务收尾时按值删除自己的槽位，不会顶掉这一轮
        liveAgents.put(agentId, live);
    }

    LiveAgent findLive(String agentId) {
        return liveAgents.get(agentId);
    }

    void removeLive(String agentId, LiveAgent live) {
        liveAgents.remove(agentId, live);
    }

    Collection<LiveAgent> liveAgents() {
        return liveAgents.values();
    }

    void submitBackground(Runnable task) {
        backgroundPool.submit(task);
    }

    /** 允许用户直接向正在后台运行的子代理发送实时纠偏指令，不阻塞请求线程。 */
    boolean steerLiveAgent(String parentSessionId, String rawAgentId, String rawMessage) {
        String agentId = SubagentSupport.text(rawAgentId);
        String message = SubagentSupport.text(rawMessage);
        if (agentId.isEmpty() || message.isEmpty()) {
            return false;
        }
        LiveAgent live = liveAgents.get(agentId);
        if (live == null || !live.parentSessionId.equals(parentSessionId) || live.completion.isDone()) {
            return false;
        }
        // 与循环收口抢同一把锁：已经收口的轮次不再接受纠偏，由调用方引导用户重发而不默默丢弃
        return live.offerSteering(Message.user("[用户实时指示] " + message));
    }

    /** 注册根会话协调者通知回调，使蜂群消息板中的 @coordinator / @all 可实时路由回主运行协调者。 */
    void registerCoordinator(String rootSessionId, String rootRunId, Consumer<String> notifier) {
        if (rootSessionId == null || rootSessionId.isBlank() || notifier == null) {
            return;
        }
        coordinatorNotifiers.put(rootSessionId, new CoordinatorBinding(rootRunId == null ? "" : rootRunId, notifier));
    }

    /** 嵌套任务也会尝试注册通知，已有根任务接收时保留原来的接收方。 */
    void registerCoordinatorIfAbsent(String rootSessionId, String rootRunId, Consumer<String> notifier) {
        if (rootSessionId == null || rootSessionId.isBlank() || notifier == null) {
            return;
        }
        coordinatorNotifiers.putIfAbsent(rootSessionId,
            new CoordinatorBinding(rootRunId == null ? "" : rootRunId, notifier));
    }

    void removeCoordinator(String rootSessionId) {
        coordinatorNotifiers.remove(rootSessionId);
    }

    /** 当蜂群消息板出现 @mention 时实时通知同根会话下的活跃子代理及协调者。 */
    int notifySwarmMentions(String rootSessionId, String sender, List<String> mentions, String content) {
        if (rootSessionId == null || rootSessionId.isBlank() || mentions == null || mentions.isEmpty()
            || content == null || content.isBlank()) {
            return 0;
        }
        String cleanSender = sender == null ? "" : sender.strip();
        String notice = "[蜂群消息板 @" + cleanSender + "] " + content.strip();
        int delivered = 0;
        // 只给同一个根会话下还在运行的成员送消息，发件人自己不用再收一遍。
        for (LiveAgent live : liveAgents.values()) {
            if (live.completion.isDone() || !rootSessionId.equals(live.rootSessionId)
                || isSameSender(cleanSender, live.agentId, live.displayName)) {
                continue;
            }
            // 走与 sendMessage 同一条投递入口：循环已收口就不再计为已送达
            if (matchesMention(mentions, live.agentId, live.displayName) && live.offerSteering(Message.user(notice))) {
                delivered++;
            }
        }
        // 协调者由根任务单独接收提醒，不在上面的子代理列表里。
        if ("coordinator".equalsIgnoreCase(cleanSender) || !matchesCoordinatorMention(mentions)) return delivered;
        CoordinatorBinding coordinator = coordinatorNotifiers.get(rootSessionId);
        if (coordinator == null) return delivered;
        try {
            coordinator.getNotifier().accept(notice);
            delivered++;
        } catch (RuntimeException e) {
            log.debug("蜂群消息板通知协调者失败 rootSession={}: {}", rootSessionId, e.getMessage());
        }
        return delivered;
    }

    /** 申请非隔离主工作区写锁；声明互不重叠 owned_paths 时允许安全并行，否则立即返回冲突提示。 */
    String acquireSharedWriter(String parentSessionId, String agentId, List<String> ownedPaths) {
        synchronized (sharedWriterLock) {
            List<ActiveWriter> active =
                activeSharedWriters.computeIfAbsent(parentSessionId, ignored -> new ArrayList<>());
            for (ActiveWriter existing : active) {
                if (existing.getAgentId().equals(agentId)) continue;
                // 有一方没划分负责路径，就按可能修改整个工作区处理。
                boolean overlaps = ownedPaths.isEmpty() || existing.getOwnedPaths().isEmpty()
                    || AgentScope.pathsMayOverlap(ownedPaths, existing.getOwnedPaths());
                if (!overlaps) continue;
                String scopeHint = existing.getOwnedPaths().isEmpty() ? "整个工作区"
                    : String.join("、", existing.getOwnedPaths());
                return "当前工作区已有非隔离写子代理 " + existing.getAgentId() + "（负责范围：" + scopeHint
                    + "）正在运行；请等待其完成、改用 Git Worktree 隔离，或为并行写子代理指定互不重叠的 owned_paths。";
            }
            // 检查重叠和登记占用放在同一把锁里，防止两个任务同时通过检查。
            active.add(new ActiveWriter(agentId, ownedPaths));
            return null;
        }
    }

    /** 只移除已经结束的写任务，同会话中仍在改其他目录的任务要保留。 */
    void releaseSharedWriter(String parentSessionId, String agentId) {
        synchronized (sharedWriterLock) {
            List<ActiveWriter> active = activeSharedWriters.get(parentSessionId);
            if (active == null) {
                return;
            }
            active.removeIf(item -> item.getAgentId().equals(agentId));
            if (active.isEmpty()) {
                activeSharedWriters.remove(parentSessionId);
            }
        }
    }

    void clearSharedWriters(String parentSessionId) {
        synchronized (sharedWriterLock) {
            activeSharedWriters.remove(parentSessionId);
        }
    }

    /** 父任务结束前，通知还在后台工作的子代理停止，避免释放锁后仍有人写工作区。 */
    void cancelRunAgents(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        String pipelineRunId = parentRunId + ":pipeline";
        // 流水线派出的任务有单独的运行编号，取消时也要算进去。
        List<LiveAgent> direct = liveAgents.values().stream().filter(agent -> !agent.completion.isDone()
            && (parentRunId.equals(agent.parentRunId) || pipelineRunId.equals(agent.parentRunId))).toList();
        List<LiveAgent> all = new ArrayList<>(direct);
        for (LiveAgent descendant : liveSubtree(direct.stream().map(agent -> agent.childSessionId).toList())) {
            if (!all.contains(descendant)) {
                all.add(descendant);
            }
        }
        // 先唤醒等待结果的父任务，再发出停止请求，避免双方互相等。
        completeCancelSignal(parentRunId);
        completeCancelSignal(pipelineRunId);
        cancelLiveAgents(all, 5_000L);
        // 运行结束后连同流水线的次数、并发名额和通知回调一起清掉。
        runSessions.remove(parentRunId);
        runSessions.remove(pipelineRunId);
        readDepthSlots.remove(parentRunId);
        readDepthSlots.remove(pipelineRunId);
        writeDepthSlots.remove(parentRunId);
        writeDepthSlots.remove(pipelineRunId);
        coordinatorNotifiers.entrySet().removeIf(entry -> parentRunId.equals(entry.getValue().getRootRunId())
            || pipelineRunId.equals(entry.getValue().getRootRunId()));
    }

    /** 父代理释放工作区锁和清理工作树之前，先通知找到的子任务停止，等它们退出。 */
    void cancelDescendants(String parentChildSessionId) {
        cancelLiveAgents(liveSubtree(List.of(parentChildSessionId)), 3_000L);
    }

    /** 删除会话时，直接派出的任务和以它为根的嵌套任务都要停下。 */
    void cancelSessionAgents(String parentSessionId, long waitMillis) {
        List<LiveAgent> matching = liveAgents.values().stream()
            .filter(
                agent -> parentSessionId.equals(agent.parentSessionId) || parentSessionId.equals(agent.rootSessionId))
            .toList();
        cancelLiveAgents(matching, waitMillis);
    }

    /** 拼写错误或误传子代理 ID 时返回当前会话可用候选（优先活跃与最新记录），避免模型反复盲猜 agent_id。 */
    String availableAgentsHint(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return "";
        }
        Map<String, String> candidates = new LinkedHashMap<>();
        // 先列还在内存里的任务，优先给出最新状态。
        for (LiveAgent live : liveAgents.values()) {
            if (!parentSessionId.equals(live.parentSessionId)) continue;
            String state = live.completion.isDone() ? "done" : "running";
            String label = live.displayName == null || live.displayName.isBlank()
                ? live.agentId + " [" + state + "]" : live.agentId + " (" + live.displayName + ", " + state + ")";
            candidates.put(live.agentId, label);
            if (candidates.size() >= 8) break;
        }
        // 名额没用完再从最近的历史补齐，同一编号只出现一次。
        List<SubagentRecord> stored = store.listByParentSession(parentSessionId);
        for (int i = stored.size() - 1; i >= 0 && candidates.size() < 8; i--) {
            SubagentRecord record = stored.get(i);
            candidates.computeIfAbsent(record.agentId(),
                ignored -> record.name().isBlank() ? record.agentId() + " [" + record.status() + "]"
                    : record.agentId() + " (" + record.name() + ", " + record.status() + ")");
        }
        if (candidates.isEmpty()) {
            return "";
        }
        return "；当前会话可用子代理：" + String.join("、", candidates.values());
    }

    /** 关闭线程池之前先唤醒还在等待的调用方，并通知子任务取消。 */
    void shutdown() {
        for (CompletableFuture<Void> signal : runCancelSignals.values()) {
            signal.complete(null);
        }
        runCancelSignals.clear();
        for (LiveAgent live : liveAgents.values()) {
            live.cancel();
        }
        readDepthSlots.clear();
        writeDepthSlots.clear();
        backgroundPool.shutdownNow();
    }

    /** 从指定的父会话出发，收集还没结束的子任务。 */
    private List<LiveAgent> liveSubtree(List<String> roots) {
        Set<String> visited = new LinkedHashSet<>();
        List<LiveAgent> matches = new ArrayList<>();
        List<String> frontier = roots;
        // 每轮用刚找到的子会话作为下一轮的起点。
        while (!frontier.isEmpty()) {
            frontier = expandSubtreeLayer(frontier, visited, matches);
        }
        return matches;
    }

    /** 沿父会话编号找这一层的子代理，再拿它们的子会话编号查下一层。 */
    private List<String> expandSubtreeLayer(List<String> frontier, Set<String> visited, List<LiveAgent> matches) {
        List<String> next = new ArrayList<>();
        for (LiveAgent agent : liveAgents.values()) {
            // 这里先记下访问过的编号，再判断父会话。更深层的任务也会提前被记下，下一轮就可能漏掉。
            if (agent.completion.isDone() || !visited.add(agent.agentId)
                || !frontier.contains(agent.parentSessionId)) {
                continue;
            }
            matches.add(agent);
            next.add(agent.childSessionId);
        }
        return next;
    }

    /** 先让所有任务同时开始退出，再逐个等，避免排在后面的任务继续写文件。 */
    private static void cancelLiveAgents(List<LiveAgent> agents, long waitMillis) {
        for (LiveAgent agent : agents) {
            agent.cancel();
        }
        for (LiveAgent agent : agents) {
            awaitQuietly(agent, waitMillis);
        }
    }

    private static boolean isSameSender(String sender, String agentId, String displayName) {
        if (sender.isEmpty()) {
            return false;
        }
        return sender.equalsIgnoreCase(agentId) || (!displayName.isBlank() && sender.equalsIgnoreCase(displayName));
    }

    /** 群发给所有成员时，根会话的协调者也要收到提醒。 */
    private static boolean matchesCoordinatorMention(List<String> mentions) {
        for (String mention : mentions) {
            if (mention == null || mention.isBlank()) {
                continue;
            }
            String norm = mention.strip().toLowerCase(Locale.ROOT);
            if ("coordinator".equals(norm) || "all".equals(norm)) {
                return true;
            }
        }
        return false;
    }

    /** 消息里既可以写子代理编号，也可以直接叫它的显示名。 */
    private static boolean matchesMention(List<String> mentions, String agentId, String displayName) {
        for (String mention : mentions) {
            if (mention == null || mention.isBlank()) {
                continue;
            }
            String norm = mention.strip().toLowerCase(Locale.ROOT);
            if ("all".equals(norm) || norm.equals(agentId.toLowerCase(Locale.ROOT))
                || (!displayName.isBlank() && norm.equals(displayName.toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
    }

    @Getter
    private static class CoordinatorBinding {

        private final String rootRunId; // 根运行 ID（用于 run 取消时精准解绑）
        private final Consumer<String> notifier; // 协调者消息接收回调

        private CoordinatorBinding(String rootRunId, Consumer<String> notifier) {
            this.rootRunId = rootRunId;
            this.notifier = notifier;
        }
    }

    @Getter
    private static class ActiveWriter {

        private final String agentId; // 持有写锁的子代理 ID
        private final List<String> ownedPaths; // 声明的可写路径范围

        private ActiveWriter(String agentId, List<String> ownedPaths) {
            this.agentId = agentId;
            this.ownedPaths = ownedPaths;
        }
    }
}
