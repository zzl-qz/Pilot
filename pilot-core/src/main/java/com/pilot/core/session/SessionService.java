package com.pilot.core.session;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.EventType;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.Run;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.kit.util.Checks;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 会话应用服务：负责会话生命周期、历史写入与按会话加锁排序，事件回放与实时投递委托给 {@link SessionEventTransport}
 */
public class SessionService implements AutoCloseable {

    /** 历史修订号已变更时抛出的并发冲突异常 */
    public static class HistoryChangedException extends RuntimeException {
        public HistoryChangedException() {
            super("会话历史已变化，请重新加载后操作");
        }
    }

    /** 事件流运行期诊断指标快照 */
    public record StreamMetrics(int subscriptions, int workers, long queuedBytes, long peakQueuedBytes,
                                long deliveredEvents, long replayNanos, long previewInputs, long previewOutputs,
                                int pendingPreviews, long livePreviewBytes, int livePreviewSessions, int replayPages,
                                int peakReplayPages, Map<String, Long> closeReasons) {
    }

    private final Clock clock; // 时间源，便于测试确定性注入
    private final SessionRepository repository; // 会话与事件持久化仓储
    private final SessionEventTransport transport; // 预览聚合与订阅投递中心
    private final ConcurrentMap<String, Object> locks = new ConcurrentHashMap<>(); // sessionId -> 会话串行锁
    private volatile SessionActivityListener activityListener = SessionActivityListener.NONE; // 会话开停通知端口

    public SessionService() {
        this(Clock.systemUTC(), new InMemorySessionRepository());
    }

    public SessionService(Clock clock) {
        this(clock, new InMemorySessionRepository());
    }

    public SessionService(Clock clock, SessionRepository repository) {
        this(clock, repository, EventStreamLimits.defaults());
    }

    public SessionService(Clock clock, SessionRepository repository, EventStreamLimits limits) {
        this(clock, repository, limits, PreviewLimits.defaults());
    }

    // 全参数构造：装配时间源、会话仓储与事件流/预览两套有界预算
    public SessionService(Clock clock, SessionRepository repository, EventStreamLimits limits,
                          PreviewLimits previewLimits) {
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.transport = new SessionEventTransport(this.repository,
                Checks.isNotNull(limits, "limits 不能为空"),
                Checks.isNotNull(previewLimits, "previewLimits 不能为空"));
    }

    /** 注册会话开停通知（后注册的替换先前的，传 null 恢复为空实现） */
    public void setActivityListener(SessionActivityListener listener) {
        this.activityListener = listener == null ? SessionActivityListener.NONE : listener;
    }

    public Session createSession(String title) {
        return createSession(title, null);
    }

    public Session createSession(String title, String workspace) {
        return createSession(title, workspace, null);
    }

    public Session createSession(String title, String workspace, String projectId) {
        return createSession(title, workspace, projectId, false);
    }

    public Session createSession(String title, String workspace, String projectId, boolean isBlank) {
        return createSession(title, workspace, projectId, isBlank, null);
    }

    /**
     * 创建会话并通知生命周期监听器（workspace/projectId/parentSessionId 空白时归一化为 null）
     */
    public Session createSession(String title, String workspace, String projectId, boolean isBlank,
                                 String parentSessionId) {
        String cleanTitle = Checks.isNotBlank(title, "title 不能为空");
        Session created = repository.create("ses_" + UUID.randomUUID(), cleanTitle, normalizeOptional(workspace),
                clock.instant(), normalizeOptional(projectId), isBlank, normalizeOptional(parentSessionId));
        activityListener.started(created);
        return created;
    }

    public Optional<Session> findBlank(String projectId) {
        return repository.findBlank(projectId);
    }

    /** 归档或取消归档，状态实际变化后触发开停通知 */
    public boolean setArchived(String sessionId, boolean archived) {
        if (!repository.setArchived(sessionId, archived)) return false;
        Session session = repository.find(sessionId).orElse(null);
        if (session == null) return true;
        if (archived) {
            activityListener.stopped(session);
        } else {
            activityListener.started(session);
        }
        return true;
    }

