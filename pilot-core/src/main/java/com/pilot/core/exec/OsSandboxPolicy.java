package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.PilotBrand;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 操作系统沙箱路径策略与受保护资源解析器：负责计算可写目录（含各语言构建缓存）、
 * 只读锁定目录（.git 元数据、.pilot、.mcp.json）、敏感拒读路径与受保护本机控制端口。
 */
@Slf4j
final class OsSandboxPolicy {

    private static final List<String> CACHE_DIRS = List.of(".m2", ".gradle", ".npm", ".cache", ".cargo", ".nuget",
            ".pnpm-store", ".pnpm-state", ".local/share/pnpm", ".local/state/pnpm", ".config/pnpm", ".yarn", ".bun",
            ".deno", ".rustup", ".ivy2", ".sbt", ".pub-cache", "go/pkg");
    private static final List<String> MAC_CACHE_DIRS = List.of("Library/Caches", "Library/pnpm",
            "Library/Preferences/pnpm");
    private static final List<String> WINDOWS_LOCAL_APPDATA_CACHE_DIRS = List.of("pnpm", "pnpm-cache", "pnpm-store",
            "npm-cache", "Yarn", "pip", "uv");
    private static final List<String> ENV_CACHE_KEYS = List.of("MAVEN_REPO", "GRADLE_USER_HOME", "NPM_CONFIG_CACHE",
            "PNPM_HOME", "PNPM_STORE_DIR", "NPM_CONFIG_STORE_DIR", "PNPM_CONFIG_STORE_DIR", "YARN_CACHE_FOLDER",
            "CARGO_HOME", "RUSTUP_HOME", "GOPATH", "GOMODCACHE", "GOCACHE", "PIP_CACHE_DIR", "UV_CACHE_DIR",
            "POETRY_CACHE_DIR", "XDG_CACHE_HOME", "BUN_INSTALL", "DENO_DIR", "COREPACK_HOME");
    private static final List<String> SENSITIVE_HOME_SUBPATHS = List.of(".ssh", ".aws", ".gnupg", ".kube",
            ".docker/config.json", ".netrc", ".git-credentials", ".npmrc", ".pypirc", ".pgpass", ".config/gh",
            ".config/gcloud", ".azure", ".bash_history", ".zsh_history", "Library/Keychains", ".pilot/run",
            ".pilot/pilot.db", ".pilot/pilot.db-wal", ".pilot/pilot.db-shm", ".pilot/settings.json",
            ".pilot/workspace-allow.json");
    private static final Pattern DESKTOP_PORT_JSON = Pattern.compile("\"(?:cdpPort|controlPort)\"\\s*:\\s*(\\d+)");

    private static final Set<Integer> PROTECTED_LOCAL_PORTS = ConcurrentHashMap.newKeySet(); // 运行时登记的受保护本机端口
    private static final Set<Path> REGISTERED_SENSITIVE_PATHS = ConcurrentHashMap.newKeySet(); // 运行时登记的敏感拒读路径

    private OsSandboxPolicy() {
    }

    static void protectLocalPort(int port) {
        if (port > 0 && port <= 65535) {
            PROTECTED_LOCAL_PORTS.add(port);
        }
    }

    static void unprotectLocalPort(int port) {
        PROTECTED_LOCAL_PORTS.remove(port);
    }

    static void registerSensitivePath(Path path) {
        if (path != null) {
            REGISTERED_SENSITIVE_PATHS.add(real(path));
        }
    }

    static void unregisterSensitivePath(Path path) {
        if (path != null) {
            REGISTERED_SENSITIVE_PATHS.remove(real(path));
        }
    }

    /**
     * 当前需拦截回环访问的本机端口集合（含已登记服务端口与运行中 Electron 桌面的 CDP/控制端口）
     */
    static Set<Integer> protectedLocalPorts() {
        Set<Integer> ports = new LinkedHashSet<>(PROTECTED_LOCAL_PORTS);
        for (Path endpoint : desktopEndpointCandidates()) {
            readDesktopPorts(endpoint, ports);
        }
        return Set.copyOf(ports);
    }

