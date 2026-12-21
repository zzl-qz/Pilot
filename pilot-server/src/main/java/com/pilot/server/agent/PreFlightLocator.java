package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.file.SearchTool;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

/**
 * 零模型调用、跨平台限时的 Pre-flight 候选目标预定位器。
 *
 * <p>遵循「宁缺毋滥 + Fail-open」原则：只从任务描述抽取高置信路径/标识符/字面量锚点，
 * 单锚点命中过多文件视为泛词丢弃；无高置信命中或超时时返回空结果，绝不阻塞启动或注入噪声。
 */
final class PreFlightLocator {
    private static final Logger log = LoggerFactory.getLogger(PreFlightLocator.class);
    static final long DEFAULT_SOFT_BUDGET_MS = 500L;
    static final long DEFAULT_HARD_BUDGET_MS = 750L;
    static final int DEFAULT_MAX_CANDIDATES = 6;
    static final int MAX_RENDER_CHARS = 1_200;
    static final int MAX_ANCHORS = 10;
    static final int MAX_DOMAIN_TERMS = 8;
    static final int MAX_FILES_PER_ANCHOR = 20;
    static final int MAX_FILES_PER_DOMAIN_TERM = 30;
    static final int MIN_SCORE = 50;
    static final String SKIP_INVALID_WORKSPACE = "invalid_workspace";
    static final String SKIP_TRIVIAL_INPUT = "trivial_input";
    static final String SKIP_NO_ANCHORS = "no_anchors";
    static final String SKIP_TIMEOUT = "timeout";
    static final String SKIP_LOW_CONFIDENCE = "low_confidence";
    static final String SKIP_BELOW_THRESHOLD = "below_threshold";
    private static final int STRONG_ASCII_THRESHOLD = 3;
    private static final int PURE_SEMANTIC_MIN_TOP_SCORE = 70;
    private static final int RARE_DF_THRESHOLD = 5;
    private static final int MIN_RARE_LITERAL_LEN = 4;
    private static final int RARE_LITERAL_BONUS = 20;
    private static final int CONCENTRATION_MAX_FILES = 8;
    private static final double CONCENTRATION_MARGIN = 1.2;
    private static final int COOCCURRENCE_FILE_BONUS = 20;
    private static final int COOCCURRENCE_DIR_BONUS = 8;
    private static final int MAX_DIR_COOCCURRENCE_BONUS = 24;
    private static final double STRUCTURAL_MULTIPLIER = 1.4;
    private static final int RARE_DOMAIN_STRUCTURAL_BONUS = 21;
    private static final int MAX_STAGE1_NATIVE_ANCHORS = 8;
    private static final int STAGE1_NATIVE_CONCURRENCY = 4;
    private static final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> DEFAULT_NATIVE_FILE_SEARCHER = PilotNativeSearch::searchFiles;
    private static final int MAX_STAGE2_CANDIDATE_FILES = 15;
    private static final int PATH_WALK_LIMIT = 3_000;
    private static final int CONTENT_WALK_LIMIT = 1_500;
    private static final long MAX_SCAN_FILE_BYTES = 512 * 1024L;
    private static final int TIER_PATH = 100;
    private static final int TIER_IDENTIFIER = 70;
    private static final int TIER_LITERAL = 50;
    private static final int TIER_DOMAIN_TERM = 35;
    private static final Pattern TRIVIAL_INPUT =
        Pattern.compile("^(?:你好|您好|嗨|hi|hello|ok|okay|好的|好|可以|继续|开始|开始吧|谢谢|thanks|thank you|收到|没问题)[！!。.~～\\s]*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH_OR_FILE = Pattern.compile(
        "(?<![\\w./\\\\-])([\\w.-]++(?:[/\\\\][\\w.-]++)++|[A-Za-z0-9_.-]++\\.(?:java|kt|kts|ts|tsx|js|jsx|mjs|cjs|vue|py|go|rs|md|yml|yaml|json|sql|xml|css|scss|html|sh|cmd|ps1|c|h|cpp))(?:(?:#L?|:|L)([1-9]\\d{0,8}))?(?![\\w.-])");
    private static final Pattern JAVA_FRAME = Pattern
        .compile("\\bat\\s+(?:[\\w.$@-]+/)?([\\w$]++(?:\\.[\\w$<>]++)++)\\(([\\w$]++\\.java):([1-9]\\d{0,8})\\)");
    private static final Pattern CAMEL_IDENTIFIER = Pattern
        .compile("(?<![\\w./\\\\-])([A-Z][a-z0-9]++(?:[A-Z]++[a-z0-9]*+)++|[a-z]++[A-Z][A-Za-z0-9]{2,})(?![\\w-])");
    private static final Pattern DELIMITED_IDENTIFIER =
        Pattern.compile("(?<![\\w./\\\\-])([A-Za-z][A-Za-z0-9]*+(?:[_-][A-Za-z0-9]++)++)(?![\\w-])");
    private static final Pattern ROUTE_ANCHOR =
        Pattern.compile("(?<![\\w])(/[a-zA-Z0-9_-]++(?:/[a-zA-Z0-9_{}:-]++)++)");
    private static final Pattern BACKTICK_OR_QUOTED =
        Pattern.compile("`[^`\\r\\n]{2,80}`|\"[^\"\\r\\n]{2,80}\"|「[^」\\r\\n]{2,80}」|“[^”\\r\\n]{2,80}”");
    private static final Pattern UI_LABEL = Pattern.compile("(?:点击?|按下|选择)\\s*([\\p{IsHan}]{2,12}?)(?:按钮|以后|之后|后|时)");
    private static final Pattern TRANSLATION_ENTRY =
        Pattern.compile("(?:^|[,{])\\s*[\"']?([a-zA-Z][\\w.-]{3,79})[\"']?\\s*[:=]\\s*[\"']?([^\"'\\r\\n,}]{2,80})");
    /** 任务描述中常见的 CLI / Git / 构建 / 静态检查命令字面量，不作为源码内容锚点以免污染候选槽位。 */
    private static final Pattern CLI_OR_BUILD_LITERAL = Pattern.compile(
        "^(?:(?:sh|bash|zsh|cmd|powershell)\\s+)?(?:\\./)?(?:git|mvnw?|npm|pnpm|yarn|npx|node|python3?|pytest|cargo|go|docker|curl|rg|grep|sed|awk|java|javac|jlink)\\b.*"
            + "|^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*(?:\\s.*)?$" + "|^-[a-zA-Z][-a-zA-Z0-9=.:]*$",
        Pattern.CASE_INSENSITIVE);
    private static final Set<String> LINT_OR_GATE_NOISE = Set.of("quality-gate", "high-cyclomatic-complexity",
        "too-many-statements", "long-method", "too-many-parameters", "deep-nesting", "duplicate-code",
        "checkstyle-strict", "spotless-check", "checkstyle-check");
    private static final Set<String> STOP_WORDS = Set.of("error", "config", "service", "controller", "manager",
        "helper", "utils", "index", "main", "test", "tests", "readme", "build", "target", "status", "result", "state",
        "value", "default", "false", "true", "null", "string", "object", "number", "boolean", "button", "input",
        "output", "message", "request", "response", "client", "server", "model", "agent", "pilot", "window", "system",
        "local", "start", "update", "create", "delete", "check", "enable", "disable", "failed", "success", "warning",
        "package", "typescript", "javascript", "springboot", "playwright", "electron", "markdown", "checkstyle",
        "spotless", "eslint", "prettier", "vitest", "webpack", "tsconfig", "localhost");
    private static final Pattern IGNORED_ARTIFACT_TOKEN = Pattern.compile(
        "(?<![\\w./\\\\-])[A-Za-z0-9_./\\\\-]+\\.(?:jar|war|zip|tar|gz|tgz|png|jpe?g|gif|webp|ico|log|lock|map|pdf|dmg|exe)(?![\\w.-])",
        Pattern.CASE_INSENSITIVE);

