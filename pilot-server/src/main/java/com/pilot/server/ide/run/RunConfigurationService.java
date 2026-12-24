package com.pilot.server.ide.run;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 运行配置业务编排服务：合并自动探测与持久化配置、校验自定义增删改，并协同启动计划器与执行追踪器完成启停重启。
 */
@Service
public class RunConfigurationService {

    static final String MODE_RUN = "run"; // 普通运行模式
    static final String MODE_DEBUG = "debug"; // 附加调试模式

    private final SessionService sessions; // 会话查询服务
    private final RunConfigurationDetector detector; // 运行配置自动探测器
    private final RunConfigurationStore store; // 工作区配置持久化仓库
    private final RunLaunchPlanner planner; // 跨平台命令与调试端口启动计划器
    private final RunExecutionTracker tracker; // 进程拉起与活跃任务生命周期追踪器

    public RunConfigurationService(SessionService sessions, CommandTaskManager commands,
        RunConfigurationDetector detector, RunConfigurationStore store) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.detector = Checks.isNotNull(detector, "detector 不能为空");
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.planner = new RunLaunchPlanner();
        this.tracker = new RunExecutionTracker(Checks.isNotNull(commands, "commands 不能为空"));
    }

    /** 查询指定会话工作区的运行配置列表与当前活跃运行实例。 */
    public RunConfigsSnapshot list(String sessionId) {
        Path workspace = requireWorkspace(sessionId);
        return new RunConfigsSnapshot(loadMergedConfigs(workspace), tracker.activeRuns(sessionId));
    }

    /** 校验并保存或覆盖一条自定义运行配置。 */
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

    /** 删除自定义运行配置、恢复被覆盖的自动配置，或隐藏自动探测项。 */
    public DeleteResult delete(String sessionId, String configId, boolean hide) {
        Path workspace = requireWorkspace(sessionId);
        String trimmedId = Checks.isNotBlank(configId, () -> badRequest("configId 不能为空"));
        // 手写配置可能覆盖了自动发现的同名项，先重扫才知道删除后是否要恢复它。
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

    /** 启动单个运行配置或复合运行配置（支持普通运行与调试模式）。 */
    public StartRunResult start(String sessionId, String configId, StartRequest request) {
        Path workspace = requireWorkspace(sessionId);
        PathValidator validator = new PathValidator(workspace);
        String mode = RunLaunchPlanner.normalizeMode(request == null ? null : request.mode());
        Integer requestedPort = RunLaunchPlanner.validateOptionalPort(request == null ? null : request.debugPort());
        // 按界面上合并后的列表找配置，不能绕过用户保存的覆盖项。
        Map<String, RunConfiguration> byId = indexById(loadMergedConfigs(workspace));
        RunConfiguration target = Checks.isNotNull(byId.get(Copies.trimmed(configId)),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到运行配置：" + configId));

        // 单个任务可以直接启动，组合里的多个任务要先一起检查。
        if (!target.isCompound()) {
            RunLaunchPlanner.PreparedLaunch prepared =
                planner.prepare(target, mode, requestedPort, validator, null, tracker::activeDebugPorts);
            return new StartRunResult(target.id(), mode, List.of(tracker.start(sessionId, prepared)));
        }
        return startCompound(sessionId, target, mode, requestedPort, validator, byId);
    }

    /** 停止目标运行配置（或其名下复合子任务）对应的全部活跃进程。 */
    public StopRunResult stop(String sessionId, String configId) {
        SessionLookup.require(sessions, sessionId);
        String targetId = Checks.isNotBlank(configId, () -> badRequest("configId 不能为空"));
        return new StopRunResult(targetId, tracker.stop(sessionId, targetId));
    }

    /** 先停止旧进程并短暂等待退出，再重新启动目标运行配置。 */
    public StartRunResult restart(String sessionId, String configId, StartRequest request) {
        StopRunResult stopped = stop(sessionId, configId);
        tracker.awaitStopped(sessionId, stopped.stoppedRuns());
        return start(sessionId, configId, request);
    }

    static List<String> shellCommand(String command, boolean windows) {
        return RunLaunchPlanner.shellCommand(command, windows);
    }

    static void prepareEnvironment(Map<String, String> environment, Map<String, String> customEnv) {
        RunLaunchPlanner.prepareEnvironment(environment, customEnv);
    }

    /** 启动组合时先检查每个子项，再按声明顺序启动。中途失败就停掉已经起来的任务。 */
    private StartRunResult startCompound(String sessionId, RunConfiguration compound, String mode,
        Integer requestedPort, PathValidator validator, Map<String, RunConfiguration> byId) {
        // 1. 展开全部叶子子项并校验调试端口分配约束
        List<RunConfiguration> leaves;
        try {
            leaves = RunConfiguration.resolveCompoundLeaves(compound, byId);
        } catch (IllegalArgumentException error) {
            throw badRequest(error.getMessage());
        }
        Checks.isTrue(!leaves.isEmpty(), () -> badRequest("复合配置不包含任何可执行子项：" + compound.id()));
        long debuggableCount = leaves.stream().filter(RunLaunchPlanner::canRunInDebugMode).count();
        if (MODE_DEBUG.equals(mode) && requestedPort != null) {
            Checks.isTrue(debuggableCount > 0, () -> badRequest("复合配置中的子项均不支持调试模式"));
            Checks.isTrue(debuggableCount == 1, () -> badRequest("复合配置含多个可调试子项，请留空 debugPort 以自动分配独立端口"));
        }

        // 2. 启动前先把全部子项的工作目录与命令解析完毕，避免拉起部分进程后才报配置错误
        List<RunLaunchPlanner.PreparedLaunch> preparedList = new ArrayList<>(leaves.size());
        for (RunConfiguration leaf : leaves) {
            // 组合中不能调试的服务照常启动，把调试端口留给能连接的服务。
            boolean debugChild = MODE_DEBUG.equals(mode) && RunLaunchPlanner.canRunInDebugMode(leaf);
            String childMode = debugChild ? MODE_DEBUG : MODE_RUN;
            Integer childPort = debugChild ? requestedPort : null;
            preparedList.add(
                planner.prepare(leaf, childMode, childPort, validator, compound.id(), tracker::activeDebugPorts));
        }

        // 3. 顺序拉起全部子进程；任一失败则回滚已启动子任务
        List<ActiveRun> runs = new ArrayList<>(preparedList.size());
        try {
            for (RunLaunchPlanner.PreparedLaunch prepared : preparedList) {
                runs.add(tracker.start(sessionId, prepared));
            }
        } catch (RuntimeException error) {
            tracker.rollback(sessionId, runs);
            throw error;
        }
        return new StartRunResult(compound.id(), mode, List.copyOf(runs));
    }

    /** 把表单里的运行配置检查一遍，保存时就报出缺命令、目录越界等问题。 */
    private RunConfiguration buildValidatedConfig(SaveRequest request, PathValidator validator,
        List<RunConfiguration> existing) {
        String name = Checks.isNotBlank(request.name(), "运行配置名称不能为空");
        Checks.isTrue(name.length() <= RunConfiguration.MAX_NAME_LENGTH,
            "运行配置名称不能超过 " + RunConfiguration.MAX_NAME_LENGTH + " 字符");
        String id = RunConfiguration.resolveOrGenerateId(request.id(), name);
        String kind = RunConfiguration.normalizeKind(request.kind());
        Checks.isTrue(RunConfiguration.SUPPORTED_KINDS.contains(kind), "不支持的运行配置类型：" + kind);
        String workdir = validateWorkdirOnSave(validator, request.workdir());
        Map<String, String> env = RunConfiguration.validateEnvMap(request.env());
        String beforeLaunch =
            RunConfiguration.validateCommandText(request.beforeLaunchCommand(), "beforeLaunchCommand", true);
        // 组合配置靠引用启动子项，只有独立配置必须填命令。
        boolean isCompound = RunConfiguration.KIND_COMPOUND.equals(kind);
        String command = RunConfiguration.validateCommandText(request.command(), "command", isCompound);
        String debugCommand = RunConfiguration.validateCommandText(request.debugCommand(), "debugCommand", true);
        String debugKind = RunConfiguration.validateDebugKind(request.debugKind(), kind, debugCommand);

        List<String> compoundIds = List.of();
        if (isCompound) {
            // 先确认引用都存在且没有绕回自己，组合本身不执行任何命令。
            compoundIds = RunConfiguration.validateCompoundIds(id, request.compoundIds(), indexById(existing));
            command = "";
            debugCommand = "";
            debugKind = RunConfiguration.DEBUG_NONE;
        } else {
            // 两条命令分开都合法，拼成一整行仍可能过长。
            Checks.isTrue(
                RunConfiguration.chainBeforeLaunch(beforeLaunch, command)
                    .length() <= RunConfiguration.MAX_COMBINED_COMMAND_LENGTH,
                "beforeLaunchCommand 与 command 拼接后超过长度上限 " + RunConfiguration.MAX_COMBINED_COMMAND_LENGTH);
        }
        return RunConfiguration.builder().id(id).name(name).kind(kind).command(command).debugCommand(debugCommand)
            .workdir(workdir).env(env).mainClass(Copies.trimmed(request.mainClass()))
            .modulePath(RunConfiguration.normalizeRelativePath(request.modulePath())).compoundIds(compoundIds)
            .autoDetected(false).sourceFile(RunConfiguration.normalizeRelativePath(request.sourceFile()))
            .debugKind(debugKind).beforeLaunchCommand(beforeLaunch).build();
    }

    /** 从会话拿到工作区后再查一次目录，用户可能已在外面移动了项目。 */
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

    /** 保存相对路径，项目目录挪了位置也能继续用这份配置。 */
    private static String validateWorkdirOnSave(PathValidator validator, String rawWorkdir) {
        String trimmed = Copies.trimmed(rawWorkdir);
        if (trimmed.isEmpty() || ".".equals(trimmed)) {
            return "";
        }
        Path resolved = validator.resolve(trimmed);
        return RunConfiguration.normalizeRelativePath(validator.root().relativize(resolved).toString());
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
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
