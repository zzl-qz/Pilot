package com.pilot.core.session.repository;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.NoSuchSessionException;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 会话存储端口：仅负责会话元数据与事件流的持久化读写，订阅推送由上层 {@code SessionService} 处理
 * <p>
 * {@link #append} 必须原子分配会话内递增的 {@code sequence} 并落库，保证并发发布时事件序号唯一且可按序回放。
 */
public interface SessionRepository {

    /**
     * 同库历史修改共享一个事务；内存实现仅保证当前会话的原子替换
     */
    default <T> T transaction(String sessionId, Supplier<T> work) {
        return work.get();
    }

    default long historyRevision(String sessionId) {
        return 0;
    }

    default void advanceHistoryRevision(String sessionId) {
    }

    /**
     * 创建会话（侧边对话传入父会话 ID，普通对话传 {@code null}）
     */
    Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
                   boolean isBlank, String parentSessionId);

    /**
     * 兼容旧调用：普通对话（无父会话）
     */
    default Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId,
                           boolean isBlank) {
        return create(sessionId, title, workspace, createdAt, projectId, isBlank, null);
    }

    /**
     * 兼容旧调用：不归属任何项目、非空白对话
     */
    default Session create(String sessionId, String title, String workspace, Instant createdAt) {
        return create(sessionId, title, workspace, createdAt, null, false);
    }

    /**
     * 兼容旧调用：归属指定项目的非空白普通对话
     */
    default Session create(String sessionId, String title, String workspace, Instant createdAt, String projectId) {
        return create(sessionId, title, workspace, createdAt, projectId, false);
    }

    Optional<Session> find(String sessionId);

    /**
     * 按置顶优先、最近活动时间倒序返回全部会话
     */
    List<Session> list();

    /**
     * 某个项目下的会话，按置顶优先、最近活动时间倒序
     */
    default List<Session> listByProject(String projectId) {
        return list().stream()
                .filter(session -> Objects.equals(session.projectId(), projectId))
                .toList();
    }

    /**
     * 查找项目下唯一未归档的空白对话，不存在则返回空
     */
    default Optional<Session> findBlank(String projectId) {
        return listByProject(projectId).stream()
                .filter(session -> session.isBlank() && !session.archived())
                .findFirst();
    }

    /**
     * 清除空白会话标记（幂等），返回是否实际发生状态变更
     */
    boolean markNotBlank(String sessionId);

    /**
     * 归档或取消归档会话
     */
    boolean setArchived(String sessionId, boolean archived);

    /**
     * 切换会话当前使用的工作目录（同一项目绑定的其它目录）
     */
    boolean updateWorkspace(String sessionId, String workspace);

    /**
     * 回退历史后同步会话状态，不改变事件序号
     */
    boolean updateStatus(String sessionId, SessionStatus status);

    boolean rename(String sessionId, String title);

    /**
     * 自动生成标题，仅在未被手动命名时更新
     */
    boolean autoRename(String sessionId, String title);

    boolean updatePreferences(String sessionId, Boolean pinned, Boolean unread);

    /**
     * 记录检查点分叉来源血缘，用于并排对照与源对话互跳
     */
    default boolean updateForkOrigin(String sessionId, String forkedFromSessionId, long forkedAtSequence,
                                     String forkedFromTitle) {
        return false;
    }

    /**
     * 标记或取消项目外临时随手会话
     */
    default boolean updateScratch(String sessionId, boolean scratch) {
        return false;
    }

    /**
     * 用户发言或后台产生新事件时推进活动时间；打开、重命名、置顶不改变活动时间
     */
    boolean touch(String sessionId, Instant timestamp);

    /**
     * 删除会话及其事件，返回是否实际删除了记录
     */
    boolean delete(String sessionId);

    List<EventEnvelope> events(String sessionId);

    List<EventEnvelope> eventsAfter(String sessionId, long afterSequence);

    /**
     * 会话的事件总数；持久化实现应覆盖为仅计数的查询
     */
    default long eventCount(String sessionId) {
        return events(sessionId).size();
    }

    /**
     * 历史分页：返回序号小于 {@code before} 的最后 {@code limit} 条事件（{@code before} 为空表示从最新往前）；
     * 持久化实现应覆盖为带 LIMIT 的查询
     */
    default List<EventEnvelope> eventsPage(String sessionId, Long before, int limit) {
        List<EventEnvelope> all = events(sessionId);
        int end = findEndExclusive(all, before);
        int start = Math.max(0, end - Math.max(1, limit));
        return List.copyOf(all.subList(start, end));
    }

    // 找到第一个序号 >= before 的下标作为分页右边界（不包含）
    private static int findEndExclusive(List<EventEnvelope> all, Long before) {
        if (before == null) return all.size();
        int end = 0;
        while (end < all.size() && all.get(end).sequence() < before) {
            end++;
        }
        return end;
    }

    /**
     * 游标之后的历史页，按 sequence 升序
     */
    default List<EventEnvelope> eventsPageAfter(String sessionId, long after, int limit) {
        return eventsAfter(sessionId, after).stream()
                .limit(Math.max(1, limit))
                .toList();
    }

    /**
     * 订阅回放仅读取捕获高水位以内的历史，避免后续实时事件重复进入历史页
     */
    default List<EventEnvelope> replayPage(String sessionId, long after, long through, int limit) {
        return eventsPageAfter(sessionId, after, limit).stream()
                .takeWhile(event -> event.sequence() <= through)
                .toList();
    }

    /**
     * 当前已落库的最大序号，尚无事件时返回 0
     */
    default long latestSequence(String sessionId) {
        return latestEvent(sessionId).map(EventPosition::sequence).orElse(0L);
    }

    /**
     * 回放边界的尾部事件元数据，与分配新事件的递增序号计数器分离
     */
    record EventPosition(long sequence, String runId) {
    }

    // 取当前会话最后一条事件的序号与 runId，默认通过拉最后 1 条实现
    default Optional<EventPosition> latestEvent(String sessionId) {
        return eventsPage(sessionId, null, 1).stream()
                .findFirst()
                .map(event -> new EventPosition(event.sequence(), event.runId()));
    }

    /**
     * 跨会话按事件 wireName（如 {@code run.usage}）与起始时刻查询事件（按时间升序）；
     * 内存实现无跨会话查询需求，默认返回空
     */
    default List<EventEnvelope> eventsOfType(String type, Instant since) {
        return List.of();
    }

    /**
     * 删除序号大于等于 {@code fromSequence} 的事件并返回实际删除条数；
     * 会话序号计数器保持递增不回退，避免与已发出的 SSE 游标撞号
     */
    int dropEventsFrom(String sessionId, long fromSequence);

    /**
     * 追加事件并同步更新会话状态
     *
     * @throws NoSuchSessionException 会话不存在
     */
    EventEnvelope append(String sessionId, String runId, Instant timestamp, SessionEvent event, SessionStatus status);

    /**
     * 释放实现自带资源（如数据库连接池），默认无操作
     */
    default void close() {
    }
}