    record Candidate(String displayPath, int score, String reason) {
    }

    record Result(List<Candidate> candidates, long elapsedMs, int anchorCount, boolean timedOut, String skipReason) {
        static Result empty(long elapsedMs, int anchorCount, boolean timedOut, String skipReason) {
            return new Result(List.of(), elapsedMs, anchorCount, timedOut, skipReason);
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

        /** 渲染为尾部非持久化候选块，严格控制在 {@link #MAX_RENDER_CHARS} 字符以内。 */
        String renderBlock() {
            if (candidates.isEmpty()) {
                return "";
            }
            String header = "<candidate-targets status=\"unverified-hypothesis\">\n"
                + "以下是按当前任务关键词自动初筛的候选定位点（仅为初始假设，需先 read_file 验证；若方向不符可按扩展条件重新检索）：\n";
            String footer = "</candidate-targets>";
            StringBuilder out = new StringBuilder(header);
            int added = 0;
            for (Candidate candidate : candidates) {
                String line = "- " + candidate.displayPath() + "（" + candidate.reason() + "）\n";
                if (out.length() + line.length() + footer.length() > MAX_RENDER_CHARS) {
                    break;
                }
                out.append(line);
                added++;
            }
            if (added == 0) {
                return "";
            }
            out.append(footer);
            return out.toString();
        }
    }

    private enum AnchorKind {
        PATH, IDENTIFIER, LITERAL, DOMAIN_TERM
    }

    private record Anchor(String text, AnchorKind kind, int weight, String line, String groupKey) {
        Anchor(String text, AnchorKind kind, int weight, String line) {
            this(text, kind, weight, line, text.toLowerCase(Locale.ROOT));
        }

        String location() {
            return line == null ? "" : " (L" + line + ")";
        }
    }

    private final boolean allowRipgrep;
    private final long softBudgetMs;
    private final long hardBudgetMs;
    private final int maxCandidates;
    private final Function<PilotNativeSearch.FilesSearchSpec,
        Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher;

    PreFlightLocator() {
        this(true, DEFAULT_SOFT_BUDGET_MS, DEFAULT_HARD_BUDGET_MS, DEFAULT_MAX_CANDIDATES,
            DEFAULT_NATIVE_FILE_SEARCHER);
    }

    PreFlightLocator(boolean allowRipgrep, long softBudgetMs, long hardBudgetMs, int maxCandidates) {
        this(allowRipgrep, softBudgetMs, hardBudgetMs, maxCandidates, DEFAULT_NATIVE_FILE_SEARCHER);
    }

    PreFlightLocator(boolean allowRipgrep, long softBudgetMs, long hardBudgetMs, int maxCandidates,
        Function<PilotNativeSearch.FilesSearchSpec, Optional<List<PilotNativeSearch.FileCount>>> nativeFileSearcher) {
        this.allowRipgrep = allowRipgrep;
        this.softBudgetMs = Math.max(20L, softBudgetMs);
        this.hardBudgetMs = Math.max(this.softBudgetMs, hardBudgetMs);
        this.maxCandidates = Math.max(1, Math.min(8, maxCandidates));
        this.nativeFileSearcher = nativeFileSearcher == null ? DEFAULT_NATIVE_FILE_SEARCHER : nativeFileSearcher;
    }

    private static final class ScanState {
        boolean timedOut;
        boolean strongAnchorMatched;
        final Map<String, Integer> scores = new LinkedHashMap<>();
        final Map<String, LinkedHashSet<String>> reasons = new LinkedHashMap<>();
    }

    private record ScanContext(Path root, PathValidator validator, Set<String> excluded, long deadline,
        ScanState state) {
    }

    Result locate(Path workspaceRoot, PathValidator validator, String queryText, Set<String> excludePaths) {
        long startedNs = System.nanoTime();
        if (workspaceRoot == null || validator == null || !Files.isDirectory(validator.root())) {
            return Result.empty(0L, 0, false, SKIP_INVALID_WORKSPACE);
        }
        String query = queryText == null ? "" : queryText.strip();
        if (query.length() < 6 || TRIVIAL_INPUT.matcher(query).matches()) {
            return Result.empty(elapsedMs(startedNs), 0, false, SKIP_TRIVIAL_INPUT);
        }
        List<Anchor> anchors = extractAnchors(query);
        if (anchors.isEmpty()) {
            return Result.empty(elapsedMs(startedNs), 0, false, SKIP_NO_ANCHORS);
        }
        Path root = validator.root();
        Set<String> excluded = normalizeExcluded(excludePaths);
        long softDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(softBudgetMs);
        long hardDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(hardBudgetMs);
        ScanState state = new ScanState();
        ScanContext base = new ScanContext(root, validator, excluded, softDeadline, state);
        locatePathAndStemAnchors(base, anchors, startedNs);
        int linked = locateContentAnchors(base, anchors, hardDeadline);
        int totalAnchors = anchors.size() + linked;
        if (!state.strongAnchorMatched && !passesPureSemanticGate(state.scores, excluded)) {
            return Result.empty(elapsedMs(startedNs), totalAnchors, state.timedOut,
                state.timedOut ? SKIP_TIMEOUT : SKIP_LOW_CONFIDENCE);
        }
        List<Candidate> ranked = rankCandidates(state.scores, state.reasons, excluded, anchors);
        long elapsed = elapsedMs(startedNs);
        if (ranked.isEmpty()) {
            return Result.empty(elapsed, totalAnchors, state.timedOut,
                state.timedOut ? SKIP_TIMEOUT : SKIP_BELOW_THRESHOLD);
        }
        return new Result(ranked, elapsed, totalAnchors, state.timedOut, "");
    }

    private void locatePathAndStemAnchors(ScanContext base, List<Anchor> anchors, long startedNs) {
        // 1. Tier 1 路径与文件名匹配 + Tier 2 类型标识符的精确定义文件名匹配（如 GoalExecutionPolicy -> GoalExecutionPolicy.java）
        List<Anchor> unresolvedFileNames = new ArrayList<>();
        List<Anchor> stemAnchors = new ArrayList<>();
        for (Anchor anchor : anchors) {
            if (anchor.kind() == AnchorKind.PATH) {
                if (!tryResolveDirectPath(base, anchor)) {
                    unresolvedFileNames.add(anchor);
                }
            } else if (anchor.kind() == AnchorKind.IDENTIFIER && looksLikeTypeStem(anchor.text())) {
                stemAnchors.add(anchor);
            }
        }
        if ((!unresolvedFileNames.isEmpty() || !stemAnchors.isEmpty()) && System.nanoTime() < base.deadline()) {
            long pathCapMs = Math.min(200L, Math.max(40L, softBudgetMs / 2));
            long pathDeadline = Math.min(base.deadline(), startedNs + TimeUnit.MILLISECONDS.toNanos(pathCapMs));
            ScanContext scan =
                new ScanContext(base.root(), base.validator(), base.excluded(), pathDeadline, base.state());
            scanFileNames(scan, unresolvedFileNames, stemAnchors);
        }
    }

    private int locateContentAnchors(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        List<Anchor> content = anchors.stream().filter(a -> a.kind() != AnchorKind.PATH).toList();
        if (content.isEmpty() || System.nanoTime() >= hardDeadline) {
            return 0;
        }
        Map<String, Anchor> keys = new LinkedHashMap<>();
        scoreContentHits(base, content, findContent(base, content, hardDeadline), keys);
        // 只沿已命中的文案键查一层引用，沿用本轮的时间和锚点上限。
        if (keys.isEmpty() || anchors.size() >= MAX_ANCHORS || System.nanoTime() >= base.deadline()) {
            return 0;
        }
        List<Anchor> linked =
            keys.values().stream().filter(key -> !anchors.contains(key)).limit(MAX_ANCHORS - anchors.size()).toList();
        if (linked.isEmpty()) {
            return 0;
        }
        scoreContentHits(base, linked, findContent(base, linked, hardDeadline), keys);
        return linked.size();
    }

