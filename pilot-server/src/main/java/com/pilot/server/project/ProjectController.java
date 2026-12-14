package com.pilot.server.project;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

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
import com.pilot.server.workspace.ProjectRulesFile;
import com.pilot.server.workspace.WorkspaceService;

/**
 * 项目：对话的上级容器，绑定一个或多个本地文件夹。
 *
 * <p>前端先建项目，再在项目下新建对话；文件夹允许随时增删，
 * 已经存在的对话保留它自己的当前工作区，不会被改写。
 */
@RestController
@RequestMapping("/api/projects")
public class ProjectController {
    private static final int MAX_FOLDERS = 12;

    private final ProjectRepository projects;
    private final SessionService sessions;
    private final SessionCleanupService cleanup;
    private final WorkspaceService workspaces;
    private final AgentProperties agentProperties;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectController(ProjectRepository projects, SessionService sessions, SessionCleanupService cleanup,
        WorkspaceService workspaces, AgentProperties agentProperties) {
        this(projects, sessions, cleanup, workspaces, agentProperties, Clock.systemUTC());
    }

    ProjectController(ProjectRepository projects, SessionService sessions, SessionCleanupService cleanup,
        WorkspaceService workspaces, AgentProperties agentProperties, Clock clock) {
        this.projects = projects;
        this.sessions = sessions;
        this.cleanup = cleanup;
        this.workspaces = workspaces;
        this.agentProperties = agentProperties;
        this.clock = clock;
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
        List<String> folders = folders(request.folders());
        if (folders.isEmpty()) {
            // 没显式绑定文件夹时退化成默认工作区，避免建出「无目录可用」的项目
            folders = List.of(agentProperties.workspace());
        }
        Instant now = clock.instant();
        Project project =
            projects.create("prj_" + UUID.randomUUID(), name(request.name()), folders, gitHead(folders.get(0)), now);
        if (permissionMode != null || request.sandboxEnabled() != null || request.sandboxMode() != null) {
            projects.updateSecurityPreset(project.id(), permissionMode,
                sandboxMode(request.sandboxMode(), request.sandboxEnabled()), now);
            project = require(project.id());
        }
        if (request.agents() != null && !request.agents().isBlank()) {
            writeAgents(folders.get(0), request.agents());
        }
        return response(project);
    }

