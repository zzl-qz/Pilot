package com.pilot.server.session;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话聚合快照组装服务：单次查验会话归属后合并元数据、计划、队列、任务、上下文与活跃运行 ID，
 * 避免控制器互相调用与重复查库。
 */
@Component
public class SessionSnapshotService {

    private final SessionService sessionService; // 会话元数据与事件计数服务
    private final PlanRepository planRepository; // 会话执行计划仓储
    private final RunStarter runStarter; // 队列、上下文与活跃运行查询入口
    private final TaskControlService taskControlService; // 任务契约状态服务
    private AttachmentService attachmentService; // 可选附件展示映射服务

    @Autowired
    public SessionSnapshotService(SessionService sessionService, PlanRepository planRepository, RunStarter runStarter,
        TaskControlService taskControlService) {
        this.sessionService = Checks.isNotNull(sessionService, "sessionService 不能为空");
        this.planRepository = Checks.isNotNull(planRepository, "planRepository 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.taskControlService = Checks.isNotNull(taskControlService, "taskControlService 不能为空");
    }

    /** 注入可选附件展示服务，用于队列条目的附件元数据渲染。 */
    @Autowired(required = false)
    public void bindAttachmentService(AttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    /** 构建单会话完整切换快照（仅执行一次会话存在性校验）。 */
    public SessionSnapshotController.SessionSnapshotResponse loadSessionSnapshot(String sessionId) {
        Session session = SessionLookup.require(sessionService, sessionId);
        SessionController.SessionResponse sessionView = buildSessionResponse(session);
        List<PlanItem> planItems = planRepository.load(sessionId);
        SessionQueueController.QueueResponse queueView =
            SessionQueueController.buildQueueResponse(sessionId, runStarter, attachmentService);
        TaskControlService.TaskContract taskContract = taskControlService.load(sessionId);
        RunStarter.ContextStatus contextStatus = runStarter.contextStatus(sessionId);
        String activeRunId = runStarter.activeRun(sessionId).orElse(null);
        return new SessionSnapshotController.SessionSnapshotResponse(sessionView, planItems, queueView, taskContract,
            contextStatus, activeRunId);
    }

    private SessionController.SessionResponse buildSessionResponse(Session session) {
        long totalEvents = sessionService.eventCount(session.id());
        int clampedCount = totalEvents > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int)totalEvents;
        return SessionController.SessionResponse.of(session, clampedCount);
    }
}
