package com.pilot.core.session.repository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;

/**
 * 会话存储端口。只负责数据读写，不处理订阅推送（那属于 {@link SessionService}）。
 *
 * <p>{@link #append} 必须原子地分配会话内递增的 {@code sequence} 并落库，
 * 保证并发发布时事件序号不重复、可按序回放。
 */
public interface SessionRepository {

    /** 同库历史修改共享一个事务；内存实现只保证当前会话的原子替换。 */
    default <T> T transaction(String sessionId, Supplier<T> work) {
        return work.get();
    }

    default long historyRevision(String sessionId) {
        return 0;
    }

    default void advanceHistoryRevision(String sessionId) {
    }

    /**
     * @param parentSessionId 侧边对话的父会话；普通对话传 {@code null}
     */
    Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
        boolean isBlank, String parentSessionId);

    /** 兼容旧调用：普通对话（没有父会话）。 */
    default Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
        boolean isBlank) {
        return create(sessionId, title, workspace, createdAt, projectId, isBlank, null);
    }

    /** 已经发过消息：清掉空白标记（幂等）。返回是否真的改动过。 */
    boolean markNotBlank(String sessionId);

    /** 归档 / 取消归档。 */
    boolean setArchived(String sessionId, boolean archived);

    /** 兼容旧调用：不归属任何项目、不是空白对话。 */
    default Session create(String sessionId, String title, String workspace, Instant createdAt) {
        return create(sessionId, title, workspace, createdAt, null, false);
    }

    /** 兼容旧调用：不归属项目的普通对话。 */
    default Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId) {
        return create(sessionId, title, workspace, createdAt, projectId, false);
    }

    Optional<Session> find(String sessionId);

    /** 按置顶、最近活动时间倒序返回全部会话。 */
    List<Session> list();

    /** 某个项目下的会话，按置顶、最近活动时间倒序。 */
    default List<Session> listByProject(String projectId) {
        return list().stream().filter(session -> Objects.equals(session.projectId(), projectId)).toList();
    }

    /** 项目下唯一的那条「未归档空白对话」，没有则返回空。 */
    default Optional<Session> findBlank(String projectId) {
        return listByProject(projectId).stream().filter(session -> session.isBlank() && !session.archived())
            .findFirst();
    }

    /** 切换会话当前使用的文件夹（同一项目绑定的其它目录）。 */
    boolean updateWorkspace(String sessionId, String workspace);

    /** 回退历史后同步会话状态，不改变事件序号。 */
    boolean updateStatus(String sessionId, SessionStatus status);

    boolean rename(String sessionId, String title);

    /** 自动标题仅在未被手动命名时更新。 */
    boolean autoRename(String sessionId, String title);

    boolean updatePreferences(String sessionId, Boolean pinned, Boolean unread);

    /** 记录检查点分叉来源血缘，用于并排对照与源对话互跳。 */
    default boolean updateForkOrigin(String sessionId, String forkedFromSessionId, long forkedAtSequence,
        String forkedFromTitle) {
        return false;
    }

    /** 标记或取消项目外临时随手会话。 */
    default boolean updateScratch(String sessionId, boolean scratch) {
        return false;
    }

    /** 用户发言或后台产生新事件时更新；打开、重命名、置顶不改变活动时间。 */
    boolean touch(String sessionId, Instant timestamp);

    /** 删除会话及其事件；返回是否真的删除了记录。 */
    boolean delete(String sessionId);

    List<EventEnvelope> events(String sessionId);

    List<EventEnvelope> eventsAfter(String sessionId, long afterSequence);

    /** 会话的事件总数。默认实现不读事件体，仅计数。 */
    default long eventCount(String sessionId) {
        return events(sessionId).size();
    }

    /**
     * 历史分页：返回序号小于 {@code before} 的最后 {@code limit} 条事件（{@code before} 为空表示从最新往前）。
     * 默认实现基于全量读取再切片，落库实现应覆盖成带 LIMIT 的查询。
     */
    default List<EventEnvelope> eventsPage(String sessionId, Long before, int limit) {
        List<EventEnvelope> all = events(sessionId);
        int end = all.size();
        if (before != null) {
            end = 0;
            while (end < all.size() && all.get(end).sequence() < before) {
                end++;
            }
        }
        int start = Math.max(0, end - Math.max(1, limit));
        return List.copyOf(all.subList(start, end));
    }

    /** 游标之后的历史页，按 sequence 升序。 */
    default List<EventEnvelope> eventsPageAfter(String sessionId, long after, int limit) {
        return eventsAfter(sessionId, after).stream().limit(Math.max(1, limit)).toList();
    }

    /** 订阅回放只读捕获的高水位以内，避免后续实时事件重复进入历史页。 */
    default List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        return eventsPageAfter(sessionId, after, limit).stream().takeWhile(event -> event.sequence() <= through)
            .toList();
    }

    /** 当前已落库的最大序号。还没有事件时返回 0。 */
    default long latestSequence(String sessionId) {
        return latestEvent(sessionId).map(EventPosition::sequence).orElse(0L);
    }

    /** 捕获回放边界时只读尾部元数据；与分配新事件的递增计数器分开。 */
    record EventPosition(long sequence, String runId) {
    }

    default Optional<EventPosition> latestEvent(String sessionId) {
        return eventsPage(sessionId, null, 1).stream().findFirst()
            .map(event -> new EventPosition(event.sequence(), event.runId()));
    }

    /**
     * 跨会话取某类型的事件（用量聚合等全库视角用），按时间升序。
     * 默认实现返回空：内存实现没有跨会话查询的场景。
     *
     * @param type 事件的 wireName，例如 {@code run.usage}
     * @param since 只取这个时刻之后的事件
     */
    default List<EventEnvelope> eventsOfType(String type, Instant since) {
        return List.of();
    }

    /**
     * 删掉序号大于等于 {@code fromSequence} 的事件。
     * 会话自己的序号计数器不动，后面新事件继续递增，避免和已经发出去的 SSE 游标撞号。
     *
     * @return 实际删掉的条数
     */
    int dropEventsFrom(String sessionId, long fromSequence);

    /**
     * 追加事件。
     *
     * @param status 追加后的会话状态，由调用方根据事件类型计算
     * @throws NoSuchSessionException 会话不存在
     */
    EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event, SessionStatus status);

    /** 清理实现自带的资源（例如数据库连接池），默认无事可做。 */
    default void close() {
    }
}
