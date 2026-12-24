package com.pilot.server.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.pilot.core.block.AssistantBlockKind;
import com.pilot.core.coordination.SessionDelegation;
import com.pilot.core.coordination.SessionDelegationStatus;
import com.pilot.core.event.AssistantBlockEvent;
import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunCancelled;
import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailed;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Copies;
import com.pilot.server.run.RunStateTracker;

import lombok.Getter;

/**
 * 多会话委派的提示词拼装与执行会话产出摘要提取工具。
 */
final class DelegationPromptSupport {

    private static final int EVENT_SCAN_LIMIT = 50; // 回扫执行会话事件条数上限
    private static final int SUMMARY_PREVIEW_LIMIT = 400; // 主会话唤醒摘要截断长度

    private DelegationPromptSupport() {
    }

    /** 执行子会话的最新运行产出快照。 */
    @Getter
    static class WorkerSnapshot {
        private final String resultSummary; // 最新产出摘要
        private final String errorDetail; // 错误或中断说明
        private final List<String> changedFiles; // 变更文件列表
        private final List<String> checks; // 已执行验证项列表
        private final String verificationStatus; // 验证状态标识
        private final Instant lastActivityAt; // 最近活动时间

        WorkerSnapshot(String resultSummary, String errorDetail, List<String> changedFiles, List<String> checks,
            String verificationStatus, Instant lastActivityAt) {
            this.resultSummary = Copies.trimmed(resultSummary);
            this.errorDetail = Copies.trimmed(errorDetail);
            this.changedFiles = Copies.list(changedFiles);
            this.checks = Copies.list(checks);
            this.verificationStatus = Copies.trimmedOr(verificationStatus, "pending");
            this.lastActivityAt = lastActivityAt;
        }
    }

    static String buildDispatchPrompt(Session master, SessionDelegation delegation) {
        StringBuilder sb = new StringBuilder();
        sb.append("[主从会话委派任务]\n");
        sb.append("- 来源主会话：").append(master.title()).append(" (").append(master.id()).append(")\n");
        sb.append("- 委派编号：").append(delegation.id()).append('\n');
        if (!delegation.title().isBlank()) {
            sb.append("- 任务标题：").append(delegation.title()).append('\n');
        }
        if (!delegation.workspace().isBlank()) {
            sb.append("- 执行工作区：").append(delegation.workspace())
                .append(delegation.worktreeIsolated() ? "（独立隔离 worktree）" : "").append('\n');
        }
        sb.append("\n### 任务目标\n").append(delegation.objective()).append('\n');
        if (!delegation.acceptanceCriteria().isBlank()) {
            sb.append("\n### 验收标准\n").append(delegation.acceptanceCriteria()).append('\n');
        }
        sb.append("\n### 协同约束\n");
        sb.append("- 严禁通过 delegate_session 反向派发回主会话（").append(master.id()).append("）或其上游会话，防止形成循环委派。\n");
        sb.append("- 完成后请给出清晰的结果摘要、改动文件清单与验证结论，看门狗将自动同步并唤醒主会话验收。");
        return sb.toString();
    }

    static String buildSteerPrompt(Session master, String message) {
        return "[主会话纠偏指令] 来自主会话「" + master.title() + "」(" + master.id() + ")：\n" + message.strip();
    }

    static String buildNudgeMessage(SessionDelegation delegation, Duration stallTimeout) {
        long seconds = Math.max(1L, stallTimeout.toSeconds());
        return "[看门狗巡检催办 " + delegation.nudgeCount() + "/" + delegation.maxNudges() + "] " + "委派任务「"
            + delegation.title() + "」(" + delegation.id() + ") 已连续超过 " + seconds + " 秒未见新进展。"
            + "请立即汇报当前执行状态；若已完成请直接输出最终结果摘要并结束本轮，若遇阻塞请明确说明原因与需要主会话协助的事项。";
    }

    static String buildMasterWakeupMessage(Session master, List<SessionDelegation> items, SessionService sessions) {
        StringBuilder sb = new StringBuilder();
        sb.append("[巡检看门狗汇总通知] 主会话「").append(master.title()).append("」下委派任务有新状态变化：\n");
        for (SessionDelegation item : items) {
            String workerTitle =
                sessions.find(item.workerSessionId()).map(Session::title).orElse(item.workerSessionId());
            sb.append("- [").append(item.id()).append("] 「").append(item.title()).append("」→ 会话「").append(workerTitle)
                .append("」(").append(item.workerSessionId()).append(") | 状态=").append(item.status().name())
                .append(" | 重试=").append(item.retryCount()).append('/').append(item.maxRetries()).append(" | 催办=")
                .append(item.nudgeCount()).append('/').append(item.maxNudges());
            if (!item.resultSummary().isBlank()) {
                sb.append("\n  摘要：").append(abbreviate(item.resultSummary(), SUMMARY_PREVIEW_LIMIT));
            }
            if (!item.errorDetail().isBlank()) {
                sb.append("\n  异常/说明：").append(abbreviate(item.errorDetail(), SUMMARY_PREVIEW_LIMIT));
            }
            sb.append('\n');
        }
        sb.append("建议动作：调用 delegate_session(action=\"collect\") 拉取完整结果与变更文件清单；")
            .append("对停滞或需纠偏子会话可使用 steer，确认无须继续时可使用 cancel，全部达标后向用户汇总交付。");
        return sb.toString();
    }

