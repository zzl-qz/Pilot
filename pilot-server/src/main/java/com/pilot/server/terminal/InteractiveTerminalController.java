package com.pilot.server.terminal;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.terminal.InteractiveTerminalService.TerminalInfo;

import lombok.RequiredArgsConstructor;

/** 跨平台常驻交互式 PTY 终端 REST 与 SSE 控制接口，供 IDE 底部工具窗与右侧工作区复用。 */
@RestController
@RequestMapping("/api/terminals")
@RequiredArgsConstructor
public class InteractiveTerminalController {
    private final InteractiveTerminalService terminals;
    private final SessionService sessions;

    public record CreateTerminalRequest(String sessionId, String workspace, Integer cols, Integer rows, String title) {
    }

    public record TerminalInputRequest(String data) {
    }

    public record TerminalResizeRequest(Integer cols, Integer rows) {
    }

    @GetMapping
    public List<TerminalInfo> list(@RequestParam(required = false) String sessionId) {
        return terminals.list(sessionId);
    }

    @PostMapping
    public TerminalInfo create(@RequestBody(required = false) CreateTerminalRequest request) throws IOException {
        String sessionId = request == null ? null : request.sessionId();
        Path workspace = resolveWorkspace(sessionId, request == null ? null : request.workspace());
        Integer cols = request == null ? null : request.cols();
        Integer rows = request == null ? null : request.rows();
        String title = request == null ? null : request.title();
        return terminals.create(sessionId, workspace, cols, rows, title);
    }

    @GetMapping(value = "/{termId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stream(@PathVariable String termId,
        @RequestParam(defaultValue = "0") long afterSeq) {
        SseEmitter emitter = terminals.stream(termId, Math.max(0L, afterSeq));
        return ResponseEntity.ok().header("Cache-Control", "no-cache").header("X-Accel-Buffering", "no").body(emitter);
    }

    @PostMapping("/{termId}/input")
    public Map<String, Boolean> input(@PathVariable String termId,
        @RequestBody(required = false) TerminalInputRequest request) throws IOException {
        TerminalInputRequest body = Checks.isNotNull(request, () -> new IllegalArgumentException("缺少终端输入内容"));
        String data = Checks.isNotNull(body.data(), () -> new IllegalArgumentException("缺少 data 字段"));
        terminals.writeInput(termId, data);
        return Map.of("ok", true);
    }

    @PostMapping("/{termId}/resize")
    public TerminalInfo resize(@PathVariable String termId,
        @RequestBody(required = false) TerminalResizeRequest request) {
        TerminalResizeRequest body = Checks.isNotNull(request, () -> new IllegalArgumentException("缺少终端尺寸参数"));
        Integer cols = Checks.isNotNull(body.cols(), () -> new IllegalArgumentException("缺少 cols 参数"));
        Integer rows = Checks.isNotNull(body.rows(), () -> new IllegalArgumentException("缺少 rows 参数"));
        return terminals.resize(termId, cols, rows);
    }

    @DeleteMapping("/{termId}")
    public Map<String, Object> close(@PathVariable String termId) {
        boolean closed = terminals.close(termId);
        return Map.of("id", termId, "closed", closed);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> onBadRequest(IllegalArgumentException error) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> onNotFound(NoSuchElementException error) {
        return ApiErrors.message(HttpStatus.NOT_FOUND, error.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> onConflict(IllegalStateException error) {
        return ApiErrors.message(HttpStatus.CONFLICT, error.getMessage());
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<Map<String, String>> onIoError(IOException error) {
        return ApiErrors.message(HttpStatus.INTERNAL_SERVER_ERROR, error.getMessage());
    }

    private Path resolveWorkspace(String sessionId, String requestedWorkspace) {
        if (requestedWorkspace != null && !requestedWorkspace.isBlank()) {
            return Path.of(requestedWorkspace.strip());
        }
        if (sessionId == null || sessionId.isBlank()
            || InteractiveTerminalService.GLOBAL_SESSION_ID.equals(sessionId.strip())) {
            return null;
        }
        return sessions.find(sessionId.strip()).map(Session::workspace).filter(path -> path != null && !path.isBlank())
            .map(Path::of).orElse(null);
    }
}