    private Map<String, AnchorHits> findContent(ScanContext base, List<Anchor> contentAnchors, long hardDeadline) {
        Map<String, AnchorHits> hitsByAnchor =
            allowRipgrep && isNativeSearchAvailable() && System.nanoTime() < hardDeadline
                ? runNativeTwoStageSearch(base, contentAnchors, hardDeadline) : null;
        if (hitsByAnchor == null && allowRipgrep && System.nanoTime() < hardDeadline) {
            hitsByAnchor = runRipgrepBatch(base.root(), base.validator(), contentAnchors, hardDeadline, base.state());
        }
        if (hitsByAnchor == null && allowRipgrep && Files.exists(base.root().resolve(".git"))
            && System.nanoTime() < hardDeadline) {
            hitsByAnchor = runGitGrepBatch(base.root(), base.validator(), contentAnchors, hardDeadline, base.state());
        }
        if (hitsByAnchor == null && System.nanoTime() < hardDeadline) {
            hitsByAnchor =
                fallbackContentScan(base.root(), base.validator(), contentAnchors, hardDeadline, base.state());
        }
        return hitsByAnchor == null ? Map.of() : hitsByAnchor;
    }

    private List<Candidate> rankCandidates(Map<String, Integer> scores, Map<String, LinkedHashSet<String>> reasons,
        Set<String> excluded, List<Anchor> anchors) {
        // 生产源码在已达标候选中略优于测试/文档，避免多个单测文件挤掉核心实现文件
        for (String path : List.copyOf(scores.keySet())) {
            if (scores.getOrDefault(path, 0) >= MIN_SCORE && !isTestOrDocPath(path)) {
                scores.merge(path, 15, Integer::sum);
            }
        }
        List<Anchor> paths = anchors.stream().filter(a -> a.kind() == AnchorKind.PATH).toList();
        return scores.entrySet().stream()
            .filter(entry -> entry.getValue() >= MIN_SCORE && !excluded.contains(entry.getKey()))
            .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(e -> pathPriority(e.getKey(), paths))
                .thenComparingInt(Map.Entry::getValue).reversed().thenComparing(Map.Entry::getKey))
            .limit(maxCandidates)
            .map(entry -> new Candidate(entry.getKey(), entry.getValue(), formatReasons(reasons.get(entry.getKey()))))
            .toList();
    }

    private static int pathPriority(String display, List<Anchor> paths) {
        int priority = 0;
        for (Anchor path : paths) {
            if (display.equals(path.text())) {
                return 3;
            }
            if (path.line() != null && path.text().contains("/") && display.endsWith("/" + path.text())) {
                priority = isTestOrDocPath(display) ? 1 : 2;
            }
        }
        return priority;
    }

    static List<Anchor> extractAnchors(String query) {
        LinkedHashMap<String, Anchor> found = new LinkedHashMap<>();
        String sanitized = IGNORED_ARTIFACT_TOKEN.matcher(query).replaceAll(" ");
        extractPathAndRouteAnchors(sanitized, found);
        extractIdentifierAnchors(sanitized, found);
        long strongAsciiCount = found.values().stream()
            .filter(a -> a.kind() == AnchorKind.PATH || a.kind() == AnchorKind.IDENTIFIER).count();
        extractQuotedAnchors(query, found);
        if (strongAsciiCount < STRONG_ASCII_THRESHOLD) {
            String unquoted = BACKTICK_OR_QUOTED.matcher(sanitized).replaceAll(" ");
            for (ChineseDomainAnchors.DomainTerm term : ChineseDomainAnchors.extract(unquoted, MAX_DOMAIN_TERMS)) {
                addAnchor(found, term.text(), AnchorKind.DOMAIN_TERM, TIER_DOMAIN_TERM, null, term.groupKey());
            }
        }
        return found.values().stream()
            .sorted(Comparator.comparingInt(Anchor::weight).reversed()
                .thenComparingInt(a -> a.kind() == AnchorKind.DOMAIN_TERM ? 0 : -a.text().length()))
            .limit(MAX_ANCHORS).toList();
    }

    private static void extractPathAndRouteAnchors(String query, Map<String, Anchor> found) {
        Set<Integer> frameFileOffsets = new LinkedHashSet<>();
        Matcher frame = JAVA_FRAME.matcher(query);
        while (frame.find()) {
            String pkgPrefix = javaFramePackagePrefix(frame.group(1));
            if (pkgPrefix.isEmpty()) {
                continue;
            }
            frameFileOffsets.add(frame.start(2));
            String suffix = pkgPrefix.replace('.', '/') + frame.group(2);
            addAnchor(found, suffix, AnchorKind.PATH, TIER_PATH, frame.group(3));
        }
        Matcher pathMatcher = PATH_OR_FILE.matcher(query);
        while (pathMatcher.find()) {
            // 栈帧里的文件名属于该包，不是另外点名的仓库根路径。
            if (frameFileOffsets.contains(pathMatcher.start(1))) {
                continue;
            }
            String rawPath = pathMatcher.group(1);
            if (!hasPathExtension(rawPath)) {
                continue;
            }
            String clean = stripLeadingDotSlash(rawPath.strip().replace('\\', '/'));
            if (clean.length() >= 4 && !isStopWord(clean)) {
                addAnchor(found, clean, AnchorKind.PATH, TIER_PATH, pathMatcher.group(2));
            }
        }
        Matcher routeMatcher = ROUTE_ANCHOR.matcher(query);
        while (routeMatcher.find()) {
            String route = routeMatcher.group(1).strip();
            if (route.length() >= 5 && !route.startsWith("//") && !looksLikeFilePath(route)) {
                addAnchor(found, route, AnchorKind.IDENTIFIER, TIER_IDENTIFIER, null);
            }
        }
    }

    private static void extractIdentifierAnchors(String query, Map<String, Anchor> found) {
        Matcher camelMatcher = CAMEL_IDENTIFIER.matcher(query);
        while (camelMatcher.find()) {
            String id = camelMatcher.group(1);
            if (id.length() >= 6 && !isStopWord(id)) {
                addAnchor(found, id, AnchorKind.IDENTIFIER, TIER_IDENTIFIER, null);
            }
        }
        Matcher delimMatcher = DELIMITED_IDENTIFIER.matcher(query);
        while (delimMatcher.find()) {
            String id = delimMatcher.group(1);
            if (id.length() >= 6 && !isStopWord(id) && !looksLikeVersionOrDate(id) && !looksLikeCliOrGateNoise(id)) {
                addAnchor(found, id, AnchorKind.IDENTIFIER, TIER_IDENTIFIER, null);
            }
        }
    }

    private static void extractQuotedAnchors(String query, Map<String, Anchor> found) {
        Matcher quotedMatcher = BACKTICK_OR_QUOTED.matcher(query);
        while (quotedMatcher.find()) {
            String quoted = quotedMatcher.group();
            String trimmed = quoted.substring(1, quoted.length() - 1).strip();
            if (trimmed.length() < 2 || (trimmed.length() < 4 && !trimmed.matches("\\p{IsHan}+")) || isStopWord(trimmed)
                || looksLikeCliOrGateNoise(trimmed) || isPathOrFileToken(trimmed)) {
                continue;
            }
            if (!trimmed.contains("  ")) {
                addAnchor(found, trimmed, AnchorKind.LITERAL, TIER_LITERAL, null);
            }
        }
        Matcher label = UI_LABEL.matcher(query);
        while (label.find()) {
            addAnchor(found, label.group(1), AnchorKind.LITERAL, TIER_LITERAL, null);
        }
    }

