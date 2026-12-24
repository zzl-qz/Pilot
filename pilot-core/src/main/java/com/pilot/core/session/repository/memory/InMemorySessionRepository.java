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

    // 用会话级锁模拟事务：执行前记快照，抛异常时整体把事件、状态和历史版本回滚回来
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

    // 读取会话历史编辑修订号，供并发编辑做乐观锁校验
    @Override
    public long historyRevision(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            return state.historyRevision;
        }
    }

    // 历史被截断或重放后递增修订号，让旧视角客户端感知变更
    @Override
    public void advanceHistoryRevision(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            state.historyRevision++;
        }
    }

    // 创建内存会话：先建快照校验必填字段，通过后再放进 Map
    @Override
    public Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
                          boolean isBlank, String parentSessionId) {
        State state = new State(sessionId, title, workspace, createdAt, projectId, isBlank, parentSessionId);
        // 先构造快照完成必填校验，避免非法参数污染内存表
        Session snapshot = state.snapshot();
        sessions.put(sessionId, state);
        return snapshot;
    }

    // 清除空白会话标记，仅当原本是空白会话时返回 true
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

    // 记录分叉来源会话、序号和标题快照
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

    // 按置顶优先、最近活动倒序返回全部会话快照
    @Override
    public List<Session> list() {
        return sessions.values().stream()
                .map(State::snapshot)
                .sorted(SESSION_ORDER)
                .toList();
    }

    // 用户手动改名，顺便打上 titleManual 标记防止自动标题覆盖
    @Override
    public boolean rename(String sessionId, String title) {
        return mutateIfPresent(sessionId, state -> {
            state.title = title;
            state.titleManual = true;
        });
    }

    // 自动生成标题：只要用户已经手动改过名就直接跳过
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

    // 按需更新置顶或未读标记（传 null 的字段保持原样）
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

    // 仅在时间戳更新时推进最近活动时间，防止乱序事件把时间倒推回去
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

    // 返回当前会话全部事件的不可变快照
    @Override
    public List<EventEnvelope> events(String sessionId) {
        State state = require(sessionId);
        synchronized (state) {
            return List.copyOf(state.events);
        }
    }

    // 返回序号严格大于 afterSequence 的所有增量事件
    @Override
    public List<EventEnvelope> eventsAfter(String sessionId, long afterSequence) {
        State state = require(sessionId);
        synchronized (state) {
            int start = firstIndexAfter(state.events, afterSequence);
            return List.copyOf(state.events.subList(start, state.events.size()));
        }
    }

    // 截断序号 >= fromSequence 的事件（序号计数器故意不回退，防 SSE 游标撞号）
    @Override
    public int dropEventsFrom(String sessionId, long fromSequence) {
        State state = require(sessionId);
        synchronized (state) {
            int before = state.events.size();
            state.events.removeIf(envelope -> envelope.sequence() >= fromSequence);
            return before - state.events.size();
        }
    }

    // 按 (after, through] 区间分页拉回放事件，避免实时新事件混进历史页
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

    // 读取尾部事件序号与 runId，用来划定断线重连时的回放高水位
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

    // 原子递增序号并追加事件，同时推进活动时间与会话状态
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

    // 在会话锁内执行原地字段更新，会话不存在时直接返回 false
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

    // 查不到会话时直接抛 NoSuchSessionException，统一替代散落判空
    private State require(String sessionId) {
        State state = findState(sessionId);
        Checks.isNotNull(state, () -> new NoSuchSessionException(sessionId));
        return state;
    }

    // 二分查找首条序号严格大于 afterSequence 的位置，事件列表天然按序号升序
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

        // 初始化单会话的可变内存状态，默认 updatedAt 与创建时间一致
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

        // 在会话锁下拷贝一份不可变 Session 快照对外返回
        private Session snapshot() {
            synchronized (this) {
                return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived,
                        parentSessionId, updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId,
                        forkedAtSequence, forkedFromTitle, scratch);
            }
        }
    }
}
