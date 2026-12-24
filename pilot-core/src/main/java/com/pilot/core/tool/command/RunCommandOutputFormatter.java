package com.pilot.core.tool.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.message.ToolCall;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.core.workspace.PathValidator;

/**
 * 命令输出格式化、脱敏、截断与失败诊断提示工具：
 * 统一承载同步/托管输出裁剪、沙箱运行器失败检测、缺命令纠偏、重复读文件拦截与收尾验证摘要
 */
final class RunCommandOutputFormatter {

    static final int MAX_SYNC_OUTPUT_BYTES = 1024 * 1024; // 同步执行最大输出捕获字节数（1 MiB）

    private static final boolean WINDOWS = HostOs.isWindows();
    private static final Pattern EXIT_CODE = Pattern.compile("^退出码: (-?\\d+)", Pattern.MULTILINE);
    private static final int SANDBOX_RUNNER_FAILURE = 127; // 沙箱运行器自身失败退出码，与命令业务失败区分
    private static final String SANDBOX_RUNNER_MARKER = "pilot-sandbox:";
    private static final List<String> UNIX_FILE_COMMANDS = List.of("ls", "cat", "head", "tail", "find", "dir");
    private static final List<String> SEARCH_COMMANDS = List.of("rg", "grep");
    private static final Pattern MISSING_EXECUTABLE = Pattern.compile("CreateProcess error=2|Cannot run program");
    private static final Pattern DEV_SERVER_COMMAND = Pattern.compile(
        "(?i)(?:\\b(?:npm|pnpm|yarn|bun)(?:\\.cmd)?\\s+(?:run\\s+)?(?:dev|start|serve|preview)(?:[:_-][a-z0-9_-]+)?\\b"
            + "|\\b(?:vite|next\\s+(?:dev|start)|nuxt\\s+dev|nuxi\\s+dev|astro\\s+dev|webpack-dev-server|nodemon|ts-node-dev)\\b"
            + "|\\b(?:uvicorn|gunicorn|hypercorn|flask\\s+run|manage\\.py\\s+runserver)\\b"
            + "|\\b(?:spring-boot:run|bootrun|quarkus:dev|micronaut:run)\\b"
            + "|\\b(?:rails\\s+(?:server|s)|php\\s+artisan\\s+serve|hugo\\s+server|jekyll\\s+serve)\\b"
            + "|\\bnode\\s+\\S*(?:server|app|index|main)\\.[cm]?[jt]s\\b)");
    private static final String DEV_SERVER_MANAGE_HINT =
        "[服务提示] 检测到常驻开发服务命令仍在运行，建议优先改用 manage_service(action=\"start\", ...) 启动与探活（自动端口防冲突、HTTP/TCP 就绪检查与进程树回收）。";
    private static final int MISSING_COMMAND_ESCALATE_AT = 2; // 连续缺失同类命令达到 2 次后升级要求换工具
    private static final int BACKGROUND_TAIL_CHARS = 2_000; // 后台任务附带的最新尾部字符数
    private static final int MAX_OUTPUT_CHARS = 16_000; // 同步结果与内联日志展示上限
    private static final int HEAD_CHARS = 6_000; // 同步结果截断时保留的头部字符数
    private static final long COMPLETED_INLINE_CHARS = 16_000L; // 托管任务完整内联日志上限
    private static final int COMPLETED_HEAD_CHARS = 5_000; // 托管长输出保留的开头字符数
    private static final int COMPLETED_TAIL_CHARS = 9_000; // 托管长输出保留的结尾字符数
    private static final Set<String> LIVE_PROBES = Set.of("curl", "lsof", "ss", "netstat", "ps", "tasklist"); // 实时状态探针不进只读缓存
    private static final Set<String> FILE_DUMPS =
        Set.of("cat", "nl", "head", "tail", "sed", "bat", "less", "more", "type", "get-content", "gc");

    private RunCommandOutputFormatter() {
    }

