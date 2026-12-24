package com.pilot.server.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.RunCheckpoint;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Copies;
import com.pilot.server.run.RunStateTracker;

import lombok.Getter;

/**
 * 主会话和执行会话之间传递哪些要求、何时提醒对方、交回哪些结果，都在这里整理成文字。
 */
final class DelegationPromptSupport {

    private static final int EVENT_SCAN_LIMIT = 50; // 回扫执行会话事件条数上限
    private static final int SUMMARY_PREVIEW_LIMIT = 400; // 主会话唤醒摘要截断长度
    private static final PromptLibrary PROMPTS = PromptLibrary.standard(); // 标准提示词模板库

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

    /** 把目标、验收要求和工作范围写进执行会话收到的第一条消息。 */
    static String buildDispatchPrompt(Session master, SessionDelegation delegation) {
        StringBuilder metaLines = new StringBuilder();
        if (!delegation.title().isBlank()) {
            metaLines.append("\n- 任务标题：").append(delegation.title());
        }
        // 标明是共用目录还是独立工作树，避免执行会话找错地方。
        if (!delegation.workspace().isBlank()) {
            metaLines.append("\n- 执行工作区：").append(delegation.workspace())
                .append(delegation.worktreeIsolated() ? "（独立隔离 worktree）" : "");
        }
        String acceptanceSection = delegation.acceptanceCriteria().isBlank() ? ""
            : "\n\n### 验收标准\n" + delegation.acceptanceCriteria();
        // 告诉执行会话不能把工作再派回上游，以及完成后需要交回哪些材料。
        return PROMPTS.render("delegation/dispatch", Map.of(
            "masterTitle", master.title(),
            "masterId", master.id(),
            "delegationId", delegation.id(),
            "metaLines", metaLines.toString(),
            "objective", delegation.objective(),
            "acceptanceSection", acceptanceSection)).strip();
    }

    static String buildSteerPrompt(Session master, String message) {
        return PROMPTS.render("delegation/steer", Map.of(
            "masterTitle", master.title(),
            "masterId", master.id(),
            "message", message.strip())).strip();
    }

    /** 说明已经等了多久，提醒对方讲清是做完了还是需要主会话帮忙。 */
    static String buildNudgeMessage(SessionDelegation delegation, Duration stallTimeout) {
        long seconds = Math.max(1L, stallTimeout.toSeconds());
        return PROMPTS.render("delegation/nudge", Map.of(
            "nudgeCount", Integer.toString(delegation.nudgeCount()),
            "maxNudges", Integer.toString(delegation.maxNudges()),
            "title", delegation.title(),
            "delegationId", delegation.id(),
            "seconds", Long.toString(seconds))).strip();
    }

    /** 把当前委派状态合成一条通知，让主会话决定先处理哪一项。 */
    static String buildMasterWakeupMessage(Session master, List<SessionDelegation> items, SessionService sessions) {
        StringBuilder lines = new StringBuilder();
        for (SessionDelegation item : items) {
            String workerTitle =
                sessions.find(item.workerSessionId()).map(Session::title).orElse(item.workerSessionId());
            lines.append("- [").append(item.id()).append("] 「").append(item.title()).append("」→ 会话「").append(workerTitle)
                .append("」(").append(item.workerSessionId()).append(") | 状态=").append(item.status().name())
                .append(" | 重试=").append(item.retryCount()).append('/').append(item.maxRetries()).append(" | 催办=")
                .append(item.nudgeCount()).append('/').append(item.maxNudges());
            // 唤醒消息只放简短预览，完整结果和文件列表由主会话按需收集。
            if (!item.resultSummary().isBlank()) {
                lines.append("\n  摘要：").append(abbreviate(item.resultSummary(), SUMMARY_PREVIEW_LIMIT));
            }
            if (!item.errorDetail().isBlank()) {
                lines.append("\n  异常/说明：").append(abbreviate(item.errorDetail(), SUMMARY_PREVIEW_LIMIT));
            }
            lines.append('\n');
        }
        // 附上可以直接采取的下一步，避免收到提醒后继续空等。
        return PROMPTS.render("delegation/master-wakeup", Map.of(
            "masterTitle", master.title(),
            "items", lines.toString().stripTrailing())).strip();
    }

