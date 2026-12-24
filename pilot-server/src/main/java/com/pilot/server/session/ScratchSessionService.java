package com.pilot.server.session;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.permission.EffectivePermissionResolver;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;

/**
 * 项目外随手会话（Scratch Session）服务：管理临时目录、收紧默认权限、文件清单、导出/转正式项目与安全清理。
 */
@Component
public class ScratchSessionService {

    private static final String DEFAULT_TITLE = "随手会话"; // 随手会话默认标题
    private static final int MAX_TITLE_CODE_POINTS = 120; // 随手会话标题最大字符数
    private static final Set<String> EXCLUDED_ENTRIES = Set.of(".pilot", ".git"); // 清单与导出排除的内部目录
    private static final Pattern PATH_SEPARATOR = Pattern.compile("[/\\\\]"); // 跨平台路径分隔符匹配

    private final SessionService sessions; // 会话元数据与工作区服务
    private final ProjectRepository projects; // 项目仓储，用于随手会话转正式项目
    private final PilotDataDir dataDir; // 本地数据根目录，用于定位 scratch 目录
    private final EffectivePermissionResolver permissions; // 会话权限覆写服务
    private final Clock clock; // 时间源，便于测试注入固定时钟
    private SessionCleanupService cleanup; // 可选级联清理服务
    private SqliteStore sqliteStore; // 可选 SQLite 存储，用于更新项目绑定

    @Autowired
    public ScratchSessionService(SessionService sessions, ProjectRepository projects, PilotDataDir dataDir,
        EffectivePermissionResolver permissions) {
        this(sessions, projects, dataDir, permissions, Clock.systemUTC());
    }

    /** 供单测与非容器环境直接装配。 */
    public ScratchSessionService(SessionService sessions, ProjectRepository projects, PilotDataDir dataDir,
        EffectivePermissionResolver permissions, Clock clock) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.projects = Checks.isNotNull(projects, "projects 不能为空");
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.permissions = Checks.isNotNull(permissions, "permissions 不能为空");
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Autowired(required = false)
    public void setCleanup(SessionCleanupService cleanup) {
        this.cleanup = cleanup;
    }

    @Autowired(required = false)
    public void setSqliteStore(SqliteStore sqliteStore) {
        this.sqliteStore = sqliteStore;
    }

    public Path scratchRoot() {
        return dataDir.root().resolve("scratch").toAbsolutePath().normalize();
    }

