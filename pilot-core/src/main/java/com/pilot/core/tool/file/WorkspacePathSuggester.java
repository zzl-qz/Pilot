package com.pilot.core.tool.file;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 路径缺失时的轻量工作区候选提示与误读目录预览工具，减少额外 {@code glob_files}/{@code list_dir} 往返
 */
@Slf4j
final class WorkspacePathSuggester {

    private static final int MAX_VISITED_NODES = 6_000; // 有界遍历节点上限
    private static final int MAX_SUGGESTIONS = 5; // 最多返回的相似候选数
    private static final int MAX_DIR_PREVIEW_ENTRIES = 25; // 目录误读预览最大展示项数

    @Getter
    private static class Candidate {

        private final String displayPath; // 工作区展示路径
        private final int score; // 相似度综合得分

        private Candidate(String displayPath, int score) {
            this.displayPath = displayPath;
            this.score = score;
        }
    }

    private WorkspacePathSuggester() {
    }

    /**
     * 误对目录调用 {@code read_file} 时附带受控的一级子项预览
     */
    static String formatDirectoryPreview(PathValidator paths, Path dir) {
        if (paths == null || dir == null || !Files.isDirectory(dir)) {
            return "";
        }
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        List<String> entries;
        try (Stream<Path> stream = Files.list(dir)) {
            entries = collectPreviewEntries(paths, guard, stream);
        } catch (IOException | RuntimeException e) {
            log.debug("读取目录预览失败 {}: {}", dir, e.getMessage());
            return "";
        }
        if (entries.isEmpty()) {
            return "\n该路径是空目录。";
        }
        entries.sort(Comparator.<String, Boolean>comparing(name -> !name.endsWith("/")).thenComparing(String::compareTo));
        int shown = Math.min(MAX_DIR_PREVIEW_ENTRIES, entries.size());
        StringBuilder out = new StringBuilder("\n该路径是目录（直接展示前 ").append(shown).append(" 项，共 ")
                .append(entries.size()).append(" 项；如需递归查找请用 glob_files）：");
        for (int i = 0; i < shown; i++) {
            out.append("\n- ").append(entries.get(i));
        }
        return out.toString();
    }

    private static List<String> collectPreviewEntries(PathValidator paths,
                                                      SensitiveFileGuard.WorkspaceGuard guard,
                                                      Stream<Path> stream) {
        List<String> entries = new ArrayList<>();
        for (Path child : stream.toList()) {
            Path fn = child.getFileName();
            if (fn == null) continue;
            String name = fn.toString();
            boolean isDir = Files.isDirectory(child);
            if (isDir && SearchTool.SKIPPED_DIRECTORIES.contains(name)) continue;
            if (!paths.allows(child)) continue;
            String rel = paths.display(child);
            boolean blocked = isDir
                    ? guard.checkDirectory(rel, child).blocked()
                    : guard.checkFile(rel, child).blocked();
            if (!blocked) entries.add(isDir ? name + "/" : name);
        }
        return entries;
    }

    static String formatHint(PathValidator paths, String rawPath, boolean filesOnly) {
        List<String> suggestions = suggest(paths, rawPath, filesOnly);
        if (suggestions.isEmpty()) {
            return "";
        }
        String label = filesOnly ? "\n候选相似文件:\n- " : "\n候选相似路径:\n- ";
        return label + String.join("\n- ", suggestions);
    }

    static List<String> suggest(PathValidator paths, String rawPath, boolean filesOnly) {
        if (paths == null || rawPath == null || rawPath.isBlank()) {
            return List.of();
        }
        Path root = paths.root();
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        String normalized = rawPath.strip().replace('\\', '/');
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String[] parts = normalized.split("/");
        String targetName = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        if (targetName.isEmpty() || ".".equals(targetName) || "..".equals(targetName)) {
            return List.of();
        }

        String targetStem = stripExtension(targetName);
        Set<String> parentTokens = new HashSet<>();
        for (int i = 0; i < parts.length - 1; i++) {
            String token = parts[i].toLowerCase(Locale.ROOT);
            if (!token.isEmpty() && !".".equals(token)) {
                parentTokens.add(token);
            }
        }

        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(root);
        List<Candidate> matches = walkWorkspace(paths, root, guard, filesOnly, targetName, targetStem, parentTokens);
        matches.sort(Comparator.comparingInt(Candidate::getScore).reversed()
                .thenComparingInt(c -> c.getDisplayPath().length())
                .thenComparing(Candidate::getDisplayPath));

        int count = Math.min(MAX_SUGGESTIONS, matches.size());
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(matches.get(i).getDisplayPath());
        }
        return out;
    }

    private static List<Candidate> walkWorkspace(PathValidator paths, Path root,
                                                 SensitiveFileGuard.WorkspaceGuard guard, boolean filesOnly,
                                                 String targetName, String targetStem, Set<String> parentTokens) {
        List<Candidate> matches = new ArrayList<>();
        int[] visited = {0};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (++visited[0] > MAX_VISITED_NODES) return FileVisitResult.TERMINATE;
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    Path name = dir.getFileName();
                    if (name != null && SearchTool.SKIPPED_DIRECTORIES.contains(name.toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String display = paths.display(dir);
                    if (guard.checkDirectory(display, dir).blocked()) return FileVisitResult.SKIP_SUBTREE;
                    if (!filesOnly && paths.allows(dir)) {
                        scoreEntry(display, name == null ? "" : name.toString(), targetName, targetStem,
                                parentTokens, matches);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (++visited[0] > MAX_VISITED_NODES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!paths.allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = paths.display(file);
                    if (guard.checkFile(display, file).blocked()) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path name = file.getFileName();
                    scoreEntry(display, name == null ? "" : name.toString(), targetName, targetStem,
                            parentTokens, matches);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("跳过不可访问路径 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("遍历候选路径失败: {}", e.getMessage());
        }
        return matches;
    }

    private static void scoreEntry(String display, String entryName, String targetName, String targetStem,
                                   Set<String> parentTokens, List<Candidate> out) {
        if (entryName.isEmpty()) {
            return;
        }
        String lowerName = entryName.toLowerCase(Locale.ROOT);
        int baseScore = 0;
        if (lowerName.equals(targetName)) {
            baseScore = 100;
        } else {
            String lowerStem = stripExtension(lowerName);
            if (!targetStem.isEmpty() && lowerStem.equals(targetStem)) {
                baseScore = 70;
            } else if (targetName.length() >= 4 && (lowerName.contains(targetName) || targetName.contains(lowerName))) {
                baseScore = 40;
            } else if (targetStem.length() >= 5 && lowerStem.contains(targetStem)) {
                baseScore = 30;
            }
        }
        if (baseScore == 0) return;
        int parentBonus = computeParentBonus(display, parentTokens);
        out.add(new Candidate(display, baseScore + parentBonus));
    }

    private static int computeParentBonus(String display, Set<String> parentTokens) {
        if (parentTokens.isEmpty()) return 0;
        int bonus = 0;
        String[] segments = display.toLowerCase(Locale.ROOT).split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if (parentTokens.contains(segments[i])) bonus += 10;
        }
        return bonus;
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
