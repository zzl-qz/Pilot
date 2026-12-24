package com.pilot.server.run;

import java.util.List;

import com.pilot.core.message.Attachment;
import com.pilot.server.run.RunStarter.QueueRequirements;
import com.pilot.server.run.RunStarter.QueuedMessage;

/**
 * 会话忙时，新消息可以留到下一轮，也可以立即送去纠正方向。排队中的消息还允许编辑和换位置。
 */
public interface RunStarterQueue {

    /** 带附件与模式信息的排队清单，顺序与 {@link #queued(String)} 一致。 */
    default List<QueuedMessage> queuedMessages(String sessionId) {
        return queued(sessionId).stream().map(text -> new QueuedMessage(text, List.of(), List.of())).toList();
    }

    /** 普通追加仅排队；默认转发到 steer 以兼容已有测试桩。 */
    default boolean followup(String sessionId, String text) {
        return steer(sessionId, text);
    }

    /** 带图片附件的追加；默认仅接受纯文本，避免不支持附件的实现静默丢弃图片。 */
    default boolean followup(String sessionId, String text, List<Attachment> attachments,
        List<Integer> imagePositions) {
        boolean plain = attachments == null || attachments.isEmpty();
        return plain && followup(sessionId, text);
    }

    /** 带独立约束与验收条件的追加；不支持要求的启动器退化为普通追加。 */
    default boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements) {
        return followup(sessionId, text, attachments, imagePositions);
    }

    /** 带显式执行模式（plan/act）的追加；默认忽略模式以兼容已有启动器。 */
    default boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements, String mode) {
        return followup(sessionId, text, attachments, imagePositions, requirements);
    }

    /** 带显式执行模式与技能名的追加；默认退化为忽略技能以兼容测试桩。 */
    default boolean followup(String sessionId, String text, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements, String mode, String skill) {
        return followup(sessionId, text, attachments, imagePositions, requirements, mode);
    }

    default boolean followup(String sessionId, QueuedMessage message) {
        return followup(sessionId, message.content(), message.attachments(), message.imagePositions(),
            message.requirements(), message.mode(), message.skill());
    }

    /** 工作区被其他会话占用时将消息排入等待队列；若入队时锁已释放则返回 false 由调用方直接启动。 */
    default boolean enqueueWaitingForWorkspace(String sessionId, String text, List<Attachment> attachments,
        List<Integer> imagePositions, QueueRequirements requirements, String mode, String skill) {
        return false;
    }

    default boolean enqueueWaitingForWorkspace(String sessionId, QueuedMessage message) {
        return enqueueWaitingForWorkspace(sessionId, message.content(), message.attachments(), message.imagePositions(),
            message.requirements(), message.mode(), message.skill());
    }

    /** 立即纠正当前运行并在下一个安全步骤注入；无活动运行时返回 false。 */
    default boolean steer(String sessionId, String text) {
        return false;
    }

    /** 从用户所见队列原子转入当前运行；版本或运行变化时保留原消息。 */
    default boolean steerQueued(String sessionId, String runId, int index, String revision) {
        return false;
    }

    /** 最后一项验收完成并释放编辑槽位后，尝试拉起等待中的下一条排队任务。 */
    default void requirementsUpdated(String sessionId) {
    }

    /** 等待当前任务结束后执行的用户消息正文列表，按入队顺序返回。 */
    default List<String> queued(String sessionId) {
        return List.of();
    }

    /** 队列是否被用户手动暂停；暂停仅阻止自动开始下一条，不打断当前运行。 */
    default boolean queueHeld(String sessionId) {
        return false;
    }

    /** 暂停或恢复队列；恢复且无运行并满足验收条件时仅尝试启动队首一次，重复调用保持幂等。 */
    default boolean setQueueHeld(String sessionId, boolean held) {
        return false;
    }

    /** 供界面展示的等待原因（手动暂停 / 等待本轮结束 / 等待验收）；可立即开始时返回空串。 */
    default String queueWaitingReason(String sessionId) {
        return "";
    }

    default void discardSteering(String sessionId) {
    }

    /** 修改队列中指定下标（从 0 开始）的消息正文。 */
    default boolean editQueued(String sessionId, int index, String text) {
        return false;
    }

    default boolean editQueued(String sessionId, int index, String text, String revision) {
        return editQueued(sessionId, index, text, null, revision);
    }

    /** 同时更新正文与独立约束/验收条件；requirements 为 null 时保留原要求。 */
    default boolean editQueued(String sessionId, int index, String text, QueueRequirements requirements,
        String revision) {
        return (revision == null || RunStarter.queueRevision(queuedMessages(sessionId)).equals(revision))
            && editQueued(sessionId, index, text);
    }

    /** 将指定下标的消息往前挪一位，文字与图片作为整体交换。 */
    default boolean moveQueuedUp(String sessionId, int index) {
        return false;
    }

    /** 将指定下标的消息一次性拖拽移动到目标位置，文字与图片作为整体移动。 */
    default boolean moveQueued(String sessionId, int from, int to) {
        return false;
    }

    /** 拖动期间队列可能已经往前走了一项，版本对不上就不能再按原下标移动。 */
    default boolean moveQueued(String sessionId, int from, int to, String revision) {
        return (revision == null || RunStarter.queueRevision(queuedMessages(sessionId)).equals(revision))
            && moveQueued(sessionId, from, to);
    }

    /** 从队列中移除指定下标（从 0 开始）的消息。 */
    default boolean removeQueued(String sessionId, int index) {
        return false;
    }

    /** 带版本号的删除请求只对当时看到的队列有效，免得误删补到同一位置的下一条。 */
    default boolean removeQueued(String sessionId, int index, String revision) {
        return (revision == null || RunStarter.queueRevision(queuedMessages(sessionId)).equals(revision))
            && removeQueued(sessionId, index);
    }
}
