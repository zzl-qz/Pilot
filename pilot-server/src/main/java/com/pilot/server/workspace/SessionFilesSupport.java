package com.pilot.server.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 工作区文件树浏览、广度优先扁平索引、只读预览、原始流读取与乐观并发轻编辑保存工具。
 */
final class SessionFilesSupport {

    /** 构建产物、虚拟环境与运行期噪音目录，不进文件树与 @ 引用索引。 */
    private static final Set<String> NOISY = Set.copyOf(List.of(".git", ".gradle", ".idea", ".vscode", "node_modules",
        "target", "build", "dist", "out", ".next", ".nuxt", ".svelte-kit", ".turbo", ".cache", ".playwright-cli",
        ".pilot", ".pilot-eval", ".pilot-maintenance", ".pilot-tmp", ".venv", "venv", "__pycache__", ".pytest_cache",
        ".mypy_cache", ".ruff_cache", ".pnpm-store", ".yarn", "coverage", "logs"));
    /** 操作系统元数据垃圾文件，不进文件树与 @ 引用索引。 */
    private static final Set<String> NOISY_FILES = Set.of(".ds_store", "thumbs.db", "desktop.ini");
    private static final int MAX_ENTRIES = 400; // 单层目录树最多返回条数
    private static final int MAX_PREVIEW_BYTES = 512 * 1024; // 文本在线预览与轻编辑大小上限
    private static final int MAX_FLAT_ENTRIES = 5_000; // 默认 @ 补全扁平文件上限
    private static final int MAX_FLAT_LIMIT = 20_000; // 允许请求的最大扁平文件上限
    private static final int MAX_FLAT_DEPTH = 12; // 扁平索引最大目录深度

    private SessionFilesSupport() {
    }

    /** 枚举单层目录：目录在前、文件在后，忽略噪音目录与系统垃圾文件。 */
    static SessionFilesController.TreeResponse treeWorkspace(Path workspace, String path) {
        PathValidator paths = new PathValidator(workspace);
        Path root = paths.root();
        Path directory = path == null || path.isBlank() ? root : paths.resolve(path);
        Checks.isTrue(Files.isDirectory(directory),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是目录: " + path));
        List<Path> children;
        try (Stream<Path> stream = Files.list(directory)) {
            // 先滤掉不展示的目录和文件，按目录在前、文件在后排列。
            children = stream.filter(child -> !isNoisyEntry(child, Files.isDirectory(child)))
                .sorted(Comparator.comparing((Path child) -> !Files.isDirectory(child))
                    .thenComparing(child -> name(child).toLowerCase(Locale.ROOT)))
                .toList();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取目录: " + path, e);
        }
        // 总数超过展示上限时要告诉页面，不能让人以为目录里只有这些文件。
        boolean truncated = children.size() > MAX_ENTRIES;
        int limit = Math.min(children.size(), MAX_ENTRIES);
        List<SessionFilesController.Entry> entries = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Path child = children.get(i);
            boolean directoryEntry = Files.isDirectory(child);
            entries.add(new SessionFilesController.Entry(name(child), relative(root, child), directoryEntry,
                directoryEntry ? null : sizeOrNull(child)));
        }
        // 到了工作区根目录，就不再给出向上一级的入口。
        String parent = directory.equals(root) ? null : relative(root, directory.getParent());
        return new SessionFilesController.TreeResponse(relative(root, directory), parent, entries, truncated);
    }

    /**
     * 按广度优先（BFS）枚举工作区文件供 @ 引用补全，不跟随符号链接。
     * 浅层文件与根目录约定优先入索引，避免超大仓库被深层目录提前截断。
     */
    static SessionFilesController.FlatResponse flatWorkspace(Path root, Integer limit) {
        int max = limit == null || limit < 1 ? MAX_FLAT_ENTRIES : Math.min(limit, MAX_FLAT_LIMIT);
        List<String> files = new ArrayList<>();
        boolean truncated = false;
        // 从浅到深逐层找文件，免得一个很深的子目录先用完名额。
        Deque<DirDepth> queue = new ArrayDeque<>();
        queue.add(new DirDepth(root, 0));
        while (!queue.isEmpty() && !truncated) {
            DirDepth current = queue.poll();
            List<Path> subdirs = new ArrayList<>();
            List<Path> regularFiles = new ArrayList<>();
            if (!scanFlatDirectory(root, current.getDir(), !files.isEmpty(), subdirs, regularFiles)) {
                truncated = current.getDir().equals(root);
                continue;
            }
            // 这一层的文件先加入结果，还有空间才继续排入子目录。
            truncated = appendRegularFiles(root, regularFiles, files, max);
            if (!truncated) enqueueSubdirs(queue, subdirs, current.getDepth() + 1);
        }
        files.sort(String.CASE_INSENSITIVE_ORDER);
        return new SessionFilesController.FlatResponse(files, truncated);
    }

