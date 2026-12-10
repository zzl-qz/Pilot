// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.session;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话聚合快照组装服务：单次查验会话归属后合并元数据、计划、队列、任务、上下文与活跃运行 ID，
 * 避免控制器互相调用与重复查库。
 */
@Component
public final class SessionSnapshotService {
    private final SessionService sessionService;
    private final PlanRepository planRepository;
    private final RunStarter runStarter;
    private final TaskControlService taskControlService;
    private AttachmentService attachmentService;

    /**
     * 注入会话快照组装核心依赖（严格控制在 4 个参数以内）。
     *
     * <p>示例：
     * <pre>{@code
     * SessionSnapshotService service = new SessionSnapshotService(sessions, plans, runStarter, tasks);
     * }</pre>
     */
    @Autowired
    public SessionSnapshotService(SessionService sessionService, PlanRepository planRepository, RunStarter runStarter,
        TaskControlService taskControlService) {
        this.sessionService = sessionService;
        this.planRepository = planRepository;
        this.runStarter = runStarter;
        this.taskControlService = taskControlService;
    }

    /**
     * 注入可选附件展示服务，用于队列条目的附件元数据渲染。
     *
     * <p>示例：
     * <pre>{@code
     * service.bindAttachmentService(attachmentService);
     * }</pre>
     */
    @Autowired(required = false)
    public void bindAttachmentService(AttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    /**
     * 构建单会话完整切换快照（仅执行一次会话存在性校验）。
     *
     * <p>示例：
     * <pre>{@code
     * SessionSnapshotResponse snapshot = service.loadSessionSnapshot("session-1");
     * }</pre>
     */
    public SessionSnapshotController.SessionSnapshotResponse loadSessionSnapshot(String sessionId) {
        Session session = SessionLookup.require(sessionService, sessionId);
        SessionController.SessionResponse sessionView = buildSessionResponse(session);
        List<PlanItem> planItems = planRepository.load(sessionId);
        SessionQueueController.QueueResponse queueView = buildQueueResponse(sessionId);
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

    private SessionQueueController.QueueResponse buildQueueResponse(String sessionId) {
        List<RunStarter.QueuedMessage> queued = runStarter.queuedMessages(sessionId);
        List<SessionQueueController.QueueEntry> entries =
            queued.stream().map(message -> toQueueEntry(sessionId, message)).toList();
        return new SessionQueueController.QueueResponse(entries, RunStarter.queueRevision(queued),
            runStarter.queueHeld(sessionId), runStarter.queueWaitingReason(sessionId));
    }

    private SessionQueueController.QueueEntry toQueueEntry(String sessionId, RunStarter.QueuedMessage message) {
        List<AttachmentService.DisplayAttachment> attachments = attachmentService == null ? List.of()
            : attachmentService.displayAttachments(sessionId, message.attachments());
        SessionQueueController.QueueRequirementsView requirements =
            message.requirements() == null || message.requirements().empty() ? null
                : new SessionQueueController.QueueRequirementsView(message.requirements().constraints(),
                    message.requirements().acceptance());
        return new SessionQueueController.QueueEntry(message.content(), attachments, message.imagePositions(),
            requirements, message.mode(), message.skill());
    }
}
