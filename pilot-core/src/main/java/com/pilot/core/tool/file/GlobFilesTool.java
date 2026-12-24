package com.pilot.core.tool.file;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.ToolNames;
import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 工作区 glob 文件查找工具：跳过构建产物与依赖目录，结果按修改时间降序排列（最近修改优先）
 */
@ToolMeta(name = ToolNames.GLOB_FILES, parallelSafe = true)
public class GlobFilesTool extends BoundTool.ParallelReadOnly<GlobFilesTool.Args> {

    private static final int DEFAULT_LIMIT = 100; // 默认返回条数
    private static final int MAX_LIMIT = 1_000; // 单次允许返回的最大条数
    private static final int MAX_VISITED = 8_000; // 纯 Java 兜底遍历最大文件访问数
    private static final Duration RG_FILES_TIMEOUT = Duration.ofSeconds(8); // rg --files 超时阈值
    private static final int MAX_RG_FILES_BYTES = 2 * 1024 * 1024; // rg --files 输出字节上限

    public record Args(
            @Param(required = true, desc = "glob，相对 path；例如 **/*.java、src/**/*Test.java、docs/*.md") String pattern,
            @Param(required = false, desc = "起始目录，工作区内的相对路径，默认根目录") String path,
            @Param(required = false, desc = "最多返回条数，默认 100，最大 1000", min = 1) Integer limit,
            @Param(required = false, desc = "为 true 时包含 .gitignore 忽略项及 dist/target/build/node_modules 等构建依赖目录（仍始终跳过 .git 并执行敏感文件守卫），默认 false") Boolean include_ignored) {

        public Args(String pattern, String path, Integer limit) {
            this(pattern, path, limit, null);
        }
    }

    @Getter
    private static class Hit {

        private final String path; // 工作区展示路径
        private final long modified; // 最后修改时间戳（毫秒）

        private Hit(String path, long modified) {
            this.path = path;
            this.modified = modified;
        }
    }

    private final PathValidator paths; // 工作区路径校验器
    private final boolean allowAcceleratedSearch; // 是否允许走原生库与外部 rg 加速

    public GlobFilesTool(PathValidator paths) {
        this(paths, true);
    }

    /**
     * 包级构造：测试可关闭原生库与 rg，强制验证纯 Java 遍历兜底路径
     */
    GlobFilesTool(PathValidator paths, boolean allowAcceleratedSearch) {
        super(Args.class);
        this.paths = paths;
        this.allowAcceleratedSearch = allowAcceleratedSearch;
    }

    /** 按 glob 扫描工作区文件，优先走原生库或 ripgrep 加速，兜底用纯 Java 遍历并按修改时间倒序返回。 */
    @Override
    public String execute(Args args) {
        // 统一斜杠并拦掉绝对路径或含 .. 的越界 pattern
        String pattern = args.pattern();
        String normalized = pattern.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.startsWith("/") || normalized.contains("../")) {
            return "ERROR: pattern 必须是相对 path 的 glob，不能是绝对路径或包含 ..；用 path 指定起始目录";
        }
        int limit = Math.min(args.limit() == null ? DEFAULT_LIMIT : args.limit(), MAX_LIMIT);

