package com.pilot.server.ide.run;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.Getter;

/**
 * 运行配置启动计划器：负责跨平台 shell 命令行封装、环境变量净化、调试命令推导、本机回环调试端口保留与分配。
 */
class RunLaunchPlanner {

    private static final int MIN_DEBUG_PORT = 1_024; // 允许分配的最小用户态调试端口
    private static final int MAX_DEBUG_PORT = 65_535; // 允许分配的最大调试端口
    private static final int PORT_ALLOC_ATTEMPTS = 16; // 避让占用端口的最大探测重试次数
    private static final long PORT_RESERVE_TTL_MILLIS = 10_000L; // 临时调试端口预留租约时长

    private static final Pattern JAVA_EXEC_PREFIX = Pattern.compile("^java(?:\\.exe)?\\s+(.+)$"); // java 直接启动前缀
    private static final Pattern NODE_EXEC_PREFIX = Pattern.compile("^node(?:\\.exe)?\\s+(.+)$"); // node 直接启动前缀

    private final Map<Integer, Long> reservedDebugPorts = new ConcurrentHashMap<>(); // 短期预留调试端口 -> 过期时间戳

    /** 解析单个叶子配置的工作目录、最终命令与调试端口，形成待执行启动计划。 */
    PreparedLaunch prepare(RunConfiguration config, String mode, Integer requestedPort, PathValidator validator,
        String parentCompoundId, Supplier<Set<Integer>> activePortsSupplier) {
        Path workdir = resolveExistingWorkdir(validator, config.workdir());
        String rawCommand;
        Integer debugPort = null;
        String debugKind = RunConfiguration.DEBUG_NONE;
        if (RunConfigurationService.MODE_DEBUG.equals(mode)) {
            ResolvedDebug debug = resolveDebugLaunch(config, requestedPort, activePortsSupplier);
            rawCommand = debug.getCommand();
            debugPort = debug.getPort();
            debugKind = debug.getDebugKind();
        } else {
            rawCommand = Checks.isNotBlank(config.command(), () -> badRequest("运行配置缺少 command：" + config.id()));
        }
        String finalCommand = RunConfiguration.chainBeforeLaunch(config.beforeLaunchCommand(), rawCommand);
        Checks.isTrue(finalCommand.length() <= RunConfiguration.MAX_COMBINED_COMMAND_LENGTH,
            () -> badRequest("拼接 Before Launch 后命令长度超过上限 " + RunConfiguration.MAX_COMBINED_COMMAND_LENGTH));
        return new PreparedLaunch(config, parentCompoundId, mode, finalCommand, workdir, debugPort, debugKind);
    }

    /** 判定运行配置是否支持调试模式（显式配置 debugCommand 或可自动推导调试参数）。 */
    static boolean canRunInDebugMode(RunConfiguration config) {
        return !config.debugCommand().isBlank() || !inferAutoDebugCommand(config).isBlank();
    }

