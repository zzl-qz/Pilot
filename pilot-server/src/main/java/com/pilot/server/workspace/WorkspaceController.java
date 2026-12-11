package com.pilot.server.workspace;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

import lombok.RequiredArgsConstructor;

/** 本地目录浏览：让用户在新建会话时选择工作区，而不是依赖服务端固定的 workspace。 */
@RestController
@RequestMapping("/api/workspaces")
@RequiredArgsConstructor
public class WorkspaceController {
    private final WorkspaceService workspaces;

    @GetMapping("/roots")
    public List<WorkspaceService.RootEntry> roots() {
        return workspaces.roots();
    }

    /** 未发送首条消息时也能引用文件，不为补全创建空会话。 */
    @GetMapping("/files/flat")
    public SessionFilesController.FlatResponse files(@RequestParam("path") String path,
        @RequestParam(name = "limit", required = false) Integer limit) {
        return SessionFilesController.flatWorkspace(safeWorkspace(path, "."), limit);
    }

    @GetMapping("/files")
    public SessionFilesController.TreeResponse tree(@RequestParam("root") String root,
        @RequestParam(name = "path", defaultValue = "") String path) {
        Path workspace = safeWorkspace(root, path == null || path.isBlank() ? "." : path);
        return SessionFilesController.treeWorkspace(workspace, path);
    }

    @GetMapping("/file")
    public SessionFilesController.FileResponse file(@RequestParam("root") String root,
        @RequestParam("path") String path) {
        return SessionFilesController.fileWorkspace(safeWorkspace(root, path), path);
    }

    @GetMapping("/file/raw")
    public ResponseEntity<Resource> raw(@RequestParam("root") String root, @RequestParam("path") String path,
        @RequestParam(name = "download", defaultValue = "false") boolean download,
        @RequestParam(name = "headBytes", required = false) Integer headBytes) {
        return SessionFilesController.rawWorkspace(safeWorkspace(root, path), path, download, headBytes);
    }

    @PostMapping("/file/open")
    public UniversalFilePreviewService.OpenResult open(@RequestBody WorkspaceOpenRequest request) {
        Checks.isTrue(request != null && request.root() != null && !request.root().isBlank() && request.path() != null
            && !request.path().isBlank(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工作区或文件路径"));
        return SessionFilesController.openWorkspace(safeWorkspace(request.root(), request.path()), request.path(),
            request.mode(), request.line());
    }

    @PostMapping("/file/save")
    public SessionFilesController.SaveFileResponse save(@RequestBody WorkspaceSaveRequest request) {
        Checks.isTrue(request != null && request.root() != null && !request.root().isBlank() && request.path() != null
            && !request.path().isBlank(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少工作区或文件路径"));
        Checks.isTrue(request.content() != null, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件内容"));
        return SessionFilesController.saveWorkspace(safeWorkspace(request.root(), request.path()), request.path(),
            request.content(), request.expectedHash());
    }

    private Path safeWorkspace(String root, String path) {
        Path workspace = workspaces.requireRegisteredWorkspace(root);
        workspaces.requireSafeWorkspaceFile(workspace, path);
        return workspace;
    }

    public record WorkspaceOpenRequest(String root, String path, String mode, Integer line) {
        public WorkspaceOpenRequest(String root, String path, String mode) {
            this(root, path, mode, null);
        }
    }

    public record WorkspaceSaveRequest(String root, String path, String content, String expectedHash) {
    }

    @GetMapping("/browse")
    public WorkspaceService.BrowseResult browse(@RequestParam(name = "path", required = false) String path) {
        try {
            return workspaces.browse(path);
        } catch (UncheckedIOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }
}