    private static boolean looksLikeCliOrGateNoise(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return LINT_OR_GATE_NOISE.contains(lower) || CLI_OR_BUILD_LITERAL.matcher(text).matches()
            || IGNORED_ARTIFACT_TOKEN.matcher(text).matches();
    }

    private static void addAnchor(Map<String, Anchor> found, String text, AnchorKind kind, int weight, String line) {
        addAnchor(found, text, kind, weight, line, text.toLowerCase(Locale.ROOT));
    }

    private static void addAnchor(Map<String, Anchor> found, String text, AnchorKind kind, int weight, String line,
        String groupKey) {
        String key = text.toLowerCase(Locale.ROOT);
        Anchor existing = found.get(key);
        if (existing == null || existing.weight() < weight || (line != null && existing.line() == null)) {
            found.put(key, new Anchor(text, kind, weight, line, groupKey));
        }
    }

    private boolean tryResolveDirectPath(ScanContext base, Anchor anchor) {
        try {
            PathValidator validator = base.validator();
            Path resolved = validator.resolve(anchor.text());
            if (!Files.isRegularFile(resolved) || Files.isSymbolicLink(resolved) || !validator.allows(resolved)) {
                return false;
            }
            String display = validator.display(resolved);
            if (isSensitivePath(display) || base.excluded().contains(display)) {
                return true;
            }
            base.state().strongAnchorMatched = true;
            base.state().scores.merge(display, TIER_PATH, Integer::sum);
            base.state().reasons.computeIfAbsent(display, ignored -> new LinkedHashSet<>())
                .add("路径精确匹配" + anchor.location());
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static final int MAX_PROCESS_OUTPUT_BYTES = 2 * 1024 * 1024;

    private record PreparedAnchor(Anchor anchor, String lower, boolean hasSlash) {
        static List<PreparedAnchor> prepare(List<Anchor> anchors) {
            return anchors.stream().map(a -> {
                String lower = a.text().toLowerCase(Locale.ROOT);
                return new PreparedAnchor(a, lower, lower.contains("/"));
            }).toList();
        }
    }

    private record FileMatch(int score, List<String> reasons) {
    }

    private void scanFileNames(ScanContext scan, List<Anchor> fileAnchors, List<Anchor> stemAnchors) {
        List<PreparedAnchor> preparedFiles = PreparedAnchor.prepare(fileAnchors);
        List<PreparedAnchor> preparedStems = PreparedAnchor.prepare(stemAnchors);
        if (allowRipgrep && Files.exists(scan.root().resolve(".git"))
            && scanGitFileNames(scan, preparedFiles, preparedStems)) {
            return;
        }
        int[] visited = {0};
        try {
            Files.walkFileTree(scan.root(), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (System.nanoTime() > scan.deadline()) {
                        scan.state().timedOut = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(scan.root())
                        && (attrs.isSymbolicLink() || shouldSkipDirectory(dir.getFileName().toString())
                            || !scan.validator().allowsDirectory(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (System.nanoTime() > scan.deadline()) {
                        scan.state().timedOut = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > PATH_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || !scan.validator().allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = scan.validator().display(file);
                    if (!isSensitivePath(display) && !scan.excluded().contains(display)) {
                        FileMatch match =
                            matchFileAnchors(display, file.getFileName().toString(), preparedFiles, preparedStems);
                        if (match != null) {
                            recordFileMatch(display, match, scan.state());
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // 扫描失败静默降级
        }
    }

    private void recordCandidateRelativePath(ScanContext scan, String rawRelative, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String relative = stripLeadingDotSlash(rawRelative.strip().replace('\\', '/'));
        if (relative.isEmpty()) {
            return;
        }
        int slash = relative.lastIndexOf('/');
        String fileName = slash >= 0 ? relative.substring(slash + 1) : relative;
        FileMatch match = matchFileAnchors(relative, fileName, fileAnchors, stemAnchors);
        if (match == null) {
            return;
        }
        Path resolved;
        try {
            resolved = scan.validator().resolve(relative);
            if (!scan.validator().allows(resolved) || Files.isSymbolicLink(resolved)
                || !Files.isRegularFile(resolved)) {
                return;
            }
        } catch (RuntimeException invalid) {
            return;
        }
        String display = scan.validator().display(resolved);
        if (!isSensitivePath(display) && !scan.excluded().contains(display)) {
            recordFileMatch(display, match, scan.state());
        }
    }

    private boolean scanGitFileNames(ScanContext scan, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        long remainingMs = Math.max(15L, TimeUnit.NANOSECONDS.toMillis(scan.deadline() - System.nanoTime()));
        ProcessBuilder builder = new ProcessBuilder("git", "-c", "core.quotepath=false", "ls-files", "--cached",
            "--others", "--exclude-standard").directory(scan.root().toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureStdoutUtf8(builder, Duration.ofMillis(remainingMs), MAX_PROCESS_OUTPUT_BYTES);
            if (captured.exitCode() != 0) {
                return false;
            }
            for (String rawLine : captured.output().lines().toList()) {
                recordCandidateRelativePath(scan, rawLine, fileAnchors, stemAnchors);
            }
            return true;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException e) {
            scan.state().timedOut = true;
            return false;
        }
    }

    private static FileMatch matchFileAnchors(String display, String fileName, List<PreparedAnchor> fileAnchors,
        List<PreparedAnchor> stemAnchors) {
        String lowerDisplay = display.toLowerCase(Locale.ROOT);
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        String lowerStem = fileStem(lowerName);
        int score = 0;
        List<String> matchedReasons = null;
        for (PreparedAnchor candidate : fileAnchors) {
            boolean matched = candidate.hasSlash()
                ? lowerDisplay.equals(candidate.lower()) || lowerDisplay.endsWith("/" + candidate.lower())
                : lowerName.equals(candidate.lower());
            if (matched) {
                score += candidate.anchor().weight();
                if (matchedReasons == null) {
                    matchedReasons = new ArrayList<>(2);
                }
                matchedReasons.add("文件名匹配 " + candidate.anchor().text() + candidate.anchor().location());
            }
        }
        for (PreparedAnchor candidate : stemAnchors) {
            if (lowerStem.equals(candidate.lower())) {
                score += 90;
                if (matchedReasons == null) {
                    matchedReasons = new ArrayList<>(2);
                }
                matchedReasons.add("定义文件匹配 " + candidate.anchor().text());
            }
        }
        return matchedReasons == null ? null : new FileMatch(score, matchedReasons);
    }

    private static void recordFileMatch(String display, FileMatch match, ScanState state) {
        state.strongAnchorMatched = true;
        state.scores.merge(display, match.score(), Integer::sum);
        state.reasons.computeIfAbsent(display, ignored -> new LinkedHashSet<>()).addAll(match.reasons());
    }

    /** 无 rg 时的 git 仓库高速回落：单进程 git grep -n -F -I，跨 Windows/macOS/Linux 自动跳过二进制与忽略目录。 */
    private Map<String, AnchorHits> runGitGrepBatch(Path root, PathValidator validator, List<Anchor> anchors,
        long hardDeadline, ScanState state) {
        ArrayList<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotepath=false", "--no-pager", "grep", "--no-color", "-n", "-F", "-I"));
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.text());
        }
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        return runLineSearchBatch(builder, validator, 15L, anchors, hardDeadline, state);
    }

    private record ContentHit(int line, String translationKey, boolean structural) {
        static ContentHit from(Anchor anchor, String path, int line, String content, boolean inDocComment) {
            boolean structural = ChineseDomainAnchors.isStructuralHit(path, content, inDocComment);
            if ((anchor.kind() == AnchorKind.LITERAL || anchor.kind() == AnchorKind.DOMAIN_TERM)
                && isTranslationFile(path)) {
                Matcher entry = TRANSLATION_ENTRY.matcher(content);
                while (entry.find()) {
                    if (entry.group(2).strip().equals(anchor.text()) && !isStopWord(entry.group(1))) {
                        return new ContentHit(line, entry.group(1), true);
                    }
                }
            }
            return new ContentHit(line, "", structural);
        }

        boolean betterThan(ContentHit other) {
            if (other == null) {
                return true;
            }
            if (!translationKey.isEmpty() && other.translationKey.isEmpty()) {
                return true;
            }
            return structural && !other.structural;
        }
    }

    private record AnchorHits(int documentFrequency, Map<String, ContentHit> files) {
    }

    private static Map<String, AnchorHits> wrapExactHits(Map<String, Map<String, ContentHit>> rawHits) {
        Map<String, AnchorHits> wrapped = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, ContentHit>> entry : rawHits.entrySet()) {
            Map<String, ContentHit> files = entry.getValue();
            wrapped.put(entry.getKey(), new AnchorHits(effectiveDocumentFrequency(files.keySet()), files));
        }
        return wrapped;
    }

    private static Map<String, AnchorHits> parseLineMatches(PathValidator validator, List<Anchor> anchors,
        String text) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        for (String line : text.lines().toList()) {
            int first = line.indexOf(':');
            int second = first < 0 ? -1 : line.indexOf(':', first + 1);
            if (second < 0) {
                continue;
            }
            String rawFile = stripLeadingDotSlash(line.substring(0, first).replace('\\', '/'));
            int lineNo;
            try {
                lineNo = Integer.parseInt(line.substring(first + 1, second));
            } catch (NumberFormatException ignored) {
                continue;
            }
            recordLineMatch(validator, anchors, hitsByAnchor, rawFile, lineNo, line.substring(second + 1));
        }
        return wrapExactHits(hitsByAnchor);
    }

    private static void recordLineMatch(PathValidator validator, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor, String rawFile, int lineNo, String content) {
        Path resolved;
        try {
            resolved = validator.resolve(rawFile);
            if (!validator.allows(resolved) || Files.isSymbolicLink(resolved)) {
                return;
            }
        } catch (RuntimeException invalid) {
            return;
        }
        String display = validator.display(resolved);
        if (isSensitivePath(display)) {
            return;
        }
        for (Anchor anchor : anchors) {
            if (content.contains(anchor.text())) {
                ContentHit hit = ContentHit.from(anchor, display, lineNo, content, false);
                Map<String, ContentHit> fileMap =
                    hitsByAnchor.computeIfAbsent(anchor.text(), ignored -> new LinkedHashMap<>());
                if (hit.betterThan(fileMap.get(display))) {
                    fileMap.put(display, hit);
                }
            }
        }
    }

    private record Stage1Outcome(boolean available, Set<String> matched, int df) {
        static Stage1Outcome unavailable() {
            return new Stage1Outcome(false, Set.of(), 0);
        }
    }

    private boolean isNativeSearchAvailable() {
        return nativeFileSearcher != DEFAULT_NATIVE_FILE_SEARCHER || PilotNativeLibrary.isAvailable();
    }

    /**
     * 两阶段 Rust 进程内检索：
     * Stage 1 并发执行有界虚拟线程批次调用无截断 {@link PilotNativeSearch#searchFiles} 获取精确 DF，先剔除高频噪声词；
     * Stage 2 仅对初筛 Top 15 候选文件扫描匹配行与结构化上下文，彻底消除大 OR 正则截断悬崖与串行预算饥饿。
     */
    private Map<String, AnchorHits> runNativeTwoStageSearch(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        if (anchors.isEmpty()) {
            return Map.of();
        }
        if (base.validator().scope() != null) {
            return null;
        }
        List<Anchor> stage1Anchors =
            anchors.size() <= MAX_STAGE1_NATIVE_ANCHORS ? anchors : anchors.subList(0, MAX_STAGE1_NATIVE_ANCHORS);
        AtomicReferenceArray<Stage1Outcome> outcomes = runStage1ParallelBatch(base, stage1Anchors);
        if (outcomes == null) {
            return Map.of();
        }
        Map<Anchor, Set<String>> filesByAnchor = new LinkedHashMap<>();
        Map<Anchor, Integer> dfByAnchor = new LinkedHashMap<>();
        boolean nativeSucceeded = false;
        boolean nativeFailed = false;
        for (int i = 0; i < stage1Anchors.size(); i++) {
            Stage1Outcome outcome = outcomes.get(i);
            if (outcome == null) {
                continue;
            }
            if (!outcome.available()) {
                nativeFailed = true;
                continue;
            }
            nativeSucceeded = true;
            Anchor anchor = stage1Anchors.get(i);
            if (!outcome.matched().isEmpty() && outcome.df() <= maxFilesForAnchor(anchor)) {
                filesByAnchor.put(anchor, outcome.matched());
                dfByAnchor.put(anchor, outcome.df());
            }
        }
        if (!nativeSucceeded && nativeFailed) {
            return null;
        }
        if (filesByAnchor.isEmpty()) {
            return Map.of();
        }
        return scanStage2Candidates(base, filesByAnchor, dfByAnchor, hardDeadline);
    }

    private AtomicReferenceArray<Stage1Outcome> runStage1ParallelBatch(ScanContext base, List<Anchor> stage1Anchors) {
        int count = stage1Anchors.size();
        long softDeadline = base.deadline();
        if (System.nanoTime() >= softDeadline) {
            base.state().timedOut = true;
            return new AtomicReferenceArray<>(count);
        }
        int concurrency = Math.min(count, STAGE1_NATIVE_CONCURRENCY);
        AtomicReferenceArray<Stage1Outcome> outcomes = new AtomicReferenceArray<>(count);
        AtomicInteger nextIndex = new AtomicInteger(0);
        AtomicInteger completed = new AtomicInteger(0);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch workersDone = new CountDownLatch(concurrency);
        List<Thread> workers = new ArrayList<>(concurrency);
        for (int w = 0; w < concurrency; w++) {
            Thread worker = Thread.ofVirtual().name("preflight-stage1-", w).start(() -> {
                try {
                    while (!cancelled.get() && System.nanoTime() < softDeadline) {
                        int idx = nextIndex.getAndIncrement();
                        if (idx >= count) {
                            break;
                        }
                        outcomes.set(idx, executeStage1Anchor(base, stage1Anchors.get(idx)));
                        completed.incrementAndGet();
                    }
                } finally {
                    workersDone.countDown();
                }
            });
            workers.add(worker);
        }
        long remainingNs = softDeadline - System.nanoTime();
        boolean finished = false;
        if (remainingNs > 0L) {
            try {
                finished = workersDone.await(remainingNs, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                cancelled.set(true);
                interruptWorkers(workers);
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (!finished || completed.get() < count) {
            cancelled.set(true);
            interruptWorkers(workers);
            base.state().timedOut = true;
        }
        return outcomes;
    }

    private Stage1Outcome executeStage1Anchor(ScanContext base, Anchor anchor) {
        try {
            var spec = new PilotNativeSearch.FilesSearchSpec(base.root(), base.root(),
                escapeRustRegexLiteral(anchor.text()), null, SearchTool.SKIPPED_DIRECTORIES);
            Optional<List<PilotNativeSearch.FileCount>> nativeFiles = nativeFileSearcher.apply(spec);
            if (nativeFiles == null || nativeFiles.isEmpty()) {
                return Stage1Outcome.unavailable();
            }
            Set<String> matched = filterValidNativeFiles(base.validator(), nativeFiles.get());
            if (matched.isEmpty()) {
                return new Stage1Outcome(true, Set.of(), 0);
            }
            return new Stage1Outcome(true, Set.copyOf(matched), effectiveDocumentFrequency(matched));
        } catch (RuntimeException e) {
            log.debug("Stage1 原生锚点检索失败 {}: {}", anchor.text(), e.getMessage());
            return Stage1Outcome.unavailable();
        }
    }

    private static void interruptWorkers(List<Thread> workers) {
        for (Thread worker : workers) {
            worker.interrupt();
        }
    }

    private Set<String> filterValidNativeFiles(PathValidator validator, List<PilotNativeSearch.FileCount> rawFiles) {
        Set<String> matched = new LinkedHashSet<>();
        for (PilotNativeSearch.FileCount entry : rawFiles) {
            String rawFile = stripLeadingDotSlash(entry.path().replace('\\', '/'));
            if (rawFile.isEmpty() || hasSkippedDirectorySegment(rawFile)) {
                continue;
            }
            try {
                Path resolved = validator.resolve(rawFile);
                if (!validator.allows(resolved) || Files.isSymbolicLink(resolved)) {
                    continue;
                }
                String display = validator.display(resolved);
                if (!isSensitivePath(display)) {
                    matched.add(display);
                }
            } catch (RuntimeException e) {
                log.debug("跳过非法原生候选路径 {}: {}", rawFile, e.getMessage());
            }
        }
        return matched;
    }

    private Map<String, AnchorHits> scanStage2Candidates(ScanContext base, Map<Anchor, Set<String>> filesByAnchor,
        Map<Anchor, Integer> dfByAnchor, long hardDeadline) {
        Map<String, List<Anchor>> anchorsByFile = new LinkedHashMap<>();
        for (Map.Entry<Anchor, Set<String>> entry : filesByAnchor.entrySet()) {
            Anchor anchor = entry.getKey();
            for (String path : entry.getValue()) {
                if (!base.excluded().contains(path)) {
                    anchorsByFile.computeIfAbsent(path, ignored -> new ArrayList<>()).add(anchor);
                }
            }
        }
        List<String> topFiles = selectTopStage2Files(anchorsByFile);
        Map<String, Map<String, ContentHit>> lineHits = new LinkedHashMap<>();
        for (String display : topFiles) {
            if (System.nanoTime() >= hardDeadline) {
                base.state().timedOut = true;
                break;
            }
            scanSingleCandidateFile(base.validator(), display, anchorsByFile.get(display), lineHits);
        }
        Map<String, AnchorHits> result = new LinkedHashMap<>();
        for (Map.Entry<Anchor, Integer> entry : dfByAnchor.entrySet()) {
            String text = entry.getKey().text();
            Map<String, ContentHit> hits = lineHits.get(text);
            if (hits != null && !hits.isEmpty()) {
                result.put(text, new AnchorHits(entry.getValue(), hits));
            }
        }
        return result;
    }

    private static List<String> selectTopStage2Files(Map<String, List<Anchor>> anchorsByFile) {
        if (anchorsByFile.size() <= MAX_STAGE2_CANDIDATE_FILES) {
            return List.copyOf(anchorsByFile.keySet());
        }
        Map<String, Integer> roughScores = new HashMap<>(anchorsByFile.size());
        for (Map.Entry<String, List<Anchor>> entry : anchorsByFile.entrySet()) {
            roughScores.put(entry.getKey(), roughFileScore(entry.getKey(), entry.getValue()));
        }
        return anchorsByFile.keySet().stream()
            .sorted(
                Comparator.<String>comparingInt(roughScores::get).reversed().thenComparing(Comparator.naturalOrder()))
            .limit(MAX_STAGE2_CANDIDATE_FILES).toList();
    }

    private static int roughFileScore(String path, List<Anchor> anchors) {
        Map<String, Integer> byGroup = new HashMap<>();
        for (Anchor anchor : anchors) {
            byGroup.merge(anchor.groupKey(), anchor.weight(), Math::max);
        }
        int total = byGroup.values().stream().mapToInt(Integer::intValue).sum();
        if (byGroup.size() >= 2) {
            total += (byGroup.size() - 1) * COOCCURRENCE_FILE_BONUS;
        }
        return isDocOrReportPath(path) ? total : total + 15;
    }

    private static void scanSingleCandidateFile(PathValidator validator, String display, List<Anchor> fileAnchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        try {
            Path file = validator.resolve(display);
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_SCAN_FILE_BYTES) {
                return;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return;
            }
            scanFileLinesForAnchors(display, new String(bytes, StandardCharsets.UTF_8), fileAnchors, hitsByAnchor);
        } catch (IOException | RuntimeException e) {
            log.debug("跳过不可读 Stage2 候选文件 {}: {}", display, e.getMessage());
        }
    }

    private static void scanFileLinesForAnchors(String display, String content, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        boolean inDocComment = false;
        boolean inXmlComment = false;
        int lineNo = 0;
        int pos = 0;
        int length = content.length();
        while (pos <= length) {
            int nextNl = content.indexOf('\n', pos);
            int end = nextNl < 0 ? length : nextNl;
            String line = content.substring(pos, end);
            lineNo++;
            boolean structuralBlock = inDocComment || inXmlComment || line.contains("/**") || line.contains("<!--");
            for (Anchor anchor : anchors) {
                if (line.contains(anchor.text())) {
                    ContentHit hit = ContentHit.from(anchor, display, lineNo, line, structuralBlock);
                    Map<String, ContentHit> fileMap =
                        hitsByAnchor.computeIfAbsent(anchor.text(), ignored -> new LinkedHashMap<>());
                    if (hit.betterThan(fileMap.get(display))) {
                        fileMap.put(display, hit);
                    }
                }
            }
            inDocComment = nextBlockCommentState(inDocComment, line, "/**", "*/");
            inXmlComment = nextBlockCommentState(inXmlComment, line, "<!--", "-->");
            if (nextNl < 0) {
                break;
            }
            pos = nextNl + 1;
        }
    }

    private static boolean nextBlockCommentState(boolean current, String line, String open, String close) {
        int openIdx = line.lastIndexOf(open);
        int closeIdx = line.lastIndexOf(close);
        if (openIdx >= 0 && openIdx > closeIdx) {
            return true;
        }
        if (closeIdx >= 0) {
            return false;
        }
        return current;
    }

    private static boolean hasSkippedDirectorySegment(String relativePath) {
        String[] parts = relativePath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (shouldSkipDirectory(parts[i])) {
                return true;
            }
        }
        return false;
    }

    private static String escapeRustRegexLiteral(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ("\\.+*?()|[]{}^$".indexOf(ch) >= 0) {
                out.append('\\');
            }
            out.append(ch);
        }
        return out.toString();
    }

    /** 单进程调用 rg -F -e 批量检索全部内容锚点，避免 Windows 多次 CreateProcess 开销。 */
    private Map<String, AnchorHits> runRipgrepBatch(Path root, PathValidator validator, List<Anchor> anchors,
        long hardDeadline, ScanState state) {
        ArrayList<String> command = new ArrayList<>(List.of("rg", "--fixed-strings", "--line-number", "--no-heading",
            "--color", "never", "--no-messages", "--with-filename", "--max-count", "25"));
        for (String skipped : SearchTool.SKIPPED_DIRECTORIES) {
            command.add("--glob");
            command.add("!" + skipped + "/**");
        }
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.text());
        }
        command.add("--");
        command.add(".");
        return runLineSearchBatch(new ProcessBuilder(command).directory(root.toFile()), validator, 10L, anchors,
            hardDeadline, state);
    }

    private static Map<String, AnchorHits> runLineSearchBatch(ProcessBuilder builder, PathValidator validator,
        long minBudgetMs, List<Anchor> anchors, long hardDeadline, ScanState state) {
        long remainingMs = Math.max(minBudgetMs, TimeUnit.NANOSECONDS.toMillis(hardDeadline - System.nanoTime()));
        try {
            ProcessSupport.CapturedOutput captured =
                ProcessSupport.captureStdoutUtf8(builder, Duration.ofMillis(remainingMs), MAX_PROCESS_OUTPUT_BYTES);
            if (captured.exitCode() > 1) {
                return null;
            }
            return parseLineMatches(validator, anchors, captured.output());
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (TimeoutException e) {
            state.timedOut = true;
            return Map.of();
        }
    }

    private Map<String, AnchorHits> fallbackContentScan(Path root, PathValidator validator, List<Anchor> anchors,
        long hardDeadline, ScanState state) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        int[] visited = {0};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (System.nanoTime() > hardDeadline) {
                        state.timedOut = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root) && (attrs.isSymbolicLink()
                        || shouldSkipDirectory(dir.getFileName().toString()) || !validator.allowsDirectory(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (System.nanoTime() > hardDeadline) {
                        state.timedOut = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > CONTENT_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || attrs.size() > MAX_SCAN_FILE_BYTES || !validator.allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = validator.display(file);
                    if (!isSensitivePath(display)) {
                        scanFallbackFile(file, display, anchors, hitsByAnchor);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("回退扫描中断: {}", e.getMessage());
        }
        return wrapExactHits(hitsByAnchor);
    }

    private static void scanFallbackFile(Path file, String display, List<Anchor> anchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (Texts.isBinary(bytes)) {
                return;
            }
            String content = new String(bytes, StandardCharsets.UTF_8);
            List<Anchor> matched = null;
            for (Anchor anchor : anchors) {
                Map<String, ContentHit> existing = hitsByAnchor.get(anchor.text());
                if (existing != null && existing.size() > maxFilesForAnchor(anchor)) {
                    continue;
                }
                if (content.contains(anchor.text())) {
                    if (matched == null) {
                        matched = new ArrayList<>(anchors.size());
                    }
                    matched.add(anchor);
                }
            }
            if (matched != null) {
                scanFileLinesForAnchors(display, content, matched, hitsByAnchor);
            }
        } catch (IOException e) {
            log.debug("跳过不可读文件 {}: {}", display, e.getMessage());
        }
    }

    private record MatchedAnchor(Anchor anchor, ContentHit hit, int df) {
    }

    private record GroupHit(int score, String reason, AnchorKind kind) {
    }

    private static void scoreContentHits(ScanContext base, List<Anchor> contentAnchors,
        Map<String, AnchorHits> hitsByAnchor, Map<String, Anchor> keys) {
        Map<String, Anchor> byText = new HashMap<>();
        for (Anchor anchor : contentAnchors) {
            byText.put(anchor.text(), anchor);
        }
        Map<String, List<MatchedAnchor>> matchesByFile = collectFileMatches(base, byText, hitsByAnchor, keys);
        Map<String, Set<String>> fileGroups = new LinkedHashMap<>();
        Map<String, Set<String>> dirGroups = new LinkedHashMap<>();
        for (Map.Entry<String, List<MatchedAnchor>> entry : matchesByFile.entrySet()) {
            String path = entry.getKey();
            Map<String, GroupHit> groups = collapseSemanticGroups(path, entry.getValue());
            int total = 0;
            LinkedHashSet<String> reasonSet =
                base.state().reasons.computeIfAbsent(path, ignored -> new LinkedHashSet<>());
            for (GroupHit groupHit : groups.values()) {
                total += groupHit.score();
                reasonSet.add(groupHit.reason());
            }
            if (groups.size() >= 2) {
                total += (groups.size() - 1) * COOCCURRENCE_FILE_BONUS;
            }
            base.state().scores.merge(path, total, Integer::sum);
            if (!isTestOrDocPath(path)) {
                fileGroups.put(path, groups.keySet());
                String dir = parentDirOf(path);
                if (!dir.isEmpty()) {
                    dirGroups.computeIfAbsent(dir, ignored -> new LinkedHashSet<>()).addAll(groups.keySet());
                }
            }
        }
        applyDirectoryCooccurrenceBonus(base.state().scores, fileGroups, dirGroups);
    }

    private static Map<String, List<MatchedAnchor>> collectFileMatches(ScanContext base, Map<String, Anchor> byText,
        Map<String, AnchorHits> hitsByAnchor, Map<String, Anchor> keys) {
        Map<String, List<MatchedAnchor>> matchesByFile = new LinkedHashMap<>();
        for (Map.Entry<String, AnchorHits> entry : hitsByAnchor.entrySet()) {
            Anchor anchor = byText.get(entry.getKey());
            AnchorHits anchorHits = entry.getValue();
            if (anchor == null || anchorHits == null || anchorHits.files().isEmpty()
                || anchorHits.documentFrequency() > maxFilesForAnchor(anchor)) {
                continue;
            }
            for (Map.Entry<String, ContentHit> fileHit : anchorHits.files().entrySet()) {
                String path = fileHit.getKey();
                if (base.excluded().contains(path)) {
                    continue;
                }
                ContentHit hit = fileHit.getValue();
                if (!hit.translationKey().isEmpty()) {
                    addAnchor(keys, hit.translationKey(), AnchorKind.IDENTIFIER, TIER_IDENTIFIER, null);
                }
                if (anchor.kind() == AnchorKind.IDENTIFIER
                    || isRareCodeLiteral(anchor, path, anchorHits.documentFrequency())) {
                    base.state().strongAnchorMatched = true;
                }
                matchesByFile.computeIfAbsent(path, ignored -> new ArrayList<>())
                    .add(new MatchedAnchor(anchor, hit, anchorHits.documentFrequency()));
            }
        }
        return matchesByFile;
    }

    private static Map<String, GroupHit> collapseSemanticGroups(String path, List<MatchedAnchor> matches) {
        Map<String, GroupHit> grouped = new LinkedHashMap<>();
        for (MatchedAnchor match : matches) {
            String key = resolveSubsumedGroupKey(match, matches);
            int score = singleHitScore(path, match);
            String reason = "命中 " + match.anchor().text() + " (L" + match.hit().line() + ")";
            GroupHit existing = grouped.get(key);
            if (existing == null || score > existing.score()) {
                grouped.put(key, new GroupHit(score, reason, match.anchor().kind()));
            }
        }
        return grouped;
    }

    private static String resolveSubsumedGroupKey(MatchedAnchor current, List<MatchedAnchor> allMatches) {
        String key = current.anchor().groupKey();
        if (current.anchor().kind() != AnchorKind.DOMAIN_TERM) {
            return key;
        }
        String best = key;
        for (MatchedAnchor other : allMatches) {
            if (other.anchor().kind() == AnchorKind.DOMAIN_TERM) {
                String otherKey = other.anchor().groupKey();
                if (otherKey.length() > best.length() && otherKey.contains(best)) {
                    best = otherKey;
                }
            }
        }
        return best;
    }

    private static int singleHitScore(String path, MatchedAnchor match) {
        boolean isDoc = isDocOrReportPath(path);
        boolean isTest = isTestPath(path);
        int baseWeight = isDoc ? Math.max(10, match.anchor().weight() / 3) : match.anchor().weight();
        boolean structuralBoost = match.hit().structural() && !isTest;
        int score = structuralBoost ? (int)Math.round(baseWeight * STRUCTURAL_MULTIPLIER) : baseWeight;
        if (!isDoc && !isTest && match.anchor().kind() == AnchorKind.DOMAIN_TERM && structuralBoost
            && match.df() <= RARE_DF_THRESHOLD) {
            score += RARE_DOMAIN_STRUCTURAL_BONUS;
        }
        if (!isTest && isRareCodeLiteral(match.anchor(), path, match.df())) {
            score += RARE_LITERAL_BONUS;
        }
        return score;
    }

    private static boolean isRareCodeLiteral(Anchor anchor, String path, int df) {
        return anchor.kind() == AnchorKind.LITERAL && anchor.text().length() >= MIN_RARE_LITERAL_LEN
            && df <= RARE_DF_THRESHOLD && !isDocOrReportPath(path);
    }

    private static void applyDirectoryCooccurrenceBonus(Map<String, Integer> scores,
        Map<String, Set<String>> fileGroups, Map<String, Set<String>> dirGroups) {
        for (Map.Entry<String, Set<String>> entry : fileGroups.entrySet()) {
            String path = entry.getKey();
            String dir = parentDirOf(path);
            Set<String> allInDir = dirGroups.get(dir);
            if (allInDir == null || allInDir.size() <= entry.getValue().size()) {
                continue;
            }
            int extra = 0;
            for (String candidateGroup : allInDir) {
                if (!groupOverlaps(candidateGroup, entry.getValue())) {
                    extra++;
                }
            }
            if (extra > 0) {
                scores.merge(path, Math.min(MAX_DIR_COOCCURRENCE_BONUS, extra * COOCCURRENCE_DIR_BONUS), Integer::sum);
            }
        }
    }

    private static boolean groupOverlaps(String candidate, Set<String> ownGroups) {
        for (String own : ownGroups) {
            if (own.equals(candidate) || own.contains(candidate) || candidate.contains(own)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 纯中文/字面量模式低置信弃权门禁：无强路径/标识符命中时，必须同时满足最高分阈值与集中度边际，
     * 否则返回空结果，确保 Turn 1 零噪声注入。
     */
    private static boolean passesPureSemanticGate(Map<String, Integer> scores, Set<String> excluded) {
        List<Integer> values = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : scores.entrySet()) {
            if (entry.getValue() > 0 && !excluded.contains(entry.getKey())) {
                values.add(entry.getValue());
            }
        }
        if (values.isEmpty()) {
            return false;
        }
        Collections.sort(values);
        int topScore = values.getLast();
        if (topScore < PURE_SEMANTIC_MIN_TOP_SCORE) {
            return false;
        }
        int count = values.size();
        if (count <= CONCENTRATION_MAX_FILES) {
            return true;
        }
        double median =
            count % 2 == 1 ? values.get(count / 2) : (values.get(count / 2 - 1) + values.get(count / 2)) / 2.0;
        return topScore >= median * CONCENTRATION_MARGIN;
    }

    private static int maxFilesForAnchor(Anchor anchor) {
        return anchor.kind() == AnchorKind.DOMAIN_TERM ? MAX_FILES_PER_DOMAIN_TERM : MAX_FILES_PER_ANCHOR;
    }

    private static int effectiveDocumentFrequency(Set<String> matchedPaths) {
        long codeHits = matchedPaths.stream().filter(path -> !isDocOrReportPath(path)).count();
        return (int)(codeHits > 0 ? codeHits : matchedPaths.size());
    }

    private static boolean isTranslationFile(String path) {
        return path.endsWith(".json") || path.endsWith(".properties") || path.contains("/i18n/")
            || path.startsWith("i18n/") || path.contains("/locales/") || path.startsWith("locales/");
    }

    private static String parentDirOf(String displayPath) {
        int slash = displayPath.lastIndexOf('/');
        return slash > 0 ? displayPath.substring(0, slash) : "";
    }

    private static String formatReasons(LinkedHashSet<String> items) {
        if (items == null || items.isEmpty()) {
            return "相关候选";
        }
        return items.stream().limit(2).reduce((a, b) -> a + "、" + b).orElse("相关候选");
    }

    private static boolean isSensitivePath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        int slash = lower.lastIndexOf('/');
        String name = slash < 0 ? lower : lower.substring(slash + 1);
        return SensitiveFileGuard.isSensitivePath(displayPath) || name.equals(".env") || name.startsWith(".env.")
            || name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12") || name.endsWith(".pfx")
            || name.endsWith(".jks") || name.equals("id_rsa") || name.equals("id_ed25519")
            || name.contains("credential") || name.contains("secret");
    }

    private static Set<String> normalizeExcluded(Set<String> excludePaths) {
        if (excludePaths == null || excludePaths.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String path : excludePaths) {
            if (path != null && !path.isBlank()) {
                result.add(stripLeadingDotSlash(path.strip().replace('\\', '/')));
            }
        }
        return result;
    }

    private static String stripLeadingDotSlash(String path) {
        String current = path;
        while (current.startsWith("./")) {
            current = current.substring(2);
        }
        return current;
    }

    private static boolean isStopWord(String text) {
        return STOP_WORDS.contains(text.toLowerCase(Locale.ROOT));
    }

    private static boolean looksLikeFilePath(String value) {
        return value.matches(".*\\.[A-Za-z0-9]{1,6}$");
    }

    private static boolean looksLikeVersionOrDate(String value) {
        return value.matches("^[vV]?\\d++(?:[-_]\\d++)++$");
    }

    private static boolean isPathOrFileToken(String value) {
        Matcher matcher = PATH_OR_FILE.matcher(value);
        return matcher.matches() && hasPathExtension(matcher.group(1));
    }

    private static boolean hasPathExtension(String rawPath) {
        int lastSep = Math.max(rawPath.lastIndexOf('/'), rawPath.lastIndexOf('\\'));
        if (lastSep < 0) {
            return true;
        }
        int lastDot = rawPath.lastIndexOf('.');
        int extLen = rawPath.length() - lastDot - 1;
        if (lastDot <= lastSep || extLen < 1 || extLen > 8) {
            return false;
        }
        for (int i = lastDot + 1; i < rawPath.length(); i++) {
            char ch = rawPath.charAt(i);
            if (!((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9'))) {
                return false;
            }
        }
        return true;
    }

    private static String javaFramePackagePrefix(String qualifiedMethod) {
        int methodDot = qualifiedMethod.lastIndexOf('.');
        if (methodDot <= 0) {
            return "";
        }
        int classDot = qualifiedMethod.lastIndexOf('.', methodDot - 1);
        return classDot > 0 ? qualifiedMethod.substring(0, classDot + 1) : "";
    }

    private static boolean looksLikeTypeStem(String value) {
        return value.length() >= 6 && Character.isUpperCase(value.charAt(0))
            && value.chars().anyMatch(Character::isLowerCase);
    }

    private static String fileStem(String lowerFileName) {
        int dot = lowerFileName.lastIndexOf('.');
        return dot > 0 ? lowerFileName.substring(0, dot) : lowerFileName;
    }

    private static boolean shouldSkipDirectory(String name) {
        return SearchTool.SKIPPED_DIRECTORIES.contains(name) || (name.startsWith(".") && !".github".equals(name));
    }

    private static boolean isDocOrReportPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return lower.startsWith("openspec/") || lower.startsWith("evaluation/") || lower.startsWith("docs/")
            || lower.startsWith("docs-public/") || lower.endsWith(".md");
    }

    private static boolean isTestPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return lower.contains("/test/") || lower.endsWith("test.java") || lower.endsWith(".test.ts")
            || lower.endsWith(".test.tsx") || lower.endsWith(".spec.ts");
    }

    private static boolean isTestOrDocPath(String displayPath) {
        return isDocOrReportPath(displayPath) || isTestPath(displayPath);
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs));
    }
}
