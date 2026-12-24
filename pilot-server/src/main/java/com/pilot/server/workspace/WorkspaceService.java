package com.pilot.server.workspace;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.pilot.core.project.Project;
import com.pilot.core.project.ProjectRepository;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.SessionRepository;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.store.PilotDataDir;

/**
 * 本地目录浏览与工作区边界校验服务：只暴露目录结构与已登记工作区白名单，并隔离 .pilot 内部数据目录。
 */
@Component
public class WorkspaceService {

    private static final int MAX_DIRECTORIES = 300; // 单次浏览最多返回的子目录数
    private static final Set<String> NOISY_DIRECTORIES =
        Set.of("node_modules", ".git", ".gradle", "target", "dist", "out");

    private final AgentProperties agentProperties; // 默认配置工作区
    private final ProjectRepository projects; // 已登记项目仓库
    private final SessionRepository sessions; // 已创建会话仓库
    private final PilotDataDir dataDir; // 服务端私有数据目录

    public WorkspaceService() {
        this(null, null, null, null);
    }

    @Autowired
    public WorkspaceService(AgentProperties agentProperties, ProjectRepository projects, SessionRepository sessions,
        PilotDataDir dataDir) {
        this.agentProperties = agentProperties;
        this.projects = projects;
        this.sessions = sessions;
        this.dataDir = dataDir;
    }

    public record RootEntry(String path, String label) {
    }

    public record DirectoryEntry(String name, String path) {
    }

    /** 目录浏览结果（parent 在根目录时为 null，directories 最多 300 项）。 */
    public record BrowseResult(String path, String name, String parent, boolean gitRepository,
        List<DirectoryEntry> directories, boolean truncated) {
    }

    /** 快捷入口：用户主目录、系统盘符或根、服务启动目录。 */
    public List<RootEntry> roots() {
        Path home = home();
        Path startup = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> roots = Arrays.stream(File.listRoots()).map(File::toPath).toList();
        return roots(home, startup, roots);
    }

    /** 把用户目录、工作区等常用位置放在一起，相同路径只显示一次。 */
    static List<RootEntry> roots(Path home, Path startup, List<Path> roots) {
        Map<Path, RootEntry> entries = new LinkedHashMap<>();
        entries.put(key(home), new RootEntry(home.toString(), "主目录"));
        for (Path root : roots) {
            Path path = root.toAbsolutePath().normalize();
            entries.putIfAbsent(key(path), new RootEntry(path.toString(), path.toString()));
        }
        entries.putIfAbsent(key(startup), new RootEntry(startup.toString(), "启动目录"));
        return List.copyOf(entries.values());
    }

