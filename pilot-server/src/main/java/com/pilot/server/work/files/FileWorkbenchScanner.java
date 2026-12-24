package com.pilot.server.work.files;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.PathValidator;

import lombok.extern.slf4j.Slf4j;

/**
 * 文件工作区扫描、稳定资产标识派生与媒体类型识别纯工具。
 */
@Slf4j
final class FileWorkbenchScanner {

    private static final Set<String> FORMATS = Set.of(".docx", ".xlsx", ".pptx", ".pdf"); // 支持索引的真实 Office 扩展名
    private static final Set<String> SKIP_DIRECTORIES =
        Set.of(".git", ".pilot", ".gradle", ".idea", ".vscode", "node_modules", "target", "build", "out", "dist"); // 跳过的运行期与依赖目录
    private static final long MAX_FILE_BYTES = 8L * 1024 * 1024; // 单文件索引上限（8 MiB）
    private static final int MAX_FILES = 200; // 单次工作区扫描最多返回文件数
    private static final int MAX_DEPTH = 5; // 工作区目录遍历最大深度

    private FileWorkbenchScanner() {
    }

    /** 扫描工作区内受限深度与体积的真实 Office 文件，不跟随符号链接。 */
    static List<Path> scan(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        PathValidator validator = new PathValidator(root);
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(root, Set.of(), MAX_DEPTH, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                return !directory.equals(root) && isHidden(directory) ? FileVisitResult.SKIP_SUBTREE
                    : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                // 不跟随文件或目录链接；每次操作重新校验，旧列表不能授予文件读取权限
                if (!isIndexableFile(file, attrs)) return FileVisitResult.CONTINUE;
                try {
                    files.add(validator.resolve(file.toString()));
                } catch (RuntimeException ignored) {
                    // 扫描期间被移动或替换成工作区外链接的文件不可访问
                }
                return files.size() >= MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) {
                log.warn("跳过无法访问的工作区文件 {}: {}", file, error.toString());
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    /** 按稳定文件标识重新定位工作区真实文件，不为单次下载或预览计算整区哈希。 */
    static Path resolve(Path root, String id) throws IOException {
        for (Path file : scan(root)) {
            String relative = relativePath(root, file);
            if (assetId(relative).equals(id)) {
                return new PathValidator(root).resolve(relative);
            }
        }
        throw new IllegalArgumentException("找不到文件：" + id + "。文件可能已被移动、改名或删除，请刷新列表。");
    }

    /** 组装单个工作区文件的资产描述，并比对最新快照哈希感知外部修改。 */
    static FileWorkbenchService.FileAsset describe(String sessionId, Path file, String relative,
        FileWorkbenchService.Version latest) throws IOException {
        String sha = Sha256.hex(file, LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes attributes =
            Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return new FileWorkbenchService.FileAsset(assetId(relative), sessionId, relative,
            file.getFileName().toString(), format(relative).orElseThrow(), attributes.size(), sha,
            attributes.lastModifiedTime().toInstant().toString(), latest != null && !latest.sha256().equals(sha));
    }

    static String relativePath(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    /** 按相对路径认文件，原地编辑后还能找到之前的批注和版本。 */
    static String assetId(String relative) {
        return "fil_" + Sha256.hex(relative).substring(0, 32);
    }

    static Optional<String> format(String relative) {
        String extension = FileNames.dotExtension(relative);
        return FORMATS.contains(extension) ? Optional.of(extension.substring(1)) : Optional.empty();
    }

    /** 按文件名给浏览器提供下载类型，扩展名大小写都认。 */
    static String contentType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            return "application/pdf";
        }
        if (lower.endsWith(".docx")) {
            return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        }
        if (lower.endsWith(".xlsx")) {
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        }
        if (lower.endsWith(".pptx")) {
            return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        }
        // 遇到不认识的格式，按普通二进制文件下载。
        return "application/octet-stream";
    }

    private static boolean isIndexableFile(Path file, BasicFileAttributes attrs) {
        return attrs.isRegularFile() && !isHidden(file) && format(file.toString()).isPresent() && attrs.size() > 0
            && attrs.size() <= MAX_FILE_BYTES;
    }

    private static boolean isHidden(Path file) {
        String name = file.getFileName().toString();
        return name.startsWith(".") || SKIP_DIRECTORIES.contains(name);
    }
}
