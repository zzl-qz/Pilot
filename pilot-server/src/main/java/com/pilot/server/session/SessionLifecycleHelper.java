package com.pilot.server.session;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.git.GitWorktrees;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.run.RunStarter;
import com.pilot.server.session.SessionController.ArchiveRequest;
import com.pilot.server.session.SessionController.CreateSessionRequest;
import com.pilot.server.session.SessionController.PermissionModeRequest;
import com.pilot.server.session.SessionController.PermissionModeResponse;
import com.pilot.server.session.SessionController.PreferencesRequest;
import com.pilot.server.session.SessionController.RenameRequest;
import com.pilot.server.session.SessionController.SandboxModeRequest;
import com.pilot.server.session.SessionController.SandboxModeResponse;
import com.pilot.server.session.SessionController.SessionResponse;
import com.pilot.server.session.SessionController.WorkspaceRequest;
import com.pilot.server.session.library.MessageLibrary;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 会话生命周期协作器：收口会话创建、空白会话互斥、侧边分叉、列表检索、工作区切换、权限覆写与导出。
 */
class SessionLifecycleHelper {

    private static final String DEFAULT_TITLE = "未命名会话"; // 默认新建会话标题
    private static final int MAX_TITLE_CODE_POINTS = 120; // 会话手动标题最大字符数

    private final SessionService sessions; // 会话存储与事件计数服务
    private final RunStarter runStarter; // 运行态查询（用于判定空白会话是否已有任务）
    private final WorkspaceService workspaces; // 本地工作区目录合法性校验服务
    private final EffectivePermissionResolver permissions; // 会话权限与沙箱模式解析服务
    private final AgentProperties agentProperties; // 默认工作区配置
    private final ProjectRepository projects; // 项目绑定文件夹查询仓储
    private final SessionCleanupService cleanup; // 侧边会话创建失败时的级联回滚服务
    private final ConversationRepository conversations; // 父会话模型记忆读取与继承仓储
    private GitWorktrees worktrees; // 可选 Git Worktree 解析服务
    private MessageLibrary messageLibrary; // 可选全文检索消息库

