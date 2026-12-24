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
            ".deno", ".rustup", ".ivy2", ".sbt", ".pub-cache", "go/pkg"); // 家目录下放行写入的常见语言包缓存
    private static final List<String> MAC_CACHE_DIRS = List.of("Library/Caches", "Library/pnpm",
            "Library/Preferences/pnpm"); // macOS 额外的构建与包管理器缓存目录
    private static final List<String> WINDOWS_LOCAL_APPDATA_CACHE_DIRS = List.of("pnpm", "pnpm-cache", "pnpm-store",
            "npm-cache", "Yarn", "pip", "uv"); // Windows %LOCALAPPDATA% 下常见的包管理器缓存目录
    private static final List<String> ENV_CACHE_KEYS = List.of("MAVEN_REPO", "GRADLE_USER_HOME", "NPM_CONFIG_CACHE",
            "PNPM_HOME", "PNPM_STORE_DIR", "NPM_CONFIG_STORE_DIR", "PNPM_CONFIG_STORE_DIR", "YARN_CACHE_FOLDER",
            "CARGO_HOME", "RUSTUP_HOME", "GOPATH", "GOMODCACHE", "GOCACHE", "PIP_CACHE_DIR", "UV_CACHE_DIR",
            "POETRY_CACHE_DIR", "XDG_CACHE_HOME", "BUN_INSTALL", "DENO_DIR", "COREPACK_HOME"); // 允许自定义缓存位置的环境变量名
    private static final List<String> SENSITIVE_HOME_SUBPATHS = List.of(".ssh", ".aws", ".gnupg", ".kube",
            ".docker/config.json", ".netrc", ".git-credentials", ".npmrc", ".pypirc", ".pgpass", ".config/gh",
            ".config/gcloud", ".azure", ".bash_history", ".zsh_history", "Library/Keychains", ".pilot/run",
            ".pilot/pilot.db", ".pilot/pilot.db-wal", ".pilot/pilot.db-shm", ".pilot/settings.json",
            ".pilot/workspace-allow.json"); // 禁止沙箱读取的家目录敏感凭据与 Pilot 自身运行态文件
    private static final Pattern DESKTOP_PORT_JSON = Pattern.compile("\"(?:cdpPort|controlPort)\"\\s*:\\s*(\\d+)"); // 从桌面端点 JSON 提取控制端口

    private static final Set<Integer> PROTECTED_LOCAL_PORTS = ConcurrentHashMap.newKeySet(); // 运行时登记的受保护本机端口
    private static final Set<Path> REGISTERED_SENSITIVE_PATHS = ConcurrentHashMap.newKeySet(); // 运行时登记的敏感拒读路径

    private OsSandboxPolicy() {
    }

    /** 登记单个合法端口到受保护回环端口表，防沙箱子进程直连宿主控制面 */
    static void protectLocalPort(int port) {
        if (port > 0 && port <= 65535) {
            PROTECTED_LOCAL_PORTS.add(port);
        }
    }

    static void unprotectLocalPort(int port) {
        PROTECTED_LOCAL_PORTS.remove(port);
    }

    /** 登记额外需要禁止沙箱读取的敏感文件或目录（自动归一化为真实路径） */
    static void registerSensitivePath(Path path) {
        if (path != null) {
            REGISTERED_SENSITIVE_PATHS.add(real(path));
        }
    }

    /** 移除已登记的敏感拒读路径 */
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

    /** 计算当前工作区与目标平台允许写入的全部根目录（工作区、附加目录、系统临时目录与常用构建缓存） */
    static List<Path> writableRoots(Path workspace, OsSandbox.Family family, List<Path> extraWritable) {
        // 1. 先放行工作区、附加目录以及系统临时目录（macOS 需把 /private/tmp 和 /var/folders 别名一起放行）
        Path realWorkspace = real(workspace);
        Set<Path> roots = new LinkedHashSet<>(RealPaths.visible(realWorkspace, extraWritable, false));
        roots.add(real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))));
        roots.add(real(Path.of("/tmp")));
        if (family == OsSandbox.Family.MAC) {
            roots.add(real(Path.of("/private/tmp")));
            roots.add(real(Path.of("/private/var/folders")));
            roots.add(real(Path.of("/var/folders")));
        }

        // 2. 再按家目录与环境变量追加语言包构建缓存，避免 mvn/npm/cargo 跑构建卡死在只读家目录
        Path home = Path.of(System.getProperty("user.home", ""));
        if (!home.toString().isBlank()) {
            addBuildCacheRoots(roots, real(home), family);
        }
        return List.copyOf(roots);
    }

    /** 每个可见根的 git 元数据（含 worktree commondir）、.pilot 目录与 .mcp.json 均保持只读 */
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

    /** 屏蔽宿主敏感凭据目录与 Pilot 自身敏感运行态文件，防止沙箱内脚本读盘窃取或读取桌面控制令牌 */
    static List<Path> protectedReads(List<Path> writable) {
        // 1. 汇总家目录凭据、显式数据目录、桌面端点文件与动态登记的敏感路径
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

        // 2. 剔除与当前可写工作区重叠的项，防止用户在临时目录测试或开发 Pilot 本身时误拦工作区
        List<Path> result = new ArrayList<>();
        for (Path candidate : candidates) {
            if (!overlapsWritable(candidate, writable)) {
                result.add(candidate);
            }
        }
        return List.copyOf(result);
    }

    /** 计算本次命令的私有临时目录；避免落入工作区内部导致私有隔离失效 */
    static Path sandboxTempDirectory(Path workspace) {
        String name = "sandbox-" + Integer.toUnsignedString(workspace.toString().hashCode());
        Path root = real(PilotTemp.root());
        if (!root.startsWith(real(workspace))) {
            return real(PilotTemp.directory(name));
        }
        return real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))).resolve(name);
    }

    /** 确保本次沙箱私有临时目录已创建并返回其规范路径 */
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

    /** 汇总家目录、平台专属目录与环境变量指向的构建缓存根目录 */
    private static void addBuildCacheRoots(Set<Path> roots, Path realHome, OsSandbox.Family family) {
        // 通用构建缓存与外部软链指向的 Maven 本地仓库
        for (String cache : CACHE_DIRS) {
            roots.add(real(realHome.resolve(cache)));
        }
        addExternalM2Repository(roots, realHome);

        // 追加 macOS / Windows 平台特有缓存以及环境变量显式改道的缓存目录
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

    /** 把 Windows %LOCALAPPDATA% 下的包管理器缓存逐个过一遍安全校验后加入可写集合 */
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

    /** 校验环境变量指定的缓存目录：拒绝根目录、整个家目录、普通文件或与敏感凭据重叠的路径 */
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
        // 拦截路径层级太浅（如 / 或 /Users）或直接把整个家目录塞进缓存变量的越权写法
        if (candidate.getParent() == null || candidate.equals(realHome) || candidate.getNameCount() < 2
                || (Files.exists(candidate) && !Files.isDirectory(candidate))) {
            return;
        }
        // 严禁缓存路径覆盖到 .ssh / .aws / .pilot 等敏感凭据目录
        for (String sensitive : SENSITIVE_HOME_SUBPATHS) {
            Path denied = real(realHome.resolve(sensitive));
            if (candidate.startsWith(denied) || denied.startsWith(candidate)) {
                return;
            }
        }
        roots.add(candidate);
    }

    /** 把当前用户家目录下的标准敏感凭据子路径全部加入拒读候选 */
    private static void addSensitiveHomePaths(Set<Path> candidates) {
        String homeText = System.getProperty("user.home", "");
        if (homeText.isBlank()) return;
        Path home = real(Path.of(homeText));
        for (String sub : SENSITIVE_HOME_SUBPATHS) {
            candidates.add(real(home.resolve(sub)));
        }
    }

    /** 兼容把 ~/.m2/repository 软链到外部磁盘的场景，确保真实仓库目录同样可写 */
    private static void addExternalM2Repository(Set<Path> roots, Path realHome) {
        Path m2Repo = realHome.resolve(".m2").resolve("repository");
        if (!Files.isSymbolicLink(m2Repo) && !Files.exists(m2Repo)) return;
        Path realRepo = real(m2Repo);
        if (!realRepo.startsWith(real(realHome.resolve(".m2")))) roots.add(realRepo);
    }

    /** 锁定仓库的 git 关键元数据；若是 git worktree，连同指向的真实 gitdir 与 commondir 一并锁死 */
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

    /** 解析 git worktree 的 .git 指针文件，取出它实际指向的 gitdir 路径 */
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

    /** 顺着 worktree 的 commondir 找到主仓库 .git 目录并补齐只读锁，防借道篡改共享 hooks/config */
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

    /** 锁定单个 git 目录的 config/hooks/info，防止沙箱内篡改仓库配置或植入恶意钩子 */
    private static void addGitLocks(Set<Path> locked, Path git) {
        locked.add(git.resolve("config"));
        locked.add(git.resolve("hooks"));
        locked.add(git.resolve("info"));
    }

    /** 判断敏感候选路径与当前可写工作区是否存在祖先/子孙包含关系 */
    private static boolean overlapsWritable(Path candidate, List<Path> workspaceRoots) {
        for (Path root : workspaceRoots) {
            if (root.startsWith(candidate) || candidate.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    /** 枚举 Electron 桌面控制端点文件 desktop-browser.json 可能落盘的所有位置 */
    private static List<Path> desktopEndpointCandidates() {
        Set<Path> files = new LinkedHashSet<>();
        // 1. 先收环境变量显式指定的端点路径和浏览器运行目录
        String explicit = System.getenv("PILOT_DESKTOP_ENDPOINT");
        if (explicit != null && !explicit.isBlank()) {
            files.add(real(Path.of(explicit)));
        }
        String browserHome = System.getenv("PILOT_BROWSER_HOME");
        if (browserHome != null && !browserHome.isBlank()) {
            files.add(real(Path.of(browserHome).resolve("desktop-browser.json")));
        }

        // 2. 再补充默认家目录与 Windows %LOCALAPPDATA% 下的标准端点位置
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

    /** 安全读取单个桌面端点 JSON 并提取其中声明的本地调试/控制端口 */
    private static void readDesktopPorts(Path endpoint, Set<Integer> out) {
        if (endpoint == null || !Files.isRegularFile(endpoint)) return;
        try {
            collectDesktopPorts(Files.readString(endpoint, StandardCharsets.UTF_8), out);
        } catch (IOException | RuntimeException ignored) {
            // 端点文件不可读或正在写入时跳过
        }
    }

    /** 用正则扫描 JSON 中的 cdpPort / controlPort 合法端口号加入屏蔽集 */
    private static void collectDesktopPorts(String json, Set<Integer> out) {
        Matcher matcher = DESKTOP_PORT_JSON.matcher(json);
        while (matcher.find()) {
            int port = Integer.parseInt(matcher.group(1));
            if (port > 0 && port <= 65535) out.add(port);
        }
    }
}
