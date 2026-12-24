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
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.project.ProjectController;
import com.pilot.server.results.ResultInboxService;
import com.pilot.server.session.SessionController;

import tools.jackson.databind.ObjectMapper;

/**
 * 移动端应用级工作台快照接口：汇总任务列表、项目、待审批项与结果摘要，支持基于 revision 的条件拉取。
 */
@RestController
@RequestMapping("/api/mobile/workbench")
public class MobileWorkbenchController {

    private static final int SNAPSHOT_VERSION = 1; // 快照协议版本号
    private static final int SUMMARY_MAX_CODE_POINTS = 240; // 结果首屏摘要最大字符数
    private static final String UNKNOWN_SESSION_TITLE = "正在确认任务归属"; // 待审批项缺失会话归属时的兜底标题

    private final SessionController sessions; // 会话列表查询入口
    private final ProjectController projects; // 项目列表查询入口
    private final ApprovalBroker approvals; // 待处理审批查询器
    private final SessionRepository repository; // 审批归属会话标题查询仓储
    private final ResultInboxService results; // 结果收件箱查询服务
    private final ObjectMapper mapper; // 快照内容序列化器（用于计算 revision 指纹）
    private final AttachmentLimits limits; // 附件上传配额配置

    public MobileWorkbenchController(SessionController sessions, ProjectController projects, ApprovalBroker approvals,
        SessionRepository repository, ResultInboxService results, ObjectMapper mapper, AttachmentLimits limits) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.projects = Checks.isNotNull(projects, "projects 不能为空");
        this.approvals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.repository = Checks.isNotNull(repository, "repository 不能为空");
        this.results = Checks.isNotNull(results, "results 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
    }

    /** 手机轮询时带回上次的版本号，内容没变就不用重发整个首页。 */
    @GetMapping
    public Map<String, Object> snapshot(@RequestParam(required = false) String revision) {
        // 1. 组装首屏所需的结果摘要、会话、项目、待审批项与移动端能力声明
        var page = results.list();
        List<MobileResult> summaries = page.items().stream().map(item -> new MobileResult(item.id(), item.revision(),
            item.sessionId(), item.title(), item.state(), abbreviate(item.summary()), item.at(), item.read(),
            item.handled())).toList();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("version", SNAPSHOT_VERSION);
        snapshot.put("sessions", sessions.list(null));
        snapshot.put("projects", projects.list());
        snapshot.put("approvals", pending());
        snapshot.put("results", new MobileResultPage(summaries, page.truncated()));
        snapshot.put("capabilities", buildCapabilities());

        // 2. 计算整包内容哈希；客户端版本号未变化时仅回传轻量未变更标记
        String current = revision(snapshot);
        if (current.equals(revision)) {
            return Map.of("version", SNAPSHOT_VERSION, "revision", current, "unchanged", true);
        }
        snapshot.put("revision", current);
        return snapshot;
    }

    /** 把手机端实际可用的能力和上传限额告诉客户端，方便选附件时提前检查。 */
    private Map<String, Object> buildCapabilities() {
        AttachmentLimits mobile = limits.mobile();
        return Map.of("applicationScope", true, "idempotency", true, "attachmentsMaxBytes",
            (long)mobile.maxTotalBytes(), "attachmentsMaxFileBytes", (long)mobile.maxFileBytes(), "attachmentsMaxFiles",
            mobile.maxFiles(), "attachmentsMaxRequestBytes", mobile.maxRequestBytes(), "backgroundPush", false,
            "conditionalSnapshot", true);
    }

    private String revision(Map<String, Object> snapshot) {
        return Sha256.hex(mapper.writeValueAsString(snapshot));
    }

    /** 手机摘要按字符截断，不要在一个表情的两个编码单元之间切开。 */
    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.codePointCount(0, text.length()) <= SUMMARY_MAX_CODE_POINTS ? text
            : text.substring(0, text.offsetByCodePoints(0, SUMMARY_MAX_CODE_POINTS)) + "…";
    }

    /** 审批旁边带上会话标题，手机上不用逐条打开才能知道是哪个任务。 */
    private List<MobileApproval> pending() {
        List<PendingApproval> pending = approvals.pending();
        if (pending.isEmpty()) {
            return List.of();
        }
        return pending.stream().map(approval -> {
            String sessionId = approval.sessionId();
            String title = sessionId.isBlank() ? UNKNOWN_SESSION_TITLE
                : repository.find(sessionId).map(Session::title).orElse(UNKNOWN_SESSION_TITLE);
            return new MobileApproval(approval.callId(), approval.toolName(), approval.argsSummary(),
                approval.requestedAt(), sessionId, "", title);
        }).toList();
    }

    /** 首屏只传列表用到的摘要，完整结果由详情接口按需读取。 */
    public record MobileResult(String id, String revision, String sessionId, String title, String state, String summary,
        Instant at, boolean read, boolean handled) {
    }

    public record MobileResultPage(List<MobileResult> items, boolean truncated) {
    }

    public record MobileApproval(String callId, String toolName, String argsSummary, Instant requestedAt,
        String sessionId, String runId, String title) {
    }
}
