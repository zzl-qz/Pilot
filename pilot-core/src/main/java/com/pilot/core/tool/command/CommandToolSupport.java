package com.pilot.core.tool.command;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.WireEnum;
import com.pilot.core.verify.VerifyCoordinator;

import lombok.Getter;

/**
 * 托管命令任务渲染、验证摘要与日志提取工具：
 * 进程状态以任务记录为准，测试输出只能否决冲突的通过记录，不能把失败进程改判成功
 */
final class CommandToolSupport {

    static final Pattern SECRET_KEY = Pattern.compile("(?i)(key|token|secret|password|credential|passwd)"); // 敏感环境变量键名模式
    static final String GENERIC_REROUTE_HINT = "请改用替代参数或工作区内路径，切勿原样重试。"; // 通用沙箱换路提示
    static final String FRONTEND_CACHE_REROUTE_HINT =
        "沙箱禁止写入外部缓存软链；请改用 --incremental false（如 ./node_modules/.bin/tsc --noEmit --incremental false）或将缓存/临时目录指向工作区内，不要重复原命令。";
    static final String NESTED_SANDBOX_HINT = ToolResults.NESTED_SANDBOX_HINT_PREFIX
        + " [SANDBOX_DENIED] resource=sandbox-apply" + "（当前命令已在系统沙箱内运行，macOS Seatbelt / Linux bwrap 禁止在沙箱内再次创建子沙箱），"
        + "这属于外层沙箱环境限制而非业务代码缺陷。请优先运行与本次改动直接相关的定向单测并明确区分环境限制，不要反复排查无关的沙箱隔离测试。\n提示：" + GENERIC_REROUTE_HINT;
    static final String SANDBOX_DENIED_TAG = "[SANDBOX_DENIED]"; // 结构化沙箱拒绝前缀标记
    static final int SANDBOX_LOG_TAIL_CHARS = 8_000; // 沙箱诊断扫描的日志尾部字符上限

    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Pattern STATUS = Pattern.compile("(?m)^状态: ([A-Z_]+)$");
    private static final int CHECK_COMMAND_MAX_CHARS = 240; // 命令摘要保留上限，超长时保留首尾避免裁掉验证目标
    private static final int CHECK_COMMAND_HEAD_CHARS = 150;
    private static final int CHECK_COMMAND_TAIL_CHARS = 70;
    private static final int FAILURE_LOG_TAIL_CHARS = 4_000; // 失败任务直接回显的尾部字符数

    /**
     * 结构化 OS 沙箱拒绝分类结果（同包与测试共享契约）
     */
    record SandboxDenial(String resource, String summary, String nextStep, boolean allowUnsandboxedRetry,
        String rerouteHint) {

        SandboxDenial(String resource, String summary, String nextStep, boolean allowUnsandboxedRetry) {
            this(resource, summary, nextStep, allowUnsandboxedRetry, GENERIC_REROUTE_HINT);
        }

        String formatBlock() {
            return SANDBOX_DENIED_TAG + " resource=" + resource + "\n原因: " + summary + "\n建议: " + nextStep + "\n提示："
                + rerouteHint;
        }
    }

    /**
     * 读取到的任务日志尾部切片
     */
    @Getter
    static class LogTail {

        private final long offset; // 尾部片段起始偏移
        private final String text; // 尾部日志内容

        LogTail(long offset, String text) {
            this.offset = offset;
            this.text = text;
        }
    }

    private CommandToolSupport() {
    }

    static boolean running(CommandTaskManager.Task task) {
        return task != null && CommandTaskStatus.active(task.status());
    }

    static String render(CommandTaskManager.Task task) {
        return render(task, true);
    }

    // 渲染托管任务的完整状态卡片（供 command_status 与后台/失败任务回显）
    static String render(CommandTaskManager.Task task, boolean reportFailure) {
        if (task == null) {
            return "ERROR: 当前会话没有该命令任务";
        }

        // 非运行中且非正常完成时，按需在首行打上 ERROR 前缀，方便上层一眼识别失败
        StringBuilder result = new StringBuilder();
        if (reportFailure && !running(task) && !CommandTaskStatus.COMPLETED.is(task.status())) {
            result.append("ERROR: 命令未成功完成（").append(task.status()).append("）\n");
        }

        // 按固定键值格式输出任务元信息（checkSummary 会正则解析“任务ID/状态”这两行，格式不要随意改）
        result.append("任务ID: ").append(task.taskId()).append('\n').append("状态: ").append(task.status()).append('\n')
            .append("命令: ").append(task.command()).append('\n').append("工作目录: ").append(task.workdir()).append('\n')
            .append("后台运行: ").append(task.background()).append('\n').append("超时秒数: ").append(task.timeoutSeconds())
            .append('\n');
        if (task.pid() != null) {
            result.append("PID: ").append(task.pid()).append('\n');
        }
        if (!running(task) && task.exitCode() != null) {
            result.append("退出码: ").append(task.exitCode()).append('\n');
        }
        if (task.reason() != null && !task.reason().isBlank()) {
            result.append("原因: ").append(task.reason()).append('\n');
        }
        return result.append("日志: command_logs(taskId=\"").append(task.taskId()).append("\", offset=0)").toString();
    }

