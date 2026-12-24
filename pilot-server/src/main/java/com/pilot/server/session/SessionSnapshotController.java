package com.pilot.server.session;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.plan.PlanItem;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;

/**
 * 会话聚合快照端点（ADR-105）：把会话切换时的多次独立查询收敛为 1 次 HTTP 往返，消除连接池瀑布阻塞。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionSnapshotController {

    private final SessionSnapshotService snapshotService; // 会话聚合快照组装服务

    public SessionSnapshotController(SessionSnapshotService snapshotService) {
        this.snapshotService = Checks.isNotNull(snapshotService, "snapshotService 不能为空");
    }

    /** 一次性返回会话元数据、当前计划、消息队列、任务契约、上下文占用及活跃运行 ID。 */
    @GetMapping("/{id}/snapshot")
    public SessionSnapshotResponse fetchSessionSnapshot(@PathVariable String id) {
        return snapshotService.loadSessionSnapshot(id);
    }

    /** 聚合返回单会话切换所需的全部非历史元状态。 */
    public record SessionSnapshotResponse(SessionController.SessionResponse session, List<PlanItem> plan,
        SessionQueueController.QueueResponse queue, TaskControlService.TaskContract task,
        RunStarter.ContextStatus context, String activeRunId) {
    }
}
