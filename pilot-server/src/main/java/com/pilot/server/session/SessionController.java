package com.pilot.server.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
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

import com.pilot.core.event.EventEnvelope;
import com.pilot.core.event.RunStarted;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.Attachment;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.model.SessionStatus;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.core.session.repository.PlanRepository;
import com.pilot.core.skill.SkillProblem;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.run.GrillMode;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.RunSubmissionService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.WorkspaceBusyException;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.skill.SkillService;
import com.pilot.server.workspace.RunSnapshotService;
import com.pilot.server.workspace.WorkspaceService;

import lombok.RequiredArgsConstructor;

@RestController
@RequestMapping("/api/sessions")
@RequiredArgsConstructor
public class SessionController {
    private static final String DEFAULT_TITLE = "未命名会话";
    private final SessionService sessions;
    private final RunStarter runStarter;
    private final WorkspaceService workspaces;
    private final EffectivePermissionResolver permissions;
    private final AgentProperties agentProperties;
    private final PlanRepository plans;
    private final AttachmentService attachments;
    private final ProjectRepository projects;
    private final SessionCleanupService cleanup;
    private final SkillService skills;
    private final ConversationRepository conversations;
    private GitWorktrees worktrees;
    private RunSnapshotService snapshots;
    private MessageLibrary messageLibrary;

    @Autowired(required = false)
    void setMessageLibrary(MessageLibrary messageLibrary) {
        this.messageLibrary = messageLibrary;
    }

