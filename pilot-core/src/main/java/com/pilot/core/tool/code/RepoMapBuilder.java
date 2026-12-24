package com.pilot.core.tool.code;

import com.pilot.core.tool.code.RepoMapRanker.RankedFile;
import com.pilot.core.tool.code.RepoMapWorkspaceScanner.ScanOutcome;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.util.List;
import java.util.Set;

/**
 * 轻量本地 Repo Map 构建入口：串联工作区多模块均衡扫描、跨文件符号引用热度排序与预算渲染，
 * 在显式字符预算内输出 100% 确定性、缓存稳定的仓库代码骨架图
 */
public class RepoMapBuilder {

    public static final int DEFAULT_MAX_CHARS = 3_600; // 标准代码骨架默认字符预算
    public static final int COMPACT_MAX_CHARS = 2_200; // 紧凑架构 Repo Map 默认字符预算
    public static final int MIN_MAX_CHARS = 500; // 允许的最小字符预算
    public static final int MAX_MAX_CHARS = 16_000; // 允许的最大字符预算

    private static final int MAX_SCAN_FILES = 4_000; // 默认最多扫描的源码文件数

    private final PathValidator paths; // 工作区路径校验器
    private final RepoMapCache cache; // 单文件增量解析缓存
    private final int maxScanFiles; // 单次构建允许扫描的最大文件数

    public RepoMapBuilder(PathValidator paths) {
        this(paths, RepoMapCache.shared(), MAX_SCAN_FILES);
    }

    RepoMapBuilder(PathValidator paths, RepoMapCache cache) {
        this(paths, cache, MAX_SCAN_FILES);
    }

    RepoMapBuilder(PathValidator paths, RepoMapCache cache, int maxScanFiles) {
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.cache = Checks.isNotNull(cache, "解析缓存不能为空");
        this.maxScanFiles = Math.max(10, maxScanFiles);
    }

    /**
     * 生成 100% 确定性、缓存稳定的紧凑多模块架构 Repo Map（默认 2200 字符）
     */
    public String buildCompactMap() {
        return buildCompactMap(COMPACT_MAX_CHARS);
    }

    /**
     * 生成指定字符预算内的紧凑多模块架构 Repo Map，输出按路径/路由严格排序以稳定 Prompt Cache 前缀
     */
    public String buildCompactMap(int maxChars) {
        int budget = maxChars <= 0 ? COMPACT_MAX_CHARS : Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, maxChars));
        ScanOutcome outcome = RepoMapWorkspaceScanner.scanWorkspace(paths, cache, maxScanFiles, "", "");
        if (outcome.getError() != null) {
            return outcome.getError();
        }
        if (outcome.getScanned().isEmpty() && !outcome.getArchitecture().hasSignals()) {
            return "";
        }
        List<RankedFile> ranked = RepoMapRanker.rankFiles(outcome.getScanned());
        return RepoMapRenderer.renderCompactMap(
                outcome.getArchitecture(), ranked, outcome.getScanned().size(), budget, outcome.isCapped());
    }

    /**
     * 生成标准模式（mode=map）仓库代码骨架，支持子目录与 glob 过滤
     */
    public String build(String scopePath, String glob, int maxChars) {
        // 1. 夹紧字符预算并扫描目标范围内的源码文件与架构快照
        int budget = maxChars <= 0 ? DEFAULT_MAX_CHARS : Math.max(MIN_MAX_CHARS, Math.min(MAX_MAX_CHARS, maxChars));
        ScanOutcome outcome = RepoMapWorkspaceScanner.scanWorkspace(paths, cache, maxScanFiles, scopePath, glob);
        if (outcome.getError() != null) {
            return outcome.getError();
        }
        if (outcome.getScanned().isEmpty()) {
            return "未在目标范围内发现可提取骨架的源码文件"
                    + (outcome.isCapped() ? "（已达扫描上限，请传 path 或 glob 缩小范围）" : "。");
        }

        // 2. 按跨文件引用热度排序并在字符预算内渲染代码骨架
        List<RankedFile> ranked = RepoMapRanker.rankFiles(outcome.getScanned());
        if (ranked.isEmpty()) {
            return "已扫描 " + outcome.getScanned().size() + " 个源码文件，但未提取到结构符号，请直接用 search_text 或 read_file。";
        }
        return RepoMapRenderer.renderMap(
                ranked, outcome.getArchitecture(), outcome.getScanned().size(), budget, outcome.isCapped());
    }

    static RepoMapCache.ParsedContent parseFile(String ext, byte[] bytes) {
        return RepoMapIdentifierScanner.parseFile(ext, bytes);
    }

    static boolean canSkipReferenceScan(RepoMapCache.ParsedFile parsed, String symbol) {
        return RepoMapIdentifierScanner.canSkipReferenceScan(parsed, symbol);
    }

    static Set<String> extractIdentifiers(String content, String ext) {
        return RepoMapIdentifierScanner.extractIdentifiers(content, ext);
    }

    static List<FileOutline.Symbol> selectSymbols(List<FileOutline.Symbol> symbols, int[] refs, int limit) {
        return RepoMapRanker.selectSymbols(symbols, refs, limit);
    }

    static boolean isTestPath(String displayPath) {
        return RepoMapRanker.isTestPath(displayPath);
    }
}
