package com.pilot.core.tool.command;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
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

/** 查询当前会话的命令，允许有界等待，不重启命令。 */
@ToolMeta(name = ToolNames.COMMAND_STATUS, readOnly = true, parallelSafe = true)
public final class CommandStatusTool extends BoundTool.ParallelReadOnly<CommandStatusTool.Args>
    implements ProducesCheck {
    public record Args(@Param(required = true, desc = "run_command 返回的任务 ID") String taskId,
        @Param(required = false, min = 0, max = 180,
            desc = "最多等待多少秒再返回，默认 0，最大 180。长测试一次等 60–120 秒，命令提前结束会立刻返回") Integer waitSeconds,
        @Param(required = false,
            desc = "可选：该任务所属会话 ID（command_tasks 输出里的会话列）。只在操作不属于当前会话的任务时传；不传就只找当前会话。") String ownerSessionId) {
    }

    private static final long DEFAULT_STALL_QUIET_MILLIS = 45_000L;
    private static final long DEFAULT_STALL_MIN_WAIT_MILLIS = 20_000L;
    private static final long QUIET_DISPLAY_THRESHOLD_SECONDS = 10L;

    private final CommandTaskManager tasks;
    private final String sessionId;
    private final CommandChangeTracker changes;
    private final Path root;
    private final long stallQuietMillis;
    private final long stallMinWaitMillis;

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
        this.tasks = Objects.requireNonNull(tasks);
        this.sessionId = Objects.requireNonNull(sessionId);
        this.changes = changes == null ? CommandChangeTracker.none() : changes;
        this.stallQuietMillis = Math.max(1_000L, stallQuietMillis);
        this.stallMinWaitMillis = Math.max(0L, stallMinWaitMillis);
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    protected ToolResult executeResult(Args args) {
        try {
            // 等待和变更核对分开计时。以前共用 5 秒，长测试每 5 秒就要把模型叫醒一次，核对时间也被等光。
            long wait = args.waitSeconds() == null ? 0L : args.waitSeconds();
            String owner = args.ownerSessionId();
            CommandTaskManager.Task task = tasks.get(sessionId, args.taskId(), owner);
            long initialLogLen = task == null ? 0L : tasks.logLength(sessionId, task.taskId(), owner);
            long waitStart = System.nanoTime();
            long deadline = waitStart + TimeUnit.SECONDS.toNanos(wait);
            boolean stalledEarly = false;
            while (CommandToolSupport.running(task) && System.nanoTime() < deadline) {
                Thread.sleep(100);
                task = tasks.get(sessionId, args.taskId(), owner);
                if (CommandToolSupport.running(task)) {
                    long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStart);
                    if (waitedMillis >= stallMinWaitMillis
                        && tasks.logLength(sessionId, task.taskId(), owner) == initialLogLen
                        && tasks.quietMillis(sessionId, task.taskId(), owner) >= stallQuietMillis) {
                        stalledEarly = true;
                        break;
                    }
                }
            }
            String rendered = CommandToolSupport.render(task);
            if (CommandToolSupport.running(task)) {
                long quietMillis = tasks.quietMillis(sessionId, task.taskId(), owner);
                long quietSeconds = TimeUnit.MILLISECONDS.toSeconds(quietMillis);
                if (quietSeconds >= QUIET_DISPLAY_THRESHOLD_SECONDS || stalledEarly) {
                    rendered += "\n静默无输出: " + quietSeconds + "s";
                }
                if (stalledEarly || quietMillis >= stallQuietMillis) {
                    rendered += "\n提示：进程已连续静默 " + quietSeconds
                        + "s 无新输出，疑似测试死锁、端口阻塞或等待交互输入；请结合下方输出尾部判断是否卡住，确认挂起可直接用 stop_command 终止后定位根因，无需继续盲等超时。";
                }
            }
            String sandboxHint =
                CommandToolSupport.running(task) ? CommandToolSupport.liveNestedSandboxHint(tasks, task, owner)
                    : CommandToolSupport.nestedSandboxHint(tasks, task, owner);
            if (!sandboxHint.isEmpty()) {
                rendered = sandboxHint + "\n" + rendered;
            }
            String failureTail = CommandToolSupport.failureLogTail(tasks, task, owner);
            if (!failureTail.isEmpty()) {
                rendered += failureTail;
            } else {
                CommandTaskManager.LogChunk tail =
                    task == null ? null : tasks.tail(sessionId, task.taskId(), 4_000, owner);
                if (tail != null && !tail.text().isBlank()) {
                    rendered += "\n输出尾部:\n" + tail.text();
                }
            }
            String failureDigest = BuildTestFailureDigest.formatForTask(tasks, task, owner);
            if (!failureDigest.isEmpty()) {
                rendered += failureDigest;
            }
            if (task == null || CommandToolSupport.running(task) || task.changeTracking() == null
                || !task.changeTracking().active()) {
                return ToolResult.text(rendered);
            }
            long leftNanos = TimeUnit.SECONDS.toNanos(5);
            CommandChangeTracker.Result result;
            CommandTaskManager.Task finished = task;
            try {
                result = CompletableFuture.supplyAsync(() -> changes.finish(finished.changeTracking())).get(leftNanos,
                    TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return ToolResult.text(rendered + "\n变更核对超过 5 秒还没结束，这次不把结果算作验证。");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                result = new CommandChangeTracker.Result(List.of(), false, String.valueOf(cause.getMessage()));
            }
            if (!result.complete()) {
                rendered = ToolResults.CHANGE_TRACKING_INCOMPLETE + "；不得据此宣称验证通过：" + result.warning() + "\n" + rendered;
            } else if (!result.warning().isBlank()) {
                rendered = rendered + "\n\n" + ToolResults.CHANGE_TRACKING_PARTIAL + "（" + result.warning() + "）";
            }
            return new ToolResult(rendered, result.changedPaths(), List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.text("ERROR: 状态等待被中断；命令仍可用原 taskId 查询");
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
    }

    @Override
    public String checkSummary(ToolCall call, String result) {
        return CommandToolSupport.checkSummary(tasks, sessionId, result, root);
    }
}
