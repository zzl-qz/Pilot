package com.pilot.server.coordination;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.coordination.WorkspaceEventDraft;
import com.pilot.core.coordination.WorkspaceEventPublisher;
import com.pilot.core.coordination.WorkspaceEventType;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunStarted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.SessionActivityListener;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 会话生命周期与会话内事件到工作区协调事件的单向映射中继。
 *
 * <p>只做轻量投影，不读文件内容、不回写会话历史；发布异常仅记日志，不影响主流程。
 */
@Slf4j
public class CoordinationEventRelay implements SessionActivityListener {

    private final WorkspaceEventPublisher publisher; // 工作区协调事件发布器
    private final SessionRepository sessions; // 会话仓储

    public CoordinationEventRelay(WorkspaceEventPublisher publisher, SessionRepository sessions) {
        this.publisher = Checks.isNotNull(publisher, "publisher 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
    }

    @Override
    public void started(Session session) {
        emit(WorkspaceEventType.SESSION_STARTED, session, "会话已打开");
    }

    @Override
    public void stopped(Session session) {
        emit(WorkspaceEventType.SESSION_STOPPED, session, "会话已归档");
    }

    /**
     * 将会话内的运行生命周期事件投影为工作区协调事件，其余事件直接忽略。
     */
    public void sessionEvent(String sessionId, String runId, SessionEvent event) {
        WorkspaceEventType type = switch (event) {
            case RunStarted started -> WorkspaceEventType.RUN_STARTED;
            case RunCompleted completed -> WorkspaceEventType.RUN_FINISHED;
            case RunFailed failed -> WorkspaceEventType.RUN_FINISHED;
            case RunCancelled cancelled -> WorkspaceEventType.RUN_FINISHED;
            case RunEnded ended -> WorkspaceEventType.RUN_FINISHED;
            default -> null;
        };
        if (type == null) {
            return;
        }
        Optional<Session> session = sessions.find(sessionId);
        if (session.isEmpty()) {
            return;
        }
        Map<String, String> details = detailsOf(event);
        Map<String, String> payload = details.isEmpty() ? Map.of("runId", runId) : withRunId(details, runId);
        emit(type, session.get(), subjectOf(event), payload);
    }

    private void emit(WorkspaceEventType type, Session session, String subject) {
        emit(type, session, subject, Map.of());
    }

    private void emit(WorkspaceEventType type, Session session, String subject, Map<String, String> details) {
        try {
            publisher.publish(new WorkspaceEventDraft(type, session.projectId(), session.id(), session.workspace(),
                subject, details));
        } catch (RuntimeException failure) {
            log.warn("发布工作区事件失败：{} session={}", type.wireName(), session.id(), failure);
        }
    }

    private static Map<String, String> withRunId(Map<String, String> details, String runId) {
        Map<String, String> merged = new LinkedHashMap<>(details);
        if (runId != null) {
            merged.put("runId", runId);
        }
        return merged;
    }

    private static String subjectOf(SessionEvent event) {
        return switch (event) {
            case RunStarted ignored -> "开始新一轮运行";
            case RunCompleted ignored -> "运行已完成";
            case RunFailed failed -> "运行失败：" + failed.code();
            case RunCancelled ignored -> "运行已停止";
            case RunEnded ended -> "运行结束：" + ended.code();
            default -> event.type().wireName();
        };
    }

    private static Map<String, String> detailsOf(SessionEvent event) {
        return switch (event) {
            case RunFailed failed -> Map.of("code", failed.code());
            case RunEnded ended -> Map.of("code", ended.code());
            case RunCancelled cancelled -> Map.of("reason", cancelled.reason());
            case RunCompleted completed -> Map.of("changedFiles", Integer.toString(completed.changedFiles().size()));
            default -> Map.of();
        };
    }
}
