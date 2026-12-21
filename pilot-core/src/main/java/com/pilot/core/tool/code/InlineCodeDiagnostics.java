package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * 写盘后内联增量诊断器：在短超时预算（默认 3000ms）内结合进程内 JSON 校验、已热启动的 {@link LspManager}
 * 与快速单文件/单包级 {@link LocalCodeChecker}（含 {@code node --check}），仅回传本次净新增阻塞级 ERROR（Top 5）。
 */
public final class InlineCodeDiagnostics implements PostEditDiagnostics {
    public static final long DEFAULT_BUDGET_MILLIS = 3_000L;
    public static final long DEFAULT_SEMANTIC_IMPACT_BUDGET_MILLIS = 150L;
    private static final int MAX_REPORTED_ERRORS = 5;
    private static final int MAX_OUTPUT_CHARS = 900;
    private static final int MAX_BATCH_FILES = 6;
    private static final int MAX_MESSAGE_CHARS = 160;
    private static final long MIN_LSP_BUDGET_MILLIS = 50L;
    private static final long MIN_CLI_BUDGET_MILLIS = 80L;
    private static final long JS_BASELINE_BUDGET_MILLIS = 600L;
    private static final long DEFAULT_COOLDOWN_MILLIS = 15_000L;
    private static final int MAX_BASELINE_FILES = 256;
    private static final int MAX_COOLDOWN_KEYS = 128;
    private static final boolean WINDOWS = HostOs.isWindows();

    record Budgets(long budgetMillis, long cooldownMillis, long semanticImpactBudgetMillis) {
        static final Budgets DEFAULTS =
            new Budgets(DEFAULT_BUDGET_MILLIS, DEFAULT_COOLDOWN_MILLIS, DEFAULT_SEMANTIC_IMPACT_BUDGET_MILLIS);
    }

    private final PathValidator paths;
    private final LocalCodeChecker checker;
    private final LspManager lspManager;
    private final SharedState state;
    private final InlineSemanticImpact semanticImpact;
    private final long budgetMillis;
    private final long cooldownMillis;

