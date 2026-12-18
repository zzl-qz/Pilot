package com.pilot.core.tool.file;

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
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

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

/**
 * 按 glob 在整个子树里找文件，一次调用替代逐层 list_dir。
 * 跳过依赖与构建产物目录；结果按修改时间从新到旧排列，最近改过的文件最先出现。
 */
@ToolMeta(name = ToolNames.GLOB_FILES, parallelSafe = true)
public final class GlobFilesTool extends BoundTool.ParallelReadOnly<GlobFilesTool.Args> {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 1000;
    private static final int MAX_VISITED = 8_000;

    public record Args(
        @Param(required = true, desc = "glob，相对 path；例如 **/*.java、src/**/*Test.java、docs/*.md") String pattern,
        @Param(required = false, desc = "起始目录，工作区内的相对路径，默认根目录") String path,
        @Param(required = false, desc = "最多返回条数，默认 100，最大 1000", min = 1) Integer limit,
        @Param(required = false,
            desc = "为 true 时包含 .gitignore 忽略项及 dist/target/build/node_modules 等构建依赖目录（仍始终跳过 .git 并执行敏感文件守卫），默认 false") Boolean include_ignored) {
        public Args(String pattern, String path, Integer limit) {
            this(pattern, path, limit, null);
        }
    }

    private final PathValidator paths;
    private final boolean allowAcceleratedSearch;

    public GlobFilesTool(PathValidator paths) {
        this(paths, true);
    }

    /** 包级构造：测试可关闭原生库与 rg，强制验证纯 Java 遍历兜底路径。 */
    GlobFilesTool(PathValidator paths, boolean allowAcceleratedSearch) {
        super(Args.class);
        this.paths = paths;
        this.allowAcceleratedSearch = allowAcceleratedSearch;
    }

    @Override
    public String execute(Args args) {
        String pattern = args.pattern();
        String normalized = pattern.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.startsWith("/") || normalized.contains("../")) {
            return "ERROR: pattern 必须是相对 path 的 glob，不能是绝对路径或包含 ..；用 path 指定起始目录";
        }
        int limit = Math.min(args.limit() == null ? DEFAULT_LIMIT : args.limit(), MAX_LIMIT);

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

        Pattern compiled;
        try {
            compiled = SearchTool.compileGlob(normalized);
        } catch (RuntimeException e) {
            return "ERROR: glob 非法: " + e.getMessage();
        }

