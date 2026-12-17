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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    static final long DEFAULT_SOFT_BUDGET_MS = 300L;
    static final long DEFAULT_HARD_BUDGET_MS = 500L;
    static final int DEFAULT_MAX_CANDIDATES = 6;
    static final int MAX_RENDER_CHARS = 1_200;
    static final int MAX_ANCHORS = 8;
    static final int MAX_FILES_PER_ANCHOR = 20;
    static final int MIN_SCORE = 50;
    private static final int PATH_WALK_LIMIT = 3_000;
    private static final int CONTENT_WALK_LIMIT = 1_500;
    private static final long MAX_SCAN_FILE_BYTES = 512 * 1024L;
    private static final int TIER_PATH = 100;
    private static final int TIER_IDENTIFIER = 70;
    private static final int TIER_LITERAL = 50;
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
        PATH, IDENTIFIER, LITERAL
    }

    private record Anchor(String text, AnchorKind kind, int weight, String line) {
        String location() {
            return line == null ? "" : " (L" + line + ")";
        }
    }

    private final boolean allowRipgrep;
    private final long softBudgetMs;
    private final long hardBudgetMs;
    private final int maxCandidates;

    PreFlightLocator() {
        this(true, DEFAULT_SOFT_BUDGET_MS, DEFAULT_HARD_BUDGET_MS, DEFAULT_MAX_CANDIDATES);
    }

    PreFlightLocator(boolean allowRipgrep, long softBudgetMs, long hardBudgetMs, int maxCandidates) {
        this.allowRipgrep = allowRipgrep;
        this.softBudgetMs = Math.max(20L, softBudgetMs);
        this.hardBudgetMs = Math.max(this.softBudgetMs, hardBudgetMs);
        this.maxCandidates = Math.max(1, Math.min(8, maxCandidates));
    }

    private record ScanContext(Path root, PathValidator validator, Set<String> excluded, long deadline,
        boolean[] timedOut, Map<String, Integer> scores, Map<String, LinkedHashSet<String>> reasons) {
    }

    Result locate(Path workspaceRoot, PathValidator validator, String queryText, Set<String> excludePaths) {
        long startedNs = System.nanoTime();
        if (workspaceRoot == null || validator == null || !Files.isDirectory(validator.root())) {
            return Result.empty(0L, 0, false, "invalid_workspace");
        }
        String query = queryText == null ? "" : queryText.strip();
        if (query.length() < 6 || TRIVIAL_INPUT.matcher(query).matches()) {
            return Result.empty(elapsedMs(startedNs), 0, false, "trivial_input");
        }
        List<Anchor> anchors = extractAnchors(query);
        if (anchors.isEmpty()) {
            return Result.empty(elapsedMs(startedNs), 0, false, "no_anchors");
        }
        Path root = validator.root();
        Set<String> excluded = normalizeExcluded(excludePaths);
        long softDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(softBudgetMs);
        long hardDeadline = startedNs + TimeUnit.MILLISECONDS.toNanos(hardBudgetMs);
        boolean[] timedOut = {false};
        Map<String, Integer> scores = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> reasons = new LinkedHashMap<>();
        ScanContext base = new ScanContext(root, validator, excluded, softDeadline, timedOut, scores, reasons);
        locatePathAndStemAnchors(base, anchors, startedNs);
        int linked = locateContentAnchors(base, anchors, hardDeadline);
        List<Candidate> ranked = rankCandidates(scores, reasons, excluded, anchors);
        long elapsed = elapsedMs(startedNs);
        if (ranked.isEmpty()) {
            return Result.empty(elapsed, anchors.size() + linked, timedOut[0],
                timedOut[0] ? "timeout" : "below_threshold");
        }
        return new Result(ranked, elapsed, anchors.size() + linked, timedOut[0], "");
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
            long pathDeadline =
                Math.min(base.deadline(), startedNs + TimeUnit.MILLISECONDS.toNanos(Math.min(200L, softBudgetMs)));
            ScanContext scan = new ScanContext(base.root(), base.validator(), base.excluded(), pathDeadline,
                base.timedOut(), base.scores(), base.reasons());
            scanFileNames(scan, unresolvedFileNames, stemAnchors);
        }
    }

    private int locateContentAnchors(ScanContext base, List<Anchor> anchors, long hardDeadline) {
        List<Anchor> content = anchors.stream().filter(a -> a.kind() != AnchorKind.PATH).toList();
        if (content.isEmpty() || System.nanoTime() >= base.deadline()) {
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

    private Map<String, Map<String, ContentHit>> findContent(ScanContext base, List<Anchor> contentAnchors,
        long hardDeadline) {
        Map<String, Map<String, ContentHit>> hitsByAnchor =
            allowRipgrep && PilotNativeLibrary.isAvailable() && System.nanoTime() < hardDeadline
                ? runNativeSearchBatch(base.root(), base.validator(), contentAnchors) : null;
        if (hitsByAnchor == null && allowRipgrep && System.nanoTime() < hardDeadline) {
            hitsByAnchor =
                runRipgrepBatch(base.root(), base.validator(), contentAnchors, hardDeadline, base.timedOut());
        }
        if (hitsByAnchor == null && allowRipgrep && Files.exists(base.root().resolve(".git"))
            && System.nanoTime() < hardDeadline) {
            hitsByAnchor =
                runGitGrepBatch(base.root(), base.validator(), contentAnchors, hardDeadline, base.timedOut());
        }
        if (hitsByAnchor == null && System.nanoTime() < hardDeadline) {
            hitsByAnchor =
                fallbackContentScan(base.root(), base.validator(), contentAnchors, hardDeadline, base.timedOut());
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
        extractQuotedAnchors(query, found);
        return found.values().stream()
            .sorted(Comparator.comparingInt(Anchor::weight).reversed()
                .thenComparing(Comparator.comparingInt((Anchor a) -> a.text().length()).reversed()))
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
        String key = text.toLowerCase(Locale.ROOT);
        Anchor existing = found.get(key);
        if (existing == null || existing.weight() < weight || (line != null && existing.line() == null)) {
            found.put(key, new Anchor(text, kind, weight, line));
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
            base.scores().merge(display, TIER_PATH, Integer::sum);
            base.reasons().computeIfAbsent(display, ignored -> new LinkedHashSet<>()).add("路径精确匹配" + anchor.location());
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
                        scan.timedOut()[0] = true;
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
                        scan.timedOut()[0] = true;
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
                            recordFileMatch(display, match, scan.scores(), scan.reasons());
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
            recordFileMatch(display, match, scan.scores(), scan.reasons());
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
            scan.timedOut()[0] = true;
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

    private static void recordFileMatch(String display, FileMatch match, Map<String, Integer> scores,
        Map<String, LinkedHashSet<String>> reasons) {
        scores.merge(display, match.score(), Integer::sum);
        reasons.computeIfAbsent(display, ignored -> new LinkedHashSet<>()).addAll(match.reasons());
    }

    /** 无 rg 时的 git 仓库高速回落：单进程 git grep -n -F -I，跨 Windows/macOS/Linux 自动跳过二进制与忽略目录。 */
    private Map<String, Map<String, ContentHit>> runGitGrepBatch(Path root, PathValidator validator,
        List<Anchor> anchors, long hardDeadline, boolean[] timedOut) {
        ArrayList<String> command = new ArrayList<>(
            List.of("git", "-c", "core.quotepath=false", "--no-pager", "grep", "--no-color", "-n", "-F", "-I"));
        for (Anchor anchor : anchors) {
            command.add("-e");
            command.add(anchor.text());
        }
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile());
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        return runLineSearchBatch(builder, validator, 15L, anchors, hardDeadline, timedOut);
    }

    private record ContentHit(int line, String translationKey) {
        static ContentHit from(Anchor anchor, String path, int line, String content) {
            if (anchor.kind() == AnchorKind.LITERAL && (path.endsWith(".json") || path.endsWith(".properties")
                || path.contains("/i18n/") || path.startsWith("i18n/") || path.contains("/locales/"))) {
                Matcher entry = TRANSLATION_ENTRY.matcher(content);
                while (entry.find()) {
                    if (entry.group(2).strip().equals(anchor.text()) && !isStopWord(entry.group(1))) {
                        return new ContentHit(line, entry.group(1));
                    }
                }
            }
            return new ContentHit(line, "");
        }
    }

    private static Map<String, Map<String, ContentHit>> parseLineMatches(PathValidator validator, List<Anchor> anchors,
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
        return hitsByAnchor;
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
                hitsByAnchor.computeIfAbsent(anchor.text(), ignored -> new LinkedHashMap<>()).putIfAbsent(display,
                    ContentHit.from(anchor, display, lineNo, content));
            }
        }
    }

    /** 进程内 Rust 并行检索全部内容锚点（零外部 rg / git grep 子进程开销）；启用 AgentScope 或命中过多截断时安全回退。 */
    private Map<String, Map<String, ContentHit>> runNativeSearchBatch(Path root, PathValidator validator,
        List<Anchor> anchors) {
        if (anchors.isEmpty()) {
            return Map.of();
        }
        if (validator.scope() != null) {
            return null;
        }
        StringBuilder pattern = new StringBuilder();
        for (Anchor anchor : anchors) {
            if (!pattern.isEmpty()) {
                pattern.append('|');
            }
            pattern.append(escapeRustRegexLiteral(anchor.text()));
        }
        var spec = new PilotNativeSearch.ContentSearchSpec(root, root, pattern.toString(), null, 0, 1_200,
            SearchTool.SKIPPED_DIRECTORIES);
        var nativeRes = PilotNativeSearch.searchContent(spec);
        if (nativeRes.isEmpty() || nativeRes.get().truncated()) {
            return null;
        }
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        for (PilotNativeSearch.ContentLine line : nativeRes.get().lines()) {
            if (!line.context()) {
                String rawFile = stripLeadingDotSlash(line.path().replace('\\', '/'));
                if (!hasSkippedDirectorySegment(rawFile)) {
                    recordLineMatch(validator, anchors, hitsByAnchor, rawFile, line.lineNumber(), line.content());
                }
            }
        }
        return hitsByAnchor;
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
    private Map<String, Map<String, ContentHit>> runRipgrepBatch(Path root, PathValidator validator,
        List<Anchor> anchors, long hardDeadline, boolean[] timedOut) {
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
            hardDeadline, timedOut);
    }

    private static Map<String, Map<String, ContentHit>> runLineSearchBatch(ProcessBuilder builder,
        PathValidator validator, long minBudgetMs, List<Anchor> anchors, long hardDeadline, boolean[] timedOut) {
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
            timedOut[0] = true;
            return Map.of();
        }
    }

    private Map<String, Map<String, ContentHit>> fallbackContentScan(Path root, PathValidator validator,
        List<Anchor> anchors, long hardDeadline, boolean[] timedOut) {
        Map<String, Map<String, ContentHit>> hitsByAnchor = new LinkedHashMap<>();
        int[] visited = {0};
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (System.nanoTime() > hardDeadline) {
                        timedOut[0] = true;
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
                        timedOut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (++visited[0] > CONTENT_WALK_LIMIT) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isSymbolicLink() || attrs.size() > MAX_SCAN_FILE_BYTES || !validator.allows(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String display = validator.display(file);
                    if (isSensitivePath(display)) {
                        return FileVisitResult.CONTINUE;
                    }
                    try {
                        byte[] bytes = Files.readAllBytes(file);
                        if (Texts.isBinary(bytes)) {
                            return FileVisitResult.CONTINUE;
                        }
                        String content = new String(bytes, StandardCharsets.UTF_8);
                        for (Anchor anchor : anchors) {
                            Map<String, ContentHit> anchorFiles =
                                hitsByAnchor.computeIfAbsent(anchor.text(), ignored -> new LinkedHashMap<>());
                            if (anchorFiles.size() > MAX_FILES_PER_ANCHOR) {
                                continue;
                            }
                            int pos = content.indexOf(anchor.text());
                            if (pos >= 0) {
                                int start = content.lastIndexOf('\n', pos) + 1;
                                int end = content.indexOf('\n', pos);
                                String line = content.substring(start, end < 0 ? content.length() : end);
                                anchorFiles.putIfAbsent(display,
                                    ContentHit.from(anchor, display, Texts.lineNumberAt(content, pos), line));
                            }
                        }
                    } catch (IOException ignored) {
                        // 跳过不可读文件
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
        return hitsByAnchor;
    }

    private static void scoreContentHits(ScanContext base, List<Anchor> contentAnchors,
        Map<String, Map<String, ContentHit>> hitsByAnchor, Map<String, Anchor> keys) {
        Map<String, Anchor> byText = new HashMap<>();
        for (Anchor anchor : contentAnchors) {
            byText.put(anchor.text(), anchor);
        }
        for (Map.Entry<String, Map<String, ContentHit>> entry : hitsByAnchor.entrySet()) {
            Anchor anchor = byText.get(entry.getKey());
            Map<String, ContentHit> fileHits = entry.getValue();
            if (anchor == null || fileHits == null || fileHits.isEmpty()) {
                continue;
            }
            long codeHits = fileHits.keySet().stream().filter(path -> !isDocOrReportPath(path)).count();
            long effectiveCount = codeHits > 0 ? codeHits : fileHits.size();
            if (effectiveCount > MAX_FILES_PER_ANCHOR) {
                continue;
            }
            for (Map.Entry<String, ContentHit> fileHit : fileHits.entrySet()) {
                String path = fileHit.getKey();
                if (base.excluded().contains(path)) {
                    continue;
                }
                ContentHit hit = fileHit.getValue();
                if (!hit.translationKey().isEmpty()) {
                    addAnchor(keys, hit.translationKey(), AnchorKind.IDENTIFIER, TIER_IDENTIFIER, null);
                }
                int weight = isDocOrReportPath(path) ? Math.max(10, anchor.weight() / 3) : anchor.weight();
                base.scores().merge(path, weight, Integer::sum);
                base.reasons().computeIfAbsent(path, ignored -> new LinkedHashSet<>())
                    .add("命中 " + anchor.text() + " (L" + hit.line() + ")");
            }
        }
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

    private static boolean isTestOrDocPath(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return isDocOrReportPath(displayPath) || lower.contains("/test/") || lower.endsWith("test.java")
            || lower.endsWith(".test.ts") || lower.endsWith(".test.tsx") || lower.endsWith(".spec.ts");
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs));
    }
}