    public InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager) {
        this(paths, checker, lspManager, new SharedState(), null, Budgets.DEFAULTS);
    }

    public InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager,
        SharedState state) {
        this(paths, checker, lspManager, state, null, Budgets.DEFAULTS);
    }

    public InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager,
        SharedState state, CodeIndex codeIndex) {
        this(paths, checker, lspManager, state, codeIndex, Budgets.DEFAULTS);
    }

    InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager, SharedState state,
        long budgetMillis, long cooldownMillis) {
        this(paths, checker, lspManager, state, null,
            new Budgets(budgetMillis, cooldownMillis, DEFAULT_SEMANTIC_IMPACT_BUDGET_MILLIS));
    }

    InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager, SharedState state,
        CodeIndex codeIndex, Budgets budgets) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.checker = checker;
        this.lspManager = lspManager;
        this.state = state == null ? new SharedState() : state;
        Budgets effective = budgets == null ? Budgets.DEFAULTS : budgets;
        this.budgetMillis = Math.max(50L, effective.budgetMillis());
        this.cooldownMillis = Math.max(1_000L, effective.cooldownMillis());
        this.semanticImpact = new InlineSemanticImpact(this.paths, this.lspManager, this.state, codeIndex,
            effective.semanticImpactBudgetMillis());
    }

    @Override
    public Object captureBaseline(List<Path> files) {
        if (files == null || files.isEmpty()) {
            return null;
        }
        Map<String, List<BlockingError>> baselines = new LinkedHashMap<>();
        int count = 0;
        for (Path file : files) {
            if (file == null || count >= MAX_BATCH_FILES || !paths.allows(file)) {
                continue;
            }
            String key = canonicalFileKey(file);
            if (baselines.containsKey(key)) {
                continue;
            }
            count++;
            if (!Files.exists(file)) {
                baselines.put(key, List.of());
                continue;
            }
            if (LocalCodeChecker.isJsonFile(file)) {
                baselines.put(key, checkJsonBlockingErrors(file, paths.display(file)));
                continue;
            }
            boolean hasWarmLsp = lspManager != null && lspManager.runningClientFor(file) != null;
            if (hasWarmLsp) {
                Optional<List<BlockingError>> lspBaseline = warmLspBaseline(file);
                if (lspBaseline.isPresent()) {
                    baselines.put(key, lspBaseline.get());
                    continue;
                }
            }
            if (LocalCodeChecker.isJavaFile(file)) {
                baselines.put(key, checkJavaSyntaxBlockingErrors(file, paths.display(file)));
                continue;
            }
            List<BlockingError> cached = state.baseline(key);
            if (cached != null) {
                baselines.put(key, cached);
                continue;
            }
            Optional<List<BlockingError>> jsBaseline = fastJavaScriptBaseline(file, key);
            jsBaseline.ifPresent(errors -> baselines.put(key, errors));
        }
        InlineSemanticImpact.BaselineData semanticBaseline = semanticImpact.captureBaseline(files);
        return baselines.isEmpty() && semanticBaseline.isEmpty() ? null
            : new BaselineSnapshot(baselines, semanticBaseline);
    }

    @Override
    public String diagnoseAfterWrite(List<Path> writtenFiles) {
        return diagnoseAfterWrite(writtenFiles, null);
    }

    @Override
    public String diagnoseAfterWrite(List<Path> writtenFiles, Object baseline) {
        if (writtenFiles == null || writtenFiles.isEmpty()) {
            return "";
        }
        List<TargetFile> targets = collectTargets(writtenFiles);
        if (targets.isEmpty()) {
            return "";
        }
        BaselineSnapshot snapshot = baseline instanceof BaselineSnapshot snap ? snap : null;
        Map<String, List<BlockingError>> baselines = snapshot != null ? snapshot.byFileKey() : Map.of();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);

        List<TargetFile> nonJsonTargets = new ArrayList<>();
        List<TargetFile> remainingForCli = new ArrayList<>();
        List<BlockingError> reported = new ArrayList<>();
        boolean[] flags = {true, false}; // [0]=allFromDelta, [1]=hasAnyError

        // 优先级 0：进程内 JSON 语法解析（< 1ms，零外部进程开销，精准写前/写后增量）
        for (TargetFile target : targets) {
            if (!LocalCodeChecker.isJsonFile(target.path())) {
                nonJsonTargets.add(target);
                continue;
            }
            recordTargetErrors(target, checkJsonBlockingErrors(target.path(), target.displayPath()), baselines,
                reported, flags);
        }

        // 优先级 1：已热启动的 LSP 客户端（毫秒级）；未热启动时异步触发后台懒预热并立即回退本地快速检查
        for (int i = 0; i < nonJsonTargets.size(); i++) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            TargetFile target = nonJsonTargets.get(i);
            LspClient client = lspManager == null ? null : lspManager.runningClientFor(target.path());
            if (client == null) {
                if (lspManager != null) {
                    lspManager.warmUpAsync(target.path());
                }
                fallbackAfterLspMiss(target, remainingForCli, baselines, reported, flags);
                continue;
            }
            lspManager.notifyFileChanged(target.path());
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs < MIN_LSP_BUDGET_MILLIS) {
                notifyRemainingChanges(nonJsonTargets, i + 1);
                break;
            }
            int filesLeft = nonJsonTargets.size() - i;
            long shareMs = Math.min(remainingMs, Math.max(150L, remainingMs / Math.max(1, filesLeft)));
            Optional<List<BlockingError>> lspResult = queryWarmLsp(client, target, shareMs);
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            if (lspResult.isEmpty()) {
                fallbackAfterLspMiss(target, remainingForCli, baselines, reported, flags);
                continue;
            }
            recordTargetErrors(target, lspResult.get(), baselines, reported, flags);
        }

        // 优先级 2：快速单文件/单包级 LocalCodeChecker（按检查计划去重，项目级 (kind, workingDir) 冷却）
        if (checker != null && !remainingForCli.isEmpty() && !Thread.currentThread().isInterrupted()
            && remainingMillis(deadlineNanos) >= MIN_CLI_BUDGET_MILLIS) {
            Map<PlanKey, PlanBatch> batches = groupByFastPlan(remainingForCli);
            for (PlanBatch batch : batches.values()) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                long remainingMs = remainingMillis(deadlineNanos);
                if (remainingMs < MIN_CLI_BUDGET_MILLIS) {
                    break;
                }
                String projectKey = projectCooldownKey(batch.plan().kind(), batch.plan().workingDir());
                if (state.isCoolingDown(projectKey) || !state.tryEnter(projectKey)) {
                    continue;
                }
                LocalCodeChecker.StructuredOutcome outcome;
                try {
                    outcome = checker.executeStructured(batch.plan(), remainingMs);
                } finally {
                    state.exit(projectKey);
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (outcome.timedOut()) {
                    state.markTimedOut(projectKey, cooldownMillis);
                    continue;
                }
                if (outcome.exitCode() != 0 && outcome.entries().isEmpty()) {
                    continue;
                }
                for (TargetFile target : batch.files()) {
                    recordTargetErrors(target, filterCheckerErrors(outcome.entries(), target), baselines, reported,
                        flags);
                }
            }
        }

        String errorReport = (!flags[1] || reported.isEmpty()) ? "" : formatReport(reported, flags[0]);
        String impactReport =
            semanticImpact.collectReport(targets, snapshot == null ? null : snapshot.semantic(), deadlineNanos);
        if (impactReport.isEmpty()) {
            return errorReport;
        }
        return errorReport.isEmpty() ? impactReport : errorReport + "\n" + impactReport;
    }

    private void fallbackAfterLspMiss(TargetFile target, List<TargetFile> remainingForCli,
        Map<String, List<BlockingError>> baselines, List<BlockingError> reported, boolean[] flags) {
        if (LocalCodeChecker.isJavaFile(target.path())) {
            recordTargetErrors(target, checkJavaSyntaxBlockingErrors(target.path(), target.displayPath()), baselines,
                reported, flags);
            return;
        }
        remainingForCli.add(target);
    }

    private void recordTargetErrors(TargetFile target, List<BlockingError> errors,
        Map<String, List<BlockingError>> baselines, List<BlockingError> reported, boolean[] flags) {
        state.putBaseline(target.fileKey(), errors);
        List<BlockingError> before = baselines.get(target.fileKey());
        List<BlockingError> selected = before != null ? computeDelta(before, errors) : errors;
        if (!selected.isEmpty()) {
            flags[1] = true;
            if (before == null) {
                flags[0] = false;
            }
            reported.addAll(selected);
        }
    }

    private List<TargetFile> collectTargets(List<Path> writtenFiles) {
        List<TargetFile> targets = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Path raw : writtenFiles) {
            if (raw == null || targets.size() >= MAX_BATCH_FILES) {
                continue;
            }
            if (!Files.isRegularFile(raw) || !paths.allows(raw)) {
                continue;
            }
            String key = canonicalFileKey(raw);
            if (seen.add(key)) {
                targets.add(new TargetFile(raw, key, paths.display(raw)));
            }
        }
        return targets;
    }

    private static List<BlockingError> checkJsonBlockingErrors(Path file, String displayPath) {
        return LocalCodeChecker.checkJsonSyntax(file, displayPath).stream()
            .map(entry -> new BlockingError(displayPath, entry.line(), entry.column(), entry.message())).toList();
    }

    private static List<BlockingError> checkJavaSyntaxBlockingErrors(Path file, String displayPath) {
        return LocalCodeChecker.checkJavaSyntax(file, displayPath).stream()
            .map(entry -> new BlockingError(displayPath, entry.line(), entry.column(), entry.message())).toList();
    }

    /** 单文件 node --check 写前基线（仅在未缓存且未退避时以短预算执行，保证首次编辑即可精准做前后差集）。 */
    private Optional<List<BlockingError>> fastJavaScriptBaseline(Path file, String fileKey) {
        if (checker == null) {
            return Optional.empty();
        }
        LocalCodeChecker.CheckPlan plan = checker.resolvePlanForFile(file);
        if (plan == null || plan.kind() != LocalCodeChecker.Kind.JAVASCRIPT) {
            return Optional.empty();
        }
        String cooldownKey = projectCooldownKey(plan.kind(), plan.workingDir());
        if (state.isCoolingDown(cooldownKey)) {
            return Optional.empty();
        }
        long budget = Math.min(JS_BASELINE_BUDGET_MILLIS, budgetMillis);
        LocalCodeChecker.StructuredOutcome outcome = checker.executeStructured(plan, budget);
        if (outcome.timedOut()) {
            state.markTimedOut(cooldownKey, cooldownMillis);
            return Optional.empty();
        }
        if (outcome.exitCode() != 0 && outcome.entries().isEmpty()) {
            return Optional.empty();
        }
        TargetFile target = new TargetFile(file, fileKey, paths.display(file));
        return Optional.of(filterCheckerErrors(outcome.entries(), target));
    }

    private static String projectCooldownKey(LocalCodeChecker.Kind kind, Path workingDir) {
        return kind + "|" + canonicalPathKey(workingDir);
    }

    /** LSP 未启动时返回空；已热启动但尚未打开该文件时以极短预算预拉一次基线，避免首次编辑把存量错当新增。 */
    private Optional<List<BlockingError>> warmLspBaseline(Path file) {
        if (lspManager == null) {
            return Optional.empty();
        }
        LspClient client = lspManager.runningClientFor(file);
        if (client == null) {
            return Optional.empty();
        }
        List<JsonNode> cached = client.cachedDiagnostics(file);
        if (cached != null) {
            return Optional.of(extractLspErrors(paths.display(file), cached));
        }
        String langId = LspManager.languageIdForExtension(FileNames.extension(file));
        if (langId.isEmpty() || client.isDocumentOpen(file)) {
            return Optional.empty();
        }
        try {
            return client.diagnostics(file, langId, Duration.ofMillis(150L))
                .map(items -> extractLspErrors(paths.display(file), items));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private Optional<List<BlockingError>> queryWarmLsp(LspClient client, TargetFile target, long budgetMs) {
        String langId = LspManager.languageIdForExtension(FileNames.extension(target.path()));
        if (langId.isEmpty()) {
            return Optional.empty();
        }
        try {
            Optional<List<JsonNode>> nodes = client.diagnostics(target.path(), langId, Duration.ofMillis(budgetMs));
            return nodes.map(items -> extractLspErrors(target.displayPath(), items));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private Map<PlanKey, PlanBatch> groupByFastPlan(List<TargetFile> files) {
        Map<PlanKey, PlanBatch> batches = new LinkedHashMap<>();
        for (TargetFile target : files) {
            LocalCodeChecker.CheckPlan plan = checker.resolvePlanForFile(target.path());
            if (plan == null || !LocalCodeChecker.isFastInlineKind(plan.kind())) {
                continue;
            }
            PlanKey key = new PlanKey(plan.kind(), canonicalPathKey(plan.workingDir()), plan.command());
            batches.computeIfAbsent(key, ignored -> new PlanBatch(plan, new ArrayList<>())).files().add(target);
        }
        return batches;
    }

    private List<BlockingError> filterCheckerErrors(List<LocalCodeChecker.DiagnosticEntry> entries, TargetFile target) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        String checkerRel = checker.toRelativeSlash(target.path());
        List<BlockingError> matched = new ArrayList<>();
        for (LocalCodeChecker.DiagnosticEntry entry : entries) {
            if (entry.severity() != LocalCodeChecker.Severity.ERROR) {
                continue;
            }
            if (LocalCodeChecker.samePath(entry.path(), checkerRel)
                || LocalCodeChecker.samePath(entry.path(), target.displayPath())) {
                matched.add(new BlockingError(target.displayPath(), entry.line(), entry.column(), entry.message()));
            }
        }
        return matched.isEmpty() ? List.of() : List.copyOf(matched);
    }

    private static List<BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
        return InlineSemanticImpact.extractLspErrors(displayPath, nodes);
    }

    /**
     * 抗行号平移的多重集增量对比：先消去 (行号, 规范消息) 完全一致的存量错误，
     * 再按规范消息频次消去因上方插删行产生行号平移的存量错误，余下即本次净新增错误。
     */
    static List<BlockingError> computeDelta(List<BlockingError> before, List<BlockingError> after) {
        if (after == null || after.isEmpty()) {
            return List.of();
        }
        if (before == null || before.isEmpty()) {
            return after;
        }
        Map<String, Integer> exactBefore = new HashMap<>();
        Map<String, Integer> messageBefore = new HashMap<>();
        for (BlockingError err : before) {
            String normMsg = normalizeMessage(err.message());
            exactBefore.merge(err.line() + "|" + normMsg, 1, Integer::sum);
            messageBefore.merge(normMsg, 1, Integer::sum);
        }
        List<BlockingError> unmatched = new ArrayList<>();
        for (BlockingError err : after) {
            String normMsg = normalizeMessage(err.message());
            String exactKey = err.line() + "|" + normMsg;
            Integer exactCount = exactBefore.get(exactKey);
            if (exactCount != null && exactCount > 0) {
                exactBefore.put(exactKey, exactCount - 1);
                decrement(messageBefore, normMsg);
                continue;
            }
            unmatched.add(err);
        }
        List<BlockingError> added = new ArrayList<>();
        for (BlockingError err : unmatched) {
            String normMsg = normalizeMessage(err.message());
            Integer msgCount = messageBefore.get(normMsg);
            if (msgCount != null && msgCount > 0) {
                messageBefore.put(normMsg, msgCount - 1);
                continue;
            }
            added.add(err);
        }
        return added;
    }

    private static void decrement(Map<String, Integer> counts, String key) {
        Integer current = counts.get(key);
        if (current != null && current > 0) {
            counts.put(key, current - 1);
        }
    }

    private static String normalizeMessage(String message) {
        return message == null ? "" : message.replaceAll("\\s+", " ").strip();
    }

    private static String formatReport(List<BlockingError> rawErrors, boolean allFromDelta) {
        Map<String, BlockingError> unique = new LinkedHashMap<>();
        for (BlockingError error : rawErrors) {
            unique.putIfAbsent(error.format(), error);
        }
        List<BlockingError> deduped = new ArrayList<>(unique.values());
        int total = deduped.size();
        int limit = Math.min(total, MAX_REPORTED_ERRORS);
        String prefix = allFromDelta ? "[内联诊断] 本次新增 " : "[内联诊断] 本文件存在 ";
        int reservedHeaderLen = (prefix + total + " 处错误（显示前 " + limit + " 条）：").length();

        StringBuilder body = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < limit; i++) {
            String line = "\n" + deduped.get(i).format();
            if (shown > 0 && reservedHeaderLen + body.length() + line.length() > MAX_OUTPUT_CHARS) {
                break;
            }
            body.append(line);
            shown++;
        }
        String header = total > shown ? prefix + total + " 处错误（显示前 " + shown + " 条）：" : prefix + total + " 处错误：";
        return header + body;
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private void notifyRemainingChanges(List<TargetFile> targets, int fromIndex) {
        if (lspManager == null) {
            return;
        }
        for (int i = fromIndex; i < targets.size(); i++) {
            if (lspManager.runningClientFor(targets.get(i).path()) != null) {
                lspManager.notifyFileChanged(targets.get(i).path());
            }
        }
    }

    static String canonicalFileKey(Path file) {
        return InlineSemanticImpact.canonicalPathKey(file, WINDOWS);
    }

    private static String canonicalPathKey(Path path) {
        return InlineSemanticImpact.canonicalPathKey(path, WINDOWS);
    }

    record TargetFile(Path path, String fileKey, String displayPath) {
    }

    private record PlanKey(LocalCodeChecker.Kind kind, String workingDirKey, List<String> command) {
    }

    private record PlanBatch(LocalCodeChecker.CheckPlan plan, List<TargetFile> files) {
    }

    private record BaselineSnapshot(Map<String, List<BlockingError>> byFileKey,
        InlineSemanticImpact.BaselineData semantic) {
    }

    record BlockingError(String path, int line, int column, String message) {
        String format() {
            String summary = Texts.oneLine(message, MAX_MESSAGE_CHARS);
            return column > 0 ? path + ":" + line + ":" + column + ": " + summary : path + ":" + line + ": " + summary;
        }
    }

    /** 工作区级共享状态：跨 run 复用文件错误基线、超时冷却表与并发防重入集合，所有结构均有严格容量上界。 */
    public static final class SharedState {
        private final LongSupplier clockMillis;
        private final Map<String, List<BlockingError>> baselines =
            Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<BlockingError>> eldest) {
                    return size() > MAX_BASELINE_FILES;
                }
            });
        private final Map<String, Long> cooldownUntil =
            Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_COOLDOWN_KEYS;
                }
            });
        private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
        private final InlineSemanticImpact.SemanticState semanticState = new InlineSemanticImpact.SemanticState();

        public SharedState() {
            this(System::currentTimeMillis);
        }

        SharedState(LongSupplier clockMillis) {
            this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        }

        InlineSemanticImpact.SemanticState semanticState() {
            return semanticState;
        }

        List<BlockingError> baseline(String fileKey) {
            return baselines.get(fileKey);
        }

        void putBaseline(String fileKey, List<BlockingError> errors) {
            baselines.put(fileKey, errors == null ? List.of() : List.copyOf(errors));
        }

        boolean isCoolingDown(String planKey) {
            Long until = cooldownUntil.get(planKey);
            if (until == null) {
                return false;
            }
            if (clockMillis.getAsLong() < until) {
                return true;
            }
            cooldownUntil.remove(planKey, until);
            return false;
        }

        void markTimedOut(String planKey, long durationMillis) {
            cooldownUntil.put(planKey, clockMillis.getAsLong() + durationMillis);
        }

        boolean tryEnter(String planKey) {
            return inFlight.add(planKey);
        }

        void exit(String planKey) {
            inFlight.remove(planKey);
        }
    }
}
