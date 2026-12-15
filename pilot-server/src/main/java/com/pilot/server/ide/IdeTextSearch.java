package com.pilot.server.ide;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

/**
 * JetBrains IDEA 风格工作区全文代码搜索（Find in Files）：
 * 复用 {@link WorkspaceSymbolCache} 跳过噪音与受保护目录，支持大小写敏感、全词匹配、正则与路径掩码过滤，
 * 并附带命中行前后预览上下文，受时间预算与结果条数上限保护防止大仓卡顿。
 */
final class IdeTextSearch {
    private static final int DEFAULT_LIMIT = 120;
    private static final int MAX_LIMIT = 300;
    private static final int MAX_MATCHES_PER_FILE = 40;
    private static final int MAX_SCANNED_FILES = 6_000;
    private static final long TIME_BUDGET_NANOS = 3_000_000_000L;
    private static final int MAX_LINE_CHARS = 240;
    private static final int PREVIEW_RADIUS = 2;

    private IdeTextSearch() {
    }

    public record SearchOptions(boolean caseSensitive, boolean wholeWord, boolean regex, String fileGlob,
        Integer limit) {
    }

    public record TextMatch(String path, int line, int column, int matchLength, String lineText,
        List<String> beforeLines, List<String> afterLines) {
    }

    public record FindInFilesResponse(String query, int totalMatches, int fileCount, boolean truncated,
        List<TextMatch> items) {
    }

    static FindInFilesResponse search(PathValidator validator, WorkspaceSymbolCache symbolCache, String rawQuery,
        SearchOptions options) {
        String query = Checks.isNotBlank(rawQuery, () -> new IllegalArgumentException("搜索词 q 不能为空"));
        SearchOptions opts = options == null ? new SearchOptions(false, false, false, null, DEFAULT_LIMIT) : options;
        int effectiveLimit = opts.limit() == null ? DEFAULT_LIMIT : Math.clamp(opts.limit(), 1, MAX_LIMIT);
        Pattern pattern = compileSearchPattern(query, opts.caseSensitive(), opts.wholeWord(), opts.regex());
        Pattern globPattern = compileGlobFilter(opts.fileGlob());

        var nativeHit = tryNativeSearch(validator, query, opts, effectiveLimit);
        if (nativeHit.isPresent()) {
            return nativeHit.get();
        }

        String fastNeedle = !opts.regex() ? (opts.caseSensitive() ? query : query.toLowerCase(Locale.ROOT)) : null;

        WorkspaceSymbolCache.Snapshot snapshot = symbolCache.snapshot(validator, false);
        List<TextMatch> matches = new ArrayList<>();
        int matchedFiles = 0;
        int scanned = 0;
        boolean truncated = snapshot.truncated();
        long deadline = System.nanoTime() + TIME_BUDGET_NANOS;

        for (WorkspaceSymbolCache.FileEntry entry : snapshot.files()) {
            if (scanned >= MAX_SCANNED_FILES || System.nanoTime() >= deadline || matches.size() >= effectiveLimit) {
                truncated = true;
                break;
            }
            if (entry.size() > WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES || isMinifiedAsset(entry.fileName())) {
                continue;
            }
            if (globPattern != null && !matchesPathFilter(entry.path(), entry.fileName(), globPattern)) {
                continue;
            }
            Path file = validator.root().resolve(entry.path());
            scanned++;
            String content = SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
            if (content == null || content.isEmpty()) {
                continue;
            }
            if (fastNeedle != null) {
                String haystack = opts.caseSensitive() ? content : content.toLowerCase(Locale.ROOT);
                if (!haystack.contains(fastNeedle)) {
                    continue;
                }
            }
            int beforeCount = matches.size();
            boolean fileCapped = scanFile(entry.path(), content, pattern, effectiveLimit, matches);
            if (matches.size() > beforeCount) {
                matchedFiles++;
            }
            truncated |= fileCapped;
        }
        return new FindInFilesResponse(query, matches.size(), matchedFiles, truncated, List.copyOf(matches));
    }

