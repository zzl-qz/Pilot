package com.pilot.core.session;

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.session.model.SessionStatus;

import java.util.List;

/**
 * 会话事件到运行状态的纯转换规则
 */
final class SessionStatusTransitions {

    private SessionStatusTransitions() {
    }

    /**
     * 根据单条新事件推演下一个会话状态
     */
    static SessionStatus next(SessionStatus current, SessionEvent event) {
        return switch (event.type()) {
            case RUN_STARTED -> SessionStatus.RUNNING;
            case APPROVAL_REQUIRED -> SessionStatus.WAITING_APPROVAL;
            case APPROVAL_RESOLVED -> SessionStatus.RUNNING;
            case RUN_COMPLETED -> SessionStatus.COMPLETED;
            // 非失败终态：部分交付、阻塞或等待用户不能伪装成红色失败
            case RUN_ENDED -> endedStatus(event);
            // 用户暂停、进程中断与真正失败分别显示；暂停仍是本轮终态，可以另起一轮续跑
            case RUN_FAILED -> failedStatus(event);
            case RUN_CANCELLED -> SessionStatus.CANCELLED;
            default -> current;
        };
    }

    /**
     * 从头回放事件列表重新推算会话状态，供历史截断后同步状态使用
     */
    static SessionStatus replay(List<EventEnvelope> events) {
        SessionStatus status = SessionStatus.CREATED;
        for (EventEnvelope event : events) {
            status = next(status, event.payload());
        }
        return status;
    }

    // 细分 RunFailed 里的失败码：用户主动暂停落 PAUSED、进程崩溃落 INTERRUPTED，其余才是 FAILED
    private static SessionStatus failedStatus(SessionEvent event) {
        if (!(event instanceof RunFailed failed)) return SessionStatus.FAILED;
        if (RunFailureCode.PAUSED.is(failed.code())) return SessionStatus.PAUSED;
        if (RunFailureCode.INTERRUPTED.is(failed.code())) return SessionStatus.INTERRUPTED;
        return SessionStatus.FAILED;
    }

    /**
     * 非失败终态映射：仅显式完成落 COMPLETED，其余可继续状态落 INTERRUPTED
     */
    private static SessionStatus endedStatus(SessionEvent event) {
        if (!(event instanceof RunEnded ended)) {
            return SessionStatus.INTERRUPTED;
        }
        return switch (ended.outcome()) {
            case COMPLETED -> SessionStatus.COMPLETED;
            case PAUSED -> SessionStatus.PAUSED;
            case CANCELLED -> SessionStatus.CANCELLED;
            case FAILED -> SessionStatus.FAILED;
            default -> SessionStatus.INTERRUPTED;
        };
    }
}
