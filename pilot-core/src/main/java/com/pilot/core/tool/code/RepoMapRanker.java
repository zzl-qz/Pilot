package com.pilot.core.tool.code;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Repo Map 跨文件引用热度排序器：按 O(N) 符号定义-引用频次、架构角色加权与路径角色倍率计算文件及符号优先级
 */
final class RepoMapRanker {

    private static final int MAX_DEF_FILES_FOR_REF = 5; // 同名定义超过该文件数视为通用词，不计引用加权

    /**
     * 已完成解析的单文件快照
     */
    @Getter
    static class ScannedFile {

        private final String displayPath; // 相对路径（统一斜杠）
        private final int depth; // 目录层级深度
        private final List<FileOutline.Symbol> symbols; // 结构符号列表
        private final Set<String> identifiers; // 代码标识符集合
        private final List<RouteExtractor.RouteEndpoint> routes; // HTTP 路由列表
        private final Set<RouteExtractor.ArchRole> roles; // 架构角色集合

        ScannedFile(String displayPath, int depth, List<FileOutline.Symbol> symbols, Set<String> identifiers,
                    List<RouteExtractor.RouteEndpoint> routes, Set<RouteExtractor.ArchRole> roles) {
            this.displayPath = displayPath;
            this.depth = depth;
            this.symbols = symbols;
            this.identifiers = identifiers;
            this.routes = routes;
            this.roles = roles;
        }
    }

    /**
     * 按引用热度完成评分后的文件条目
     */
    @Getter
    static class RankedFile {

        private final String displayPath; // 相对路径
        private final List<FileOutline.Symbol> symbols; // 文件内符号列表
        private final int[] symbolRefs; // 与 symbols 等长的跨文件被引用计数
        private final double score; // 综合热度得分

        RankedFile(String displayPath, List<FileOutline.Symbol> symbols, int[] symbolRefs, double score) {
            this.displayPath = displayPath;
            this.symbols = symbols;
            this.symbolRefs = symbolRefs;
            this.score = score;
        }
    }

    /**
     * 倒排定义索引中的单个符号定义指向
     */
    @Getter
    private static class DefRef {

        private final int fileIndex; // 所属文件下标
        private final int symbolIndex; // 文件内符号下标
        private final double weight; // 定义类型权重

        private DefRef(int fileIndex, int symbolIndex, double weight) {
            this.fileIndex = fileIndex;
            this.symbolIndex = symbolIndex;
            this.weight = weight;
        }
    }

    private RepoMapRanker() {
    }