    public boolean moveToWorkspace(String sessionId, String workspace) {
        return repository.updateWorkspace(sessionId, Checks.isNotBlank(workspace, "workspace 不能为空"));
    }

    public boolean updateScratch(String sessionId, boolean scratch) {
        return repository.updateScratch(sessionId, scratch);
    }

    public Optional<Session> find(String sessionId) {
        return sessionId == null ? Optional.empty() : repository.find(sessionId);
    }

    public List<Session> list() {
        return repository.list();
    }

    public List<Session> listByProject(String projectId) {
        return repository.listByProject(projectId);
    }

    public boolean rename(String sessionId, String title) {
        return repository.rename(sessionId, Checks.isNotBlank(title, "title 不能为空"));
    }

    public boolean updatePreferences(String sessionId, Boolean pinned, Boolean unread) {
        return repository.updatePreferences(sessionId, pinned, unread);
    }

    public boolean updateForkOrigin(String sessionId, String forkedFromSessionId, long forkedAtSequence,
                                    String forkedFromTitle) {
        return repository.updateForkOrigin(sessionId, forkedFromSessionId, forkedAtSequence, forkedFromTitle);
    }

    public boolean touch(String sessionId) {
        return repository.touch(sessionId, clock.instant());
    }

    /**
     * 标记会话已承接真实用户消息：自动命名、清除空白标记并解除意外归档
     */
    public void markUsed(String sessionId, String firstInput) {
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            Session current = repository.find(sessionId).orElse(null);
            if (current == null) {
                return;
            }

            // 还没手动改过名且仍是空白/占位标题时，顺手用首条用户输入自动起名
            if (shouldAutoRename(current) && firstInput != null && !firstInput.isBlank()) {
                repository.autoRename(sessionId, SessionTitles.from(firstInput));
            }

            // 清除空白标记、解除意外归档并推进最近活动时间，让会话立刻浮到列表顶部
            if (current.isBlank()) {
                repository.markNotBlank(sessionId);
            }
            if (current.archived()) {
                repository.setArchived(sessionId, false);
            }
            repository.touch(sessionId, clock.instant());
        }
    }

    /**
     * 删除会话：先刷丢预览并断开所有订阅者，再删除持久化数据与锁条目
     */
    public boolean delete(String sessionId) {
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            transport.finishPreview(sessionId, true);
            transport.clearSession(sessionId);
            boolean deleted = repository.delete(sessionId);
            locks.remove(sessionId, lock);
            return deleted;
        }
    }

    /** 记录用户消息并开启新运行，立即写入 run.started 事件 */
    public Run sendMessage(String sessionId, String content) {
        String cleanContent = Checks.isNotBlank(content, "content 不能为空");
        String runId = "run_" + UUID.randomUUID();
        Instant startedAt = clock.instant();
        publish(sessionId, runId, new RunStarted(cleanContent));
        return new Run(runId, sessionId, startedAt);
    }

    /**
     * 推送不落库的临时流式预览：沿用最后一条已落库事件序号，避免前端游标越过正式事件
     */
    public void preview(String sessionId, String runId, SessionEvent event) {
        Checks.isNotNull(runId, "runId 不能为空");
        Checks.isNotNull(event, "event 不能为空");
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            LongSupplier sequenceWithoutPending = () -> resolvePreviewSequence(sessionId, runId, lock);
            transport.acceptPreview(sessionId, runId, event, clock.instant(), sequenceWithoutPending, task -> {
                synchronized (lock) {
                    task.run();
                }
            });
        }
    }

    /**
     * 在会话锁内追加正式事件并推送给所有当前订阅者
     */
    public EventEnvelope publish(String sessionId, String runId, SessionEvent event) {
        Checks.isNotNull(runId, "runId 不能为空");
        Checks.isNotNull(event, "event 不能为空");
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            // 1. 校验会话存在并先刷出尚未发出的预览窗口，保证事件顺序严格一致
            Session current = repository.find(sessionId).orElseGet(() -> {
                locks.remove(sessionId, lock);
                throw new NoSuchSessionException(sessionId);
            });
            transport.finishPreview(sessionId, false);

            // 2. 推演目标状态，首条消息触发自动命名、去空白与恢复可见
            SessionStatus status = SessionStatusTransitions.next(current.status(), event);
            applyRunStartedSideEffects(sessionId, current, event);

            // 3. 落库并发布给实时订阅者
            EventEnvelope envelope = repository.append(sessionId, runId, clock.instant(), event, status);
            transport.eventAppended(envelope, status.terminal());
            return envelope;
        }
    }

    public List<EventEnvelope> events(String sessionId) {
        return repository.events(sessionId);
    }

    public List<EventEnvelope> eventsAfter(String sessionId, long afterSequence) {
        return repository.eventsAfter(sessionId, afterSequence);
    }

    public long eventCount(String sessionId) {
        return repository.eventCount(sessionId);
    }

    public List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        return repository.replayPage(sessionId, after, through, limit);
    }

    public long latestSequence(String sessionId) {
        return repository.latestSequence(sessionId);
    }

    public List<EventEnvelope> eventsPage(String sessionId, Long before, int limit) {
        return repository.eventsPage(sessionId, before, limit);
    }

    public List<EventEnvelope> eventsPageAfter(String sessionId, long after, int limit) {
        return repository.eventsPageAfter(sessionId, after, limit);
    }

    public int dropEventsFrom(String sessionId, long fromSequence) {
        return editHistory(sessionId, fromSequence, null, () -> {
        });
    }

    public long historyRevision(String sessionId) {
        return repository.historyRevision(sessionId);
    }

    /**
     * 在同一会话锁与仓储事务内执行外部写入与事件截断，提交后使所有旧订阅失效
     */
    public int editHistory(String sessionId, long fromSequence, Long expectedRevision, Runnable otherWrites) {
        Checks.isNotNull(otherWrites, "otherWrites 不能为空");
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            // 先校验会话存在并把挂着的预览刷出，避免截断后仍有旧预览漂出来
            Checks.isTrue(repository.find(sessionId).isPresent(), () -> new NoSuchSessionException(sessionId));
            transport.finishPreview(sessionId, false);

            // 在同一个仓储事务里做乐观锁校验、外部联动写入、截断事件、重算状态并递增历史修订号
            int removed = repository.transaction(sessionId, () -> {
                Checks.isTrue(expectedRevision == null || historyRevision(sessionId) == expectedRevision,
                        HistoryChangedException::new);
                otherWrites.run();
                int count = repository.dropEventsFrom(sessionId, fromSequence);
                SessionStatus status = SessionStatusTransitions.replay(repository.events(sessionId));
                repository.updateStatus(sessionId, status);
                repository.advanceHistoryRevision(sessionId);
                return count;
            });

            // 历史已经改写，清掉实时缓存并断开旧订阅，逼前端重新拉最新历史
            transport.clearSession(sessionId);
            return removed;
        }
    }

    public EventSubscription subscribe(String sessionId, long afterSequence, Consumer<EventEnvelope> listener) {
        return subscribe(sessionId, afterSequence, listener, () -> {
        });
    }

    public EventSubscription subscribe(String sessionId, long afterSequence, Consumer<EventEnvelope> listener,
                                       Runnable onClosed) {
        return subscribe(sessionId, afterSequence, null, listener, onClosed);
    }

    public EventSubscription subscribe(String sessionId, long afterSequence, Long expectedRevision,
                                       Consumer<EventEnvelope> listener, Runnable onClosed) {
        return subscribe(sessionId, afterSequence, expectedRevision, listener, null, onClosed);
    }

    public EventSubscription subscribe(String sessionId, long afterSequence, Long expectedRevision,
                                       Consumer<EventEnvelope> listener, Consumer<EventReference> references,
                                       Runnable onClosed) {
        return subscribe(sessionId, afterSequence, expectedRevision, listener, references, null, onClosed);
    }

    /**
     * 完整订阅入口：会话锁内仅做高水位捕获与监听登记，历史查询与投递全部在锁外执行
     */
    public EventSubscription subscribe(String sessionId, long afterSequence, Long expectedRevision,
                                       Consumer<EventEnvelope> listener, Consumer<EventReference> references,
                                       Consumer<LiveOutput> snapshots, Runnable onClosed) {
        Checks.isNotNull(listener, "listener 不能为空");
        SessionEventDelivery delivery;
        Object lock = lockFor(sessionId);
        synchronized (lock) {
            // 1. 校验会话存在、刷出待定预览并核对历史修订号
            Session current = repository.find(sessionId).orElse(null);
            if (current == null) {
                locks.remove(sessionId, lock);
                throw new NoSuchSessionException(sessionId);
            }
            transport.finishPreview(sessionId, false);
            long revision = historyRevision(sessionId);
            Checks.isTrue(expectedRevision == null || revision == expectedRevision, HistoryChangedException::new);

            // 2. 捕获高水位序号、实时快照并登记订阅管道
            Optional<SessionRepository.EventPosition> latest = repository.latestEvent(sessionId);
            long highWater = latest.map(SessionRepository.EventPosition::sequence).orElse(0L);
            LiveOutput snapshot = snapshots == null
                    ? null
                    : transport.snapshot(sessionId, latest.map(SessionRepository.EventPosition::runId).orElse(""),
                            highWater, revision, highWater > 0 && !current.status().terminal());
            delivery = transport.register(sessionId, listener, references, onClosed, Math.max(0, afterSequence),
                    highWater, revision, snapshots, snapshot);
        }

        // 3. 释放会话锁后再启动回放与实时投递线程
        delivery.start();
        return delivery;
    }

    public int subscriberCount() {
        return transport.subscriberCount();
    }

    public StreamMetrics streamMetrics() {
        return transport.metrics();
    }

    @Override
    public void close() {
        transport.close();
    }

    private Object lockFor(String sessionId) {
        Checks.isNotNull(sessionId, "sessionId 不能为空");
        return locks.computeIfAbsent(sessionId, key -> new Object());
    }

    // 为临时预览找一个合法的基准落库序号：会话不存在、已终态或已换新 runId 时返回 0 丢弃迟到预览
    private long resolvePreviewSequence(String sessionId, String runId, Object lock) {
        Session session = repository.find(sessionId).orElse(null);
        if (session == null) {
            locks.remove(sessionId, lock);
            return 0L;
        }
        if (session.status().terminal()) {
            return 0L;
        }

        // 只允许属于当前最新一次运行的预览通过，防上一轮的迟到增量串到新一轮里
        Optional<SessionRepository.EventPosition> latest = repository.latestEvent(sessionId);
        if (latest.isEmpty() || !latest.get().runId().equals(runId)) {
            return 0L;
        }
        return repository.latestSequence(sessionId);
    }

    // 收到首条 RUN_STARTED 时顺手触发自动命名、去空白和取消归档
    private void applyRunStartedSideEffects(String sessionId, Session current, SessionEvent event) {
        if (event.type() != EventType.RUN_STARTED) return;
        if (shouldAutoRename(current)) {
            repository.autoRename(sessionId, SessionTitles.from(((RunStarted) event).input()));
        }
        repository.markNotBlank(sessionId);
        if (current.archived()) {
            repository.setArchived(sessionId, false);
        }
    }

    private static boolean shouldAutoRename(Session current) {
        return !current.titleManual() && (current.isBlank() || SessionTitles.placeholder(current.title()));
    }

    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