        SensitiveFileGuard.WorkspaceGuard sensitiveGuard = SensitiveFileGuard.forWorkspace(paths.root());
        if (SearchTool.isInsideGitDir(paths.root(), base)) {
            return "没有匹配的文件: " + pattern;
        }
        if (!base.equals(paths.root()) && sensitiveGuard.checkDirectory(rawPath, base).blocked()) {
            return "没有匹配的文件: " + pattern;
        }
        boolean includeIgnored = Boolean.TRUE.equals(args.include_ignored());
        Set<String> skippedDirs =
            includeIgnored ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES : SearchTool.SKIPPED_DIRECTORIES;
        SearchTool.IgnoreRules ignoreRules =
            includeIgnored ? SearchTool.IgnoreRules.EMPTY : SearchTool.IgnoreRules.load(paths.root());
        List<Hit> hits = new ArrayList<>();
        int[] visited = {0};
        boolean[] nativeTruncated = {false};
        boolean usedNative = allowAcceleratedSearch && !includeIgnored
            && tryNativeGlobFiles(base, normalized, compiled, ignoreRules, sensitiveGuard, hits, nativeTruncated);
        boolean usedRipgrep = usedNative || (allowAcceleratedSearch
            && tryRipgrepFiles(base, normalized, compiled, includeIgnored, ignoreRules, sensitiveGuard, hits));
        if (!usedRipgrep) {
            try {
                Files.walkFileTree(base, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                        if (!dir.equals(base) && (attributes.isSymbolicLink()
                            || skippedDirs.contains(dir.getFileName().toString())
                            || !paths.allowsDirectory(dir) || sensitiveGuard.isDirectoryBlocked(dir)
                            || ignoreRules.isIgnored(dir, true))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        if (++visited[0] > MAX_VISITED) {
                            return FileVisitResult.TERMINATE;
                        }
                        if (attributes.isSymbolicLink() || ignoreRules.isIgnored(file, false)) {
                            return FileVisitResult.CONTINUE;
                        }
                        String relative = base.relativize(file).toString().replace('\\', '/');
                        if (compiled.matcher(relative).matches() && paths.allows(file)) {
                            String display = paths.display(file);
                            if (!sensitiveGuard.checkFile(display, file).blocked()) {
                                hits.add(new Hit(display, attributes.lastModifiedTime().toMillis()));
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exception) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                return "ERROR: 遍历失败: " + e.getMessage();
            }
        }
        if (hits.isEmpty()) {
            String skippedSegment = !includeIgnored ? findSkippedDirectorySegment(rawPath, normalized) : null;
            if (skippedSegment != null) {
                return "没有匹配的文件: " + pattern + "（提示：glob_files 默认跳过 " + skippedSegment
                    + " 等构建/依赖目录及 .gitignore 忽略项；如需检查构建产物或依赖，可传入 include_ignored=true，或直接用 list_dir 指定该目录）";
            }
            return "没有匹配的文件: " + pattern;
        }
        hits.sort(Comparator.comparingLong(Hit::modified).reversed().thenComparing(Hit::path));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append(hits.get(i).path());
        }
        if (hits.size() > limit) {
            out.append("\n… 共 ").append(hits.size()).append(nativeTruncated[0] ? "+" : "").append(" 个匹配，仅显示最近修改的前 ")
                .append(limit).append(" 个；收窄 pattern 或 path");
        } else if (nativeTruncated[0]) {
            out.append("\n… 匹配结果超过上限，仅显示最近修改的前 ").append(hits.size()).append(" 个；收窄 pattern 或 path");
        } else {
            out.append("\n（共 ").append(hits.size()).append(" 个）");
        }
        if (visited[0] > MAX_VISITED) {
            out.append("\n… 目录过大，只扫描了前 ").append(MAX_VISITED).append(" 个文件");
        }
        return out.toString();
    }

    private static String findSkippedDirectorySegment(String rawPath, String normalizedPattern) {
        String combined =
            (rawPath == null || rawPath.isBlank() ? "" : rawPath.replace('\\', '/') + "/") + normalizedPattern;
        for (String segment : combined.split("/")) {
            if (!segment.isEmpty() && SearchTool.SKIPPED_DIRECTORIES.contains(segment)) {
                return segment;
            }
        }
        return null;
    }

    private boolean tryNativeGlobFiles(Path base, String globPattern, Pattern compiled,
        SearchTool.IgnoreRules ignoreRules, SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<Hit> hits,
        boolean[] truncatedOut) {
        if (paths.scope() != null) {
            return false;
        }
        var spec = new PilotNativeSearch.GlobSearchSpec(base, paths.root(), globPattern, MAX_LIMIT,
            SearchTool.SKIPPED_DIRECTORIES);
        var nativeRes = PilotNativeSearch.globFiles(spec);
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
        // 原生按 MAX_LIMIT 截断且 Java 侧过滤丢弃了候选（例如无斜杠根级 glob 被深层匹配挤出预算）时回退全遍历避免漏文件。
        if (nativeRes.get().truncated() && hits.size() < rawFiles.size()) {
            hits.clear();
            return false;
        }
        truncatedOut[0] = nativeRes.get().truncated();
        return true;
    }

    private boolean tryRipgrepFiles(Path base, String globPattern, Pattern compiled, boolean includeIgnored,
        SearchTool.IgnoreRules ignoreRules, SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<Hit> hits) {
        String envPath = ExecutablePath.inherited(System.getenv());
        Path rgBinary = envPath == null || envPath.isBlank() ? null
            : ExecutablePath.executableCandidates(ExecutablePath.directories(envPath), "rg", HostOs.isWindows())
                .filter(Files::isRegularFile).findFirst().orElse(null);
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
        Set<String> skippedDirs =
            includeIgnored ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES : SearchTool.SKIPPED_DIRECTORIES;
        for (String skipped : skippedDirs) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        command.add("--glob");
        command.add(globPattern);
        try {
            ProcessSupport.CapturedOutput captured = ProcessSupport.captureStdoutUtf8(
                new ProcessBuilder(command).directory(base.toFile()), Duration.ofSeconds(8), 2 * 1024 * 1024);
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

    private void collectRipgrepFileHit(Path base, String rawRelative, Pattern compiled,
        SearchTool.IgnoreRules ignoreRules, SensitiveFileGuard.WorkspaceGuard sensitiveGuard, List<Hit> hits) {
        if (rawRelative == null || rawRelative.isBlank()) {
            return;
        }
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

    private record Hit(String path, long modified) {
    }
}
