package com.pilot.server.multi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.message.ToolNames;
import com.pilot.core.multi.swarm.SwarmBoardService;
import com.pilot.server.run.SwarmMode;
import com.pilot.server.run.TeamworkMode;

class SwarmAndTeamworkTest {

    @Test
    void parsesTeamworkAndSwarmSlashCommands() {
        TeamworkMode teamwork = TeamworkMode.parse("/teamwork 拆分前后端并行实现用户中心");
        assertTrue(teamwork.active());
        assertEquals("拆分前后端并行实现用户中心", teamwork.prompt());
        assertFalse(TeamworkMode.parse("/teamworkx 忽略").active());

        SwarmMode swarm = SwarmMode.parse("  /swarm 多代理并行完成模块改造 ");
        assertTrue(swarm.active());
        assertEquals("多代理并行完成模块改造", swarm.prompt());
        assertFalse(SwarmMode.parse("普通请求").active());
    }

    @Test
    void swarmBoardToolCreatesClaimsCompletesAndReadsMessages() {
        SwarmBoardService board = new SwarmBoardService();
        SwarmBoardTool coordinator = new SwarmBoardTool(board, "ses_swarm", "coordinator");
        SwarmBoardTool workerA = new SwarmBoardTool(board, "ses_swarm", "worker_a");
        SwarmBoardTool workerB = new SwarmBoardTool(board, "ses_swarm", "worker_b");

        assertEquals(ToolNames.SWARM_BOARD, coordinator.name());
        assertTrue(coordinator.readOnly());

        String created = coordinator.execute(new SwarmBoardTool.Args("create_task", null, null, "补充 API 契约", null, null,
            List.of("pilot-server/api"), null, null, null));
        assertTrue(created.contains("task_1"));

        String claimA = workerA
            .execute(new SwarmBoardTool.Args("claim_task", null, null, null, "task_1", null, null, null, null, null));
        assertTrue(claimA.contains("已认领子任务 task_1"));

        String claimB = workerB
            .execute(new SwarmBoardTool.Args("claim_task", null, null, null, "task_1", null, null, null, null, null));
        assertTrue(claimB.startsWith("ERROR:"), "重复认领同一任务应返回明确拒绝");

        String posted = workerA.execute(
            new SwarmBoardTool.Args("post", "@worker_b 已锁定响应字段", "decision", null, null, null, null, null, null, null));
        assertTrue(posted.contains("#1"));

        String inboxB =
            workerB.execute(new SwarmBoardTool.Args("read", null, null, null, null, null, null, 0L, "worker_b", 10));
        assertTrue(inboxB.contains("已锁定响应字段"));

        String completed = workerA.execute(
            new SwarmBoardTool.Args("complete_task", "单测全绿", null, null, "task_1", "done", null, null, null, null));
        assertTrue(completed.contains("done"));

        String snapshot = coordinator
            .execute(new SwarmBoardTool.Args("status", null, null, null, null, null, null, null, null, null));
        assertTrue(snapshot.contains("[done] task_1"));
        assertTrue(snapshot.contains("@coordinator"));

        // 测试 auto-claim 与 release_task
        coordinator.execute(new SwarmBoardTool.Args("create_task", null, null, "补充监控指标", null, null,
            List.of("pilot-core/metrics"), null, null, null));
        String autoClaimed = workerB
            .execute(new SwarmBoardTool.Args("claim_task", null, null, null, null, null, null, null, null, null));
        assertTrue(autoClaimed.contains("已认领子任务 task_2"), autoClaimed);
        String released = workerB.execute(
            new SwarmBoardTool.Args("release_task", "暂由其他成员接手", null, null, "task_2", null, null, null, null, null));
        assertTrue(released.contains("已释放子任务 task_2 回 open"), released);
        String reclaimed = workerA
            .execute(new SwarmBoardTool.Args("claim_task", null, null, null, "task_2", null, null, null, null, null));
        assertTrue(reclaimed.contains("已认领子任务 task_2"), reclaimed);
    }

    @Test
    void swarmBoardEndpointsExposeSnapshotAndUserPosts(@TempDir Path tempDir) {
        SwarmBoardService board = new SwarmBoardService();
        board.createTask("ses_http", "清理冗余配置", List.of("pilot-core"));
        SwarmBoardService.SwarmMessage posted = board.post("ses_http", "user", "decision", "@all 保持向后兼容");
        assertEquals("user", posted.sender());
        assertEquals(1, board.snapshot("ses_http").tasks().size());
        assertEquals(1, board.snapshot("ses_http").messages().size());
        assertTrue(tempDir.isAbsolute());
    }
}
