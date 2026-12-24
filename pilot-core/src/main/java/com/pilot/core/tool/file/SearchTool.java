package com.pilot.core.tool.file;

import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 工作区文本搜索工具：支持正则/字面量正文搜索、文件分布统计（{@code files_only}）与前后上下文行（{@code context_lines}），
 * 依次尝试进程内原生检索、外部 {@code rg} 与纯 Java 有界兜底扫描，并强制遵守敏感文件与 {@code .git} 边界
 */
@Slf4j
@ToolMeta(name = ToolNames.SEARCH_TEXT, parallelSafe = true)
public class SearchTool extends BoundTool.ParallelReadOnly<SearchTool.Args> {

    public record Args(
            @Param(desc = "正则表达式（若含未转义代码符号导致正则非法会自动回退为字面量搜索）；先精确定位符号再用宽松模式") String pattern,
            @Param(desc = "工作区内的相对路径，省略表示根目录", required = false) String path,
            @Param(desc = "文件 glob，例如 *.java", required = false) String glob,
            @Param(desc = "为 true 时仅返回命中文件路径与匹配次数，适合宽搜摸清分布；会忽略 context_lines", required = false) Boolean files_only,
            @Param(desc = "每处命中前后附带的上文行数（0–5），常用于直接看清调用片段、省去二次 read_file", required = false, min = 0) Integer context_lines,
            @Param(desc = "为 true 时按纯字面量精确搜索（自动转义正则元字符），适合搜含括号/花括号的代码片段", required = false) Boolean fixed_strings,
            @Param(desc = "为 true 时包含 .gitignore 忽略项及 dist/target/build/node_modules 等构建依赖目录（仍始终跳过 .git 并执行敏感文件守卫），默认 false", required = false) Boolean include_ignored,
            @Param(desc = "为 true 时忽略大小写（等价于 -i），同时支持正则与 fixed_strings=true，默认 false", required = false) Boolean case_insensitive) {

        public Args(String pattern, String path, String glob, Boolean filesOnly, Integer contextLines) {
            this(pattern, path, glob, filesOnly, contextLines, null, null, null);
        }

        public Args(String pattern, String path, String glob, Boolean filesOnly, Integer contextLines,
                    Boolean fixedStrings) {
            this(pattern, path, glob, filesOnly, contextLines, fixedStrings, null, null);
        }

        public Args(String pattern, String path, String glob, Boolean filesOnly, Integer contextLines,
                    Boolean fixedStrings, Boolean includeIgnored) {
            this(pattern, path, glob, filesOnly, contextLines, fixedStrings, includeIgnored, null);
        }
    }

    /**
     * 解析后的 ripgrep 单行结果
     */
    @Getter
    static class ParsedRgLine {

        private final String file; // 匹配文件路径
        private final String lineNumber; // 行号文本
        private final String content; // 命中或上下文正文
        private final boolean context; // 是否为 -C 上下文行

        ParsedRgLine(String file, String lineNumber, String content, boolean context) {
            this.file = file;
            this.lineNumber = lineNumber;
            this.content = content;
            this.context = context;
        }
    }

