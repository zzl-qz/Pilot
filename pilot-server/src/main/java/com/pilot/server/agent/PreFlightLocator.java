package com.pilot.server.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorHits;
import com.pilot.server.agent.PreFlightModels.AnchorKind;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.ScanState;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

import lombok.extern.slf4j.Slf4j;

/**
 * 模型第一次开始找文件前，先用用户给出的路径、报错和业务词在本地试着找一遍。
 * 这里只给出待确认的位置。没找到可靠线索或用完时间，主任务仍可按原来的方式继续。
 */
@Slf4j
class PreFlightLocator {

    static final long DEFAULT_SOFT_BUDGET_MS = 900L; // Stage1 软预算（毫秒）
    static final long DEFAULT_HARD_BUDGET_MS = 1_200L; // 全流程硬预算（毫秒）
    static final int DEFAULT_MAX_CANDIDATES = 8; // 默认返回候选文件上限
    static final int MAX_RENDER_CHARS = 1_600; // 尾部候选块渲染最大字符数
    static final int MAX_ANCHORS = 10; // 单轮最多检索的锚点数
    static final int MAX_DOMAIN_TERMS = 8; // 纯中文模式最多抽取的领域词数
    static final int MAX_FILES_PER_ANCHOR = 20; // 普通锚点允许命中的最大文件数（DF 上限）
    static final int MAX_FILES_PER_DOMAIN_TERM = 30; // 中文领域词允许命中的最大文件数（DF 上限）
    static final int MIN_SCORE = 50; // 候选文件入选最低得分门槛
    static final int STAGE1_NATIVE_CONCURRENCY = 6; // Stage1 原生并行批处理最大并发度
    static final String SKIP_INVALID_WORKSPACE = "invalid_workspace"; // 跳过原因：无效工作区
    static final String SKIP_TRIVIAL_INPUT = "trivial_input"; // 跳过原因：寒暄或过短输入
    static final String SKIP_NO_ANCHORS = "no_anchors"; // 跳过原因：未抽出可检索锚点
    static final String SKIP_TIMEOUT = "timeout"; // 跳过原因：预算超时未出结果
    static final String SKIP_LOW_CONFIDENCE = "low_confidence"; // 跳过原因：纯语义置信门禁弃权
    static final String SKIP_BELOW_THRESHOLD = "below_threshold"; // 跳过原因：候选得分未达入选门槛

    record Candidate(String displayPath, int score, String reason) {
    }

    record Result(List<Candidate> candidates, long elapsedMs, int anchorCount, boolean timedOut, String skipReason,
        List<String> recommendedChecks) {
        Result(List<Candidate> candidates, long elapsedMs, int anchorCount, boolean timedOut, String skipReason) {
            this(candidates, elapsedMs, anchorCount, timedOut, skipReason, List.of());
        }

        static Result empty(long elapsedMs, int anchorCount, boolean timedOut, String skipReason) {
            return new Result(List.of(), elapsedMs, anchorCount, timedOut, skipReason, List.of());
        }

        boolean hasCandidates() {
            return !candidates.isEmpty();
        }

        Set<String> candidatePaths() {
            LinkedHashSet<String> paths = new LinkedHashSet<>();
            for (Candidate candidate : candidates) {
                paths.add(candidate.displayPath());
            }
            return Set.copyOf(paths);
        }

        /** 渲染为尾部非持久化候选块，严格控制在 MAX_RENDER_CHARS 字符以内。 */
        String renderBlock() {
            if (candidates.isEmpty()) {
                return "";
            }
            String header = "<candidate-targets status=\"unverified-hypothesis\">\n"
                + "以下是按当前任务关键词自动初筛的候选定位点（仅为初始假设，需先 read_file 验证；若方向不符可按扩展条件重新检索）：\n";
            String footer = "</candidate-targets>";
            StringBuilder out = new StringBuilder(header);
            int added = 0;
            // 每次多放一条都要给结尾留出位置，不能把最后一条路径截成两半。
            for (Candidate candidate : candidates) {
                String line = "- " + candidate.displayPath() + "（" + candidate.reason() + "）\n";
                if (out.length() + line.length() + footer.length() > MAX_RENDER_CHARS) {
                    break;
                }
                out.append(line);
                added++;
            }
            // 连一个候选都放不下时，不发只有标题和建议命令的空提示。
            if (added == 0) return "";
            appendRecommendedChecks(out, footer);
            out.append(footer);
            return out.toString();
        }

        /** 推荐检查放在候选文件之后，有余量才附上。 */
        private void appendRecommendedChecks(StringBuilder out, String footer) {
            if (recommendedChecks == null || recommendedChecks.isEmpty()) return;
            String checkLine = "- 推荐定向检查：" + String.join("、", recommendedChecks) + "\n";
            if (out.length() + checkLine.length() + footer.length() <= MAX_RENDER_CHARS) out.append(checkLine);
        }
    }