    /** 浏览本地目录；rawPath 为空时返回用户主目录。 */
    public BrowseResult browse(String rawPath) {
        Path directory = rawPath == null || rawPath.isBlank() ? home() : requireDirectory(rawPath);
        List<Path> dirs;
        try (Stream<Path> stream = Files.list(directory)) {
            // 选择工作区时只列目录，先过滤再排序，最后才限制显示数量。
            dirs = stream.filter(Files::isDirectory).filter(path -> !isNoisy(path))
                .sorted(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT))).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取目录: " + directory, e);
        }
        boolean truncated = dirs.size() > MAX_DIRECTORIES;
        int limit = Math.min(dirs.size(), MAX_DIRECTORIES);
        List<DirectoryEntry> children = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Path child = dirs.get(i);
            children.add(new DirectoryEntry(child.getFileName().toString(), child.toAbsolutePath().toString()));
        }

        // 文件系统根目录没有上一级，页面要据此关掉返回上层的入口。
        Path parent = directory.getParent();
        return new BrowseResult(directory.toString(), displayName(directory),
            parent == null ? null : parent.toAbsolutePath().toString(), Files.isDirectory(directory.resolve(".git")),
            List.copyOf(children), truncated);
    }

    /** 校验并规范化工作区目录路径；路径非法、不存在、非目录或不可读时抛出 IllegalArgumentException。 */
    public Path requireDirectory(String rawPath) {
        String cleanPath = Checks.isNotBlank(rawPath, "工作区路径不能为空");
        Path path;
        try {
            Path given = Path.of(cleanPath);
            // 相对路径按服务启动时的目录解释，再检查结果能不能当工作区用。
            path = (given.isAbsolute() ? given : Path.of("").toAbsolutePath().resolve(given)).normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("非法路径: " + rawPath);
        }
        Checks.isTrue(Files.exists(path), "目录不存在: " + path);
        Checks.isTrue(Files.isDirectory(path), "不是目录: " + path);
        Checks.isTrue(Files.isReadable(path), "目录不可读: " + path);
        try {
            // 尽量返回同一个实际目录，遇到不同路径别名时也能认出来。
            return path.toRealPath();
        } catch (IOException e) {
            return path;
        }
    }

    /** 校验目录是否已在配置、项目或会话中登记，拒绝任意本地路径探测。 */
    public Path requireRegisteredWorkspace(String rawPath) {
        Path requested = requireDirectory(rawPath);
        Checks.isTrue(agentProperties != null && isRegistered(requested), "工作区未在项目或会话中登记，拒绝读取文件");
        return requested;
    }

    /** 校验工作区内相对路径不越界、存在且未落入 .pilot 私有数据目录。 */
    public Path requireSafeWorkspaceFile(Path workspace, String relativePath) {
        Checks.isNotNull(relativePath, "文件路径不能为空");
        Path root = realPath(workspace);
        String trimmed = relativePath.strip();
        if (trimmed.isEmpty() || ".".equals(trimmed)) {
            return root;
        }
        // 先按工作区边界解析，再检查文件最后指向的真实位置。
        Path file = new PathValidator(root).resolve(trimmed);
        Path real;
        try {
            real = file.toRealPath();
        } catch (IOException e) {
            throw new IllegalArgumentException("文件不存在或无法访问");
        }
        // 服务数据目录可能改过位置，不能只靠查找名为 .pilot 的目录来挡。
        Path privateRoot = dataDir == null ? null : realPath(dataDir.root());
        Checks.isTrue(!(privateRoot != null && real.startsWith(privateRoot) && !root.startsWith(privateRoot))
            && !hasPilotDirectory(root, real), "禁止访问 .pilot 数据目录");
        return real;
    }

    /** 允许直接访问哪些目录，要看默认配置、已登记项目和会话绑定。 */
    private boolean isRegistered(Path requested) {
        String configuredWorkspace = agentProperties.workspace();
        if (configuredWorkspace != null && !configuredWorkspace.isBlank()
            && requested.startsWith(realPath(Path.of(configuredWorkspace)))) {
            return true;
        }
        // 项目可能包含多个文件夹，选中其中一个的子目录也算。
        for (Project project : projects == null ? List.<Project>of() : projects.list()) {
            if (projectContains(project, requested)) return true;
        }
        for (Session session : sessions == null ? List.<Session>of() : sessions.list()) {
            if (session.workspace() != null && requested.startsWith(realPath(Path.of(session.workspace())))) {
                return true;
            }
        }
        return false;
    }

    /** 一个项目可以有多个根目录，请求路径落在任意一个下面即可。 */
    private static boolean projectContains(Project project, Path requested) {
        for (String folder : project.folders()) {
            if (requested.startsWith(realPath(Path.of(folder)))) return true;
        }
        return false;
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | InvalidPathException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** 从目标文件逐级往上找，防止漏掉藏在子目录里的 .pilot。 */
    private static boolean hasPilotDirectory(Path root, Path file) {
        Path current = file;
        while (current != null && !current.equals(root) && current.startsWith(root)) {
            Path name = current.getFileName();
            if (name != null && ".pilot".equalsIgnoreCase(name.toString())) {
                return true;
            }
            current = current.getParent();
        }
        return false;
    }

    private static Path home() {
        return Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
    }

    private static boolean isNoisy(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        return NOISY_DIRECTORIES.contains(name);
    }

    /** 盘符或文件系统根目录没有文件名，直接用完整路径显示。 */
    private static String displayName(Path path) {
        Path fileName = path.getFileName();
        return fileName == null ? path.toString() : fileName.toString();
    }

    private static Path key(Path path) {
        // Path.equals 使用服务端文件系统语义：Windows 不区分大小写，POSIX 区分
        return path.normalize();
    }
}
