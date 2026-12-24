package com.pilot.server.ide;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;

import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.ide.IdeInlineEditService.InlineEditRequest;
import com.pilot.server.ide.IdeInlineEditService.InlineEditResponse;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * IDE 行内自然语言代码改写控制器（Cmd/Ctrl+K）：支持草稿态与会话态的同步 JSON 与 SSE 流式接口。
 */
@RestController
@RequestMapping("/api/ide")
@Slf4j
public class IdeInlineEditController {

    private static final long SSE_TIMEOUT_MS = 120_000L; // 行内改写 SSE 超时时间（120s）

    private final IdeInlineEditService service; // 行内代码改写服务
    private final ObjectMapper objectMapper; // SSE 事件负载 JSON 序列化器
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor(); // 虚拟线程流式执行池
    private final Set<SseEmitter> activeEmitters = ConcurrentHashMap.newKeySet(); // 活跃 SSE 订阅集合（停机回收用）

    public IdeInlineEditController(IdeInlineEditService service, ObjectMapper objectMapper) {
        this.service = Checks.isNotNull(service, "service 不能为空");
        this.objectMapper = Checks.isNotNull(objectMapper, "objectMapper 不能为空");
    }

    @PostMapping("/inline-edit")
    public InlineEditResponse editDraft(@RequestBody(required = false) InlineEditRequest request) {
        return service.edit("", request);
    }

    @PostMapping("/sessions/{sessionId}/inline-edit")
    public InlineEditResponse editSession(@PathVariable String sessionId,
        @RequestBody(required = false) InlineEditRequest request) {
        return service.edit(sessionId, request);
    }

    @PostMapping(value = "/inline-edit/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamDraft(@RequestBody(required = false) InlineEditRequest request) {
        return startStream("", request);
    }

    @PostMapping(value = "/sessions/{sessionId}/inline-edit/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamSession(@PathVariable String sessionId,
        @RequestBody(required = false) InlineEditRequest request) {
        return startStream(sessionId, request);
    }

    /** 请求没通过检查时仍是普通 HTTP 响应，编辑器可以直接读取错误说明。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> onInvalidRequest(IllegalArgumentException error) {
        String msg =
            error.getMessage() == null || error.getMessage().isBlank() ? ApiErrors.FALLBACK : error.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
            .body(Map.of(ApiErrors.MESSAGE, msg));
    }

    /** 关服务时先结束所有还连着的编辑器请求，再停止后台任务。 */
    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    public void shutdown() {
        for (SseEmitter emitter : Set.copyOf(activeEmitters)) {
            activeEmitters.remove(emitter);
            completeQuietly(emitter);
        }
        executor.shutdownNow();
    }

    /** 在后台生成替换片段，用户关掉编辑器时也要通知生成任务停止。 */
    private ResponseEntity<SseEmitter> startStream(String sessionId, InlineEditRequest request) {
        // 1. 先同步校验请求体，确保非法入参直接返回 400 JSON 而非开启 SSE 流
        InlineEditRequest validated = service.validate(request);
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        activeEmitters.add(emitter);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<Thread> workerRef = new AtomicReference<>();

        // 2. 绑定断连/超时/错误清理回调并提交虚拟线程任务
        Runnable cancel = () -> {
            closed.set(true);
            activeEmitters.remove(emitter);
            Thread worker = workerRef.get();
            if (worker != null) {
                worker.interrupt();
            }
        };
        emitter.onCompletion(cancel);
        emitter.onTimeout(() -> {
            cancel.run();
            completeQuietly(emitter);
        });
        emitter.onError(error -> {
            log.debug("IDE 行内改写 SSE 中断：{}", error == null ? "" : error.getMessage());
            cancel.run();
        });
        executor.submit(() -> runStream(sessionId, validated, emitter, closed, workerRef));
        return ResponseEntity.ok().contentType(new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8))
            .header("Cache-Control", "no-cache").header("X-Accel-Buffering", "no").body(emitter);
    }

    /** 增量只用来预览，最终替换文本和差异在 done 事件里一起给出。 */
    private void runStream(String sessionId, InlineEditRequest request, SseEmitter emitter, AtomicBoolean closed,
        AtomicReference<Thread> workerRef) {
        // 断开连接的回调通过这里保存的线程找到正在跑的模型请求。
        workerRef.set(Thread.currentThread());
        try {
            InlineEditResponse response = service.streamEdit(sessionId, request, chunk -> {
                if (!closed.get()) sendEvent(emitter, closed, "delta", Map.of("text", chunk));
            });
            // 最后一块发出后用户仍可能关掉窗口，别再往关闭的连接写。
            if (closed.get()) return;
            sendEvent(emitter, closed, "done", response);
            completeQuietly(emitter);
        } catch (RuntimeException error) {
            handleStreamFailure(emitter, closed, error);
        } finally {
            workerRef.set(null);
            closed.set(true);
        }
    }

    /** 消息流已经开始，运行错误只能通过流里的 error 事件告诉编辑器。 */
    private void handleStreamFailure(SseEmitter emitter, AtomicBoolean closed, RuntimeException error) {
        if (closed.get()) return;
        String msg =
            error.getMessage() == null || error.getMessage().isBlank() ? "行内改写失败，请重试" : error.getMessage();
        log.warn("IDE 行内改写流式调用失败：{}", msg);
        sendEvent(emitter, closed, "error", Map.of(ApiErrors.MESSAGE, msg));
        completeQuietly(emitter);
    }

    /** 写入失败通常是对端已断开，标记关闭后不再尝试发送下一块。 */
    private void sendEvent(SseEmitter emitter, AtomicBoolean closed, String eventName, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(objectMapper.writeValueAsString(payload),
                MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException error) {
            closed.set(true);
            log.debug("IDE 行内改写 SSE 推送终止（event={}）：{}", eventName, error.getMessage());
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException error) {
            log.debug("IDE 行内改写 SSE 结束时连接已关闭：{}", error.getMessage());
        }
    }
}