    /** 从最近事件往前查，既找结果也找最后还有进展的时间。 */
    static WorkerSnapshot extractWorkerSnapshot(Session worker, SessionDelegation delegation, SessionService sessions,
        ConversationRepository conversations, RunStateTracker runStates) {
        EventAccumulator acc = new EventAccumulator(resolveLastActivity(worker, runStates));
        List<EventEnvelope> recent = sessions.eventsPage(worker.id(), null, EVENT_SCAN_LIMIT);
        for (int i = recent.size() - 1; i >= 0; i--) {
            EventEnvelope envelope = recent.get(i);
            // 执行会话可能以前就用过，更早的事件不属于这次委派。
            if (delegation != null && envelope.timestamp().isBefore(delegation.createdAt())) {
                break;
            }
            acc.accept(envelope);
        }
        return acc.toSnapshot(worker, conversations);
    }

    /** 优先采用指定标题，没写时用任务目标第一行给执行会话命名。 */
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

    /** 完成需要验收，异常、停滞或在等批准也需要主会话及时介入。 */
    static boolean requiresMasterAttention(SessionDelegationStatus status) {
        return status == SessionDelegationStatus.COMPLETED || status == SessionDelegationStatus.FAILED
            || status == SessionDelegationStatus.CANCELLED || status == SessionDelegationStatus.STALLED
            || status == SessionDelegationStatus.WAITING_APPROVAL || status == SessionDelegationStatus.INTERRUPTED;
    }

    static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName()
            : error.getMessage();
    }

    /** 工具可能还在工作而会话没有新消息，检查点更新也算一次活动。 */
    private static Instant resolveLastActivity(Session worker, RunStateTracker runStates) {
        Instant activity = worker.updatedAt();
        if (runStates == null) return activity;
        Optional<RunCheckpoint> checkpoint = runStates.latest(worker.id());
        if (checkpoint.isEmpty() || checkpoint.get().updatedAt() == null) return activity;
        Instant updatedAt = checkpoint.get().updatedAt();
        return activity == null || updatedAt.isAfter(activity) ? updatedAt : activity;
    }

    /** 事件里没有可交回的正文时，从对话末尾往前找最近一条助手回复。 */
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

    /** 这里按有没有校验记录标记验证情况，执行结束本身不能证明已经验证。 */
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

        /** 倒着读事件，把结果、出错原因和最近一次活动分别记下来。 */
        void accept(EventEnvelope envelope) {
            // 每类事件都算活动，即便它没有可以展示的文字。
            if (activityAt == null || envelope.timestamp().isAfter(activityAt)) {
                activityAt = envelope.timestamp();
            }
            SessionEvent payload = envelope.payload();
            if (payload instanceof RunCompleted completed) {
                acceptCompletion(completed.summary(), completed.changedFiles(), completed.checks());
            } else if (payload instanceof RunEnded ended) {
                acceptCompletion(ended.summary(), ended.changedFiles(), ended.checks());
                // 结束事件可能同时带有已完成的部分和中止原因，两份信息都要留。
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

        /** 新事件里缺哪一项才从更早的事件中补，已经取得的新结果不再覆盖。 */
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

        /** 只留最近一次错误，只有原因码没有说明时也能看出哪里停了。 */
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

        /** 回复还没写完或已被中止时不能拿来当交付摘要。 */
        private void acceptAssistantBlock(AssistantBlockEvent block) {
            if (latestAssistantText.isEmpty() && block.kind() == AssistantBlockKind.TEXT && block.settled()
                && !block.isAborted()) {
                latestAssistantText = Copies.trimmed(block.text());
            }
        }

        /** 先用正式摘要，再看已经写完的回复片段，最后才查对话历史。 */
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