        // 校验起始目录存在且可访问，找不到目录时附带相近路径建议
        String rawPath = args.path();
        Path base;
        try {
            base = paths.resolve(rawPath == null ? "." : rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (!Files.isDirectory(base)) {
            String target = rawPath == null ? "." : rawPath;
            String hint = !Files.exists(base) ? WorkspacePathSuggester.formatHint(paths, target, false) : "";
            return "ERROR: 不是目录: " + target + hint;
        }

        // 编译 glob 规则，再检查起始目录有没有落进 .git 或敏感目录
        Pattern compiled;
        try {
            compiled = SearchTool.compileGlob(normalized);
        } catch (RuntimeException e) {
            return "ERROR: glob 非法: " + e.getMessage();
        }

        // 检查 .git 与敏感目录边界
        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        if (SearchTool.isInsideGitDir(paths.root(), base)) {
            return "没有匹配的文件: " + pattern;
        }
        if (!base.equals(paths.root()) && sensitiveGuard.checkDirectory(rawPath, base).blocked()) {
            return "没有匹配的文件: " + pattern;
        }

        boolean includeIgnored = Boolean.TRUE.equals(args.include_ignored());
        Set<String> skippedDirs = includeIgnored ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES : SearchTool.SKIPPED_DIRECTORIES;
        SearchToolIgnoreRules ignoreRules = includeIgnored
                ? SearchToolIgnoreRules.EMPTY
                : SearchToolIgnoreRules.load(paths.root());

        // 依次尝试进程内原生库、外部 rg --files 与纯 Java 遍历
        List<Hit> hits = new ArrayList<>();
        int[] visited = {0};
        boolean[] nativeTruncated = {false};
        boolean usedNative = allowAcceleratedSearch && !includeIgnored
                && tryNativeGlobFiles(base, normalized, compiled, ignoreRules, sensitiveGuard, hits, nativeTruncated);
        boolean usedAccelerated = usedNative || (allowAcceleratedSearch
                && tryRipgrepFiles(base, normalized, compiled, includeIgnored, ignoreRules, sensitiveGuard, hits));
        String walkError = usedAccelerated ? null
                : walkWithJava(base, compiled, skippedDirs, ignoreRules, sensitiveGuard, hits, visited);
        if (walkError != null) return walkError;

        return formatResult(pattern, rawPath, normalized, includeIgnored, limit, hits, visited[0], nativeTruncated[0]);
    }

    /** 纯 Java 目录遍历兜底：跳过符号链接、忽略目录与敏感文件，最多扫 8000 个文件防止大仓库卡死。 */
    private String walkWithJava(Path base, Pattern compiled, Set<String> skippedDirs,
                                SearchToolIgnoreRules ignoreRules, SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                List<Hit> hits, int[] visited) {
        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    // 跳过符号链接、默认屏蔽目录、越界目录与 .gitignore 命中的子树
                    if (!dir.equals(base) && (attributes.isSymbolicLink()
                            || skippedDirs.contains(dir.getFileName().toString())
                            || !paths.allowsDirectory(dir)
                            || sensitiveGuard.isDirectoryBlocked(dir)
                            || ignoreRules.isIgnored(dir, true))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    // 超过访问上限立刻终止遍历，其余文件按 glob、路径权限与敏感守卫过滤
                    if (++visited[0] > MAX_VISITED) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isSymbolicLink() || ignoreRules.isIgnored(file, false)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = base.relativize(file).toString().replace('\\', '/');
                    if (!compiled.matcher(relative).matches() || !paths.allows(file)) return FileVisitResult.CONTINUE;
                    String display = paths.display(file);
                    if (!sensitiveGuard.checkFile(display, file).blocked()) {
                        hits.add(new Hit(display, attributes.lastModifiedTime().toMillis()));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exception) {
                    return FileVisitResult.CONTINUE;
                }
            });
            return null;
        } catch (IOException e) {
            return "ERROR: 遍历失败: " + e.getMessage();
        }
    }

    /** 按最后修改时间降序输出匹配列表；为空且命中默认跳过目录时给出 include_ignored 提示。 */
    private static String formatResult(String pattern, String rawPath, String normalized, boolean includeIgnored,
                                       int limit, List<Hit> hits, int visitedCount, boolean nativeTruncated) {
        // 无命中时检查路径或 pattern 里是否提到 target/node_modules 等默认跳过目录
        if (hits.isEmpty()) {
            String skippedSegment = !includeIgnored ? findSkippedDirectorySegment(rawPath, normalized) : null;
            if (skippedSegment != null) {
                return "没有匹配的文件: " + pattern + "（提示：glob_files 默认跳过 " + skippedSegment
                        + " 等构建/依赖目录及 .gitignore 忽略项；如需检查构建产物或依赖，可传入 include_ignored=true，或直接用 list_dir 指定该目录）";
            }
            return "没有匹配的文件: " + pattern;
        }

        // 最近改过的文件排前面，同时间戳按路径字典序稳定排齐，再按 limit 截断并附统计尾注
        hits.sort(Comparator.comparingLong(Hit::getModified).reversed().thenComparing(Hit::getPath));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append(hits.get(i).getPath());
        }
        if (hits.size() > limit) {
            out.append("\n… 共 ").append(hits.size()).append(nativeTruncated ? "+" : "")
                    .append(" 个匹配，仅显示最近修改的前 ").append(limit).append(" 个；收窄 pattern 或 path");
        } else if (nativeTruncated) {
            out.append("\n… 匹配结果超过上限，仅显示最近修改的前 ").append(hits.size()).append(" 个；收窄 pattern 或 path");
        } else {
            out.append("\n（共 ").append(hits.size()).append(" 个）");
        }
        if (visitedCount > MAX_VISITED) {
            out.append("\n… 目录过大，只扫描了前 ").append(MAX_VISITED).append(" 个文件");
        }
        return out.toString();
    }

    /** 检查传入路径或 glob 中是否包含被默认跳过的目录段（如 node_modules、target）。 */
    private static String findSkippedDirectorySegment(String rawPath, String normalizedPattern) {
        String combined = (rawPath == null || rawPath.isBlank() ? "" : rawPath.replace('\\', '/') + "/")
                + normalizedPattern;
        for (String segment : combined.split("/")) {
            if (!segment.isEmpty() && SearchTool.SKIPPED_DIRECTORIES.contains(segment)) {
                return segment;
            }
        }
        return null;
    }

    /** 尝试用 Rust 原生检索加速列文件，并对原生结果补做一遍 Java 侧白名单、忽略规则与敏感过滤。 */
    private boolean tryNativeGlobFiles(Path base, String globPattern, Pattern compiled,
                                       SearchToolIgnoreRules ignoreRules,
                                       SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                       List<Hit> hits, boolean[] truncatedOut) {
        if (paths.scope() != null) {
            return false;
        }
        PilotNativeSearch.GlobSearchSpec spec = new PilotNativeSearch.GlobSearchSpec(
                base, paths.root(), globPattern, MAX_LIMIT, SearchTool.SKIPPED_DIRECTORIES);
        Optional<PilotNativeSearch.GlobResult> nativeRes = PilotNativeSearch.globFiles(spec);
        if (nativeRes.isEmpty()) {
            return false;
        }
        List<PilotNativeSearch.GlobEntry> rawFiles = nativeRes.get().files();
        for (PilotNativeSearch.GlobEntry entry : rawFiles) {
            String normalized = entry.path().replace('\\', '/');
            Path file = base.resolve(normalized).normalize();
            if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || !compiled.matcher(normalized).matches()
                    || !paths.allows(file) || ignoreRules.isIgnored(file, false)) {
                continue;
            }
            String display = paths.display(file);
            if (!sensitiveGuard.checkFile(display, file).blocked()) {
                hits.add(new Hit(display, entry.modifiedMillis()));
            }
        }
        // 原生截断且 Java 侧过滤丢弃了候选时回退全遍历，避免根级 glob 漏文件
        if (nativeRes.get().truncated() && hits.size() < rawFiles.size()) {
            hits.clear();
            return false;
        }
        truncatedOut[0] = nativeRes.get().truncated();
        return true;
    }

    /** 调用本机 rg --files 加速枚举候选文件；找不到 rg、超时或异常退出时静默返回 false 交由 Java 兜底。 */
    private boolean tryRipgrepFiles(Path base, String globPattern, Pattern compiled, boolean includeIgnored,
                                    SearchToolIgnoreRules ignoreRules,
                                    SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<Hit> hits) {
        // 先在系统 PATH 里找 rg 可执行文件，并拼装排除目录与目标 glob 参数
        String envPath = ExecutablePath.inherited(System.getenv());
        Path rgBinary = envPath == null || envPath.isBlank()
                ? null
                : ExecutablePath.executableCandidates(ExecutablePath.directories(envPath), "rg", HostOs.isWindows())
                        .filter(Files::isRegularFile)
                        .findFirst()
                        .orElse(null);
        if (rgBinary == null) {
            return false;
        }
        List<String> command = new ArrayList<>();
        command.add(rgBinary.toString());
        command.add("--files");
        command.add("--hidden");
        if (includeIgnored) {
            command.add("--no-ignore");
        }
        command.add("--color");
        command.add("never");
        command.add("--no-messages");
        Set<String> skippedDirs = includeIgnored ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES : SearchTool.SKIPPED_DIRECTORIES;
        for (String skipped : skippedDirs) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        command.add("--glob");
        command.add(globPattern);

        // 执行 rg 并在返回码 0/1（有或无命中）时逐行回收并做二次权限与敏感校验
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(
                    new ProcessBuilder(command).directory(base.toFile()), RG_FILES_TIMEOUT, MAX_RG_FILES_BYTES);
            if (captured.exitCode() > 1) {
                return false;
            }
            for (String line : captured.output().lines().toList()) {
                collectRipgrepFileHit(base, line, compiled, ignoreRules, sensitiveGuard, hits);
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | TimeoutException e) {
            return false;
        }
    }

    /** 校验单条 rg 输出路径，过滤符号链接、.git、忽略规则与敏感文件后读取修改时间入列。 */
    private void collectRipgrepFileHit(Path base, String rawRelative, Pattern compiled,
                                       SearchToolIgnoreRules ignoreRules,
                                       SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<Hit> hits) {
        if (rawRelative == null || rawRelative.isBlank()) {
            return;
        }

        // 统一分隔符与 ./ 前缀，用 Java 侧编译的 glob 和路径守卫复核一遍
        String normalized = rawRelative.replace('\\', '/');
        if (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        Path file = base.resolve(normalized).normalize();
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || !compiled.matcher(normalized).matches()
                || !paths.allows(file) || SearchTool.isInsideGitDir(paths.root(), file)
                || ignoreRules.isIgnored(file, false)) {
            return;
        }

        // 通过敏感文件检查后取 mtime；取时间戳失败时记 0 兜底而不丢掉该文件
        String display = paths.display(file);
        if (sensitiveGuard.checkFile(display, file).blocked()) {
            return;
        }
        try {
            hits.add(new Hit(display, Files.getLastModifiedTime(file).toMillis()));
        } catch (IOException ignored) {
            hits.add(new Hit(display, 0L));
        }
    }
}
