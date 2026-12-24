package com.pilot.core.tool.code;

import com.pilot.core.tool.code.RepoArchitectureScanner.ArchSnapshot;
import com.pilot.core.tool.code.RepoArchitectureScanner.FrontendEntry;
import com.pilot.core.tool.code.RepoArchitectureScanner.RouteRecord;
import com.pilot.core.tool.code.RepoMapRanker.RankedFile;
import com.pilot.core.util.Texts;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Repo Map 预算渲染器：按显式字符预算确定性渲染标准代码骨架与紧凑架构地图，多模块场景按模块轮询避免单一子应用独占版面
 */
final class RepoMapRenderer {

    private static final int MAX_SIGNATURE_CHARS = 80; // 骨架单条符号签名截断长度
    private static final int TOP_RANK_CUTOFF = 12; // 前 N 个高热文件放宽展示符号上限
    private static final int TOP_FILE_MAX_SYMBOLS = 8; // 高热文件最多展示符号数
    private static final int REGULAR_FILE_MAX_SYMBOLS = 4; // 普通文件最多展示符号数
    private static final int HEADER_AND_FOOTER_RESERVE = 180; // 头尾摘要预留字符数
    private static final int EMBEDDED_ARCH_MIN_BUDGET = 900; // 嵌入模块/路由/前端头部的最低字符预算
    private static final int MAX_COMPACT_ENTRYPOINTS = 8; // 紧凑地图最多展示的入口文件数
    private static final int MAX_COMPACT_ROUTES = 18; // 紧凑地图最多展示的路由条数
    private static final int MAX_COMPACT_CORE_FILES = 14; // 紧凑地图最多展示的核心符号文件数

    private RepoMapRenderer() {
    }

    /**
     * 渲染标准模式（mode=map）仓库代码骨架，严格不超过 budget 字符
     */
    static String renderMap(List<RankedFile> ranked, ArchSnapshot arch, int totalScanned, int budget, boolean capped) {
        // 1. 预算足够时先扣出最多 1/3 版面放模块/入口/路由/前端头，剩余预算给核心文件符号列表
        String archHeader = budget >= EMBEDDED_ARCH_MIN_BUDGET
                ? renderEmbeddedHeader(arch, Math.min(900, budget / 3))
                : "";
        int bodyLimit = Math.max(200, budget - HEADER_AND_FOOTER_RESERVE - archHeader.length());
        StringBuilder body = new StringBuilder();
        int shownFiles = 0;

        // 2. 按热度依次塞入文件块：完整块放不下就退化成单行紧凑摘要，至少保证第 1 个文件能截断展示
        for (int rank = 0; rank < ranked.size(); rank++) {
            RankedFile file = ranked.get(rank);
            int maxSyms = rank < TOP_RANK_CUTOFF ? TOP_FILE_MAX_SYMBOLS : REGULAR_FILE_MAX_SYMBOLS;
            String block = formatFileBlock(file, maxSyms);
            if (body.length() + block.length() <= bodyLimit) {
                body.append(block);
                shownFiles++;
                continue;
            }
            String compact = formatCompactLine(file);
            if (body.length() + compact.length() <= bodyLimit) {
                body.append(compact);
                shownFiles++;
                continue;
            }
            if (shownFiles == 0) {
                int avail = Math.max(80, bodyLimit);
                body.append(block, 0, Math.min(block.length(), avail));
                shownFiles = 1;
            }
            break;
        }

        // 3. 拼好总览头、架构头、正文和省略目录分布尾注
        String header = "仓库代码骨架（共扫描 " + totalScanned + " 个源码文件，按跨文件引用热度展示前 " + shownFiles + " 个"
                + (capped ? "，已达扫描上限" : "") + "，预算 " + budget + " 字符）：";
        StringBuilder out = new StringBuilder(
                Math.min(budget, header.length() + archHeader.length() + body.length() + 160));
        out.append(header).append(archHeader).append(body);
        appendOmittedFooter(out, ranked, shownFiles, budget);
        return out.toString();
    }

