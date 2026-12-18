package com.pilot.server.multi;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.core.multi.swarm.SwarmBoardService.BoardSnapshot;
import com.pilot.core.multi.swarm.SwarmBoardService.ClaimOutcome;
import com.pilot.core.multi.swarm.SwarmBoardService.SwarmMessage;
import com.pilot.core.multi.swarm.SwarmBoardService.SwarmTask;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code swarm_board}：主协调者与并行子代理共用的蜂群消息板与子任务认领工具。
 *
 * <p>不读写工作区文件，只读写会话内共享协同板，因此只读审查者与 Worktree 编码者均可安全调用。
 */
@ToolMeta(name = ToolNames.SWARM_BOARD, readOnly = true, parallelSafe = true)
public final class SwarmBoardTool extends BoundTool.ParallelReadOnly<SwarmBoardTool.Args> {
    public record Args(@Param(
        desc = "操作类型：status（查看任务与最新消息）、post（发消息，支持 @成员/@all/@coordinator）、read（读消息）、create_task（建子任务）、claim_task（原子认领子任务，留空 task_id 自动认领首个 open 任务）、release_task（释放已认领/阻塞子任务回 open）、complete_task（标记完成或阻塞）") String action,
        @Param(desc = "post 时的消息正文（可用 @all / @coordinator / @agentId 提醒对等成员），或 release_task / complete_task 的精炼说明摘要",
            required = false) String content,
        @Param(desc = "post 时的消息主题：update / question / blocker / handoff / decision", required = false) String topic,
        @Param(desc = "create_task 时的子任务标题", required = false) String title,
        @Param(desc = "claim_task / release_task / complete_task 时的任务编号（如 task_1；claim_task 留空时自动认领首个 open 任务）",
            required = false) String task_id,
        @Param(desc = "complete_task 时的状态：done（默认）或 blocked", required = false) String status,
        @Param(desc = "create_task 时声明的负责路径列表（避免并行改冲突）", required = false) List<String> owned_paths,
        @Param(desc = "read 时只返回 seq 大于此值的新消息", required = false) Long since_seq,
        @Param(desc = "read 时只看 @ 自己的或指定接收方的消息（默认不过滤）", required = false) String mention,
        @Param(desc = "read 时返回条数上限（默认 25，最大 100）", required = false) Integer limit) {
    }

    private final SwarmBoardService board;
    private final String sessionId;
    private final String actor;

    public SwarmBoardTool(SwarmBoardService board, String sessionId, String actor) {
        super(Args.class);
        this.board = Objects.requireNonNull(board, "board must not be null");
        this.sessionId = sessionId == null ? "" : sessionId.strip();
        this.actor = actor == null || actor.isBlank() ? "coordinator" : actor.strip();
    }

    @Override
    public String execute(Args args) {
        String action =
            args == null || args.action() == null ? "status" : args.action().strip().toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
                case "status" -> renderSnapshot(board.snapshot(sessionId));
                case "post" -> {
                    SwarmMessage msg = board.post(sessionId, actor, args.topic(), args.content());
                    yield "已发布蜂群消息 #" + msg.seq() + "（" + msg.topic() + "，sender=" + msg.sender() + "）";
                }
                case "read" -> renderMessages(board.read(sessionId, args.since_seq() == null ? 0L : args.since_seq(),
                    args.mention(), args.limit() == null ? 25 : args.limit()));
                case "create_task" -> {
                    SwarmTask task = board.createTask(sessionId, args.title(), args.owned_paths());
                    yield "已创建共享子任务 " + task.id() + "：" + task.title()
                        + (task.ownedPaths().isEmpty() ? "" : "（负责路径：" + String.join(", ", task.ownedPaths()) + "）");
                }
                case "claim_task" -> {
                    ClaimOutcome outcome = board.claimTask(sessionId, args.task_id(), actor);
                    yield outcome.claimed() ? "已认领子任务 " + outcome.task().id() + "（owner=" + outcome.task().owner()
                        + "）：" + outcome.task().title() : "ERROR: 认领失败：" + outcome.reason();
                }
                case "release_task" -> {
                    SwarmTask released = board.releaseTask(sessionId, args.task_id(), actor, args.content());
                    yield "已释放子任务 " + released.id() + " 回 open：" + released.title();
                }
                case "complete_task" -> {
                    SwarmTask done =
                        board.completeTask(sessionId, args.task_id(), actor, args.status(), args.content());
                    yield "已更新子任务 " + done.id() + " 为 " + done.status() + "（owner=" + done.owner() + "）";
                }
                default -> "ERROR: 不支持的 swarm_board action：" + action
                    + "；可用：status / post / read / create_task / claim_task / release_task / complete_task";
            };
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private static String renderSnapshot(BoardSnapshot snapshot) {
        StringBuilder out = new StringBuilder();
        out.append("## 蜂群共享任务板（").append(snapshot.tasks().size()).append(" 项任务）\n");
        if (snapshot.tasks().isEmpty()) {
            out.append("- （暂无子任务）\n");
        } else {
            for (SwarmTask task : snapshot.tasks()) {
                out.append("- [").append(task.status()).append("] ").append(task.id()).append("：").append(task.title());
                if (!task.owner().isEmpty()) {
                    out.append("（owner=").append(task.owner()).append("）");
                }
                if (!task.ownedPaths().isEmpty()) {
                    out.append(" [paths: ").append(String.join(", ", task.ownedPaths())).append(']');
                }
                if (!task.summary().isEmpty()) {
                    out.append(" — ").append(task.summary());
                }
                out.append('\n');
            }
        }
        out.append("\n## 最新消息（共 ").append(snapshot.messages().size()).append(" 条）\n");
        int start = Math.max(0, snapshot.messages().size() - 15);
        out.append(renderMessages(snapshot.messages().subList(start, snapshot.messages().size())));
        return out.toString().strip();
    }

    private static String renderMessages(List<SwarmMessage> messages) {
        if (messages.isEmpty()) {
            return "（暂无消息）";
        }
        StringBuilder out = new StringBuilder();
        for (SwarmMessage msg : messages) {
            out.append('#').append(msg.seq()).append(" [").append(msg.topic()).append("] ").append(msg.sender())
                .append("：").append(msg.content()).append('\n');
        }
        return out.toString().strip();
    }
}