    SessionLifecycleHelper(SessionService sessions, RunStarter runStarter, WorkspaceService workspaces,
        EffectivePermissionResolver permissions, AgentProperties agentProperties, ProjectRepository projects,
        SessionCleanupService cleanup, ConversationRepository conversations) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.runStarter = Checks.isNotNull(runStarter, "runStarter 不能为空");
        this.workspaces = Checks.isNotNull(workspaces, "workspaces 不能为空");
        this.permissions = Checks.isNotNull(permissions, "permissions 不能为空");
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.projects = Checks.isNotNull(projects, "projects 不能为空");
        this.cleanup = Checks.isNotNull(cleanup, "cleanup 不能为空");
        this.conversations = Checks.isNotNull(conversations, "conversations 不能为空");
    }

    void setWorktrees(GitWorktrees worktrees) {
        this.worktrees = worktrees;
    }

    void setMessageLibrary(MessageLibrary messageLibrary) {
        this.messageLibrary = messageLibrary;
    }

    /** 项目内新开对话要先处理已有的空白会话，避免列表里堆着一排未命名对话。 */
    SessionResponse create(CreateSessionRequest request) {
        String title =
            request == null || request.title() == null || request.title().isBlank() ? DEFAULT_TITLE : request.title();
        String projectId = request == null ? null : blankToNull(request.projectId());
        Project project = projectId == null ? null : requireProject(projectId);

        // 1. 同一项目下最多保留一条未归档空白对话，确认 replaceBlank 后归档旧空白对话
        if (project != null) {
            handleExistingBlankSession(projectId, request);
        }

        // 2. 绑定工作区并按需写入手动标题
        Session session = sessions.createSession(title, workspaceOf(request, project), projectId, true);
        if (request != null && request.title() != null && !request.title().isBlank()) {
            sessions.rename(session.id(), title);
            session = requireSession(session.id());
        }
        return SessionResponse.of(session, 0);
    }

    /** 侧边对话从主会话当前进度开始，复制记忆失败时把新会话一并撤掉。 */
    SessionResponse openSide(String id) {
        Session parent = requireSession(id);
        Checks.isTrue(!parent.isSide(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "侧边对话里不能再开侧边对话，请回到主对话"));
        Session side = sessions.createSession("侧边对话", parent.workspace(), parent.projectId(), false, parent.id());
        try {
            // 继承父对话的模型记忆，使侧边问答能看到主线上下文
            conversations.save(side.id(), conversations.load(parent.id()));
        } catch (RuntimeException e) {
            cleanup.delete(side.id());
            throw e;
        }
        return SessionResponse.of(side, 0);
    }

    /** 省略参数表示归档，只有明确传入 false 才取消归档。 */
    SessionResponse archive(String id, ArchiveRequest request) {
        requireSession(id);
        boolean archived = request == null || request.archived() == null || request.archived();
        sessions.setArchived(id, archived);
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    /** 搜索可以命中消息正文，没有消息库时也能按会话信息查找。 */
    List<SessionResponse> list(String projectId, String query) {
        List<Session> matched;
        if (query != null && !query.isBlank()) {
            matched = messageLibrary != null ? messageLibrary.searchSessions(query, projectId, 100)
                : filterSessionsByMeta(loadSessionsByProject(projectId), query);
        } else {
            matched = loadSessionsByProject(projectId);
        }
        return matched.stream().filter(session -> !session.isSide()).map(session -> SessionResponse.of(session, 0))
            .toList();
    }

    /** 切换工作区时，项目对话和独立对话允许选择的目录不同。 */
    SessionResponse switchWorkspace(String id, WorkspaceRequest request) {
        Session session = requireSession(id);
        Checks.isTrue(request != null && request.workspace() != null && !request.workspace().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "workspace must not be blank"));
        String target;
        // 独立对话只需确认目录可用，项目对话还得确认它已绑定到该项目。
        if (session.projectId() == null) {
            try {
                target = workspaces.requireDirectory(request.workspace()).toString();
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        } else {
            target = insideProject(requireProject(session.projectId()), request.workspace());
        }
        // 移动成功后重新读会话，返回实际保存的目录。
        sessions.moveToWorkspace(id, target);
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    SessionResponse get(String id) {
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    /** 标题长度按字符检查，表情等补充字符不会被多算一次。 */
    SessionResponse rename(String id, RenameRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && request.title() != null && !request.title().isBlank(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "title must not be blank"));
        String stripped = request.title().strip();
        Checks.isTrue(stripped.codePointCount(0, stripped.length()) <= MAX_TITLE_CODE_POINTS,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "标题不能超过 120 个字符"));
        sessions.rename(id, request.title());
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    SessionResponse preferences(String id, PreferencesRequest request) {
        requireSession(id);
        Checks.isTrue(request != null && (request.pinned() != null || request.unread() != null),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供置顶或未读状态"));
        sessions.updatePreferences(id, request.pinned(), request.unread());
        return SessionResponse.of(requireSession(id), countOf(id));
    }

    /** 调整会话的权限时保留原有沙箱选择，两项设置可以分别修改。 */
    PermissionModeResponse updatePermissionMode(String id, PermissionModeRequest request) {
        requireSession(id);
        PermissionMode mode = parsePermissionMode(request == null ? null : request.mode());
        var existing = permissions.sessionOverride(id);
        permissions.setSessionOverride(id, mode, existing.sandboxMode());
        return permissionMode(id);
    }

    /** 选择继承时清掉这条会话的单独设置，填错模式则明确报错。 */
    private static PermissionMode parsePermissionMode(String raw) {
        if (raw == null || raw.isBlank() || "inherit".equalsIgnoreCase(raw.strip())) return null;
        try {
            return PermissionMode.valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "不支持的权限模式：" + raw.strip() + "（READ_ONLY / ASK / AUTO_EDIT / AUTO / inherit）");
        }
    }

    PermissionModeResponse permissionMode(String id) {
        requireSession(id);
        var effective = permissions.resolve(id);
        return new PermissionModeResponse(id, effective.mode().name(), effective.modeSource().name());
    }

    /** 只改沙箱范围，保留这条会话原来的审批方式。 */
    SandboxModeResponse updateSandboxMode(String id, SandboxModeRequest request) {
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

    SandboxModeResponse sandboxMode(String id) {
        requireSession(id);
        var effective = permissions.resolve(id);
        return new SandboxModeResponse(id, effective.sandboxMode().name(), effective.sandboxEnabled(),
            effective.sandboxSource().name());
    }

    ResponseEntity<String> export(String id) {
        Session session = requireSession(id);
        String body = SessionExport.markdown(session, sessions.events(id), Instant.now());
        String name = SessionExport.fileName(session.title(), LocalDate.now());
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).body(body);
    }

    /** 替换旧空白对话需要用户确认，已经有任务排队的保留下来。 */
    private void handleExistingBlankSession(String projectId, CreateSessionRequest request) {
        Optional<Session> existingBlank = sessions.findBlank(projectId);
        if (existingBlank.isEmpty()) {
            return;
        }
        String blankId = existingBlank.get().id();
        boolean hasPendingWork =
            runStarter.activeRun(blankId).isPresent() || !runStarter.queuedMessages(blankId).isEmpty();
        if (hasPendingWork) {
            // 已有运行中或排队任务的会话绝不能当作空壳归档
            sessions.markUsed(blankId, null);
            return;
        }
        Checks.isTrue(request.replaceBlank() != null && request.replaceBlank(),
            () -> new ResponseStatusException(HttpStatus.CONFLICT,
                "该项目已有未使用的空白对话（" + blankId + "），请先归档它再新建，或者直接回到那条对话。"));
        sessions.setArchived(blankId, true);
    }

    /** 新建会话时，有项目就从项目目录选，没有项目才用全局默认目录。 */
    private String workspaceOf(CreateSessionRequest request, Project project) {
        String raw = request == null ? null : blankToNull(request.workspace());
        if (project != null) {
            // 用户没指定目录时取项目主目录，项目没绑定文件夹就提示先添加。
            String folder = raw == null ? project.primaryFolder() : insideProject(project, raw);
            return Checks.isNotNull(folder,
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目还没有绑定文件夹，请先在项目设置里添加目录"));
        }
        if (raw == null) {
            return agentProperties.workspace();
        }
        try {
            // 独立会话选中了已知的临时工作树时，先找到它的基础目录。
            return unwrapWorktreeBase(workspaces.requireDirectory(raw)).toString();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 普通新建对话不应继承旧会话的私有 worktree，自动回到其基础仓库目录。 */
    private Path unwrapWorktreeBase(Path dir) {
        if (worktrees == null) return dir;
        Optional<GitWorktrees.Meta> wt = worktrees.findByPath(dir);
        return wt.isPresent() ? workspaces.requireDirectory(wt.get().base()) : dir;
    }

    /** 比对实际路径，只接受已经绑定的文件夹，不能随意指定里面的子目录。 */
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

    /** 没传项目表示查看全部，明确传 none 才是只看未归类的会话。 */
    private List<Session> loadSessionsByProject(String projectId) {
        if (projectId == null) {
            return sessions.list();
        }
        if ("none".equals(projectId)) {
            return sessions.listByProject(null);
        }
        return sessions.listByProject(projectId);
    }

    private Project requireProject(String projectId) {
        return Checks.isNotNull(projects.find(projectId).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + projectId));
    }

    private Session requireSession(String id) {
        return SessionLookup.require(sessions, id);
    }

    private int countOf(String sessionId) {
        long total = sessions.eventCount(sessionId);
        return total > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int)total;
    }

    private static List<Session> filterSessionsByMeta(List<Session> source, String query) {
        String lower = query.strip().toLowerCase(Locale.ROOT);
        return source.stream().filter(s -> (s.title() != null && s.title().toLowerCase(Locale.ROOT).contains(lower))
            || (s.workspace() != null && s.workspace().toLowerCase(Locale.ROOT).contains(lower))).toList();
    }

    private static Path canonicalPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