    @Autowired(required = false)
    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    @Autowired(required = false)
    void setSnapshots(RunSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    /**
     * 在项目下新建对话。
     *
     * <p>同一项目最多只有一条「未归档的空白对话」。已经有的话返回 409，
     * 由界面问用户「归档旧的再新建」还是「回去用旧的」——不静默复用，
     * 也不允许把空白对话堆起来（用户看不见的会话最难收拾）。
     *
     * @param request 为 true 时表示用户已确认「归档旧空白对话并新建」
     */
    @PostMapping
    public SessionResponse create(@RequestBody(required = false) CreateSessionRequest request) {
        String title =
            request == null || request.title() == null || request.title().isBlank() ? DEFAULT_TITLE : request.title();
        String projectId = request == null ? null : blankToNull(request.projectId());
        Project project = projectId == null ? null : requireProject(projectId);

        if (project != null) {
            Optional<Session> existingBlank = sessions.findBlank(projectId);
            if (existingBlank.isPresent()) {
                String blankId = existingBlank.get().id();
                boolean hasPendingWork =
                    runStarter.activeRun(blankId).isPresent() || !runStarter.queuedMessages(blankId).isEmpty();
                if (hasPendingWork) {
                    // 已有运行中或排队任务的会话绝不能当作空壳归档
                    sessions.markUsed(blankId, null);
                } else {
                    Checks.isTrue(request.replaceBlank() != null && request.replaceBlank(),
                        () -> new ResponseStatusException(HttpStatus.CONFLICT,
                            "该项目已有未使用的空白对话（" + blankId + "），请先归档它再新建，或者直接回到那条对话。"));
                    sessions.setArchived(blankId, true);
                }
            }
        }
        Session session = sessions.createSession(title, workspaceOf(request, project), projectId, true);
        if (request != null && request.title() != null && !request.title().isBlank()) {
            sessions.rename(session.id(), title);
            session = requireSession(session.id());
        }
        return SessionResponse.of(session, 0);
    }

    /**
     * 从当前对话分叉出一条临时侧边对话（对齐 Codex 的 /side）。
     *
     * <p>语义：拿到父对话的工作区、项目和模型记忆，但事件记录另起一份——
     * 面板里只显示侧边问答，主任务的工具流水不会混进来，主任务也不受影响。
     * 侧边对话不加入会话列表（见 {@link #list(String)}），关掉面板后由前端删除。
     *
     * <p>不允许在侧边对话里再开侧边对话：Codex 也是这么限制的，
     * 否则一个 /side 会无限套娃，用户很难回到主线。
     */
    @PostMapping("/{id}/side")
    public SessionResponse openSide(@PathVariable String id) {
        Session parent = requireSession(id);
        Checks.isTrue(!parent.isSide(), () -> new ResponseStatusException(HttpStatus.CONFLICT, "侧边对话里不能再开侧边对话，请回到主对话"));
        Session side = sessions.createSession("侧边对话", parent.workspace(), parent.projectId(), false, parent.id());
        try {
            // 继承父对话的模型记忆：侧边问「这里为什么这么写」才有上下文可看
            conversations.save(side.id(), conversations.load(parent.id()));
        } catch (RuntimeException e) {
            cleanup.delete(side.id());
            throw e;
        }
        return SessionResponse.of(side, 0);
    }

    /**
     * 旁路只读追问（对齐 Antigravity `/btw`）：不占用主轮、不改文件、不撞工作区写锁，
     * 在主任务运行期间也可并发基于父会话上下文回答支线问题。
     */
    @PostMapping("/{id}/btw")
    public ResponseEntity<BtwResponse> askBtw(@PathVariable String id, @RequestBody BtwRequest request) {
        Session parent = requireSession(id);
        Checks.isTrue(!parent.isSide(), () -> new ResponseStatusException(HttpStatus.CONFLICT, "侧边对话里不能再开旁路追问，请回到主对话"));
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        requireContentWithinLimit(request.content());
        String cleanQuestion = request.content().strip();
        String effort = normalizeReasoningEffort(request.reasoningEffort());
        Session side = sessions.createSession("旁路追问", parent.workspace(), parent.projectId(), false, parent.id());
        try {
            conversations.save(side.id(), conversations.load(parent.id()));
            String runId = runStarter.claimRun(side.id(), "plan")
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "旁路追问启动失败，请重试"));
            RunSubmissionService.start(sessions, runStarter, side.id(), runId, cleanQuestion,
                new RunStarter.StartOptions(List.of(), List.of(), null, null, "plan", false, effort, null, false));
            return ResponseEntity.ok(new BtwResponse(side.id(), runId));
        } catch (RuntimeException e) {
            cleanup.delete(side.id());
            throw e;
        }
    }

    public record BtwRequest(String content, String reasoningEffort) {
    }

    public record BtwResponse(String sideSessionId, String runId) {
    }

    /** 归档 / 取消归档：归档的对话不进主列表，但历史与事件都保留。 */
    @PatchMapping("/{id}/archive")
    public SessionResponse archive(@PathVariable String id, @RequestBody(required = false) ArchiveRequest request) {
        requireSession(id);
        boolean archived = request == null || request.archived() == null || request.archived();
        sessions.setArchived(id, archived);
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    public record ArchiveRequest(Boolean archived) {
    }

    /**
     * 决定新对话的工作区。
     *
     * <p>属于项目时只能选项目绑定的文件夹（不传就用第一个），避免「项目绑 A、对话跑在 B」
     * 这种在界面上看不出来的错位；不属于项目时保持旧行为，可以指定任意存在的目录。
     */
    private String workspaceOf(CreateSessionRequest request, Project project) {
        String raw = request == null ? null : blankToNull(request.workspace());
        if (project != null) {
            String folder = raw == null ? project.primaryFolder() : insideProject(project, raw);
            return Checks.isNotNull(folder,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目还没有绑定文件夹，请先在项目设置里添加目录"));
        }
        if (raw == null) {
            return agentProperties.workspace();
        }
        try {
            Path dir = workspaces.requireDirectory(raw);
            // 普通「新建对话」不应继承某个旧会话的私有 worktree，自动回到其基础仓库目录
            if (worktrees != null) {
                Optional<GitWorktrees.Meta> wt = worktrees.findByPath(dir);
                if (wt.isPresent()) {
                    return workspaces.requireDirectory(wt.get().base()).toString();
                }
            }
            return dir.toString();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 把路径规范化为项目里登记的写法（解析符号链接，兼容 macOS /var -> /private/var 等别名）；不属于该项目时 400。 */
    private String insideProject(Project project, String raw) {
        Path candidate;
        try {
            candidate = canonicalPath(Path.of(raw));
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "路径不合法: " + raw);
        }
        for (String folder : project.folders()) {
            if (canonicalPath(Path.of(folder)).equals(candidate)) {
                return folder;
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该目录不在项目绑定的文件夹里: " + raw);
    }

    private static Path canonicalPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private Project requireProject(String projectId) {
        return Checks.isNotNull(projects.find(projectId).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + projectId));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * 会话列表（按创建时间倒序），供侧栏展示。
     *
     * <p>侧边对话是主对话的临时分叉，不进主列表：否则关闭面板后它还会以一条「未分组」
     * 对话的身份留在侧栏里，用户也不知道那是什么。
     *
     * @param projectId 只看某个项目；传 {@code none} 表示未分组的历史会话；不传表示全部
     */
    public List<SessionResponse> list(String projectId) {
        return list(projectId, null);
    }

    @GetMapping
    public List<SessionResponse> list(@RequestParam(name = "projectId", required = false) String projectId,
        @RequestParam(name = "q", required = false) String query) {
        if (query != null && !query.isBlank()) {
            List<Session> matched = messageLibrary != null ? messageLibrary.searchSessions(query, projectId, 100)
                : filterSessionsByMeta(loadSessionsByProject(projectId), query);
            return matched.stream().filter(session -> !session.isSide()).map(session -> SessionResponse.of(session, 0))
                .toList();
        }
        return loadSessionsByProject(projectId).stream().filter(session -> !session.isSide())
            .map(session -> SessionResponse.of(session, 0)).toList();
    }

    private List<Session> loadSessionsByProject(String projectId) {
        if (projectId == null) {
            return sessions.list();
        }
        if ("none".equals(projectId)) {
            return sessions.listByProject(null);
        }
        return sessions.listByProject(projectId);
    }

    private static List<Session> filterSessionsByMeta(List<Session> source, String query) {
        String lower = query.strip().toLowerCase(Locale.ROOT);
        return source.stream().filter(s -> (s.title() != null && s.title().toLowerCase(Locale.ROOT).contains(lower))
            || (s.workspace() != null && s.workspace().toLowerCase(Locale.ROOT).contains(lower))).toList();
    }

    /**
     * 切换对话当前使用的文件夹：只允许项目绑定的目录。
     * 下一次运行才会用新目录，进行中的运行不受影响。
     */
    @PatchMapping("/{id}/workspace")
    public SessionResponse switchWorkspace(@PathVariable String id,
        @RequestBody(required = false) WorkspaceRequest request) {
        Session session = requireSession(id);
        Checks.isTrue(request != null && request.workspace() != null && !request.workspace().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "workspace must not be blank"));
        String target;
        if (session.projectId() == null) {
            try {
                target = workspaces.requireDirectory(request.workspace()).toString();
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        } else {
            target = insideProject(requireProject(session.projectId()), request.workspace());
        }
        sessions.moveToWorkspace(id, target);
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    public record WorkspaceRequest(String workspace) {
    }

    @GetMapping("/{id}")
    public SessionResponse get(@PathVariable String id) {
        Session session = requireSession(id);
        return SessionResponse.of(session, countOf(id));
    }

    @PatchMapping("/{id}")
    public SessionResponse rename(@PathVariable String id, @RequestBody(required = false) RenameRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && request.title() != null && !request.title().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "title must not be blank"));
        String stripped = request.title().strip();
        Checks.isTrue(stripped.codePointCount(0, stripped.length()) <= 120,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "标题不能超过 120 个字符"));
        sessions.rename(id, request.title());
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    @PatchMapping("/{id}/preferences")
    public SessionResponse preferences(@PathVariable String id, @RequestBody PreferencesRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && (request.pinned() != null || request.unread() != null),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供置顶或未读状态"));
        sessions.updatePreferences(id, request.pinned(), request.unread());
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    public record PreferencesRequest(Boolean pinned, Boolean unread) {
    }

    @PutMapping("/{id}/permission-mode")
    public PermissionModeResponse updatePermissionMode(@PathVariable String id,
        @RequestBody(required = false) PermissionModeRequest request) {
        requireSession(id);
        String raw = request == null ? null : request.mode();
        PermissionMode mode = null;
        if (raw != null && !raw.isBlank() && !"inherit".equalsIgnoreCase(raw.strip())) {
            try {
                mode = PermissionMode.valueOf(raw.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "不支持的权限模式：" + raw.strip() + "（READ_ONLY / ASK / AUTO_EDIT / AUTO / inherit）");
            }
        }
        var existing = permissions.sessionOverride(id);
        permissions.setSessionOverride(id, mode, existing.sandboxMode());
        return permissionMode(id);
    }

    @GetMapping("/{id}/permission-mode")
    public PermissionModeResponse permissionMode(@PathVariable String id) {
        requireSession(id);
        var effective = permissions.resolve(id);
        return new PermissionModeResponse(id, effective.mode().name(), effective.modeSource().name());
    }

    public record PermissionModeRequest(String mode) {
    }

    public record PermissionModeResponse(String sessionId, String permissionMode, String source) {
    }

    @PutMapping("/{id}/sandbox-mode")
    public SandboxModeResponse updateSandboxMode(@PathVariable String id,
        @RequestBody(required = false) SandboxModeRequest request) {
        requireSession(id);
        String raw = request == null ? null : request.mode();
        SandboxMode mode = null;
        if (raw != null && !raw.isBlank() && !"inherit".equalsIgnoreCase(raw.strip())) {
            mode = SandboxMode.parse(raw, null);
            Checks.isNotNull(mode, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "不支持的沙箱模式：" + raw.strip() + "（READ_ONLY / WORKSPACE_WRITE / DANGER_FULL_ACCESS / inherit）"));
        }
        var existing = permissions.sessionOverride(id);
        permissions.setSessionOverride(id, existing.permissionMode(), mode);
        return sandboxMode(id);
    }

    @GetMapping("/{id}/sandbox-mode")
    public SandboxModeResponse sandboxMode(@PathVariable String id) {
        requireSession(id);
        var effective = permissions.resolve(id);
        return new SandboxModeResponse(id, effective.sandboxMode().name(), effective.sandboxEnabled(),
            effective.sandboxSource().name());
    }

    public record SandboxModeRequest(String mode) {
    }

    public record SandboxModeResponse(String sessionId, String sandboxMode, boolean sandboxEnabled, String source) {
    }

    /** 事件总数走存储层计数，不把整表事件读进内存再 size()。 */
    private int countOf(String sessionId) {
        long total = sessions.eventCount(sessionId);
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int)total;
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

    /** Cursor/Codex 风格的上下文占用视图：读取的是模型记忆，不是聊天事件条数。 */
    @GetMapping("/{id}/context")
    public RunStarter.ContextStatus context(@PathVariable String id) {
        requireSession(id);
        return runStarter.contextStatus(id);
    }

    /** 主动压缩只改模型记忆；人可见的聊天与审计事件完整保留。 */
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

    /** 空闲会话的空输入框下一步灰色建议；generic 或回环端点默认跳过以节省请求。 */
    @PostMapping("/{id}/next-step-suggestion")
    public RunStarter.NextStepSuggestionResponse nextStepSuggestion(@PathVariable String id,
        @RequestBody(required = false) NextStepSuggestionRequest request) {
        requireSession(id);
        boolean force = request != null && Boolean.TRUE.equals(request.force());
        return runStarter.suggestNextStep(id, force);
    }

    public record NextStepSuggestionRequest(Boolean force) {
    }

    /** 用上一次的用户输入重跑一轮，优先按检查点精确恢复模型记忆，历史里不会重复这条用户消息。 */
    @PostMapping("/{id}/regenerate")
    public MessageResponse regenerate(@PathVariable String id,
        @RequestBody(required = false) RegenerateRequest request) {
        requireSession(id);
        EventEnvelope lastUser =
            Checks.isNotNull(lastUserEvent(id), () -> new ResponseStatusException(HttpStatus.CONFLICT, "没有可重新生成的输入"));
        RunStarted lastStarted = (RunStarted)lastUser.payload();
        String input = lastStarted.input();
        List<Attachment> attachments = lastStarted.attachments();
        List<Integer> imagePositions = lastStarted.imagePositions();
        String targetRunId = lastUser.runId();
        boolean rollbackCode = request != null && Boolean.TRUE.equals(request.rollbackCode());
        RunSnapshotService.ConversationCheckpoint checkpoint =
            snapshots == null || targetRunId == null ? null : snapshots.conversation(targetRunId);
        String claimMode =
            !rollbackCode && checkpoint != null && "plan".equalsIgnoreCase(checkpoint.mode()) ? "plan" : "act";
        long historyRevision = sessions.historyRevision(id);
        String runId = claimRun(id, claimMode);
        launch(runId, () -> {
            if (rollbackCode) {
                rollbackRunsSince(id, lastUser.sequence());
            }
            // 先从历史事件流截掉上一轮（含旧用户消息与旧回复），避免界面出现重复的用户气泡。
            sessions.editHistory(id, lastUser.sequence(), historyRevision, () -> {
            });
            sessions.publish(id, runId, new RunStarted(input, attachments, imagePositions));
            runStarter.regenerate(id, runId, input, targetRunId, attachments, imagePositions);
        });
        return new MessageResponse(id, runId);
    }

    /**
     * 继续上一次被中断的运行：不追加用户消息，直接恢复已落盘的对话记忆。
     * 与 regenerate 的区别是不改写历史语义。
     */
    @PostMapping("/{id}/continue")
    public MessageResponse continueRun(@PathVariable String id) {
        requireSession(id);
        Checks.isTrue(runStarter.resumable(id), () -> new ResponseStatusException(HttpStatus.CONFLICT, "没有可继续的对话记忆"));
        String resumeMode = runStarter.resumableExecutionMode(id);
        String runId = claimRun(id, resumeMode);
        launch(runId, () -> {
            sessions.publish(id, runId, new RunStarted("（继续上一次未完成的任务）"));
            runStarter.resume(id, runId);
        });
        return new MessageResponse(id, runId);
    }

    /**
     * 抢占运行槽位。检查「有没有在跑」和真正启动之间不再是两步无锁操作，
     * 并发请求只有一个能拿到槽位，其余返回 409。
     */
    private String claimRun(String sessionId) {
        return claimRun(sessionId, "act");
    }

    private String claimRun(String sessionId, String mode) {
        Optional<String> claimed = runStarter.claimRun(sessionId, mode);
        if (claimed.isPresent()) {
            return claimed.get();
        }
        Optional<RunStarter.WorkspaceConflict> conflict = runStarter.workspaceWriteConflict(sessionId);
        Checks.isTrue(!conflict.isPresent(), () -> new WorkspaceBusyException(conflict.get()));
        throw new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍有运行在进行");
    }

    /** 启动失败（发布事件或注册运行抛异常）时把槽位还回去，避免会话被永久占住。 */
    private void launch(String runId, Runnable starter) {
        try {
            starter.run();
        } catch (RuntimeException e) {
            runStarter.abandon(runId);
            throw e;
        }
    }

    /**
     * 改已经发出去的一句并重跑。这句以及它后面的回复都会拿掉，再用新内容开一轮。
     * 运行中不能改，免得和正在跑的那轮打架；还没轮到的话去队列里改。
     */
    @PostMapping("/{id}/resend")
    public MessageResponse resend(@PathVariable String id, @RequestBody(required = false) ResendRequest request,
        HttpServletRequest httpRequest) {
        Session session = requireSession(id);
        Checks.isTrue(request != null && request.sequence() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "sequence must not be null"));
        boolean hasAttachments = request.attachments() != null && !request.attachments().isEmpty();
        Checks.isTrue(hasAttachments || (request.content() != null && !request.content().isBlank()),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        requireContentWithinLimit(request.content());
        List<EventEnvelope> events = sessions.events(id);
        String original = null;
        String targetRunId = null;
        for (EventEnvelope event : events) {
            if (event.sequence() == request.sequence() && event.payload() instanceof RunStarted started) {
                original = started.input();
                targetRunId = event.runId();
                break;
            }
        }
        Checks.isTrue(original != null, () -> new ResponseStatusException(HttpStatus.CONFLICT, "只能改你发出去的那一句"));
        PreparedMessageRun prepared = prepareMessageRun(session,
            new MessageInputSpec(request.content() == null ? "" : request.content().strip(), request.attachments(),
                request.imagePositions(), request.skill(), request.mode(), request.reasoningEffort(), null,
                request.boost(), null, null),
            httpRequest);
        String rewindRunId = targetRunId;
        boolean rollbackCode = Boolean.TRUE.equals(request.rollbackCode());
        long historyRevision = sessions.historyRevision(id);
        String runId = claimRun(id, prepared.options().mode());
        launch(runId, () -> {
            if (rollbackCode) {
                rollbackRunsSince(id, request.sequence());
            }
            sessions.editHistory(id, request.sequence(), historyRevision,
                () -> runStarter.rewindToRun(id, rewindRunId));
            sessions.publish(id, runId, new RunStarted(prepared.content(), prepared.options().attachments(),
                prepared.options().imagePositions()));
            runStarter.start(id, runId, prepared.content(), prepared.options());
        });
        return new MessageResponse(id, runId);
    }

    private record MessageInputSpec(String rawContent, List<AttachmentService.Inbound> attachments,
        List<Integer> imagePositions, String skill, String mode, String reasoningEffort, String modelProfileId,
        Boolean boost, TaskControlService.Requirements task, String conflictPolicy) {
    }

    private record PreparedMessageRun(String content, RunStarter.StartOptions options, String conflictPolicy) {
    }

    private PreparedMessageRun prepareMessageRun(Session session, MessageInputSpec input,
        HttpServletRequest httpRequest) {
        String skill = input.skill() == null || input.skill().isBlank() ? null : input.skill().strip();
        String mode = normalizeMode(input.mode());
        String reasoningEffort = normalizeReasoningEffort(input.reasoningEffort());
        String modelProfileId =
            input.modelProfileId() == null || input.modelProfileId().isBlank() ? null : input.modelProfileId().strip();
        boolean boost = Boolean.TRUE.equals(input.boost());
        String contentInput = input.rawContent();
        EffortCommand parsedEffort = parseEffortPrefix(contentInput);
        if (parsedEffort != null) {
            reasoningEffort = parsedEffort.effort();
            contentInput = parsedEffort.remainingContent();
        }
        if (skill != null) {
            var catalog = skills.catalogFor(session.workspace());
            Checks.isTrue(catalog.find(skill).isPresent(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "技能 " + skill + " 不可用：" + catalog.invalid().stream().filter(problem -> problem.name().equals(skill))
                        .map(SkillProblem::reason).findFirst().orElse("未找到")));
        }
        AttachmentService.Prepared prepared;
        try {
            prepared = attachments.prepare(session.id(), contentInput, input.attachments(), input.imagePositions(),
                httpRequest != null && httpRequest.getHeader("X-Pilot-Device-Id") != null);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        String conflictPolicy = normalizeConflictPolicy(input.conflictPolicy());
        if ("plan".equals(conflictPolicy) || session.isSide() || GrillMode.parse(prepared.content(), skill).active()) {
            mode = "plan";
        }
        var options = new RunStarter.StartOptions(prepared.attachments(), prepared.imagePositions(), input.task(),
            skill, mode, false, reasoningEffort, modelProfileId, boost);
        return new PreparedMessageRun(prepared.content(), options, conflictPolicy);
    }

    /** 当前计划清单：前端刷新后据此恢复 checklist。 */
    @GetMapping("/{id}/plan")
    public PlanResponse plan(@PathVariable String id) {
        requireSession(id);
        return new PlanResponse(plans.load(id));
    }

    public record PlanResponse(List<PlanItem> plan) {
    }

    private EventEnvelope lastUserEvent(String sessionId) {
        List<EventEnvelope> events = sessions.events(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            EventEnvelope event = events.get(i);
            if (event.payload() instanceof RunStarted started && !"（继续上一次未完成的任务）".equals(started.input())) {
                return event;
            }
        }
        return null;
    }

    private void rollbackRunsSince(String sessionId, long sequence) {
        if (snapshots == null) {
            return;
        }
        List<String> runIds = sessions.events(sessionId).stream().filter(event -> event.sequence() >= sequence)
            .map(EventEnvelope::runId)
            .filter(runId -> runId != null && !runId.isBlank() && !runId.startsWith("compact_")).distinct().toList();
        if (runIds.isEmpty()) {
            return;
        }
        RunSnapshotService.RestorePreview preview = snapshots.preview(runIds);
        String previewReason = !preview.conflicts().isEmpty()
            ? "检测到外部修改，已拒绝自动覆盖：" + String.join("、", preview.conflicts()) : String.join("，", preview.unavailable());
        Checks.isTrue(preview.ready(), () -> new ResponseStatusException(HttpStatus.CONFLICT,
            "代码无法安全回退：" + (previewReason.isBlank() ? "请先在检查点窗口确认" : previewReason)));
        if (!preview.files().isEmpty()) {
            RunSnapshotService.RollbackReport report = snapshots.rollback(runIds);
            Checks.isTrue(report.conflicts().isEmpty() && report.failed().isEmpty(),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "代码回退未完成，请打开检查点窗口查看详情"));
        }
    }

    @PostMapping("/{id}/steer")
    public ResponseEntity<MessageResponse> steer(@PathVariable String id, @RequestBody SteerRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && request.content() != null && !request.content().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "引导内容不能为空"));
        requireContentWithinLimit(request.content());
        String runId = request.runId() == null ? runStarter.activeRun(id).orElse(null) : request.runId();
        Checks.isTrue(runId != null && runStarter.steer(id, runId, request.content()),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "当前任务已结束或正在停止，引导未发送"));
        return ResponseEntity.accepted().body(new MessageResponse(id, runId));
    }

    private static final int MAX_MESSAGE_CONTENT_BYTES = 4 * 1024 * 1024;

    static void requireContentWithinLimit(String content) {
        Checks.isTrue(content == null || content.getBytes(StandardCharsets.UTF_8).length <= MAX_MESSAGE_CONTENT_BYTES,
            () -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "消息正文超过 4 MB 上限，请拆分发送或改用附件上传"));
    }

    public record SteerRequest(String content, String runId) {
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<MessageResponse> sendMessage(@PathVariable String id, @RequestBody MessageRequest request,
        HttpServletRequest httpRequest) {
        Session session = requireSession(id);
        boolean hasAttachments = request != null && request.attachments() != null && !request.attachments().isEmpty();
        Checks.isTrue(
            request != null && (hasAttachments || (request.content() != null && !request.content().isBlank())),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "content must not be blank"));
        requireContentWithinLimit(request.content());
        PreparedMessageRun preparedRun = prepareMessageRun(session,
            new MessageInputSpec(request.content(), request.attachments(), request.imagePositions(), request.skill(),
                request.mode(), request.reasoningEffort(), request.modelProfileId(), request.boost(), request.task(),
                request.conflictPolicy()),
            httpRequest);
        // 运行中的消息进队列，附件、约束/验收、模式与技能均随排队消息保存，等本轮结束后自动按序激活启动。
        String activeRun = runStarter.activeRun(id).orElse(null);
        RunStarter.QueueRequirements queuedRequirements =
            request.task() == null ? null : new RunStarter.QueueRequirements(request.task().constraints(),
                request.task().acceptance().stream().map(TaskControlService.Acceptance::text).toList());
        String conflictPolicy = preparedRun.conflictPolicy();
        var options = preparedRun.options();
        String mode = options.mode();
        var pending = new RunStarter.QueuedMessage(preparedRun.content(), options.attachments(),
            options.imagePositions(), queuedRequirements, mode, options.skill(), options.reasoningEffort(),
            options.modelProfileId(), options.boost());
        if (activeRun != null) {
            ResponseEntity<MessageResponse> queued = tryFollowup(id, activeRun, pending);
            if (queued != null) {
                return queued;
            }
        }
        // 检查与启动之间可能刚好起了一个 run：本会话已占用时退化成追加输入；其他会话占工作区写锁时按冲突策略处理
        String runId = runStarter.claimRun(id, mode).orElse(null);
        if (runId == null) {
            ResponseEntity<MessageResponse> queued = tryFollowup(id, null, pending);
            if (queued != null) {
                return queued;
            }
            Optional<RunStarter.WorkspaceConflict> conflict = runStarter.workspaceWriteConflict(id);
            if (conflict.isPresent()) {
                return handleWorkspaceConflict(session, conflict.get(), conflictPolicy, pending, options);
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该会话仍有运行在进行");
        }
        RunSubmissionService.start(sessions, runStarter, id, runId, pending.content(), options);
        return ResponseEntity.ok().body(new MessageResponse(id, runId));
    }

    private ResponseEntity<MessageResponse> handleWorkspaceConflict(Session session,
        RunStarter.WorkspaceConflict conflict, String policy, RunStarter.QueuedMessage pending,
        RunStarter.StartOptions options) {
        String mode = options.mode();
        String id = session.id();
        if ("queue".equals(policy)) {
            if (runStarter.enqueueWaitingForWorkspace(id, pending)) {
                sessions.markUsed(id, pending.content());
                return ResponseEntity.accepted().body(new MessageResponse(id, null));
            }
            // 对方恰好释放了锁：直接抢占启动
            String retryRun = runStarter.claimRun(id, mode).orElse(null);
            if (retryRun != null) {
                RunSubmissionService.start(sessions, runStarter, id, retryRun, pending.content(), options);
                return ResponseEntity.ok().body(new MessageResponse(id, retryRun));
            }
            throw new WorkspaceBusyException(runStarter.workspaceWriteConflict(id).orElse(conflict));
        }
        if ("worktree".equals(policy)) {
            Checks.isTrue(worktrees != null,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前服务未启用 worktree 隔离"));
            String originalWorkspace = session.workspace() == null || session.workspace().isBlank()
                ? agentProperties.workspace() : session.workspace();
            GitWorktrees.Created created;
            try {
                created = worktrees.create(Path.of(originalWorkspace), "", GitWorktrees.CreateOptions.WITH_UNCOMMITTED);
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
            sessions.moveToWorkspace(id, created.path());
            String isolatedRun = runStarter.claimRun(id, mode).orElse(null);
            if (isolatedRun == null) {
                sessions.moveToWorkspace(id, originalWorkspace);
                try {
                    worktrees.remove(Path.of(created.path()), true);
                } catch (RuntimeException ignored) {
                }
                throw new ResponseStatusException(HttpStatus.CONFLICT, "切换 worktree 后仍无法抢占运行槽位");
            }
            try {
                RunSubmissionService.start(sessions, runStarter, id, isolatedRun, pending.content(), options);
            } catch (RuntimeException failure) {
                sessions.moveToWorkspace(id, originalWorkspace);
                try {
                    worktrees.remove(Path.of(created.path()), true);
                } catch (RuntimeException ignored) {
                }
                throw failure;
            }
            return ResponseEntity.ok()
                .body(new MessageResponse(id, isolatedRun, created.path(), created.worktreeBranch()));
        }
        if ("coordinate".equals(policy)) {
            Checks.isTrue(!conflict.operation(), () -> new WorkspaceBusyException(conflict));
            String collabRun = runStarter.claimRun(id, mode, true).orElse(null);
            Checks.isNotNull(collabRun,
                () -> new WorkspaceBusyException(runStarter.workspaceWriteConflict(id).orElse(conflict)));
            RunSubmissionService.start(sessions, runStarter, id, collabRun, pending.content(),
                new RunStarter.StartOptions(options.attachments(), options.imagePositions(), options.task(),
                    options.skill(), mode, true, options.reasoningEffort(), options.modelProfileId(), options.boost()));
            if (conflict.occupantSessionId() != null && !conflict.occupantSessionId().isBlank()) {
                runStarter.steer(conflict.occupantSessionId(), "[跨会话协作通知] 会话「" + session.title() + "」(" + id
                    + ") 已加入当前目录协同并行工作，系统已启用文件级原子认领防冲突；请专注各自负责范围，如遇重叠文件或接口依赖可通过 coordinate_session 协商。");
            }
            return ResponseEntity.ok().body(new MessageResponse(id, collabRun));
        }
        throw new WorkspaceBusyException(conflict);
    }

    private static String normalizeConflictPolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            return "reject";
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if (List.of("reject", "queue", "worktree", "plan", "coordinate").contains(normalized)) {
            return normalized;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "不支持的冲突处理策略: " + raw + "，可选: reject / queue / worktree / plan / coordinate");
    }

    private ResponseEntity<MessageResponse> tryFollowup(String sessionId, String activeRun,
        RunStarter.QueuedMessage pending) {
        if (!runStarter.followup(sessionId, pending)) {
            return null;
        }
        sessions.markUsed(sessionId, pending.content());
        String runId = activeRun != null ? activeRun : runStarter.activeRun(sessionId).orElse(null);
        return ResponseEntity.accepted().body(new MessageResponse(sessionId, runId));
    }

    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "act";
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if ("plan".equals(normalized) || "act".equals(normalized)) {
            return normalized;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的执行模式: " + raw + "，可选: plan / act");
    }

    @GetMapping(value = "/{id}/export", produces = "text/markdown;charset=UTF-8")
    public ResponseEntity<String> export(@PathVariable String id) {
        Session session = requireSession(id);
        String body = SessionExport.markdown(session, sessions.events(id), Instant.now());
        String name = SessionExport.fileName(session.title(), LocalDate.now());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).body(body);
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }

    public record CreateSessionRequest(String title, String workspace, String projectId, Boolean replaceBlank) {
    }

    public record RenameRequest(String title) {
    }

    public record CompactRequest(String focus) {
    }

    private record EffortCommand(String effort, String remainingContent) {
    }

    private static EffortCommand parseEffortPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith("/effort ")) {
            return null;
        }
        String after = trimmed.substring("/effort ".length()).strip();
        int space = after.indexOf(' ');
        String levelToken = space < 0 ? after : after.substring(0, space);
        String normalized = normalizeReasoningEffort(levelToken);
        if (normalized == null) {
            return null;
        }
        String rest = space < 0 ? "" : after.substring(space + 1).strip();
        return new EffortCommand(normalized, rest.isBlank() ? trimmed : rest);
    }

    private static String normalizeReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if (Set.of("off", "none", "minimal", "low", "medium", "high", "max", "xhigh").contains(normalized)) {
            return normalized;
        }
        return null;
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
