package com.pilot.server.ide.run;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.session.lookup.SessionLookup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 运行配置业务编排与进程生命周期管理：合并自动探测与自定义配置、跨平台启动、调试端口分配与重启停止。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RunConfigurationService {
    static final String MODE_RUN = "run";
    static final String MODE_DEBUG = "debug";

    private static final int MIN_DEBUG_PORT = 1_024;
    private static final int MAX_DEBUG_PORT = 65_535;
    private static final int PORT_ALLOC_ATTEMPTS = 16;
    private static final long PORT_RESERVE_TTL_MILLIS = 10_000L;
    private static final long RESTART_WAIT_MILLIS = 2_500L;
    private static final long RESTART_POLL_MILLIS = 40L;

    private static final Pattern JAVA_EXEC_PREFIX = Pattern.compile("^java(?:\\.exe)?\\s+(.+)$");
    private static final Pattern NODE_EXEC_PREFIX = Pattern.compile("^node(?:\\.exe)?\\s+(.+)$");

    private final SessionService sessions;
    private final CommandTaskManager commands;
    private final RunConfigurationDetector detector;
    private final RunConfigurationStore store;

    private final Map<String, CopyOnWriteArrayList<TrackedRun>> runsBySession = new ConcurrentHashMap<>();
    private final Map<Integer, Long> reservedDebugPorts = new ConcurrentHashMap<>();

    public RunConfigsSnapshot list(String sessionId) {
        Path workspace = requireWorkspace(sessionId);
        return new RunConfigsSnapshot(loadMergedConfigs(workspace), collectActiveRuns(sessionId));
    }

    public RunConfiguration save(String sessionId, SaveRequest request) {
        Checks.isNotNull(request, () -> badRequest("请求体不能为空"));
        Path workspace = requireWorkspace(sessionId);
        PathValidator validator = new PathValidator(workspace);
        List<RunConfiguration> existing = loadMergedConfigs(workspace);
        try {
            RunConfiguration candidate = buildValidatedConfig(request, validator, existing);
            return store.save(workspace, candidate);
        } catch (WorkspaceViolationException | IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        } catch (IllegalStateException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage());
        }
    }

    public DeleteResult delete(String sessionId, String configId, boolean hide) {
        Path workspace = requireWorkspace(sessionId);
        String trimmedId = Checks.isNotBlank(configId, () -> badRequest("configId 不能为空"));
        List<RunConfiguration> detected = detector.detect(workspace);
        RunConfigurationStore.DeleteAction action;
        try {
            action = store.deleteOrHide(workspace, trimmedId, detected, hide);
        } catch (WorkspaceViolationException | IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        } catch (IllegalStateException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage());
        }
        if (action == RunConfigurationStore.DeleteAction.NOT_FOUND) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到运行配置：" + trimmedId);
        }
        return new DeleteResult(trimmedId, action.wire());
    }

    public StartRunResult start(String sessionId, String configId, StartRequest request) {
        Path workspace = requireWorkspace(sessionId);
        PathValidator validator = new PathValidator(workspace);
        String mode = normalizeMode(request == null ? null : request.mode());
        Integer requestedPort = validateOptionalPort(request == null ? null : request.debugPort());
        Map<String, RunConfiguration> byId = indexById(loadMergedConfigs(workspace));
        RunConfiguration target = Checks.isNotNull(byId.get(Copies.trimmed(configId)),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到运行配置：" + configId));

        if (!target.isCompound()) {
            PreparedLaunch prepared = prepareLaunch(target, mode, requestedPort, validator, null);
            return new StartRunResult(target.id(), mode, List.of(executeLaunch(sessionId, prepared)));
        }
        return startCompound(sessionId, target, mode, requestedPort, validator, byId);
    }

    public StopRunResult stop(String sessionId, String configId) {
        SessionLookup.require(sessions, sessionId);
        String targetId = Checks.isNotBlank(configId, () -> badRequest("configId 不能为空"));
        CopyOnWriteArrayList<TrackedRun> trackedList = runsBySession.get(sessionId);
        if (trackedList == null || trackedList.isEmpty()) {
            return new StopRunResult(targetId, List.of());
        }
        List<ActiveRun> stopped = new ArrayList<>();
        List<TrackedRun> stale = new ArrayList<>();
        for (TrackedRun tracked : trackedList) {
            CommandTaskManager.Task current = commands.get(sessionId, tracked.taskId());
            if (current == null || !CommandTaskStatus.active(current.status())) {
                stale.add(tracked);
                continue;
            }
            if (!targetId.equals(tracked.configId()) && !targetId.equals(tracked.parentCompoundId())) {
                continue;
            }
            CommandTaskManager.Task result = commands.stop(sessionId, tracked.taskId());
            if (result != null) {
                stopped.add(toActiveRun(tracked, result));
            }
        }
        pruneStale(sessionId, trackedList, stale);
        return new StopRunResult(targetId, List.copyOf(stopped));
    }

    public StartRunResult restart(String sessionId, String configId, StartRequest request) {
        StopRunResult stopped = stop(sessionId, configId);
        awaitStopped(sessionId, stopped.stoppedRuns());
        return start(sessionId, configId, request);
    }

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

    private StartRunResult startCompound(String sessionId, RunConfiguration compound, String mode,
        Integer requestedPort, PathValidator validator, Map<String, RunConfiguration> byId) {
        List<RunConfiguration> leaves;
        try {
            leaves = RunConfiguration.resolveCompoundLeaves(compound, byId);
        } catch (IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        }
        Checks.isTrue(!leaves.isEmpty(), () -> badRequest("复合配置不包含任何可执行子项：" + compound.id()));
        long debuggableCount = leaves.stream().filter(RunConfigurationService::canRunInDebugMode).count();
        if (MODE_DEBUG.equals(mode) && requestedPort != null) {
            Checks.isTrue(debuggableCount > 0, () -> badRequest("复合配置中的子项均不支持调试模式"));
            Checks.isTrue(debuggableCount == 1, () -> badRequest("复合配置含多个可调试子项，请留空 debugPort 以自动分配独立端口"));
        }
        // 启动前先把全部子项的工作目录与命令解析完毕，避免拉起部分进程后才报配置错误。
        List<PreparedLaunch> preparedList = new ArrayList<>(leaves.size());
        for (RunConfiguration leaf : leaves) {
            boolean debugChild = MODE_DEBUG.equals(mode) && canRunInDebugMode(leaf);
            String childMode = debugChild ? MODE_DEBUG : MODE_RUN;
            Integer childPort = debugChild ? requestedPort : null;
            preparedList.add(prepareLaunch(leaf, childMode, childPort, validator, compound.id()));
        }
        List<ActiveRun> runs = new ArrayList<>(preparedList.size());
        try {
            for (PreparedLaunch prepared : preparedList) {
                runs.add(executeLaunch(sessionId, prepared));
            }
        } catch (RuntimeException error) {
            rollbackStartedRuns(sessionId, runs);
            throw error;
        }
        return new StartRunResult(compound.id(), mode, List.copyOf(runs));
    }

    private void rollbackStartedRuns(String sessionId, List<ActiveRun> started) {
        for (ActiveRun run : started) {
            commands.stop(sessionId, run.taskId());
        }
    }

    private PreparedLaunch prepareLaunch(RunConfiguration config, String mode, Integer requestedPort,
        PathValidator validator, String parentCompoundId) {
        Path workdir = resolveExistingWorkdir(validator, config.workdir());
        String rawCommand;
        Integer debugPort = null;
        String debugKind = RunConfiguration.DEBUG_NONE;
        if (MODE_DEBUG.equals(mode)) {
            ResolvedDebug debug = resolveDebugLaunch(config, requestedPort);
            rawCommand = debug.command();
            debugPort = debug.port();
            debugKind = debug.debugKind();
        } else {
            rawCommand = Checks.isNotBlank(config.command(), () -> badRequest("运行配置缺少 command：" + config.id()));
        }
        String finalCommand = RunConfiguration.chainBeforeLaunch(config.beforeLaunchCommand(), rawCommand);
        Checks.isTrue(finalCommand.length() <= RunConfiguration.MAX_COMBINED_COMMAND_LENGTH,
            () -> badRequest("拼接 Before Launch 后命令长度超过上限 " + RunConfiguration.MAX_COMBINED_COMMAND_LENGTH));
        return new PreparedLaunch(config, parentCompoundId, mode, finalCommand, workdir, debugPort, debugKind);
    }

    private ActiveRun executeLaunch(String sessionId, PreparedLaunch prepared) {
        ProcessBuilder builder = new ProcessBuilder(shellCommand(prepared.command(), HostOs.isWindows()));
        builder.directory(prepared.workdir().toFile());
        try {
            prepareEnvironment(builder.environment(), prepared.config().env());
        } catch (IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        }
        CommandTaskManager.Task task;
        try {
            task = commands.start(sessionId, prepared.command(), builder, true, 0L, null, true);
        } catch (IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        } catch (IllegalStateException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage());
        }
        TrackedRun tracked = new TrackedRun(prepared.config().id(), prepared.parentCompoundId(), task.taskId(),
            prepared.mode(), prepared.debugPort(), prepared.debugKind(), task.startedAt());
        runsBySession.computeIfAbsent(sessionId, key -> new CopyOnWriteArrayList<>()).add(tracked);
        log.info("已启动运行配置 id={}, mode={}, taskId={}, debugKind={}", prepared.config().id(), prepared.mode(),
            task.taskId(), prepared.debugKind());
        return toActiveRun(tracked, task);
    }

    private ResolvedDebug resolveDebugLaunch(RunConfiguration config, Integer requestedPort) {
        String template = config.debugCommand().isBlank() ? inferAutoDebugCommand(config) : config.debugCommand();
        Checks.isTrue(!template.isBlank(), () -> badRequest("运行配置 '" + config.name() + "' 不支持调试模式，请先配置 debugCommand"));
        String debugKind = resolveEffectiveDebugKind(config, template);
        if (requestedPort != null && activeDebugPorts().contains(requestedPort)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "调试端口 " + requestedPort + " 已被当前活跃调试任务占用，请先停止对应任务或留空 debugPort 自动分配");
        }
        Integer port = requestedPort;
        String resolved = template;
        if (template.contains(RunConfiguration.DEBUG_PORT_PLACEHOLDER)) {
            port = requestedPort != null ? requestedPort : allocateFreePort();
            resolved = template.replace(RunConfiguration.DEBUG_PORT_PLACEHOLDER, String.valueOf(port));
        }
        return new ResolvedDebug(resolved, port, debugKind);
    }

    private static boolean canRunInDebugMode(RunConfiguration config) {
        return !config.debugCommand().isBlank() || !inferAutoDebugCommand(config).isBlank();
    }

    private static String inferAutoDebugCommand(RunConfiguration config) {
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

    private static String resolveEffectiveDebugKind(RunConfiguration config, String debugCommand) {
        if (!RunConfiguration.DEBUG_NONE.equals(config.debugKind())) {
            return config.debugKind();
        }
        if (debugCommand.contains("-agentlib:jdwp")) {
            return RunConfiguration.DEBUG_JAVA_JDI;
        }
        return debugCommand.contains("--inspect") ? RunConfiguration.DEBUG_NODE_INSPECTOR : RunConfiguration.DEBUG_NONE;
    }

    private int allocateFreePort() {
        long now = System.currentTimeMillis();
        reservedDebugPorts.entrySet().removeIf(entry -> entry.getValue() < now);
        Set<Integer> busyPorts = activeDebugPorts();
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

    private Set<Integer> activeDebugPorts() {
        Set<Integer> ports = new HashSet<>();
        for (Map.Entry<String, CopyOnWriteArrayList<TrackedRun>> entry : runsBySession.entrySet()) {
            String sessionId = entry.getKey();
            CopyOnWriteArrayList<TrackedRun> list = entry.getValue();
            List<TrackedRun> stale = new ArrayList<>();
            for (TrackedRun run : list) {
                CommandTaskManager.Task task = commands.get(sessionId, run.taskId());
                if (task == null || !CommandTaskStatus.active(task.status())) {
                    stale.add(run);
                } else if (run.debugPort() != null) {
                    ports.add(run.debugPort());
                }
            }
            pruneStale(sessionId, list, stale);
        }
        return ports;
    }

    private RunConfiguration buildValidatedConfig(SaveRequest request, PathValidator validator,
        List<RunConfiguration> existing) {
        String name = Checks.isNotBlank(request.name(), () -> new IllegalArgumentException("运行配置名称不能为空"));
        Checks.isTrue(name.length() <= RunConfiguration.MAX_NAME_LENGTH,
            () -> new IllegalArgumentException("运行配置名称不能超过 " + RunConfiguration.MAX_NAME_LENGTH + " 字符"));
        String id = RunConfiguration.resolveOrGenerateId(request.id(), name);
        String kind = RunConfiguration.normalizeKind(request.kind());
        Checks.isTrue(RunConfiguration.SUPPORTED_KINDS.contains(kind),
            () -> new IllegalArgumentException("不支持的运行配置类型：" + kind));
        String workdir = validateWorkdirOnSave(validator, request.workdir());
        Map<String, String> env = RunConfiguration.validateEnvMap(request.env());
        String beforeLaunch =
            RunConfiguration.validateCommandText(request.beforeLaunchCommand(), "beforeLaunchCommand", true);
        boolean isCompound = RunConfiguration.KIND_COMPOUND.equals(kind);
        String command = RunConfiguration.validateCommandText(request.command(), "command", isCompound);
        String debugCommand = RunConfiguration.validateCommandText(request.debugCommand(), "debugCommand", true);
        String debugKind = RunConfiguration.validateDebugKind(request.debugKind(), kind, debugCommand);

        List<String> compoundIds = List.of();
        if (isCompound) {
            compoundIds = RunConfiguration.validateCompoundIds(id, request.compoundIds(), indexById(existing));
            command = "";
            debugCommand = "";
            debugKind = RunConfiguration.DEBUG_NONE;
        } else {
            Checks.isTrue(
                RunConfiguration.chainBeforeLaunch(beforeLaunch, command)
                    .length() <= RunConfiguration.MAX_COMBINED_COMMAND_LENGTH,
                () -> new IllegalArgumentException(
                    "beforeLaunchCommand 与 command 拼接后超过长度上限 " + RunConfiguration.MAX_COMBINED_COMMAND_LENGTH));
        }
        return RunConfiguration.builder().id(id).name(name).kind(kind).command(command).debugCommand(debugCommand)
            .workdir(workdir).env(env).mainClass(Copies.trimmed(request.mainClass()))
            .modulePath(RunConfiguration.normalizeRelativePath(request.modulePath())).compoundIds(compoundIds)
            .autoDetected(false).sourceFile(RunConfiguration.normalizeRelativePath(request.sourceFile()))
            .debugKind(debugKind).beforeLaunchCommand(beforeLaunch).build();
    }

    private List<ActiveRun> collectActiveRuns(String sessionId) {
        CopyOnWriteArrayList<TrackedRun> trackedList = runsBySession.get(sessionId);
        if (trackedList == null || trackedList.isEmpty()) {
            return List.of();
        }
        List<ActiveRun> active = new ArrayList<>();
        List<TrackedRun> stale = new ArrayList<>();
        for (TrackedRun tracked : trackedList) {
            CommandTaskManager.Task task = commands.get(sessionId, tracked.taskId());
            if (task == null || !CommandTaskStatus.active(task.status())) {
                stale.add(tracked);
            } else {
                active.add(toActiveRun(tracked, task));
            }
        }
        pruneStale(sessionId, trackedList, stale);
        return List.copyOf(active);
    }

    private void pruneStale(String sessionId, CopyOnWriteArrayList<TrackedRun> list, List<TrackedRun> stale) {
        if (!stale.isEmpty()) {
            list.removeAll(stale);
        }
        if (list.isEmpty()) {
            runsBySession.compute(sessionId, (key, current) -> current == null || current.isEmpty() ? null : current);
        }
    }

    private void awaitStopped(String sessionId, List<ActiveRun> stoppedRuns) {
        if (stoppedRuns.isEmpty()) {
            return;
        }
        long deadline = System.nanoTime() + RESTART_WAIT_MILLIS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            boolean anyAlive = stoppedRuns.stream().map(run -> commands.get(sessionId, run.taskId()))
                .anyMatch(task -> task != null && CommandTaskStatus.active(task.status()));
            if (!anyAlive) {
                return;
            }
            try {
                Thread.sleep(RESTART_POLL_MILLIS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "重启等待进程停止被中断");
            }
        }
    }

    private Path requireWorkspace(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        String raw = Checks.isNotBlank(session.workspace(), () -> badRequest("该会话未绑定工作区，请先选择工作区"));
        Path workspace = Path.of(raw).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(workspace), () -> badRequest("会话工作区目录不存在：" + workspace));
        return workspace;
    }

    private List<RunConfiguration> loadMergedConfigs(Path workspace) {
        return store.merge(detector.detect(workspace), store.loadLenient(workspace));
    }

    private static Map<String, RunConfiguration> indexById(List<RunConfiguration> configs) {
        Map<String, RunConfiguration> byId = new LinkedHashMap<>();
        for (RunConfiguration config : configs) {
            byId.put(config.id(), config);
        }
        return byId;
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

    private static String validateWorkdirOnSave(PathValidator validator, String rawWorkdir) {
        String trimmed = Copies.trimmed(rawWorkdir);
        if (trimmed.isEmpty() || ".".equals(trimmed)) {
            return "";
        }
        Path resolved = validator.resolve(trimmed);
        return RunConfiguration.normalizeRelativePath(validator.root().relativize(resolved).toString());
    }

    private static String normalizeMode(String rawMode) {
        String mode = Copies.trimmed(rawMode).toLowerCase(Locale.ROOT);
        if (mode.isEmpty() || MODE_RUN.equals(mode)) {
            return MODE_RUN;
        }
        if (MODE_DEBUG.equals(mode)) {
            return MODE_DEBUG;
        }
        throw badRequest("不支持的启动模式（仅支持 run 或 debug）：" + rawMode);
    }

    private static Integer validateOptionalPort(Integer port) {
        if (port == null) {
            return null;
        }
        Checks.isTrue(port >= MIN_DEBUG_PORT && port <= MAX_DEBUG_PORT,
            () -> badRequest("debugPort 必须在 " + MIN_DEBUG_PORT + "–" + MAX_DEBUG_PORT + " 之间"));
        return port;
    }

    private static ActiveRun toActiveRun(TrackedRun tracked, CommandTaskManager.Task task) {
        return new ActiveRun(tracked.configId(), tracked.taskId(), tracked.mode(), tracked.debugPort(),
            tracked.debugKind(), task.status(), task.startedAt());
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private record TrackedRun(String configId, String parentCompoundId, String taskId, String mode, Integer debugPort,
        String debugKind, Instant startedAt) {
    }

    private record PreparedLaunch(RunConfiguration config, String parentCompoundId, String mode, String command,
        Path workdir, Integer debugPort, String debugKind) {
    }

    private record ResolvedDebug(String command, Integer port, String debugKind) {
    }

    public record SaveRequest(String id, String name, String kind, String command, String debugCommand, String workdir,
        Map<String, String> env, String mainClass, String modulePath, List<String> compoundIds, String sourceFile,
        String debugKind, String beforeLaunchCommand) {
    }

    public record StartRequest(String mode, Integer debugPort) {
    }

    public record ActiveRun(String configId, String taskId, String mode, Integer debugPort, String debugKind,
        String status, Instant startedAt) {
    }

    public record RunConfigsSnapshot(List<RunConfiguration> configs, List<ActiveRun> activeRuns) {
    }

    public record StartRunResult(String configId, String mode, List<ActiveRun> runs) {
    }

    public record StopRunResult(String configId, List<ActiveRun> stoppedRuns) {
    }

    public record DeleteResult(String configId, String action) {
    }
}
