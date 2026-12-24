package com.pilot.server.interaction;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.pilot.server.notifications.DeliveryService;

import lombok.extern.slf4j.Slf4j;

/**
 * 交互中心外发通知桥接器：在待审批、待提问与需人工介入信号出现时幂等写入持久化通知队列，
 * 并隔离单条外发异常，避免短暂失败阻断其他事项或永久跳过重试。
 */
@Slf4j
class InteractionHubNotifier {

    private static final String DEFAULT_SCOPE = "后台任务"; // 无会话标题时的外发通知归属名
    private static final String APPROVAL_KEY_PREFIX = "approval:"; // 待审批去重键前缀
    private static final String QUESTION_KEY_PREFIX = "question:"; // 待提问去重键前缀
    private static final String ATTENTION_KEY_PREFIX = "attention:"; // 运行介入通知键前缀
    private static final String OUTCOME_NEED_APPROVAL = "NEED_APPROVAL"; // 待审批外发状态码
    private static final String OUTCOME_NEED_INPUT = "NEED_INPUT"; // 待输入外发状态码
    private static final String OUTCOME_HANDOFF = "HANDOFF"; // 移交人工外发状态码
    private static final String KIND_ATTENTION = "attention"; // 运行需介入事件类型
    private static final String KIND_HANDOFF = "handoff"; // 运行移交人工事件类型

    private final Set<String> notifiedKeys = ConcurrentHashMap.newKeySet(); // 当前活跃且已外发通知的去重键集合
    private volatile DeliveryService deliveryService; // 可选的持久化通知外发服务

    void setDeliveryService(DeliveryService deliveryService) {
        this.deliveryService = deliveryService;
    }

    boolean isConfigured() {
        return deliveryService != null;
    }

    /** 一条待办没处理完时只提醒一次，等它从列表消失再清掉记录。 */
    synchronized void notifyPending(InteractionHub.PendingSnapshot current) {
        DeliveryService notifier = this.deliveryService;
        if (notifier == null || current == null) {
            return;
        }
        Set<String> activeKeys = new HashSet<>();
        notifyApprovals(notifier, current.approvals(), activeKeys);
        notifyQuestions(notifier, current.questions(), activeKeys);
        notifiedKeys.retainAll(activeKeys);
    }

    /** 只有需要用户介入的运行才发提醒，同一次运行按事件类型区分。 */
    void notifyRunAttention(String runId, String kind, String outcome, String title, String summary) {
        DeliveryService notifier = this.deliveryService;
        if (notifier == null || !requiresInputAttention(kind, outcome) || runId.isEmpty()) {
            return;
        }
        try {
            notifier.notifyAttention(ATTENTION_KEY_PREFIX + runId + ":" + kind, "需要介入 · " + title, summary,
                outcome.isEmpty() ? OUTCOME_NEED_INPUT : outcome);
        } catch (RuntimeException e) {
            log.warn("运行需介入信号写入外发通知队列失败: runId={}", runId, e);
        }
    }

    static boolean requiresInputAttention(String kind, String outcome) {
        return KIND_ATTENTION.equalsIgnoreCase(kind) || KIND_HANDOFF.equalsIgnoreCase(kind)
            || OUTCOME_NEED_INPUT.equalsIgnoreCase(outcome) || OUTCOME_HANDOFF.equalsIgnoreCase(outcome);
    }

    /** 按工具调用编号认出同一条审批，工具名相同也可能是两次不同请求。 */
    private void notifyApprovals(DeliveryService notifier, List<InteractionHub.PendingApprovalView> approvals,
        Set<String> activeKeys) {
        if (approvals == null) {
            return;
        }
        for (InteractionHub.PendingApprovalView item : approvals) {
            String callId = InteractionHub.clean(item.callId());
            if (callId.isEmpty()) {
                continue;
            }
            String key = APPROVAL_KEY_PREFIX + callId;
            // 先记下审批还在等，再判断是否通知过，否则下一轮又会重复提醒。
            activeKeys.add(key);
            if (!notifiedKeys.add(key)) {
                continue;
            }
            // 有参数摘要时一起发，用户才能看出这次准备做什么。
            String scope = resolveScope(item.sessionTitle());
            String toolName = InteractionHub.clean(item.toolName());
            String argsSummary = InteractionHub.clean(item.argsSummary());
            String detail = argsSummary.isEmpty() ? "等待批准调用工具 " + toolName : "工具 " + toolName + "：" + argsSummary;
            dispatchPending(notifier, key, "需要审批 · " + scope, detail, OUTCOME_NEED_APPROVAL);
        }
    }

    /** 问题和审批分开记，即便调用编号相同也不会漏掉其中一条。 */
    private void notifyQuestions(DeliveryService notifier, List<InteractionHub.PendingQuestionView> questions,
        Set<String> activeKeys) {
        if (questions == null) {
            return;
        }
        for (InteractionHub.PendingQuestionView item : questions) {
            String callId = InteractionHub.clean(item.callId());
            if (callId.isEmpty()) {
                continue;
            }
            String key = QUESTION_KEY_PREFIX + callId;
            // 已经提醒过的问题仍算待办，要保留它的去重记录。
            activeKeys.add(key);
            if (!notifiedKeys.add(key)) {
                continue;
            }
            String scope = resolveScope(item.sessionTitle());
            // 有选项就附在题目后面，开放式问题只发题目。
            List<String> options = item.options();
            String opts = options == null || options.isEmpty() ? "" : "（可选：" + String.join(" / ", options) + "）";
            dispatchPending(notifier, key, "需要输入 · " + scope, InteractionHub.clean(item.question()) + opts,
                OUTCOME_NEED_INPUT);
        }
    }

    /** 发不出去时让这条待办下次还能再试。 */
    private void dispatchPending(DeliveryService notifier, String key, String title, String detail, String outcome) {
        try {
            notifier.notifyAttention(key, title, detail, outcome);
        } catch (RuntimeException e) {
            // 单条外发失败回退去重键，保证下次快照可重试且不阻断同批其他待办
            notifiedKeys.remove(key);
            log.warn("待处理审批/提问写入外发通知队列失败: key={}", key, e);
        }
    }

    private static String resolveScope(String sessionTitle) {
        String cleaned = InteractionHub.clean(sessionTitle);
        return cleaned.isEmpty() ? DEFAULT_SCOPE : cleaned;
    }
}
