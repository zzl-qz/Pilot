package com.pilot.core.tool.file;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * {@link SearchTool} 的纯 Java 兜底扫描引擎：在无原生库与外部 {@code rg} 时按时间与文件数预算有界遍历工作区
 */
final class SearchToolFallbackEngine {

    private static final long MAX_FILE_BYTES = 1024L * 1024; // 单文件兜底读取上限（1MB）
    private static final int FALLBACK_BUDGET_SECONDS = 8; // 兜底遍历时间预算（秒）
    private static final int FALLBACK_MAX_FILES = 4_000; // 兜底遍历最大文件数上限

    private SearchToolFallbackEngine() {
    }

    /** 纯 Java 兜底按文件统计匹配行数，遍历受 8 秒 / 4000 文件双预算约束。 */
    static SearchToolQuery.CountsResult fallbackCounts(PathValidator paths, SearchToolQuery.Request req,
                                                       SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        SearchToolQuery.WalkStatus status = walkFiles(paths, req.getBase(), req.getGlob(), req.isIncludeIgnored(),
                sensitiveGuard, file -> {
                    int count = countFileMatches(file, req.getPattern());
                    if (count > 0) {
                        counts.put(paths.display(file), count);
                    }
                    return false;
                });
        return new SearchToolQuery.CountsResult(counts, status);
    }

    /** 纯 Java 兜底收集匹配正文行与上下文，收满 limit+1 条即提前终止遍历。 */
    static SearchToolQuery.MatchesResult fallbackMatches(PathValidator paths, SearchToolQuery.Request req,
                                                         int contextLines, int limit,
                                                         SensitiveFileGuard.WorkspaceGuard sensitiveGuard) {
        List<String> matches = new ArrayList<>();
        SearchToolQuery.WalkStatus status = walkFiles(paths, req.getBase(), req.getGlob(), req.isIncludeIgnored(),
                sensitiveGuard,
                file -> matches.size() > limit || searchFile(paths, file, req.getPattern(), contextLines, limit, matches));
        return new SearchToolQuery.MatchesResult(matches, status);
    }