    /**
     * 渲染同步执行的命令结果，附带沙箱诊断提示、脱敏截断输出与测试失败摘要
     */
    static String renderSyncResult(String displayCommand, List<String> actual, int exitCode, long latencyMs,
        String output, boolean unsandboxed, Path workspace) {
        // 先拼失败时的沙箱诊断前缀，再输出命令、退出码和耗时等基础元信息
        StringBuilder out = new StringBuilder(syncFailurePrefix(displayCommand, output, exitCode, unsandboxed, workspace));
        out.append("命令: ").append(displayCommand).append('\n').append("退出码: ").append(exitCode).append('\n')
            .append("耗时: ").append(latencyMs).append(" ms\n");
        if (!actual.isEmpty() && !displayCommand.equals(String.join(" ", actual))) {
            out.append("实际执行: ").append(String.join(" ", actual)).append('\n');
        }

        // 输出正文先做密钥脱敏再按 16K 截断；非 0 退出码追加构建/测试高信号失败摘要
        String redacted = redact(output);
        out.append("输出:\n").append(truncate(redacted));
        while (!out.isEmpty() && out.charAt(out.length() - 1) == '\n') {
            out.setLength(out.length() - 1);
        }
        if (exitCode == 0) return out.toString();
        String digest = BuildTestFailureDigest.format(displayCommand, exitCode, redacted);
        if (!digest.isEmpty()) out.append(digest);
        return out.toString();
    }

    // 同步命令失败时，按优先级生成嵌套沙箱/Docker 不可用/出沙箱建议的顶部诊断前缀
    private static String syncFailurePrefix(String displayCommand, String output, int exitCode, boolean unsandboxed,
        Path workspace) {
        if (exitCode == 0) return "";
        String sandboxHint = CommandToolSupport.nestedSandboxHint(output, exitCode);
        if (!sandboxHint.isEmpty()) return sandboxHint + "\n";
        String fallback = unsandboxed
            ? CommandToolSupport.unsandboxedDockerUnavailableHint(output, exitCode)
            : CommandToolSupport.sandboxEscalationHint(displayCommand, output, exitCode, workspace);
        return fallback.isEmpty() ? "" : fallback + "\n";
    }

    /**
     * 已结束托管命令的首次日志视图：<= 16,000 字符原样展示，超出时首尾各取一段保留编译/测试汇总与异常栈
     */
    static String formatCompletedOutput(CommandTaskManager commandTasks, String sessionId, String taskId) {
        // 日志短就直接整段内联返回
        long total = commandTasks.logLength(sessionId, taskId);
        if (total <= COMPLETED_INLINE_CHARS) {
            CommandTaskManager.LogChunk chunk = commandTasks.logs(sessionId, taskId, 0, MAX_OUTPUT_CHARS);
            if (chunk == null) {
                return "";
            }
            return "\n输出:\n" + chunk.text()
                + (chunk.truncated() || !chunk.eof() ? "\n… 后续日志使用 command_logs，offset=" + chunk.nextOffset() : "");
        }

        // 日志过长时各取开头 5K + 结尾 9K，中间给 command_logs 偏移量按需翻阅
        CommandTaskManager.LogChunk head = commandTasks.logs(sessionId, taskId, 0, COMPLETED_HEAD_CHARS);
        long tailOffset = Math.max(COMPLETED_HEAD_CHARS, total - COMPLETED_TAIL_CHARS);
        CommandTaskManager.LogChunk tail = commandTasks.logs(sessionId, taskId, tailOffset, COMPLETED_TAIL_CHARS + 200);
        if (head == null && tail == null) {
            return "";
        }
        String headText = head == null ? "" : head.text().replace("\r\n", "\n").replace('\r', '\n').stripTrailing();
        String tailText = tail == null ? "" : tail.text().replace("\r\n", "\n").replace('\r', '\n').stripLeading();
        long omitted = Math.max(0L, tailOffset - (head == null ? 0L : head.nextOffset()));
        StringBuilder out = new StringBuilder("\n输出（完整日志共 ").append(total).append(" 字符，已展示开头与结尾）:\n");
        out.append("[输出开头]\n").append(headText);
        if (omitted > 0) {
            out.append("\n\n…（中间省略约 ").append(omitted).append(" 字符；如需查看中间日志请用 command_logs，offset=")
                .append(head == null ? COMPLETED_HEAD_CHARS : head.nextOffset()).append("）…\n\n");
        } else {
            out.append('\n');
        }
        out.append("[输出结尾]\n").append(tailText);
        return out.toString();
    }

