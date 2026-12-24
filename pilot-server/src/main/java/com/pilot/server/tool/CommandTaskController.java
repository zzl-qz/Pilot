package com.pilot.server.tool;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 会话后台命令任务控制器：提供命令列表、终端命令启动、状态查询、增量日志读取、停止与标准输入写入；
 * 所有操作严格限定在当前会话所属的任务范围内。
 */
@RestController
@RequestMapping("/api/sessions/{id}/commands")
public class CommandTaskController {

    private static final int DEFAULT_USER_TIMEOUT_SECONDS = 300; // 用户终端命令默认超时秒数
    private static final int MIN_USER_TIMEOUT_SECONDS = 5; // 用户终端命令最小超时秒数
    private static final int MAX_USER_TIMEOUT_SECONDS = 3600; // 用户终端命令最大超时秒数
    private static final int MAX_USER_COMMAND_LENGTH = 4096; // 用户终端命令最大字符长度

    private final SessionService sessions; // 会话查询服务
    private final CommandTaskManager commands; // 后台命令任务管理器

    public CommandTaskController(SessionService sessions, CommandTaskManager commands) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.commands = Checks.isNotNull(commands, "commands 不能为空");
    }

    @GetMapping
    public Tasks list(@PathVariable String id) {
        requireSession(id);
        return new Tasks(commands.list(id));
    }

    /** 工作台内嵌轻量命令执行终端：在当前会话工作区内执行用户显式输入的命令（跨平台零原生 PTY 依赖）。 */
    @PostMapping("/run")
    public CommandTaskManager.Task run(@PathVariable String id, @RequestBody(required = false) RunRequest request) {
        Session session = SessionLookup.require(sessions, id);
        String command = request == null || request.command() == null ? "" : request.command().strip();
        Checks.isTrue(!command.isEmpty() && command.length() <= MAX_USER_COMMAND_LENGTH,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "命令不能为空且不能超过 " + MAX_USER_COMMAND_LENGTH + " 字符"));
        String workspace = Checks.isNotNull(session.workspace(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "该会话未绑定工作区，请先选择工作区后再执行命令"));

        // 空目录表示从会话根目录启动，显式给的子目录也要过工作区校验。
        Path targetDir;
        try {
            PathValidator validator = new PathValidator(Path.of(workspace));
            String relWorkdir = request == null || request.workdir() == null ? "" : request.workdir().strip();
            targetDir = relWorkdir.isEmpty() ? validator.root() : validator.resolve(relWorkdir);
        } catch (WorkspaceViolationException | IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        Checks.isTrue(Files.isDirectory(targetDir),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "工作目录不存在：" + targetDir));

        // 接口收的是秒，传到后台任务管理器时再换成毫秒。
        int timeoutSeconds = request == null || request.timeoutSeconds() == null ? DEFAULT_USER_TIMEOUT_SECONDS
            : Math.clamp(request.timeoutSeconds(), MIN_USER_TIMEOUT_SECONDS, MAX_USER_TIMEOUT_SECONDS);
        ProcessBuilder builder = new ProcessBuilder(shellCommand(command, HostOs.isWindows()));
        builder.directory(targetDir.toFile());
        prepareUserEnvironment(builder.environment());
        try {
            return commands.start(id, command, builder, true, timeoutSeconds * 1000L, null, true);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    @GetMapping("/{taskId}")
    public CommandTaskManager.Task status(@PathVariable String id, @PathVariable String taskId) {
        requireSession(id);
        return requireTask(commands.get(id, taskId));
    }

    /** 日志按位置分段读，查找时同时核对会话和任务 ID。 */
    @GetMapping("/{taskId}/logs")
    public CommandTaskManager.LogChunk logs(@PathVariable String id, @PathVariable String taskId,
        @RequestParam(defaultValue = "0") long offset, @RequestParam(defaultValue = "16000") int limit) {
        requireSession(id);
        Checks.isTrue(offset >= 0 && limit >= 1 && limit <= 65536,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "日志位置不能小于 0，单次读取长度必须在 1–65536 之间"));
        return Checks.isNotNull(commands.logs(id, taskId, offset, limit),
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有该命令任务，或它不属于当前会话"));
    }

    @PostMapping("/{taskId}/stop")
    public CommandTaskManager.Task stop(@PathVariable String id, @PathVariable String taskId) {
        requireSession(id);
        return requireTask(commands.stop(id, taskId));
    }

    /** 向交互式命令写入标准输入；空 text 且不结束输入视为无意义请求。 */
    @PostMapping("/{taskId}/input")
    public CommandTaskManager.Task input(@PathVariable String id, @PathVariable String taskId,
        @RequestParam(defaultValue = "") String text, @RequestParam(defaultValue = "false") boolean endInput) {
        requireSession(id);
        Checks.isTrue(!text.isEmpty() || endInput,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "text 和 endInput 至少给一个"));
        try {
            return requireTask(commands.input(id, taskId, text, endInput, null));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            // 任务已结束或输入通道已关闭：请求合法但与当前状态冲突
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    static List<String> shellCommand(String command, boolean windows) {
        return windows ? List.of("cmd.exe", "/d", "/s", "/c", command) : List.of("/bin/sh", "-c", command);
    }

    /** 先过滤继承来的环境变量，再把随应用打包的工具放到搜索路径前面。 */
    private static void prepareUserEnvironment(Map<String, String> environment) {
        EnvironmentSanitizer sanitizer = EnvironmentSanitizer.defaults();
        environment.keySet().removeIf(key -> !sanitizer.allowed(key));
        String bundledBin = RuntimeEnvironment.bundledBinPath().strip();
        if (!bundledBin.isBlank()) {
            String pathKey = ExecutablePath.key(environment);
            String current = environment.getOrDefault(pathKey, "");
            environment.put(pathKey, current.isBlank() ? bundledBin : bundledBin + File.pathSeparator + current);
        }
        // 内嵌终端里不要停在分页器或 Git 的凭据提问上。
        environment.put("PAGER", "cat");
        environment.put("GIT_PAGER", "cat");
        environment.put("GIT_TERMINAL_PROMPT", "0");
    }

    private void requireSession(String id) {
        SessionLookup.require(sessions, id);
    }

    private static CommandTaskManager.Task requireTask(CommandTaskManager.Task task) {
        return Checks.isNotNull(task, () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "没有该命令任务，或它不属于当前会话"));
    }

    public record Tasks(List<CommandTaskManager.Task> tasks) {
    }

    public record RunRequest(String command, String workdir, Integer timeoutSeconds) {
    }
}
