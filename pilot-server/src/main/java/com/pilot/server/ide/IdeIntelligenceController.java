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
import org.springframework.web.bind.annotation.RequestParam;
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
 * IDE 智能代码导航与诊断 REST 接口：暴露 Search Everywhere、文件大纲、跳转定义/查找引用、
 * 全文搜索、文件树变更、结构化诊断与异常堆栈解析；所有端点均校验会话归属与 {@link PathValidator} 路径边界。
 */
@RestController
@RequestMapping("/api/sessions/{id}/ide")
public class IdeIntelligenceController {

    private final SessionService sessions; // 会话查询服务
    private final IdeIntelligenceService ide; // 代码智能索引与诊断服务
    private final StackTraceAnalyzer stackTraceAnalyzer; // 异常堆栈解析器

    public IdeIntelligenceController(SessionService sessions, IdeIntelligenceService ide,
        StackTraceAnalyzer stackTraceAnalyzer) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.ide = Checks.isNotNull(ide, "ide 不能为空");
        this.stackTraceAnalyzer = Checks.isNotNull(stackTraceAnalyzer, "stackTraceAnalyzer 不能为空");
    }

    @GetMapping("/search-everywhere")
    public IdeIntelligenceService.SearchEverywhereResponse searchEverywhere(@PathVariable String id,
        @RequestParam(name = "q", required = false, defaultValue = "") String query,
        @RequestParam(name = "scope", required = false, defaultValue = "all") String scope,
        @RequestParam(name = "limit", required = false, defaultValue = "40") Integer limit) {
        Path workspace = requireWorkspace(id);
        return ide.searchEverywhere(workspace, query, scope, limit);
    }

    @GetMapping("/outline")
    public IdeIntelligenceService.OutlineResponse outline(@PathVariable String id, @RequestParam("path") String path) {
        Path workspace = requireWorkspace(id);
        return ide.outline(workspace, path);
    }

    @GetMapping("/definition")
    public IdeIntelligenceService.NavigationResponse definition(@PathVariable String id,
        @RequestParam("path") String path, @RequestParam("line") int line,
        @RequestParam(name = "column", required = false) Integer column,
        @RequestParam(name = "symbol", required = false) String symbol) {
        Path workspace = requireWorkspace(id);
        return ide.definition(workspace, path, line, column, symbol);
    }

    /** 编辑器还没保存时把草稿一起发来，才能按最新的光标位置跳转。 */
    @PostMapping("/definition")
    public IdeIntelligenceService.NavigationResponse definitionDraft(@PathVariable String id,
        @RequestBody(required = false) NavigationRequest request) {
        Path workspace = requireWorkspace(id);
        Checks.isNotNull(request, "缺少请求参数");
        int line = Checks.isNotNull(request.line(), "行号 line 必须是 >= 1 的整数");
        return ide.definition(workspace, request.path(), line, request.column(), request.symbol(), request.content());
    }

    @GetMapping("/references")
    public IdeIntelligenceService.NavigationResponse references(@PathVariable String id,
        @RequestParam("path") String path, @RequestParam("line") int line,
        @RequestParam(name = "column", required = false) Integer column,
        @RequestParam(name = "symbol", required = false) String symbol) {
        Path workspace = requireWorkspace(id);
        return ide.references(workspace, path, line, column, symbol);
    }

    /** 查找引用时允许当前文件使用草稿，其他文件仍从工作区读取。 */
    @PostMapping("/references")
    public IdeIntelligenceService.NavigationResponse referencesDraft(@PathVariable String id,
        @RequestBody(required = false) NavigationRequest request) {
        Path workspace = requireWorkspace(id);
        Checks.isNotNull(request, "缺少请求参数");
        int line = Checks.isNotNull(request.line(), "行号 line 必须是 >= 1 的整数");
        return ide.references(workspace, request.path(), line, request.column(), request.symbol(), request.content());
    }

    /** 查的是文件正文，和按文件名、类名查找的入口分开。 */
    @GetMapping("/find-in-files")
    public IdeTextSearch.FindInFilesResponse findInFiles(@PathVariable String id,
        @RequestParam(name = "q") String query,
        @RequestParam(name = "caseSensitive", required = false, defaultValue = "false") boolean caseSensitive,
        @RequestParam(name = "wholeWord", required = false, defaultValue = "false") boolean wholeWord,
        @RequestParam(name = "regex", required = false, defaultValue = "false") boolean regex,
        @RequestParam(name = "glob", required = false) String glob,
        @RequestParam(name = "limit", required = false, defaultValue = "120") Integer limit) {
        Path workspace = requireWorkspace(id);
        IdeTextSearch.SearchOptions options =
            new IdeTextSearch.SearchOptions(caseSensitive, wholeWord, regex, glob, limit);
        return IdeTextSearch.search(new PathValidator(workspace), ide.symbolCache(), query, options);
    }

    /** 文件创建成功后让列表重新扫描，下一次查找才能看见新路径。 */
    @PostMapping("/fs/create")
    public IdeFileOperations.FsMutationResult createPath(@PathVariable String id,
        @RequestBody(required = false) FsCreateRequest request) {
        Path workspace = requireWorkspace(id);
        Checks.isNotNull(request, "缺少请求参数");
        IdeFileOperations.FsMutationResult result = IdeFileOperations.create(new PathValidator(workspace),
            request.path(), Boolean.TRUE.equals(request.directory()));
        ide.symbolCache().invalidate(workspace);
        return result;
    }

    /** 移动文件后连同旧路径下的符号记录一起作废。 */
    @PostMapping("/fs/rename")
    public IdeFileOperations.FsMutationResult renamePath(@PathVariable String id,
        @RequestBody(required = false) FsRenameRequest request) {
        Path workspace = requireWorkspace(id);
        Checks.isNotNull(request, "缺少请求参数");
        IdeFileOperations.FsMutationResult result =
            IdeFileOperations.rename(new PathValidator(workspace), request.fromPath(), request.toPath());
        ide.symbolCache().invalidate(workspace);
        return result;
    }

    /** 删除的可能是整个目录，不能只清掉与目标同名的单个文件记录。 */
    @PostMapping("/fs/delete")
    public IdeFileOperations.FsMutationResult deletePath(@PathVariable String id,
        @RequestBody(required = false) FsDeleteRequest request) {
        Path workspace = requireWorkspace(id);
        Checks.isNotNull(request, "缺少请求参数");
        IdeFileOperations.FsMutationResult result =
            IdeFileOperations.delete(new PathValidator(workspace), request.path());
        ide.symbolCache().invalidate(workspace);
        return result;
    }

    @PostMapping("/diagnostics")
    public IdeIntelligenceService.DiagnosticsResponse diagnostics(@PathVariable String id,
        @RequestBody(required = false) DiagnosticsRequest request) {
        Path workspace = requireWorkspace(id);
        String path = request == null ? null : request.path();
        return ide.diagnostics(workspace, path);
    }

    @PostMapping("/analyze-stacktrace")
    public StackTraceAnalyzer.StackTraceAnalysis analyzeStackTrace(@PathVariable String id,
        @RequestBody(required = false) StackTraceRequest request) {
        Path workspace = requireWorkspace(id);
        String text = request == null ? null : request.text();
        return stackTraceAnalyzer.analyze(workspace, text);
    }

    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onInvalidRequest(RuntimeException e) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, e.getMessage() == null ? "非法请求参数" : e.getMessage());
    }

    /** 工作区由会话决定，接口里的文件路径只能在这个范围内解释。 */
    private Path requireWorkspace(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = Checks.isNotBlank(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话未绑定工作区"));
        return new PathValidator(Path.of(workspace)).root();
    }

    public record NavigationRequest(String path, Integer line, Integer column, String symbol, String content) {
    }

    public record DiagnosticsRequest(String path) {
    }

    public record StackTraceRequest(String text) {
    }

    public record FsCreateRequest(String path, Boolean directory) {
    }

    public record FsRenameRequest(String fromPath, String toPath) {
    }

    public record FsDeleteRequest(String path) {
    }
}