    private final boolean allowRipgrep; // 是否允许调用原生/rg/git 等高速后端
    private final long softBudgetMs; // 软预算时长（毫秒）
    private final long hardBudgetMs; // 硬预算时长（毫秒）
    private final int maxCandidates; // 最多返回候选数量
    private final PreFlightPathScanner pathScanner; // 路径与类型定义名扫描器
    private final PreFlightNativeSearcher nativeSearcher; // 两阶段原生并行检索器

    PreFlightLocator() {
        this(true, DEFAULT_SOFT_BUDGET_MS, DEFAULT_HARD_BUDGET_MS, DEFAULT_MAX_CANDIDATES,
            PreFlightNativeSearcher.DEFAULT_NATIVE_FILE_SEARCHER);
    }

    PreFlightLocator(boolean allowRipgrep, long softBudgetMs, long hardBudgetMs, int maxCandidates) {
        this(allowRipgrep, softBudgetMs, hardBudgetMs, maxCandidates,
            PreFlightNativeSearcher.DEFAULT_NATIVE_FILE_SEARCHER);
    }

    PreFlightLocator(boolean allowRipgrep, long softBudgetMs, long hardBudgetMs, int maxCandidates,
        Function<PilotNativeSearch.FilesSearchSpec, Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher) {
        this.allowRipgrep = allowRipgrep;
        this.softBudgetMs = Math.max(20L, softBudgetMs);
        this.hardBudgetMs = Math.max(this.softBudgetMs, hardBudgetMs);
        this.maxCandidates = Math.max(1, Math.min(10, maxCandidates));
        this.pathScanner = new PreFlightPathScanner(allowRipgrep, this.softBudgetMs);
        this.nativeSearcher = new PreFlightNativeSearcher(nativeFileSearcher);
    }

    /** 先按用户描述缩小项目范围，再找可能相关的文件，证据太弱时宁可不给建议。 */
    Result locate(Path workspaceRoot, PathValidator validator, String queryText, Set<String> excludePaths) {
        long startedNs = System.nanoTime();
        if (workspaceRoot == null || validator == null || !Files.isDirectory(validator.root())) {
            return Result.empty(0L, 0, false, SKIP_INVALID_WORKSPACE);
        }
        String query = queryText == null ? "" : queryText.strip();
        if (PreFlightAnchorExtractor.isTrivialInput(query)) {
            return Result.empty(elapsedMs(startedNs), 0, false, SKIP_TRIVIAL_INPUT);
        }

        // 先看用户点名了哪个子项目。只知道目录却没有可查的词，还没法推荐具体文件。
        Path root = validator.root();
        WorkspaceScope scope = PreFlightScopeResolver.resolveWorkspaceScope(root, query);
        List<Anchor> anchors = PreFlightAnchorExtractor.extractAnchors(query, scope);
        boolean hasSearchableAnchor = anchors.stream().anyMatch(a -> a.getKind() != AnchorKind.SCOPE_DIR);
        if (anchors.isEmpty() || !hasSearchableAnchor) {
            return Result.empty(elapsedMs(startedNs), anchors.size(), false, SKIP_NO_ANCHORS);
        }

        // 先找文件名，再查内容。碰到翻译文案时，还可以沿着翻译键找到引用它的代码。
        Set<String> excluded = PreFlightAnchorExtractor.normalizeExcluded(excludePaths);
        long softDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(softBudgetMs);
        long hardDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(hardBudgetMs);
        ScanState state = new ScanState();
        ScanContext base = new ScanContext(root, validator, excluded, softDeadline, state, scope);
        pathScanner.locatePathAndStemAnchors(base, anchors, startedNs);
        int linked = locateContentAnchors(base, anchors, hardDeadline);
        int totalAnchors = anchors.size() + linked;

        // 只靠业务词猜测时，命中太分散就停下。有把握了再沿引用多查一层，选出相关检查脚本。
        if (!state.isStrongAnchorMatched() && !PreFlightScorer.passesPureSemanticGate(state.getScores(), excluded)) {
            return Result.empty(elapsedMs(startedNs), totalAnchors, state.isTimedOut(),
                state.isTimedOut() ? SKIP_TIMEOUT : SKIP_LOW_CONFIDENCE);
        }
        PreFlightScopeResolver.expandOneHopImports(base, hardDeadline);
        List<Candidate> ranked = PreFlightScorer.rankCandidates(state.getScores(), state.getReasons(), excluded,
            anchors, scope, maxCandidates);
        long elapsed = elapsedMs(startedNs);
        if (ranked.isEmpty()) {
            return Result.empty(elapsed, totalAnchors, state.isTimedOut(),
                state.isTimedOut() ? SKIP_TIMEOUT : SKIP_BELOW_THRESHOLD);
        }
        List<String> checks = PreFlightScopeResolver.matchTargetedChecks(root, query, ranked, scope);
        log.debug("Pre-flight 定位完成: elapsedMs={}, anchors={}, candidates={}", elapsed, totalAnchors, ranked.size());
        return new Result(ranked, elapsed, totalAnchors, state.isTimedOut(), "", checks);
    }

