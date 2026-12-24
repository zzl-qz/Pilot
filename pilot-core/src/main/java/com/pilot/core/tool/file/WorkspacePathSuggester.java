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

        // 列出并过滤一级子项，跳过构建目录、越界项和敏感文件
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

        // 子目录排前面、文件排后面，最多展示 25 项免得报错太长
        entries.sort(Comparator.<String, Boolean>comparing(name -> !name.endsWith("/")).thenComparing(String::compareTo));
        int shown = Math.min(MAX_DIR_PREVIEW_ENTRIES, entries.size());
        StringBuilder out = new StringBuilder("\n该路径是目录（直接展示前 ").append(shown).append(" 项，共 ")
                .append(entries.size()).append(" 项；如需递归查找请用 glob_files）：");
        for (int i = 0; i < shown; i++) {
            out.append("\n- ").append(entries.get(i));
        }
        return out.toString();
    }

    /** 过滤目录流中的允许项并给子目录补上末尾斜杠。 */
    private static List<String> collectPreviewEntries(PathValidator paths,
                                                      SensitiveFileGuard.WorkspaceGuard guard,
                                                      Stream<Path> stream) {
        List<String> entries = new ArrayList<>();

        // 逐项过默认屏蔽目录、路径白名单和敏感守卫，放行项统一按“目录名/”或文件名入列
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

    /** 生成“路径不存在”报错末尾的候选相似路径列表；无相似项时返回空串。 */
    static String formatHint(PathValidator paths, String rawPath, boolean filesOnly) {
        List<String> suggestions = suggest(paths, rawPath, filesOnly);
        if (suggestions.isEmpty()) {
            return "";
        }
        String label = filesOnly ? "\n候选相似文件:\n- " : "\n候选相似路径:\n- ";
        return label + String.join("\n- ", suggestions);
    }

    /** 拆解目标文件名与父目录词元，在工作区内按相似度打分挑出最多 5 条最像的候选路径。 */
    static List<String> suggest(PathValidator paths, String rawPath, boolean filesOnly) {
        if (paths == null || rawPath == null || rawPath.isBlank()) {
            return List.of();
        }
        Path root = paths.root();
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }

        // 归一化斜杠并提取末尾目标名、去后缀词干以及父路径词元（用于给同目录层级的候选加分）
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

        // 有界遍历工作区收集打分候选，按分高、路径短、字典序稳定排序后取前 5 条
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

    /** 有界遍历工作区（最多 6000 个节点），跳过忽略目录和敏感路径并给每个可见条目打分。 */
    private static List<Candidate> walkWorkspace(PathValidator paths, Path root,
                                                 SensitiveFileGuard.WorkspaceGuard guard, boolean filesOnly,
                                                 String targetName, String targetStem, Set<String> parentTokens) {
        List<Candidate> matches = new ArrayList<>();
        int[] visited = {0};

        // 目录和文件共用一个计数器，项目里只有大量空目录时也能及时停下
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
                    // 只找文件时仍要往目录里走，只是目录本身不参与排名
                    if (!filesOnly && paths.allows(dir)) {
                        scoreEntry(display, name == null ? "" : name.toString(), targetName, targetStem,
                                parentTokens, matches);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    // 推荐路径也会把文件名展示给模型，不能把无权读取的文件当成拼写建议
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

    /** 给单个候选文件或目录打相似度分：同名 100、同词干 70、包含匹配 30–40，再叠加父目录重合加分。 */
    private static void scoreEntry(String display, String entryName, String targetName, String targetStem,
                                   Set<String> parentTokens, List<Candidate> out) {
        if (entryName.isEmpty()) {
            return;
        }

        // 先按文件名精确度算基础分，完全无关（0 分）直接丢弃不计父目录加分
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
