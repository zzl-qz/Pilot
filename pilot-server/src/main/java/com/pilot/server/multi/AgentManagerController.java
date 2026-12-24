package com.pilot.server.multi;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

    private static final int MAX_SUBSCRIBERS = 32; // 最大并发 SSE 订阅连接数
    private static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30); // 单条 SSE 连接空闲超时
    private static final long POLL_SECONDS = 3L; // 后台轮询变化推送周期（秒）
    private static final int HEARTBEAT_EVERY_TICKS = 5; // 每隔若干次轮询发送一次保活心跳

    private final AgentManagerService manager; // 跨工作区总览与就地操作服务
    private final ObjectMapper objectMapper; // SSE 载荷 JSON 序列化器
    private final ConcurrentHashMap<SseEmitter, Long> subscribers = new ConcurrentHashMap<>(); // 活跃 SSE 订阅及其注册序号
    private final AtomicLong subscriberOrder = new AtomicLong(); // 订阅序号生成器（用于淘汰最老连接）
    private final AtomicLong eventIds = new AtomicLong(); // SSE 事件单调递增编号
    private final AtomicInteger pollTicks = new AtomicInteger(); // 轮询计数器
    private final AtomicBoolean closed = new AtomicBoolean(false); // 控制器停机关闭标记
    private final ExecutorService delivery = Executors.newVirtualThreadPerTaskExecutor(); // 异步 SSE 写事件执行器
    private final ScheduledExecutorService scheduler; // 定时轮询与心跳调度线程
    private final Runnable changeListener = () -> broadcastOverview(true); // 总览变更即时广播回调
    private volatile String lastFingerprint = ""; // 最近一次广播快照的去重指纹

    /** 变化时主动通知页面，同时定期检查没有触发通知的状态变化。 */
    @Autowired
    public AgentManagerController(AgentManagerService manager, ObjectMapper objectMapper) {
        this.manager = Checks.isNotNull(manager, "manager 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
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

    /** 每个管理面板建立一条连接，关闭窗口后停止向它推送。 */
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        if (closed.get()) {
            completeQuietly(emitter);
            return emitter;
        }
        // 超出并发订阅上限时淘汰最早建立的连接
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
        // 刚打开时先发当前状态，不能等到下一次审批或任务变化才有画面。
        sendAsync(emitter, SseEmitter.event().id(Long.toString(eventIds.incrementAndGet())).name("overview")
            .data(objectMapper.writeValueAsString(manager.overview())));
        return emitter;
    }

    /** 必须明确给出同意或拒绝，不能把少传字段当作用户点了拒绝。 */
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

    /** 问题可能已在其他窗口回答，只有还在等待时才能接收答案。 */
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

    /** 只取消指定会话正在跑的任务，没有运行中任务就明确告诉用户。 */
    @PostMapping("/sessions/{sessionId}/cancel")
    public AgentManagerService.CancelRunResult cancelRun(@PathVariable String sessionId) {
        AgentManagerService.CancelRunResult result = runValidated(() -> manager.cancelRun(sessionId));
        Checks.isTrue(result.cancelled(),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话当前没有运行中的任务：" + sessionId));
        return result;
    }

    /** 先停掉产生通知的两条来源，再关闭已有连接和发送线程。 */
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

    private static <T> T runValidated(Supplier<T> action) {
        try {
            return action.get();
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
        }
    }

    /** 没人订阅就不用汇总，数据没变化时仍要定期发心跳。 */
    private void pollTick() {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        broadcastOverview(false);
        if (pollTicks.incrementAndGet() % HEARTBEAT_EVERY_TICKS == 0) {
            List.copyOf(subscribers.keySet()).forEach(em -> sendAsync(em, SseEmitter.event().comment("ping")));
        }
    }

    /** 比较总览内容，只有变化了或明确要求刷新才推送。 */
    private void broadcastOverview(boolean force) {
        if (closed.get() || subscribers.isEmpty()) {
            return;
        }
        try {
            AgentManagerService.Overview current = manager.overview();
            // 每次生成的时间都不同，比较时固定住它，否则每轮都会被判成有变化。
            String fp = objectMapper.writeValueAsString(new AgentManagerService.Overview(current.summary(),
                current.workspaces(), current.allPendingApprovals(), current.allPendingQuestions(), Instant.EPOCH));
            if (!force && fp.equals(lastFingerprint)) {
                return;
            }
            lastFingerprint = fp;
            // 真正发给页面时带上原来的生成时间，同一轮订阅者共用一个事件号。
            String payload = objectMapper.writeValueAsString(current);
            String id = Long.toString(eventIds.incrementAndGet());
            for (SseEmitter emitter : List.copyOf(subscribers.keySet())) {
                sendAsync(emitter, SseEmitter.event().id(id).name("overview").data(payload));
            }
        } catch (RuntimeException error) {
            log.warn("跨工作区总览 SSE 广播失败：{}", error.getMessage());
        }
    }

    /** 发送可能被慢连接拖住，放到后台，别占着总览刷新线程。 */
    private void sendAsync(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        if (closed.get() || !subscribers.containsKey(emitter)) {
            return;
        }
        try {
            delivery.execute(() -> {
                // 同一条连接不能同时写两条消息。等轮到它时还得确认用户没有关窗口。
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
            // 发送任务没排进去时也要通知客户端断开，方便重新订阅。
            removeAndComplete(emitter);
        }
    }

    /** 多个关闭回调可能接连触发，只有实际移除连接的那次负责收尾。 */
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
