package com.pilot.core.loop;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;

/**
 * 工具结果元数据追踪器：从工具消息中确定性提取归档证据、命令验证状态与过时标记、
 * 后台活跃命令、环境沙箱限制及本地失败诊断，死路记录与自愈委托给 {@link ContextPinsDeadEnds}
 */
final class ContextPinsToolTracker {

    private static final String VERIFICATION_UNTRACKED_NOTE = "这次不把结果算作验证"; // 未追踪变更命令标记
    private static final int MAX_VERIFICATION_CHECK_CHARS = 180; // 单条验证记录最大长度

    private static final Pattern EXIT_CODE_LINE = Pattern.compile("(?m)^退出码:\\s*(-?\\d+)\\s*$");
    private static final Pattern WORKDIR_LINE = Pattern.compile("(?m)^工作目录:\\h*([^\\r\\n]+)$");
    private static final Pattern TASK_ID_LINE = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Pattern STATUS_LINE = Pattern.compile("(?m)^状态:\\s*([A-Z_]+)\\s*$");
    private static final Pattern VERIFICATION_ENTRY =
        Pattern.compile("^(?:STALE_)?(PASS|FAIL|INCOMPLETE)\\s+\\[([A-Z_]+)]\\s+(.+)\\s+→\\s+(.+)$");

    private ContextPinsToolTracker() {
    }

    // 单条工具结果总入口：依次抽取归档引用、嵌套沙箱限制、技能激活，再按命令/非命令分流
    static void processToolResult(Message message, String text, ContextPinsState state,
        Function<String, Tool> lookup) {
        // 先不管调用成没成功，把归档引用和嵌套沙箱限制先捞出来
        addReference(text, state.getReferences());
        boolean nestedSandbox = ToolResults.isNestedSandboxFailure(text);
        if (nestedSandbox) {
            addEnvironmentConstraint(text, state.getEnvConstraints());
        }

        // use_skill 成功执行时把技能名钉进活跃列表
        ToolCall call = state.getCallsById().get(message.toolCallId());
        if (call != null && ToolNames.USE_SKILL.equals(call.name()) && call.args() != null
            && call.args().get("name") instanceof String skillName && !skillName.isBlank()
            && !ToolResults.isError(text) && !ToolResults.isSkipped(text)) {
            ContextPinsState.addBoundedSet(skillName.strip(), state.getSkills(), ContextPinsState.MAX_ACTIVE_SKILLS);
        }

        // 找不到对应调用或本次被跳过就结束，其余按命令工具和文件/普通工具分别追踪
        if (call == null || ToolResults.isSkipped(text)) {
            return;
        }
        if (commandTool(call.name())) {
            processCommandToolResult(call, text, nestedSandbox, state);
            return;
        }
        processNonCommandToolResult(call, text, state, lookup);
    }

    // 判断是否为 run_command / command_status / stop_command 三类命令工具
    static boolean commandTool(String name) {
        return ToolNames.RUN_COMMAND.equals(name) || ToolNames.COMMAND_STATUS.equals(name)
            || ToolNames.STOP_COMMAND.equals(name);
    }

    /** 只按命令头判定执行失败，输出区只提供诊断文本，不参与状态判定 */
    static String localToolFailure(String tool, String text) {
        if (ToolResults.isError(text)) {
            return text;
        }
        if (!commandTool(tool) || ToolResults.isSkipped(text)) {
            return "";
        }

        // 从受保护的命令头解析退出码和状态：运行中或退出码为 0 的已完成命令都不算失败
        String normalized = ToolOutputPresenter.normalizeLineEndings(text);
        String header = commandHeader(normalized);
        Integer exit = extractExitCode(header);
        String status = extractStatus(header);
        if (CommandTaskStatus.active(status)
            || ((exit == null || exit == 0) && (status == null || "COMPLETED".equals(status)))) {
            return "";
        }

        // 从输出正文里挑第一条有价值的报错诊断行拼在失败原因后面，跳过归档头和占位小标题
        String reason = exit == null || exit == 0 ? status : "exit " + exit;
        String body = normalized.substring(header.length()).stripLeading();
        int firstNewline = body.indexOf('\n');
        String contentBody = firstNewline >= 0 ? body.substring(firstNewline + 1) : "";
        String detail = ToolOutputPresenter.firstDiagnosticLine(contentBody);
        if (!detail.isEmpty()) return reason + " · " + detail;
        detail = contentBody.lines().map(String::strip)
            .filter(line -> !line.isBlank() && !line.startsWith("[工具输出存档 ")
                && !line.equals("[关键摘要/错误行]") && !line.equals("[输出开头]"))
            .findFirst().orElse("");
        return detail.isEmpty() ? reason : reason + " · " + detail;
    }

