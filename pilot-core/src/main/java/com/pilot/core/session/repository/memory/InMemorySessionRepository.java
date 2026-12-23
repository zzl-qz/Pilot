package com.pilot.core.session.repository.memory;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 进程内会话存储实现：用于默认装配与单元测试，重启后数据不保留
 */
public class InMemorySessionRepository implements SessionRepository {

    private static final Comparator<Session> SESSION_ORDER = Comparator.comparing(Session::pinned).reversed()
            .thenComparing(Session::updatedAt, Comparator.reverseOrder())
            .thenComparing(Session::id); // 会话列表排序：置顶优先、活动时间倒序、ID 兜底

    private final ConcurrentMap<String, State> sessions = new ConcurrentHashMap<>(); // sessionId -> 会话可变状态

    @Override
    public <T> T transaction(String sessionId, Supplier<T> work) {
        Checks.isNotNull(work, "work 不能为空");
        State state = require(sessionId);
        synchronized (state) {
            // 1. 捕获事务前状态快照，异常时整体回滚
            List<EventEnvelope> before = List.copyOf(state.events);
            SessionStatus status = state.status;
            long revision = state.historyRevision;

            // 2. 执行回调并在失败时恢复事件流、会话状态与历史修订号
            try {
                return work.get();
            } catch (RuntimeException | Error failure) {
                state.events.clear();
                state.events.addAll(before);
                state.status = status;
                state.historyRevision = revision;
                throw failure;
            }
        }
    }

