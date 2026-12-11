package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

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
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;

/**
 * 工作区文件浏览：给左侧文件树和右侧只读预览用。
 *
 * <p>只读接口，所有路径都经过 {@link PathValidator} 限制在会话工作区内。
 */
@RestController
@RequestMapping("/api/sessions")
@RequiredArgsConstructor
public class SessionFilesController {
    /** 构建产物、虚拟环境与运行期噪音目录，不进文件树与 @ 引用索引。 */
    private static final Set<String> NOISY = Set.copyOf(List.of(".git", ".gradle", ".idea", ".vscode", "node_modules",
        "target", "build", "dist", "out", ".next", ".nuxt", ".svelte-kit", ".turbo", ".cache", ".playwright-cli",
        ".pilot", ".pilot-eval", ".pilot-maintenance", ".pilot-tmp", ".venv", "venv", "__pycache__", ".pytest_cache",
        ".mypy_cache", ".ruff_cache", ".pnpm-store", ".yarn", "coverage", "logs"));
    /** 操作系统元数据垃圾文件，不进文件树与 @ 引用索引。 */
    private static final Set<String> NOISY_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini");
    private static final int MAX_ENTRIES = 400;
    private static final int MAX_PREVIEW_BYTES = 512 * 1024;
    /** {@code @} 补全用的递归清单：默认 5000 个文件、12 层目录，超出就截断。 */
    private static final int MAX_FLAT_ENTRIES = 5_000;
    private static final int MAX_FLAT_LIMIT = 20_000;
    private static final int MAX_FLAT_DEPTH = 12;

    private final SessionService sessions;
    private final WorkspaceService workspaceService;

