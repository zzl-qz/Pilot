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

import com.pilot.core.tool.code.RepoMapBuilder;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.util.Copies;

import lombok.extern.slf4j.Slf4j;

/**
 * 多根工作区联合紧凑 RepoMap 与跨根路径提示生成器：按严格字典序为每个额外根目录分配均衡字符预算，
 * 输出确定性、预算可控的多根骨架摘要；单根工作区或带 AgentScope 隔离时返回空结果
 */
@Slf4j
public final class MultiRootWorkspaceBrief {

    public static final int DEFAULT_MAX_CHARS = 3_000; // 默认总字符预算
    public static final int MIN_MAX_CHARS = 600; // 允许的最小字符预算
    public static final int MAX_MAX_CHARS = 12_000; // 允许的最大字符预算

    private static final int MAX_FALLBACK_ENTRIES = 8; // RepoMap 失败时顶层目录回退列表上限

    /**
     * 单个根目录的展示条目（主根不重复生成骨架，额外根携带预算裁剪后的紧凑 RepoMap）
     */
    public record RootEntry(String alias, String normalizedPath, boolean isPrimary, String compactMap) {
        /** 规整别名与路径首尾空白，避免拼接摘要时出现空指针 */
        public RootEntry {
            alias = Copies.trimmed(alias);
            normalizedPath = Copies.trimmed(normalizedPath);
            compactMap = Copies.text(compactMap);
        }
    }

    /**
     * 多根工作区摘要构建结果；单根或不可用场景直接返回 EMPTY
     */
    public record BriefResult(boolean isMultiRoot, List<RootEntry> roots, String renderedText) {
        public static final BriefResult EMPTY = new BriefResult(false, List.of(), ""); // 单根或跳过生成时的空结果哨兵

        /** 冻结根目录列表并兜底文本字段 */
        public BriefResult {
            roots = Copies.list(roots);
            renderedText = Copies.text(renderedText);
        }
    }

    private MultiRootWorkspaceBrief() {
    }

    /**
     * 基于项目绑定的文件夹列表生成多根工作区摘要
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
     * 基于路径校验器生成多根工作区摘要；带 AgentScope 隔离时拒绝暴露额外根目录
     */
    public static BriefResult buildForValidator(PathValidator validator, int totalCharBudget) {
        if (validator == null || validator.scope() != null || validator.roots().size() < 2) {
            return BriefResult.EMPTY;
        }
        List<Path> extras = validator.roots().subList(1, validator.roots().size());
        return build(validator.root(), extras, totalCharBudget);
    }

    /**
     * 为主根与额外根目录集合生成确定性、字典序稳定且总预算可控的多根 RepoMap 摘要
     */
    public static BriefResult build(Path primaryRoot, List<Path> extraRoots, int totalCharBudget) {
        // 没有额外根目录就直接跳过，单根工作区走常规 RepoMap 即可
        if (primaryRoot == null || extraRoots == null || extraRoots.isEmpty()) {
            return BriefResult.EMPTY;
        }

        // 先把主目录解析成真实存在的目录，再过滤出真实可见的根目录集合（防失效路径或重复指向同一目录）
        Path resolvedPrimary = RealPaths.directory(primaryRoot);
        if (resolvedPrimary == null) {
            return BriefResult.EMPTY;
        }
        List<Path> visible = RealPaths.visible(resolvedPrimary, extraRoots, true);
        if (visible.size() < 2) {
            return BriefResult.EMPTY;
        }

        // 按规范路径字典序排好额外根目录，确保同一组目录每次生成的提示词顺序完全稳定
        int budget = normalizeBudget(totalCharBudget);
        List<Path> sortedExtras = visible.subList(1, visible.size()).stream()
            .sorted(Comparator.comparing(MultiRootWorkspaceBrief::normalizeDisplayPath)).toList();
        return assembleMultiRootBrief(resolvedPrimary, sortedExtras, budget);
    }

    /**
     * 串联别名分配、路径规则头、单根骨架扫描与总预算拼装
     */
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

    /**
     * 构造全部根目录条目；主根留空（主提示词已有完整 RepoMap），只为额外根目录生成紧凑骨架
     */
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