    /** 清理工具正文前先沿用正式验证器判读测试报告，后续仅继承报告对零退出码的否决 */
    static String testVeto(String header, String text) {
        if (header.endsWith(ContextPins.TEST_VETO_PREFIX + "TEST_REPORT_FAILED")) {
            return "TEST_REPORT_FAILED";
        }
        if (header.endsWith(ContextPins.TEST_VETO_PREFIX + "NO_TESTS")) {
            return "NO_TESTS";
        }
        String check = VerifyCoordinator.testCheck("", 0, text);
        if (VerificationCheck.isFailing(check)) {
            return "TEST_REPORT_FAILED";
        }
        return check.contains(" → NO_TESTS（") ? "NO_TESTS" : "";
    }

    /** 安全截取命令结果头部（位于 输出: 或 输出（ 之前），防止标准输出伪造退出码或命令头 */
    static String commandHeader(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = ToolOutputPresenter.normalizeLineEndings(text);
        int plainOutput = normalized.indexOf("\n输出:\n");
        int compactOutput = normalized.indexOf("\n输出（");
        int cut = plainOutput >= 0 && compactOutput >= 0 ? Math.min(plainOutput, compactOutput)
            : Math.max(plainOutput, compactOutput);
        return cut >= 0 ? normalized.substring(0, cut) : normalized;
    }

    // 继承旧交接元数据里的验证检查项，按规范命令键归并防同命令重复占位
    static void inheritVerificationCheck(String raw, LinkedHashMap<String, String> checks) {
        String clean = Texts.oneLine(raw, MAX_VERIFICATION_CHECK_CHARS);
        if (clean.isEmpty()) {
            return;
        }
        Matcher matcher = VERIFICATION_ENTRY.matcher(clean);
        String key = VerificationCheck.commandKey(matcher.matches() ? matcher.group(3) : clean);
        if (!key.isEmpty()) {
            checks.putLast(key, clean);
        }
    }

    // 汇总多条检查记录得出整体状态：任一实时 FAIL 立即判 failed，其次 incomplete，有 PASS 才判 verified，全是旧记录则 stale
    static String verificationStatus(Collection<String> checks) {
        boolean anyPass = false;
        boolean incomplete = false;

        // 优先级：FAIL > INCOMPLETE > PASS > STALE（过期记录不直接抬高成 verified）
        for (String check : checks) {
            if (check.startsWith("FAIL ")) {
                return "failed";
            }
            if (check.startsWith("PASS ")) {
                anyPass = true;
            }
            if (check.startsWith("INCOMPLETE ")) {
                incomplete = true;
            }
        }
        if (incomplete) {
            return "incomplete";
        }
        return anyPass ? "verified" : "stale";
    }

    // 处理命令类工具回执：维护后台任务表、记录合格验证命令结果，以及更新/自愈命令死路
    private static void processCommandToolResult(ToolCall call, String text, boolean nestedSandbox,
        ContextPinsState state) {
        // 优先记命令结果里实际执行的内容，没回显时再找这次调用的参数
        String header = commandHeader(text);
        String rawCmd = extractRawCommandLine(header);
        if (rawCmd.isEmpty() && ToolNames.RUN_COMMAND.equals(call.name()) && call.args() != null
            && call.args().get("command") instanceof String argCmd) {
            rawCmd = ContextPinsState.singleLine(argCmd);
        }
        String status = extractStatus(header);

        // 后台命令还在跑时只更新任务记录，停止命令自身的返回也不能当成原命令的结果
        updatePendingCommand(TASK_ID_LINE.matcher(header), status, rawCmd, state);
        if (CommandTaskStatus.active(status) || ToolNames.STOP_COMMAND.equals(call.name())) {
            return;
        }
        Integer exitCode = extractExitCode(header);
        if (ToolResults.isDenied(text)) {
            if (!nestedSandbox) {
                String target = rawCmd.isEmpty() ? ToolCallPaths.describe(call) : rawCmd;
                ContextPinsDeadEnds.addDeadEnd(state.getDeadEnds(), "denied", target,
                    ContextPinsDeadEnds.briefReason(text));
            }
            return;
        }

        // 先对未截断完整命令分类，防止长定向测试命令末尾的 test/verify 被切掉后误判为 OTHER
        VerificationCheck.Kind kind = VerificationCheck.classifyCommand(rawCmd);
        Matcher directory = WORKDIR_LINE.matcher(header);
        String workdir = directory.find() ? directory.group(1).strip()
            : call.args() != null && call.args().get("workdir") instanceof String dir ? dir.strip() : "";
        String scoped = workdir.isBlank() || ".".equals(workdir) ? rawCmd : rawCmd + " [workdir=" + workdir + "]";

        // 工作目录不同就算两次检查。命令太长时保留短摘要，区分只在末尾不同的命令
        String displayCmd = ContextPinsState.summarizeCommand(scoped, ContextPinsState.MAX_COMMAND_CHARS);
        if (!displayCmd.equals(scoped)) {
            displayCmd += " #" + Sha256.hex(VerificationCheck.commandKey(scoped)).substring(0, 16);
        }
        String cmdKey = VerificationCheck.commandKey(displayCmd);

        // 退出码是 0 还不够，文件变更追踪不完整时也不能把这次检查记成通过
        boolean untrackedVerify = text.contains(VERIFICATION_UNTRACKED_NOTE);
        boolean failed = ToolResults.isError(text) || ToolResults.isChangeTrackingIncomplete(text) || nestedSandbox
            || untrackedVerify || (exitCode != null && exitCode != 0)
            || (status != null && !"COMPLETED".equals(status));
        boolean passed = !failed && exitCode != null && exitCode == 0;
        if (kind.qualifies() && !cmdKey.isEmpty() && (passed || failed)) {
            recordVerificationCheck(kind, displayCmd, cmdKey, header, text, exitCode, status, passed, untrackedVerify,
                state);
        }

        // 同一条命令后来跑通了，就别再把之前的失败当成还没解决的问题
        if (passed && !rawCmd.isEmpty()) {
            ContextPinsDeadEnds.healCommandDeadEnds(state, rawCmd);
            return;
        }
        if (nestedSandbox || !failed) {
            return;
        }
        ContextPinsDeadEnds.recordCommandFailure(call, rawCmd, text, header, exitCode, kind.qualifies(), state);
    }