    /**
     * 计算当前工作区与目标平台允许写入的全部根目录（工作区、附加目录、系统临时目录与常用构建缓存）
     */
    static List<Path> writableRoots(Path workspace, OsSandbox.Family family, List<Path> extraWritable) {
        Path realWorkspace = real(workspace);
        Set<Path> roots = new LinkedHashSet<>(RealPaths.visible(realWorkspace, extraWritable, false));
        roots.add(real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))));
        roots.add(real(Path.of("/tmp")));
        if (family == OsSandbox.Family.MAC) {
            roots.add(real(Path.of("/private/tmp")));
            roots.add(real(Path.of("/private/var/folders")));
            roots.add(real(Path.of("/var/folders")));
        }
        Path home = Path.of(System.getProperty("user.home", ""));
        if (!home.toString().isBlank()) {
            addBuildCacheRoots(roots, real(home), family);
        }
        return List.copyOf(roots);
    }

    /**
     * 每个可见根的 git 元数据（含 worktree commondir）、.pilot 目录与 .mcp.json 均保持只读
     */
    static List<Path> protectedWrites(Path workspace, List<Path> extraWritable) {
        List<Path> visible = RealPaths.visible(real(workspace), extraWritable, false);
        Set<Path> locked = new LinkedHashSet<>();
        for (Path path : visible) {
            addRepositoryGitLocks(locked, path);
            locked.add(path.resolve(".pilot"));
            locked.add(path.resolve(".mcp.json"));
        }
        return List.copyOf(locked);
    }

    /**
     * 屏蔽宿主敏感凭据目录与 Pilot 自身敏感运行态文件，防止沙箱内脚本读盘窃取或读取桌面控制令牌
     */
    static List<Path> protectedReads(List<Path> writable) {
        Set<Path> candidates = new LinkedHashSet<>();
        addSensitiveHomePaths(candidates);
        Path dataDir = configuredDataDirectory();
        if (dataDir != null) {
            candidates.add(real(dataDir.resolve("run")));
            candidates.add(real(dataDir.resolve("pilot.db")));
            candidates.add(real(dataDir.resolve("pilot.db-wal")));
            candidates.add(real(dataDir.resolve("pilot.db-shm")));
        }
        candidates.addAll(desktopEndpointCandidates());
        candidates.addAll(REGISTERED_SENSITIVE_PATHS);

        List<Path> result = new ArrayList<>();
        for (Path candidate : candidates) {
            if (!overlapsWritable(candidate, writable)) {
                result.add(candidate);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 计算本次命令的私有临时目录；避免落入工作区内部导致私有隔离失效
     */
    static Path sandboxTempDirectory(Path workspace) {
        String name = "sandbox-" + Integer.toUnsignedString(workspace.toString().hashCode());
        Path root = real(PilotTemp.root());
        if (!root.startsWith(real(workspace))) {
            return real(PilotTemp.directory(name));
        }
        return real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))).resolve(name);
    }

    static Path ensureSandboxTempDirectory(Path workspace) {
        Path dir = sandboxTempDirectory(workspace);
        try {
            Files.createDirectories(dir);
            return real(dir);
        } catch (IOException e) {
            log.debug("创建只读沙箱私有临时目录 {} 失败：{}", dir, e.getMessage());
            return dir;
        }
    }

    /**
     * 数据目录：显式 pilot.data.dir / PILOT_DATA_DIR 优先，否则回退当前工作目录下的 .pilot
     */
    static Path dataDirectory() {
        Path configured = configuredDataDirectory();
        if (configured != null) {
            return configured;
        }
        String userDir = System.getProperty("user.dir", "");
        return userDir.isBlank() ? null : real(Path.of(userDir, ".pilot"));
    }

    /**
     * 仅读取显式配置的数据目录；敏感路径屏蔽保持原语义，不因默认布局误伤工作区普通文件
     */
    static Path configuredDataDirectory() {
        String configured = System.getProperty("pilot.data.dir", "");
        if (configured.isBlank()) {
            configured = System.getenv("PILOT_DATA_DIR");
        }
        if (configured == null || configured.isBlank()) {
            return null;
        }
        return real(Path.of(configured));
    }

    /**
     * 尽量解析符号链接与规范路径；目标尚不存在时回退解析其已存在的父目录
     */
    static Path real(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            if (Files.exists(absolute)) {
                return absolute.toRealPath();
            }
            Path parent = absolute.getParent();
            if (parent != null && Files.exists(parent)) {
                return parent.toRealPath().resolve(absolute.getFileName());
            }
        } catch (IOException ignored) {
            // 无法解析真实路径时退回规范绝对路径，供沙箱规则匹配
        }
        return absolute;
    }

    /**
     * 判断两个路径是否指向同一目录（兼容 Windows 8.3 短路径名与长路径名）
     */
    static boolean sameDirectory(Path left, Path right) {
        if (left.equals(right)) {
            return true;
        }
        try {
            return Files.exists(left) && Files.exists(right) && Files.isSameFile(left, right);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static void addBuildCacheRoots(Set<Path> roots, Path realHome, OsSandbox.Family family) {
        for (String cache : CACHE_DIRS) {
            roots.add(real(realHome.resolve(cache)));
        }
        addExternalM2Repository(roots, realHome);
        if (family == OsSandbox.Family.MAC) {
            for (String macCache : MAC_CACHE_DIRS) {
                roots.add(real(realHome.resolve(macCache)));
            }
        }
        if (family == OsSandbox.Family.WINDOWS) {
            addWindowsAppDataCaches(roots, realHome);
        }
        for (String envKey : ENV_CACHE_KEYS) {
            addEnvCacheRoot(roots, System.getenv(envKey), realHome);
        }
    }

    private static void addWindowsAppDataCaches(Set<Path> roots, Path realHome) {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            return;
        }
        try {
            Path base = real(Path.of(localAppData.strip()));
            for (String sub : WINDOWS_LOCAL_APPDATA_CACHE_DIRS) {
                addEnvCacheRoot(roots, base.resolve(sub).toString(), realHome);
            }
        } catch (InvalidPathException e) {
            log.debug("跳过非法 LOCALAPPDATA 缓存路径 ({}): {}", localAppData, e.getMessage());
        }
    }

    private static void addEnvCacheRoot(Set<Path> roots, String rawPath, Path realHome) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        Path candidate;
        try {
            candidate = real(Path.of(rawPath.strip()));
        } catch (InvalidPathException e) {
            log.debug("跳过非法构建缓存环境变量路径 ({}): {}", rawPath, e.getMessage());
            return;
        }
        if (candidate.getParent() == null || candidate.equals(realHome) || candidate.getNameCount() < 2
                || (Files.exists(candidate) && !Files.isDirectory(candidate))) {
            return;
        }
        for (String sensitive : SENSITIVE_HOME_SUBPATHS) {
            Path denied = real(realHome.resolve(sensitive));
            if (candidate.startsWith(denied) || denied.startsWith(candidate)) {
                return;
            }
        }
        roots.add(candidate);
    }

    private static void addSensitiveHomePaths(Set<Path> candidates) {
        String homeText = System.getProperty("user.home", "");
        if (homeText.isBlank()) return;
        Path home = real(Path.of(homeText));
        for (String sub : SENSITIVE_HOME_SUBPATHS) {
            candidates.add(real(home.resolve(sub)));
        }
    }

    private static void addExternalM2Repository(Set<Path> roots, Path realHome) {
        Path m2Repo = realHome.resolve(".m2").resolve("repository");
        if (!Files.isSymbolicLink(m2Repo) && !Files.exists(m2Repo)) return;
        Path realRepo = real(m2Repo);
        if (!realRepo.startsWith(real(realHome.resolve(".m2")))) roots.add(realRepo);
    }

    private static void addRepositoryGitLocks(Set<Path> locked, Path root) {
        Path git = root.resolve(".git");
        Path worktreeGitDir = resolveWorktreeGitDir(git);
        if (worktreeGitDir == null) {
            addGitLocks(locked, git);
            return;
        }
        addGitLocks(locked, worktreeGitDir);
        if (!addWorktreeCommonGitLocks(locked, worktreeGitDir)) addGitLocks(locked, git);
    }

    private static Path resolveWorktreeGitDir(Path gitFile) {
        if (!Files.isRegularFile(gitFile)) return null;
        try {
            String pointer = Files.readString(gitFile, StandardCharsets.UTF_8).strip();
            if (!pointer.startsWith("gitdir:")) return null;
            return real(gitFile.getParent().resolve(pointer.substring("gitdir:".length()).strip()).normalize());
        } catch (IOException ignored) {
            // worktree 元数据不可读时退回常规 .git 路径锁定
            return null;
        }
    }

    private static boolean addWorktreeCommonGitLocks(Set<Path> locked, Path gitDir) {
        Path commonDirFile = gitDir.resolve("commondir");
        if (!Files.isRegularFile(commonDirFile)) return true;
        try {
            String commonRel = Files.readString(commonDirFile, StandardCharsets.UTF_8).strip();
            if (!commonRel.isEmpty()) addGitLocks(locked, real(gitDir.resolve(commonRel).normalize()));
            return true;
        } catch (IOException ignored) {
            // worktree commondir 不可读时退回常规 .git 路径锁定
            return false;
        }
    }

    private static void addGitLocks(Set<Path> locked, Path git) {
        locked.add(git.resolve("config"));
        locked.add(git.resolve("hooks"));
        locked.add(git.resolve("info"));
    }

    private static boolean overlapsWritable(Path candidate, List<Path> workspaceRoots) {
        for (Path root : workspaceRoots) {
            if (root.startsWith(candidate) || candidate.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    private static List<Path> desktopEndpointCandidates() {
        Set<Path> files = new LinkedHashSet<>();
        String explicit = System.getenv("PILOT_DESKTOP_ENDPOINT");
        if (explicit != null && !explicit.isBlank()) {
            files.add(real(Path.of(explicit)));
        }
        String browserHome = System.getenv("PILOT_BROWSER_HOME");
        if (browserHome != null && !browserHome.isBlank()) {
            files.add(real(Path.of(browserHome).resolve("desktop-browser.json")));
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            files.add(real(Path.of(home).resolve(".pilot").resolve("run").resolve("desktop-browser.json")));
        }
        if (!HostOs.isWindows()) return List.copyOf(files);
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            files.add(real(Path.of(localAppData).resolve(PilotBrand.DATA_DIR_NAME).resolve("run")
                    .resolve("desktop-browser.json")));
        }
        return List.copyOf(files);
    }

    private static void readDesktopPorts(Path endpoint, Set<Integer> out) {
        if (endpoint == null || !Files.isRegularFile(endpoint)) return;
        try {
            collectDesktopPorts(Files.readString(endpoint, StandardCharsets.UTF_8), out);
        } catch (IOException | RuntimeException ignored) {
            // 端点文件不可读或正在写入时跳过
        }
    }

    private static void collectDesktopPorts(String json, Set<Integer> out) {
        Matcher matcher = DESKTOP_PORT_JSON.matcher(json);
        while (matcher.find()) {
            int port = Integer.parseInt(matcher.group(1));
            if (port > 0 && port <= 65535) out.add(port);
        }
    }
}
