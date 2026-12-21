// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Set;

import com.pilot.core.tool.file.FastSyntaxDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;

/**
 * 源码文件磁盘读取与哈希快照构建辅助，分离 I/O 细节使 {@link CodeIndex} 聚焦并发索引维护。
 */
final class CodeIndexDiskReader {
    static final long MAX_INDEXABLE_BYTES = 1024L * 1024L;
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(".git", "node_modules", "target", "build", "dist",
        ".next", ".venv", "__pycache__", ".idea", ".vscode", ".pilot", ".pilot-eval", ".pilot-maintenance", "out");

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
        String rawText = FastSyntaxDiagnostics.decodeText(rawBytes);
        String ext = FileNames.extension(realFile);
        LanguageSymbolExtractor effectiveExtractor = extractor;
        if (extractor instanceof TreeSitterSymbolExtractor treeSitter) {
            var nativeBundle = treeSitter.extractWithIdentifiers(relativePath, ext, rawText);
            if (nativeBundle.isPresent()) {
                return new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes,
                    nativeBundle.get().symbols(), nativeBundle.get().identifiers());
            }
            // 原生 AST 瞬时失败时回退内置 Java 提取器，避免对同一文件重复执行相同 FFM 调用。
            effectiveExtractor = fallbackExtractor;
        }
        List<String> lines = splitLines(rawText);
        List<SymbolEntry> symbols =
            effectiveExtractor == null ? List.of() : effectiveExtractor.extractSymbols(relativePath, lines);
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, ext);
        Set<String> identifiers = BraceBlockSupport.extractIdentifiers(masked);
        return new FileIndexSnapshot(relativePath, sha256, modifiedMillis, fileSizeBytes, symbols, identifiers);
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
            throw new UncheckedIOException("Cannot canonicalize path: " + rawPath, exception);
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
            throw new UncheckedIOException("Cannot resolve real workspace root: " + workspaceRoot, exception);
        }
    }

    static boolean isSkippedDirectory(Path directory) {
        Path fileName = directory.getFileName();
        return fileName != null && SKIPPED_DIRECTORIES.contains(fileName.toString());
    }

    static String normalizeRelativeKey(String relativePath) {
        return Copies.trimmed(relativePath).replace('\\', '/');
    }

    private static List<String> splitLines(String content) {
        return content.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
    }
}
