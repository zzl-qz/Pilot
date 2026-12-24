package com.pilot.core.index;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 源码文件磁盘读取、路径规范化与哈希快照构建工具，将 I/O 与路径细节从 {@link CodeIndex} 分离
 */
final class CodeIndexDiskReader {

    static final long MAX_INDEXABLE_BYTES = 1024L * 1024L; // 单文件索引上限（1 MiB）
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(".git", "node_modules", "target", "build", "dist",
            ".next", ".venv", "__pycache__", ".idea", ".vscode", ".pilot", ".pilot-eval", ".pilot-maintenance",
            "out"); // 默认跳过的构建与缓存目录

    private CodeIndexDiskReader() {
    }

    /** 读取文件内容并比对 SHA-256，内容没变返回 null，有变则构建新的符号与标识符快照 */
    static FileIndexSnapshot readIfChanged(Path realFile, String relativePath, LanguageSymbolExtractor extractor,
            LanguageSymbolExtractor fallbackExtractor, FileIndexSnapshot existing) throws IOException {
        // 先算文件哈希，跟旧快照一致就直接跳过解析，哪怕 mtime 被 touch 变了也不白干活
        long modifiedMillis = Files.getLastModifiedTime(realFile).toMillis();
        long fileSizeBytes = Files.size(realFile);
        byte[] rawBytes = Files.readAllBytes(realFile);
        String sha256 = Sha256.hex(rawBytes);
        if (existing != null && existing.contentSha256().equals(sha256)) {
            return null;
        }

        // 优先走 tree-sitter 原生真 AST，瞬时失败时回退到内置提取器
        String rawText = Texts.decodeText(rawBytes);
        String ext = FileNames.extension(realFile);
        Optional<FileIndexSnapshot> nativeSnapshot = tryReadNativeSnapshot(
                extractor, relativePath, ext, rawText, sha256, modifiedMillis, fileSizeBytes);
        if (nativeSnapshot.isPresent()) return nativeSnapshot.get();
        LanguageSymbolExtractor effectiveExtractor =
                extractor instanceof TreeSitterSymbolExtractor ? fallbackExtractor : extractor;

        // 回退路径：按行提取符号，再用轻量词法剥离去掉注释与字符串后提取标识符
        List<String> lines = splitLines(rawText);
        List<SymbolEntry> symbols =
                effectiveExtractor == null ? List.of() : effectiveExtractor.extractSymbols(relativePath, lines);
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, ext);
        Set<String> identifiers = BraceBlockSupport.extractIdentifiers(masked);
        return new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes, symbols, identifiers);
    }

    /** 尝试用原生 tree-sitter 一次性提取符号与标识符，未命中或不可用时返回 empty */
    private static Optional<FileIndexSnapshot> tryReadNativeSnapshot(LanguageSymbolExtractor extractor,
            String relativePath, String ext, String rawText, String sha256, long modifiedMillis, long fileSizeBytes) {
        if (!(extractor instanceof TreeSitterSymbolExtractor treeSitter)) return Optional.empty();
        return treeSitter.extractWithIdentifiers(relativePath, ext, rawText)
                .map(bundle -> new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes,
                        bundle.getSymbols(), bundle.getIdentifiers()));
    }

    /** 对比文件修改时间与字节数，判断能否走免读盘快路径 */
    static boolean isMetadataUnchanged(Path realFile, FileIndexSnapshot existing) throws IOException {
        if (existing == null) {
            return false;
        }
        return existing.lastModifiedMillis() == Files.getLastModifiedTime(realFile).toMillis()
                && existing.fileSizeBytes() == Files.size(realFile);
    }

    /** 规范化目标路径：已存在直接取 realpath，已删除文件则向上回溯最近存在的祖先目录再拼回 */
    static Path canonicalizePath(Path rawPath) {
        Path absolute = rawPath.toAbsolutePath().normalize();
        try {
            if (Files.exists(absolute)) {
                return absolute.toRealPath();
            }
            return resolveMissingFilePath(absolute);
        } catch (IOException exception) {
            throw new UncheckedIOException("无法规范化路径：" + rawPath, exception);
        }
    }

    /** 为已删除文件推算真实路径：沿父目录往上找第一个存在的节点做 realpath，再把缺失段拼回去 */
    private static Path resolveMissingFilePath(Path absolute) throws IOException {
        Deque<Path> missingSegments = new ArrayDeque<>();
        Path cursor = absolute;

        // 从下往上剥离不存在的路径段，直到找到磁盘上还存在的父目录
        while (cursor != null && !Files.exists(cursor)) {
            if (cursor.getFileName() != null) {
                missingSegments.addFirst(cursor.getFileName());
            }
            cursor = cursor.getParent();
        }

        // 先对存在的祖先做 realpath（兼容 macOS /var -> /private/var 等软链），再按原序拼回缺失段
        Path resolved = cursor == null ? absolute : cursor.toRealPath();
        for (Path segment : missingSegments) {
            resolved = resolved.resolve(segment);
        }
        return resolved.normalize();
    }

    /** 将工作区根目录解析为规范化的真实绝对路径 */
    static Path resolveRealRoot(Path workspaceRoot) {
        try {
            return workspaceRoot.toAbsolutePath().normalize().toRealPath();
        } catch (IOException exception) {
            throw new UncheckedIOException("无法解析工作区真实根目录：" + workspaceRoot, exception);
        }
    }

    /** 判断单个目录名是否在默认跳过的构建/依赖缓存名单里 */
    static boolean isSkippedDirectory(Path directory) {
        Path fileName = directory.getFileName();
        return fileName != null && SKIPPED_DIRECTORIES.contains(fileName.toString());
    }

    /** 判断相对路径指向的是否为 .gitignore 或敏感忽略规则文件 */
    static boolean isIgnoreRuleFile(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return false;
        }
        int slash = normalizedPath.lastIndexOf('/');
        String fileName = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        return ".gitignore".equals(fileName) || SensitiveFileGuard.IGNORE_FILE_NAMES.contains(fileName);
    }

    /** 检查路径的任意祖先目录是否属于跳过目录，避免监听事件把构建产物重新拉进索引 */
    static boolean hasSkippedAncestor(String normalizedPath) {
        String[] parts = normalizedPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (isSkippedDirectory(Path.of(parts[i]))) {
                return true;
            }
        }
        return false;
    }

    static String normalizeRelativeKey(String relativePath) {
        return Copies.trimmed(relativePath).replace('\\', '/');
    }

    private static List<String> splitLines(String content) {
        return content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
    }
}
