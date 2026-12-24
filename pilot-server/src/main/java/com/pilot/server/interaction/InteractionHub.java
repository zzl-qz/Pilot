package com.pilot.server.interaction;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.InMemoryApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.core.tool.runtime.QuestionBroker.PendingQuestion;
import com.pilot.kit.util.Checks;
import com.pilot.server.notifications.DeliveryService;

import tools.jackson.databind.ObjectMapper;

/**
 * 全局交互中心：实时汇集所有会话的待审批、待选择与运行注意力信号（完成/失败/需介入），
 * 通过全局 SSE 推向工作台与桌面独立提醒，并在无头场景下联动持久化外发通知队列。
 */
@Service
public class InteractionHub {

    static final int DEFAULT_MAX_SUBSCRIBERS = 64; // 默认最大同时在线 SSE 订阅数
    static final int DEFAULT_QUEUE_CAPACITY = 128; // 默认单连接有界发送队列容量
    static final int DEFAULT_REPLAY_CAPACITY = 64; // 默认断线重放环形缓冲容量
    private static final String DEFAULT_SESSION_TITLE = "当前对话"; // 会话缺失标题时的默认展示名

    private final ApprovalBroker approvals; // 全局待审批协调器
    private final QuestionBroker questions; // 全局待用户回答协调器
    private final SessionService sessions; // 会话标题查询服务
    private final ObjectMapper objectMapper; // 快照与提醒事件 JSON 序列化器
    private final InteractionHubStreamBroker streamBroker; // SSE 订阅、背压驱逐与断线重放传输器
    private final InteractionHubNotifier notifier = new InteractionHubNotifier(); // 无头外发通知分发器
    private final Runnable brokerListener = this::broadcastSnapshot; // 审批与提问变更监听回调

    @Autowired
    public InteractionHub(ApprovalBroker approvals, QuestionBroker questions, SessionService sessions,
        ObjectMapper objectMapper) {
        this(approvals, questions, sessions, objectMapper, DEFAULT_MAX_SUBSCRIBERS, DEFAULT_QUEUE_CAPACITY,
            DEFAULT_REPLAY_CAPACITY);
    }

    /** 两种待办共用一条通知通道，任意一边变化都要刷新列表。 */
    InteractionHub(ApprovalBroker approvals, QuestionBroker questions, SessionService sessions,
        ObjectMapper objectMapper, int maxSubscribers, int queueCapacity, int replayCapacity) {
        this.approvals = Checks.isNotNull(approvals, "ApprovalBroker 不能为空");
        this.questions = Checks.isNotNull(questions, "QuestionBroker 不能为空");
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "ObjectMapper 不能为空");
        this.streamBroker = new InteractionHubStreamBroker(maxSubscribers, queueCapacity, replayCapacity);

