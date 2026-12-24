package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.pilot.core.index.CodeIndex;
import com.pilot.core.tool.code.InlineCodeDiagnosticFormatter.ErrorAccumulator;
import com.pilot.core.tool.file.PostEditDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * 写盘后内联增量诊断器：在短超时预算（默认 3000ms）内串联进程内 JSON/Java 语法校验、已热启动 LSP
 * 与快速单文件/单包级本地检查器，仅回传本次净新增阻塞级 ERROR（Top 5）及关联语义影响
 */
public class InlineCodeDiagnostics implements PostEditDiagnostics {

    public static final long DEFAULT_BUDGET_MILLIS = 3_000L; // 单次写盘内联诊断默认超时预算
    public static final long DEFAULT_SEMANTIC_IMPACT_BUDGET_MILLIS = 150L; // 编辑后增量语义影响默认超时预算

    private static final int MAX_BATCH_FILES = 6; // 单次内联诊断最多处理的写入文件数
    private static final int MAX_MESSAGE_CHARS = 160; // 单条阻塞错误正文最大展示字符数
    private static final long MIN_LSP_BUDGET_MILLIS = 50L; // 查询热 LSP 诊断所需的最小剩余预算
    private static final long DEFAULT_COOLDOWN_MILLIS = 15_000L; // 超时后的项目级默认退避冷却时长
    private static final int MAX_BASELINE_FILES = 256; // 共享状态最多缓存的文件错误基线数
    private static final int MAX_COOLDOWN_KEYS = 128; // 共享状态最多缓存的冷却项目键数

    /**
     * 内联诊断与语义影响超时预算配置
     */
    @Getter
    static class Budgets {

        static final Budgets DEFAULTS = new Budgets(
                DEFAULT_BUDGET_MILLIS, DEFAULT_COOLDOWN_MILLIS, DEFAULT_SEMANTIC_IMPACT_BUDGET_MILLIS); // 默认预算组合

        private final long budgetMillis; // 单次写盘内联诊断总预算（毫秒）
        private final long cooldownMillis; // CLI 超时后的项目级冷却时长（毫秒）
        private final long semanticImpactBudgetMillis; // 语义影响分析独立预算（毫秒）

        Budgets(long budgetMillis, long cooldownMillis, long semanticImpactBudgetMillis) {
            this.budgetMillis = budgetMillis;
            this.cooldownMillis = cooldownMillis;
            this.semanticImpactBudgetMillis = semanticImpactBudgetMillis;
        }
    }