    static WorkerSnapshot extractWorkerSnapshot(Session worker, SessionDelegation delegation, SessionService sessions,
        ConversationRepository conversations, RunStateTracker runStates) {
        EventAccumulator acc = new EventAccumulator(resolveLastActivity(worker, runStates));
        List<EventEnvelope> recent = sessions.eventsPage(worker.id(), null, EVENT_SCAN_LIMIT);
        for (int i = recent.size() - 1; i >= 0; i--) {
            EventEnvelope envelope = recent.get(i);
            if (delegation != null && envelope.timestamp().isBefore(delegation.createdAt())) {
                break;
            }
            acc.accept(envelope);
        }
        return acc.toSnapshot(worker, conversations);
    }

    static String deriveSessionTitle(String title, String objective) {
        String clean = Copies.trimmed(title);
        if (!clean.isEmpty()) {
            return abbreviate(clean, 80);
        }
        String text = Copies.trimmed(objective);
        int newline = text.indexOf('\n');
        String firstLine = newline < 0 ? text : text.substring(0, newline).strip();
        return abbreviate(firstLine.isEmpty() ? "委派执行会话" : firstLine, 60);
    }

    static boolean requiresMasterAttention(SessionDelegationStatus status) {
        return status == SessionDelegationStatus.COMPLETED || status == SessionDelegationStatus.FAILED
            || status == SessionDelegationStatus.CANCELLED || status == SessionDelegationStatus.STALLED
            || status == SessionDelegationStatus.WAITING_APPROVAL || status == SessionDelegationStatus.INTERRUPTED;
    }

    static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName()
            : error.getMessage();
    }

    private static Instant resolveLastActivity(Session worker, RunStateTracker runStates) {
        Instant activity = worker.updatedAt();
        if (runStates != null) {
            Optional<RunCheckpoint> checkpoint = runStates.latest(worker.id());
            if (checkpoint.isPresent() && checkpoint.get().updatedAt() != null
                && (activity == null || checkpoint.get().updatedAt().isAfter(activity))) {
                activity = checkpoint.get().updatedAt();
            }
        }
        return activity;
    }

    private static String latestAssistantReplyFromConversation(ConversationRepository conversations, String sessionId) {
        List<Message> history = conversations.load(sessionId);
        for (int i = history.size() - 1; i >= 0; i--) {
            Message msg = history.get(i);
            if ("assistant".equals(msg.role()) && !msg.content().isBlank()) {
                return msg.content().strip();
            }
        }
        return "";
    }

    private static String resolveVerificationStatus(SessionStatus status, List<String> checks) {
        if (!checks.isEmpty()) {
            return "verified";
        }
        if (status == SessionStatus.COMPLETED) {
            return "unverified";
        }
        if (status == SessionStatus.FAILED || status == SessionStatus.CANCELLED) {
            return "failed";
        }
        return "pending";
    }

    private static String abbreviate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(1, maxLen - 1)) + "…";
    }

    private static class EventAccumulator {
        private Instant activityAt; // 最近活动时间
        private String summary = ""; // 运行结果摘要
        private String error = ""; // 失败或取消说明
        private List<String> changedFiles = List.of(); // 变更文件清单
        private List<String> checks = List.of(); // 已执行校验列表
        private String latestAssistantText = ""; // 最近一条稳定文本块

        EventAccumulator(Instant initialActivityAt) {
            this.activityAt = initialActivityAt;
        }

        void accept(EventEnvelope envelope) {
            if (activityAt == null || envelope.timestamp().isAfter(activityAt)) {
                activityAt = envelope.timestamp();
            }
            SessionEvent payload = envelope.payload();
            if (payload instanceof RunCompleted completed) {
                acceptCompletion(completed.summary(), completed.changedFiles(), completed.checks());
            } else if (payload instanceof RunEnded ended) {
                acceptCompletion(ended.summary(), ended.changedFiles(), ended.checks());
                acceptError(ended.code(), ended.summary());
            } else if (payload instanceof RunFailed failed) {
                acceptError(failed.code(), failed.message());
            } else if (payload instanceof RunCancelled cancelled) {
                if (error.isEmpty()) {
                    error = Copies.trimmed(cancelled.reason());
                }
            } else if (payload instanceof AssistantBlockEvent block) {
                acceptAssistantBlock(block);
            }
        }

        private void acceptCompletion(String nextSummary, List<String> files, List<String> nextChecks) {
            if (summary.isEmpty()) {
                summary = Copies.trimmed(nextSummary);
            }
            if (changedFiles.isEmpty()) {
                changedFiles = files;
            }
            if (checks.isEmpty()) {
                checks = nextChecks;
            }
        }

        private void acceptError(String code, String detail) {
            if (!error.isEmpty()) {
                return;
            }
            String cleanCode = Copies.trimmed(code);
            String cleanDetail = Copies.trimmed(detail);
            if (cleanCode.isEmpty()) {
                error = cleanDetail;
            } else {
                error = cleanDetail.isEmpty() ? cleanCode : cleanCode + ": " + cleanDetail;
            }
        }

        private void acceptAssistantBlock(AssistantBlockEvent block) {
            if (latestAssistantText.isEmpty() && block.kind() == AssistantBlockKind.TEXT && block.settled()
                && !block.isAborted()) {
                latestAssistantText = Copies.trimmed(block.text());
            }
        }

        WorkerSnapshot toSnapshot(Session worker, ConversationRepository conversations) {
            String resolvedSummary = summary.isEmpty() ? latestAssistantText : summary;
            if (resolvedSummary.isEmpty() && conversations != null) {
                resolvedSummary = latestAssistantReplyFromConversation(conversations, worker.id());
            }
            String verificationStatus = resolveVerificationStatus(worker.status(), checks);
            return new WorkerSnapshot(resolvedSummary, error, changedFiles, checks, verificationStatus, activityAt);
        }
    }
}
