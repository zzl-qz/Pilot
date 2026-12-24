package com.pilot.server.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.hook.Hooks;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.tool.agent.AskUserTool;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 把需要审批、需要输入和任务结束等消息交给通知脚本。脚本另行执行，主任务不用等它返回。
 */
@Slf4j
class AgentRunServiceNotifications {

    private final AgentRunServiceState state; // 提供后台通知线程和会话结束回调

    AgentRunServiceNotifications(AgentRunServiceState state) {
        this.state = Checks.isNotNull(state, "state 不能为空");
    }

    /** 让委派方异步检查下一步，不让当前会话等它处理完。 */
    void notifyDelegationSettledAsync(String sessionId) {
        try {
            state.getNotificationHookExecutor().execute(() -> state.getExtensions().onSessionRunSettled(sessionId));
        } catch (RuntimeException e) {
            log.debug("异步派发会话 {} 委派收尾通知失败：{}", sessionId, e.getMessage());
        }
    }

    /** 只有配置了通知脚本且这条消息值得通知时才另起任务。 */
    void fireNotificationHook(String sessionId, String runId, AgentLoop loop, SessionEvent event) {
        if (loop == null || !loop.hasHooks(Hooks.Event.NOTIFICATION)) {
            return;
        }
        NotificationSpec notification = notificationFor(sessionId, runId, event);
        if (notification == null) {
            return;
        }
        try {
            state.getNotificationHookExecutor().submit(() -> {
                try {
                    // Notification 为旁路通知钩子：强制非交互执行、不回写事件流，失败与超时严格隔离
                    loop.fireLifecycleHook(Hooks.Event.NOTIFICATION, notification.getType(), notification.getPayload(),
                        null, true);
                } catch (RuntimeException e) {
                    log.warn("Notification 钩子执行失败 session={} run={} type={}: {}", sessionId, runId,
                        notification.getType(), e.getMessage());
                }
            });
        } catch (RuntimeException submitError) {
            log.debug("Notification 钩子提交跳过 session={} run={} type={}: {}", sessionId, runId, notification.getType(),
                submitError.getMessage());
        }
    }

    /** 选出需要用户回应或查看结果的消息，给通知脚本带上相关编号和摘要。 */
    private static NotificationSpec notificationFor(String sessionId, String runId, SessionEvent event) {
        // 同一会话可能同时等多条审批，靠调用编号区分。
        if (event instanceof ApprovalRequired approval) {
            Map<String, Object> payload = baseNotificationPayload("approval_required", "需要审批 · " + approval.name(),
                approval.argsSummary().isBlank() ? "等待批准调用工具 " + approval.name()
                    : Texts.oneLine(approval.argsSummary(), 500),
                sessionId, runId);
            payload.put("call_id", approval.callId());
            payload.put("approval_tool", approval.name());
            if (approval.agentId() != null && !approval.agentId().isBlank()) {
                payload.put("agent_id", approval.agentId());
            }
            if (approval.safetyTier() != null && !approval.safetyTier().isBlank()) {
                payload.put("safety_tier", approval.safetyTier());
            }
            return new NotificationSpec("approval_required", payload);
        }
        if (event instanceof ToolStarted started && AskUserTool.NAME.equals(started.name())) {
            Map<String, Object> payload = baseNotificationPayload("need_input", "需要输入",
                Texts.oneLine(started.summary(), 500), sessionId, runId);
            payload.put("call_id", started.callId());
            return new NotificationSpec("need_input", payload);
        }
        // 通知里顺带列出改了什么、验证了什么、还有哪些事没做完。
        if (event instanceof RunCompleted completed) {
            Map<String, Object> payload = baseNotificationPayload("task_completed", "任务完成",
                Texts.oneLine(completed.summary(), 500), sessionId, runId);
            payload.put("changed_files", List.copyOf(completed.changedFiles()));
            payload.put("checks", List.copyOf(completed.checks()));
            payload.put("open_steps", List.copyOf(completed.openSteps()));
            return new NotificationSpec("task_completed", payload);
        }
        if (event instanceof RunFailed failed) {
            // 用户主动暂停或取消时不再额外报一次失败。
            if (RunFailureCode.PAUSED.is(failed.code()) || RunFailureCode.CANCELLED.is(failed.code())) {
                return null;
            }
            Map<String, Object> payload = baseNotificationPayload("task_failed", "任务失败",
                Texts.oneLine(failed.message(), 500), sessionId, runId);
            payload.put("failure_code", Copies.text(failed.code()));
            payload.put("retryable", failed.retryable());
            return new NotificationSpec("task_failed", payload);
        }
        // 任务停下但没完成时提示用户关注，别把部分交付说成已完成。
        if (!(event instanceof RunEnded ended)) return null;
        boolean done = ended.outcome() == RunOutcome.COMPLETED;
        String type = done ? "task_completed" : "task_attention";
        String title = done ? "任务完成" : "任务需要关注";
        Map<String, Object> payload =
            baseNotificationPayload(type, title, Texts.oneLine(ended.summary(), 500), sessionId, runId);
        payload.put("outcome", ended.outcome().name());
        payload.put("failure_code", Copies.text(ended.code()));
        payload.put("changed_files", List.copyOf(ended.changedFiles()));
        payload.put("checks", List.copyOf(ended.checks()));
        return new NotificationSpec(type, payload);
    }

    private static Map<String, Object> baseNotificationPayload(String type, String title, String message,
        String sessionId, String runId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notification_type", type);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("session_id", Copies.text(sessionId));
        payload.put("run_id", Copies.text(runId));
        return payload;
    }

    @Getter
    private static class NotificationSpec {

        private final String type; // 通知事件分类名
        private final Map<String, Object> payload; // 传给旁路钩子的结构化载荷

        NotificationSpec(String type, Map<String, Object> payload) {
            this.type = type;
            this.payload = payload;
        }
    }
}
