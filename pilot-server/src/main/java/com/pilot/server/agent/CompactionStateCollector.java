package com.pilot.server.agent;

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
 * 服务端上下文压缩运行态状态采集器：在自动或手动压缩时汇总当前会话的实时受管服务、
 * 任务契约目标与非目标、计划路径及变更追踪已改文件，提供给 {@link CompactionStateSnapshot}。
 */
@Slf4j
final class CompactionStateCollector {
    private static final Pattern PLAN_PATH_PATTERN =
        Pattern.compile("([A-Za-z0-9_./-]+(?:plan|spec|design|proposal)[A-Za-z0-9_./-]*\\.md)");

    private final Supplier<ServiceHarness> serviceHarnessSupplier;
    private final TaskControlService taskControls;
    private final PlanRepository plans;
    private final RunSnapshotService snapshots;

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
        String objective = "";
        List<String> nonGoals = List.of();
        Set<String> modifiedFiles = new LinkedHashSet<>();

        TaskControlService.TaskContract task = loadTaskQuietly(sessionId);
        if (task != null) {
            objective = task.originalGoal();
            nonGoals = task.constraints();
            if (task.execution() != null && task.execution().changedPaths() != null) {
                modifiedFiles.addAll(task.execution().changedPaths());
            }
        }
        collectRunSnapshotPaths(runId, modifiedFiles);
        String planPath = resolvePlanReference(sessionId, objective, modifiedFiles);
        List<CompactionStateSnapshot.ActiveService> activeServices = collectActiveServices(sessionId);
        return new CompactionStateSnapshot(objective, planPath, nonGoals, List.copyOf(modifiedFiles), activeServices,
            null);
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

    private void collectRunSnapshotPaths(String runId, Set<String> target) {
        if (snapshots == null || runId == null || runId.isBlank()) {
            return;
        }
        try {
            RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
            if (meta != null && meta.files() != null) {
                for (RunSnapshotService.SnapshotEntry entry : meta.files()) {
                    if (entry != null && entry.path() != null && !entry.path().isBlank()) {
                        target.add(entry.path());
                    }
                }
            }
        } catch (RuntimeException failure) {
            log.debug("读取运行快照修改文件失败 runId={}: {}", runId, failure.getMessage());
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

    private String resolvePlanReference(String sessionId, String objective, Set<String> modifiedFiles) {
        for (String path : modifiedFiles) {
            if (isPlanDocument(path)) {
                return path;
            }
        }
        String fromGoal = extractPlanPath(objective);
        if (!fromGoal.isEmpty()) {
            return fromGoal;
        }
        if (plans == null) {
            return "";
        }
        try {
            List<PlanItem> items = plans.load(sessionId);
            if (items == null || items.isEmpty()) {
                return "";
            }
            for (PlanItem item : items) {
                if (item != null && item.step() != null) {
                    String fromStep = extractPlanPath(item.step());
                    if (!fromStep.isEmpty()) {
                        return fromStep;
                    }
                }
            }
            long completed = items.stream().filter(i -> i != null && "completed".equals(i.status())).count();
            return "session-plan (" + completed + "/" + items.size() + " completed)";
        } catch (RuntimeException ignored) {
            // 计划加载异常不影响其余快照字段
            return "";
        }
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
