package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 容器执行后端：提供独立文件系统、可关闭网络、CPU/内存/进程数上限、丢弃 capabilities 与禁止提权。
 * 可用性通过实测运行时与本地镜像确定，绝不自动拉取镜像或静默退回普通宿主机子进程。
 */
public class ContainerExecutionBackend implements ExecutionBackend {

    private static final Set<String> CLI_ENV = Set.of("DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CERT_PATH",
            "DOCKER_TLS_VERIFY", "XDG_RUNTIME_DIR", "CONTAINER_HOST");

    private final String runtime; // 容器运行时可执行名（docker / podman）
    private final String image; // 执行命令使用的容器镜像
    private final String containerWorkspace; // 容器内工作区挂载路径
    private final String containerUser; // 容器运行用户（为空时按工作区属主推断）
    private final LocalExecutionBackend cli; // 宿主机调用 docker/podman CLI 的子进程后端
    private volatile String unavailableReason; // 探测到的不可用原因（null 表示可用）
    private volatile boolean probed; // 是否已完成运行时可用性探测

    public ContainerExecutionBackend(String runtime, String image, String containerWorkspace, String containerUser) {
        this.runtime = runtime == null || runtime.isBlank() ? detectRuntime() : runtime.strip();
        this.image = image == null || image.isBlank() ? ExecutionSettings.DEFAULT_CONTAINER_IMAGE : image.strip();
        this.containerWorkspace = containerWorkspace == null || containerWorkspace.isBlank()
                ? "/workspace"
                : containerWorkspace.strip();
        this.containerUser = containerUser == null ? "" : containerUser.strip();
        this.cli = new LocalExecutionBackend(new EnvironmentSanitizer(CLI_ENV));
    }

    @Override
    public String id() {
        return "container:" + runtime;
    }

    @Override
    public ExecutionIsolation isolation() {
        return ExecutionIsolation.CONTAINER;
    }

    @Override
    public boolean available() {
        if (!probed) {
            probe();
        }
        return unavailableReason == null;
    }

    @Override
    public String unavailableReason() {
        if (!probed) {
            probe();
        }
        return unavailableReason == null ? "" : unavailableReason;
    }

    @Override
    public String cacheIdentity() {
        Checks.isTrue(available(), () -> new IllegalStateException("容器隔离不可用：" + unavailableReason()));
        ExecutionResult inspect = cli.run(new ExecutionRequest(
                List.of(runtime, "image", "inspect", "--format", "{{.Id}}", "--", image), "", Path.of("."),
                Path.of("."), Map.of(), false, new ExecutionLimits(10, 1024, 256, 0.5, 64)));
        Checks.isTrue(inspect.ok() && !inspect.output().isBlank(),
                () -> new IllegalStateException("构建镜像未就绪：" + image + "。请先通过容器运行时拉取或构建此镜像；不会自动下载或在宿主机执行。"));
        return image + "@" + inspect.output().strip();
    }

