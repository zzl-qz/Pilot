package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * IDE 实时 LSP REST 控制器：提供语言服务器状态查询、Hover 悬停类型、Alt+Enter CodeAction 快速修复及实时草稿诊断。
 */
@RestController
@RequestMapping("/api/sessions/{id}/ide/lsp")
public class IdeLspController {

    private final SessionService sessions; // 会话查询服务
    private final IdeLspService lsp; // 实时 LSP 语义服务

    public IdeLspController(SessionService sessions, IdeLspService lsp) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.lsp = Checks.isNotNull(lsp, "lsp 不能为空");
    }

    @GetMapping("/status")
    public IdeLspService.LspStatusResponse status(@PathVariable String id) {
        return lsp.status(requireWorkspace(id));
    }

    @PostMapping("/hover")
    public IdeLspService.HoverResponse hover(@PathVariable String id,
        @RequestBody(required = false) HoverRequest request) {
        Checks.isNotNull(request, "缺少 hover 请求参数");
        return lsp.hover(requireWorkspace(id), request.path(), request.line(), request.column(), request.content());
    }

    /** 选区末尾可以省略，光标没有选中文字时也能请求当前位置的修复建议。 */
    @PostMapping("/code-actions")
    public IdeLspService.CodeActionsResponse codeActions(@PathVariable String id,
        @RequestBody(required = false) CodeActionsRequest request) {
        Checks.isNotNull(request, "缺少 code-actions 请求参数");
        return lsp.codeActions(requireWorkspace(id), request.path(), request.line(), request.column(),
            request.endLine(), request.endColumn(), request.content());
    }

    /** 把还没存盘的内容也发给语言服务，避免错误提示落在旧行号上。 */
    @PostMapping("/diagnostics")
    public IdeLspService.LiveDiagnosticsResponse liveDiagnostics(@PathVariable String id,
        @RequestBody(required = false) LiveDiagRequest request) {
        Checks.isNotNull(request, "缺少 diagnostics 请求参数");
        return lsp.liveDiagnostics(requireWorkspace(id), request.path(), request.content());
    }

    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onBadRequest(RuntimeException error) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, error.getMessage() == null ? "非法请求参数" : error.getMessage());
    }

    /** 语言服务跟着会话的工作区走，不能用服务进程自己的启动目录。 */
    private Path requireWorkspace(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = Checks.isNotBlank(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话未绑定工作区"));
        return new PathValidator(Path.of(workspace)).root();
    }

    public record HoverRequest(String path, int line, int column, String content) {
    }

    public record CodeActionsRequest(String path, int line, int column, Integer endLine, Integer endColumn,
        String content) {
    }

    public record LiveDiagRequest(String path, String content) {
    }
}