    /**
     * 遍历满足 glob 与安全白名单的普通文件；{@code stopAfter} 返回 true 时立即终止遍历
     */
    private static SearchToolQuery.WalkStatus walkFiles(PathValidator paths, Path base, String glob,
                                                        boolean includeIgnored,
                                                        SensitiveFileGuard.WorkspaceGuard sensitiveGuard,
                                                        Predicate<Path> stopAfter) {
        Pattern compiledGlob = glob == null ? null : SearchToolQuery.compileGlobSafe(glob);
        boolean basenameOnly = glob != null && !glob.replace('\\', '/').contains("/");

        // 起点本身是单文件时直接做一次过滤和回调，不必起目录遍历
        if (Files.isRegularFile(base)) {
            if (!SearchToolQuery.isInsideGitDir(paths.root(), base)
                    && !SearchToolRipgrepEngine.isSensitiveFile(paths, sensitiveGuard, base)
                    && (compiledGlob == null || compiledGlob.matcher(base.getFileName().toString()).matches())) {
                stopAfter.test(base);
            }
            return SearchToolQuery.WalkStatus.COMPLETE;
        }

        // 目录遍历同时设 8 秒时间上限和 4000 文件上限，防止大仓库无 rg 时把整轮拖死
        Set<String> skippedDirs = includeIgnored ? SearchTool.ALWAYS_SKIPPED_DIRECTORIES : SearchTool.SKIPPED_DIRECTORIES;
        SearchToolIgnoreRules ignoreRules = includeIgnored ? SearchToolIgnoreRules.EMPTY : SearchToolIgnoreRules.load(paths.root());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FALLBACK_BUDGET_SECONDS);
        int[] seen = {0};
        boolean[] timedOut = {false};
        boolean[] capped = {false};

        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    // 目录里可能全是子目录，不能只等遇到普通文件才检查有没有超时
                    if (System.nanoTime() > deadline) {
                        timedOut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (seen[0] > FALLBACK_MAX_FILES) {
                        capped[0] = true;
                        return FileVisitResult.TERMINATE;
                    }

                    // 整个目录都不允许读，就不再逐个查看下面的文件
                    if (attributes.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!dir.equals(base)
                            && (skippedDirs.contains(dir.getFileName().toString())
                                    || !paths.allowsDirectory(dir)
                                    || sensitiveGuard.isDirectoryBlocked(dir)
                                    || ignoreRules.isIgnored(dir, true))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    // 被过滤掉的文件也花了遍历时间，所以先计数，再看它是否符合搜索条件
                    if (System.nanoTime() > deadline) {
                        timedOut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (seen[0]++ > FALLBACK_MAX_FILES) {
                        capped[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (attributes.isSymbolicLink() || !paths.allows(file)
                            || SearchToolRipgrepEngine.isSensitiveFile(paths, sensitiveGuard, file)
                            || ignoreRules.isIgnored(file, false)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (!matchesCompiledGlob(base, file, compiledGlob, basenameOnly)) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 调用方已经收够结果就可以停，没必要再走完整棵目录树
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

        // 触发预算上限时返回不完整提示，提醒调用方收窄搜索范围
        if (timedOut[0]) {
            return new SearchToolQuery.WalkStatus(true,
                    "兜底扫描已超时（" + FALLBACK_BUDGET_SECONDS + " 秒），结果可能不完整，请缩小 path 或 glob");
        }
        if (capped[0]) {
            return new SearchToolQuery.WalkStatus(true,
                    "兜底扫描已达文件数上限（" + FALLBACK_MAX_FILES + " 个文件），结果可能不完整，请缩小 path 或 glob");
        }
        return SearchToolQuery.WalkStatus.COMPLETE;
    }

    private static boolean matchesCompiledGlob(Path base, Path file, Pattern compiledGlob, boolean basenameOnly) {
        if (compiledGlob == null) return true;
        String candidate = basenameOnly
                ? file.getFileName().toString()
                : base.relativize(file).toString().replace('\\', '/');
        return compiledGlob.matcher(candidate).matches();
    }

    /** 读取单文件并按行切分；超过 1 MB、二进制文件或读取出错时返回 null 跳过。 */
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

    /** 统计单个文本文件中命中正则的行数。 */
    private static int countFileMatches(Path file, Pattern pattern) {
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

    /**
     * 在单文件内收集匹配行及上下文块；返回 true 表示已达到总行数上限
     */
    private static boolean searchFile(PathValidator paths, Path file, Pattern pattern, int contextLines, int limit,
                                      List<String> matches) {
        String[] lines = readTextLines(file);
        if (lines == null) return false;
        String display = paths.display(file);
        if (contextLines <= 0) return searchPlainLines(display, lines, pattern, limit, matches);

        // 先收集全部命中行号，再合并重叠或相邻的上下文窗口
        List<Integer> hits = new ArrayList<>();
        Set<Integer> hitSet = new HashSet<>();
        for (int i = 0; i < lines.length; i++) {
            if (pattern.matcher(lines[i]).find()) {
                hits.add(i);
                hitSet.add(i);
            }
        }
        if (hits.isEmpty()) return false;

        List<int[]> blocks = new ArrayList<>();
        for (int hit : hits) {
            int lo = Math.max(0, hit - contextLines);
            int hi = Math.min(lines.length - 1, hit + contextLines);
            if (!blocks.isEmpty() && lo <= blocks.getLast()[1] + 1) {
                blocks.getLast()[1] = Math.max(blocks.getLast()[1], hi);
            } else {
                blocks.add(new int[]{lo, hi});
            }
        }

        for (int[] block : blocks) {
            if (appendContextBlock(display, lines, block, hitSet, limit, matches)) return true;
        }
        return false;
    }

    private static boolean searchPlainLines(String display, String[] lines, Pattern pattern, int limit,
                                            List<String> matches) {
        for (int i = 0; i < lines.length; i++) {
            if (!pattern.matcher(lines[i]).find()) continue;
            matches.add(SearchToolQuery.formatMatch(display, Integer.toString(i + 1), lines[i]));
            if (matches.size() > limit) return true;
        }
        return false;
    }

    private static boolean appendContextBlock(String display, String[] lines, int[] block, Set<Integer> hitSet,
                                              int limit, List<String> matches) {
        if (!matches.isEmpty()) {
            matches.add("--");
            if (matches.size() > limit) return true;
        }
        for (int idx = block[0]; idx <= block[1]; idx++) {
            String num = Integer.toString(idx + 1);
            matches.add(hitSet.contains(idx)
                    ? SearchToolQuery.formatMatch(display, num, lines[idx])
                    : SearchToolQuery.formatContext(display, num, lines[idx]));
            if (matches.size() > limit) return true;
        }
        return false;
    }
}
