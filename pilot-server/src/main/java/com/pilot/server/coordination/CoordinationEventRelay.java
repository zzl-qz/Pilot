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
 * 把会话开关、任务开始和结束转告给工作区。这里只发简短摘要，不读取文件内容，也不往对话里添消息。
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
     * 工作区只需要知道任务何时开始和结束，不用跟着接收模型逐字输出。
     */
    public void sessionEvent(String sessionId, String runId, SessionEvent event) {
        // 对工作区而言，成功、失败和主动停止都意味着这一轮结束，具体原因另带。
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
        // 只有需要转发时才查会话归属，已删除的会话不再往工作区发消息。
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

    /** 工作区通知发不出去只记日志，不能影响原会话继续执行。 */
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

    /** 列表标题要能看出这次是正常完成、失败还是用户叫停。 */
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

    /** 完成只报变更文件数，失败或取消则带回原因，不把对话和文件内容也发出去。 */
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
