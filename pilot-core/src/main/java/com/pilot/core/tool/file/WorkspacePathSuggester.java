package com.pilot.core.tool.file;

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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.workspace.PathValidator;

/**
 * 路径缺失时的轻量工作区候选提示：当模型因记错子包/目录名导致 {@code read_file} 或 {@code search_text}
 * 找不到目标路径时，在有界遍历预算内快速给出最相近的若干工作区路径，省去额外 {@code glob_files} 往返。
 */
final class WorkspacePathSuggester {
    private static final Logger LOG = LoggerFactory.getLogger(WorkspacePathSuggester.class);
    private static final int MAX_VISITED_NODES = 6_000;
    private static final int MAX_SUGGESTIONS = 5;
    private static final int MAX_DIR_PREVIEW_ENTRIES = 25;

    private record Candidate(String displayPath, int score) {
    }

    private WorkspacePathSuggester() {
    }

    /** 当模型误对目录调用 {@code read_file} 时，直接附带受控的一级子项预览，省去额外启用并调用 {@code list_dir}。 */
    static String formatDirectoryPreview(PathValidator paths, Path dir) {
        if (paths == null || dir == null || !Files.isDirectory(dir)) {
            return "";
        }
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        List<String> entries = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path child : stream.toList()) {
                Path fn = child.getFileName();
                if (fn == null) {
                    continue;
                }
                String name = fn.toString();
                boolean isDir = Files.isDirectory(child);
                if (isDir && SearchTool.SKIPPED_DIRECTORIES.contains(name)) {
                    continue;
                }
                if (!paths.allows(child)) {
                    continue;
                }
                String rel = paths.display(child);
                boolean blocked = isDir ? guard.checkDirectory(rel, child).blocked()
                    : guard.checkFile(rel, child).blocked();
                if (!blocked) {
                    entries.add(isDir ? name + "/" : name);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("读取目录预览失败 {}: {}", dir, e.getMessage());
            return "";
        }
        if (entries.isEmpty()) {
            return "\n该路径是空目录。";
        }
        entries.sort(Comparator.<String, Boolean>comparing(name -> !name.endsWith("/")).thenComparing(String::compareTo));
        int shown = Math.min(MAX_DIR_PREVIEW_ENTRIES, entries.size());
        StringBuilder out = new StringBuilder("\n该路径是目录（直接展示前 ").append(shown).append(" 项，共 ").append(entries.size())
            .append(" 项；如需递归查找请用 glob_files）：");
        for (int i = 0; i < shown; i++) {
            out.append("\n- ").append(entries.get(i));
        }
        return out.toString();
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
        matches.sort(Comparator.comparingInt(Candidate::score).reversed()
            .thenComparingInt(c -> c.displayPath().length()).thenComparing(Candidate::displayPath));
        int count = Math.min(MAX_SUGGESTIONS, matches.size());
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(matches.get(i).displayPath());
        }
        return out;
    }

    private static List<Candidate> walkWorkspace(PathValidator paths, Path root,
        SensitiveFileGuard.WorkspaceGuard guard, boolean filesOnly, String targetName, String targetStem,
        Set<String> parentTokens) {
        List<Candidate> matches = new ArrayList<>();
        int[] visited = {0};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (++visited[0] > MAX_VISITED_NODES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root)) {
                        Path name = dir.getFileName();
                        if (name != null && SearchTool.SKIPPED_DIRECTORIES.contains(name.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        String display = paths.display(dir);
                        if (guard.checkDirectory(display, dir).blocked()) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!filesOnly && paths.allows(dir)) {
                            scoreEntry(display, name == null ? "" : name.toString(), targetName, targetStem,
                                parentTokens, matches);
                        }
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
                    scoreEntry(display, name == null ? "" : name.toString(), targetName, targetStem, parentTokens,
                        matches);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    LOG.debug("跳过不可访问路径 {}: {}", file, exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.debug("遍历候选路径失败: {}", e.getMessage());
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
        if (baseScore == 0) {
            return;
        }
        int parentBonus = 0;
        if (!parentTokens.isEmpty()) {
            String[] segments = display.toLowerCase(Locale.ROOT).split("/");
            for (int i = 0; i < segments.length - 1; i++) {
                if (parentTokens.contains(segments[i])) {
                    parentBonus += 10;
                }
            }
        }
        out.add(new Candidate(display, baseScore + parentBonus));
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