    /**
     * 前台成功结束（exit 0）命令的紧凑头部：保留验证解析所需的任务 ID、状态与退出码
     */
    static String renderCompletedForeground(CommandTaskManager.Task task, boolean outputCompleteInline) {
        if (task == null) {
            return "ERROR: 当前会话没有该命令任务";
        }
        String base = "任务ID: " + task.taskId() + "\n状态: " + task.status() + "\n退出码: " + task.exitCode();
        return outputCompleteInline ? base : base + "\n日志: command_logs(taskId=\"" + task.taskId() + "\", offset=0)";
    }

    /**
     * 基于托管任务终态与测试日志生成收尾验证摘要
     */
    static String checkSummary(CommandTaskManager manager, String sessionId, String result, Path root) {
        if (result == null) {
            return null;
        }
        Matcher id = TASK_ID.matcher(result);
        Matcher status = STATUS.matcher(result);
        if (!id.find() || !status.find()) {
            return null;
        }
        // 查询与渲染之间即使进程刚好结束，返回文本里的 RUNNING 也不算验证已完成
        if (CommandTaskStatus.active(status.group(1))) {
            return null;
        }
        CommandTaskManager.Task task = manager.get(sessionId, id.group(1));
        if (task == null || running(task) || task.exitCode() == null || !task.status().equals(status.group(1))) {
            return null;
        }
        Path workdir = Path.of(task.workdir());
        String command = VerificationCheck.scopedCommand(root, workdir, summarizeCommand(task.command()));
        if (ToolResults.isChangeTrackingIncomplete(result)) {
            return command + " → CHANGE_TRACKING_INCOMPLETE";
        }
        if (!WireEnum.in(task.status(), CommandTaskStatus.COMPLETED, CommandTaskStatus.FAILED)) {
            // 超时或取消不是成功验证，即使恰好捕获到退出码 0 也不能满足收尾门
            return command + " → " + task.status() + "（进程退出码 " + task.exitCode() + "）";
        }
        if (task.exitCode() == 0
            && VerificationCheck.classifyCommand(task.command(), workdir) == VerificationCheck.Kind.TEST) {
            LogTail tail = readLogTail(manager, task, null, SANDBOX_LOG_TAIL_CHARS);
            return VerifyCoordinator.testCheck(command, 0, tail == null ? result : tail.getText(),
                manager.testReport(sessionId, task.taskId()), workdir, task.command());
        }
        return command + " → exit " + task.exitCode();
    }

    /**
     * 保留完整可执行名与尾部目标（如 mvnw -pl ... -Dtest=... test），避免硬截断裁掉末尾验证目标
     */
    static String summarizeCommand(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String single = raw.replaceAll("\\s+", " ").strip();
        if (single.length() <= CHECK_COMMAND_MAX_CHARS) {
            return single;
        }
        String head = single.substring(0, CHECK_COMMAND_HEAD_CHARS).stripTrailing();
        int tailStart = Math.max(CHECK_COMMAND_HEAD_CHARS, single.length() - CHECK_COMMAND_TAIL_CHARS);
        int boundary = single.indexOf(' ', tailStart);
        String tail = (boundary > 0 && boundary + 1 < single.length() ? single.substring(boundary + 1)
            : single.substring(tailStart)).stripLeading();
        String view = head + " … [" + Sha256.hex(VerificationCheck.commandKey(single)).substring(0, 16) + "] " + tail;
        // 截断若改变了命令分类，宁可放弃复用也不得把跳过测试的命令误判为通过证据
        if (VerificationCheck.classifyCommand(raw) != VerificationCheck.classifyCommand(view)) {
            return "命令摘要 [" + Sha256.hex(single).substring(0, 16) + "]";
        }
        return view;
    }