    // 同步活跃后台命令表：仍在跑的记下来，已结束或失败的删掉
    private static void updatePendingCommand(Matcher task, String status, String rawCmd, ContextPinsState state) {
        if (!task.find() || status == null) return;
        if (CommandTaskStatus.active(status)) {
            String displayCmd = ContextPinsState.summarizeCommand(rawCmd, ContextPinsState.MAX_COMMAND_CHARS);
            state.getPendingCommands().putLast(task.group(1), (status + " " + displayCmd).strip());
            return;
        }
        state.getPendingCommands().remove(task.group(1));
    }

    // 写入单条验证检查结果：测试命令退出码 0 时还要过一遍测试报告否决检查，且 INCOMPLETE 不覆盖已有 FAIL
    private static void recordVerificationCheck(VerificationCheck.Kind kind, String displayCmd, String cmdKey,
        String header, String text, Integer exitCode, String status, boolean passed, boolean untrackedVerify,
        ContextPinsState state) {
        // 先算基础结论，测试类命令通过时再叠加测试报告否决（如跑了 0 个用例或报告里实际有挂）
        String outcome = verificationOutcome(text, exitCode, status, passed, untrackedVerify);
        String result = passed ? "PASS" : "FAIL";
        String veto = passed && kind == VerificationCheck.Kind.TEST ? testVeto(header, text) : "";
        if (!veto.isEmpty()) {
            outcome = veto;
            result = "NO_TESTS".equals(veto) ? "INCOMPLETE" : "FAIL";
        }

        // 失败条目顺手挂上归档定位符方便复查；如果之前已经是 FAIL，不让模糊的 INCOMPLETE 把它洗掉
        String entry = appendArchiveLocator(result + " [" + kind.name() + "] " + displayCmd + " → " + outcome, text,
            result);
        String previous = state.getVerificationChecks().get(cmdKey);
        if (!"INCOMPLETE".equals(result) || previous == null || !previous.startsWith("FAIL ")) {
            state.getVerificationChecks().putLast(cmdKey, Texts.oneLine(entry, MAX_VERIFICATION_CHECK_CHARS));
        }
    }

    // 给未通过的验证记录附上短归档定位号（长度够放才加，不把命令正文挤没）
    private static String appendArchiveLocator(String entry, String text, String result) {
        if ("PASS".equals(result)) return entry;
        String ref = ToolOutputArchiveReference.trailingReference(text);
        if (ref == null) return entry;
        int end = ref.indexOf('；');
        String locator = ref.substring("[工具输出存档 ".length(), end < 0 ? ref.length() - 1 : end);
        return entry.length() + locator.length() + 3 <= MAX_VERIFICATION_CHECK_CHARS
            ? entry + " [" + locator + "]" : entry;
    }