    /** 校验并归一化启动模式（默认 run，仅支持 run / debug）。 */
    static String normalizeMode(String rawMode) {
        String mode = Copies.trimmed(rawMode).toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || RunConfigurationService.MODE_RUN.equals(mode)) {
            return RunConfigurationService.MODE_RUN;
        }
        if (RunConfigurationService.MODE_DEBUG.equals(mode)) {
            return RunConfigurationService.MODE_DEBUG;
        }
        throw badRequest("不支持的启动模式（仅支持 run 或 debug）：" + rawMode);
    }

    /** 校验可选调试端口号是否落在用户端口合法区间。 */
    static Integer validateOptionalPort(Integer port) {
        if (port == null) {
            return null;
        }
        Checks.isTrue(port >= MIN_DEBUG_PORT && port <= MAX_DEBUG_PORT,
            () -> badRequest("debugPort 必须在 " + MIN_DEBUG_PORT + "–" + MAX_DEBUG_PORT + " 之间"));
        return port;
    }

    /** 构造跨平台 shell 执行参数：Windows 使用 cmd.exe /d /s /c（外层引号兜底），POSIX 使用 /bin/sh -c。 */
    static List<String> shellCommand(String command, boolean windows) {
        if (!windows) {
            return List.of("/bin/sh", "-c", command);
        }
        String effective = command;
        if (effective.length() >= 2 && effective.startsWith("\"") && effective.endsWith("\"")) {
            effective = "\"" + effective + "\"";
        }
        return List.of("cmd.exe", "/d", "/s", "/c", effective);
    }

    /** 净化宿主敏感环境变量、前置内置运行时 bin 目录并叠加用户自定义环境变量（保持 Windows Path 大小写键名）。 */
    static void prepareEnvironment(Map<String, String> environment, Map<String, String> customEnv) {
        EnvironmentSanitizer sanitizer = EnvironmentSanitizer.defaults();
        environment.keySet().removeIf(key -> !sanitizer.allowed(key));

        String bundledBin = RuntimeEnvironment.bundledBinPath().strip();
        if (!bundledBin.isBlank()) {
            String pathKey = ExecutablePath.key(environment);
            String current = environment.getOrDefault(pathKey, "");
            environment.put(pathKey, current.isBlank() ? bundledBin : bundledBin + File.pathSeparator + current);
        }

        environment.put("PAGER", "cat");
        environment.put("GIT_PAGER", "cat");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        if (customEnv == null || customEnv.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : customEnv.entrySet()) {
            String key = RunConfiguration.validateEnvEntry(entry.getKey(), entry.getValue());
            String targetKey = "PATH".equalsIgnoreCase(key) ? ExecutablePath.key(environment) : key;
            environment.put(targetKey, entry.getValue());
        }
    }

    static String inferAutoDebugCommand(RunConfiguration config) {
        String command = config.command();
        if (command.isBlank()) {
            return "";
        }
        if (RunConfiguration.KIND_SPRING_BOOT.equals(config.kind())
            && (command.contains("spring-boot:run") || command.contains("bootRun"))) {
            return command + " \"-Dspring-boot.run.jvmArguments=" + RunConfiguration.JDWP_ARG + "\"";
        }
        Matcher javaMatcher = JAVA_EXEC_PREFIX.matcher(command);
        if (javaMatcher.matches()) {
            return "java " + RunConfiguration.JDWP_ARG + " " + javaMatcher.group(1).strip();
        }
        Matcher nodeMatcher = NODE_EXEC_PREFIX.matcher(command);
        if (nodeMatcher.matches()) {
            String args = nodeMatcher.group(1).strip();
            return args.contains("--inspect") ? command : "node " + RunConfiguration.NODE_INSPECT_ARG + " " + args;
        }
        return "";
    }

    private ResolvedDebug resolveDebugLaunch(RunConfiguration config, Integer requestedPort,
        Supplier<Set<Integer>> activePortsSupplier) {
        String template = config.debugCommand().isBlank() ? inferAutoDebugCommand(config) : config.debugCommand();
        Checks.isTrue(!template.isBlank(), () -> badRequest("运行配置 '" + config.name() + "' 不支持调试模式，请先配置 debugCommand"));
        String debugKind = resolveEffectiveDebugKind(config, template);
        if (requestedPort != null && activePortsSupplier.get().contains(requestedPort)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "调试端口 " + requestedPort + " 已被当前活跃调试任务占用，请先停止对应任务或留空 debugPort 自动分配");
        }
        Integer port = requestedPort;
        String resolved = template;
        if (template.contains(RunConfiguration.DEBUG_PORT_PLACEHOLDER)) {
            port = requestedPort != null ? requestedPort : allocateFreePort(activePortsSupplier.get());
            resolved = template.replace(RunConfiguration.DEBUG_PORT_PLACEHOLDER, String.valueOf(port));
        }
        return new ResolvedDebug(resolved, port, debugKind);
    }

    private static String resolveEffectiveDebugKind(RunConfiguration config, String debugCommand) {
        if (!RunConfiguration.DEBUG_NONE.equals(config.debugKind())) {
            return config.debugKind();
        }
        if (debugCommand.contains("-agentlib:jdwp")) {
            return RunConfiguration.DEBUG_JAVA_JDI;
        }
        return debugCommand.contains("--inspect") ? RunConfiguration.DEBUG_NODE_INSPECTOR : RunConfiguration.DEBUG_NONE;
    }

    private int allocateFreePort(Set<Integer> busyPorts) {
        long now = System.currentTimeMillis();
        reservedDebugPorts.entrySet().removeIf(entry -> entry.getValue() < now);
        int lastCandidate = -1;
        for (int i = 0; i < PORT_ALLOC_ATTEMPTS; i++) {
            int candidate = probeLoopbackPort();
            lastCandidate = candidate;
            if (!busyPorts.contains(candidate)
                && reservedDebugPorts.putIfAbsent(candidate, now + PORT_RESERVE_TTL_MILLIS) == null) {
                return candidate;
            }
        }
        return lastCandidate;
    }

    private static int probeLoopbackPort() {
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法分配本机空闲调试端口：" + error.getMessage());
        }
    }

    private static Path resolveExistingWorkdir(PathValidator validator, String relWorkdir) {
        try {
            Path target = relWorkdir == null || relWorkdir.isBlank() ? validator.root() : validator.resolve(relWorkdir);
            Checks.isTrue(Files.isDirectory(target), () -> badRequest("工作目录不存在：" + relWorkdir));
            return target;
        } catch (WorkspaceViolationException | IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    @Getter
    static class PreparedLaunch {
        private final RunConfiguration config; // 待启动的叶子运行配置
        private final String parentCompoundId; // 所属复合配置 ID（独立启动时为 null）
        private final String mode; // 启动模式（run / debug）
        private final String command; // 拼接 Before Launch 后的最终命令
        private final Path workdir; // 已校验存在的工作目录
        private final Integer debugPort; // 分配或指定的调试端口（非调试为 null）
        private final String debugKind; // 生效的调试协议类型

        PreparedLaunch(RunConfiguration config, String parentCompoundId, String mode, String command, Path workdir,
            Integer debugPort, String debugKind) {
            this.config = config;
            this.parentCompoundId = parentCompoundId;
            this.mode = mode;
            this.command = command;
            this.workdir = workdir;
            this.debugPort = debugPort;
            this.debugKind = debugKind;
        }
    }

    @Getter
    private static class ResolvedDebug {
        private final String command; // 替换端口占位符后的调试命令
        private final Integer port; // 实际使用的调试端口
        private final String debugKind; // 生效的调试协议类型

        ResolvedDebug(String command, Integer port, String debugKind) {
            this.command = command;
            this.port = port;
            this.debugKind = debugKind;
        }
    }
}
