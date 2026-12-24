package com.pilot.server.project;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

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

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.session.SessionCleanupService;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 项目 REST 接口：承接项目生命周期、绑定目录调整、项目级安全预设与根目录 AGENTS.md 维护。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private static final String PROJECT_ID_PREFIX = "prj_"; // 项目主键前缀
    private static final String DEFAULT_PROJECT_NAME = "未命名项目"; // 缺省项目名称

    private final ProjectRepository projects; // 项目元数据仓储
    private final SessionService sessions; // 项目关联对话查询服务
    private final SessionCleanupService cleanup; // 删除项目时的对话级联清理服务
    private final ProjectWorkspaceSupport workspaceSupport; // 目录校验、Git 基线与 AGENTS.md 读写协作器
    private final AgentProperties agentProperties; // 默认工作区配置
    private final Clock clock; // 时间源（支持单测注入固定时钟）

    @Autowired
    public ProjectController(ProjectRepository projects, SessionService sessions, SessionCleanupService cleanup,
        WorkspaceService workspaces, AgentProperties agentProperties) {
        this(projects, sessions, cleanup, workspaces, agentProperties, Clock.systemUTC());
    }

    ProjectController(ProjectRepository projects, SessionService sessions, SessionCleanupService cleanup,
        WorkspaceService workspaces, AgentProperties agentProperties, Clock clock) {
        this.projects = Checks.isNotNull(projects, "projects 不能为空");
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.cleanup = Checks.isNotNull(cleanup, "cleanup 不能为空");
        this.workspaceSupport = new ProjectWorkspaceSupport(workspaces);
        this.agentProperties = Checks.isNotNull(agentProperties, "agentProperties 不能为空");
        this.clock = Checks.isNotNull(clock, "clock 不能为空");
    }

    @GetMapping
    public List<ProjectResponse> list() {
        return projects.list().stream().map(this::response).toList();
    }

    @GetMapping("/{id}")
    public ProjectResponse get(@PathVariable String id) {
        return response(require(id));
    }

    @PostMapping
    public ProjectResponse create(@RequestBody(required = false) CreateProjectRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        String permissionMode = normalizePermissionMode(request.permissionMode());

        // 1. 校验绑定目录；未显式传入时退回默认工作区，避免建出无目录可用的项目
        List<String> folders = workspaceSupport.resolveFolders(request.folders());
        if (folders.isEmpty()) {
            folders = List.of(agentProperties.workspace());
        }

        // 2. 落库项目记录，并按需写入初始安全预设与根目录 AGENTS.md
        Instant now = clock.instant();
        Project project = projects.create(PROJECT_ID_PREFIX + UUID.randomUUID(),
            Copies.trimmedOr(request.name(), DEFAULT_PROJECT_NAME), folders,
            workspaceSupport.readGitHead(folders.get(0)), now);
        if (permissionMode != null || request.sandboxEnabled() != null || request.sandboxMode() != null) {
            projects.updateSecurityPreset(project.id(), permissionMode,
                sandboxMode(request.sandboxMode(), request.sandboxEnabled()), now);
            project = require(project.id());
        }
        if (request.agents() != null && !request.agents().isBlank()) {
            workspaceSupport.writeAgents(folders.get(0), request.agents());
        }
        return response(project);
    }

    /** 更新项目名称和/或项目级安全预设；仅传 name 时保留原安全预设。 */
    @PatchMapping("/{id}")
    public ProjectResponse rename(@PathVariable String id,
        @RequestBody(required = false) RenameProjectRequest request) {
        Project existing = require(id);
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "name must not be blank"));
        boolean hasName = request.name() != null;
        boolean replacePreset = Boolean.TRUE.equals(request.updateSecurityPreset());
        boolean hasPreset = replacePreset || request.permissionMode() != null || request.sandboxEnabled() != null
            || request.sandboxMode() != null;
        Checks.isTrue(hasName || hasPreset,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "name must not be blank"));
        if (hasName) {
            Checks.isTrue(!request.name().isBlank(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "name must not be blank"));
        }

        // 1. 解析待更新的安全预设，未携带的字段维持原值
        String nextMode = existing.permissionMode();
        SandboxMode nextSandbox = existing.sandboxMode();
        if (hasPreset) {
            if (replacePreset || request.permissionMode() != null) {
                nextMode = normalizePermissionMode(request.permissionMode());
            }
            if (replacePreset || request.sandboxEnabled() != null || request.sandboxMode() != null) {
                nextSandbox = sandboxMode(request.sandboxMode(), request.sandboxEnabled());
            }
        }

        // 2. 按需落库新名称与安全预设
        Instant now = clock.instant();
        if (hasName) {
            projects.rename(id, request.name().strip(), now);
        }
        if (hasPreset) {
            projects.updateSecurityPreset(id, nextMode, nextSandbox, now);
        }
        return response(require(id));
    }

    /** 独立更新项目级安全预设（null 或空字符串表示继承全局默认）。 */
    @PutMapping("/{id}/security-preset")
    public ProjectResponse updateSecurityPreset(@PathVariable String id,
        @RequestBody(required = false) SecurityPresetRequest request) {
        require(id);
        String nextMode = request == null ? null : normalizePermissionMode(request.permissionMode());
        SandboxMode nextSandbox = request == null ? null : sandboxMode(request.sandboxMode(), request.sandboxEnabled());
        boolean updated = projects.updateSecurityPreset(id, nextMode, nextSandbox, clock.instant());
        Checks.isTrue(updated, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + id));
        return response(require(id));
    }

    /** 整体替换绑定的文件夹；已存在的对话不会被迁移，保持各自的当前工作区。 */
    @PutMapping("/{id}/folders")
    public ProjectResponse updateFolders(@PathVariable String id,
        @RequestBody(required = false) FoldersRequest request) {
        require(id);
        List<String> folders = workspaceSupport.resolveFolders(request == null ? null : request.folders());
        Checks.isTrue(!folders.isEmpty(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少保留一个文件夹"));
        boolean updated = projects.updateFolders(id, folders, clock.instant());
        Checks.isTrue(updated, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + id));
        return response(require(id));
    }

    /** 读取第一个绑定文件夹根目录的 AGENTS.md；文件不存在时文本为空。 */
    @GetMapping("/{id}/agents")
    public AgentsFile agents(@PathVariable String id) {
        return workspaceSupport.readAgents(workspaceSupport.requirePrimaryFolder(require(id)));
    }

    /** 写入第一个绑定文件夹根目录的 AGENTS.md；空文本会删掉该文件。 */
    @PutMapping("/{id}/agents")
    public ProjectResponse updateAgents(@PathVariable String id, @RequestBody(required = false) AgentsRequest request) {
        Project project = require(id);
        workspaceSupport.writeAgents(workspaceSupport.requirePrimaryFolder(project),
            request == null ? null : request.text());
        return response(project);
    }

    /** 删除项目；deleteSessions 默认 true 会一并删除下属对话，false 则保留对话并改为未分组。 */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id,
        @RequestParam(name = "deleteSessions", defaultValue = "true") boolean deleteSessions) {
        require(id);
        List<Session> owned = sessions.listByProject(id);
        if (deleteSessions) {
            owned.forEach(session -> cleanup.delete(session.id()));
        }
        projects.delete(id);
        return ResponseEntity.noContent().build();
    }

    private Project require(String id) {
        return Checks.isNotNull(projects.find(id).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + id));
    }

    /** 解析项目沙箱模式：优先 mode，其次兼容旧布尔；均为空表示继承全局。 */
    private static SandboxMode sandboxMode(String raw, Boolean enabled) {
        if (raw != null && !raw.isBlank()) {
            SandboxMode parsed = SandboxMode.parse(raw, null);
            return Checks.isNotNull(parsed, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "不支持的沙箱模式：" + raw.strip() + "（仅支持 READ_ONLY / WORKSPACE_WRITE / DANGER_FULL_ACCESS 或留空继承全局）"));
        }
        return enabled == null ? null : enabled ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }

    private static String normalizePermissionMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PermissionMode.valueOf(raw.strip().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "不支持的权限档位：" + raw.strip() + "（仅支持 READ_ONLY / ASK / AUTO_EDIT / AUTO 或留空继承全局）");
        }
    }

    private ProjectResponse response(Project project) {
        // 侧边对话是主对话的临时分叉：不计入项目对话总数，也不顶替最近活跃时间
        List<Session> owned =
            sessions.listByProject(project.id()).stream().filter(session -> !session.isSide()).toList();
        Instant lastActive = owned.isEmpty() ? project.updatedAt() : owned.get(0).createdAt();
        // 空白对话单独暴露，便于前端决定新建对话时的复用或替换交互
        Session blank =
            owned.stream().filter(session -> session.isBlank() && !session.archived()).findFirst().orElse(null);
        return new ProjectResponse(project.id(), project.name(), project.folders(), project.baseCommit(), owned.size(),
            blank == null ? null : blank.id(), blank == null ? 0 : 1, project.createdAt(), project.updatedAt(),
            lastActive, project.permissionMode(), project.sandboxEnabled(),
            project.sandboxMode() == null ? null : project.sandboxMode().name());
    }

    public record CreateProjectRequest(String name, List<String> folders, String agents, String permissionMode,
        Boolean sandboxEnabled, String sandboxMode) {
        public CreateProjectRequest(String name, List<String> folders, String agents) {
            this(name, folders, agents, null, null, null);
        }
    }

    public record RenameProjectRequest(String name, String permissionMode, Boolean sandboxEnabled, String sandboxMode,
        Boolean updateSecurityPreset) {
        public RenameProjectRequest(String name) {
            this(name, null, null, null, null);
        }

        public RenameProjectRequest(String name, String permissionMode, Boolean sandboxEnabled) {
            this(name, permissionMode, sandboxEnabled, null, null);
        }
    }

    public record SecurityPresetRequest(String permissionMode, Boolean sandboxEnabled, String sandboxMode) {
    }

    public record FoldersRequest(List<String> folders) {
    }

    public record AgentsRequest(String text) {
    }

    /** @param truncated 文件超过模型读取上限。界面只展示前缀，并且不保存，避免丢失剩余内容。 */
    public record AgentsFile(String folder, String text, boolean truncated, int maxChars) {
    }

    /**
     * @param folders        绑定的绝对路径，第一个是新建对话的默认工作区
     * @param baseCommit     建项目时的仓库基线；不是 git 仓库时为空
     * @param sessionCount   项目下的对话数（含空白对话）
     * @param blankSessionId 项目当前那条空白对话；没有则为空
     * @param permissionMode 项目级默认权限档位（可空，空表示继承全局默认）
     * @param sandboxEnabled 项目级默认 OS 沙箱开关（可空，空表示继承全局默认）
     */
    public record ProjectResponse(String id, String name, List<String> folders, String baseCommit, int sessionCount,
        String blankSessionId, int blankCount, Instant createdAt, Instant updatedAt, Instant lastActiveAt,
        String permissionMode, Boolean sandboxEnabled, String sandboxMode) {
    }
}
