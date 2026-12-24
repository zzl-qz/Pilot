package com.pilot.core.tool.file;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;

/**
 * {@link SearchTool} 的原生 Rust ripgrep 核心与外部 {@code rg} 子进程检索引擎
 */
final class SearchToolRipgrepEngine {

    private static final int MAX_RG_OUTPUT_BYTES = 4 * 1024 * 1024; // 外部 rg 单次标准输出捕获上限
    private static final Duration RG_TIMEOUT = Duration.ofSeconds(10); // 外部 rg 超时阈值

    private SearchToolRipgrepEngine() {
    }

    /**
     * 优先使用进程内 Rust ripgrep 核心统计文件命中次数（零子进程开销，不可用或启用 AgentScope 时回退）
     */
    static Optional<Map<String, Integer>> runNativeCounts(PathValidator paths, SearchToolQuery.Request req,
                                                          SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        // 启用子 Agent 作用域隔离时退回 Java 过滤；单文件不符合 glob 直接返回空结果
        if (paths.scope() != null) {
            return Optional.empty();
        }
        Path base = req.getBase();
        boolean isDir = Files.isDirectory(base);
        if (isSingleFileExcludedByGlob(base, isDir, req.getGlob())) {
            return Optional.of(Map.of());
        }

        // 调用原生检索并在 Java 侧二次校验路径白名单与敏感文件守卫
        PilotNativeSearch.FilesSearchSpec spec = new PilotNativeSearch.FilesSearchSpec(
                base, paths.root(), req.nativeRegex(), req.getGlob(), SearchTool.SKIPPED_DIRECTORIES);
        Optional<List<PilotNativeSearch.FileCount>> raw = PilotNativeSearch.searchFiles(spec);
        if (raw.isEmpty()) {
            return Optional.empty();
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (PilotNativeSearch.FileCount entry : raw.get()) {
            if (entry.count() <= 0) {
                continue;
            }
            Path matched = isDir ? base.resolve(entry.path()) : base;
            if (!paths.allows(matched) || isSensitiveFile(paths, sensitiveGuard, matched)) {
                continue;
            }
            counts.merge(paths.display(matched), entry.count(), Integer::sum);
        }
        return Optional.of(counts);
    }

    /**
     * 优先使用进程内 Rust ripgrep 核心检索正文匹配（零子进程开销，不可用或启用 AgentScope 时回退）
     */
    static Optional<List<String>> runNativeContent(PathValidator paths, SearchToolQuery.Request req, int contextLines,
                                                   int limit, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (paths.scope() != null) {
            return Optional.empty();
        }
        Path base = req.getBase();
        boolean isDir = Files.isDirectory(base);
        if (isSingleFileExcludedByGlob(base, isDir, req.getGlob())) {
            return Optional.of(List.of());
        }

        // 多要 1 条（limit + 1）用来准确判断是否发生截断，原生库不可用时返回 empty 走后续兜底
        PilotNativeSearch.ContentSearchSpec spec = new PilotNativeSearch.ContentSearchSpec(
                base, paths.root(), req.nativeRegex(), req.getGlob(),
                contextLines, limit + 1, SearchTool.SKIPPED_DIRECTORIES);
        Optional<PilotNativeSearch.ContentResult> raw = PilotNativeSearch.searchContent(spec);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(collectNativeContentLines(paths, base, isDir, raw.get().lines(), contextLines, limit, sensitiveGuard));
    }

    /**
     * 通过外部 rg 统计各文件匹配次数；不可用或执行失败时返回空 Optional
     */
    static Optional<Map<String, Integer>> runRipgrepCounts(PathValidator paths, SearchToolQuery.Request req,
                                                           SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        // 启动 rg --count 获取“文件路径:命中数”原始行
        List<String> command = new ArrayList<>(
                List.of("rg", "--count", "--no-heading", "--color", "never", "--no-messages", "--with-filename"));
        appendRipgrepFilters(command, req);
        Path base = req.getBase();
        String text = execRipgrep(base, command);
        if (text == null) {
            return Optional.empty();
        }

        // 从右侧最后一个冒号切分（避开 Windows 盘符冒号），逐条复核权限、.git 与敏感守卫
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean isDir = Files.isDirectory(base);
        for (String line : text.lines().toList()) {
            int sep = line.lastIndexOf(':');
            if (sep <= 0 || sep >= line.length() - 1) {
                continue;
            }
            int count;
            try {
                count = Integer.parseInt(line.substring(sep + 1).strip());
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (count <= 0) {
                continue;
            }
            String file = line.substring(0, sep);
            Path matched = isDir ? base.resolve(file) : base;
            if (!paths.allows(matched) || SearchToolQuery.isInsideGitDir(paths.root(), matched)
                    || isSensitiveFile(paths, sensitiveGuard, matched)) {
                continue;
            }
            counts.merge(paths.display(matched), count, Integer::sum);
        }
        return Optional.of(counts);
    }

    /**
     * 通过外部 rg 检索正文匹配；不可用或执行失败时返回空 Optional
     */
    static Optional<List<String>> runRipgrep(PathValidator paths, SearchToolQuery.Request req, int contextLines,
                                             int limit, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        List<String> command = new ArrayList<>(
                List.of("rg", "--line-number", "--no-heading", "--color", "never", "--no-messages", "--with-filename"));
        if (contextLines > 0) {
            command.add("-C");
            command.add(Integer.toString(contextLines));
        }
        appendRipgrepFilters(command, req);
        Path base = req.getBase();
        String text = execRipgrep(base, command);
        if (text == null) {
            return Optional.empty();
        }

        List<String> matches = new ArrayList<>();
        Map<String, Boolean> existingFiles = new HashMap<>();
        boolean isDir = Files.isDirectory(base);
        boolean pendingSeparator = false;

        for (String line : text.lines().toList()) {
            if (contextLines > 0 && "--".equals(line)) {
                pendingSeparator = pendingSeparator || !matches.isEmpty();
                continue;
            }
            SearchTool.ParsedRgLine parsed = parseLine(base, isDir, line, contextLines > 0, existingFiles);
            if (parsed == null) continue;
            Path matched = isDir ? base.resolve(parsed.getFile()) : base;
            // 二次过滤：按子 Agent 视图、.git 边界与敏感凭据守卫收口 rg 输出
            if (!paths.allows(matched) || SearchToolQuery.isInsideGitDir(paths.root(), matched)
                    || isSensitiveFile(paths, sensitiveGuard, matched)) {
                continue;
            }
            if (pendingSeparator && appendSeparatorOverLimit(matches, limit)) break;
            pendingSeparator = false;
            String display = paths.display(matched);
            matches.add(parsed.isContext()
                    ? SearchToolQuery.formatContext(display, parsed.getLineNumber(), parsed.getContent())
                    : SearchToolQuery.formatMatch(display, parsed.getLineNumber(), parsed.getContent()));
            if (matches.size() > limit) break;
        }
        return Optional.of(matches);
    }

    /**
     * 解析 rg 输出行（Windows 盘符感知，避免在盘符冒号处误拆；-C 模式下用文件存在性消除连字符文件名歧义）
     */
    static SearchTool.ParsedRgLine parseLine(Path base, boolean isDir, String line, boolean hasContext,
                                             Map<String, Boolean> existingFiles) {
        int searchFrom = drivePrefixEnd(line);
        if (!hasContext) {
            return parsePlainRipgrepLine(line, searchFrom);
        }

        // 单文件检索时优先按目标文件名精准定位分隔符
        SearchTool.ParsedRgLine matchedSingle = tryParseSingleFileContextLine(base, isDir, line);
        if (matchedSingle != null) return matchedSingle;

        Matcher matcher = SearchToolQuery.RG_LINE_MARKER.matcher(line);
        matcher.region(searchFrom, line.length());
        SearchTool.ParsedRgLine fallbackCandidate = null;
        while (matcher.find()) {
            String file = line.substring(0, matcher.start());
            if (file.isEmpty()) {
                continue;
            }
            boolean context = "-".equals(matcher.group(1));
            SearchTool.ParsedRgLine candidate = new SearchTool.ParsedRgLine(
                    file, matcher.group(2), line.substring(matcher.end()), context);
            if (!isDir || base == null) {
                return candidate;
            }
            boolean exists = existingFiles.computeIfAbsent(file, key -> {
                try {
                    return Files.isRegularFile(base.resolve(key));
                } catch (RuntimeException invalid) {
                    return false;
                }
            });
            if (exists) {
                return candidate;
            }
            if (fallbackCandidate == null && !context) {
                fallbackCandidate = candidate;
            }
        }
        return fallbackCandidate;
    }

    /** 过滤原生库返回的正文行，补齐敏感校验并按需延迟插入块间 "--" 分隔线。 */
    private static List<String> collectNativeContentLines(PathValidator paths, Path base, boolean isDir,
                                                          List<PilotNativeSearch.ContentLine> lines, int contextLines,
                                                          int limit, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        List<String> matches = new ArrayList<>();
        boolean pendingSeparator = false;

        // 被过滤掉的敏感文件若带了段前分隔标记，把分隔状态延后到下一条真实输出行前再补
        for (PilotNativeSearch.ContentLine line : lines) {
            Path matched = isDir ? base.resolve(line.path()) : base;
            if (!paths.allows(matched) || isSensitiveFile(paths, sensitiveGuard, matched)) {
                pendingSeparator = pendingSeparator || (contextLines > 0 && line.separatorBefore() && !matches.isEmpty());
                continue;
            }
            boolean needSeparator = contextLines > 0
                    && (line.separatorBefore() || pendingSeparator)
                    && !matches.isEmpty();
            if (needSeparator && appendSeparatorOverLimit(matches, limit)) break;
            if (needSeparator) pendingSeparator = false;
            String display = paths.display(matched);
            String lineNum = Integer.toString(line.lineNumber());
            matches.add(line.context()
                    ? SearchToolQuery.formatContext(display, lineNum, line.content())
                    : SearchToolQuery.formatMatch(display, lineNum, line.content()));
            if (matches.size() > limit) break;
        }
        return matches;
    }

    private static boolean appendSeparatorOverLimit(List<String> matches, int limit) {
        matches.add("--");
        return matches.size() > limit;
    }

    private static SearchTool.ParsedRgLine tryParseSingleFileContextLine(Path base, boolean isDir, String line) {
        if (isDir || base == null || base.getFileName() == null) return null;
        return parseSingleFileContextLine(line, base.getFileName().toString());
    }

    private static boolean isSingleFileExcludedByGlob(Path base, boolean isDir, String glob) {
        return !isDir && glob != null && !glob.isBlank()
                && !SearchToolQuery.matchesGlobSafe(base.getFileName().toString(), glob);
    }

    private static void appendRipgrepFilters(List<String> command, SearchToolQuery.Request req) {
        if (req.isCaseInsensitive()) {
            command.add("-i");
        }
        if (req.isIncludeIgnored()) {
            command.add("--no-ignore");
            command.add("--hidden");
        }
        Set<String> skippedDirs = req.isIncludeIgnored()
                ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES
                : SearchTool.SKIPPED_DIRECTORIES;
        for (String skipped : skippedDirs) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        if (req.getGlob() != null) {
            command.add("--glob");
            command.add(req.getGlob());
        }
        // 正则可能以 - 开头，必须放在 -- 之后，防止 rg 将其误解析为参数选项
        command.add("--");
        command.add(req.getRegex());
        command.add(Files.isDirectory(req.getBase()) ? "." : req.getBase().getFileName().toString());
    }

    private static String execRipgrep(Path base, List<String> command) {
        try {
            Path directory = Files.isDirectory(base) ? base : base.getParent();
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(
                    new ProcessBuilder(command).directory(directory.toFile()), RG_TIMEOUT, MAX_RG_OUTPUT_BYTES);
            return captured.exitCode() > 1 ? null : captured.output();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | TimeoutException e) {
            return null;
        }
    }

    /** 按已知单文件名切分 rg -C 输出行（形如 name:12:正文 或 name-12-正文），避开文件名自带连字符的歧义。 */
    private static SearchTool.ParsedRgLine parseSingleFileContextLine(String line, String targetName) {
        // 先精确定位目标文件名结尾，再按紧随其后的 ':'（命中）或 '-'（上下文）提取行号
        int namePos = findTargetNameEnd(line, targetName);
        if (namePos <= 0 || line.length() <= namePos + 2) {
            return null;
        }
        char sep = line.charAt(namePos);
        if (sep != ':' && sep != '-') {
            return null;
        }
        int second = line.indexOf(sep, namePos + 1);
        if (second <= namePos + 1) {
            return null;
        }
        String num = line.substring(namePos + 1, second);
        if (!allDigits(num)) {
            return null;
        }
        return new SearchTool.ParsedRgLine(line.substring(0, namePos), num, line.substring(second + 1), sep == '-');
    }

    private static int findTargetNameEnd(String line, String targetName) {
        if (line.startsWith(targetName)) {
            return targetName.length();
        }
        int idx = line.indexOf(targetName);
        while (idx > 0) {
            char prev = line.charAt(idx - 1);
            if (prev == '/' || prev == '\\') {
                return idx + targetName.length();
            }
            idx = line.indexOf(targetName, idx + 1);
        }
        return -1;
    }

    private static int drivePrefixEnd(String line) {
        if (line != null && line.length() >= 3 && Character.isLetter(line.charAt(0)) && line.charAt(1) == ':'
                && (line.charAt(2) == '\\' || line.charAt(2) == '/')) {
            return 2;
        }
        return 0;
    }

    /** 解析无 -C 上下文的普通 rg 输出行（file:line:content），跳过 Windows 盘符冒号和路径里的非数字段。 */
    private static SearchTool.ParsedRgLine parsePlainRipgrepLine(String line, int searchFrom) {
        // 寻找第一对夹着纯数字行号的冒号，把前面当路径、后面当正文
        int first = line.indexOf(':', searchFrom);
        while (first >= 0) {
            int second = line.indexOf(':', first + 1);
            if (second < 0) {
                return null;
            }
            String num = line.substring(first + 1, second);
            if (first > 0 && allDigits(num)) {
                return new SearchTool.ParsedRgLine(line.substring(0, first), num, line.substring(second + 1), false);
            }
            first = line.indexOf(':', first + 1);
        }
        return null;
    }

    private static boolean allDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    static boolean isSensitiveFile(PathValidator paths, SensitiveFileGuard.WorkspaceGuard sensitiveGuard, Path file) {
        if (file == null) {
            return false;
        }
        return sensitiveGuard.checkFile(paths.display(file), file).blocked();
    }
}
