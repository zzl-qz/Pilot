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

    static FileIndexSnapshot readIfChanged(Path realFile, String relativePath, LanguageSymbolExtractor extractor,
            LanguageSymbolExtractor fallbackExtractor, FileIndexSnapshot existing) throws IOException {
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

        List<String> lines = splitLines(rawText);
        List<SymbolEntry> symbols =
                effectiveExtractor == null ? List.of() : effectiveExtractor.extractSymbols(relativePath, lines);
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, ext);
        Set<String> identifiers = BraceBlockSupport.extractIdentifiers(masked);
        return new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes, symbols, identifiers);
    }

    private static Optional<FileIndexSnapshot> tryReadNativeSnapshot(LanguageSymbolExtractor extractor,
            String relativePath, String ext, String rawText, String sha256, long modifiedMillis, long fileSizeBytes) {
        if (!(extractor instanceof TreeSitterSymbolExtractor treeSitter)) return Optional.empty();
        return treeSitter.extractWithIdentifiers(relativePath, ext, rawText)
                .map(bundle -> new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes,
                        bundle.getSymbols(), bundle.getIdentifiers()));
    }

    static boolean isMetadataUnchanged(Path realFile, FileIndexSnapshot existing) throws IOException {
        if (existing == null) {
            return false;
        }
        return existing.lastModifiedMillis() == Files.getLastModifiedTime(realFile).toMillis()
                && existing.fileSizeBytes() == Files.size(realFile);
    }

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

    private static Path resolveMissingFilePath(Path absolute) throws IOException {
        Deque<Path> missingSegments = new ArrayDeque<>();
        Path cursor = absolute;
        while (cursor != null && !Files.exists(cursor)) {
            if (cursor.getFileName() != null) {
                missingSegments.addFirst(cursor.getFileName());
            }
            cursor = cursor.getParent();
        }
        Path resolved = cursor == null ? absolute : cursor.toRealPath();
        for (Path segment : missingSegments) {
            resolved = resolved.resolve(segment);
        }
        return resolved.normalize();
    }

    static Path resolveRealRoot(Path workspaceRoot) {
        try {
            return workspaceRoot.toAbsolutePath().normalize().toRealPath();
        } catch (IOException exception) {
            throw new UncheckedIOException("无法解析工作区真实根目录：" + workspaceRoot, exception);
        }
    }

    static boolean isSkippedDirectory(Path directory) {
        Path fileName = directory.getFileName();
        return fileName != null && SKIPPED_DIRECTORIES.contains(fileName.toString());
    }

    static boolean isIgnoreRuleFile(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return false;
        }
        int slash = normalizedPath.lastIndexOf('/');
        String fileName = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        return ".gitignore".equals(fileName) || SensitiveFileGuard.IGNORE_FILE_NAMES.contains(fileName);
    }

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