    static List<Anchor> extractAnchors(String query) {
        return PreFlightAnchorExtractor.extractAnchors(query, WorkspaceScope.NONE);
    }

    /** 第一轮搜原文，时间和名额有余时再追一轮翻译键等关联线索。 */
    private int locateContentAnchors(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        List<Anchor> content = anchors.stream()
            .filter(a -> a.getKind() != AnchorKind.PATH && a.getKind() != AnchorKind.SCOPE_DIR).toList();
        if (content.isEmpty() || System.nanoTime() >= hardDeadline) {
            return 0;
        }
        Map<String, Anchor> keys = new LinkedHashMap<>();
        PreFlightScorer.scoreContentHits(base, content, findContent(base, content, hardDeadline), keys);
        // 只沿已命中的文案键查一层引用，沿用本轮的时间和锚点上限
        if (keys.isEmpty() || anchors.size() >= MAX_ANCHORS || System.nanoTime() >= base.getDeadline()) {
            return 0;
        }
        List<Anchor> linked =
            keys.values().stream().filter(key -> !anchors.contains(key)).limit(MAX_ANCHORS - anchors.size()).toList();
        if (linked.isEmpty()) {
            return 0;
        }
        PreFlightScorer.scoreContentHits(base, linked, findContent(base, linked, hardDeadline), keys);
        return linked.size();
    }

    /** 依次尝试本机搜索、命令行工具和直接读文件。 */
    private Map<String, AnchorHits> findContent(ScanContext base, List<Anchor> contentAnchors, long hardDeadline) {
        Map<String, AnchorHits> hitsByAnchor =
            allowRipgrep && nativeSearcher.isNativeSearchAvailable() && System.nanoTime() < hardDeadline
                ? nativeSearcher.search(base, contentAnchors, hardDeadline) : null;
        // 返回空集合表示认真查过但没有命中，只有没能执行搜索才换下一种。
        if (hitsByAnchor == null && allowRipgrep && System.nanoTime() < hardDeadline) {
            hitsByAnchor = PreFlightFallbackSearcher.runRipgrepBatch(base, contentAnchors, hardDeadline);
        }
        if (hitsByAnchor == null && allowRipgrep && Files.exists(base.getRoot().resolve(".git"))
            && System.nanoTime() < hardDeadline) {
            hitsByAnchor = PreFlightFallbackSearcher.runGitGrepBatch(base, contentAnchors, hardDeadline);
        }
        // 前面几次共用一个截止时间，不能每换一种方式都从头计时。
        if (hitsByAnchor == null && System.nanoTime() < hardDeadline) {
            hitsByAnchor = PreFlightFallbackSearcher.fallbackContentScan(base, contentAnchors, hardDeadline);
        }
        return hitsByAnchor == null ? Map.of() : hitsByAnchor;
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs));
    }
}