    /** 更新项目名称和/或项目级安全预设（permissionMode / sandboxEnabled）；仅传 name 时保留原安全预设。 */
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
        List<String> folders = folders(request == null ? null : request.folders());
        Checks.isTrue(!folders.isEmpty(), () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少保留一个文件夹"));
        boolean updated = projects.updateFolders(id, folders, clock.instant());
        Checks.isTrue(updated, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + id));
        return response(require(id));
    }

    /** 读第一个绑定文件夹根目录的 AGENTS.md。没有文件时文本为空。 */
    @GetMapping("/{id}/agents")
    public AgentsFile agents(@PathVariable String id) {
        return readAgents(requirePrimaryFolder(require(id)));
    }

    /**
     * 把界面上的约定写进第一个绑定文件夹根目录的 AGENTS.md。
     * 空文本会删掉这个文件。
     */
    @PutMapping("/{id}/agents")
    public ProjectResponse updateAgents(@PathVariable String id, @RequestBody(required = false) AgentsRequest request) {
        Project project = require(id);
        writeAgents(requirePrimaryFolder(project), request == null ? null : request.text());
        return response(project);
    }

    /**
     * 删除项目。
     *
     * @param deleteSessions 默认 true：项目下的对话一并删除；false 时对话改为未分组
     */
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

    /** 文件夹路径逐个校验：必须是存在的目录，否则整个请求拒绝，避免建出一个点不开的项目。 */
    private List<String> folders(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Checks.isTrue(raw.size() <= MAX_FOLDERS,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "一个项目最多绑定 " + MAX_FOLDERS + " 个文件夹"));
        List<String> resolved = new ArrayList<>();
        for (String folder : raw) {
            if (folder == null || folder.isBlank()) {
                continue;
            }
            try {
                Path path = workspaces.requireDirectory(folder);
                String text = path.toString();
                if (!resolved.contains(text)) {
                    resolved.add(text);
                }
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
            }
        }
        return List.copyOf(resolved);
    }

    private static String name(String raw) {
        return Copies.trimmedOr(raw, "未命名项目");
    }

    /**
     * 读取仓库当前 HEAD 作为项目基线。
     *
     * <p>只读 {@code .git/HEAD} 与对应的 ref 文件，不启动 git 进程：
     * 建项目是同步请求，多 fork 一次进程不值得。拿不到就返回 null（不是 git 仓库也不算错）。
     */
    private static String gitHead(String folder) {
        try {
            Path root = Path.of(folder);
            Path dotGit = root.resolve(".git");
            // 工作区可能在子目录里：向上找到仓库根
            for (int depth = 0; depth < 6 && !Files.isDirectory(dotGit); depth++) {
                root = root.getParent();
                if (root == null) {
                    return null;
                }
                dotGit = root.resolve(".git");
            }
            if (!Files.isDirectory(dotGit)) {
                return null;
            }
            String head = Files.readString(dotGit.resolve("HEAD")).strip();
            String prefix = "ref: ";
            if (!head.startsWith(prefix)) {
                return head.isEmpty() ? null : head;
            }
            Path ref = dotGit.resolve(head.substring(prefix.length()));
            return Files.isRegularFile(ref) ? Files.readString(ref).strip() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private AgentsFile readAgents(String folder) {
        Path file = agentsFile(folder);
        try {
            var preview = ProjectRulesFile.read(file);
            return new AgentsFile(file.getParent().toString(), preview.text(), preview.truncated(),
                ProjectRulesFile.MAX_CHARS);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "读不了 AGENTS.md：" + e.getMessage());
        }
    }

    private void writeAgents(String folder, String text) {
        Path file = agentsFile(folder);
        Checks.isTrue(!Files.isSymbolicLink(file),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "AGENTS.md 是符号链接，请在仓库里直接改"));
        String body = text == null ? "" : text.replace("\r\n", "\n");
        if (body.strip().isEmpty()) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "删不掉 AGENTS.md：" + e.getMessage());
            }
            return;
        }
        Checks.isTrue(body.length() <= ProjectRulesFile.MAX_CHARS,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "AGENTS.md 最多 " + ProjectRulesFile.MAX_CHARS + " 字，这和模型读到的上限一致"));
        try {
            Files.writeString(file, body, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "写不了 AGENTS.md：" + e.getMessage());
        }
    }

    private Path agentsFile(String folder) {
        try {
            return ProjectRulesFile.path(workspaces.requireDirectory(folder));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    private static String requirePrimaryFolder(Project project) {
        Checks.isTrue(!project.folders().isEmpty(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目还没有文件夹"));
        return project.folders().get(0);
    }

    private Project require(String id) {
        return Checks.isNotNull(projects.find(id).orElse(null),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "project not found: " + id));
    }

    /** 解析项目沙箱模式：优先 mode，其次兼容旧布尔；都为空表示继承全局。 */
    private static SandboxMode sandboxMode(String raw, Boolean enabled) {
        if (raw != null && !raw.isBlank()) {
            SandboxMode parsed = SandboxMode.parse(raw, null);
            if (parsed == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "不支持的沙箱模式：" + raw.strip() + "（仅支持 READ_ONLY / WORKSPACE_WRITE / DANGER_FULL_ACCESS 或留空继承全局）");
            }
            return parsed;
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
        // 侧边对话是主对话的临时分叉：不算进项目的对话数量，也不该顶替「最近活跃」
        List<Session> owned =
            sessions.listByProject(project.id()).stream().filter(session -> !session.isSide()).toList();
        Instant lastActive = owned.isEmpty() ? project.updatedAt() : owned.get(0).createdAt();
        // 空白对话单列：它不进历史列表，但界面要靠它决定「新建对话」按钮的行为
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