    private static Optional<FindInFilesResponse> tryNativeSearch(PathValidator validator, String query,
        SearchOptions opts, int effectiveLimit) {
        if (validator.scope() != null) {
            return Optional.empty();
        }
        var spec = new PilotNativeSearch.IdeSearchSpec(validator.root(), validator.root(), query, opts.caseSensitive(),
            opts.wholeWord(), opts.regex(), opts.fileGlob(), effectiveLimit, PREVIEW_RADIUS,
            WorkspaceSymbolCache.SKIPPED_DIRS, false);
        var raw = PilotNativeSearch.searchIde(spec);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(validator.root());
        List<TextMatch> filtered = new ArrayList<>();
        Set<String> matchedFiles = new HashSet<>();
        for (PilotNativeSearch.IdeMatch item : raw.get().items()) {
            String rel = item.path().replace('\\', '/');
            if (isSkippedNativePath(rel)) {
                continue;
            }
            Path resolved = validator.root().resolve(rel).normalize();
            if (!resolved.startsWith(validator.root()) || !validator.allows(resolved)
                || guard.checkFile(rel, resolved).blocked()) {
                continue;
            }
            filtered.add(new TextMatch(rel, item.line(), item.column(), item.matchLength(), item.lineText(),
                item.beforeLines(), item.afterLines()));
            matchedFiles.add(rel);
        }
        // 原生因达到上限截断且 Java 侧过滤丢弃了候选（例如隐藏点目录或敏感文件占满预算）时回退全量扫描，避免漏掉正常目录命中。
        if (raw.get().truncated() && filtered.size() < raw.get().items().size()) {
            return Optional.empty();
        }
        return Optional.of(new FindInFilesResponse(query, filtered.size(), matchedFiles.size(), raw.get().truncated(),
            List.copyOf(filtered)));
    }

    private static boolean isSkippedNativePath(String relPath) {
        String[] parts = relPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (WorkspaceSymbolCache.isSkippedDirectoryName(parts[i])) {
                return true;
            }
        }
        String fileName = parts.length == 0 ? relPath : parts[parts.length - 1];
        return WorkspaceSymbolCache.SKIPPED_FILES.contains(fileName.toLowerCase(Locale.ROOT));
    }

    private static boolean scanFile(String path, String content, Pattern pattern, int globalLimit,
        List<TextMatch> out) {
        List<String> lines = SourceLexHelper.splitLines(content);
        int perFile = 0;
        for (int i = 0; i < lines.size(); i++) {
            String rawLine = lines.get(i);
            if (rawLine.isEmpty()) {
                continue;
            }
            Matcher matcher = pattern.matcher(rawLine);
            while (matcher.find()) {
                if (out.size() >= globalLimit || perFile >= MAX_MATCHES_PER_FILE) {
                    return true;
                }
                int start = matcher.start();
                int len = Math.max(1, matcher.end() - start);
                out.add(new TextMatch(path, i + 1, start + 1, len, Texts.oneLine(rawLine, MAX_LINE_CHARS),
                    sliceLines(lines, i - PREVIEW_RADIUS, i), sliceLines(lines, i + 1, i + 1 + PREVIEW_RADIUS)));
                perFile++;
                if (matcher.end() == start) {
                    break;
                }
            }
        }
        return false;
    }

    private static List<String> sliceLines(List<String> lines, int fromInclusive, int toExclusive) {
        int start = Math.max(0, fromInclusive);
        int end = Math.min(lines.size(), toExclusive);
        if (start >= end) {
            return List.of();
        }
        List<String> out = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            out.add(Texts.oneLine(lines.get(i), MAX_LINE_CHARS));
        }
        return List.copyOf(out);
    }

    private static Pattern compileSearchPattern(String query, boolean caseSensitive, boolean wholeWord, boolean regex) {
        String expr = regex ? query : Pattern.quote(query);
        if (wholeWord) {
            expr = "(?<![A-Za-z0-9_$])(?:" + expr + ")(?![A-Za-z0-9_$])";
        }
        int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        try {
            return Pattern.compile(expr, flags);
        } catch (PatternSyntaxException error) {
            throw new IllegalArgumentException("无效的正则表达式: " + error.getDescription());
        }
    }

    private static Pattern compileGlobFilter(String rawGlob) {
        if (rawGlob == null || rawGlob.isBlank()) {
            return null;
        }
        String trimmed = rawGlob.strip().replace('\\', '/');
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch == '*') {
                if (i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '*') {
                    sb.append(".*");
                    i++;
                } else {
                    sb.append("[^/]*");
                }
            } else if (ch == '?') {
                sb.append("[^/]");
            } else if ("\\.^$+{}[]()|".indexOf(ch) >= 0) {
                sb.append('\\').append(ch);
            } else {
                sb.append(ch);
            }
        }
        return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static boolean matchesPathFilter(String relPath, String fileName, Pattern globPattern) {
        return globPattern.matcher(relPath).find() || globPattern.matcher(fileName).matches();
    }

    private static boolean isMinifiedAsset(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".min.js") || lower.endsWith(".min.css");
    }
}
