// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.tool.code.RepoMapBuilder;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Copies;

/**
 * 多根工作区（{@code extraRoots} / {@code project_folders}）联合紧凑 RepoMap 与跨根路径提示生成器。
 *
 * <p>当项目绑定多个目录（如后端 API + 前端 Web + 移动端 App）时，按严格字典序为每个额外根目录分配均衡字符预算，
 * 输出确定性、总预算可控的多根骨架摘要与跨根绝对路径使用指引；单根工作区或带 {@code AgentScope} 隔离时返回空结果。
 */
public final class MultiRootWorkspaceBrief {
    public static final int DEFAULT_MAX_CHARS = 3_000;
    public static final int MIN_MAX_CHARS = 600;
    public static final int MAX_MAX_CHARS = 12_000;
    private static final int MAX_FALLBACK_ENTRIES = 8;
    private static final Logger LOGGER = LoggerFactory.getLogger(MultiRootWorkspaceBrief.class);

    public record RootEntry(String alias, String normalizedPath, boolean isPrimary, String compactMap) {
        public RootEntry {
            alias = Copies.trimmed(alias);
            normalizedPath = Copies.trimmed(normalizedPath);
            compactMap = Copies.text(compactMap);
        }
    }

    public record BriefResult(boolean isMultiRoot, List<RootEntry> roots, String renderedText) {
        public static final BriefResult EMPTY = new BriefResult(false, List.of(), "");

        public BriefResult {
            roots = Copies.list(roots);
            renderedText = Copies.text(renderedText);
        }
    }

    private MultiRootWorkspaceBrief() {
    }

    /**
     * 基于 {@link Project} 绑定的文件夹列表生成多根工作区摘要。
     *
     * <p>示例：{@code BriefResult result = MultiRootWorkspaceBrief.buildFromProject(project, 3000);}
     */
    public static BriefResult buildFromProject(Project project, int totalCharBudget) {
        if (project == null || project.folders().size() < 2) {
            return BriefResult.EMPTY;
        }
        Path primary = Path.of(project.folders().getFirst());
        List<Path> extraRoots = project.folders().subList(1, project.folders().size()).stream().map(Path::of).toList();
        return build(primary, extraRoots, totalCharBudget);
    }

    /**
     * 基于 {@link PathValidator} 生成多根工作区摘要；带 {@code AgentScope} 隔离时自动拒绝暴露额外根目录。
     *
     * <p>示例：{@code BriefResult result = MultiRootWorkspaceBrief.buildForValidator(validator, 3000);}
     */
    public static BriefResult buildForValidator(PathValidator validator, int totalCharBudget) {
        if (validator == null || validator.scope() != null || validator.roots().size() < 2) {
            return BriefResult.EMPTY;
        }
        List<Path> extras = validator.roots().subList(1, validator.roots().size());
        return build(validator.root(), extras, totalCharBudget);
    }

    /**
     * 为主根与额外根目录集合生成确定性、字典序稳定且总预算可控的多根 RepoMap 摘要。
     *
     * <p>示例：{@code BriefResult result = MultiRootWorkspaceBrief.build(backendDir, List.of(webDir, mobileDir), 3000);}
     */
    public static BriefResult build(Path primaryRoot, List<Path> extraRoots, int totalCharBudget) {
        if (primaryRoot == null || extraRoots == null || extraRoots.isEmpty()) {
            return BriefResult.EMPTY;
        }
        Path resolvedPrimary = RealPaths.directory(primaryRoot);
        if (resolvedPrimary == null) {
            return BriefResult.EMPTY;
        }
        List<Path> visible = RealPaths.visible(resolvedPrimary, extraRoots, true);
        if (visible.size() < 2) {
            return BriefResult.EMPTY;
        }
        int budget = normalizeBudget(totalCharBudget);
        List<Path> sortedExtras = visible.subList(1, visible.size()).stream()
            .sorted(Comparator.comparing(MultiRootWorkspaceBrief::normalizeDisplayPath)).toList();
        return assembleMultiRootBrief(resolvedPrimary, sortedExtras, budget);
    }

    private static BriefResult assembleMultiRootBrief(Path primary, List<Path> sortedExtras, int budget) {
        List<Path> orderedRoots = new ArrayList<>(sortedExtras.size() + 1);
        orderedRoots.add(primary);
        orderedRoots.addAll(sortedExtras);
        List<String> aliases = assignDeterministicAliases(orderedRoots);
        String pathHintsHeader = buildPathHintsHeader(orderedRoots, aliases);
        int perExtraBudget = computePerRootBudget(budget, pathHintsHeader.length(), sortedExtras.size());
        List<RootEntry> rootEntries = buildRootEntries(orderedRoots, aliases, perExtraBudget);
        String rendered = renderWithinBudget(pathHintsHeader, rootEntries, budget);
        return new BriefResult(true, rootEntries, rendered);
    }