    @Override
    public ExecutionResult run(ExecutionRequest request) {
        if (!available()) {
            return ExecutionResult.failure(id(), isolation(), "容器隔离不可用：" + unavailableReason);
        }
        try {
            cacheIdentity();
        } catch (IllegalStateException e) {
            return ExecutionResult.failure(id(), isolation(), e.getMessage());
        }

        // 1. 解析并校验工作目录与可选依赖缓存挂载边界
        Path workdir;
        Path root;
        try {
            workdir = request.workdir().toRealPath();
            root = request.workspaceRoot().toRealPath();
            if (request.dependencyCache() != null) {
                DependencyCache.validateMount(request.dependencyCache(), root);
            }
        } catch (IOException e) {
            return ExecutionResult.failure(id(), isolation(), "无法解析容器工作区：" + e.getMessage());
        }
        if (!workdir.startsWith(root)) {
            return ExecutionResult.failure(id(), isolation(), "工作目录不在允许挂载的工作区内：" + workdir + "（工作区 " + root + "）");
        }
        if (!Files.isDirectory(workdir)) {
            return ExecutionResult.failure(id(), isolation(), "工作目录不存在：" + workdir);
        }

        // 2. 启动带随机标识的受限容器，并在收尾时确保清理本次创建的容器
        String relative = root.relativize(workdir).toString().replace('\\', '/');
        String workingDir = relative.isEmpty() ? containerWorkspace : containerWorkspace + "/" + relative;
        String name = "pilot-exec-" + UUID.randomUUID();
        List<String> argv = new ArrayList<>(argv(request, root, workingDir));
        argv.addAll(2, List.of("--name", name, "--label", "pilot.execution=true"));

        ExecutionLimits limits = request.limits();
        ExecutionResult cliResult;
        try {
            ExecutionRequest cliRequest = new ExecutionRequest(argv, "", root, root, Map.of(), false,
                    new ExecutionLimits(Math.max(1, limits.timeoutSeconds()), limits.maxOutputBytes(),
                            limits.memoryMb(), limits.cpus(), limits.pidsLimit()))
                    .withStdin(request.stdin());
            cliResult = cli.run(cliRequest);
        } finally {
            // 终止 docker 客户端不等于停止容器；仅清理本次创建的命名容器，不触碰用户容器
            cleanupContainer(name, root);
        }

        if (!cliResult.error().isEmpty()) {
            return ExecutionResult.failure(id(), isolation(), "容器启动失败：" + cliResult.error());
        }
        return new ExecutionResult(cliResult.exitCode(), cliResult.output(), cliResult.timedOut(),
                cliResult.truncated(), id(), isolation(), "");
    }

    /**
     * 组装 docker/podman run 参数（包内纯函数，便于无容器环境下验证所有隔离边界）
     */
    List<String> argv(ExecutionRequest request, Path root, String workingDir) {
        List<String> argv = new ArrayList<>();
        argv.add(runtime);
        argv.add("run");
        argv.add("--rm");
        if (request.stdin() != null && !request.stdin().isEmpty()) {
            argv.add("-i");
        }
        argv.add("--pull=never");
        argv.add("--init");
        argv.add("--network=" + (request.network() ? "bridge" : "none"));
        argv.add("--read-only");
        argv.add("--tmpfs");
        argv.add("/tmp:rw,noexec,nosuid,size=256m");
        argv.add("--cap-drop");
        argv.add("ALL");
        argv.add("--security-opt");
        argv.add("no-new-privileges");
        argv.add("--pids-limit");
        argv.add(String.valueOf(request.limits().pidsLimit()));
        argv.add("--memory");
        argv.add(request.limits().memoryMb() + "m");
        argv.add("--cpus");
        argv.add(String.valueOf(request.limits().cpus()));
        // Linux bind mount 的构建产物归宿主工作区属主，避免遗留 root 权限目录
        argv.add("--user");
        argv.add(containerUser.isEmpty() ? workspaceOwner(root) : containerUser);
        argv.add("--mount");
        argv.add("type=bind,\"source=" + root.toString().replace("\"", "\"\"") + "\",\"target="
                + containerWorkspace.replace("\"", "\"\"") + "\"");

        appendDependencyCache(argv, request.dependencyCache());
        argv.add("-w");
        argv.add(workingDir);
        for (Map.Entry<String, String> entry : sanitizedEnv(request.env()).entrySet()) {
            argv.add("-e");
            argv.add(entry.getKey() + "=" + entry.getValue());
        }
        argv.add(image);
        argv.add("sh");
        argv.add("-lc");
        argv.add(script(request));
        return argv;
    }

    @Override
    public List<String> describe(ExecutionRequest request) {
        Map<String, String> env = sanitizedEnv(request.env());
        List<String> lines = new ArrayList<>();
        lines.add("后端：" + id() + "（镜像 " + image + "）");
        lines.add("网络：" + (request.network() ? "bridge" : "none"));
        lines.add("根文件系统：只读；/tmp 为受限 tmpfs");
        lines.add("资源上限：" + request.limits().memoryMb() + "MB / " + request.limits().cpus() + " CPU / "
                + request.limits().pidsLimit() + " 进程");
        lines.add("挂载：" + request.workspaceRoot().toAbsolutePath().normalize() + " → " + containerWorkspace);
        lines.add("依赖缓存：" + (request.dependencyCache() == null ? "未启用" : "项目专用 /pilot-cache（不共享宿主缓存）"));
        lines.add("传入环境变量：" + (env.isEmpty() ? "(无)" : String.join(",", env.keySet())));
        return lines;
    }

