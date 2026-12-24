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
import com.pilot.server.ide.WorkspaceSymbolCache.FileEntry;
import com.pilot.server.ide.WorkspaceSymbolCache.Snapshot;

/**
 * JetBrains IDEA 风格工作区全文代码搜索（Find in Files）：
 * 优先走原生检索桥接，未命中或受预算截断时复用 {@link WorkspaceSymbolCache} 跳过噪音与受保护目录，
 * 支持大小写敏感、全词匹配、正则与路径掩码过滤，并受时间预算与条数上限保护。
 */
final class IdeTextSearch {

    private static final int DEFAULT_LIMIT = 120; // 默认返回命中条数上限
    private static final int MAX_LIMIT = 300; // 单次查询允许的最大命中条数
    private static final int MAX_MATCHES_PER_FILE = 40; // 单文件最多返回的命中条数
    private static final int MAX_SCANNED_FILES = 6_000; // 回退扫描的最大文件数预算
    private static final long TIME_BUDGET_NANOS = 3_000_000_000L; // 回退扫描的最大时间预算（纳秒）
    private static final int MAX_LINE_CHARS = 240; // 预览行最大保留字符数
    private static final int PREVIEW_RADIUS = 2; // 命中行上下预览行数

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

    /** 执行工作区全文代码检索，返回带上下文预览行的命中列表 */
    static FindInFilesResponse search(PathValidator validator, WorkspaceSymbolCache symbolCache, String rawQuery,
        SearchOptions options) {
        String query = Checks.isNotBlank(rawQuery, "搜索词 q 不能为空");
        SearchOptions opts = options == null ? new SearchOptions(false, false, false, null, DEFAULT_LIMIT) : options;
        int effectiveLimit = opts.limit() == null ? DEFAULT_LIMIT : Math.clamp(opts.limit(), 1, MAX_LIMIT);
        Pattern pattern = compileSearchPattern(query, opts.caseSensitive(), opts.wholeWord(), opts.regex());
        Pattern globPattern = compileGlobFilter(opts.fileGlob());

        // 1. 无子作用域限制时优先走原生全文检索
        var nativeHit = tryNativeSearch(validator, query, opts, effectiveLimit);
        if (nativeHit.isPresent()) {
            return nativeHit.get();
        }

        // 2. 回退到基于工作区文件快照的有界 Java 扫描
        // 普通文本可以先看文件里有没有这个词，正则表达式本身未必会原样出现。
        String fastNeedle = !opts.regex() ? (opts.caseSensitive() ? query : query.toLowerCase(Locale.ROOT)) : null;
        Snapshot snapshot = symbolCache.snapshot(validator, false);
        List<TextMatch> matches = new ArrayList<>();
        int matchedFiles = 0;
        int scanned = 0;
        boolean truncated = snapshot.truncated();
        long deadline = System.nanoTime() + TIME_BUDGET_NANOS;

        for (FileEntry entry : snapshot.files()) {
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
            if (missesFastNeedle(content, fastNeedle, opts.caseSensitive())) continue;
            // 同一文件可以命中多处，但文件数只加一次。
            int beforeCount = matches.size();
            boolean fileCapped = scanFile(entry.path(), content, pattern, effectiveLimit, matches);
            if (matches.size() > beforeCount) {
                matchedFiles++;
            }
            truncated |= fileCapped;
        }
        return new FindInFilesResponse(query, matches.size(), matchedFiles, truncated, List.copyOf(matches));
    }

    /** 原生检索返回的路径也要经过工作区和敏感文件检查。 */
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
        // 先过滤不允许返回的文件，再计算能展示多少个匹配和文件。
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
        // 原生达到上限截断且 Java 侧过滤丢弃了候选（例如隐藏点目录或敏感文件占满预算）时回退全量扫描，避免漏掉正常目录命中
        if (raw.get().truncated() && filtered.size() < raw.get().items().size()) {
            return Optional.empty();
        }
        return Optional.of(new FindInFilesResponse(query, filtered.size(), matchedFiles.size(), raw.get().truncated(),
            List.copyOf(filtered)));
    }

    /** 目录按层检查，最后一段是文件名，用单独的文件排除列表。 */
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

    private static boolean missesFastNeedle(String content, String fastNeedle, boolean caseSensitive) {
        if (fastNeedle == null) return false;
        String haystack = caseSensitive ? content : content.toLowerCase(Locale.ROOT);
        return !haystack.contains(fastNeedle);
    }

    /** 记下进入这个文件前已有多少结果，才能单独限制它占用的名额。 */
    private static boolean scanFile(String path, String content, Pattern pattern, int globalLimit,
        List<TextMatch> out) {
        List<String> lines = SourceLexHelper.splitLines(content);
        int fileStart = out.size();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isEmpty()) continue;
            if (scanLine(path, lines, i, pattern, globalLimit, fileStart, out)) return true;
        }
        return false;
    }

    /** 每个命中都带上下文，既限制本文件的数量，也不能超过整个查询的上限。 */
    private static boolean scanLine(String path, List<String> lines, int lineIndex, Pattern pattern, int globalLimit,
        int fileStart, List<TextMatch> out) {
        String rawLine = lines.get(lineIndex);
        Matcher matcher = pattern.matcher(rawLine);
        while (matcher.find()) {
            if (out.size() >= globalLimit || out.size() - fileStart >= MAX_MATCHES_PER_FILE) return true;
            int start = matcher.start();
            int len = Math.max(1, matcher.end() - start);
            out.add(new TextMatch(path, lineIndex + 1, start + 1, len, Texts.oneLine(rawLine, MAX_LINE_CHARS),
                sliceLines(lines, lineIndex - PREVIEW_RADIUS, lineIndex),
                sliceLines(lines, lineIndex + 1, lineIndex + 1 + PREVIEW_RADIUS)));
            // 只匹配位置的正则可能一次也没吃掉字符，这种结果每行留一个就够了。
            if (matcher.end() == start) break;
        }
        return false;
    }

    /** 在文件首尾只截取实际存在的几行，避免预览越界。 */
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

    /** 普通搜索里的点号和括号要按原文找，整词匹配还要把下划线和美元符当成名字的一部分。 */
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

    /** 把文件过滤条件换成匹配规则，目录分隔符统一用斜杠。 */
    private static Pattern compileGlobFilter(String rawGlob) {
        if (rawGlob == null || rawGlob.isBlank()) {
            return null;
        }
        String trimmed = rawGlob.strip().replace('\\', '/');
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            // 两个星号能跨过目录，单个星号和问号都只能在当前这一段里匹配。
            if (ch == '*' && i + 1 < trimmed.length() && trimmed.charAt(i + 1) == '*') {
                sb.append(".*");
                i++;
            } else if (ch == '*') {
                sb.append("[^/]*");
            } else if (ch == '?') {
                sb.append("[^/]");
            } else if ("\\.^$+{}[]()|".indexOf(ch) >= 0) {
                // 用户按文件名输入的点号等字符不能变成正则语法。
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