    /** 在剩余预算内追加被省略文件的目录分布提示，放不下完整分布就退化为极短计数尾注 */
    private static void appendOmittedFooter(StringBuilder out, List<RankedFile> ranked, int shownFiles, int budget) {
        int omitted = ranked.size() - shownFiles;
        if (omitted <= 0) return;
        String dist = summarizeOmittedDirs(ranked.subList(shownFiles, ranked.size()));
        String footer = "\n… 其余 " + omitted + " 个源码文件已省略" + (dist.isEmpty() ? "" : "（分布：" + dist + "）")
                + "，可传 path/glob 缩小范围或调大 max_chars";
        if (out.length() + footer.length() <= budget) {
            out.append(footer);
            return;
        }
        String shortFooter = "\n… 其余 " + omitted + " 个文件已省略";
        if (out.length() + shortFooter.length() <= budget) out.append(shortFooter);
    }

    /**
     * 渲染紧凑多模块架构 Repo Map，按严格顺序输出以保持 Prompt Cache 前缀稳定
     */
    static String renderCompactMap(ArchSnapshot snapshot, List<RankedFile> ranked, int totalScanned, int budget,
                                   boolean capped) {
        // 固定按 Modules -> Entrypoints -> Routes -> Frontend -> Core Symbols 顺序在预算内逐段追加
        StringBuilder out = new StringBuilder(Math.min(budget, 2_400));
        out.append("# Repo Map (").append(totalScanned).append(" files)");
        if (capped) {
            out.append(" (partial; scope with code_symbol path=...)");
        }
        if (!snapshot.getModules().isEmpty()) {
            appendWithinBudget(out, "\nModules: " + String.join(", ", snapshot.getModules()), budget);
        }
        appendSection(out, "\nEntrypoints:", formatEntrypoints(snapshot.getEntrypoints()), budget);
        appendSection(out, "\nRoutes:", formatRoutes(snapshot.getRoutes()), budget);
        appendSection(out, "\nFrontend:", formatFrontend(snapshot.getFrontendEntries(), snapshot.getModules()), budget);
        appendSection(out, "\nCore Symbols:", formatCoreFiles(ranked, snapshot.getModules(), MAX_COMPACT_CORE_FILES),
                budget);
        return out.toString();
    }

