package com.pilot.core.tool.command;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 查询受管命令状态，支持有界等待、静默挂起提前唤醒与终态工作区变更核对
 */
@ToolMeta(name = ToolNames.COMMAND_STATUS, readOnly = true, parallelSafe = true)
public class CommandStatusTool extends BoundTool.ParallelReadOnly<CommandStatusTool.Args> implements ProducesCheck {

    public record Args(@Param(required = true, desc = "run_command 返回的任务 ID") String taskId,
        @Param(required = false, min = 0, max = 180,
            desc = "最多等待多少秒再返回，默认 0，最大 180。长测试一次等 60–120 秒，命令提前结束会立刻返回") Integer waitSeconds,
        @Param(required = false,
            desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId) {
    }

    private static final long DEFAULT_STALL_QUIET_MILLIS = 45_000L; // 静默疑似挂起阈值（毫秒）
    private static final long DEFAULT_STALL_MIN_WAIT_MILLIS = 20_000L; // 触发提前唤醒的最短等待时长（毫秒）
    private static final long QUIET_DISPLAY_THRESHOLD_SECONDS = 10L; // 输出静默秒数提示阈值
    private static final long CHANGE_TRACKING_BUDGET_SECONDS = 5L; // 变更核对独立超时预算（秒）
    private static final int DEFAULT_TAIL_CHARS = 4_000; // 附带尾日志最大字符数

    private final CommandTaskManager tasks; // 命令任务管理器
    private final String sessionId; // 当前调用所属会话 ID
    private final CommandChangeTracker changes; // 工作区变更追踪器
    private final Path root; // 工作区根目录（用于生成检查摘要）
    private final long stallQuietMillis; // 判定静默挂起的无输出阈值
    private final long stallMinWaitMillis; // 触发静默提前唤醒的最小等待时间

    public CommandStatusTool(CommandTaskManager tasks, String sessionId) {
        this(tasks, sessionId, CommandChangeTracker.none());
    }

    public CommandStatusTool(CommandTaskManager tasks, String sessionId, CommandChangeTracker changes) {
        this(tasks, sessionId, changes, null);
    }

    public CommandStatusTool(CommandTaskManager tasks, String sessionId, CommandChangeTracker changes, Path root) {
        this(tasks, sessionId, changes, root, DEFAULT_STALL_QUIET_MILLIS, DEFAULT_STALL_MIN_WAIT_MILLIS);
    }

    CommandStatusTool(CommandTaskManager tasks, String sessionId, CommandChangeTracker changes, Path root,
        long stallQuietMillis, long stallMinWaitMillis) {
        super(Args.class);
        this.root = root;
        this.tasks = Checks.isNotNull(tasks, "命令任务管理器不能为空");
        this.sessionId = Checks.isNotNull(sessionId, "会话 ID 不能为空");
        this.changes = changes == null ? CommandChangeTracker.none() : changes;
        this.stallQuietMillis = Math.max(1_000L, stallQuietMillis);
        this.stallMinWaitMillis = Math.max(0L, stallMinWaitMillis);
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    // 包装等待逻辑，把中断与参数异常转成对模型友好的 ERROR 文案
    @Override
    protected ToolResult executeResult(Args args) {
        try {
            return executeWait(args);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.text("ERROR: 状态等待被中断；命令仍可用原 taskId 查询");
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
    }

    // 在 waitSeconds 期限内轮询任务状态；长时间无输出疑似卡死时提前唤醒返回，任务结束且启用追踪时再做变更核对
    private ToolResult executeWait(Args args) throws InterruptedException {
        // 等待与变更核对分开计时，避免长测试等待耗光变更核对预算
        long wait = args.waitSeconds() == null ? 0L : args.waitSeconds();
        String owner = args.ownerSessionId();
        CommandTaskManager.Task task = tasks.get(sessionId, args.taskId(), owner);
        long initialLogLen = task == null ? 0L : tasks.logLength(sessionId, task.taskId(), owner);
        long waitStart = System.nanoTime();
        long deadline = waitStart + TimeUnit.SECONDS.toNanos(wait);
        boolean stalledEarly = false;

        // 每 100ms 刷新一次状态；只要任务提前结束或满足静默卡住条件立刻跳出等待
        while (CommandToolSupport.running(task) && System.nanoTime() < deadline) {
            Thread.sleep(100);
            task = tasks.get(sessionId, args.taskId(), owner);
            if (isStalledEarly(task, owner, waitStart, initialLogLen)) {
                stalledEarly = true;
                break;
            }
        }

        // 任务仍在跑或没开变更追踪就直接返回状态卡片；已结束且开着追踪则进入 5 秒有界核对
        String rendered = buildRenderedStatus(task, owner, stalledEarly);
        if (task == null || CommandToolSupport.running(task) || task.changeTracking() == null
            || !task.changeTracking().active()) {
            return ToolResult.text(rendered);
        }
        return finishChangeTracking(task, rendered);
    }

    // 判断任务是否满足“已等满最小时间 + 本轮等待零新日志 + 连续静默超阈值”，满足即提前唤醒防盲等
    private boolean isStalledEarly(CommandTaskManager.Task task, String owner, long waitStart, long initialLogLen) {
        if (!CommandToolSupport.running(task)) return false;
        long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStart);
        return waitedMillis >= stallMinWaitMillis
            && tasks.logLength(sessionId, task.taskId(), owner) == initialLogLen
            && tasks.quietMillis(sessionId, task.taskId(), owner) >= stallQuietMillis;
    }

    @Override
    public String checkSummary(ToolCall call, String result) {
        return CommandToolSupport.checkSummary(tasks, sessionId, result, root);
    }

    // 拼装最终状态文本：主体状态 + 静默提示 + 嵌套沙箱提示 + 尾日志 + 构建/测试失败摘要
    private String buildRenderedStatus(CommandTaskManager.Task task, String owner, boolean stalledEarly) {
        String rendered = CommandToolSupport.render(task) + runningQuietNote(task, owner, stalledEarly);

        // 命中嵌套沙箱拒绝时把提示置顶，防止调用方把沙箱环境限制当业务 Bug 反复排查
        String sandboxHint = CommandToolSupport.running(task)
            ? CommandToolSupport.liveNestedSandboxHint(tasks, task, owner)
            : CommandToolSupport.nestedSandboxHint(tasks, task, owner);
        if (!sandboxHint.isEmpty()) {
            rendered = sandboxHint + "\n" + rendered;
        }

        // 失败任务优先附带专门的失败尾部日志；运行中或成功任务则附带最近 4000 字符输出方便观察进展
        String failureTail = CommandToolSupport.failureLogTail(tasks, task, owner);
        if (!failureTail.isEmpty()) {
            rendered += failureTail;
        } else {
            CommandTaskManager.LogChunk tail =
                task == null ? null : tasks.tail(sessionId, task.taskId(), DEFAULT_TAIL_CHARS, owner);
            if (tail != null && !tail.text().isBlank()) {
                rendered += "\n输出尾部:\n" + tail.text();
            }
        }
        String failureDigest = BuildTestFailureDigest.formatForTask(tasks, task, owner);
        if (!failureDigest.isEmpty()) {
            rendered += failureDigest;
        }
        return rendered;
    }

    // 运行中静默超过 10 秒时展示静默时长，超过卡死阈值时额外提示可直接 stop_command 排查
    private String runningQuietNote(CommandTaskManager.Task task, String owner, boolean stalledEarly) {
        if (!CommandToolSupport.running(task)) return "";
        long quietMillis = tasks.quietMillis(sessionId, task.taskId(), owner);
        long quietSeconds = TimeUnit.MILLISECONDS.toSeconds(quietMillis);
        StringBuilder note = new StringBuilder();
        if (quietSeconds >= QUIET_DISPLAY_THRESHOLD_SECONDS || stalledEarly) {
            note.append("\n静默无输出: ").append(quietSeconds).append('s');
        }
        if (stalledEarly || quietMillis >= stallQuietMillis) {
            note.append("\n提示：进程已连续静默 ").append(quietSeconds)
                .append("s 无新输出，疑似测试死锁、端口阻塞或等待交互输入；请结合下方输出尾部判断是否卡住，确认挂起可直接用 stop_command 终止后定位根因，无需继续盲等超时。");
        }
        return note.toString();
    }

    // 给工作区变更核对单独预留 5 秒预算，超时或核对不完整时明确打标，绝不误放验证通过
    private ToolResult finishChangeTracking(CommandTaskManager.Task finished, String rendered)
        throws InterruptedException {
        long leftNanos = TimeUnit.SECONDS.toNanos(CHANGE_TRACKING_BUDGET_SECONDS);
        CommandChangeTracker.Result result;
        try {
            result = CompletableFuture.supplyAsync(() -> changes.finish(finished.changeTracking())).get(leftNanos,
                TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return ToolResult.text(rendered + "\n变更核对超过 5 秒还没结束，这次不把结果算作验证。");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            result = new CommandChangeTracker.Result(List.of(), false, String.valueOf(cause.getMessage()));
        }

        // 不完整的变更核对打上全局标记，CommandToolSupport.checkSummary 会据此否决本次验证证据
        if (!result.complete()) {
            rendered = ToolResults.CHANGE_TRACKING_INCOMPLETE + "；不得据此宣称验证通过：" + result.warning() + "\n" + rendered;
        } else if (!result.warning().isBlank()) {
            rendered = rendered + "\n\n" + ToolResults.CHANGE_TRACKING_PARTIAL + "（" + result.warning() + "）";
        }
        return new ToolResult(rendered, result.changedPaths(), List.of());
    }
}