    // 处理非命令工具回执：被拒/报错记死路，成功时自愈对应路径并把修改可验证代码前的旧验证标为过期
    private static void processNonCommandToolResult(ToolCall call, String text, ContextPinsState state,
        Function<String, Tool> lookup) {
        // 权限拒绝或工具报错直接入死路黑名单，空返回忽略
        if (ToolResults.isDenied(text)) {
            ContextPinsDeadEnds.addDeadEnd(state.getDeadEnds(), "denied", ToolCallPaths.describe(call),
                ContextPinsDeadEnds.briefReason(text));
            return;
        }
        if (ToolResults.isError(text)) {
            ContextPinsDeadEnds.recordNonCommandError(call, text, state);
            return;
        }
        if (text.isBlank()) {
            return;
        }

        // 工具跑通后自愈不可用标记，再分别处理只读路径自愈与写入路径记账
        ContextPinsDeadEnds.healUnavailableTool(state, call.name());
        Set<String> read = new LinkedHashSet<>();
        Set<String> written = new LinkedHashSet<>();
        ToolCallPaths.collectTouched(call, read, written, lookup);
        for (String path : read) {
            ContextPinsDeadEnds.healReadPathDeadEnds(state, path);
        }
        for (String path : written) {
            state.getModifiedFiles().addLast(path);
            ContextPinsDeadEnds.healWritePathDeadEnds(state, path);
        }

        // 只要动了可验证源码，之前的所有验证记录全部打上 STALE_ 过期戳，同时清掉旧的失败截断标记
        if (!written.isEmpty() && VerificationCheck.touchesVerifiableCode(written)) {
            markVerificationStale(state.getVerificationChecks());
            state.getTruncatedFields().remove("verification_state.failures");
        }
    }

    // 给已有验证条目统一加 STALE_ 前缀（已有前缀的不重复叠写）
    private static void markVerificationStale(LinkedHashMap<String, String> checks) {
        for (Map.Entry<String, String> entry : checks.entrySet()) {
            String value = entry.getValue();
            if (!value.startsWith("STALE_")) {
                entry.setValue("STALE_" + value);
            }
        }
    }

    // 把命令退出状态翻译成紧凑可读的验证结果短语（变更追踪不全、嵌套沙箱、非终态、退出码等）
    private static String verificationOutcome(String text, Integer exitCode, String status, boolean passed,
        boolean untrackedVerify) {
        if (passed) {
            return "exit 0";
        }
        // 按明确性从高到低归因：先标特殊的框架/环境拦截，再报异常任务状态或退出码
        if (ToolResults.isChangeTrackingIncomplete(text) || untrackedVerify) {
            return "CHANGE_TRACKING_INCOMPLETE";
        }
        if (ToolResults.isNestedSandboxFailure(text)) {
            return "NESTED_SANDBOX";
        }
        if (status != null && !"COMPLETED".equals(status) && !"FAILED".equals(status)) {
            return status;
        }
        if (exitCode != null) {
            return "exit " + exitCode;
        }
        return "ERROR";
    }

    // 提取工具输出末尾的归档定位符并压入滑动集合
    private static void addReference(String text, LinkedHashSet<String> references) {
        String ref = ToolOutputArchiveReference.trailingReference(text);
        if (ref != null) {
            ContextPinsState.addSlidingSet(references, ref, ContextPinsState.MAX_EVIDENCE_REFS);
        }
    }

    // 遇到嵌套 OS 沙箱报错时写一条环境限制提醒，防止压缩后再次尝试同类子沙箱命令
    private static void addEnvironmentConstraint(String text, LinkedHashSet<String> constraints) {
        String command = ContextPinsState.summarizeCommand(extractRawCommandLine(commandHeader(text)),
            ContextPinsState.MAX_COMMAND_CHARS);
        String entry = command.isEmpty()
            ? "外层 OS 沙箱禁止嵌套子沙箱（Electron/Chromium/bwrap/sandbox-exec），请勿重复运行同类受限命令"
            : "外层 OS 沙箱禁止嵌套子沙箱（已受阻命令：" + command + "），请勿重复运行同类命令";
        ContextPinsState.addBoundedSet(entry, constraints, ContextPinsState.MAX_ENVIRONMENT_CONSTRAINTS);
    }

    // 逐行从命令头里抽出 "命令: ..." 那一行并压成单行
    private static String extractRawCommandLine(String header) {
        // 手动按换行切片扫描，避免整段正则切分或把输出正文里的伪造行算进来
        int start = 0;
        while (start <= header.length()) {
            int end = header.indexOf('\n', start);
            String line = end < 0 ? header.substring(start) : header.substring(start, end);
            if (line.startsWith("命令: ")) {
                return ContextPinsState.singleLine(line.substring("命令: ".length()));
            }
            if (end < 0) {
                break;
            }
            start = end + 1;
        }
        return "";
    }

    // 解析命令头里的整型退出码，缺失或格式异常返回 null
    private static Integer extractExitCode(String header) {
        Matcher matcher = EXIT_CODE_LINE.matcher(header);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    // 解析命令头里的任务状态枚举名
    private static String extractStatus(String header) {
        Matcher matcher = STATUS_LINE.matcher(header);
        return matcher.find() ? matcher.group(1) : null;
    }
}
