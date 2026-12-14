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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * 写盘后内联增量诊断器：在严格短超时预算（默认 1200ms）内复用已热启动的 {@link LspManager}
 * 与快速单文件/单包级 {@link LocalCodeChecker}，仅回传本次新引入或本文件阻塞级 ERROR（Top 5）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>绝不冷启动重型 LSP 或在短超时内强杀 Maven/Gradle/Cargo 重构建进程，杜绝拖慢主链路与构建锁冲突；</li>
 *   <li>单次超时触发按项目维度 120s 冷却与并发重入防护，避免大仓反复空烧 1200ms；</li>
 *   <li>写前仅捕获 0ms 内存基线（新文件为空基线、暖 LSP 或上次诊断缓存），结合抗行号平移的多重集差集计算增量；</li>
 *   <li>严格遵守 {@link PathValidator#allows(Path)} 权限视图，绝不泄露 {@code AgentScope} 范围外文件诊断。</li>
 * </ul>
 */
public final class InlineCodeDiagnostics implements PostEditDiagnostics {
    public static final long DEFAULT_BUDGET_MILLIS = 1_200L;
    private static final int MAX_REPORTED_ERRORS = 5;
    private static final int MAX_OUTPUT_CHARS = 900;
    private static final int MAX_BATCH_FILES = 6;
    private static final int MAX_MESSAGE_CHARS = 160;
    private static final long MIN_LSP_BUDGET_MILLIS = 50L;
    private static final long MIN_CLI_BUDGET_MILLIS = 80L;
    private static final long DEFAULT_COOLDOWN_MILLIS = 120_000L;
    private static final int MAX_BASELINE_FILES = 256;
    private static final int MAX_COOLDOWN_KEYS = 64;
    private static final boolean WINDOWS = HostOs.isWindows();

    private final PathValidator paths;
    private final LocalCodeChecker checker;
    private final LspManager lspManager;
    private final SharedState state;
    private final long budgetMillis;
    private final long cooldownMillis;

    public InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager) {
        this(paths, checker, lspManager, new SharedState(), DEFAULT_BUDGET_MILLIS, DEFAULT_COOLDOWN_MILLIS);
    }

    public InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager,
        SharedState state) {
        this(paths, checker, lspManager, state, DEFAULT_BUDGET_MILLIS, DEFAULT_COOLDOWN_MILLIS);
    }

    InlineCodeDiagnostics(PathValidator paths, LocalCodeChecker checker, LspManager lspManager, SharedState state,
        long budgetMillis, long cooldownMillis) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.checker = checker;
        this.lspManager = lspManager;
        this.state = state == null ? new SharedState() : state;
        this.budgetMillis = Math.max(50L, budgetMillis);
        this.cooldownMillis = Math.max(1_000L, cooldownMillis);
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
            Optional<List<BlockingError>> lspBaseline = warmLspBaseline(file);
            if (lspBaseline.isPresent()) {
                baselines.put(key, lspBaseline.get());
                continue;
            }
            List<BlockingError> cached = state.baseline(key);
            if (cached != null) {
                baselines.put(key, cached);
            }
        }
        return baselines.isEmpty() ? null : new BaselineSnapshot(baselines);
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
        Map<String, List<BlockingError>> baselines =
            baseline instanceof BaselineSnapshot snapshot ? snapshot.byFileKey() : Map.of();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);

        List<TargetFile> remainingForCli = new ArrayList<>();
        List<BlockingError> reported = new ArrayList<>();
        boolean allFromDelta = true;
        boolean hasAnyError = false;

        // 优先级 1：已热启动的 LSP 客户端（毫秒级，零冷启动，覆盖含 Java/Rust 在内的全部已激活语言）
        for (int i = 0; i < targets.size(); i++) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            TargetFile target = targets.get(i);
            LspClient client = lspManager == null ? null : lspManager.runningClientFor(target.path());
            if (client == null) {
                remainingForCli.add(target);
                continue;
            }
            // 文件刚被写工具改过：先让已热启动的服务器重读，避免这一轮诊断和后续符号查询拿到改动前的结果。
            lspManager.notifyFileChanged(target.path());
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs < MIN_LSP_BUDGET_MILLIS) {
                // 预算耗尽前补齐本批剩余文件的变更通知，别让服务器长期拿着旧 buffer 出旧诊断
                notifyRemainingChanges(targets, i + 1);
                break;
            }
            int filesLeft = targets.size() - i;
            long shareMs = Math.min(remainingMs, Math.max(150L, remainingMs / Math.max(1, filesLeft)));
            Optional<List<BlockingError>> lspResult = queryWarmLsp(client, target, shareMs);
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            if (lspResult.isEmpty()) {
                remainingForCli.add(target);
                continue;
            }
            List<BlockingError> errors = lspResult.get();
            state.putBaseline(target.fileKey(), errors);
            List<BlockingError> before = baselines.get(target.fileKey());
            List<BlockingError> selected = before != null ? computeDelta(before, errors) : errors;
            if (!selected.isEmpty()) {
                hasAnyError = true;
                if (before == null) {
                    allFromDelta = false;
                }
                reported.addAll(selected);
            }
        }

        // 优先级 2：快速单文件/单包级 LocalCodeChecker（按检查计划去重，多文件 patch 只跑一次同项目 tsc）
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
                String cooldownKey = batch.plan().kind() + "|" + canonicalPathKey(batch.plan().workingDir());
                if (state.isCoolingDown(cooldownKey) || !state.tryEnter(cooldownKey)) {
                    continue;
                }
                LocalCodeChecker.StructuredOutcome outcome;
                try {
                    outcome = checker.executeStructured(batch.plan(), remainingMs);
                } finally {
                    state.exit(cooldownKey);
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (outcome.timedOut()) {
                    state.markTimedOut(cooldownKey, cooldownMillis);
                    continue;
                }
                // 检查器启动失败或异常非零退出且未产出任何结构化诊断时，绝不用空列表覆盖有效基线
                if (outcome.exitCode() != 0 && outcome.entries().isEmpty()) {
                    continue;
                }
                for (TargetFile target : batch.files()) {
                    List<BlockingError> errors = filterCheckerErrors(outcome.entries(), target);
                    state.putBaseline(target.fileKey(), errors);
                    List<BlockingError> before = baselines.get(target.fileKey());
                    List<BlockingError> selected = before != null ? computeDelta(before, errors) : errors;
                    if (!selected.isEmpty()) {
                        hasAnyError = true;
                        if (before == null) {
                            allFromDelta = false;
                        }
                        reported.addAll(selected);
                    }
                }
            }
        }

        if (!hasAnyError || reported.isEmpty()) {
            return "";
        }
        return formatReport(reported, allFromDelta);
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

    /** LSP 未启动或尚未推送该文件诊断时返回空，调用方需继续走本地检查器兜底。 */
    private Optional<List<BlockingError>> warmLspBaseline(Path file) {
        if (lspManager == null) {
            return Optional.empty();
        }
        LspClient client = lspManager.runningClientFor(file);
        if (client == null) {
            return Optional.empty();
        }
        List<JsonNode> cached = client.cachedDiagnostics(file);
        if (cached == null) {
            return Optional.empty();
        }
        return Optional.of(extractLspErrors(paths.display(file), cached));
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
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        List<BlockingError> errors = new ArrayList<>();
        for (JsonNode node : nodes) {
            int severity = node.path("severity").asInt(1);
            if (severity != 1) {
                continue;
            }
            int line = node.path("range").path("start").path("line").asInt(0) + 1;
            int col = node.path("range").path("start").path("character").asInt(0) + 1;
            String message = node.path("message").asText("").replace('\n', ' ').strip();
            if (!message.isEmpty()) {
                errors.add(new BlockingError(displayPath, line, col, message));
            }
        }
        return errors.isEmpty() ? List.of() : List.copyOf(errors);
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

    private static String canonicalFileKey(Path file) {
        return canonicalPathKey(file);
    }

    private static String canonicalPathKey(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        Path existing = normalized;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing != null) {
            try {
                normalized = existing.toRealPath().resolve(existing.relativize(normalized)).normalize();
            } catch (IOException ignored) {
                // 回退已规范化绝对路径
            }
        }
        String text = normalized.toString().replace('\\', '/');
        return WINDOWS ? text.toLowerCase(Locale.ROOT) : text;
    }

    private record TargetFile(Path path, String fileKey, String displayPath) {
    }

    private record PlanKey(LocalCodeChecker.Kind kind, String workingDirKey, List<String> command) {
    }

    private record PlanBatch(LocalCodeChecker.CheckPlan plan, List<TargetFile> files) {
    }

    private record BaselineSnapshot(Map<String, List<BlockingError>> byFileKey) {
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

        public SharedState() {
            this(System::currentTimeMillis);
        }

        SharedState(LongSupplier clockMillis) {
            this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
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