    /** 创建随手会话：绑定独立临时目录并收紧默认权限（ASK / READ_ONLY，拒绝以 AUTO 创建）。 */
    public CreatedScratchSession create(String title, String requestedPermissionMode) {
        PermissionMode mode = resolveCreationMode(requestedPermissionMode);
        boolean customTitle = title != null && !title.isBlank();
        String effectiveTitle = customTitle ? title.strip() : DEFAULT_TITLE;
        // 按码点算标题长度，避免把一个简单的笑脸表情当成两个字符。
        Checks.isTrue(effectiveTitle.codePointCount(0, effectiveTitle.length()) <= MAX_TITLE_CODE_POINTS,
            () -> badRequest("标题不能超过 " + MAX_TITLE_CODE_POINTS + " 个字符"));

        // 先拿到会话编号，再按这个编号创建独立目录。
        Session created = sessions.createSession(effectiveTitle, null, null, true);
        Path scratchDir = requireInside(scratchRoot(), scratchRoot().resolve(created.id()), "随手会话目录越界");
        try {
            Files.createDirectories(scratchDir);
            sessions.moveToWorkspace(created.id(), scratchDir.toString());
            sessions.updateScratch(created.id(), true);
            if (customTitle) {
                sessions.rename(created.id(), effectiveTitle);
            }
            permissions.setSessionOverride(created.id(), mode, (SandboxMode)null);
            return new CreatedScratchSession(created.id(), effectiveTitle, scratchDir.toString(), true, mode.name());
        } catch (IOException | RuntimeException failure) {
            // 中途失败时目录、会话和刚设置的权限都要撤回。
            permissions.clearSessionOverride(created.id());
            sessions.delete(created.id());
            safeDeleteScratchDir(scratchDir);
            if (failure instanceof ResponseStatusException rse) {
                throw rse;
            }
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "创建随手会话目录失败：" + failure.getMessage(),
                failure);
        }
    }

    /** 列出随手会话临时目录中产生的文件（排除 .pilot / .git 与符号链接）。 */
    public List<ScratchFileEntry> listFiles(String sessionId) {
        Path dir = resolveScratchDir(requireScratchSession(sessionId), true);
        if (dir == null) {
            return List.of();
        }
        List<ScratchFileEntry> entries = new ArrayList<>();
        walkScratchFiles(dir,
            (file, attrs) -> entries.add(new ScratchFileEntry(dir.relativize(file).toString().replace('\\', '/'),
                attrs.size(), attrs.lastModifiedTime().toInstant())));
        entries.sort(Comparator.comparing(ScratchFileEntry::relativePath));
        return List.copyOf(entries);
    }

    /** 导出随手会话文件到外部绝对目录，可选转为正式项目并清理原随手目录。 */
    public ExportResult export(String sessionId, String targetDir, boolean convertToProject, String projectName,
        boolean deleteScratchAfter) {
        Session session = requireScratchSession(sessionId);
        Path realTarget = validateAndPrepareTarget(targetDir);
        Path sourceDir = resolveScratchDir(session, true);
        int copiedFiles = sourceDir == null ? 0 : copyScratchTree(sourceDir, realTarget);

        // 1. 按需将随手会话升级为正式项目并绑定目标工作区
        String resolvedName = convertToProject ? resolveProjectName(projectName, realTarget, session.title()) : null;
        String projectId = convertToProject ? convertScratchToProject(session, realTarget, resolvedName).id() : null;

        // 2. 按需安全清理原随手目录
        boolean deleted = false;
        if (deleteScratchAfter && sourceDir != null) {
            safeDeleteScratchDir(sourceDir);
            deleted = !Files.exists(sourceDir);
        }
        return new ExportResult(sessionId, realTarget.toString(), copiedFiles, convertToProject, projectId,
            resolvedName, deleted);
    }

    /** 清空并删除随手会话：先释放会话与运行态，再安全删除随手目录。 */
    public void delete(String sessionId) {
        Session session = requireScratchSession(sessionId);
        Path scratchDir = resolveScratchDir(session, false);
        permissions.clearSessionOverride(sessionId);
        boolean removed = cleanup != null ? cleanup.delete(sessionId) : sessions.delete(sessionId);
        Checks.isTrue(removed, () -> SessionLookup.notFound(sessionId));
        safeDeleteScratchDir(scratchDir);
    }

    private Session requireScratchSession(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        Checks.isTrue(session.scratch(), () -> badRequest("该会话不是项目外随手会话"));
        return session;
    }

    /** 找到随手会话自己的目录，实际访问前还要核对真实位置。 */
    private Path resolveScratchDir(Session session, boolean resolveExisting) {
        String ws = session.workspace();
        Path declared = requireInside(scratchRoot(),
            ws == null || ws.isBlank() ? scratchRoot().resolve(session.id()) : Path.of(ws), "随手会话工作区不在合法随手根目录内");
        if (!resolveExisting || !Files.exists(declared, LinkOption.NOFOLLOW_LINKS)) {
            return resolveExisting ? null : declared;
        }
        Checks.isTrue(!Files.isSymbolicLink(declared) && Files.isDirectory(declared, LinkOption.NOFOLLOW_LINKS),
            () -> badRequest("随手会话目录无效或为符号链接"));
        return requireInside(safeRealPath(scratchRoot()), safeRealPath(declared), "随手会话真实路径越界");
    }

    /** 导出目标得在随手目录之外，创建前后都要确认真实路径。 */
    private Path validateAndPrepareTarget(String rawTargetDir) {
        String stripped = Checks.isNotBlank(rawTargetDir, () -> badRequest("目标目录不能为空"));
        Checks.isTrue(stripped.indexOf('\0') < 0 && !Arrays.asList(PATH_SEPARATOR.split(stripped)).contains(".."),
            () -> badRequest("目标目录包含非法路径段（禁止 .. 或空字符）"));
        Path parsed;
        try {
            parsed = Path.of(stripped);
        } catch (InvalidPathException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "目标目录路径格式不合法：" + stripped, e);
        }
        Checks.isTrue(parsed.isAbsolute(), () -> badRequest("目标目录必须是绝对路径"));
        Path normalized = parsed.normalize();
        Path root = scratchRoot();
        Path realRoot = Files.exists(root) ? safeRealPath(root) : root;
        Checks.isTrue(!normalized.startsWith(root) && !Files.isSymbolicLink(normalized),
            () -> badRequest("目标目录不能位于随手会话根目录内或为符号链接"));
        Checks.isTrue(!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)
            || Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS), () -> badRequest("目标路径已存在且不是目录"));

        // 向上查找最近存在的祖先目录，防止经符号链接绕回随手根目录
        Path existing = normalized;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing != null) {
            Path resolved = safeRealPath(existing).resolve(existing.relativize(normalized)).normalize();
            Checks.isTrue(!resolved.startsWith(realRoot), () -> badRequest("目标目录真实路径不能位于随手会话根目录内"));
        }
        try {
            Files.createDirectories(normalized);
            Path realTarget = normalized.toRealPath();
            Checks.isTrue(!Files.isSymbolicLink(normalized) && !realTarget.startsWith(realRoot),
                () -> badRequest("目标目录真实路径不能位于随手会话根目录内"));
            return realTarget;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法创建或访问目标目录：" + e.getMessage(), e);
        }
    }

    /** 导出成项目后保留原会话，改用新工作区并取消随手标记。 */
    private Project convertScratchToProject(Session session, Path realTarget, String resolvedName) {
        Project project = projects.create("prj_" + UUID.randomUUID(), resolvedName, List.of(realTarget.toString()),
            null, clock.instant());
        sessions.moveToWorkspace(session.id(), realTarget.toString());
        sessions.updateScratch(session.id(), false);
        bindSessionProject(session.id(), project.id());
        return project;
    }

    private void bindSessionProject(String sessionId, String projectId) {
        if (sqliteStore == null) return;
        sqliteStore.update("UPDATE sessions SET project_id = ? WHERE id = ?", stmt -> {
            stmt.setString(1, projectId);
            stmt.setString(2, sessionId);
        }, "绑定随手会话到正式项目失败: " + sessionId);
    }

    /** 按原目录结构复制，逐个检查目标路径，最后返回复制成功的文件数。 */
    private int copyScratchTree(Path realSourceDir, Path realTargetDir) {
        int[] copied = {0};
        walkScratchFiles(realSourceDir, (file, attrs) -> {
            Path destination = realTargetDir.resolve(realSourceDir.relativize(file)).normalize();
            Checks.isTrue(destination.startsWith(realTargetDir) && !Files.isSymbolicLink(destination),
                () -> badRequest("导出目标路径越界或存在符号链接"));
            prepareDestinationParent(destination.getParent(), realTargetDir);
            Files.copy(file, destination, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            copied[0]++;
        });
        return copied[0];
    }

    /** 最后一层是普通文件还不够，上级目录也不能把写入引向别处。 */
    private static void prepareDestinationParent(Path parent, Path realTargetDir) throws IOException {
        if (parent == null) return;
        Files.createDirectories(parent);
        for (Path cur = parent; cur != null && !cur.equals(realTargetDir); cur = cur.getParent()) {
            Checks.isTrue(!Files.isSymbolicLink(cur), () -> badRequest("目标目录内存在符号链接子目录，已拒绝写入"));
        }
        Checks.isTrue(parent.toRealPath().startsWith(realTargetDir), () -> badRequest("导出目标子目录越界"));
    }

    /** 只把随手目录里可以导出的普通文件交给调用方。 */
    private void walkScratchFiles(Path realDir, ScratchFileConsumer consumer) {
        try {
            Files.walkFileTree(realDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path sub, BasicFileAttributes attrs) {
                    // 排除的目录整棵跳过，连里面的文件也不用再看。
                    boolean skip = !sub.equals(realDir)
                        && (attrs.isSymbolicLink() || EXCLUDED_ENTRIES.contains(String.valueOf(sub.getFileName())));
                    return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    // 文件本身和解析出来的实际位置都要符合要求。
                    if (attrs.isSymbolicLink() || Files.isSymbolicLink(file) || !attrs.isRegularFile()
                        || EXCLUDED_ENTRIES.contains(String.valueOf(file.getFileName()))
                        || !file.toRealPath().startsWith(realDir)) {
                        return FileVisitResult.CONTINUE;
                    }
                    consumer.accept(file, attrs);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "遍历随手会话目录失败：" + e.getMessage(), e);
        }
    }

    /** 清理单个随手会话时，删除范围不能扩大到根目录或其他项目。 */
    private void safeDeleteScratchDir(Path scratchDir) {
        Path root = scratchRoot();
        Path realRoot = Files.exists(root) ? safeRealPath(root) : root;
        Path normalized = scratchDir.toAbsolutePath().normalize();
        // 输入可能是原始路径，也可能已经解析过链接，两种都得是严格子目录。
        Checks.isTrue(strictChild(root, normalized) || strictChild(realRoot, normalized),
            () -> badRequest("拒绝删除随手根目录以外的路径"));
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        // 真正删除前再查文件系统，防止目录已经被换成了链接。
        Checks.isTrue(!Files.isSymbolicLink(normalized), () -> badRequest("拒绝跟随符号链接删除目录"));
        Path realDir = requireInside(realRoot, safeRealPath(normalized), "拒绝删除随手根目录以外的真实路径");
        try {
            FileTrees.deleteIfExists(realDir);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "清理随手会话目录失败：" + e.getMessage(), e);
        }
    }

    private static boolean strictChild(Path root, Path candidate) {
        return candidate.startsWith(root) && !candidate.equals(root);
    }

    private static Path requireInside(Path root, Path candidate, String message) {
        Path normalized = candidate.toAbsolutePath().normalize();
        Checks.isTrue(strictChild(root, normalized), () -> badRequest(message));
        return normalized;
    }

    /** 随手会话默认询问权限，创建时不能直接授予完全访问。 */
    private static PermissionMode resolveCreationMode(String raw) {
        String normalized = raw == null || raw.isBlank() ? "ASK" : raw.strip().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "ASK" -> PermissionMode.ASK;
            case "READ_ONLY" -> PermissionMode.READ_ONLY;
            default -> throw badRequest("随手会话默认采用收紧权限，创建时仅支持 ASK 或 READ_ONLY，已拒绝：" + raw.strip());
        };
    }

    /** 用户没给项目起名时先用目标目录名，取不到才用原会话标题。 */
    private static String resolveProjectName(String requested, Path targetDir, String fallbackTitle) {
        if (requested != null && !requested.isBlank()) {
            return requested.strip();
        }
        Path name = targetDir.getFileName();
        if (name != null && !name.toString().isBlank()) {
            return name.toString();
        }
        return fallbackTitle == null || fallbackTitle.isBlank() ? DEFAULT_TITLE : fallbackTitle.strip();
    }

    private static Path safeRealPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析目录路径：" + e.getMessage(), e);
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    @FunctionalInterface
    private interface ScratchFileConsumer {
        void accept(Path file, BasicFileAttributes attrs) throws IOException;
    }

    public record CreatedScratchSession(String sessionId, String title, String workspace, boolean scratch,
        String permissionMode) {
    }

    public record ScratchFileEntry(String relativePath, long sizeBytes, Instant updatedAt) {
    }

    public record ExportResult(String sessionId, String targetDir, int copiedFiles, boolean convertedToProject,
        String projectId, String projectName, boolean scratchDeleted) {
    }
}
