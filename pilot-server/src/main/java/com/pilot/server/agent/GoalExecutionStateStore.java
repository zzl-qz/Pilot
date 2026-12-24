package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.explicitGoalCriteria;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import com.pilot.core.message.ToolNames;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.ExecutionMode;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;

import lombok.extern.slf4j.Slf4j;

/**
 * 把执行进度写回当前任务。工具结果、用量和用户补充可能同时到达，保存时得防止覆盖更新的要求。
 */
@Slf4j
class GoalExecutionStateStore {

    static final int POLICY_VERSION = 7; // 策略状态版本号

    private final TaskControlService tasks; // 任务契约持久化服务
    private final String session; // 当前会话 ID
    private final GoalExecutionWorkspaceTracker workspace; // 工作区路径追踪器
    private boolean explicitGoal; // 是否由 /goal 显式激活目标模式
    private String explicitGoalText = ""; // /goal 附带的显式目标正文
    private Consumer<TaskControlService.Execution> updates = ignored -> {
    }; // 执行状态变更通知回调

    GoalExecutionStateStore(TaskControlService tasks, String session, GoalExecutionWorkspaceTracker workspace) {
        this.tasks = Checks.isNotNull(tasks, "tasks 不能为空");
        this.session = Checks.isNotNull(session, "session 不能为空");
        this.workspace = Checks.isNotNull(workspace, "workspace 不能为空");
    }

    String session() {
        return session;
    }

    void setUpdates(Consumer<TaskControlService.Execution> updates) {
        this.updates = updates == null ? ignored -> {
        } : updates;
    }

    void setExplicitGoal(boolean active, String goalText) {
        this.explicitGoal = active;
        this.explicitGoalText = active && goalText != null ? goalText.strip() : "";
    }

    void notifyCurrentState() {
        updates.accept(state());
    }

    String taskPrompt() {
        return tasks.prompt(session);
    }

    TaskControlService.TaskContract task() {
        return tasks.load(session);
    }

    /** 老任务没有单独保存执行记录时，按这次的任务要求补出初始状态。 */
    TaskControlService.Execution state() {
        TaskControlService.TaskContract task = task();
        return task == null || task.execution() == null ? initial() : task.execution();
    }

    TaskControlService.Execution stamp(TaskControlService.Execution state) {
        return state.withTracking(POLICY_VERSION, workspace.snapshotChangedPaths());
    }

    boolean goalActive() {
        return ExecutionMode.GOAL.is(state().mode());
    }

    /** 自动任务要求调研时，必须有一次成功提交的调研记录。 */
    boolean needsResearch() {
        TaskControlService.TaskContract t = task();
        return t != null && t.automation() != null && t.automation().requireResearch() && state().evidence().stream()
            .noneMatch(e -> ToolNames.RECORD_RESEARCH.equals(e.tool()) && EvidenceStatus.SUCCESS.is(e.status()));
    }

    /** 新任务补初始记录，已有任务切到持续目标模式时尽量沿用原先的进度。 */
    void ensureInitialized() {
        TaskControlService.TaskContract task = task();
        if (task == null) return;
        TaskControlService.Execution old = task.execution();
        if (old == null) {
            if (tasks.execution(session, task, initial())) updates.accept(state());
            return;
        }
        // 已经进入目标模式就不要重新初始化，否则会丢掉之前的核验进度。
        if ((task.automation() == null && !explicitGoal) || ExecutionMode.GOAL.is(old.mode())) return;
        TaskControlService.Execution fresh = initial();
        TaskControlService.Execution upgraded =
            old.withMode(ExecutionMode.GOAL.name(), fresh.reason(), fresh.criteria(), List.of())
                .withPhase(ExecutionPhase.EXECUTING.name(), "").withReview(0, "", "", "")
                .withTracking(POLICY_VERSION, old.changedPaths());
        if (tasks.execution(session, task, upgraded)) updates.accept(state());
    }

    /** 其他工具可能刚写入新的证据，保存冲突后重读任务再把这次改动叠上去。 */
    void commitExecution(UnaryOperator<TaskControlService.Execution> updater) {
        for (int attempt = 0; attempt < 4; attempt++) {
            TaskControlService.TaskContract currentTask = task();
            if (currentTask == null) {
                return;
            }
            TaskControlService.Execution currentState =
                currentTask.execution() == null ? initial() : currentTask.execution();
            if (tasks.execution(session, currentTask, updater.apply(currentState))) {
                return;
            }
        }
        log.warn("Task execution CAS update conflicted after retries for session {}", session);
    }

    /** 核验结论只对当时的要求有效，用户中途改口就不能写回。 */
    boolean commitForRequirements(TaskControlService.TaskContract requirements, TaskControlService.Execution next) {
        if (!tasks.executionForRequirements(session, requirements, next)) {
            return false;
        }
        updates.accept(next);
        return true;
    }

    void updatePhase(TaskControlService.Execution state, ExecutionPhase phase, String gap) {
        TaskControlService.TaskContract task = task();
        TaskControlService.Execution next = stamp(state.withPhase(phase.name(), gap));
        if (tasks.execution(session, task, next)) {
            updates.accept(next);
        }
    }

    /** 自动任务和用户点名的目标从一开始就要验收，普通任务先直接执行。 */
    private TaskControlService.Execution initial() {
        TaskControlService.TaskContract current = task();
        boolean automated = current != null && current.automation() != null;
        boolean goalMode = automated || explicitGoal;
        // 自动任务要逐条核对原始目标、验收项和约束，免得做完目标却漏掉用户的限制。
        List<TaskControlService.Criterion> criteria = automated
            ? Stream.concat(Stream.of(current.originalGoal()),
                Stream.concat(current.acceptance().stream().map(TaskControlService.Acceptance::text),
                    current.constraints().stream()))
                .map(c -> new TaskControlService.Criterion(c, "引用真实工具结果与当前版本验证证据", true)).toList()
            : explicitGoal ? explicitGoalCriteria(explicitGoalText, current) : List.of();
        String reason =
            automated ? "无人值守目标须独立核验" : explicitGoal ? "用户通过 /goal 显式开启持续目标模式" : "普通任务直接执行；需要跨轮追踪时由执行模型升级 Goal";
        return new TaskControlService.Execution((goalMode ? ExecutionMode.GOAL : ExecutionMode.DIRECT).name(), reason,
            criteria, List.of(), 0, 0, List.of(), ExecutionPhase.EXECUTING.name(), "", 0, "", 0, 0L, POLICY_VERSION,
            TaskControlService.Usage.empty(), List.of(), "", "", 0);
    }
}
