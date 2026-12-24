package com.pilot.server.session;

import java.time.Instant;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.plan.PlanItem;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.skill.SkillService;
import com.pilot.server.workspace.RunSnapshotService;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 会话核心 REST 接口门面：承接会话生命周期、工作区/权限配置、上下文压缩与消息运行调度端点。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    private final SessionService sessions; // 会话元数据与事件服务
    private final RunStarter runStarter; // 活跃运行、上下文与建议查询入口
    private final PlanRepository plans; // 会话执行计划仓储
    private final SessionCleanupService cleanup; // 会话级联删除服务
    private final SessionLifecycleHelper lifecycle; // 会话生命周期与配置协作器
    private final SessionRunCoordinator runs; // 消息发送与运行调度协作器

    /** 会话本身的操作和在会话里发起的一次运行分开处理。 */
    public SessionController(SessionService sessions, RunStarter runStarter, WorkspaceService workspaces,
        EffectivePermissionResolver permissions, AgentProperties agentProperties, PlanRepository plans,
        AttachmentService attachments, ProjectRepository projects, SessionCleanupService cleanup, SkillService skills,
        ConversationRepository conversations) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        Checks.isNotNull(workspaces, "workspaces 不能为空");
        Checks.isNotNull(permissions, "permissions 不能为空");
        Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.plans = Checks.isNotNull(plans, "plans 不能为空");
        Checks.isNotNull(attachments, "attachments 不能为空");
        Checks.isNotNull(projects, "projects 不能为空");
        this.cleanup = Checks.isNotNull(cleanup, "cleanup 不能为空");
        Checks.isNotNull(skills, "skills 不能为空");
        Checks.isNotNull(conversations, "conversations 不能为空");
        // 改目录和删除交给会话管理，准备消息、附件和启动任务交给运行入口。
        this.lifecycle = new SessionLifecycleHelper(sessions, runStarter, workspaces, permissions, agentProperties,
            projects, cleanup, conversations);
        this.runs = new SessionRunCoordinator(sessions, runStarter, agentProperties, attachments, cleanup, skills,
            conversations);
    }

    @Autowired(required = false)
    void setMessageLibrary(MessageLibrary messageLibrary) {
        lifecycle.setMessageLibrary(messageLibrary);
    }

    @Autowired(required = false)
    void setWorktrees(GitWorktrees worktrees) {
        lifecycle.setWorktrees(worktrees);
        runs.setWorktrees(worktrees);
    }

    @Autowired(required = false)
    void setSnapshots(RunSnapshotService snapshots) {
        runs.setSnapshots(snapshots);
    }

    /** 在项目下新建对话；同一项目最多保留一条未归档空白对话，未确认 replaceBlank 时返回 409。 */
    @PostMapping
    public SessionResponse create(@RequestBody(required = false) CreateSessionRequest request) {
        return lifecycle.create(request);
    }

    /** 从当前对话分叉出一条临时侧边对话，继承工作区、项目与模型记忆，不加入主列表。 */
    @PostMapping("/{id}/side")
    public SessionResponse openSide(@PathVariable String id) {
        return lifecycle.openSide(id);
    }

    /** 旁路只读追问（/btw）：不占用主轮、不撞工作区写锁，可并发基于父会话上下文回答支线问题。 */
    @PostMapping("/{id}/btw")
    public ResponseEntity<BtwResponse> askBtw(@PathVariable String id, @RequestBody BtwRequest request) {
        return runs.askBtw(id, request);
    }

    /** 归档或取消归档：归档对话不进主列表，但历史与事件完整保留。 */
    @PatchMapping("/{id}/archive")
    public SessionResponse archive(@PathVariable String id, @RequestBody(required = false) ArchiveRequest request) {
        return lifecycle.archive(id, request);
    }

    /** 会话列表（按创建时间倒序），供工作台聚合与移动端调用。 */
    public List<SessionResponse> list(String projectId) {
        return list(projectId, null);
    }

    @GetMapping
    public List<SessionResponse> list(@RequestParam(name = "projectId", required = false) String projectId,
        @RequestParam(name = "q", required = false) String query) {
        return lifecycle.list(projectId, query);
    }

    /** 切换对话当前使用的文件夹；项目下对话仅允许在项目绑定目录之间切换。 */
    @PatchMapping("/{id}/workspace")
    public SessionResponse switchWorkspace(@PathVariable String id,
        @RequestBody(required = false) WorkspaceRequest request) {
        return lifecycle.switchWorkspace(id, request);
    }

    @GetMapping("/{id}")
    public SessionResponse get(@PathVariable String id) {
        return lifecycle.get(id);
    }

    @PatchMapping("/{id}")
    public SessionResponse rename(@PathVariable String id, @RequestBody(required = false) RenameRequest request) {
        return lifecycle.rename(id, request);
    }

    @PatchMapping("/{id}/preferences")
    public SessionResponse preferences(@PathVariable String id, @RequestBody PreferencesRequest request) {
        return lifecycle.preferences(id, request);
    }

    @PutMapping("/{id}/permission-mode")
    public PermissionModeResponse updatePermissionMode(@PathVariable String id,
        @RequestBody(required = false) PermissionModeRequest request) {
        return lifecycle.updatePermissionMode(id, request);
    }

    @GetMapping("/{id}/permission-mode")
    public PermissionModeResponse permissionMode(@PathVariable String id) {
        return lifecycle.permissionMode(id);
    }

    @PutMapping("/{id}/sandbox-mode")
    public SandboxModeResponse updateSandboxMode(@PathVariable String id,
        @RequestBody(required = false) SandboxModeRequest request) {
        return lifecycle.updateSandboxMode(id, request);
    }

    @GetMapping("/{id}/sandbox-mode")
    public SandboxModeResponse sandboxMode(@PathVariable String id) {
        return lifecycle.sandboxMode(id);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) {
        Checks.isTrue(cleanup.delete(id), () -> SessionLookup.notFound(id));
        return ResponseEntity.noContent().build();
    }

    /** 断线重连后校准界面：告诉前端该会话是否仍有运行在进行。 */
    @GetMapping("/{id}/runs/active")
    public ActiveRunResponse activeRun(@PathVariable String id) {
        requireSession(id);
        return new ActiveRunResponse(id, runStarter.activeRun(id).orElse(null));
    }

    /** 上下文占用视图：读取模型记忆占用，而非聊天事件条数。 */
    @GetMapping("/{id}/context")
    public RunStarter.ContextStatus context(@PathVariable String id) {
        requireSession(id);
        return runStarter.contextStatus(id);
    }

    /** 主动压缩模型记忆；聊天与审计事件完整保留。 */
    @PostMapping("/{id}/context/compact")
    public RunStarter.CompactionResult compactContext(@PathVariable String id,
        @RequestBody(required = false) CompactRequest request) {
        requireSession(id);
        try {
            return runStarter.compactContext(id, request == null ? null : request.focus());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    /** 空闲会话的空输入框下一步灰色建议。 */
    @PostMapping("/{id}/next-step-suggestion")
    public RunStarter.NextStepSuggestionResponse nextStepSuggestion(@PathVariable String id,
        @RequestBody(required = false) NextStepSuggestionRequest request) {
        requireSession(id);
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        return runStarter.suggestNextStep(id, force);
    }

    /** 用上一次的用户输入重跑一轮，优先按检查点恢复模型记忆。 */
    @PostMapping("/{id}/regenerate")
    public MessageResponse regenerate(@PathVariable String id,
        @RequestBody(required = false) RegenerateRequest request) {
        return runs.regenerate(id, request);
    }

    /** 继续上一次被中断的运行：直接恢复已落盘的对话记忆，不改写历史语义。 */
    @PostMapping("/{id}/continue")
    public MessageResponse continueRun(@PathVariable String id) {
        return runs.continueRun(id);
    }

    /** 编辑并重发已发出的某一句历史消息，截断该句及后续事件并开启新运行。 */
    @PostMapping("/{id}/resend")
    public MessageResponse resend(@PathVariable String id, @RequestBody(required = false) ResendRequest request,
        HttpServletRequest httpRequest) {
        return runs.resend(id, request, httpRequest);
    }

    /** 当前计划清单：前端刷新后据此恢复 checklist。 */
    @GetMapping("/{id}/plan")
    public PlanResponse plan(@PathVariable String id) {
        requireSession(id);
        return new PlanResponse(plans.load(id));
    }

    @PostMapping("/{id}/steer")
    public ResponseEntity<MessageResponse> steer(@PathVariable String id, @RequestBody SteerRequest request) {
        return runs.steer(id, request);
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<MessageResponse> sendMessage(@PathVariable String id, @RequestBody MessageRequest request,
        HttpServletRequest httpRequest) {
        return runs.sendMessage(id, request, httpRequest);
    }

    @GetMapping(value = "/{id}/export", produces = "text/markdown;charset=UTF-8")
    public ResponseEntity<String> export(@PathVariable String id) {
        return lifecycle.export(id);
    }

    static void requireContentWithinLimit(String content) {
        SessionMessagePreparer.requireContentWithinLimit(content);
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }

    public record BtwRequest(String content, String reasoningEffort) {
    }

    public record BtwResponse(String sideSessionId, String runId) {
    }

    public record ArchiveRequest(Boolean archived) {
    }

    public record WorkspaceRequest(String workspace) {
    }

    public record PreferencesRequest(Boolean pinned, Boolean unread) {
    }

    public record PermissionModeRequest(String mode) {
    }

    public record PermissionModeResponse(String sessionId, String permissionMode, String source) {
    }

    public record SandboxModeRequest(String mode) {
    }

    public record SandboxModeResponse(String sessionId, String sandboxMode, boolean sandboxEnabled, String source) {
    }

    public record NextStepSuggestionRequest(Boolean force) {
    }

    public record PlanResponse(List<PlanItem> plan) {
    }

    public record SteerRequest(String content, String runId) {
    }

    public record CreateSessionRequest(String title, String workspace, String projectId, Boolean replaceBlank) {
    }

    public record RenameRequest(String title) {
    }

    public record CompactRequest(String focus) {
    }

    public record MessageRequest(String content, List<AttachmentService.Inbound> attachments,
        TaskControlService.Requirements task, String skill, List<Integer> imagePositions, String mode,
        String conflictPolicy, String reasoningEffort, String modelProfileId, Boolean boost) {
        public MessageRequest(String content, List<AttachmentService.Inbound> attachments,
            TaskControlService.Requirements task) {
            this(content, attachments, task, null, List.of(), null, null, null, null, null);
        }

        public MessageRequest(String content, List<AttachmentService.Inbound> attachments,
            TaskControlService.Requirements task, String skill, List<Integer> imagePositions) {
            this(content, attachments, task, skill, imagePositions, null, null, null, null, null);
        }

        public MessageRequest(String content, List<AttachmentService.Inbound> attachments,
            TaskControlService.Requirements task, String skill, List<Integer> imagePositions, String mode) {
            this(content, attachments, task, skill, imagePositions, mode, null, null, null, null);
        }

        public MessageRequest(String content, List<AttachmentService.Inbound> attachments,
            TaskControlService.Requirements task, String skill, List<Integer> imagePositions, String mode,
            String conflictPolicy) {
            this(content, attachments, task, skill, imagePositions, mode, conflictPolicy, null, null, null);
        }
    }

    public record ResendRequest(Long sequence, String content, Boolean rollbackCode,
        List<AttachmentService.Inbound> attachments, List<Integer> imagePositions, String mode, String skill,
        String reasoningEffort, Boolean boost) {
        public ResendRequest(Long sequence, String content) {
            this(sequence, content, false, null, List.of(), null, null, null, null);
        }

        public ResendRequest(Long sequence, String content, Boolean rollbackCode) {
            this(sequence, content, rollbackCode, null, List.of(), null, null, null, null);
        }
    }

    public record RegenerateRequest(Boolean rollbackCode) {
    }

    public record MessageResponse(String sessionId, String runId, String workspace, String worktreeBranch) {
        public MessageResponse(String sessionId, String runId) {
            this(sessionId, runId, null, null);
        }
    }

    public record ActiveRunResponse(String sessionId, String runId) {
    }

    public record SessionResponse(String id, String title, Instant createdAt, SessionStatus status, String workspace,
        String projectId, boolean isBlank, boolean archived, int eventCount, String parentSessionId, Instant updatedAt,
        boolean pinned, boolean unread, boolean titleManual, long historyRevision, String forkedFromSessionId,
        long forkedAtSequence, String forkedFromTitle, boolean scratch) {
        static SessionResponse of(Session session, int eventCount) {
            return new SessionResponse(session.id(), session.title(), session.createdAt(), session.status(),
                session.workspace(), session.projectId(), session.isBlank(), session.archived(), eventCount,
                session.parentSessionId(), session.updatedAt(), session.pinned(), session.unread(),
                session.titleManual(), session.historyRevision(), session.forkedFromSessionId(),
                session.forkedAtSequence(), session.forkedFromTitle(), session.scratch());
        }
    }
}