    // 给转后台运行的命令补上当前尾日志，如果是开发服务命令顺手提醒改用 manage_service
    static String backgroundTailAndDevHint(CommandTaskManager commandTasks, String sessionId, String taskId,
        String displayCommand) {
        StringBuilder out = new StringBuilder();
        CommandTaskManager.LogChunk tail = commandTasks.tail(sessionId, taskId, BACKGROUND_TAIL_CHARS, null);
        if (tail != null && tail.text() != null && !tail.text().isBlank()) {
            out.append("\n当前输出尾部:\n").append(tail.text().stripTrailing());
        }
        if (isDevServerCommand(displayCommand)) {
            out.append('\n').append(DEV_SERVER_MANAGE_HINT);
        }
        return out.toString();
    }

    // 生成前台静默或超时转后台的提示文案，避免模型误以为卡死又重跑一条相同命令
    static String handoff(CommandTaskManager.Task task, ForegroundPace.Release release) {
        String reason = release == ForegroundPace.Release.SILENT
            ? "这条命令已经有一段时间没有新输出，不像测试或构建那种正常变慢。已转到后台，没有杀掉。先用 command_logs 看它停在哪，再用 command_status 确认。不要再启动一条同样的命令。"
            : "前台已经等了 2 分钟，命令还在跑，已转到后台。到设置的时限才会停。用 command_status 看结果，不要再启动一条同样的命令。";
        return reason + "\n" + CommandToolSupport.render(task);
    }

    /**
     * 仅对极快触发的命令/语法/可执行文件错误（exit 2/126/127）提示调用方式问题，不误报普通测试/lint exit 1
     */
    static String quickFailure(CommandTaskManager.Task task) {
        if (task == null || task.exitCode() == null || task.startedAt() == null || task.finishedAt() == null) {
            return "";
        }
        int code = task.exitCode();
        if (code != 2 && code != 126 && code != 127) {
            return "";
        }
        long took = Duration.between(task.startedAt(), task.finishedAt()).toMillis();
        if (took < 0 || took > 1_500L) {
            return "";
        }
        return "这条命令很快就失败了，多半是调用方式不对。先根据下面的错误改命令，不要当成还在运行。\n";
    }

    static boolean isDevServerCommand(String command) {
        return command != null && !command.isBlank() && DEV_SERVER_COMMAND.matcher(command).find();
    }

    /**
     * 识别沙箱运行器自身失败（exit 127 且带 pilot-sandbox: 标记），与命令自身失败区分
     */
    static boolean sandboxRunnerFailed(String text) {
        if (text == null || !text.contains(SANDBOX_RUNNER_MARKER)) {
            return false;
        }
        Matcher matcher = EXIT_CODE.matcher(text);
        Integer code = null;
        while (matcher.find()) {
            code = Integer.parseInt(matcher.group(1));
        }
        return code != null && code == SANDBOX_RUNNER_FAILURE;
    }

    static boolean succeeded(String text) {
        if (text == null || text.startsWith("ERROR:")) {
            return false;
        }
        return text.contains("退出码: 0") || text.contains("状态: COMPLETED");
    }

    static String withTrackingWarning(String text, String warning) {
        if (warning == null || warning.isBlank()) {
            return text;
        }
        return text + "\n\n" + warning;
    }

