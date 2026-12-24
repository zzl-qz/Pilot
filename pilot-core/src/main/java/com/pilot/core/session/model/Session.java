package com.pilot.core.session.model;

import com.pilot.kit.util.Checks;

import java.time.Instant;

/**
 * 会话（对话 Thread）不可变快照，事件列表由上层会话服务按需读取
 */
public record Session(
        String id,
        String title,
        Instant createdAt,
        SessionStatus status,
        String workspace,
        String projectId,
        boolean isBlank,
        boolean archived,
        String parentSessionId,
        Instant updatedAt,
        boolean pinned,
        boolean unread,
        boolean titleManual,
        long historyRevision,
        String forkedFromSessionId,
        long forkedAtSequence,
        String forkedFromTitle,
        boolean scratch) {

    // 紧凑构造：校验核心字段并把空白可选字段归一成 null，防止出现负的分叉序号
    public Session {
        Checks.isNotBlank(id, "id 不能为空");
        title = Checks.isNotBlank(title, "title 不能为空");
        Checks.isNotNull(createdAt, "createdAt 不能为空");
        Checks.isNotNull(status, "status 不能为空");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        workspace = blankToNull(workspace);
        projectId = blankToNull(projectId);
        parentSessionId = blankToNull(parentSessionId);
        forkedFromSessionId = blankToNull(forkedFromSessionId);
        forkedFromTitle = blankToNull(forkedFromTitle);
        forkedAtSequence = Math.max(0L, forkedAtSequence);
    }

    // 兼容不含分叉血缘与 scratch 标记的 14 参构造
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
                   boolean isBlank, boolean archived, String parentSessionId, Instant updatedAt, boolean pinned,
                   boolean unread, boolean titleManual, long historyRevision) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, updatedAt, pinned,
                unread, titleManual, historyRevision, null, 0L, null, false);
    }

    // 兼容未传 historyRevision 的 13 参构造（修订号默认从 0 开始）
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
                   boolean isBlank, boolean archived, String parentSessionId, Instant updatedAt, boolean pinned,
                   boolean unread, boolean titleManual) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, updatedAt, pinned,
                unread, titleManual, 0, null, 0L, null, false);
    }

    /**
     * 兼容历史调用：最近活动默认为创建时间，标题尚未手动编辑
     */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
                   boolean isBlank, boolean archived, String parentSessionId) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, createdAt, false,
                false, false);
    }

    /**
     * 兼容旧调用：不归属项目，也不是空白对话
     */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace) {
        this(id, title, createdAt, status, workspace, null, false, false, null);
    }

    /**
     * 兼容旧调用：不归属项目的普通对话
     */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace,
                   String projectId) {
        this(id, title, createdAt, status, workspace, projectId, false, false, null);
    }

    /**
     * 兼容旧调用：没有父会话（非侧边对话）
     */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
                   boolean isBlank, boolean archived) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, null);
    }

    /**
     * 是否为从主对话分叉出来的临时侧边对话
     */
    public boolean isSide() {
        return parentSessionId != null;
    }

    /**
     * 更新空白会话标记（发过消息后不可再变回空白对话）
     */
    public Session withBlank(boolean blank) {
        return new Session(id, title, createdAt, status, workspace, projectId, blank, archived, parentSessionId,
                updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
                forkedFromTitle, scratch);
    }

    // 返回切换归档状态后的新快照
    public Session withArchived(boolean value) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, value, parentSessionId,
                updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
                forkedFromTitle, scratch);
    }

    // 返回手动改名后的新快照，同时锁定 titleManual 避免后续自动命名覆盖
    public Session withTitle(String newTitle) {
        return new Session(id, newTitle, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
                updatedAt, pinned, unread, true, historyRevision, forkedFromSessionId, forkedAtSequence,
                forkedFromTitle, scratch);
    }

    // 返回切换工作目录后的新快照
    public Session withWorkspace(String newWorkspace) {
        return new Session(id, title, createdAt, status, newWorkspace, projectId, isBlank, archived, parentSessionId,
                updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
                forkedFromTitle, scratch);
    }

    // 补录检查点分叉血缘信息，方便前端展示来源并跳回原对话
    public Session withForkOrigin(String sourceSessionId, long sourceSequence, String sourceTitle) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
                updatedAt, pinned, unread, titleManual, historyRevision, sourceSessionId, sourceSequence, sourceTitle,
                scratch);
    }

    // 标记或取消临时随手会话
    public Session withScratch(boolean value) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
                updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
                forkedFromTitle, value);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
