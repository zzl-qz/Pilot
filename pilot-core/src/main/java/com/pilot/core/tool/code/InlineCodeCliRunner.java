package com.pilot.core.tool.code;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import com.pilot.core.tool.code.InlineCodeDiagnosticFormatter.ErrorAccumulator;
import com.pilot.core.tool.code.InlineCodeDiagnostics.BlockingError;
import com.pilot.core.tool.code.InlineCodeDiagnostics.SharedState;
import com.pilot.core.tool.code.InlineCodeDiagnostics.TargetFile;
import com.pilot.core.tool.code.LocalCodeChecker.CheckPlan;
import com.pilot.core.tool.code.LocalCodeChecker.DiagnosticEntry;
import com.pilot.core.tool.code.LocalCodeChecker.Kind;
import com.pilot.core.tool.code.LocalCodeChecker.Severity;
import com.pilot.core.tool.code.LocalCodeChecker.StructuredOutcome;
import com.pilot.core.workspace.PathValidator;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 内联快速 CLI 检查调度器：负责按检查计划去重执行单文件/单包级本地检查、JS 写前基线与项目级超时冷却控制
 */
class InlineCodeCliRunner {

    private static final long MIN_CLI_BUDGET_MILLIS = 80L; // 触发本地 CLI 检查所需的最小剩余预算
    private static final long JS_BASELINE_BUDGET_MILLIS = 600L; // 单文件 node --check 写前基线超时预算

    private final PathValidator paths; // 工作区路径校验与展示器
    private final LocalCodeChecker checker; // 本地跨语言代码检查器
    private final SharedState state; // 跨 run 共享基线与冷却状态
    private final long budgetMillis; // 单次写盘内联诊断总超时预算
    private final long cooldownMillis; // 超时后的项目级退避冷却时长

    InlineCodeCliRunner(PathValidator paths, LocalCodeChecker checker, SharedState state, long budgetMillis,
            long cooldownMillis) {
        this.paths = paths;
        this.checker = checker;
        this.state = state;
        this.budgetMillis = budgetMillis;
        this.cooldownMillis = cooldownMillis;
    }

    /**
     * 单文件 node --check 写前基线：仅在未缓存且未退避时以短预算执行，保证首次编辑即可精准做前后差集
     */
    Optional<List<BlockingError>> fastJavaScriptBaseline(Path file, String fileKey) {
        // 先确认文件走的是 JS 检查计划且项目当前没在超时冷却期内
        if (checker == null) {
            return Optional.empty();
        }
        CheckPlan plan = checker.resolvePlanForFile(file);
        if (plan == null || plan.getKind() != Kind.JAVASCRIPT) {
            return Optional.empty();
        }
        String cooldownKey = projectCooldownKey(plan.getKind(), plan.getWorkingDir());
        if (state.isCoolingDown(cooldownKey)) {
            return Optional.empty();
        }

        // 用不超过 600ms 的短预算跑一次语法检查；超时立即记冷却，非零退出但没解析出报错时视为命令异常不入基线
        long budget = Math.min(JS_BASELINE_BUDGET_MILLIS, budgetMillis);
        StructuredOutcome outcome = checker.executeStructured(plan, budget);
        if (outcome.isTimedOut()) {
            state.markTimedOut(cooldownKey, cooldownMillis);
            return Optional.empty();
        }
        if (outcome.getExitCode() != 0 && outcome.getEntries().isEmpty()) {
            return Optional.empty();
        }
        TargetFile target = new TargetFile(file, fileKey, paths.display(file));
        return Optional.of(filterCheckerErrors(outcome.getEntries(), target));
    }

    /**
     * 按检查计划去重执行剩余目标的快速 CLI 检查，并受项目级超时冷却与防重入锁约束
     */
    void executeFastBatches(List<TargetFile> remainingForCli, long deadlineNanos,
            Map<String, List<BlockingError>> baselines, ErrorAccumulator accumulator) {
        if (checker == null || remainingForCli.isEmpty() || Thread.currentThread().isInterrupted()
                || remainingMillis(deadlineNanos) < MIN_CLI_BUDGET_MILLIS) {
            return;
        }

        // 同一次写入改了同项目的多个文件时，按相同命令去重合并成一批，只跑一次 CLI
        Map<PlanKey, PlanBatch> batches = groupByFastPlan(remainingForCli);
        for (PlanBatch batch : batches.values()) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs < MIN_CLI_BUDGET_MILLIS) {
                break;
            }

