package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.loop.CompactionStateSnapshot;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.tool.command.ServiceHarness;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.extern.slf4j.Slf4j;

/**
 * 服务端上下文压缩运行态状态采集器：汇总当前会话的实时受管服务、任务契约目标与非目标、未完成计划步骤原文与已改文件。
 */
@Slf4j
class CompactionStateCollector {

    static final int MAX_OPEN_PLAN_STEPS = 6; // 压缩状态保留的未完成计划步骤上限
    private static final Pattern PLAN_PATH_PATTERN =
        Pattern.compile("([A-Za-z0-9_./-]+(?:plan|spec|design|proposal)[A-Za-z0-9_./-]*\\.md)"); // 计划文档相对路径匹配
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 折叠步骤中的多空白字符

    private final Supplier<ServiceHarness> serviceHarnessSupplier; // 受管服务引擎懒获取器
    private final TaskControlService taskControls; // 可选任务契约服务
    private final PlanRepository plans; // 可选会话计划仓储
    private final RunSnapshotService snapshots; // 可选文件回滚快照服务

    CompactionStateCollector(Supplier<ServiceHarness> serviceHarnessSupplier, TaskControlService taskControls,
        PlanRepository plans, RunSnapshotService snapshots) {
        this.serviceHarnessSupplier = serviceHarnessSupplier == null ? () -> null : serviceHarnessSupplier;
        this.taskControls = taskControls;
        this.plans = plans;
        this.snapshots = snapshots;
    }

    CompactionStateSnapshot collect(String sessionId, String runId) {
        if (sessionId == null || sessionId.isBlank()) {
            return CompactionStateSnapshot.empty();
        }
        Set<String> modifiedFiles = new LinkedHashSet<>();

        TaskControlService.TaskContract task = loadTaskQuietly(sessionId);
        String objective = task == null ? "" : task.originalGoal();
        List<String> constraints = task == null ? List.of() : task.constraints();
        collectTaskModifiedPaths(task, modifiedFiles);
        collectRunSnapshotPaths(runId, modifiedFiles);
        List<PlanItem> planItems = loadPlanQuietly(sessionId);
        List<String> openSteps = extractOpenPlanSteps(planItems);
        String planPath = resolvePlanReference(planItems, objective, modifiedFiles, openSteps);
        List<String> nonGoalsAndOpenSteps = mergeConstraintsAndOpenSteps(constraints, openSteps);
        List<CompactionStateSnapshot.ActiveService> activeServices = collectActiveServices(sessionId);
        return new CompactionStateSnapshot(objective, planPath, nonGoalsAndOpenSteps, List.copyOf(modifiedFiles),
            activeServices, null);
    }

    /** 提取当前未完成计划步骤原文（优先 in_progress，次之 pending，最多 6 条）。 */
    static List<String> extractOpenPlanSteps(List<PlanItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<String> inProgress = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        for (PlanItem item : items) {
            if (item == null || item.step() == null || item.step().isBlank() || item.done()) {
                continue;
            }
            String step = WHITESPACE.matcher(item.step().strip()).replaceAll(" ");
            if (PlanItem.IN_PROGRESS.equals(item.status())) {
                inProgress.add("[plan/in_progress] " + step);
            } else {
                pending.add("[plan/pending] " + step);
            }
        }
        List<String> combined = new ArrayList<>(inProgress.size() + pending.size());
        combined.addAll(inProgress);
        combined.addAll(pending);
        return combined.size() <= MAX_OPEN_PLAN_STEPS ? List.copyOf(combined)
            : List.copyOf(combined.subList(0, MAX_OPEN_PLAN_STEPS));
    }

    private static List<String> mergeConstraintsAndOpenSteps(List<String> constraints, List<String> openSteps) {
        if (openSteps.isEmpty()) {
            return constraints == null ? List.of() : constraints;
        }
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (constraints != null) {
            merged.addAll(constraints);
        }
        merged.addAll(openSteps);
        return List.copyOf(merged);
    }

    private TaskControlService.TaskContract loadTaskQuietly(String sessionId) {
        if (taskControls == null) {
            return null;
        }
        try {
            return taskControls.load(sessionId);
        } catch (RuntimeException ignored) {
            // 采集失败不能阻断上下文压缩
            return null;
        }
    }

    private List<PlanItem> loadPlanQuietly(String sessionId) {
        if (plans == null) {
            return List.of();
        }
        try {
            List<PlanItem> loaded = plans.load(sessionId);
            return loaded == null ? List.of() : loaded;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private static void collectTaskModifiedPaths(TaskControlService.TaskContract task, Set<String> target) {
        if (task == null || task.execution() == null || task.execution().changedPaths() == null) return;
        target.addAll(task.execution().changedPaths());
    }

    private void collectRunSnapshotPaths(String runId, Set<String> target) {
        if (snapshots == null || runId == null || runId.isBlank()) return;
        RunSnapshotService.SnapshotMeta meta = loadSnapshotMetaQuietly(runId);
        if (meta == null || meta.files() == null) return;
        for (RunSnapshotService.SnapshotEntry entry : meta.files()) {
            if (entry == null || entry.path() == null || entry.path().isBlank()) continue;
            target.add(entry.path());
        }
    }

    private RunSnapshotService.SnapshotMeta loadSnapshotMetaQuietly(String runId) {
        try {
            return snapshots.meta(runId);
        } catch (RuntimeException failure) {
            log.debug("读取运行快照修改文件失败 runId={}: {}", runId, failure.getMessage());
            return null;
        }
    }

    private List<CompactionStateSnapshot.ActiveService> collectActiveServices(String sessionId) {
        ServiceHarness harness = serviceHarnessSupplier.get();
        if (harness == null) {
            return List.of();
        }
        try {
            return CompactionStateSnapshot.ActiveService.fromServiceInfos(harness.list(sessionId));
        } catch (RuntimeException ignored) {
            // 服务状态采集异常时降级为空列表
            return List.of();
        }
    }

    private String resolvePlanReference(List<PlanItem> items, String objective, Set<String> modifiedFiles,
        List<String> openSteps) {
        for (String path : modifiedFiles) {
            if (isPlanDocument(path)) {
                return path;
            }
        }
        String fromGoal = extractPlanPath(objective);
        if (!fromGoal.isEmpty()) {
            return fromGoal;
        }
        if (items == null || items.isEmpty()) {
            return "";
        }
        for (PlanItem item : items) {
            if (item == null || item.step() == null) continue;
            String fromStep = extractPlanPath(item.step());
            if (!fromStep.isEmpty()) return fromStep;
        }
        long completed = items.stream().filter(i -> i != null && PlanItem.COMPLETED.equals(i.status())).count();
        String base = "session-plan (" + completed + "/" + items.size() + " completed)";
        if (openSteps.isEmpty()) {
            return base;
        }
        return base + " | next: " + openSteps.getFirst();
    }

    private static boolean isPlanDocument(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String lower = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") && (lower.contains("/plans/") || lower.contains("plan") || lower.contains("spec"));
    }

    private static String extractPlanPath(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher matcher = PLAN_PATH_PATTERN.matcher(text);
        return matcher.find() ? matcher.group(1) : "";
    }
}