    /**
     * 收集敏感环境变量值（按长度降序去重），供流式与同步输出脱敏共享
     */
    static List<String> secretEnvValues(Map<String, String> env, int minLength) {
        if (env == null || env.isEmpty()) {
            return List.of();
        }
        return env.entrySet().stream().filter(entry -> SECRET_KEY.matcher(entry.getKey()).find())
            .map(Map.Entry::getValue).filter(value -> value != null && value.length() >= minLength).distinct()
            .sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    /**
     * 后台命令非正常结束时附带尾部输出，便于在 command_status 中直接定位失败原因
     */
    static String failureLogTail(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        LogTail tail = failedTaskTail(tasks, task, ownerSessionId, FAILURE_LOG_TAIL_CHARS);
        if (tail == null) {
            return "";
        }
        String text = tail.getText().replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isEmpty()) {
            return "";
        }
        String prefix = tail.getOffset() > 0L ? "…（已省略前 " + tail.getOffset() + " 字符，完整日志见上方 command_logs）\n" : "";
        return "\n输出:\n" + prefix + text;
    }

    // 仅当任务已经非正常结束时读取尾部日志，运行中或正常完成的任务直接返回 null
    static LogTail failedTaskTail(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId,
        int tailChars) {
        if (tasks == null || task == null || running(task) || CommandTaskStatus.COMPLETED.is(task.status())) {
            return null;
        }
        return readLogTail(tasks, task, ownerSessionId, tailChars);
    }

    // 读取任务日志末尾最多 tailChars 字符（多留 200 字符缓冲避免截在多字节或边界处）
    static LogTail readLogTail(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId,
        int tailChars) {
        String session = ownerSessionId == null ? task.sessionId() : ownerSessionId;
        long total = tasks.logLength(session, task.taskId());
        if (total <= 0L) {
            return null;
        }
        long offset = Math.max(0L, total - tailChars);
        CommandTaskManager.LogChunk chunk = tasks.logs(session, task.taskId(), offset, tailChars + 200);
        return chunk == null ? null : new LogTail(offset, chunk.text());
    }

    static String nestedSandboxHint(String output, Integer exitCode) {
        return CommandToolSupportSandbox.nestedSandboxHint(output, exitCode);
    }

    static String nestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        return CommandToolSupportSandbox.nestedSandboxHint(tasks, task, null);
    }

    static String nestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        return CommandToolSupportSandbox.nestedSandboxHint(tasks, task, ownerSessionId);
    }

    static String liveNestedSandboxHint(CommandTaskManager tasks, CommandTaskManager.Task task, String ownerSessionId) {
        return CommandToolSupportSandbox.liveNestedSandboxHint(tasks, task, ownerSessionId);
    }

    static String nestedSandboxHintFromTestReports(Path workdir, Instant startedAt) {
        return CommandToolSupportSandbox.nestedSandboxHintFromTestReports(workdir, startedAt);
    }

    static SandboxDenial classifySandboxDenial(String output, Integer exitCode, Path workspace) {
        return CommandToolSupportSandbox.classifySandboxDenial(null, output, exitCode, workspace);
    }

    static SandboxDenial classifySandboxDenial(String command, String output, Integer exitCode, Path workspace) {
        return CommandToolSupportSandbox.classifySandboxDenial(command, output, exitCode, workspace);
    }

    static String sandboxEscalationHint(String output, Integer exitCode) {
        return CommandToolSupportSandbox.sandboxEscalationHint(null, output, exitCode, null);
    }

    static String sandboxEscalationHint(String output, Integer exitCode, Path workspace) {
        return CommandToolSupportSandbox.sandboxEscalationHint(null, output, exitCode, workspace);
    }

    static String sandboxEscalationHint(String command, String output, Integer exitCode, Path workspace) {
        return CommandToolSupportSandbox.sandboxEscalationHint(command, output, exitCode, workspace);
    }

    static String sandboxEscalationHint(CommandTaskManager tasks, CommandTaskManager.Task task, Path workspace) {
        return CommandToolSupportSandbox.sandboxEscalationHint(tasks, task, workspace);
    }

    static String unsandboxedDockerUnavailableHint(String output, Integer exitCode) {
        return CommandToolSupportSandbox.unsandboxedDockerUnavailableHint(output, exitCode);
    }

    static String unsandboxedDockerUnavailableHint(CommandTaskManager tasks, CommandTaskManager.Task task) {
        return CommandToolSupportSandbox.unsandboxedDockerUnavailableHint(tasks, task);
    }
}