        // 协作者就绪后再注册监听，避免构造期异步回调访问半初始化状态
        if (this.approvals instanceof InMemoryApprovalBroker memory) {
            memory.addListener(brokerListener);
        }
        this.questions.addListener(brokerListener);
    }

    @Autowired(required = false)
    public void setDeliveryService(DeliveryService deliveryService) {
        notifier.setDeliveryService(deliveryService);
    }

    /** 把等审批和等回答的事项放在一起，页面可以一次显示所有待办。 */
    public PendingSnapshot snapshot() {
        List<PendingApproval> rawApprovals = approvals.pending();
        List<PendingQuestion> rawQuestions = questions.pending();
        // 同一会话里可能有多个待办，这次刷新只查一遍标题。
        Map<String, String> titles = new HashMap<>();
        List<PendingApprovalView> approvalViews = rawApprovals.stream().map(item -> {
            String sid = clean(item.sessionId());
            return new PendingApprovalView(item.callId(), sid, sessionTitle(sid, titles), item.toolName(),
                item.argsSummary(), item.args(), item.requestedAt(), item.expiresAt());
        }).toList();
        // 提问还要带上选项和推荐理由，让用户不用先打开会话。
        List<PendingQuestionView> questionViews = rawQuestions.stream().map(item -> {
            String sid = clean(item.sessionId());
            return new PendingQuestionView(item.callId(), sid, sessionTitle(sid, titles), item.question(),
                item.options(), item.requestedAt(), item.expiresAt(), item.recommendedIndex(), item.rationales(),
                item.multiSelect(), item.stepHint());
        }).toList();
        return new PendingSnapshot(approvalViews, questionViews);
    }

    public SseEmitter subscribe() {
        return subscribe(null);
    }

    public SseEmitter subscribe(String lastEventId) {
        return subscribe(lastEventId, new SseEmitter(0L));
    }

    SseEmitter subscribe(String lastEventId, SseEmitter emitter) {
        return streamBroker.subscribe(lastEventId, emitter, () -> toJson(snapshot()));
    }

    int subscriberCount() {
        return streamBroker.subscriberCount();
    }

    /** 页面订阅和外发通知共用这次查到的待办，没开页面也能收到提醒。 */
    public void broadcastSnapshot() {
        if (streamBroker.isClosed()) {
            return;
        }
        // 两边都没人接收时，省掉查待办和会话标题的工作。
        boolean hasSubscribers = streamBroker.hasSubscribers();
        boolean hasNotifier = notifier.isConfigured();
        if (!hasSubscribers && !hasNotifier) {
            return;
        }
        PendingSnapshot current = snapshot();
        if (hasNotifier) {
            notifier.notifyPending(current);
        }
        // 等待办查完，原来打开的页面可能已经关了。
        if (!streamBroker.hasSubscribers()) {
            return;
        }
        streamBroker.broadcastSnapshot(toJson(current));
    }

    /** 给页面和外发通知填同一个会话标题，调用方没传时再去查。 */
    public void publishRunAttention(String sessionId, String runId, String kind, String outcome, String title,
        String summary) {
        if (streamBroker.isClosed()) {
            return;
        }
        String sid = clean(sessionId);
        String cleanedRunId = clean(runId);
        String cleanedTitle = clean(title);
        String resolvedTitle = !cleanedTitle.isEmpty() ? cleanedTitle
            : sid.isEmpty() ? DEFAULT_SESSION_TITLE : lookupSessionTitle(sid);
        String cleanedKind = clean(kind);
        String cleanedOutcome = clean(outcome);
        String cleanedSummary = clean(summary);
        RunAttentionEvent payload = new RunAttentionEvent(sid, cleanedRunId, cleanedKind, cleanedOutcome, resolvedTitle,
            cleanedSummary, Instant.now());

        // 先写入 SSE 重放缓冲并异步推给在线订阅者，再按需写入无头外发通知队列
        streamBroker.publishRunAttention(toJson(payload));
        notifier.notifyRunAttention(cleanedRunId, cleanedKind, cleanedOutcome, resolvedTitle, cleanedSummary);
    }

    String sessionTitle(String sessionId) {
        return sessionTitle(clean(sessionId), new HashMap<>());
    }

    /** 只在第一次关闭时移除监听，避免后续待办继续触发广播。 */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        if (!streamBroker.shutdown()) {
            return;
        }
        if (approvals instanceof InMemoryApprovalBroker memory) {
            memory.removeListener(brokerListener);
        }
        questions.removeListener(brokerListener);
    }

    static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private String sessionTitle(String sessionId, Map<String, String> cache) {
        if (sessionId.isEmpty()) {
            return "";
        }
        return cache.computeIfAbsent(sessionId, this::lookupSessionTitle);
    }

    private String lookupSessionTitle(String sessionId) {
        return sessions.find(sessionId).map(Session::title).map(InteractionHub::clean)
            .filter(value -> !value.isEmpty()).orElse(DEFAULT_SESSION_TITLE);
    }

    private String toJson(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    public record PendingApprovalView(String callId, String sessionId, String sessionTitle, String toolName,
        String argsSummary, Map<String, Object> structuredArgs, Instant requestedAt, Instant expiresAt) {
    }

    public record PendingQuestionView(String callId, String sessionId, String sessionTitle, String question,
        List<String> options, Instant requestedAt, Instant expiresAt, Integer recommendedIndex, List<String> rationales,
        boolean multiSelect, String stepHint) {
        public PendingQuestionView(String callId, String sessionId, String sessionTitle, String question,
            List<String> options, Instant requestedAt, Instant expiresAt) {
            this(callId, sessionId, sessionTitle, question, options, requestedAt, expiresAt, null, List.of(), false,
                "");
        }
    }

    public record PendingSnapshot(List<PendingApprovalView> approvals, List<PendingQuestionView> questions) {
    }

    public record RunAttentionEvent(String sessionId, String runId, String kind, String outcome, String title,
        String summary, Instant at) {
    }
}