    /**
     * 为单个额外根目录生成紧凑 RepoMap；扫不出代码骨架或报错时平滑退化为顶层目录列表
     */
    private static String summarizeSingleRoot(Path rootPath, int charBudget) {
        try {
            int mapBudget = Math.max(RepoMapBuilder.MIN_MAX_CHARS, charBudget);
            String compactMap = new RepoMapBuilder(new PathValidator(rootPath)).buildCompactMap(mapBudget);
            if (compactMap != null && !compactMap.isBlank() && !compactMap.startsWith("ERROR:")) {
                return truncateAtLineBoundary(compactMap.strip(), charBudget);
            }
        } catch (RuntimeException scanError) {
            log.debug("生成额外根目录 {} 的紧凑 RepoMap 失败，回退顶层目录列表", rootPath, scanError);
        }
        return buildTopLevelFallback(rootPath, charBudget);
    }

    /**
     * RepoMap 不可用时的兜底摘要：列出顶层非隐藏文件/目录名
     */
    private static String buildTopLevelFallback(Path rootPath, int charBudget) {
        List<String> names = listSortedTopEntries(rootPath);
        if (names.isEmpty()) {
            return "(empty directory)";
        }
        String summary = "Top entries: " + String.join(", ", names);
        return truncateAtLineBoundary(summary, charBudget);
    }

    /**
     * 读取目录顶层非隐藏条目并按字典序取前 N 个，读盘失败时吞掉异常返回空列表
     */
    private static List<String> listSortedTopEntries(Path rootPath) {
        try (Stream<Path> listing = Files.list(rootPath)) {
            return listing.map(MultiRootWorkspaceBrief::formatTopEntry).filter(name -> !name.startsWith("."))
                .sorted(String::compareTo).limit(MAX_FALLBACK_ENTRIES).toList();
        } catch (IOException ioError) {
            log.debug("读取目录 {} 顶层条目失败", rootPath, ioError);
            return List.of();
        }
    }

    /**
     * 格式化顶层条目名，子目录补斜杠便于模型一眼区分目录与文件
     */
    private static String formatTopEntry(Path entry) {
        String name = entry.getFileName() == null ? "" : entry.getFileName().toString();
        return Files.isDirectory(entry) ? name + "/" : name;
    }

    /**
     * 拼出多根路径规则头：明确告知模型主根用相对路径、额外根必须写绝对路径
     */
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

    /**
     * 在总字符预算内按顺序拼装路径规则头与各个额外根目录骨架，避免撑爆系统提示词
     */
    private static String renderWithinBudget(String pathHintsHeader, List<RootEntry> entries, int budget) {
        // 规则头自己都已经到预算上限了，直接按行截断返回
        if (pathHintsHeader.length() >= budget) {
            return truncateAtLineBoundary(pathHintsHeader, budget);
        }

        // 依次追加额外根目录区块；剩余空间不足 40 字符就立刻收手，免得拼出半截没意义的标题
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

    /**
     * 为有序根目录分配确定性别名：默认取目录名，重名时依次补 -2、-3 后缀区分
     */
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

    /**
     * 提取路径末级目录名，根盘符拿不到文件名时统一兜底叫 root
     */
    private static String extractBaseName(Path root) {
        Path fileName = root.getFileName();
        if (fileName == null || fileName.toString().isBlank()) {
            return "root";
        }
        return fileName.toString().strip();
    }

    /**
     * 扣掉头部和每块标题预留开销后，把剩余预算均摊给各个额外根目录（保底 240 字符）
     */
    private static int computePerRootBudget(int totalBudget, int headerLength, int extraCount) {
        int remaining = Math.max(240, totalBudget - headerLength - extraCount * 80);
        return Math.max(240, remaining / Math.max(1, extraCount));
    }

    /**
     * 把外部传入的字符预算夹紧到 [MIN_MAX_CHARS, MAX_MAX_CHARS]，非正数走默认值
     */
    private static int normalizeBudget(int rawBudget) {
        if (rawBudget <= 0) {
            return DEFAULT_MAX_CHARS;
        }
        return Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, rawBudget));
    }

    /**
     * 转为统一正斜杠的绝对规范路径，保证跨平台展示和字典序排序一致
     */
    private static String normalizeDisplayPath(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /**
     * 按字符上限截断文本：尽量退回到最近的换行边界切，避免把一行代码拦腰斩断
     */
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