    /** 只读预览工作区文件，自动分流 Office/压缩包/SQLite、多媒体/字体、二进制与 UTF-8 文本。 */
    static SessionFilesController.FileResponse fileWorkspace(Path workspace, String path) {
        PathValidator paths = new PathValidator(workspace);
        Path file = paths.resolve(path);
        Checks.isTrue(Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不是文件: " + path));
        try {
            return readFileWorkspace(file, path);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取文件: " + path, e);
        }
    }

    /** 不同预览方式用的数据不一样，文本、文档和媒体要分开返回。 */
    private static SessionFilesController.FileResponse readFileWorkspace(Path file, String path) throws IOException {
        long size = Files.size(file);
        UniversalFilePreviewService.PreviewMeta meta = UniversalFilePreviewService.classify(file);
        // 文档和压缩包交给专门的读取器，只把提取出的内容送到前端。
        if ("docx".equals(meta.kind()) || "xlsx".equals(meta.kind()) || "pptx".equals(meta.kind())
            || "archive".equals(meta.kind())) {
            UniversalFilePreviewService.StructuredPreview structured =
                UniversalFilePreviewService.parseStructured(file, meta.kind(), size);
            return new SessionFilesController.FileResponse(path, size, false,
                structured != null && structured.truncated(), null, meta.kind(), meta.mimeType(), structured, null);
        }
        // 扩展名像数据库也可能是普通文本，确实能解析时才用表格预览。
        UniversalFilePreviewService.StructuredPreview sqlite = "sqlite".equals(meta.kind())
            ? UniversalFilePreviewService.parseStructured(file, meta.kind(), size) : null;
        if (sqlite != null) {
            return new SessionFilesController.FileResponse(path, size, false, sqlite.truncated(), null, meta.kind(),
                meta.mimeType(), sqlite, null);
        }
        // 媒体由页面另取原文件，这里只告诉它用哪种方式打开。
        if ("image".equals(meta.kind()) || "pdf".equals(meta.kind()) || "audio".equals(meta.kind())
            || "video".equals(meta.kind()) || "font".equals(meta.kind())) {
            return new SessionFilesController.FileResponse(path, size, false, false, null, meta.kind(),
                meta.mimeType(), null, null);
        }
        String textMime = "text".equals(meta.kind()) ? meta.mimeType() : "text/plain";
        // 超过在线预览上限就只看文件头，不把整个大文件读进来。
        if (size > MAX_PREVIEW_BYTES) return readOversizedPreview(file, path, size, textMime);
        byte[] bytes = Files.readAllBytes(file);
        if (Texts.isBinary(bytes)) {
            return new SessionFilesController.FileResponse(path, size, true, false, null, "binary",
                "application/octet-stream", null, null);
        }
        // 保留打开时的内容指纹，保存时用来检查是否有其他人也改过。
        return new SessionFilesController.FileResponse(path, size, false, false,
            new String(bytes, StandardCharsets.UTF_8), "text", textMime, null, sha256Hex(bytes));
    }

    /** 大文件只抽取开头判断类型，不能把不完整的内容交给编辑器保存。 */
    private static SessionFilesController.FileResponse readOversizedPreview(Path file, String path, long size,
        String textMime) throws IOException {
        byte[] head;
        try (InputStream in = Files.newInputStream(file)) {
            head = in.readNBytes(Texts.BINARY_SAMPLE_BYTES);
        }
        if (Texts.isBinary(head)) {
            return new SessionFilesController.FileResponse(path, size, true, false, null, "binary",
                "application/octet-stream", null, null);
        }
        return new SessionFilesController.FileResponse(path, size, false, true, null, "text", textMime, null, null);
    }

    /** 原子落盘工作区文本文件，拒绝受保护目录与二进制文件并校验乐观锁 SHA-256。 */
    static SessionFilesController.SaveFileResponse saveWorkspace(Path workspace, String path, String content,
        String expectedHash) {
        PathValidator paths = new PathValidator(workspace);
        Path file = paths.resolve(path);
        String rel = relative(paths.root(), file);
        // 在线编辑只准修改已有普通文件，创建和改受保护目录都不在这里做。
        Checks.isTrue(!isProtectedPath(rel),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "不允许编辑受保护目录中的文件"));
        Checks.isTrue(Files.exists(file) && Files.isRegularFile(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持保存已存在的普通文件: " + path));
        // 新旧内容都得检查大小，中文等多字节字符按编码后的实际长度计算。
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
            // 覆盖前和打开时的指纹比一次，保存成功再返回新指纹。
            verifyExpectedHash(existingBytes, expectedHash);
            FileTrees.writeAtomic(file, nextBytes);
            return new SessionFilesController.SaveFileResponse(rel, nextBytes.length, sha256Hex(nextBytes));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法保存文件: " + path, e);
        }
    }

    /** 读不到某个子目录就跳过，连根目录都读不到且手头没有结果时才报错。 */
    private static boolean scanFlatDirectory(Path root, Path dir, boolean hasFiles, List<Path> subdirs,
        List<Path> regularFiles) {
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(child -> classifyFlatEntry(child, subdirs, regularFiles));
            return true;
        } catch (IOException e) {
            if (!dir.equals(root)) return false;
            Checks.isTrue(hasFiles,
                () -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "无法读取工作区文件", e));
            return false;
        }
    }

    /** 目录和文件分别收集，链接不进队列，免得绕到项目之外。 */
    private static void classifyFlatEntry(Path child, List<Path> subdirs, List<Path> regularFiles) {
        if (Files.isSymbolicLink(child)) return;
        if (Files.isDirectory(child)) {
            if (!isNoisyEntry(child, true)) subdirs.add(child);
        } else if (Files.isRegularFile(child) && !isNoisyEntry(child, false)) {
            regularFiles.add(child);
        }
    }

    /** 同一目录按名称顺序取文件，达到上限后告诉上层还有未展示的内容。 */
    private static boolean appendRegularFiles(Path root, List<Path> regularFiles, List<String> files, int max) {
        regularFiles.sort(Comparator.comparing(child -> name(child).toLowerCase(Locale.ROOT)));
        for (Path file : regularFiles) {
            if (files.size() >= max) return true;
            files.add(relative(root, file));
        }
        return false;
    }

    /** 限制继续往下找的层数，同一层的目录按名称排队。 */
    private static void enqueueSubdirs(Deque<DirDepth> queue, List<Path> subdirs, int nextDepth) {
        if (nextDepth > MAX_FLAT_DEPTH) return;
        subdirs.sort(Comparator.comparing(child -> name(child).toLowerCase(Locale.ROOT)));
        for (Path dir : subdirs) {
            queue.add(new DirDepth(dir, nextDepth));
        }
    }

    /** 编辑器带回旧指纹时才能发现外部修改，这时返回冲突让用户重新读取。 */
    private static void verifyExpectedHash(byte[] existingBytes, String expectedHash) {
        if (expectedHash == null || expectedHash.isBlank()) return;
        Checks.isTrue(sha256Hex(existingBytes).equalsIgnoreCase(expectedHash.strip()),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "文件已被外部修改，请重新读取后再保存"));
    }

    static ResponseEntity<Resource> rawWorkspace(Path workspace, String path, boolean download, Integer headBytes) {
        PathValidator paths = new PathValidator(workspace);
        return UniversalFilePreviewService.rawResponse(paths.resolve(path), download, headBytes);
    }

    static UniversalFilePreviewService.OpenResult openWorkspace(Path workspace, String path, String mode,
        Integer line) {
        PathValidator paths = new PathValidator(workspace);
        return UniversalFilePreviewService.openNative(paths.resolve(path), mode, line);
    }

    private static boolean isNoisyEntry(Path entry, boolean directory) {
        String lower = name(entry).toLowerCase(Locale.ROOT);
        return directory ? NOISY.contains(lower) : NOISY_FILES.contains(lower);
    }

    /** 逐段检查路径，避免受保护目录藏在子目录里。 */
    private static boolean isProtectedPath(String relativePath) {
        String normalized = relativePath == null ? "" : relativePath.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if (".git".equalsIgnoreCase(segment) || ".pilot".equalsIgnoreCase(segment)) {
                return true;
            }
        }
        return false;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static String name(Path path) {
        Path fileName = path.getFileName();
        return fileName == null ? path.toString() : fileName.toString();
    }

    /** 拿不到文件大小就留空，不要显示成空文件。 */
    private static Long sizeOrNull(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return null;
        }
    }

    @Getter
    private static class DirDepth {
        private final Path dir; // 待枚举目录绝对路径
        private final int depth; // 相对工作区根的层级深度

        DirDepth(Path dir, int depth) {
            this.dir = dir;
            this.depth = depth;
        }
    }
}