    /**
     * 端口、进程与网络探针不随工作区文件指纹变化，不能进入只读缓存跳过执行
     */
    static boolean cachesReadOnlyCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        String leaf = CommandPolicy.leaf(command.strip().split("\\s+")[0]);
        return !LIVE_PROBES.contains(leaf);
    }

    /**
     * 整文件已通过 read_file 完整交付且未变化时，阻止再用 cat/type/Get-Content 重复倾倒全文
     */
    static String repeatedLook(PathValidator paths, ReadGuard reads, String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        for (Path file : dumpedFiles(paths, command)) {
            String stamp = reads.observationStamp(file);
            if (!stamp.isEmpty() && reads.isFullyDelivered(file, stamp)) {
                String ranges = ReadGuard.LineRange.formatAll(reads.deliveredRanges(file, stamp));
                return "文件未变化，沿用刚才通过 read_file 读过的 " + paths.display(file) + "（已交付区间：" + ranges
                    + "）。不要再重复倾倒全文；如需查看特定片段请用 read_file 指定行号，或改看别的文件。";
            }
        }
        return null;
    }

    // 生成供 CompletionGate 核验用的命令执行摘要（区分测试通过、退出码、追踪残缺与运行出错）
    static String checkSummary(PathValidator paths, CommandTaskManager commandTasks, String sessionId, ToolCall call,
        String result) {
        if (result == null) {
            return null;
        }
        if (commandTasks != null) {
            return CommandToolSupport.checkSummary(commandTasks, sessionId, result, paths.root());
        }
        String invocation =
            call == null || call.args() == null ? "" : String.valueOf(call.args().getOrDefault("command", ""));
        String command = CommandToolSupport.summarizeCommand(invocation);
        String customDir = call != null && call.args() != null && call.args().get("workdir") instanceof String dir
            && !dir.isBlank() ? dir : null;
        Path directory = customDir == null ? paths.root() : resolveWorkdirOrNull(paths, customDir);
        if (directory == null) return null;
        if (customDir != null) command = VerificationCheck.scopedCommand(paths.root(), directory, command);
        if (ToolResults.isChangeTrackingIncomplete(result)) {
            return command + " → CHANGE_TRACKING_INCOMPLETE";
        }
        Matcher matcher = EXIT_CODE.matcher(result);
        if (matcher.find()) {
            if ("0".equals(matcher.group(1))
                && VerificationCheck.classifyCommand(command, directory) == VerificationCheck.Kind.TEST) {
                return VerifyCoordinator.testCheck(command, 0, result, null, directory, invocation);
            }
            return command + " → exit " + matcher.group(1);
        }
        // 超时与启动失败同样代表验证未通过，需保留在摘要记录中
        if (ToolResults.isError(result)) {
            return command + " → " + Texts.oneLine(result, 80);
        }
        return null;
    }

    static String inspectionList() {
        return String.join("/",
            CommandPolicy.INSPECTION.stream()
                .filter(name -> !DedicatedToolGuard.COVERED_INSPECTION_COMMANDS.contains(name))
                .filter(name -> !WINDOWS || !UNIX_FILE_COMMANDS.contains(name)).sorted().toList());
    }

    static String windowsFileCommandNote() {
        return WINDOWS ? "Windows 上 ls/cat/head/tail/find/dir 没有对应可执行文件，请改用 list_dir / read_file / search_text。"
            + "删除文件不要直接运行 rm；请显式使用 powershell -NoProfile -Command \"Remove-Item -LiteralPath '工作区内路径'\"。" : "";
    }

    static boolean missingFileCommand(String executable, String message) {
        boolean fileCommand = UNIX_FILE_COMMANDS.contains(executable) || SEARCH_COMMANDS.contains(executable)
            || (WINDOWS && "rm".equals(executable));
        return fileCommand && MISSING_EXECUTABLE.matcher(message).find();
    }

    static String launchFailureText(String headline, String executable, int consecutiveFailures) {
        String hint = fileToolHint(executable);
        if (consecutiveFailures >= MISSING_COMMAND_ESCALATE_AT) {
            hint += "\n同类错误已经连续出现两次：不要原样重试，" + fileToolEscalation(executable);
        }
        return headline + "\n" + hint;
    }

    // 识别把内置工具名（如 git_status）错当成 shell 命令执行的情况，给出纠正提示
    static String toolNameCommandHint(List<String> command) {
        if (command == null || command.isEmpty()) {
            return "";
        }
        String executable = RunCommandScriptBuilder.executableName(command.get(0));
        if (executable.startsWith("git_") && executable.length() > 4) {
            String sub = executable.substring(4).replace('_', '-');
            return "提示：" + executable + " 是内置工具名，不是 shell 可执行文件；请直接调用 " + executable + " 工具，或改为运行 `git " + sub + "`。";
        }
        return "";
    }

    static String decode(byte[] bytes) {
        return ProcessSupport.decode(bytes);
    }

    // 替换进程环境变量里疑似密钥的值，再过一遍正则密钥擦除器
    static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        String result = text;
        for (String value : CommandToolSupport.secretEnvValues(System.getenv(), 8)) {
            if (result.contains(value)) {
                result = result.replace(value, "***");
            }
        }
        return SecretScrubber.scrub(result);
    }

    // 超 16K 字符时保留前 6K + 后 10K，避免单条命令把上下文撑爆
    private static String truncate(String text) {
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return text;
        }
        String head = text.substring(0, HEAD_CHARS);
        String tail = text.substring(text.length() - (MAX_OUTPUT_CHARS - HEAD_CHARS));
        return head + "\n… 输出已截断（共 " + text.length() + " 字符）…\n" + tail;
    }

    // 从 cat/head/tail/sed/type 等读文件命令里抽出目标工作区普通文件列表，用来拦截重复倒全文
    private static List<Path> dumpedFiles(PathValidator paths, String command) {
        String[] tokens = command.strip().split("\\s+");
        if (tokens.length == 0 || !FILE_DUMPS.contains(CommandPolicy.leaf(tokens[0]).toLowerCase(Locale.ROOT))) {
            return List.of();
        }
        // 跳过选项开关和含管道/通配符的片段，只把落在工作区内的真实普通文件加入检查清单
        List<Path> found = new ArrayList<>();
        for (int index = 1; index < tokens.length; index++) {
            String token = tokens[index];
            if (token.startsWith("-") || token.contains("|") || token.contains(";") || token.contains("&")
                || token.contains(",") || token.contains("*")) {
                continue;
            }
            String cleaned = token.replace("'", "").replace("\"", "");
            Path file = resolveRegularFileOrNull(paths, cleaned);
            if (file != null) found.add(file);
        }
        return found;
    }

    private static Path resolveWorkdirOrNull(PathValidator paths, String dir) {
        try {
            return paths.resolve(dir);
        } catch (RuntimeException invalidDirectory) {
            return null;
        }
    }

    private static Path resolveRegularFileOrNull(PathValidator paths, String cleaned) {
        try {
            Path file = paths.resolve(cleaned);
            return Files.isRegularFile(file) ? file : null;
        } catch (RuntimeException ignored) {
            // 非工作区路径留给后续命令自身执行处理
            return null;
        }
    }

    private static String fileToolHint(String executable) {
        if (SEARCH_COMMANDS.contains(executable)) {
            return "当前环境找不到 " + executable + "，搜内容改用 search_text，找文件用 glob_files，不要再重试这个名字。";
        }
        if (WINDOWS && "rm".equals(executable)) {
            return "Windows 上 rm 不是可执行文件；如确需删除工作区内文件，请显式调用 PowerShell Remove-Item -LiteralPath，"
                + "并只传入已确认的目标路径，不要原样重试 rm。";
        }
        if (WINDOWS) {
            return "Windows 上 ls/cat/head/tail/find/dir 没有对应可执行文件，请改用 list_dir / read_file / search_text，"
                + "不要再把它们当成可用命令。";
        }
        return "当前环境找不到 " + executable + "，请改用 list_dir / read_file / search_text，比依赖系统命令更可靠。";
    }

    private static String fileToolEscalation(String executable) {
        if (WINDOWS && "rm".equals(executable)) {
            return "不要原样重试；用 PowerShell Remove-Item -LiteralPath，并先确认目标路径在工作区内。";
        }
        if (SEARCH_COMMANDS.contains(executable) || !WINDOWS) {
            return "不再依赖系统命令，直接用 list_dir / read_file / search_text 完成任务。";
        }
        return "换文件工具或 PowerShell 等价命令（Get-ChildItem、Get-Content、Select-String）。";
    }
}