            // 冷却期内或同项目已有并发检查在跑就直接跳过，避免把工具线程拖死
            String projectKey = projectCooldownKey(batch.getPlan().getKind(), batch.getPlan().getWorkingDir());
            if (state.isCoolingDown(projectKey) || !state.tryEnter(projectKey)) {
                continue;
            }
            StructuredOutcome outcome;
            try {
                outcome = checker.executeStructured(batch.getPlan(), remainingMs);
            } finally {
                state.exit(projectKey);
            }
            if (Thread.currentThread().isInterrupted()) {
                break;
            }

            // 超时标记冷却；进程异常退出且没有结构化错误条目时不误报给模型，正常结果按文件分拣入库
            if (outcome.isTimedOut()) {
                state.markTimedOut(projectKey, cooldownMillis);
                continue;
            }
            if (outcome.getExitCode() != 0 && outcome.getEntries().isEmpty()) {
                continue;
            }
            for (TargetFile target : batch.getFiles()) {
                accumulator.record(target, filterCheckerErrors(outcome.getEntries(), target), baselines, state);
            }
        }
    }

    static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    /** 把支持快速内联检查的目标文件按“语言+工作目录+命令”合并成去重批次 */
    private Map<PlanKey, PlanBatch> groupByFastPlan(List<TargetFile> files) {
        Map<PlanKey, PlanBatch> batches = new LinkedHashMap<>();
        for (TargetFile target : files) {
            CheckPlan plan = checker.resolvePlanForFile(target.path());
            if (plan == null || !LocalCodeChecker.isFastInlineKind(plan.getKind())) {
                continue;
            }
            PlanKey key = new PlanKey(plan.getKind(),
                    InlineCodeDiagnosticFormatter.canonicalPathKey(plan.getWorkingDir()), plan.getCommand());
            batches.computeIfAbsent(key, ignored -> new PlanBatch(plan, new ArrayList<>())).getFiles().add(target);
        }
        return batches;
    }

    /** 从整批 CLI 诊断里只挑出归属当前目标文件的 ERROR 级错误，屏蔽同项目其他文件的存量噪音 */
    private List<BlockingError> filterCheckerErrors(List<DiagnosticEntry> entries, TargetFile target) {
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }

        // 同时兼容相对路径和展示路径两种写法，防止 Windows/子目录路径格式不一致漏判
        String checkerRel = checker.toRelativeSlash(target.path());
        List<BlockingError> matched = new ArrayList<>();
        for (DiagnosticEntry entry : entries) {
            if (entry.severity() != Severity.ERROR) {
                continue;
            }
            if (LocalCodeChecker.samePath(entry.path(), checkerRel)
                    || LocalCodeChecker.samePath(entry.path(), target.displayPath())) {
                matched.add(new BlockingError(target.displayPath(), entry.line(), entry.column(), entry.message()));
            }
        }
        return matched.isEmpty() ? List.of() : List.copyOf(matched);
    }

    private static String projectCooldownKey(Kind kind, Path workingDir) {
        return kind + "|" + InlineCodeDiagnosticFormatter.canonicalPathKey(workingDir);
    }

    /**
     * 检查计划去重键（按语言类别、规范化工作目录与命令行参数分组）
     */
    @Getter
    @EqualsAndHashCode
    private static class PlanKey {

        private final Kind kind; // 检查器语言类别
        private final String workingDirKey; // 规范化后的执行目录键
        private final List<String> command; // 检查命令行参数

        PlanKey(Kind kind, String workingDirKey, List<String> command) {
            this.kind = kind;
            this.workingDirKey = workingDirKey;
            this.command = command;
        }
    }

    /**
     * 共享同一检查计划的待检目标文件批次
     */
    @Getter
    private static class PlanBatch {

        private final CheckPlan plan; // 合并后的本地检查计划
        private final List<TargetFile> files; // 归属该计划的目标文件列表

        PlanBatch(CheckPlan plan, List<TargetFile> files) {
            this.plan = plan;
            this.files = files;
        }
    }
}