    @Override
    public long historyRevision(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            return state.historyRevision;
        }
    }

    @Override
    public void advanceHistoryRevision(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            state.historyRevision++;
        }
    }

    @Override
    public Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
                          boolean isBlank, String parentSessionId) {
        State state = new State(sessionId, title, workspace, createdAt, projectId, isBlank, parentSessionId);
        // 先构造快照完成必填校验，避免非法参数污染内存表
        Session snapshot = state.snapshot();
        sessions.put(sessionId, state);
        return snapshot;
    }

    @Override
    public boolean markNotBlank(String sessionId) {
        State state = findState(sessionId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            boolean changed = state.isBlank;
            state.isBlank = false;
            return changed;
        }
    }

    @Override
    public boolean setArchived(String sessionId, boolean archived) {
        return mutateIfPresent(sessionId, state -> state.archived = archived);
    }

    @Override
    public boolean updateWorkspace(String sessionId, String workspace) {
        return mutateIfPresent(sessionId, state -> state.workspace = workspace);
    }

    @Override
    public boolean updateForkOrigin(String sessionId, String forkedFromSessionId, long forkedAtSequence,
                                    String forkedFromTitle) {
        return mutateIfPresent(sessionId, state -> {
            state.forkedFromSessionId = forkedFromSessionId;
            state.forkedAtSequence = Math.max(0L, forkedAtSequence);
            state.forkedFromTitle = forkedFromTitle;
        });
    }

    @Override
    public boolean updateScratch(String sessionId, boolean scratch) {
        return mutateIfPresent(sessionId, state -> state.scratch = scratch);
    }

    @Override
    public boolean updateStatus(String sessionId, SessionStatus status) {
        return mutateIfPresent(sessionId, state -> state.status = status);
    }

    @Override
    public Optional<Session> find(String sessionId) {
        State state = findState(sessionId);
        return state == null ? Optional.empty() : Optional.of(state.snapshot());
    }

    @Override
    public List<Session> list() {
        return sessions.values().stream()
                .map(State::snapshot)
                .sorted(SESSION_ORDER)
                .toList();
    }

    @Override
    public boolean rename(String sessionId, String title) {
        return mutateIfPresent(sessionId, state -> {
            state.title = title;
            state.titleManual = true;
        });
    }

    @Override
    public boolean autoRename(String sessionId, String title) {
        State state = require(sessionId);
        synchronized (state) {
            if (state.titleManual) {
                return false;
            }
            state.title = title;
            return true;
        }
    }

    @Override
    public boolean updatePreferences(String sessionId, Boolean pinned, Boolean unread) {
        State state = require(sessionId);
        synchronized (state) {
            if (pinned != null) {
                state.pinned = pinned;
            }
            if (unread != null) {
                state.unread = unread;
            }
            return true;
        }
    }

    @Override
    public boolean touch(String sessionId, Instant timestamp) {
        Checks.isNotNull(timestamp, "timestamp 不能为空");
        State state = require(sessionId);
        synchronized (state) {
            if (timestamp.isAfter(state.updatedAt)) {
                state.updatedAt = timestamp;
            }
            return true;
        }
    }

    @Override
    public boolean delete(String sessionId) {
        return sessionId != null && sessions.remove(sessionId) != null;
    }

    @Override
    public List<EventEnvelope> events(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            return List.copyOf(state.events);
        }
    }

    @Override
    public List<EventEnvelope> eventsAfter(String sessionId, long afterSequence) {
        State state = require(sessionId);
        synchronized (state) {
            int start = firstIndexAfter(state.events, afterSequence);
            return List.copyOf(state.events.subList(start, state.events.size()));
        }
    }

    @Override
    public int dropEventsFrom(String sessionId, long fromSequence) {
        State state = require(sessionId);
        synchronized (state) {
            int before = state.events.size();
            state.events.removeIf(envelope -> envelope.sequence() >= fromSequence);
            return before - state.events.size();
        }
    }

    @Override
    public List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        State state = require(sessionId);
        synchronized (state) {
            // 1. 二分定位首条序号大于 after 的事件下标
            int start = firstIndexAfter(state.events, after);

            // 2. 在 [after+1, through] 范围内按页上限收集
            int pageSize = Math.max(1, limit);
            List<EventEnvelope> page = new ArrayList<>();
            for (int i = start; i < state.events.size() && page.size() < pageSize; i++) {
                EventEnvelope event = state.events.get(i);
                if (event.sequence() > through) {
                    break;
                }
                page.add(event);
            }
            return List.copyOf(page);
        }
    }

    @Override
    public Optional<EventPosition> latestEvent(String sessionId) {
        State state = findState(sessionId);
        if (state == null) {
            return Optional.empty();
        }
        synchronized (state) {
            if (state.events.isEmpty()) {
                return Optional.empty();
            }
            EventEnvelope event = state.events.getLast();
            return Optional.of(new EventPosition(event.sequence(), event.runId()));
        }
    }

    @Override
    public EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event,
                                SessionStatus status) {
        State state = require(sessionId);
        synchronized (state) {
            // 先构造并校验信封再推进序号，防止异常调用留下空洞
            long nextSequence = state.sequence + 1;
            EventEnvelope envelope = EventEnvelope.of(nextSequence, timestamp, sessionId, runId, event);
            state.sequence = nextSequence;
            state.events.add(envelope);
            if (timestamp.isAfter(state.updatedAt)) {
                state.updatedAt = timestamp;
            }
            state.status = status;
            return envelope;
        }
    }

    private State findState(String sessionId) {
        return sessionId == null ? null : sessions.get(sessionId);
    }

    private boolean mutateIfPresent(String sessionId, Consumer<State> updater) {
        State state = findState(sessionId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            updater.accept(state);
        }
        return true;
    }

    private State require(String sessionId) {
        State state = findState(sessionId);
        Checks.isNotNull(state, () -> new NoSuchSessionException(sessionId));
        return state;
    }

    private static int firstIndexAfter(List<EventEnvelope> events, long afterSequence) {
        int lo = 0;
        int hi = events.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (events.get(mid).sequence() <= afterSequence) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * 单会话的内存状态载体，所有读写在实例监视器锁下保持原子一致
     */
    private static class State {

        private final String id; // 会话 ID
        private final Instant createdAt; // 创建时间
        private final String projectId; // 所属项目 ID（可空）
        private final String parentSessionId; // 侧边对话父会话 ID（可空）
        private final List<EventEnvelope> events = new ArrayList<>(); // 按 sequence 递增排列的事件流
        private String title; // 当前标题
        private String workspace; // 工作目录
        private SessionStatus status = SessionStatus.CREATED; // 当前运行状态
        private long sequence; // 单调递增的事件序号计数器
        private long historyRevision; // 历史编辑修订号
        private boolean isBlank; // 是否尚未发言的空白会话
        private boolean archived; // 是否已归档
        private Instant updatedAt; // 最近活动时间
        private boolean pinned; // 是否置顶
        private boolean unread; // 是否存在未读回复
        private boolean titleManual; // 标题是否经由用户手动修改
        private String forkedFromSessionId; // 分叉来源会话 ID
        private long forkedAtSequence; // 分叉点事件序号
        private String forkedFromTitle; // 分叉来源标题快照
        private boolean scratch; // 是否为项目外临时随手会话

        private State(String id, String title, String workspace, Instant createdAt, String projectId, boolean isBlank,
                      String parentSessionId) {
            this.id = id;
            this.title = title;
            this.workspace = workspace;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
            this.projectId = projectId;
            this.isBlank = isBlank;
            this.parentSessionId = parentSessionId;
        }

        private Session snapshot() {
            synchronized (this) {
                return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived,
                        parentSessionId, updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId,
                        forkedAtSequence, forkedFromTitle, scratch);
            }
        }
    }
}
