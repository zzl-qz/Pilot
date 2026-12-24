package com.pilot.server.interaction;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.kit.util.Checks;

/**
 * 全局交互接口：提供待审批、待选择快照查询与实时运行提醒 SSE 订阅流。
 */
@RestController
@RequestMapping("/api/interactions")
public class InteractionController {

    private final InteractionHub hub; // 全局交互中心与 SSE 订阅协调器

    public InteractionController(InteractionHub hub) {
        this.hub = Checks.isNotNull(hub, "InteractionHub 不能为空");
    }

    @GetMapping("/pending")
    public InteractionHub.PendingSnapshot pending() {
        return hub.snapshot();
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
        HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        return hub.subscribe(lastEventId);
    }
}