    /**
     * 对扫描到的源码文件计算跨文件引用热度并按确定性规则（分数降序 + 路径字典序）排序
     */
    static List<RankedFile> rankFiles(List<ScannedFile> files) {
        int n = files.size();
        Map<String, List<DefRef>> defIndex = new HashMap<>();
        int[] typeCounts = new int[n];
        int[][] symbolRefCounts = new int[n][];

        // 1. 构建全仓符号定义倒排表
        for (int fileIdx = 0; fileIdx < n; fileIdx++) {
            List<FileOutline.Symbol> symbols = files.get(fileIdx).getSymbols();
            symbolRefCounts[fileIdx] = new int[symbols.size()];
            indexFileDefinitions(fileIdx, symbols, typeCounts, defIndex);
        }

        // 2. 遍历各文件标识符累积跨文件引用得分与独立引用者数量
        double[] rawRefScores = new double[n];
        int[] distinctReferrers = new int[n];
        int[] lastReferrer = new int[n];
        Arrays.fill(lastReferrer, -1);

        for (int f = 0; f < n; f++) {
            double callerWeight = isTestPath(files.get(f).getDisplayPath()) ? 0.25 : 1.0;
            for (String token : files.get(f).getIdentifiers()) {
                applyTokenReferences(f, callerWeight, defIndex.get(token), rawRefScores, symbolRefCounts,
                        distinctReferrers, lastReferrer);
            }
        }

        // 3. 结合架构角色加成、路径倍率与目录深度计算最终排序
        List<RankedFile> ranked = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ScannedFile file = files.get(i);
            if (file.getSymbols().isEmpty()) continue;
            double archBonus = architectureBonus(file);
            double base = Math.log1p(rawRefScores[i]) * 10.0 + Math.min(distinctReferrers[i], 50) * 0.5
                    + Math.min(typeCounts[i], 6) * 0.8 + Math.min(file.getSymbols().size(), 8) * 0.15 + archBonus;
            double score = base * pathRoleMultiplier(file.getDisplayPath()) / (1.0 + 0.03 * file.getDepth());
            ranked.add(new RankedFile(file.getDisplayPath(), file.getSymbols(), symbolRefCounts[i], score));
        }
        ranked.sort(Comparator.comparingDouble(RankedFile::getScore).reversed()
                .thenComparing(RankedFile::getDisplayPath));
        return ranked;
    }

    /** 把单个文件的所有符号注册进全局定义倒排表；同文件重名符号只留权重最高的（类型 > 顶层函数 > 嵌套方法） */
    private static void indexFileDefinitions(int fileIdx, List<FileOutline.Symbol> symbols, int[] typeCounts,
                                             Map<String, List<DefRef>> defIndex) {
        // 先按文件内去重并挑最高权重（防止重载方法把同一文件的引用计数刷爆）
        Map<String, DefRef> perFileDefs = new HashMap<>();
        for (int symIdx = 0; symIdx < symbols.size(); symIdx++) {
            FileOutline.Symbol sym = symbols.get(symIdx);
            boolean isType = FileOutline.isTypeKind(sym.getKind());
            if (isType) typeCounts[fileIdx]++;
            String name = normalizeSymbolName(sym.getName());
            if (name.length() < (isType ? 3 : 4)
                    || RepoMapIdentifierScanner.STOP_IDENTIFIERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            double weight = isType ? 3.0 : (sym.isNested() ? 0.75 : 1.5);
            DefRef existing = perFileDefs.get(name);
            if (existing == null || weight > existing.getWeight()) {
                perFileDefs.put(name, new DefRef(fileIdx, symIdx, weight));
            }
        }

        // 合入全仓倒排表，供第二趟遍历标识符做 O(1) 反查
        for (Map.Entry<String, DefRef> entry : perFileDefs.entrySet()) {
            defIndex.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>(2)).add(entry.getValue());
        }
    }

    /** 把单个引用词的热度分加到对应定义文件上：跳过自引用和定义超过 5 个文件的泛滥词 */
    private static void applyTokenReferences(int callerIdx, double callerWeight, List<DefRef> defs,
                                             double[] rawRefScores, int[][] symbolRefCounts,
                                             int[] distinctReferrers, int[] lastReferrer) {
        if (defs == null || defs.size() > MAX_DEF_FILES_FOR_REF) return;
        for (DefRef def : defs) {
            int target = def.getFileIndex();
            if (target == callerIdx) continue;
            rawRefScores[target] += def.getWeight() * callerWeight;
            symbolRefCounts[target][def.getSymbolIndex()]++;
            if (lastReferrer[target] == callerIdx) continue;
            lastReferrer[target] = callerIdx;
            distinctReferrers[target]++;
        }
    }

    /**
     * 在单文件内按顶层类型优先与被引用次数挑选前 limit 个符号，并按原文件行号顺序返回
     */
    static List<FileOutline.Symbol> selectSymbols(List<FileOutline.Symbol> symbols, int[] refs, int limit) {
        if (symbols.size() <= limit) {
            return symbols;
        }

        // 1. 按“顶层类型 -> 跨文件被引用次数 -> 非嵌套优先 -> 行号”排优先级
        List<Integer> indices = new ArrayList<>(symbols.size());
        for (int i = 0; i < symbols.size(); i++) {
            indices.add(i);
        }
        indices.sort((a, b) -> {
            FileOutline.Symbol sa = symbols.get(a);
            FileOutline.Symbol sb = symbols.get(b);
            boolean ta = FileOutline.isTypeKind(sa.getKind()) && !sa.isNested();
            boolean tb = FileOutline.isTypeKind(sb.getKind()) && !sb.isNested();
            if (ta != tb) {
                return ta ? -1 : 1;
            }
            int refCmp = Integer.compare(refs[b], refs[a]);
            if (refCmp != 0) {
                return refCmp;
            }
            if (sa.isNested() != sb.isNested()) {
                return sa.isNested() ? 1 : -1;
            }
            return Integer.compare(sa.getLine(), sb.getLine());
        });

        // 2. 截出前 limit 个后按原文件行号重新排回自然阅读顺序
        List<Integer> chosen = new ArrayList<>(indices.subList(0, limit));
        chosen.sort(Integer::compareTo);
        List<FileOutline.Symbol> result = new ArrayList<>(chosen.size());
        for (int idx : chosen) {
            result.add(symbols.get(idx));
        }
        return result;
    }

    /** 计算相对路径的斜杠层级深度，用于给过深的边角文件轻微降权 */
    static int directoryDepth(String displayPath) {
        int depth = 0;
        for (int i = 0; i < displayPath.length(); i++) {
            if (displayPath.charAt(i) == '/') {
                depth++;
            }
        }
        return depth;
    }

    /** 判断路径是不是测试代码（覆盖 Java/Kotlin/TS/JS/Go/Python 主流命名惯例） */
    static boolean isTestPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String name = slash < 0 ? lower : lower.substring(slash + 1);
        return lower.contains("/test/") || lower.startsWith("test/") || lower.contains("/tests/")
                || lower.startsWith("tests/") || lower.contains("/__tests__/") || name.endsWith("test.java")
                || name.endsWith("tests.java") || name.endsWith("test.kt") || name.endsWith(".test.ts")
                || name.endsWith(".test.tsx") || name.endsWith(".spec.ts") || name.endsWith(".spec.tsx")
                || name.endsWith(".test.js") || name.endsWith(".spec.js") || name.endsWith("_test.go")
                || name.startsWith("test_");
    }

    /** 给 Controller、应用入口和 Service 文件额外加分，测试文件不享受架构加分 */
    private static double architectureBonus(ScannedFile file) {
        if (isTestPath(file.getDisplayPath())) {
            return 0.0;
        }

        // 控制器和启动入口最能代表系统主干，权重略高于普通 Service
        double bonus = 0.0;
        if (file.getRoles().contains(RouteExtractor.ArchRole.CONTROLLER)) {
            bonus += 1.4;
        }
        if (file.getRoles().contains(RouteExtractor.ArchRole.ENTRYPOINT)) {
            bonus += 1.2;
        }
        if (file.getRoles().contains(RouteExtractor.ArchRole.SERVICE)) {
            bonus += 0.6;
        }
        return bonus;
    }

    /** 按目录角色给最终得分乘倍率：主源码目录 1.15x，测试 0.35x，示例/脚本/夹具 0.20x */
    private static double pathRoleMultiplier(String displayPath) {
        // 先压低测试和示例/脚本权重，再抬升 src/core/pkg 等核心生产代码目录
        if (isTestPath(displayPath)) {
            return 0.35;
        }
        String lower = displayPath.toLowerCase(Locale.ROOT);
        if (lower.startsWith("examples/") || lower.startsWith("samples/") || lower.startsWith("scripts/")
                || lower.startsWith("fixtures/") || lower.startsWith("docs/") || lower.contains("/examples/")
                || lower.contains("/fixtures/")) {
            return 0.20;
        }
        if (lower.contains("/src/main/") || lower.startsWith("src/main/") || lower.startsWith("src/")
                || lower.startsWith("core/") || lower.startsWith("pkg/") || lower.startsWith("internal/")
                || lower.startsWith("cmd/") || lower.startsWith("app/") || lower.startsWith("lib/")) {
            return 1.15;
        }
        return 1.0;
    }

    /** 剥掉 C++/Rust 命名空间前缀（::）、限定名点号前缀与泛型参数（<T>），只留裸符号名用于引用匹配 */
    private static String normalizeSymbolName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }

        // 依次截去 :: 前缀、. 前缀和 <...> 泛型后缀，对齐代码调用侧实际书写的标识符
        String name = raw.strip();
        int sep = name.lastIndexOf("::");
        if (sep >= 0 && sep + 2 < name.length()) {
            name = name.substring(sep + 2);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < name.length()) {
            name = name.substring(dot + 1);
        }
        int generic = name.indexOf('<');
        if (generic > 0) {
            name = name.substring(0, generic);
        }
        return name;
    }
}
