package com.pilot.server.multi;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.util.Checks;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨工作区 Agent 编排总览接口：聚合全仓运行态、统一待审批/待回答收件箱、实时 SSE 推送与就地处理。
 */
@RestController
@RequestMapping("/api/agent-manager")
@Slf4j
public class AgentManagerController {
    private static final int MAX_SUBSCRIBERS = 32;
    private static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);
    private static final long POLL_SECONDS = 3L;
    private static final int HEARTBEAT_EVERY_TICKS = 5;

    private final AgentManagerService manager;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<SseEmitter, Long> subscribers = new ConcurrentHashMap<>();
    private final AtomicLong subscriberOrder = new AtomicLong();
    private final AtomicLong eventIds = new AtomicLong();
    private final AtomicInteger pollTicks = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ExecutorService delivery = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler;
    private final Runnable changeListener = () -> broadcastOverview(true);
    private volatile String lastFingerprint = "";

    @Autowired
    public AgentManagerController(AgentManagerService manager, ObjectMapper objectMapper) {
        this.manager = Objects.requireNonNull(manager, "manager must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.manager.addChangeListener(changeListener);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pilot-agent-manager-sse");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler.scheduleAtFixedRate(this::pollTick, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    @GetMapping("/overview")
    public AgentManagerService.Overview overview() {
        return manager.overview();
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        if (closed.get()) {
            completeQuietly(emitter);
            return emitter;
        }
        while (subscribers.size() >= MAX_SUBSCRIBERS) {
            SseEmitter oldest =
                subscribers.entrySet().stream().min(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
            if (oldest == null) {
                break;
            }
            removeAndComplete(oldest);
        }
        subscribers.put(emitter, subscriberOrder.incrementAndGet());
        emitter.onCompletion(() -> subscribers.remove(emitter));
        emitter.onTimeout(() -> removeAndComplete(emitter));
        emitter.onError(error -> removeAndComplete(emitter));
        sendAsync(emitter, SseEmitter.event().id(Long.toString(eventIds.incrementAndGet())).name("overview")
            .data(objectMapper.writeValueAsString(manager.overview())));
        return emitter;
    }

    @PostMapping("/approvals/{callId}")
    public AgentManagerService.ApprovalResolution resolveApproval(@PathVariable String callId,
        @RequestBody(required = false) ApprovalRequest request) {
        Checks.isTrue(request != null && request.approved() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "body with approved=true/false is required"));
        AgentManagerService.ApprovalResolution result = runValidated(() -> manager.resolveApproval(callId,
            Boolean.TRUE.equals(request.approved()), request.reason(), Boolean.TRUE.equals(request.autoAllow())));
        Checks.isTrue(result.resolved(), () -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "no pending approval for callId " + callId + "（可能已超时或已处理）"));
        return result;
    }

    @PostMapping("/questions/{callId}")
    public AgentManagerService.QuestionAnswerResult answerQuestion(@PathVariable String callId,
        @RequestBody(required = false) QuestionRequest request) {
        String raw = request == null ? null : request.effectiveAnswer();
        String answer =
            Checks.isNotBlank(raw, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "answer 不能为空"));
        AgentManagerService.QuestionAnswerResult result = runValidated(() -> manager.answerQuestion(callId, answer));
        Checks.isTrue(result.resolved(), () -> new ResponseStatusException(HttpStatus.NOT_FOUND,
            "no pending question for callId " + callId + "（可能已超时或已处理）"));
        return result;
    }

    @PostMapping("/sessions/{sessionId}/cancel")
    public AgentManagerService.CancelRunResult cancelRun(@PathVariable String sessionId) {
        AgentManagerService.CancelRunResult result = runValidated(() -> manager.cancelRun(sessionId));
        Checks.isTrue(result.cancelled(),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话当前没有运行中的任务：" + sessionId));
        return result;
    }

    private static <T> T runValidated(Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
        }
    }

    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        manager.removeChangeListener(changeListener);
        scheduler.shutdownNow();
        List.copyOf(subscribers.keySet()).forEach(this::removeAndComplete);
        delivery.shutdownNow();
    }

    private void pollTick() {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        broadcastOverview(false);
        if (pollTicks.incrementAndGet() % HEARTBEAT_EVERY_TICKS == 0) {
            List.copyOf(subscribers.keySet()).forEach(em -> sendAsync(em, SseEmitter.event().comment("ping")));
        }
    }

    private void broadcastOverview(boolean force) {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        try {
            AgentManagerService.Overview current = manager.overview();
            String fp = objectMapper.writeValueAsString(new AgentManagerService.Overview(current.summary(),
                current.workspaces(), current.allPendingApprovals(), current.allPendingQuestions(), Instant.EPOCH));
            if (!force && fp.equals(lastFingerprint)) {
                return;
            }
            lastFingerprint = fp;
            String payload = objectMapper.writeValueAsString(current);
            String id = Long.toString(eventIds.incrementAndGet());
            for (SseEmitter emitter : List.copyOf(subscribers.keySet())) {
                sendAsync(emitter, SseEmitter.event().id(id).name("overview").data(payload));
            }
        } catch (RuntimeException error) {
            log.warn("跨工作区总览 SSE 广播失败：{}", error.getMessage());
        }
    }

    private void sendAsync(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        if (closed.get() || !subscribers.containsKey(emitter)) {
            return;
        }
        try {
            delivery.execute(() -> {
                synchronized (emitter) {
                    if (closed.get() || !subscribers.containsKey(emitter)) {
                        return;
                    }
                    try {
                        emitter.send(event);
                    } catch (IOException | IllegalStateException error) {
                        log.debug("SSE 发送失败，清理订阅连接：{}", error.getMessage());
                        subscribers.remove(emitter);
                    }
                }
            });
        } catch (RuntimeException rejected) {
            log.debug("SSE 写任务提交失败，关闭订阅：{}", rejected.getMessage());
            removeAndComplete(emitter);
        }
    }

    private void removeAndComplete(SseEmitter emitter) {
        if (subscribers.remove(emitter) != null) {
            completeQuietly(emitter);
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException error) {
            log.debug("SSE 连接已关闭：{}", error.getMessage());
        }
    }

    public record ApprovalRequest(Boolean approved, String reason, Boolean autoAllow) {
    }

    public record QuestionRequest(String answer, String choice) {
        String effectiveAnswer() {
            return answer != null && !answer.isBlank() ? answer : choice;
        }
    }
}
