package com.pilot.server.session;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.run.RunStarter;
import com.pilot.server.session.lookup.SessionLookup;

import tools.jackson.databind.JsonNode;

/**
 * 会话排队消息的查询、编辑、排序、暂停与引导接口。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionQueueController {

    private final SessionService sessions; // 会话存在性查询服务
    private final RunStarter runStarter; // 运行队列读写与引导入口
    private final AttachmentService attachments; // 排队消息附件展示映射服务

    public SessionQueueController(SessionService sessions, RunStarter runStarter, AttachmentService attachments) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
    }

    /** 还没被当前运行消费的消息；空列表表示没有在排队。 */
    @GetMapping("/{id}/queue")
    public QueueResponse queue(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 暂停或恢复当前会话的消息队列；暂停不打断正在运行的一轮。 */
    @PostMapping("/{id}/queue/hold")
    public QueueResponse holdQueue(@PathVariable String id, @RequestBody(required = false) JsonNode body) {
        SessionLookup.require(sessions, id);
        boolean held = body != null && body.path("held").asBoolean(false);
        runStarter.setQueueHeld(id, held);
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 修改排队中的某一条消息，下标从 0 开始；仅未轮到的消息可编辑。 */
    @PutMapping("/{id}/queue/{index}")
    public QueueResponse editQueued(@PathVariable String id, @PathVariable int index,
        @RequestBody(required = false) QueueEditRequest request) {
        SessionLookup.require(sessions, id);
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        SessionController.requireContentWithinLimit(request.content());
        RunStarter.QueueRequirements requirements = request.constraints() == null && request.acceptance() == null ? null
            : new RunStarter.QueueRequirements(request.constraints(), request.acceptance());
        boolean edited = runStarter.editQueued(id, index, request.content(), requirements, request.revision());
        Checks.isTrue(edited, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "队列已变化或消息不存在，请刷新后重试"));
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 往前排一位：整条消息（含图片）一起移动。 */
    @PostMapping("/{id}/queue/{index}/up")
    public QueueResponse moveQueuedUp(@PathVariable String id, @PathVariable int index) {
        SessionLookup.require(sessions, id);
        boolean moved = runStarter.moveQueuedUp(id, index);
        Checks.isTrue(moved, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "这一句已经在最前面，或已经不在队列里"));
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 拖拽排序：把 index 这一句挪到 to 的位置，整条消息（含图片）一起移动。 */
    @PostMapping("/{id}/queue/{index}/move")
    public QueueResponse moveQueued(@PathVariable String id, @PathVariable int index, @RequestParam int to,
        @RequestParam(required = false) String revision) {
        SessionLookup.require(sessions, id);
        boolean moved = runStarter.moveQueued(id, index, to, revision);
        Checks.isTrue(moved, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "位置无效，或这一句已经不在队列里"));
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 删除时同时核对位置和队列版本，排在前面的消息可能刚被取走。 */
    @DeleteMapping("/{id}/queue/{index}")
    public QueueResponse removeQueued(@PathVariable String id, @PathVariable int index,
        @RequestParam(required = false) String revision) {
        SessionLookup.require(sessions, id);
        boolean removed = runStarter.removeQueued(id, index, revision);
        Checks.isTrue(removed, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "队列已变化或消息不存在，请刷新后重试"));
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 从队列里挑一条引导当前任务，运行编号和队列版本都要对得上。 */
    @PostMapping("/{id}/queue/{index}/steer")
    public QueueResponse steerQueued(@PathVariable String id, @PathVariable int index,
        @RequestBody QueueSteerRequest request) {
        SessionLookup.require(sessions, id);
        Checks.isTrue(request != null && request.runId() != null && request.revision() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少运行或队列版本，请刷新后重试"));
        Checks.isTrue(runStarter.steerQueued(id, request.runId(), index, request.revision()),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "任务或队列已变化，引导未发送，请查看最新队列"));
        return buildQueueResponse(id, runStarter, attachments);
    }

    /** 根据同一批消息生成显示列表和版本号，方便后续操作核对队列是否变化。 */
    static QueueResponse buildQueueResponse(String sessionId, RunStarter runStarter, AttachmentService attachments) {
        List<RunStarter.QueuedMessage> messages = runStarter.queuedMessages(sessionId);
        List<QueueEntry> entries = messages.stream()
            .map(message -> toQueueEntry(sessionId, message, attachments)).toList();
        return new QueueResponse(entries, RunStarter.queueRevision(messages), runStarter.queueHeld(sessionId),
            runStarter.queueWaitingReason(sessionId));
    }

    /** 把排队时保存的附件和验收要求还原成页面能预览的内容。 */
    private static QueueEntry toQueueEntry(String sessionId, RunStarter.QueuedMessage message,
        AttachmentService attachments) {
        List<AttachmentService.DisplayAttachment> displayAttachments = attachments == null ? List.of()
            : attachments.displayAttachments(sessionId, message.attachments());
        QueueRequirementsView requirements = message.requirements() == null || message.requirements().empty() ? null
            : new QueueRequirementsView(message.requirements().constraints(), message.requirements().acceptance());
        return new QueueEntry(message.content(), displayAttachments, message.imagePositions(), requirements,
            message.mode(), message.skill());
    }

    public record QueueSteerRequest(String runId, String revision) {
    }

    public record QueueEditRequest(String content, String revision, List<String> constraints, List<String> acceptance) {
        public QueueEditRequest(String content, String revision) {
            this(content, revision, null, null);
        }
    }

    /**
     * @param entries       排队消息的结构化列表，顺序即执行顺序
     * @param held          队列是否被手动暂停
     * @param waitingReason 界面展示的等待原因（手动暂停 / 等待本轮结束 / 等待验收）
     */
    public record QueueResponse(List<QueueEntry> entries, String revision, boolean held, String waitingReason) {
    }

    public record QueueEntry(String content, List<AttachmentService.DisplayAttachment> attachments,
        List<Integer> imagePositions, QueueRequirementsView requirements, String mode, String skill) {
        public QueueEntry(String content, List<AttachmentService.DisplayAttachment> attachments,
            List<Integer> imagePositions) {
            this(content, attachments, imagePositions, null, "", "");
        }

        public QueueEntry(String content, List<AttachmentService.DisplayAttachment> attachments,
            List<Integer> imagePositions, QueueRequirementsView requirements) {
            this(content, attachments, imagePositions, requirements, "", "");
        }
    }

    /** 排队消息自己的约束与验收；null 表示没有额外要求。 */
    public record QueueRequirementsView(List<String> constraints, List<String> acceptance) {
    }
}