    /** 提取前 limit 个不重复的非空符号名，用于前端入口和紧凑核心符号展示 */
    static List<String> topSymbolNames(List<FileOutline.Symbol> symbols, int limit) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (FileOutline.Symbol sym : symbols) {
            if (sym.getName() == null || sym.getName().isBlank()) continue;
            names.add(sym.getName());
            if (names.size() >= limit) break;
        }
        return List.copyOf(names);
    }

    /** 在标准骨架顶部嵌入模块、入口、路由和前端入口摘要（预算太小时直接省略） */
    private static String renderEmbeddedHeader(ArchSnapshot snapshot, int sectionBudget) {
        // 按模块 -> 入口 -> 路由 -> 前端顺次塞进 sectionBudget，每项独立控预算
        if (!snapshot.hasSignals() || sectionBudget < 160) return "";
        StringBuilder out = new StringBuilder(Math.min(sectionBudget, 900));
        if (!snapshot.getModules().isEmpty()) {
            appendWithinBudget(out, "\n[模块] " + String.join(", ", snapshot.getModules()), sectionBudget);
        }
        if (!snapshot.getEntrypoints().isEmpty()) {
            appendInlineList(out, "\n[入口] ", snapshot.getEntrypoints(), 4, sectionBudget);
        }
        if (!snapshot.getRoutes().isEmpty()) {
            appendCompactLines(out, "\n[路由]", formatRoutes(snapshot.getRoutes()), 8, sectionBudget);
        }
        appendEmbeddedFrontend(out, snapshot, sectionBudget);
        return out.toString();
    }

    private static void appendEmbeddedFrontend(StringBuilder out, ArchSnapshot snapshot, int sectionBudget) {
        if (snapshot.getFrontendEntries().isEmpty()) return;
        List<FrontendEntry> selected = roundRobinByModule(
                snapshot.getFrontendEntries(), FrontendEntry::getDisplayPath, snapshot.getModules(), 6);
        List<String> frontItems = new ArrayList<>(selected.size());
        for (FrontendEntry entry : selected) {
            frontItems.add(entry.getDisplayPath());
        }
        appendInlineList(out, "\n[前端] ", frontItems, 6, sectionBudget);
    }

    /** 把单个高热文件渲染成“文件路径 + 精选前 maxSymbols 个符号行”的多行块 */
    private static String formatFileBlock(RankedFile file, int maxSymbols) {
        List<FileOutline.Symbol> picked = RepoMapRanker.selectSymbols(file.getSymbols(), file.getSymbolRefs(), maxSymbols);
        StringBuilder block = new StringBuilder();
        block.append('\n').append(file.getDisplayPath());
        for (FileOutline.Symbol sym : picked) {
            block.append('\n').append(sym.isNested() ? "    " : "  ").append('L').append(sym.getLine()).append(": ")
                    .append(Texts.oneLine(sym.getLabel(), MAX_SIGNATURE_CHARS));
        }
        if (file.getSymbols().size() > picked.size()) {
            block.append("\n  … +").append(file.getSymbols().size() - picked.size()).append(" 符号");
        }
        return block.toString();
    }

    /** 预算吃紧时把单个文件压缩成“路径 + 首要符号 + 剩余数量”单行 */
    private static String formatCompactLine(RankedFile file) {
        FileOutline.Symbol primary = RepoMapRanker.selectSymbols(file.getSymbols(), file.getSymbolRefs(), 1).getFirst();
        String extra = file.getSymbols().size() > 1 ? " (+" + (file.getSymbols().size() - 1) + ")" : "";
        return "\n" + file.getDisplayPath() + ": L" + primary.getLine() + " "
                + Texts.oneLine(primary.getLabel(), 48) + extra;
    }

    /** 统计被省略文件在各顶层目录的分布，挑文件数最多的前 4 个目录提示给模型 */
    private static String summarizeOmittedDirs(List<RankedFile> omitted) {
        // 按一级目录汇总省略文件数
        Map<String, Integer> counts = new HashMap<>();
        for (RankedFile file : omitted) {
            String path = file.getDisplayPath();
            int slash = path.indexOf('/');
            String top = slash > 0 ? path.substring(0, slash) + "/" : ".";
            counts.merge(top, 1, Integer::sum);
        }

        // 按数量降序、目录名升序取 Top 4 拼成简短分布串
        List<Map.Entry<String, Integer>> topDirs = counts.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .limit(4)
                .toList();
        List<String> parts = new ArrayList<>(topDirs.size());
        for (Map.Entry<String, Integer> entry : topDirs) {
            parts.add(entry.getKey() + " " + entry.getValue());
        }
        return String.join("、", parts);
    }

    private static List<String> formatEntrypoints(List<String> entrypoints) {
        int limit = Math.min(entrypoints.size(), MAX_COMPACT_ENTRYPOINTS);
        List<String> lines = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            lines.add("  " + entrypoints.get(i));
        }
        return lines;
    }

    /** 按路径/动词/文件/行号确定性排序并格式化 HTTP 路由清单（最多展示 18 条） */
    private static List<String> formatRoutes(List<RouteRecord> routes) {
        // 先确定性排序，保证同一仓库多次生成路由列表顺序完全一致
        List<RouteRecord> sorted = new ArrayList<>(routes);
        sorted.sort(Comparator.comparing(RouteRecord::getPath)
                .thenComparing(RouteRecord::getHttpMethod)
                .thenComparing(RouteRecord::getDisplayPath)
                .thenComparingInt(RouteRecord::getLine));

        // 拼成 "GET /api/foo -> handler (File.java:L12)"，超上限补省略行数
        int limit = Math.min(sorted.size(), MAX_COMPACT_ROUTES);
        List<String> lines = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            RouteRecord r = sorted.get(i);
            String handler = r.getHandlerName().isEmpty() ? "" : " -> " + r.getHandlerName();
            lines.add("  " + r.getHttpMethod() + " " + r.getPath() + handler + " (" + r.getDisplayPath() + ":L"
                    + r.getLine() + ")");
        }
        if (sorted.size() > limit) {
            lines.add("  ... +" + (sorted.size() - limit) + " routes");
        }
        return lines;
    }

    private static List<String> formatFrontend(List<FrontendEntry> entries, List<String> modules) {
        List<FrontendEntry> picked = roundRobinByModule(
                entries, FrontendEntry::getDisplayPath, modules, RepoArchitectureScanner.MAX_FRONTEND);
        List<String> lines = new ArrayList<>(picked.size());
        for (FrontendEntry entry : picked) {
            String syms = entry.getTopSymbols().isEmpty() ? "" : " (" + String.join(", ", entry.getTopSymbols()) + ")";
            lines.add("  " + entry.getDisplayPath() + syms);
        }
        return lines;
    }

    /** 过滤测试文件后按模块轮询挑选核心业务文件，每个文件列前 4 个热门符号名 */
    private static List<String> formatCoreFiles(List<RankedFile> ranked, List<String> modules, int limit) {
        // 排除测试文件和无符号文件，再按模块轮询避免大模块独占 Core Symbols
        List<RankedFile> eligible = new ArrayList<>();
        for (RankedFile file : ranked) {
            if (!RepoMapRanker.isTestPath(file.getDisplayPath()) && !file.getSymbols().isEmpty()) {
                eligible.add(file);
            }
        }
        List<RankedFile> picked = roundRobinByModule(eligible, RankedFile::getDisplayPath, modules, limit);

        // 每个文件挑出最热门的 4 个符号名拼成单行
        List<String> lines = new ArrayList<>(picked.size());
        for (RankedFile file : picked) {
            List<String> names = topSymbolNames(
                    RepoMapRanker.selectSymbols(file.getSymbols(), file.getSymbolRefs(), 4), 4);
            if (!names.isEmpty()) {
                lines.add("  " + file.getDisplayPath() + ": " + String.join(", ", names));
            }
        }
        return lines;
    }

    /** 多模块场景按所属模块分桶后逐轮各取 1 条，保证每个子模块都能分到展示版面 */
    private static <T> List<T> roundRobinByModule(List<T> items, Function<T, String> pathFn, List<String> modules,
                                                  int limit) {
        if (modules == null || modules.size() < 2 || items.size() <= 1) {
            return items.size() <= limit ? items : items.subList(0, limit);
        }
        Map<String, List<T>> buckets = new LinkedHashMap<>();
        for (T item : items) {
            buckets.computeIfAbsent(owningModule(pathFn.apply(item), modules), ignored -> new ArrayList<>()).add(item);
        }
        List<T> out = new ArrayList<>(Math.min(items.size(), limit));
        for (int round = 0; out.size() < limit; round++) {
            if (!collectRoundRobinSlice(buckets.values(), round, out, limit)) break;
        }
        return out;
    }

    private static <T> boolean collectRoundRobinSlice(Iterable<List<T>> buckets, int round, List<T> out, int limit) {
        boolean progressed = false;
        for (List<T> bucket : buckets) {
            if (round >= bucket.size()) continue;
            out.add(bucket.get(round));
            progressed = true;
            if (out.size() >= limit) break;
        }
        return progressed;
    }

    /** 找出路径归属的最长匹配模块前缀（支持嵌套模块目录） */
    private static String owningModule(String displayPath, List<String> modules) {
        String best = "";
        for (String mod : modules) {
            if ((displayPath.equals(mod) || displayPath.startsWith(mod + "/")) && mod.length() > best.length()) {
                best = mod;
            }
        }
        return best;
    }

    /** 在字符预算内整体追加一个带标题的分段；若一行正文都放不下则连标题一起省略，避免留下空标题 */
    private static void appendSection(StringBuilder out, String title, List<String> lines, int budget) {
        if (lines.isEmpty() || out.length() + title.length() + 16 > budget) {
            return;
        }

        // 先往临时 buffer 塞能放下的行，确认至少塞进 1 行才真正拼到主输出里
        int added = 0;
        StringBuilder section = new StringBuilder(title);
        for (String line : lines) {
            if (out.length() + section.length() + 1 + line.length() > budget) {
                break;
            }
            section.append('\n').append(line);
            added++;
        }
        if (added > 0) {
            out.append(section);
        }
    }

    private static void appendCompactLines(StringBuilder out, String title, List<String> lines, int maxItems,
                                           int budget) {
        int limit = Math.min(lines.size(), maxItems);
        appendSection(out, title, lines.subList(0, limit), budget);
    }

    private static void appendInlineList(StringBuilder out, String prefix, List<String> items, int maxItems,
                                         int budget) {
        if (items.isEmpty()) {
            return;
        }
        int limit = Math.min(items.size(), maxItems);
        String suffix = items.size() > limit ? " (+" + (items.size() - limit) + ")" : "";
        appendWithinBudget(out, prefix + String.join(", ", items.subList(0, limit)) + suffix, budget);
    }

    private static void appendWithinBudget(StringBuilder out, String text, int budget) {
        if (out.length() + text.length() <= budget) {
            out.append(text);
        }
    }
}