    static final int MAX_CONTENT_CHARS = 7_200; // 正文单次返回字符上限（低于 ToolOutputPresenter 8,000 截断线）
    public static final Set<String> ALWAYS_SKIPPED_DIRECTORIES = Set.of(".git"); // 即使 include_ignored=true 也强制跳过的目录
    public static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", ".idea", ".gradle", ".pilot", ".next", ".nuxt", ".turbo", ".cache", ".venv", "venv",
            "coverage", "__pycache__", "target", "build", "node_modules", "out", "dist"); // 默认跳过的构建与依赖目录

    private final PathValidator paths; // 工作区路径校验器
    private final boolean allowRipgrep; // 是否允许走原生库或外部 rg 加速
    private final ReadGuard reads; // 读取状态追踪器（用于登记正文片段观察态）

    public SearchTool(PathValidator paths) {
        this(paths, true, null);
    }

    public SearchTool(PathValidator paths, ReadGuard reads) {
        this(paths, true, reads);
    }

    /**
     * 包级构造：测试可关闭 rg 与原生库，强制验证纯 Java 兜底扫描路径
     */
    SearchTool(PathValidator paths, boolean allowRipgrep) {
        this(paths, allowRipgrep, null);
    }

    SearchTool(PathValidator paths, boolean allowRipgrep, ReadGuard reads) {
        super(Args.class);
        this.paths = paths;
        this.allowRipgrep = allowRipgrep;
        this.reads = reads;
    }

    /** 执行文本检索：先编正则（非法时自动退回字面量搜索），再校验目录与敏感边界并分发给文件计数或正文模式。 */
    @Override
    public String execute(Args args) {
        String patternText = args == null ? null : args.pattern();
        if (patternText == null) {
            return "ERROR: 缺少参数 pattern";
        }

        // 编译检索正则；语法非法时自动降级为字面量搜索并保留原因提示
        boolean fixedStrings = Boolean.TRUE.equals(args.fixed_strings());
        boolean caseInsensitive = Boolean.TRUE.equals(args.case_insensitive());
        int regexFlags = caseInsensitive ? (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE) : 0;
        String effectiveRegex = fixedStrings ? SearchToolQuery.escapeRegexLiteral(patternText) : patternText;
        String invalidRegexReason = null;
        Pattern pattern;
        try {
            pattern = Pattern.compile(effectiveRegex, regexFlags);
        } catch (PatternSyntaxException e) {
            invalidRegexReason = SearchToolQuery.formatInvalidRegexReason(e);
            effectiveRegex = SearchToolQuery.escapeRegexLiteral(patternText);
            pattern = Pattern.compile(effectiveRegex, regexFlags);
        }

        boolean filesOnly = Boolean.TRUE.equals(args.files_only());
        int contextLines = filesOnly ? 0
                : Math.min(args.context_lines() == null ? 0 : args.context_lines(), SearchToolQuery.MAX_CONTEXT_LINES);

        // 解析并校验检索根路径与敏感文件边界
        String rawPath = args.path();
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
        if (isBlockedBasePath(base, rawPath, sensitiveGuard)) {
            return "未找到匹配项: " + patternText;
        }

        boolean includeIgnored = Boolean.TRUE.equals(args.include_ignored());
        SearchToolQuery.Request req = new SearchToolQuery.Request(
                base, effectiveRegex, patternText, pattern, args.glob(), includeIgnored, caseInsensitive);

        // 按模式分发执行，并在降级场景前置语法提示
        String result = filesOnly
                ? executeFilesOnly(req, sensitiveGuard)
                : executeContent(req, contextLines, sensitiveGuard);
        if (invalidRegexReason != null) {
            return "[提示：正则语法无效（" + invalidRegexReason + "），已自动降级为字面量搜索]\n" + result;
        }
        return result;
    }

    /** 检查检索起点是否落在 .git 内部或命中敏感文件/目录规则。 */
    private boolean isBlockedBasePath(Path base, String rawPath, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        if (SearchToolQuery.isInsideGitDir(paths.root(), base)) {
            return true;
        }
        if (Files.isRegularFile(base)) {
            return sensitiveGuard.checkFile(rawPath, base).blocked();
        }
        return Files.isDirectory(base) && !base.equals(paths.root())
                && sensitiveGuard.checkDirectory(rawPath, base).blocked();
    }

    /** files_only 模式：按“原生库 -> 外部 rg -> Java 兜底”顺序统计各文件命中次数并格式化输出。 */
    private String executeFilesOnly(SearchToolQuery.Request req, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Optional<Map<String, Integer>> nativeCounts = allowRipgrep && !req.isIncludeIgnored()
                ? SearchToolRipgrepEngine.runNativeCounts(paths, req, sensitiveGuard)
                : Optional.empty();
        Optional<Map<String, Integer>> ripgrep = nativeCounts.isPresent()
                ? nativeCounts
                : (allowRipgrep ? SearchToolRipgrepEngine.runRipgrepCounts(paths, req, sensitiveGuard) : Optional.empty());

        if (ripgrep.isPresent()) {
            return SearchToolQuery.formatFilesOnly(req.getDisplayPattern(), ripgrep.get(), SearchToolQuery.WalkStatus.COMPLETE);
        }
        SearchToolQuery.CountsResult fallback = SearchToolFallbackEngine.fallbackCounts(paths, req, sensitiveGuard);
        return SearchToolQuery.formatFilesOnly(req.getDisplayPattern(), fallback.getCounts(), fallback.getStatus());
    }

    /** 正文检索模式：拉取命中行、按行数与字符预算裁切，并把实际展示的文件登记为片段已观察。 */
    private String executeContent(SearchToolQuery.Request req, int contextLines,
                                  SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        // 带上下文模式放大行数上限，避免几处带 -C 的命中就把条数吃光
        int limit = contextLines > 0 ? SearchToolQuery.MAX_CONTEXT_OUTPUT_LINES : SearchToolQuery.MAX_MATCHES;
        SearchToolQuery.MatchesResult collected = resolveContentMatches(req, contextLines, limit, sensitiveGuard);
        List<String> matches = collected.getMatches();
        SearchToolQuery.WalkStatus status = collected.getStatus();

        // 超过行数上限时截断并剥掉末尾悬空的 "--" 分隔线，最后按字符预算渲染输出
        boolean truncated = matches.size() > limit;
        if (truncated) {
            matches = SearchToolQuery.trimTrailingSeparators(new ArrayList<>(matches.subList(0, limit)));
        }
        if (matches.isEmpty()) {
            return status.isIncomplete()
                    ? "未找到匹配项: " + req.getDisplayPattern() + "\n… " + status.getNotice()
                    : "未找到匹配项: " + req.getDisplayPattern();
        }
        return SearchToolQuery.renderContentMatches(matches, truncated, limit, status, this::observeMatchedFiles);
    }

    /** 按“进程内原生库 -> 外部 rg -> 纯 Java 遍历”三级回退拉取正文命中列表。 */
    private SearchToolQuery.MatchesResult resolveContentMatches(SearchToolQuery.Request req, int contextLines,
                                                                int limit, SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Optional<List<String>> nativeMatches = allowRipgrep && !req.isIncludeIgnored()
                ? SearchToolRipgrepEngine.runNativeContent(paths, req, contextLines, limit, sensitiveGuard)
                : Optional.empty();
        if (nativeMatches.isPresent()) {
            return new SearchToolQuery.MatchesResult(nativeMatches.get(), SearchToolQuery.WalkStatus.COMPLETE);
        }
        Optional<List<String>> ripgrep = allowRipgrep
                ? SearchToolRipgrepEngine.runRipgrep(paths, req, contextLines, limit, sensitiveGuard)
                : Optional.empty();
        return ripgrep.map(list -> new SearchToolQuery.MatchesResult(list, SearchToolQuery.WalkStatus.COMPLETE))
                .orElseGet(() -> SearchToolFallbackEngine.fallbackMatches(paths, req, contextLines, limit, sensitiveGuard));
    }

    /**
     * 将正文命中文件登记为片段已观察，支持 search_text 后直接 apply_patch 且不削弱整文件覆盖保护
     */
    private void observeMatchedFiles(List<String> matches) {
        if (reads == null || matches == null || matches.isEmpty()) return;
        Set<String> seen = new HashSet<>();
        for (String line : matches) {
            if ("--".equals(line)) continue;
            Matcher marker = SearchToolQuery.RG_LINE_MARKER.matcher(line);
            if (!marker.find() || marker.start() <= 0) continue;
            String rel = line.substring(0, marker.start());
            if (!seen.add(rel)) continue;
            observeMatchedFile(rel);
        }
    }

    private void observeMatchedFile(String rel) {
        try {
            Path file = paths.resolve(rel);
            if (Files.isRegularFile(file)) reads.observedSnippet(file);
        } catch (RuntimeException e) {
            log.debug("跳过非路径匹配行 {}: {}", rel, e.getMessage());
        }
    }

    static boolean isInsideGitDir(Path root, Path target) {
        return SearchToolQuery.isInsideGitDir(root, target);
    }

    static String escapeRegexLiteral(String raw) {
        return SearchToolQuery.escapeRegexLiteral(raw);
    }

    static ParsedRgLine parseRipgrepLine(Path base, boolean isDir, String line, boolean hasContext,
                                         Map<String, Boolean> existingFiles) {
        return SearchToolRipgrepEngine.parseLine(base, isDir, line, hasContext, existingFiles);
    }

    static boolean matchesGlob(String path, String glob) {
        return SearchToolQuery.matchesGlob(path, glob);
    }

    static Pattern compileGlob(String glob) {
        return SearchToolQuery.compileGlob(glob);
    }
}
