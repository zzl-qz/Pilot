package com.pilot.server.ide;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Copies;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;

/**
 * IDE 行内 AI Tab 补全 REST 接口：同时支持已创建会话（校验会话归属并解析默认工作区）与草稿会话无状态补全。
 */
@RestController
@RequiredArgsConstructor
public class IdeCompletionController {
    private final SessionService sessions;
    private final IdeCompletionService completionService;

    @PostMapping({"/api/ide/sessions/{sessionId}/complete", "/api/sessions/{sessionId}/ide/complete"})
    public IdeCompletionService.CompletionResponse completeForSession(@PathVariable String sessionId,
        @RequestBody(required = false) CompleteRequest body) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = resolveWorkspace(body, session.workspace());
        return completionService.complete(session.id(), toServiceRequest(body, workspace));
    }

    @PostMapping("/api/ide/complete")
    public IdeCompletionService.CompletionResponse completeDraft(@RequestBody(required = false) CompleteRequest body) {
        String workspace = body == null ? "" : Copies.trimmed(body.workspace());
        return completionService.complete("", toServiceRequest(body, workspace));
    }

    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onInvalidRequest(RuntimeException error) {
        String message = error.getMessage() == null || error.getMessage().isBlank() ? "非法补全请求参数" : error.getMessage();
        return ApiErrors.message(HttpStatus.BAD_REQUEST, message);
    }

    private static String resolveWorkspace(CompleteRequest body, String sessionWorkspace) {
        String requested = body == null ? "" : Copies.trimmed(body.workspace());
        if (!requested.isEmpty()) {
            return requested;
        }
        return Copies.trimmed(sessionWorkspace);
    }

    private static IdeCompletionService.CompletionRequest toServiceRequest(CompleteRequest body, String workspace) {
        if (body == null) {
            return null;
        }
        return new IdeCompletionService.CompletionRequest(workspace, body.path(), body.language(), body.prefix(),
            body.suffix(), body.cursorLine(), body.cursorColumn(), body.maxLines(), body.model());
    }

    public record CompleteRequest(String workspace, String path, String language, String prefix, String suffix,
        Integer cursorLine, Integer cursorColumn, Integer maxLines, String model) {
    }
}
