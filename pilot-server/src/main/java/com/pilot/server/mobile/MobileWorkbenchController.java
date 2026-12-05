package com.pilot.server.mobile;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.approval.PendingApproval;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.util.Sha256;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.project.ProjectController;
import com.pilot.server.results.ResultInboxService;
import com.pilot.server.session.SessionController;

import tools.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

/** 应用级移动快照；无须打开某条任务即可发现其他任务的审批和结果。 */
@RestController
@RequestMapping("/api/mobile/workbench")
@RequiredArgsConstructor
public class MobileWorkbenchController {
    private final SessionController sessions;
    private final ProjectController projects;
    private final ApprovalBroker approvals;
    private final SessionRepository repository;
    private final ResultInboxService results;
    private final ObjectMapper mapper;
    private final AttachmentLimits limits;

    @GetMapping
    public Map<String, Object> snapshot(@RequestParam(required = false) String revision) {
        var page = results.list();
        var summaries = page.items().stream().map(item -> new MobileResult(item.id(), item.revision(), item.sessionId(),
            item.title(), item.state(), abbreviate(item.summary()), item.at(), item.read(), item.handled())).toList();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("version", 1);
        snapshot.put("sessions", sessions.list(null));
        snapshot.put("projects", projects.list());
        snapshot.put("approvals", pending());
        snapshot.put("results", new MobileResultPage(summaries, page.truncated()));
        AttachmentLimits mobile = limits.mobile();
        snapshot.put("capabilities",
            Map.of("applicationScope", true, "idempotency", true, "attachmentsMaxBytes", (long)mobile.maxTotalBytes(),
                "attachmentsMaxFileBytes", (long)mobile.maxFileBytes(), "attachmentsMaxFiles", mobile.maxFiles(),
                "attachmentsMaxRequestBytes", mobile.maxRequestBytes(), "backgroundPush", false, "conditionalSnapshot",
                true));
        String current = revision(snapshot);
        if (current.equals(revision)) {
            return Map.of("version", 1, "revision", current, "unchanged", true);
        }
        snapshot.put("revision", current);
        return snapshot;
    }

    private String revision(Map<String, Object> snapshot) {
        return Sha256.hex(mapper.writeValueAsString(snapshot));
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.codePointCount(0, text.length()) <= 240 ? text
            : text.substring(0, text.offsetByCodePoints(0, 240)) + "…";
    }

    /** 首屏只传列表用到的摘要，完整结果由已有详情接口按需读取。 */
    public record MobileResult(String id, String revision, String sessionId, String title, String state, String summary,
        Instant at, boolean read, boolean handled) {
    }

    public record MobileResultPage(List<MobileResult> items, boolean truncated) {
    }

    private List<MobileApproval> pending() {
        List<PendingApproval> pending = approvals.pending();
        if (pending.isEmpty()) {
            return List.of();
        }
        return pending.stream().map(approval -> {
            String sessionId = approval.sessionId();
            String title = sessionId.isBlank() ? "正在确认任务归属"
                : repository.find(sessionId).map(session -> session.title()).orElse("正在确认任务归属");
            return new MobileApproval(approval.callId(), approval.toolName(), approval.argsSummary(),
                approval.requestedAt(), sessionId, "", title);
        }).toList();
    }

    public record MobileApproval(String callId, String toolName, String argsSummary, Instant requestedAt,
        String sessionId, String runId, String title) {
    }
}