    private synchronized void probe() {
        if (probed) {
            return;
        }
        if (runtime.isBlank()) {
            unavailableReason = "没有找到 Docker 或 Podman 可执行文件；设置 PILOT_CONTAINER_RUNTIME 指向容器运行时";
            probed = true;
            return;
        }
        ExecutionResult version = cli.run(new ExecutionRequest(
                List.of(runtime, "info", "--format", "{{.ServerVersion}}"), "", Path.of("."), Path.of("."),
                Map.of(), false, new ExecutionLimits(5, 10_000, 256, 0.5, 64)));
        if (!version.ok()) {
            unavailableReason = "容器运行时不可用（" + runtime + " info 失败）："
                    + firstLine(version.error().isEmpty() ? version.output() : version.error());
        }
        probed = true;
    }

    private static Map<String, String> sanitizedEnv(Map<String, String> extra) {
        // 容器内不透传宿主环境，仅保留显式声明且通过安全过滤的变量
        Map<String, String> result = new LinkedHashMap<>();
        EnvironmentSanitizer sanitizer = EnvironmentSanitizer.defaults();
        for (Map.Entry<String, String> entry : extra.entrySet()) {
            if (sanitizer.allowed(entry.getKey())) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static String script(ExecutionRequest request) {
        if (!request.script().isEmpty()) {
            return request.script();
        }
        return String.join(" ",
                request.argv().stream().map(word -> "'" + word.replace("'", "'\\''") + "'").toList());
    }

    private static String workspaceOwner(Path root) {
        try {
            Object uid = Files.getAttribute(root, "unix:uid");
            Object gid = Files.getAttribute(root, "unix:gid");
            return uid + ":" + gid;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            // Windows / 非 POSIX 文件系统使用普通容器用户
            return "1000:1000";
        }
    }

    private static String detectRuntime() {
        String configured = System.getenv("PILOT_CONTAINER_RUNTIME");
        if (configured != null && !configured.isBlank()) {
            return configured.strip();
        }
        for (String candidate : List.of("docker", "podman")) {
            if (onPath(candidate)) {
                return candidate;
            }
        }
        return "";
    }

    private void cleanupContainer(String name, Path root) {
        boolean interrupted = Thread.interrupted();
        try {
            cli.run(new ExecutionRequest(List.of(runtime, "rm", "-f", name), "", root, root, Map.of(), false,
                    new ExecutionLimits(10, 10_000, 256, 0.5, 64)));
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void appendDependencyCache(List<String> argv, Path dependencyCache) {
        if (dependencyCache == null) return;
        argv.add("--mount");
        argv.add("type=bind,\"source="
                + dependencyCache.toAbsolutePath().normalize().toString().replace("\"", "\"\"")
                + "\",target=/pilot-cache");
        // 只注入固定容器缓存路径，不继承宿主包管理器配置或凭据
        for (String value : List.of("NPM_CONFIG_CACHE=/pilot-cache/npm", "GRADLE_USER_HOME=/pilot-cache/gradle",
                "MAVEN_OPTS=-Dmaven.repo.local=/pilot-cache/maven -Duser.home=/tmp/pilot-home",
                "MAVEN_USER_HOME=/pilot-cache/maven-wrapper")) {
            argv.add("-e");
            argv.add(value);
        }
    }

    private static boolean onPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) return false;
        List<String> names = HostOs.isWindows()
                ? List.of(executable + ".exe", executable + ".cmd", executable)
                : List.of(executable);
        for (String directory : path.split(File.pathSeparator)) {
            if (containsExecutable(directory, names)) return true;
        }
        return false;
    }

    private static boolean containsExecutable(String directory, List<String> names) {
        for (String name : names) {
            if (isRegularFileSafe(directory, name)) return true;
        }
        return false;
    }

    private static boolean isRegularFileSafe(String directory, String name) {
        try {
            return Files.isRegularFile(Path.of(directory, name));
        } catch (RuntimeException ignored) {
            // 非法 PATH 片段直接跳过
            return false;
        }
    }

    private static String firstLine(String text) {
        String value = text == null ? "" : text.strip();
        int newline = value.indexOf('\n');
        return newline < 0 ? value : value.substring(0, newline);
    }
}