    /** 目录树的一层：目录在前、文件在后，按名称排序。 */
    @GetMapping("/{id}/files")
    public TreeResponse tree(@PathVariable String id, @RequestParam(name = "path", required = false) String path) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path == null || path.isBlank() ? "." : path);
        return treeWorkspace(root, path);
    }

    static TreeResponse treeWorkspace(Path workspace, String path) {
        PathValidator paths = new PathValidator(workspace);
        Path root = paths.root();
        Path directory = path == null || path.isBlank() ? root : paths.resolve(path);
        Checks.isTrue(Files.isDirectory(directory),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是目录: " + path));

        List<Entry> entries = new ArrayList<>();
        boolean truncated = false;
        try (Stream<Path> stream = Files.list(directory)) {
            List<Path> children = stream.filter(child -> !isNoisyEntry(child, Files.isDirectory(child)))
                .sorted(Comparator.comparing((Path child) -> !Files.isDirectory(child))
                    .thenComparing(child -> name(child).toLowerCase(Locale.ROOT)))
                .toList();
            for (Path child : children) {
                if (entries.size() >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                boolean directoryEntry = Files.isDirectory(child);
                entries.add(new Entry(name(child), relative(root, child), directoryEntry,
                    directoryEntry ? null : sizeOrNull(child)));
            }
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取目录: " + path, e);
        }

        String parent = directory.equals(root) ? null : relative(root, directory.getParent());
        return new TreeResponse(relative(root, directory), parent, entries, truncated);
    }

    /**
     * 一次返回工作区内的全部文件路径，给输入框的 {@code @} 补全用。
     *
     * <p>文件树是懒加载的，只看已展开的目录会漏掉大部分文件；这里递归走一遍，遇到
     * {@code .git}、{@code node_modules} 这类目录整枝跳过（不进去枚举），避免大仓库扫一遍很慢。
     */
    @GetMapping("/{id}/files/flat")
    public FlatResponse flat(@PathVariable String id, @RequestParam(name = "limit", required = false) Integer limit) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, ".");
        return flatWorkspace(root, limit);
    }

    private static boolean isNoisyEntry(Path entry, boolean directory) {
        String lower = name(entry).toLowerCase(Locale.ROOT);
        return directory ? NOISY.contains(lower) : NOISY_FILES.contains(lower);
    }

    /**
     * 草稿态与已有会话共用索引规则，不跟随符号链接。
     * 采用广度优先（BFS）按层枚举：即使超大仓库触发 5000 文件上限，根目录（如 AGENTS.md、README.md、pom.xml）
     * 与浅层源码文件也必然优先进入索引，不会被某个深层目录提前截断挤掉。
     */
    static FlatResponse flatWorkspace(Path root, Integer limit) {
        int max = limit == null || limit < 1 ? MAX_FLAT_ENTRIES : Math.min(limit, MAX_FLAT_LIMIT);
        List<String> files = new ArrayList<>();
        boolean truncated = false;
        record DirDepth(Path dir, int depth) {
        }
        Deque<DirDepth> queue = new ArrayDeque<>();
        queue.add(new DirDepth(root, 0));
        while (!queue.isEmpty() && !truncated) {
            DirDepth current = queue.poll();
            List<Path> subdirs = new ArrayList<>();
            List<Path> regularFiles = new ArrayList<>();
            try (Stream<Path> stream = Files.list(current.dir())) {
                stream.forEach(child -> {
                    if (Files.isSymbolicLink(child)) {
                        return;
                    }
                    if (Files.isDirectory(child)) {
                        if (!isNoisyEntry(child, true)) {
                            subdirs.add(child);
                        }
                    } else if (Files.isRegularFile(child)) {
                        if (!isNoisyEntry(child, false)) {
                            regularFiles.add(child);
                        }
                    }
                });
            } catch (IOException e) {
                if (current.dir().equals(root)) {
                    Checks.isTrue(!files.isEmpty(),
                        () -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取工作区文件", e));
                    truncated = true;
                    break;
                }
                // 个别子目录不可读不影响其余文件
                continue;
            }
            regularFiles.sort(Comparator.comparing(child -> name(child).toLowerCase(Locale.ROOT)));
            for (Path file : regularFiles) {
                if (files.size() >= max) {
                    truncated = true;
                    break;
                }
                files.add(relative(root, file));
            }
            if (!truncated && current.depth() < MAX_FLAT_DEPTH) {
                subdirs.sort(Comparator.comparing(child -> name(child).toLowerCase(Locale.ROOT)));
                for (Path dir : subdirs) {
                    queue.add(new DirDepth(dir, current.depth() + 1));
                }
            }
        }
        files.sort(String.CASE_INSENSITIVE_ORDER);
        return new FlatResponse(files, truncated);
    }

    /** 只读预览；覆盖文本/代码、图片、PDF、音视频、Office(.docx/.xlsx/.pptx)与压缩包(.zip/.jar/.war/.epub)。 */
    @GetMapping("/{id}/file")
    public FileResponse file(@PathVariable String id, @RequestParam("path") String path) {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path);
        return fileWorkspace(root, path);
    }

    /** 工作区原始文件流，供图片、PDF、音视频、字体原生预览及附件下载（自动支持 HTTP Range 与有界头部读取）。 */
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

    /** 轻编辑保存工作区内的文本文件：校验路径边界、拒绝二进制与 .git 内部文件，并按 SHA-256 做乐观并发冲突检测。 */
    @PostMapping("/{id}/file/save")
    public SaveFileResponse save(@PathVariable String id, @RequestBody SaveFileRequest request) {
        Checks.isTrue(request != null && request.path() != null && !request.path().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件路径"));
        Checks.isTrue(request.content() != null, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少文件内容"));
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, request.path());
        return saveWorkspace(root, request.path(), request.content(), request.expectedHash());
    }

    static SaveFileResponse saveWorkspace(Path workspace, String path, String content, String expectedHash) {
        PathValidator paths = new PathValidator(workspace);
        Path file = paths.resolve(path);
        String rel = relative(paths.root(), file);
        Checks.isTrue(!isProtectedPath(rel),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不允许编辑受保护目录中的文件"));
        Checks.isTrue(Files.exists(file) && Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持保存已存在的普通文件: " + path));
        byte[] nextBytes = content.getBytes(StandardCharsets.UTF_8);
        Checks.isTrue(nextBytes.length <= MAX_PREVIEW_BYTES,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件内容超过在线编辑大小上限（512 KB）"));
        try {
            long currentSize = Files.size(file);
            Checks.isTrue(currentSize <= MAX_PREVIEW_BYTES,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "原文件超过在线编辑大小上限（512 KB）"));
            byte[] existingBytes = Files.readAllBytes(file);
            Checks.isTrue(!Texts.isBinary(existingBytes),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "二进制文件不支持在线文本编辑"));
            if (expectedHash != null && !expectedHash.isBlank()) {
                String currentHash = sha256Hex(existingBytes);
                if (!currentHash.equalsIgnoreCase(expectedHash.strip())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "文件已被外部修改，请重新读取后再保存");
                }
            }
            writeAtomically(file, nextBytes);
            return new SaveFileResponse(rel, nextBytes.length, sha256Hex(nextBytes));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法保存文件: " + path, e);
        }
    }

    private static boolean isProtectedPath(String relativePath) {
        String normalized = relativePath == null ? "" : relativePath.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if (".git".equalsIgnoreCase(segment) || ".pilot".equalsIgnoreCase(segment)) {
                return true;
            }
        }
        return false;
    }

    private static void writeAtomically(Path file, byte[] bytes) throws IOException {
        Path parent = file.getParent();
        if (parent == null) {
            Files.write(file, bytes);
            return;
        }
        Path tmp = Files.createTempFile(parent, ".pilot-edit-", ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static ResponseEntity<Resource> rawWorkspace(Path workspace, String path, boolean download) {
        return rawWorkspace(workspace, path, download, null);
    }

    static ResponseEntity<Resource> rawWorkspace(Path workspace, String path, boolean download, Integer headBytes) {
        PathValidator paths = new PathValidator(workspace);
        return UniversalFilePreviewService.rawResponse(paths.resolve(path), download, headBytes);
    }

    static UniversalFilePreviewService.OpenResult openWorkspace(Path workspace, String path, String mode) {
        return openWorkspace(workspace, path, mode, null);
    }

    static UniversalFilePreviewService.OpenResult openWorkspace(Path workspace, String path, String mode,
        Integer line) {
        PathValidator paths = new PathValidator(workspace);
        return UniversalFilePreviewService.openNative(paths.resolve(path), mode, line);
    }

    /** 工作区内图片的只读预览，供会话工具结果内嵌展示。 */
    @GetMapping("/{id}/file/image")
    public ResponseEntity<byte[]> image(@PathVariable String id, @RequestParam("path") String path) throws IOException {
        Path root = paths(id).root();
        workspaceService.requireSafeWorkspaceFile(root, path);
        Path file = paths(id).resolve(path);
        Checks.isTrue(Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是文件: " + path));
        Checks.isTrue(Files.size(file) <= 5L * 1024 * 1024,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片超过 5 MB，无法预览"));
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

    static FileResponse fileWorkspace(Path workspace, String path) {
        PathValidator paths = new PathValidator(workspace);
        Path file = paths.resolve(path);
        Checks.isTrue(Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是文件: " + path));
        try {
            long size = Files.size(file);
            UniversalFilePreviewService.PreviewMeta meta = UniversalFilePreviewService.classify(file);
            if ("docx".equals(meta.kind()) || "xlsx".equals(meta.kind()) || "pptx".equals(meta.kind())
                || "archive".equals(meta.kind())) {
                UniversalFilePreviewService.StructuredPreview structured =
                    UniversalFilePreviewService.parseStructured(file, meta.kind(), size);
                return new FileResponse(path, size, false, structured != null && structured.truncated(), null,
                    meta.kind(), meta.mimeType(), structured, null);
            }
            if ("sqlite".equals(meta.kind())) {
                UniversalFilePreviewService.StructuredPreview structured =
                    UniversalFilePreviewService.parseStructured(file, meta.kind(), size);
                if (structured != null) {
                    return new FileResponse(path, size, false, structured.truncated(), null, meta.kind(),
                        meta.mimeType(), structured, null);
                }
            }
            if ("image".equals(meta.kind()) || "pdf".equals(meta.kind()) || "audio".equals(meta.kind())
                || "video".equals(meta.kind()) || "font".equals(meta.kind())) {
                return new FileResponse(path, size, false, false, null, meta.kind(), meta.mimeType(), null, null);
            }
            String textMime = "text".equals(meta.kind()) ? meta.mimeType() : "text/plain";
            if (size > MAX_PREVIEW_BYTES) {
                byte[] head;
                try (InputStream in = Files.newInputStream(file)) {
                    head = in.readNBytes(Texts.BINARY_SAMPLE_BYTES);
                }
                if (Texts.isBinary(head)) {
                    return new FileResponse(path, size, true, false, null, "binary", "application/octet-stream", null,
                        null);
                }
                return new FileResponse(path, size, false, true, null, "text", textMime, null, null);
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return new FileResponse(path, size, true, false, null, "binary", "application/octet-stream", null,
                    null);
            }
            return new FileResponse(path, size, false, false, new String(bytes, StandardCharsets.UTF_8), "text",
                textMime, null, sha256Hex(bytes));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取文件: " + path, e);
        }
    }

    /** 越界路径属于调用方错误，返回 400 而不是 500。 */
    @ExceptionHandler({WorkspaceViolationException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> onInvalidPath(RuntimeException e) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, e.getMessage() == null ? "非法路径" : e.getMessage());
    }

    private PathValidator paths(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String workspace = Checks.isNotNull(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话没有绑定工作区"));
        return new PathValidator(Path.of(workspace));
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static String name(Path path) {
        Path fileName = path.getFileName();
        return fileName == null ? path.toString() : fileName.toString();
    }

    /** 目录名统一小写后再和噪音目录比对。 */
    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name == null ? "" : name.toString().toLowerCase(Locale.ROOT);
    }

    private static Long sizeOrNull(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return null;
        }
    }

    /** @param path 相对工作区的路径，根目录为空字符串 */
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
