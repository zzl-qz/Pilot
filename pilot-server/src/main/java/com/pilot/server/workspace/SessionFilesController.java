package com.pilot.server.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import com.pilot.core.util.FileNames;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.ide.IdeIntelligenceService;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 工作区文件浏览接口：供左侧文件树、@ 引用补全、右侧只读预览与轻编辑保存使用，所有路径均限制在会话工作区内。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionFilesController {

    private static final long MAX_INLINE_IMAGE_BYTES = 5L * 1024 * 1024; // 工具结果内嵌图片大小上限

    private final SessionService sessions; // 会话查询服务
    private final WorkspaceService workspaceService; // 工作区路径与安全校验服务
    private final ObjectProvider<IdeIntelligenceService> ideIntelligence; // 可选 IDE 符号缓存服务

    public SessionFilesController(SessionService sessions, WorkspaceService workspaceService,
        ObjectProvider<IdeIntelligenceService> ideIntelligence) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.workspaceService = Checks.isNotNull(workspaceService, "workspaceService 不能为空");
        this.ideIntelligence = Checks.isNotNull(ideIntelligence, "ideIntelligence 不能为空");
    }

    /** 目录树的一层：目录在前、文件在后，按名称排序。 */
    @GetMapping("/{id}/files")
    public TreeResponse tree(@PathVariable String id, @RequestParam(name = "path", required = false) String path) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path == null || path.isBlank() ? "." : path);
        return treeWorkspace(root, path);
    }

    /** 一次返回工作区内的扁平文件路径清单，供输入框 @ 补全使用。 */
    @GetMapping("/{id}/files/flat")
    public FlatResponse flat(@PathVariable String id, @RequestParam(name = "limit", required = false) Integer limit) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, ".");
        return flatWorkspace(root, limit);
    }

    /** 只读预览：覆盖文本/代码、图片、PDF、音视频、Office(.docx/.xlsx/.pptx)、压缩包与 SQLite。 */
    @GetMapping("/{id}/file")
    public FileResponse file(@PathVariable String id, @RequestParam("path") String path) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path);
        return fileWorkspace(root, path);
    }

    /** 工作区原始文件流，供图片、PDF、音视频、字体原生预览及附件下载。 */
    @GetMapping("/{id}/file/raw")
    public ResponseEntity<Resource> raw(@PathVariable String id, @RequestParam("path") String path,
        @RequestParam(name = "download", defaultValue = "false") boolean download,
        @RequestParam(name = "headBytes", required = false) Integer headBytes) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path);
        return rawWorkspace(root, path, download, headBytes);
    }

    /** 使用本机默认应用、系统文件夹、外部终端或 IDE 打开工作区文件或目录（跨 Windows/macOS/Linux）。 */
    @PostMapping("/{id}/file/open")
    public UniversalFilePreviewService.OpenResult open(@PathVariable String id, @RequestBody OpenFileRequest request) {
        Checks.isTrue(request != null && request.path() != null && !request.path().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件路径"));
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, request.path());
        return openWorkspace(root, request.path(), request.mode(), request.line());
    }

    /** 轻编辑保存工作区内的文本文件：校验路径边界、拒绝二进制与受保护目录，并按 SHA-256 做乐观并发检测。 */
    @PostMapping("/{id}/file/save")
    public SaveFileResponse save(@PathVariable String id, @RequestBody SaveFileRequest request) {
        Checks.isTrue(request != null && request.path() != null && !request.path().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件路径"));
        Checks.isTrue(request.content() != null, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件内容"));
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, request.path());
        SaveFileResponse response = saveWorkspace(root, request.path(), request.content(), request.expectedHash());
        ideIntelligence.ifAvailable(ide -> ide.invalidateWorkspaceCache(root));
        return response;
    }

    /** 工作区内图片的只读预览，供会话工具结果内嵌展示。 */
    @GetMapping("/{id}/file/image")
    public ResponseEntity<byte[]> image(@PathVariable String id, @RequestParam("path") String path) throws IOException {
        PathValidator validator = paths(id);
        // 请求来自图片预览也要检查工作区边界，读入内存前先判断文件大小。
        workspaceService.requireSafeWorkspaceFile(validator.root(), path);
        Path file = validator.resolve(path);
        Checks.isTrue(Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是文件: " + path));
        Checks.isTrue(Files.size(file) <= MAX_INLINE_IMAGE_BYTES,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片超过 5 MB，无法预览"));
        // 只把明确支持的图片类型交给浏览器，禁止浏览器自行猜测内容类型。
        MediaType type = switch (FileNames.extension(file)) {
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持 PNG、JPEG、GIF、WebP 图片");
        };
        return ResponseEntity.ok().contentType(type).header("X-Content-Type-Options", "nosniff")
            .body(Files.readAllBytes(file));
    }

    /** 越界路径属于调用方错误，返回 400 而不是 500。 */
    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onInvalidPath(RuntimeException e) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, e.getMessage() == null ? "非法路径" : e.getMessage());
    }

    static TreeResponse treeWorkspace(Path workspace, String path) {
        return SessionFilesSupport.treeWorkspace(workspace, path);
    }

    static FlatResponse flatWorkspace(Path root, Integer limit) {
        return SessionFilesSupport.flatWorkspace(root, limit);
    }

    static FileResponse fileWorkspace(Path workspace, String path) {
        return SessionFilesSupport.fileWorkspace(workspace, path);
    }

    static SaveFileResponse saveWorkspace(Path workspace, String path, String content, String expectedHash) {
        return SessionFilesSupport.saveWorkspace(workspace, path, content, expectedHash);
    }

    static ResponseEntity<Resource> rawWorkspace(Path workspace, String path, boolean download) {
        return rawWorkspace(workspace, path, download, null);
    }

    static ResponseEntity<Resource> rawWorkspace(Path workspace, String path, boolean download, Integer headBytes) {
        return SessionFilesSupport.rawWorkspace(workspace, path, download, headBytes);
    }

    static UniversalFilePreviewService.OpenResult openWorkspace(Path workspace, String path, String mode) {
        return openWorkspace(workspace, path, mode, null);
    }

    static UniversalFilePreviewService.OpenResult openWorkspace(Path workspace, String path, String mode,
        Integer line) {
        return SessionFilesSupport.openWorkspace(workspace, path, mode, line);
    }

    /** 文件请求跟着会话走，没绑定项目时不能默认去读服务所在目录。 */
    private PathValidator paths(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = Checks.isNotNull(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话没有绑定工作区"));
        return new PathValidator(Path.of(workspace));
    }

    /** 目录树单层响应（path 为相对工作区路径，根目录为空字符串）。 */
    public record TreeResponse(String path, String parent, List<Entry> entries, boolean truncated) {
    }

    public record Entry(String name, String path, boolean directory, Long size) {
    }

    public record FlatResponse(List<String> files, boolean truncated) {
    }

    public record OpenFileRequest(String path, String mode, Integer line) {
        public OpenFileRequest(String path, String mode) {
            this(path, mode, null);
        }
    }

    public record SaveFileRequest(String path, String content, String expectedHash) {
    }

    public record SaveFileResponse(String path, long size, String sha256) {
    }

    public record FileResponse(String path, long size, boolean binary, boolean truncated, String content, String kind,
        String mimeType, UniversalFilePreviewService.StructuredPreview structured, String sha256) {
        public FileResponse(String path, long size, boolean binary, boolean truncated, String content) {
            this(path, size, binary, truncated, content, binary ? "binary" : "text",
                binary ? "application/octet-stream" : "text/plain", null, null);
        }

        public FileResponse(String path, long size, boolean binary, boolean truncated) {
            this(path, size, binary, truncated, null);
        }
    }
}