    private final PathValidator paths; // 工作区路径边界校验与展示器
    private final LspManager lspManager; // 暖 LSP 客户端管理器
    private final SharedState state; // 跨 run 共享基线与冷却状态
    private final InlineCodeCliRunner cliRunner; // 快速 CLI 检查批量调度器
    private final InlineSemanticImpact semanticImpact; // 低预算增量语义影响分析器
    private final long budgetMillis; // 单次写盘总超时预算（毫秒）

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
        this.paths = Checks.isNotNull(paths, "路径校验器不能为空");
        this.lspManager = lspManager;
        this.state = state == null ? new SharedState() : state;
        Budgets effective = budgets == null ? Budgets.DEFAULTS : budgets;
        this.budgetMillis = Math.max(50L, effective.getBudgetMillis());
        long effectiveCooldown = Math.max(1_000L, effective.getCooldownMillis());
        this.cliRunner = new InlineCodeCliRunner(this.paths, checker, this.state, this.budgetMillis, effectiveCooldown);
        this.semanticImpact = new InlineSemanticImpact(this.paths, this.lspManager, this.state, codeIndex,
                effective.getSemanticImpactBudgetMillis());
    }

    /** 写盘前拍一张错误与符号基线快照，供写后做差集，避免把文件原本就有的错算在本次编辑头上 */
    @Override
    public Object captureBaseline(List<Path> files) {
        if (files == null || files.isEmpty()) {
            return null;
        }

        // 逐个文件采集写前错误基线（最多取 MAX_BATCH_FILES 个、按规范路径去重）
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
            captureSingleFileBaseline(file, key, baselines);
        }

        // 同时采集符号与关联引用基线，两者都空时返回 null 省掉无用快照
        InlineSemanticImpact.BaselineData semanticBaseline = semanticImpact.captureBaseline(files);
        return baselines.isEmpty() && semanticBaseline.isEmpty() ? null
                : new BaselineSnapshot(baselines, semanticBaseline);
    }

    @Override
    public String diagnoseAfterWrite(List<Path> writtenFiles) {
        return diagnoseAfterWrite(writtenFiles, null);
    }

    /** 写盘后在固定预算内分层做快速诊断：进程内 JSON -> 暖 LSP -> 快速 CLI -> 增量语义影响 */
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
        Map<String, List<BlockingError>> baselines = snapshot != null ? snapshot.getByFileKey() : Map.of();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);

        List<TargetFile> nonJsonTargets = new ArrayList<>();
        List<TargetFile> remainingForCli = new ArrayList<>();
        ErrorAccumulator accumulator = new ErrorAccumulator();

        // 1. 优先级 0：进程内 JSON 语法解析（零外部进程开销，精准写前/写后增量）
        for (TargetFile target : targets) {
            if (!LocalCodeChecker.isJsonFile(target.path())) {
                nonJsonTargets.add(target);
                continue;
            }
            accumulator.record(target,
                    InlineCodeDiagnosticFormatter.checkJsonBlockingErrors(target.path(), target.displayPath()),
                    baselines, state);
        }

        // 2. 优先级 1：已热启动的 LSP 客户端；未热启动时异步触发后台预热并回退快速本地检查
        runWarmLspPass(nonJsonTargets, remainingForCli, baselines, accumulator, deadlineNanos);

        // 3. 优先级 2：按检查计划去重执行快速单文件/单包级 CLI 检查
        cliRunner.executeFastBatches(remainingForCli, deadlineNanos, baselines, accumulator);

        // 4. 合并阻塞级错误报告与低预算增量语义影响摘要
        String errorReport = accumulator.formatReport();
        String impactReport = semanticImpact.collectReport(
                targets, snapshot == null ? null : snapshot.getSemantic(), deadlineNanos);
        if (impactReport.isEmpty()) {
            return errorReport;
        }
        return errorReport.isEmpty() ? impactReport : errorReport + "\n" + impactReport;
    }

    static List<BlockingError> computeDelta(List<BlockingError> before, List<BlockingError> after) {
        return InlineCodeDiagnosticFormatter.computeDelta(before, after);
    }

    static String canonicalFileKey(Path file) {
        return InlineCodeDiagnosticFormatter.canonicalPathKey(file);
    }

    /** 采集单个文件的写前错误基线：新建文件视为空基线，否则按 JSON -> 暖 LSP -> Java 语法 -> 缓存 -> JS 快速基线依次获取 */
    private void captureSingleFileBaseline(Path file, String key, Map<String, List<BlockingError>> baselines) {
        // 新建文件写前不存在，基线直接记空列表，这样写后出现的所有错误都会算成净新增
        if (!Files.exists(file)) {
            baselines.put(key, List.of());
            return;
        }
        if (LocalCodeChecker.isJsonFile(file)) {
            baselines.put(key, InlineCodeDiagnosticFormatter.checkJsonBlockingErrors(file, paths.display(file)));
            return;
        }

        // 优先复读已热启动 LSP 的诊断；没有 LSP 时 Java 走进程内语法检查，其余语言尝试复用上次缓存或短预算 JS 检查
        Optional<List<BlockingError>> lspBaseline = warmLspBaseline(file);
        if (lspBaseline.isPresent()) {
            baselines.put(key, lspBaseline.get());
            return;
        }
        if (LocalCodeChecker.isJavaFile(file)) {
            baselines.put(key, InlineCodeDiagnosticFormatter.checkJavaSyntaxBlockingErrors(file, paths.display(file)));
            return;
        }
        List<BlockingError> cached = state.baseline(key);
        if (cached != null) {
            baselines.put(key, cached);
            return;
        }
        cliRunner.fastJavaScriptBaseline(file, key).ifPresent(errors -> baselines.put(key, errors));
    }

    /** 逐个非 JSON 文件查暖 LSP 诊断：未热启动则异步预热并降级，剩余预算不足时只补发文件变更通知后退出 */
    private void runWarmLspPass(List<TargetFile> nonJsonTargets, List<TargetFile> remainingForCli,
            Map<String, List<BlockingError>> baselines, ErrorAccumulator accumulator, long deadlineNanos) {
        for (int i = 0; i < nonJsonTargets.size(); i++) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            TargetFile target = nonJsonTargets.get(i);
            LspClient client = lspManager == null ? null : lspManager.runningClientFor(target.path());
            if (client == null) {
                warmUpAndFallback(target, remainingForCli, baselines, accumulator);
                continue;
            }

            // 必须先通知 LSP 文件已改再拉诊断；预算不够拉诊断时也要把后续文件的变更通知发完，防止 LSP 文档状态漂移
            lspManager.notifyFileChanged(target.path());
            long remainingMs = InlineCodeCliRunner.remainingMillis(deadlineNanos);
            if (remainingMs < MIN_LSP_BUDGET_MILLIS) {
                notifyRemainingChanges(nonJsonTargets, i + 1);
                break;
            }

            // 剩余时间按未处理文件数均分（保底 150ms），避免单个慢文件把整批预算吃光
            int filesLeft = nonJsonTargets.size() - i;
            long shareMs = Math.min(remainingMs, Math.max(150L, remainingMs / Math.max(1, filesLeft)));
            Optional<List<BlockingError>> lspResult = queryWarmLsp(client, target, shareMs);
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            if (lspResult.isEmpty()) {
                fallbackAfterLspMiss(target, remainingForCli, baselines, accumulator);
                continue;
            }
            accumulator.record(target, lspResult.get(), baselines, state);
        }
    }

    /** LSP 未启动时异步拉起预热（不阻塞本次写盘），同时回退到本地快速检查 */
    private void warmUpAndFallback(TargetFile target, List<TargetFile> remainingForCli,
            Map<String, List<BlockingError>> baselines, ErrorAccumulator accumulator) {
        if (lspManager != null) lspManager.warmUpAsync(target.path());
        fallbackAfterLspMiss(target, remainingForCli, baselines, accumulator);
    }

    /** LSP 未命中时的降级分支：Java 直接走进程内语法校验，其他语言排进快速 CLI 批次 */
    private void fallbackAfterLspMiss(TargetFile target, List<TargetFile> remainingForCli,
            Map<String, List<BlockingError>> baselines, ErrorAccumulator accumulator) {
        if (LocalCodeChecker.isJavaFile(target.path())) {
            accumulator.record(target,
                    InlineCodeDiagnosticFormatter.checkJavaSyntaxBlockingErrors(target.path(), target.displayPath()),
                    baselines, state);
            return;
        }
        remainingForCli.add(target);
    }

    /** 过滤出工作区内存在且去重的普通目标文件，最多取 MAX_BATCH_FILES 个避免批量写盘拖垮响应 */
    private List<TargetFile> collectTargets(List<Path> writtenFiles) {
        // 按规范路径去重并拦住目录、已删除文件和越权路径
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

    /**
     * LSP 未启动时返回空；已热启动但尚未打开该文件时以极短预算预拉基线，避免首次编辑把存量错当新增
     */
    private Optional<List<BlockingError>> warmLspBaseline(Path file) {
        if (lspManager == null) {
            return Optional.empty();
        }
        LspClient client = lspManager.runningClientFor(file);
        if (client == null) {
            return Optional.empty();
        }

        // 先直接读 LSP 内存里已推送的缓存，命中即零耗时返回
        List<JsonNode> cached = client.cachedDiagnostics(file);
        if (cached != null) {
            return Optional.of(InlineCodeDiagnosticFormatter.extractLspErrors(paths.display(file), cached));
        }

        // 文件还没打开过时用 150ms 短预算主动拉一次，已打开却无缓存说明 LSP 还没推完，直接跳过不硬等
        String langId = LspManager.languageIdForExtension(FileNames.extension(file));
        if (langId.isEmpty() || client.isDocumentOpen(file)) {
            return Optional.empty();
        }
        try {
            return client.diagnostics(file, langId, Duration.ofMillis(150L))
                    .map(items -> InlineCodeDiagnosticFormatter.extractLspErrors(paths.display(file), items));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    /** 在指定超时预算内向暖 LSP 拉取目标文件的阻塞级错误 */
    private Optional<List<BlockingError>> queryWarmLsp(LspClient client, TargetFile target, long budgetMs) {
        String langId = LspManager.languageIdForExtension(FileNames.extension(target.path()));
        if (langId.isEmpty()) {
            return Optional.empty();
        }
        try {
            Optional<List<JsonNode>> nodes = client.diagnostics(target.path(), langId, Duration.ofMillis(budgetMs));
            return nodes.map(items -> InlineCodeDiagnosticFormatter.extractLspErrors(target.displayPath(), items));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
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

    record TargetFile(Path path, String fileKey, String displayPath) {
    }

    record BlockingError(String path, int line, int column, String message) {
        String format() {
            String summary = Texts.oneLine(message, MAX_MESSAGE_CHARS);
            return column > 0 ? path + ":" + line + ":" + column + ": " + summary : path + ":" + line + ": " + summary;
        }
    }

    /**
     * 写前基线快照（合并文件诊断错误与语义符号基线）
     */
    @Getter
    private static class BaselineSnapshot {

        private final Map<String, List<BlockingError>> byFileKey; // 按规范路径索引的文件错误基线
        private final InlineSemanticImpact.BaselineData semantic; // 写前符号与关联引用错误基线

        BaselineSnapshot(Map<String, List<BlockingError>> byFileKey, InlineSemanticImpact.BaselineData semantic) {
            this.byFileKey = byFileKey;
            this.semantic = semantic;
        }
    }

    /**
     * 工作区级共享状态：跨 run 复用文件错误基线、超时冷却表与并发防重入集合，所有结构均有严格容量上界
     */
    public static class SharedState {

        private final LongSupplier clockMillis; // 毫秒时钟源（单测可注入可控虚拟时钟）
        private final Map<String, List<BlockingError>> baselines = Collections.synchronizedMap(
                new LinkedHashMap<>(32, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, List<BlockingError>> eldest) {
                        return size() > MAX_BASELINE_FILES;
                    }
                }); // 文件级错误基线 LRU 缓存
        private final Map<String, Long> cooldownUntil = Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                        return size() > MAX_COOLDOWN_KEYS;
                    }
                }); // 项目级超时退避截止时间戳 LRU 表
        private final Set<String> inFlight = ConcurrentHashMap.newKeySet(); // 正在执行的项目检查防重入集合
        private final InlineSymbolDelta.SemanticState semanticState = new InlineSymbolDelta.SemanticState(); // 符号基线与单文件索引共享状态

        public SharedState() {
            this(System::currentTimeMillis);
        }

        SharedState(LongSupplier clockMillis) {
            this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        }

        InlineSymbolDelta.SemanticState semanticState() {
            return semanticState;
        }

        List<BlockingError> baseline(String fileKey) {
            return baselines.get(fileKey);
        }

        void putBaseline(String fileKey, List<BlockingError> errors) {
            baselines.put(fileKey, errors == null ? List.of() : List.copyOf(errors));
        }

        /** 判断指定检查计划是否仍在超时冷却窗口内，已过期则顺手清理条目 */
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