    private static List<RootEntry> buildRootEntries(List<Path> orderedRoots, List<String> aliases, int perExtraBudget) {
        List<RootEntry> entries = new ArrayList<>(orderedRoots.size());
        for (int i = 0; i < orderedRoots.size(); i++) {
            Path rootPath = orderedRoots.get(i);
            boolean isPrimary = i == 0;
            String summary = isPrimary ? "" : summarizeSingleRoot(rootPath, perExtraBudget);
            entries.add(new RootEntry(aliases.get(i), normalizeDisplayPath(rootPath), isPrimary, summary));
        }
        return entries;
    }

    private static String summarizeSingleRoot(Path rootPath, int charBudget) {
        try {
            int mapBudget = Math.max(RepoMapBuilder.MIN_MAX_CHARS, charBudget);
            String compactMap = new RepoMapBuilder(new PathValidator(rootPath)).buildCompactMap(mapBudget);
            if (compactMap != null && !compactMap.isBlank() && !compactMap.startsWith("ERROR:")) {
                return truncateAtLineBoundary(compactMap.strip(), charBudget);
            }
        } catch (RuntimeException scanError) {
            LOGGER.debug("生成额外根目录 {} 的紧凑 RepoMap 失败，回退顶层目录列表", rootPath, scanError);
        }
        return buildTopLevelFallback(rootPath, charBudget);
    }

    private static String buildTopLevelFallback(Path rootPath, int charBudget) {
        List<String> names = listSortedTopEntries(rootPath);
        if (names.isEmpty()) {
            return "(empty directory)";
        }
        String summary = "Top entries: " + String.join(", ", names);
        return truncateAtLineBoundary(summary, charBudget);
    }

    private static List<String> listSortedTopEntries(Path rootPath) {
        try (Stream<Path> listing = Files.list(rootPath)) {
            return listing.map(entry -> formatTopEntry(entry)).filter(name -> !name.startsWith("."))
                .sorted(String::compareTo).limit(MAX_FALLBACK_ENTRIES).toList();
        } catch (IOException ioError) {
            LOGGER.debug("读取目录 {} 顶层条目失败", rootPath, ioError);
            return List.of();
        }
    }

    private static String formatTopEntry(Path entry) {
        String name = entry.getFileName() == null ? "" : entry.getFileName().toString();
        return Files.isDirectory(entry) ? name + "/" : name;
    }

    private static String buildPathHintsHeader(List<Path> orderedRoots, List<String> aliases) {
        StringBuilder header = new StringBuilder("[Multi-Root Workspace]\n");
        header.append("Path rules: primary root uses relative paths; extra roots require absolute paths.\n");
        for (int i = 0; i < orderedRoots.size(); i++) {
            String role = i == 0 ? "primary" : "extra";
            header.append("- ").append(aliases.get(i)).append(" [").append(role).append("]: ")
                .append(normalizeDisplayPath(orderedRoots.get(i))).append('\n');
        }
        return header.toString().stripTrailing();
    }

    private static String renderWithinBudget(String pathHintsHeader, List<RootEntry> entries, int budget) {
        if (pathHintsHeader.length() >= budget) {
            return truncateAtLineBoundary(pathHintsHeader, budget);
        }
        StringBuilder output = new StringBuilder(pathHintsHeader);
        for (RootEntry entry : entries) {
            if (entry.isPrimary() || entry.compactMap().isBlank()) {
                continue;
            }
            String section =
                "\n\n### Extra Root: " + entry.alias() + " (" + entry.normalizedPath() + ")\n" + entry.compactMap();
            int remaining = budget - output.length();
            if (remaining <= 40) {
                break;
            }
            output.append(section.length() <= remaining ? section : truncateAtLineBoundary(section, remaining));
        }
        return output.toString();
    }

    private static List<String> assignDeterministicAliases(List<Path> orderedRoots) {
        Map<String, Integer> usedCounts = new HashMap<>();
        List<String> aliases = new ArrayList<>(orderedRoots.size());
        for (Path root : orderedRoots) {
            String baseName = extractBaseName(root);
            int count = usedCounts.merge(baseName, 1, Integer::sum);
            aliases.add(count == 1 ? baseName : baseName + "-" + count);
        }
        return aliases;
    }

    private static String extractBaseName(Path root) {
        Path fileName = root.getFileName();
        if (fileName == null || fileName.toString().isBlank()) {
            return "root";
        }
        return fileName.toString().strip();
    }

    private static int computePerRootBudget(int totalBudget, int headerLength, int extraCount) {
        int remaining = Math.max(240, totalBudget - headerLength - extraCount * 80);
        return Math.max(240, remaining / Math.max(1, extraCount));
    }

    private static int normalizeBudget(int rawBudget) {
        if (rawBudget <= 0) {
            return DEFAULT_MAX_CHARS;
        }
        return Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, rawBudget));
    }

    private static String normalizeDisplayPath(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private static String truncateAtLineBoundary(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int cut = Math.max(0, maxChars - 1);
        int lastNewline = text.lastIndexOf('\n', cut);
        if (lastNewline > maxChars / 2) {
            return text.substring(0, lastNewline);
        }
        return text.substring(0, cut);
    }
}
