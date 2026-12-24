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
 * 对话被压短以后，模型还得知道用户的目标、做到哪一步、改了哪些文件和已经启动了哪些服务。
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

    /** 压缩对话前把目标、未完成步骤、修改范围和仍在运行的服务单独留一份。 */
    CompactionStateSnapshot collect(String sessionId, String runId) {
        if (sessionId == null || sessionId.isBlank()) {
            return CompactionStateSnapshot.empty();
        }
        Set<String> modifiedFiles = new LinkedHashSet<>();

        TaskControlService.TaskContract task = loadTaskQuietly(sessionId);
        String objective = task == null ? "" : task.originalGoal();
        List<String> constraints = task == null ? List.of() : task.constraints();
        // 任务记录和本轮文件快照可能各有遗漏，两边的路径合起来去重。
        collectTaskModifiedPaths(task, modifiedFiles);
        collectRunSnapshotPaths(runId, modifiedFiles);
        List<PlanItem> planItems = loadPlanQuietly(sessionId);
        List<String> openSteps = extractOpenPlanSteps(planItems);
        String planPath = resolvePlanReference(planItems, objective, modifiedFiles, openSteps);
        List<String> nonGoalsAndOpenSteps = mergeConstraintsAndOpenSteps(constraints, openSteps);
        // 留下已启动的服务，免得压缩后模型又去启动一遍。
        List<CompactionStateSnapshot.ActiveService> activeServices = collectActiveServices(sessionId);
        return new CompactionStateSnapshot(objective, planPath, nonGoalsAndOpenSteps, List.copyOf(modifiedFiles),
            activeServices, null);
    }

    /** 提取当前未完成计划步骤原文（优先 in_progress，次之 pending，最多 6 条）。 */
    static List<String> extractOpenPlanSteps(List<PlanItem> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        // 先分两组，正在做的步骤要比还没开始的更靠前。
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
        // 合并后再截短，这样就算名额不够也优先保住当前步骤。
        List<String> combined = new ArrayList<>(inProgress.size() + pending.size());
        combined.addAll(inProgress);
        combined.addAll(pending);
        return combined.size() <= MAX_OPEN_PLAN_STEPS ? List.copyOf(combined)
            : List.copyOf(combined.subList(0, MAX_OPEN_PLAN_STEPS));
    }

    /** 约束放前面，未完成步骤跟在后面，重复的只保留第一条。 */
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

    /** 即使任务还没记下这次修改，也能从本轮快照补回文件名。 */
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

    /** 这里只保留本会话管理的服务，查询失败也不影响压缩其他内容。 */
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

    /** 优先给出计划文档的位置，找不到文档就用会话中的步骤说明进度。 */
    private String resolvePlanReference(List<PlanItem> items, String objective, Set<String> modifiedFiles,
        List<String> openSteps) {
        // 先找真正改过的计划文件，再查原始目标和步骤里提到的路径。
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
        // 没有文件也可以继续，至少告诉模型做到了哪一步、接下来做什么。
        long completed = items.stream().filter(i -> i != null && PlanItem.COMPLETED.equals(i.status())).count();
        String base = "session-plan (" + completed + "/" + items.size() + " completed)";
        if (openSteps.isEmpty()) {
            return base;
        }
        return base + " | next: " + openSteps.getFirst();
    }

    /** 统一路径分隔符后再从 Markdown 文件名和目录名里找计划线索。 */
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
