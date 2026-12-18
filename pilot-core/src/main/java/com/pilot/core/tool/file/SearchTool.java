package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.ToolNames;
import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 在工作区内按正则搜索文本，支持正文命中、仅文件分布（{@code files_only}）和前后上下文行（{@code context_lines}）。
 * 跳过构建产物、依赖目录与二进制文件，结果数量有上限。
 */
@ToolMeta(name = ToolNames.SEARCH_TEXT, parallelSafe = true)
public final class SearchTool extends BoundTool.ParallelReadOnly<SearchTool.Args> {
    public record Args(@Param(desc = "正则表达式（若含未转义代码符号导致正则非法会自动回退为字面量搜索）；先精确定位符号再用宽松模式") String pattern,
        @Param(desc = "工作区内的相对路径，省略表示根目录", required = false) String path,
        @Param(desc = "文件 glob，例如 *.java", required = false) String glob,
        @Param(desc = "为 true 时仅返回命中文件路径与匹配次数，适合宽搜摸清分布；会忽略 context_lines", required = false) Boolean files_only,
        @Param(desc = "每处命中前后附带的上文行数（0–5），常用于直接看清调用片段、省去二次 read_file", required = false, min = 0) Integer context_lines,
        @Param(desc = "为 true 时按纯字面量精确搜索（自动转义正则元字符），适合搜含括号/花括号的代码片段", required = false) Boolean fixed_strings,
        @Param(desc = "为 true 时包含 .gitignore 忽略项及 dist/target/build/node_modules 等构建依赖目录（仍始终跳过 .git 并执行敏感文件守卫），默认 false",
            required = false) Boolean include_ignored) {
        public Args(String pattern, String path, String glob, Boolean filesOnly, Integer contextLines) {
            this(pattern, path, glob, filesOnly, contextLines, null, null);
        }

        public Args(String pattern, String path, String glob, Boolean filesOnly, Integer contextLines,
            Boolean fixedStrings) {
            this(pattern, path, glob, filesOnly, contextLines, fixedStrings, null);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(SearchTool.class);
    private static final int MAX_MATCHES = 200;
    private static final int MAX_CONTEXT_LINES = 5;
    private static final int MAX_CONTEXT_OUTPUT_LINES = 300;
    /** 正文检索单次返回总字符上限（严格低于 ToolOutputPresenter 8,000 字符通用定型线），保留省略分布摘要、避免盲目首尾掏空。 */
    static final int MAX_CONTENT_CHARS = 7_200;
    private static final int MAX_OMITTED_FILES_SUMMARY = 8;
    private static final long MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_RG_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_LINE_CHARS = 300;
    /** 兜底扫描的时间预算：到点就交出手上已有的匹配，别把整轮对话吊死。 */
    private static final int FALLBACK_BUDGET_SECONDS = 8;
    /** 没有 rg 时最多看这么多个文件。依赖目录不进入，避免把 node_modules 整棵读一遍。 */
    private static final int FALLBACK_MAX_FILES = 4_000;
    private static final Pattern RG_LINE_MARKER = Pattern.compile("([:-])(\\d+)\\1");
    /** 即使显式开启 include_ignored 也必须始终跳过的版本库内部目录，避免泄露 .git 对象与配置。 */
    public static final Set<String> ALWAYS_SKIPPED_DIRECTORIES = Set.of(".git");
    public static final Set<String> SKIPPED_DIRECTORIES =
        Set.of(".git", ".idea", ".gradle", ".pilot", ".next", ".nuxt", ".turbo", ".cache", ".venv", "venv", "coverage",
            "__pycache__", "target", "build", "node_modules", "out", "dist");

    private final PathValidator paths;
    private final boolean allowRipgrep;
    private final ReadGuard reads;

    public SearchTool(PathValidator paths) {
        this(paths, true, null);
    }

    public SearchTool(PathValidator paths, ReadGuard reads) {
        this(paths, true, reads);
    }

    /** 包级构造：测试可关闭 rg，强制验证无 rg 环境下的 Java 兜底路径。 */
    SearchTool(PathValidator paths, boolean allowRipgrep) {
        this(paths, allowRipgrep, null);
    }

    SearchTool(PathValidator paths, boolean allowRipgrep, ReadGuard reads) {
        super(Args.class);
        this.paths = paths;
        this.allowRipgrep = allowRipgrep;
        this.reads = reads;
    }

    @Override
    public String execute(Args args) {
        String patternText = args == null ? null : args.pattern();
        if (patternText == null) {
            return "ERROR: 缺少参数 pattern";
        }
        boolean fixedStrings = args != null && Boolean.TRUE.equals(args.fixed_strings());
        String effectiveRegex = fixedStrings ? escapeRegexLiteral(patternText) : patternText;
        boolean literalFallback = false;
        Pattern pattern;
        try {
            pattern = Pattern.compile(effectiveRegex);
        } catch (PatternSyntaxException e) {
            effectiveRegex = escapeRegexLiteral(patternText);
            pattern = Pattern.compile(effectiveRegex);
            literalFallback = true;
        }
        boolean filesOnly = args != null && Boolean.TRUE.equals(args.files_only());
        int contextLines = filesOnly ? 0
            : Math.min(args == null || args.context_lines() == null ? 0 : args.context_lines(), MAX_CONTEXT_LINES);

        String rawPath = args == null ? null : args.path();
        Path base;
        try {
            base = paths.resolve(rawPath == null ? "." : rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (!Files.exists(base)) {
            String target = rawPath == null ? "." : rawPath;
            return "ERROR: 路径不存在: " + target + WorkspacePathSuggester.formatHint(paths, target, false);
        }

        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        if (isInsideGitDir(paths.root(), base)) {
            return "未找到匹配项: " + patternText;
        }
        if (Files.isRegularFile(base)) {
            if (sensitiveGuard.checkFile(rawPath, base).blocked()) {
                return "未找到匹配项: " + patternText;
            }
        } else if (Files.isDirectory(base) && !base.equals(paths.root())
            && sensitiveGuard.checkDirectory(rawPath, base).blocked()) {
            return "未找到匹配项: " + patternText;
        }

        String glob = args == null ? null : args.glob();
        boolean includeIgnored = args != null && Boolean.TRUE.equals(args.include_ignored());
        String result =
            filesOnly ? executeFilesOnly(base, effectiveRegex, patternText, pattern, glob, includeIgnored, sensitiveGuard)
                : executeContent(base, effectiveRegex, patternText, pattern, glob, contextLines, includeIgnored,
                    sensitiveGuard);
        return literalFallback ? "(注：查询含非法正则语法，已自动按字面量搜索)\n" + result : result;
    }

    /** 检查目标路径是否位于 .git 等强制跳过目录内部（无论是否开启 include_ignored 均禁止进入）。 */
    static boolean isInsideGitDir(Path root, Path target) {
        if (target == null) {
            return false;
        }
        Path normalizedTarget = target.toAbsolutePath().normalize();
        Path normalizedRoot = root == null ? null : root.toAbsolutePath().normalize();
        Path relative = normalizedRoot != null && normalizedTarget.startsWith(normalizedRoot)
            ? normalizedRoot.relativize(normalizedTarget) : normalizedTarget;
        for (Path segment : relative) {
            if (ALWAYS_SKIPPED_DIRECTORIES.contains(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    /** 将任意字符串转义为同时兼容 Java Pattern、ripgrep 与 Rust regex 的精确字面量正则。 */
    static String escapeRegexLiteral(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ("\\.^$|?*+()[]{}".indexOf(c) >= 0) {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    private String executeFilesOnly(Path base, String regex, String displayPattern, Pattern pattern, String glob,
        boolean includeIgnored, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Optional<Map<String, Integer>> nativeCounts =
            allowRipgrep && !includeIgnored ? runNativeCounts(base, regex, glob, sensitiveGuard) : Optional.empty();
        Optional<Map<String, Integer>> ripgrep = nativeCounts.isPresent() ? nativeCounts
            : (allowRipgrep ? runRipgrepCounts(base, regex, glob, includeIgnored, sensitiveGuard) : Optional.empty());
        WalkStatus fallbackStatus = WalkStatus.COMPLETE;
        Map<String, Integer> counts;
        if (ripgrep.isPresent()) {
            counts = ripgrep.get();
        } else {
            FallbackCountsResult fallback = fallbackCounts(base, pattern, glob, includeIgnored, sensitiveGuard);
            counts = fallback.counts();
            fallbackStatus = fallback.status();
        }
        if (counts.isEmpty()) {
            return fallbackStatus.incomplete() ? "未找到匹配项: " + displayPattern + "\n… " + fallbackStatus.notice()
                : "未找到匹配项: " + displayPattern;
        }
        List<Map.Entry<String, Integer>> sorted =
            counts.entrySet().stream().sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                .reversed().thenComparing(Map.Entry::getKey)).toList();
        boolean truncated = sorted.size() > MAX_MATCHES;
        List<Map.Entry<String, Integer>> shown = truncated ? sorted.subList(0, MAX_MATCHES) : sorted;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < shown.size(); i++) {
            if (i > 0) {
                out.append('\n');
            }
            Map.Entry<String, Integer> entry = shown.get(i);
            out.append(entry.getKey()).append(" (").append(entry.getValue()).append(" 处匹配)");
        }
        if (truncated) {
            out.append("\n… 结果已截断（共 ").append(sorted.size()).append(" 个文件，仅显示前 ").append(MAX_MATCHES).append(" 个）");
        }
        if (fallbackStatus.incomplete()) {
            out.append("\n… ").append(fallbackStatus.notice());
        }
        return out.toString();
    }

    private String executeContent(Path base, String regex, String displayPattern, Pattern pattern, String glob,
        int contextLines, boolean includeIgnored, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        int limit = contextLines > 0 ? MAX_CONTEXT_OUTPUT_LINES : MAX_MATCHES;
        Optional<List<String>> nativeMatches = allowRipgrep && !includeIgnored
            ? runNativeContent(base, regex, glob, contextLines, limit, sensitiveGuard) : Optional.empty();
        Optional<List<String>> ripgrep = nativeMatches.isPresent() ? nativeMatches
            : (allowRipgrep ? runRipgrep(base, regex, glob, contextLines, limit, includeIgnored, sensitiveGuard)
                : Optional.empty());
        WalkStatus fallbackStatus = WalkStatus.COMPLETE;
        List<String> matches;
        if (ripgrep.isPresent()) {
            matches = ripgrep.get();
        } else {
            FallbackMatchesResult fallback =
                fallback(base, pattern, glob, contextLines, limit, includeIgnored, sensitiveGuard);
            matches = fallback.matches();
            fallbackStatus = fallback.status();
        }
        boolean truncated = matches.size() > limit;
        if (truncated) {
            matches = new ArrayList<>(matches.subList(0, limit));
            while (!matches.isEmpty() && "--".equals(matches.getLast())) {
                matches.removeLast();
            }
        }
        if (matches.isEmpty()) {
            return fallbackStatus.incomplete() ? "未找到匹配项: " + displayPattern + "\n… " + fallbackStatus.notice()
                : "未找到匹配项: " + displayPattern;
        }
        StringBuilder body = new StringBuilder();
        List<String> shownMatches = new ArrayList<>(matches.size());
        int omittedLines = 0;
        Map<String, Integer> omittedByFile = new LinkedHashMap<>();
        boolean charCapped = false;
        for (String line : matches) {
            int extra = (body.isEmpty() ? 0 : 1) + line.length();
            if (!shownMatches.isEmpty() && body.length() + extra > MAX_CONTENT_CHARS) {
                charCapped = true;
                omittedLines++;
                recordOmittedFile(line, omittedByFile);
                continue;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(line);
            shownMatches.add(line);
        }
        observeMatchedFiles(shownMatches);
        if (charCapped) {
            body.append("\n… 结果已按 ").append(MAX_CONTENT_CHARS).append(" 字符上限截断（已展示 ").append(shownMatches.size())
                .append(" 行，省略后 ").append(omittedLines).append(" 行");
            if (truncated) {
                body.append("，原始命中还超过 ").append(limit).append(" 行上限");
            }
            String distribution = formatOmittedDistribution(omittedByFile);
            if (!distribution.isEmpty()) {
                body.append("；其余主要分布：").append(distribution);
            }
            body.append("），请收窄 path / glob 或改用 files_only=true");
        } else if (truncated) {
            body.append("\n… 结果已截断（上限 ").append(limit).append(" 行）");
        }
        if (fallbackStatus.incomplete()) {
            body.append("\n… ").append(fallbackStatus.notice());
        }
        return body.toString();
    }

    private static void recordOmittedFile(String line, Map<String, Integer> omittedByFile) {
        if ("--".equals(line)) {
            return;
        }
        Matcher marker = RG_LINE_MARKER.matcher(line);
        if (marker.find() && marker.start() > 0) {
            omittedByFile.merge(line.substring(0, marker.start()), 1, Integer::sum);
        }
    }

    private static String formatOmittedDistribution(Map<String, Integer> omittedByFile) {
        if (omittedByFile.isEmpty()) {
            return "";
        }
        List<Map.Entry<String, Integer>> top = omittedByFile.entrySet().stream()
            .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                .thenComparing(Map.Entry::getKey))
            .limit(MAX_OMITTED_FILES_SUMMARY).toList();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < top.size(); i++) {
            if (i > 0) {
                out.append("、");
            }
            out.append(top.get(i).getKey()).append(" (").append(top.get(i).getValue()).append(")");
        }
        if (omittedByFile.size() > MAX_OMITTED_FILES_SUMMARY) {
            out.append(" 等 ").append(omittedByFile.size()).append(" 个文件");
        }
        return out.toString();
    }

    /** 将正文检索命中的文件登记为「片段已观察」，让多文件重构可直接 search_text -> apply_patch 而不削弱 write_file 整文件保护。 */
    private void observeMatchedFiles(List<String> matches) {
        if (reads == null || matches == null || matches.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (String line : matches) {
            if ("--".equals(line)) {
                continue;
            }
            Matcher marker = RG_LINE_MARKER.matcher(line);
            if (!marker.find() || marker.start() <= 0) {
                continue;
            }
            String rel = line.substring(0, marker.start());
            if (!seen.add(rel)) {
                continue;
            }
            try {
                Path file = paths.resolve(rel);
                if (Files.isRegularFile(file)) {
                    reads.observedSnippet(file);
                }
            } catch (RuntimeException e) {
                LOG.debug("跳过非路径匹配行 {}: {}", rel, e.getMessage());
            }
        }
    }

    /** 优先使用进程内 Rust ripgrep 核心统计文件命中次数（零子进程开销，原生库不可用或启用 AgentScope 时回退）。 */
    private Optional<Map<String, Integer>> runNativeCounts(Path base, String regex, String glob,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (paths.scope() != null) {
            return Optional.empty();
        }
        boolean isDir = Files.isDirectory(base);
        if (!isDir && glob != null && !glob.isBlank() && !matchesGlobSafe(base.getFileName().toString(), glob)) {
            return Optional.of(Map.of());
        }
        var spec = new PilotNativeSearch.FilesSearchSpec(base, paths.root(), regex, glob, SKIPPED_DIRECTORIES);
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
            if (!paths.allows(matched) || isSensitiveFile(sensitiveGuard, matched)) {
                continue;
            }
            counts.merge(paths.display(matched), entry.count(), Integer::sum);
        }
        return Optional.of(counts);
    }

    /** 优先使用进程内 Rust ripgrep 核心检索正文匹配（零子进程开销，原生库不可用或启用 AgentScope 时回退）。 */
    private Optional<List<String>> runNativeContent(Path base, String regex, String glob, int contextLines, int limit,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (paths.scope() != null) {
            return Optional.empty();
        }
        boolean isDir = Files.isDirectory(base);
        if (!isDir && glob != null && !glob.isBlank() && !matchesGlobSafe(base.getFileName().toString(), glob)) {
            return Optional.of(List.of());
        }
        var spec = new PilotNativeSearch.ContentSearchSpec(base, paths.root(), regex, glob, contextLines, limit + 1,
            SKIPPED_DIRECTORIES);
        Optional<PilotNativeSearch.ContentResult> raw = PilotNativeSearch.searchContent(spec);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        ArrayList<String> matches = new ArrayList<>();
        boolean pendingSeparator = false;
        for (PilotNativeSearch.ContentLine line : raw.get().lines()) {
            Path matched = isDir ? base.resolve(line.path()) : base;
            if (!paths.allows(matched) || isSensitiveFile(sensitiveGuard, matched)) {
                if (contextLines > 0 && line.separatorBefore() && !matches.isEmpty()) {
                    pendingSeparator = true;
                }
                continue;
            }
            if (contextLines > 0 && (line.separatorBefore() || pendingSeparator) && !matches.isEmpty()) {
                matches.add("--");
                pendingSeparator = false;
                if (matches.size() > limit) {
                    break;
                }
            }
            String display = paths.display(matched);
            String lineNum = Integer.toString(line.lineNumber());
            matches.add(line.context() ? formatContext(display, lineNum, line.content())
                : formatMatch(display, lineNum, line.content()));
            if (matches.size() > limit) {
                break;
            }
        }
        return Optional.of(matches);
    }

    private static boolean matchesGlobSafe(String fileName, String glob) {
        return compileGlobSafe(glob.replace('\\', '/')).matcher(fileName).matches();
    }

    /** rg 不可用或执行失败时返回空 Optional，由调用方回退到 Java 遍历。 */
    private Optional<Map<String, Integer>> runRipgrepCounts(Path base, String regex, String glob,
        boolean includeIgnored, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        ArrayList<String> command = new ArrayList<>(
            List.of("rg", "--count", "--no-heading", "--color", "never", "--no-messages", "--with-filename"));
        appendRipgrepFilters(command, glob, regex, base, includeIgnored);
        String text = execRipgrep(base, command);
        if (text == null) {
            return Optional.empty();
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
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
            Path matched = Files.isDirectory(base) ? base.resolve(file) : base;
            if (!paths.allows(matched) || isInsideGitDir(paths.root(), matched)
                || isSensitiveFile(sensitiveGuard, matched)) {
                continue;
            }
            counts.merge(paths.display(matched), count, Integer::sum);
        }
        return Optional.of(counts);
    }

    /** rg 不可用或执行失败时返回空 Optional，由调用方回退到 Java 遍历。 */
    private Optional<List<String>> runRipgrep(Path base, String regex, String glob, int contextLines, int limit,
        boolean includeIgnored, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        ArrayList<String> command = new ArrayList<>(
            List.of("rg", "--line-number", "--no-heading", "--color", "never", "--no-messages", "--with-filename"));
        if (contextLines > 0) {
            command.add("-C");
            command.add(Integer.toString(contextLines));
        }
        appendRipgrepFilters(command, glob, regex, base, includeIgnored);
        String text = execRipgrep(base, command);
        if (text == null) {
            return Optional.empty();
        }
        ArrayList<String> matches = new ArrayList<>();
        Map<String, Boolean> existingFiles = new HashMap<>();
        boolean isDir = Files.isDirectory(base);
        boolean pendingSeparator = false;
        for (String line : text.lines().toList()) {
            if (contextLines > 0 && "--".equals(line)) {
                if (!matches.isEmpty()) {
                    pendingSeparator = true;
                }
                continue;
            }
            ParsedRgLine parsed = parseRipgrepLine(base, isDir, line, contextLines > 0, existingFiles);
            if (parsed == null) {
                continue;
            }
            Path matched = isDir ? base.resolve(parsed.file()) : base;
            // 命中结果也要按子 Agent 视图、.git 边界与敏感凭据守卫（含 .pilotignore）过滤：rg 会搜遍整棵树
            if (!paths.allows(matched) || isInsideGitDir(paths.root(), matched)
                || isSensitiveFile(sensitiveGuard, matched)) {
                continue;
            }
            if (pendingSeparator) {
                matches.add("--");
                pendingSeparator = false;
                if (matches.size() > limit) {
                    break;
                }
            }
            String display = paths.display(matched);
            matches.add(parsed.context() ? formatContext(display, parsed.lineNumber(), parsed.content())
                : formatMatch(display, parsed.lineNumber(), parsed.content()));
            if (matches.size() > limit) {
                break;
            }
        }
        return Optional.of(matches);
    }

    private static void appendRipgrepFilters(List<String> command, String glob, String regex, Path base,
        boolean includeIgnored) {
        if (includeIgnored) {
            command.add("--no-ignore");
            command.add("--hidden");
        }
        Set<String> skippedDirs = includeIgnored ? ALWAYS_SKIPPED_DIRECTORIES : SKIPPED_DIRECTORIES;
        for (String skipped : skippedDirs) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        if (glob != null) {
            command.add("--glob");
            command.add(glob);
        }
        // 正则可能以 - 开头，必须放在 -- 后面，否则 rg 会把它当成自己的参数
        command.add("--");
        command.add(regex);
        command.add(Files.isDirectory(base) ? "." : base.getFileName().toString());
    }

    private String execRipgrep(Path base, List<String> command) {
        try {
            Path directory = Files.isDirectory(base) ? base : base.getParent();
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(
                new ProcessBuilder(command).directory(directory.toFile()), Duration.ofSeconds(10), MAX_RG_OUTPUT_BYTES);
            return captured.exitCode() > 1 ? null : captured.output();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | TimeoutException e) {
            return null;
        }
    }

    /**
     * 解析 rg 输出行。启用 {@code -C} 时命中行用 {@code :}、上下文行用 {@code -}；
     * 含日期或连字符的文件名（如 {@code 2026-11-20.md}）通过存在性校验消除歧义。
     */
    private static ParsedRgLine parseRipgrepLine(Path base, boolean isDir, String line, boolean hasContext,
        Map<String, Boolean> existingFiles) {
        if (!hasContext) {
            int first = line.indexOf(':');
            int second = first < 0 ? -1 : line.indexOf(':', first + 1);
            if (second < 0) {
                return null;
            }
            return new ParsedRgLine(line.substring(0, first), line.substring(first + 1, second),
                line.substring(second + 1), false);
        }
        if (!isDir) {
            String targetName = base.getFileName().toString();
            if (line.startsWith(targetName) && line.length() > targetName.length() + 2) {
                char sep = line.charAt(targetName.length());
                if (sep == ':' || sep == '-') {
                    int second = line.indexOf(sep, targetName.length() + 1);
                    if (second > targetName.length() + 1) {
                        String num = line.substring(targetName.length() + 1, second);
                        if (allDigits(num)) {
                            return new ParsedRgLine(targetName, num, line.substring(second + 1), sep == '-');
                        }
                    }
                }
            }
        }
        Matcher matcher = RG_LINE_MARKER.matcher(line);
        ParsedRgLine fallbackCandidate = null;
        while (matcher.find()) {
            String file = line.substring(0, matcher.start());
            if (file.isEmpty()) {
                continue;
            }
            boolean context = "-".equals(matcher.group(1));
            ParsedRgLine candidate = new ParsedRgLine(file, matcher.group(2), line.substring(matcher.end()), context);
            if (!isDir) {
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

    private FallbackCountsResult fallbackCounts(Path base, Pattern pattern, String glob, boolean includeIgnored,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        WalkStatus status = walkFiles(base, glob, includeIgnored, sensitiveGuard, file -> {
            int count = countFileMatches(file, pattern);
            if (count > 0) {
                counts.put(paths.display(file), count);
            }
            return false;
        });
        return new FallbackCountsResult(counts, status);
    }

    /**
     * rg 不可用（或超时）时的兜底扫描。边遍历边匹配，到时间或文件预算即返回已有结果并附截断提示。
     */
    private FallbackMatchesResult fallback(Path base, Pattern pattern, String glob, int contextLines, int limit,
        boolean includeIgnored, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        ArrayList<String> matches = new ArrayList<>();
        WalkStatus status = walkFiles(base, glob, includeIgnored, sensitiveGuard,
            file -> matches.size() > limit || searchFile(file, pattern, contextLines, limit, matches));
        return new FallbackMatchesResult(matches, status);
    }

    /** 遍历匹配 {@code glob} 与白名单的普通文件；{@code stopAfter} 返回 {@code true} 时立即终止遍历。 */
    private WalkStatus walkFiles(Path base, String glob, boolean includeIgnored,
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard, Predicate<Path> stopAfter) {
        Pattern compiledGlob = glob == null ? null : compileGlobSafe(glob);
        boolean basenameOnly = glob != null && !glob.replace('\\', '/').contains("/");
        if (Files.isRegularFile(base)) {
            if (!isInsideGitDir(paths.root(), base) && !isSensitiveFile(sensitiveGuard, base)
                && (compiledGlob == null || compiledGlob.matcher(base.getFileName().toString()).matches())) {
                stopAfter.test(base);
            }
            return WalkStatus.COMPLETE;
        }
        Set<String> skippedDirs = includeIgnored ? ALWAYS_SKIPPED_DIRECTORIES : SKIPPED_DIRECTORIES;
        IgnoreRules ignoreRules = includeIgnored ? IgnoreRules.EMPTY : IgnoreRules.load(paths.root());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FALLBACK_BUDGET_SECONDS);
        int[] seen = {0};
        boolean[] timedOut = {false};
        boolean[] capped = {false};
        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    if (System.nanoTime() > deadline) {
                        timedOut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (seen[0] > FALLBACK_MAX_FILES) {
                        capped[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!dir.equals(base)
                        && (skippedDirs.contains(dir.getFileName().toString()) || !paths.allowsDirectory(dir)
                            || sensitiveGuard.isDirectoryBlocked(dir) || ignoreRules.isIgnored(dir, true))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (System.nanoTime() > deadline) {
                        timedOut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (seen[0]++ > FALLBACK_MAX_FILES) {
                        capped[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isSymbolicLink() || !paths.allows(file) || isSensitiveFile(sensitiveGuard, file)
                        || ignoreRules.isIgnored(file, false)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (compiledGlob != null) {
                        String candidate = basenameOnly ? file.getFileName().toString()
                            : base.relativize(file).toString().replace('\\', '/');
                        if (!compiledGlob.matcher(candidate).matches()) {
                            return FileVisitResult.CONTINUE;
                        }
                    }
                    return stopAfter.test(file) ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exception) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // 保留已扫描到的匹配结果
        }
        if (timedOut[0]) {
            return new WalkStatus(true, "兜底扫描已超时（" + FALLBACK_BUDGET_SECONDS + " 秒），结果可能不完整，请缩小 path 或 glob");
        }
        if (capped[0]) {
            return new WalkStatus(true, "兜底扫描已达文件数上限（" + FALLBACK_MAX_FILES + " 个文件），结果可能不完整，请缩小 path 或 glob");
        }
        return WalkStatus.COMPLETE;
    }

    static boolean matchesGlob(String path, String glob) {
        String normalizedPath = path.replace('\\', '/');
        String normalizedGlob = glob.replace('\\', '/');
        if (!normalizedGlob.contains("/")) {
            int slash = normalizedPath.lastIndexOf('/');
            normalizedPath = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        }
        return compileGlob(normalizedGlob).matcher(normalizedPath).matches();
    }

    private static Pattern compileGlobSafe(String glob) {
        try {
            return compileGlob(glob);
        } catch (IllegalArgumentException ignored) {
            return Pattern.compile("^" + Pattern.quote(glob) + "$");
        }
    }

    /** 跨平台 glob 编译：支持零层或多层递归通配符（双星号斜杠）、单层星号、问号、花括号分组与字符类。 */
    static Pattern compileGlob(String glob) {
        String normalized = glob == null ? "" : glob.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        StringBuilder regex = new StringBuilder("^");
        int braceDepth = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (ch == '*') {
                if (i + 1 < normalized.length() && normalized.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < normalized.length() && normalized.charAt(i + 1) == '/') {
                        i++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (ch == '?') {
                regex.append("[^/]");
            } else if (ch == '{') {
                braceDepth++;
                regex.append("(?:");
            } else if (ch == '}') {
                Checks.isTrue(braceDepth != 0, () -> new IllegalArgumentException("未匹配的 '}'"));
                braceDepth--;
                regex.append(')');
            } else if (ch == ',' && braceDepth > 0) {
                regex.append('|');
            } else if (ch == '[') {
                int close = normalized.indexOf(']', i + 1);
                Checks.isTrue(close >= 0, () -> new IllegalArgumentException("未闭合的字符类 '['"));
                String content = normalized.substring(i + 1, close);
                regex.append('[');
                if (content.startsWith("!") || content.startsWith("^")) {
                    regex.append('^');
                    content = content.substring(1);
                }
                regex.append(content.replace("\\", "\\\\"));
                regex.append(']');
                i = close;
            } else if (ch == '/' && i + 3 == normalized.length() && normalized.endsWith("/**")) {
                regex.append("(?:/.*)?");
                i += 2;
            } else {
                regex.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        Checks.isTrue(braceDepth == 0, () -> new IllegalArgumentException("未闭合的 '{'"));
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    /** 轻量级 {@code .gitignore}/{@code .ignore} 规则匹配器（供 {@link GlobFilesTool} 与无 rg 兜底扫描复用）。 */
    static final class IgnoreRules {
        static final IgnoreRules EMPTY = new IgnoreRules(null, List.of());

        private record Rule(boolean negated, boolean dirOnly, boolean anchored, Pattern pattern) {
            boolean matches(String relativePath, String basename, boolean directory) {
                if (dirOnly && !directory) {
                    return false;
                }
                if (anchored) {
                    return pattern.matcher(relativePath).matches();
                }
                return pattern.matcher(basename).matches() || pattern.matcher(relativePath).matches();
            }
        }

        private final Path root;
        private final List<Rule> rules;

        private IgnoreRules(Path root, List<Rule> rules) {
            this.root = root;
            this.rules = rules;
        }

        static IgnoreRules load(Path root) {
            if (root == null || !Files.isDirectory(root)) {
                return EMPTY;
            }
            List<Rule> parsed = new ArrayList<>();
            for (String fileName : List.of(".gitignore", ".ignore")) {
                Path file = root.resolve(fileName);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                try {
                    if (Files.size(file) > 256 * 1024) {
                        continue;
                    }
                    String text = EditableText.decode(Files.readAllBytes(file)).text();
                    for (String rawLine : text.lines().toList()) {
                        Rule rule = parseLine(rawLine);
                        if (rule != null) {
                            parsed.add(rule);
                        }
                    }
                } catch (IOException ignored) {
                    // 忽略不可读的 ignore 文件
                }
            }
            return parsed.isEmpty() ? EMPTY : new IgnoreRules(root.toAbsolutePath().normalize(), List.copyOf(parsed));
        }

        private static Rule parseLine(String rawLine) {
            if (rawLine == null) {
                return null;
            }
            String line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                return null;
            }
            boolean negated = false;
            if (line.startsWith("!")) {
                negated = true;
                line = line.substring(1).strip();
            }
            if (line.isEmpty()) {
                return null;
            }
            boolean dirOnly = line.endsWith("/");
            if (dirOnly) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                return null;
            }
            boolean anchored = line.startsWith("/") || line.contains("/");
            if (line.startsWith("/")) {
                line = line.substring(1);
            }
            try {
                return new Rule(negated, dirOnly, anchored, compileGlob(line));
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        boolean isIgnored(Path candidate, boolean directory) {
            if (root == null || rules.isEmpty() || candidate == null) {
                return false;
            }
            Path normalized = candidate.toAbsolutePath().normalize();
            if (!normalized.startsWith(root) || normalized.equals(root)) {
                return false;
            }
            String relative = root.relativize(normalized).toString().replace('\\', '/');
            String basename = normalized.getFileName().toString();
            boolean ignored = false;
            for (Rule rule : rules) {
                if (rule.matches(relative, basename, directory)) {
                    ignored = !rule.negated();
                }
            }
            return ignored;
        }
    }

    private static String[] readTextLines(Path file) {
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (EditableText.isBinary(bytes)) {
                return null;
            }
            return EditableText.decode(bytes).text().split("\\R", -1);
        } catch (IOException ignored) {
            return null;
        }
    }

    private int countFileMatches(Path file, Pattern pattern) {
        String[] lines = readTextLines(file);
        if (lines == null) {
            return 0;
        }
        int count = 0;
        for (String line : lines) {
            if (pattern.matcher(line).find()) {
                count++;
            }
        }
        return count;
    }

    /** @return 是否因达到上限而提前结束 */
    private boolean searchFile(Path file, Pattern pattern, int contextLines, int limit, List<String> matches) {
        String[] lines = readTextLines(file);
        if (lines == null) {
            return false;
        }
        String display = paths.display(file);
        if (contextLines <= 0) {
            for (int i = 0; i < lines.length; i++) {
                if (pattern.matcher(lines[i]).find()) {
                    matches.add(formatMatch(display, Integer.toString(i + 1), lines[i]));
                    if (matches.size() > limit) {
                        return true;
                    }
                }
            }
            return false;
        }
        List<Integer> hits = new ArrayList<>();
        Set<Integer> hitSet = new HashSet<>();
        for (int i = 0; i < lines.length; i++) {
            if (pattern.matcher(lines[i]).find()) {
                hits.add(i);
                hitSet.add(i);
            }
        }
        if (hits.isEmpty()) {
            return false;
        }
        List<int[]> blocks = new ArrayList<>();
        for (int hit : hits) {
            int lo = Math.max(0, hit - contextLines);
            int hi = Math.min(lines.length - 1, hit + contextLines);
            if (!blocks.isEmpty() && lo <= blocks.getLast()[1] + 1) {
                blocks.getLast()[1] = Math.max(blocks.getLast()[1], hi);
            } else {
                blocks.add(new int[] {lo, hi});
            }
        }
        for (int[] block : blocks) {
            if (!matches.isEmpty()) {
                matches.add("--");
                if (matches.size() > limit) {
                    return true;
                }
            }
            for (int idx = block[0]; idx <= block[1]; idx++) {
                String num = Integer.toString(idx + 1);
                matches.add(hitSet.contains(idx) ? formatMatch(display, num, lines[idx])
                    : formatContext(display, num, lines[idx]));
                if (matches.size() > limit) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String formatMatch(String file, String line, String text) {
        return file + ":" + line + ": " + compactLine(text);
    }

    private static String formatContext(String file, String line, String text) {
        return file + "-" + line + "- " + compactLine(text);
    }

    private static String compactLine(String text) {
        String compact = text.strip();
        if (compact.length() > MAX_LINE_CHARS) {
            return compact.substring(0, MAX_LINE_CHARS) + "…";
        }
        return compact;
    }

    private boolean isSensitiveFile(SensitiveFileGuard.WorkspaceGuard sensitiveGuard, Path file) {
        if (file == null) {
            return false;
        }
        return sensitiveGuard.checkFile(paths.display(file), file).blocked();
    }

    private record ParsedRgLine(String file, String lineNumber, String content, boolean context) {
    }

    private record WalkStatus(boolean incomplete, String notice) {
        private static final WalkStatus COMPLETE = new WalkStatus(false, "");
    }

    private record FallbackCountsResult(Map<String, Integer> counts, WalkStatus status) {
    }

    private record FallbackMatchesResult(List<String> matches, WalkStatus status) {
    }
}
