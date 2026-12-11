package com.pilot.core.session.model;

import java.time.Instant;
import java.util.Objects;

import com.pilot.kit.util.Checks;

/**
 * 会话（对话 Thread）快照。事件列表通过 {@link SessionService#events(String)} 读取。
 *
 * @param workspace       会话当前使用的本地工作区绝对路径；为 {@code null} 表示使用服务端默认工作区
 * @param projectId       所属项目；为 {@code null} 表示历史数据（项目制改造之前创建的会话）
 * @param isBlank         还没有发过任何消息。同一项目下最多只有一条未归档的空白对话
 * @param archived        已归档：不再出现在主列表，但数据和事件都保留
 * @param parentSessionId     侧边对话（对齐 Codex 的 /side）：从哪条主对话分叉出来；普通对话为 {@code null}
 * @param forkedFromSessionId 从检查点分叉出的独立主对话来源会话 ID（不隐藏于主列表）
 * @param forkedAtSequence    分叉时源会话的事件序号
 * @param forkedFromTitle     分叉时源会话标题快照
 * @param scratch             是否为不绑定仓库的项目外临时随手会话
 */
public record Session(String id, String title, Instant createdAt, SessionStatus status, String workspace,
    String projectId, boolean isBlank, boolean archived, String parentSessionId, Instant updatedAt, boolean pinned,
    boolean unread, boolean titleManual, long historyRevision, String forkedFromSessionId, long forkedAtSequence,
    String forkedFromTitle, boolean scratch) {
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
        boolean isBlank, boolean archived, String parentSessionId, Instant updatedAt, boolean pinned, boolean unread,
        boolean titleManual, long historyRevision) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, updatedAt, pinned,
            unread, titleManual, historyRevision, null, 0L, null, false);
    }

    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
        boolean isBlank, boolean archived, String parentSessionId, Instant updatedAt, boolean pinned, boolean unread,
        boolean titleManual) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, updatedAt, pinned,
            unread, titleManual, 0, null, 0L, null, false);
    }

    /** 兼容历史调用：最近活动默认为创建时间，标题尚未手动编辑。 */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
        boolean isBlank, boolean archived, String parentSessionId) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId, createdAt, false,
            false, false);
    }

    /** 兼容旧调用：不归属项目，也不是空白对话。 */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace) {
        this(id, title, createdAt, status, workspace, null, false, false, null);
    }

    /** 兼容旧调用：不归属项目的普通对话。 */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace,
        String projectId) {
        this(id, title, createdAt, status, workspace, projectId, false, false, null);
    }

    /** 兼容旧调用：没有父会话（不是侧边对话）。 */
    public Session(String id, String title, Instant createdAt, SessionStatus status, String workspace, String projectId,
        boolean isBlank, boolean archived) {
        this(id, title, createdAt, status, workspace, projectId, isBlank, archived, null);
    }

    public Session {
        Checks.isNotBlank(id, () -> new IllegalArgumentException("id must not be blank"));
        Checks.isNotBlank(title, () -> new IllegalArgumentException("title must not be blank"));
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(status, "status must not be null");
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        title = title.strip();
        if (workspace != null) {
            workspace = workspace.strip();
            if (workspace.isEmpty()) {
                workspace = null;
            }
        }
        if (projectId != null) {
            projectId = projectId.strip();
            if (projectId.isEmpty()) {
                projectId = null;
            }
        }
        if (parentSessionId != null) {
            parentSessionId = parentSessionId.strip();
            if (parentSessionId.isEmpty()) {
                parentSessionId = null;
            }
        }
        if (forkedFromSessionId != null) {
            forkedFromSessionId = forkedFromSessionId.strip();
            if (forkedFromSessionId.isEmpty()) {
                forkedFromSessionId = null;
            }
        }
        if (forkedFromTitle != null) {
            forkedFromTitle = forkedFromTitle.strip();
            if (forkedFromTitle.isEmpty()) {
                forkedFromTitle = null;
            }
        }
        forkedAtSequence = Math.max(0L, forkedAtSequence);
    }

    /** 是从主对话分叉出来的临时侧边对话。 */
    public boolean isSide() {
        return parentSessionId != null;
    }

    /** 发过消息之后就不能再变回空白对话。 */
    public Session withBlank(boolean blank) {
        return new Session(id, title, createdAt, status, workspace, projectId, blank, archived, parentSessionId,
            updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
            forkedFromTitle, scratch);
    }

    public Session withArchived(boolean value) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, value, parentSessionId,
            updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
            forkedFromTitle, scratch);
    }

    public Session withTitle(String newTitle) {
        return new Session(id, newTitle, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
            updatedAt, pinned, unread, true, historyRevision, forkedFromSessionId, forkedAtSequence, forkedFromTitle,
            scratch);
    }

    public Session withWorkspace(String newWorkspace) {
        return new Session(id, title, createdAt, status, newWorkspace, projectId, isBlank, archived, parentSessionId,
            updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
            forkedFromTitle, scratch);
    }

    public Session withForkOrigin(String sourceSessionId, long sourceSequence, String sourceTitle) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
            updatedAt, pinned, unread, titleManual, historyRevision, sourceSessionId, sourceSequence, sourceTitle,
            scratch);
    }

    public Session withScratch(boolean value) {
        return new Session(id, title, createdAt, status, workspace, projectId, isBlank, archived, parentSessionId,
            updatedAt, pinned, unread, titleManual, historyRevision, forkedFromSessionId, forkedAtSequence,
            forkedFromTitle, value);
    }
}
