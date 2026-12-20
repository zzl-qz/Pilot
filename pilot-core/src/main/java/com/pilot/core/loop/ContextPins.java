package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.command.CommandTaskStatus;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 压缩元数据由程序维护；用户原文、硬约束、死路黑名单、改动与验证状态及证据引用不交给摘要模型重写。 */
final class ContextPins {
    private static final ObjectMapper JSON = Jsons.mapper();
    private static final String MARKER = "\n<pilot_context_metadata>";
    private static final String END = "</pilot_context_metadata>";
    static final String MANUAL_HANDOFF_PREFIX = "[自此处起上下文交接摘要]";
    private static final String HANDOFF_PREFIX = "[上下文交接摘要";
    private static final String DROPPED_PREFIX = "[更早的 ";
    private static final String REPOSITORY_SNAPSHOT_PREFIX = "## 仓库现状";
    private static final String MODIFIED_FILES_START = "<modified_files>";
    private static final String MODIFIED_FILES_END = "</modified_files>";
    private static final String TRUNCATED_GOAL_MARK = "\n…（超长目标已截断）\n";
    private static final String SHAVED_SUMMARY_MARK = "\n[中间已截断以留出上下文]\n";
    private static final String VERIFICATION_UNTRACKED_NOTE = "这次不把结果算作验证";
    static final String TEST_VETO_PREFIX = "\n测试报告: ";
    /** 字段内截断的头部占比：首尾都留，任务名和验收条件才都在。 */
    private static final int GOAL_HEAD_PERCENT = 65;
    private static final int MAX_EVIDENCE_REFS = 24;
    private static final int MAX_USER_CONSTRAINTS = 8;
    private static final int PINNED_HEAD_CONSTRAINTS = 2;
    private static final int MAX_USER_CONSTRAINT_CHARS = 160;
    private static final int MAX_MODIFIED_FILES = 40;
    private static final int MAX_VERIFICATION_CHECKS = 6;
    private static final int MAX_PENDING_COMMANDS = 8;
    private static final int MAX_VERIFICATION_CHECK_CHARS = 180;
    private static final int MAX_ENVIRONMENT_CONSTRAINTS = 8;
    private static final int MAX_DEAD_ENDS = 8;
    private static final int MAX_DEAD_END_TARGET_CHARS = 72;
    private static final int MAX_DEAD_END_CHARS = 140;
    private static final int MAX_ACTIVE_SKILLS = 16;
    private static final int MAX_COMMAND_CHARS = 120;
    private static final int COMMAND_HEAD_CHARS = 74;
    private static final int COMMAND_TAIL_CHARS = 42;
    private static final int MIN_CONSTRAINT_CHARS = 4;
    private static final int REPEATED_FAILURE_THRESHOLD = 2;

    private static final Pattern EXIT_CODE_LINE = Pattern.compile("(?m)^退出码:\\s*(-?\\d+)\\s*$");
    private static final Pattern WORKDIR_LINE = Pattern.compile("(?m)^工作目录:\\h*([^\\r\\n]+)$");
    private static final Pattern TASK_ID_LINE = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Pattern STATUS_LINE = Pattern.compile("(?m)^状态:\\s*([A-Z_]+)\\s*$");
    private static final Pattern LIST_PREFIX = Pattern.compile("^(?:[-*•]\\s+|\\d+[.)、]\\s+|[a-zA-Z]\\)\\s+)");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("(?<=[。！？；])\\s*|(?<=[.!?])\\s+");
    private static final Pattern TRAILING_DELIM = Pattern.compile("[。！；]+$");
    private static final Pattern PROHIBITION =
        Pattern.compile("(?<!要)不要|(?:^|[，,、：:\\s；])别(?:再|改|动|删|碰|加|用|破坏|修改|覆盖|提交|引入|新增|重构|升级|降级|去|把|让)|"
            + "不得|禁止|严禁|切勿|千万别|绝不(?:要|能|允许)|不允许|本轮只读|只读不改|"
            + "(?:^|[，,：:])\\s*(?:请|先|暂时|这次)?(?:取消|撤回|不再(?:做|实现|添加|需要|支持))|"
            + "(?i)\\b(?:do\\s+not|don't|must\\s+not|mustn't|never|forbid(?:den)?|prohibit(?:ed)?|read[- ]only|"
            + "avoid\\s+(?:modifying|changing|editing|touching|deleting|breaking|adding))\\b|^(?:please\\s+)?cancel\\b");
    private static final Pattern REQUIREMENT =
        Pattern.compile("只允许|仅允许|只能(?:改|修改|编辑|动|用|在)|仅限|仅修改|只修改|只改|^(?:请)?(?:改为|改成).|"
            + "^(?:请)?(?:更正|纠正|修正要求|变更要求)(?:[，,：:\\s]|.{1,30}(?:改为|改成))|"
            + "(?i)^(?:correction|change of plan|updated requirement)\\s*[:,]|"
            + "保持.{0,12}(?:不变|原样|兼容|稳定)|向后兼容|零破坏|必须(?:保持|保留|使用|遵守|满足|通过|兼容)|务必(?:保持|保留|使用|遵守)|"
            + "(?i)\\b(?:only\\s+(?:modify|edit|change|touch|update|use)|"
            + "keep\\s+\\S+(?:\\s+\\S+){0,4}\\s+(?:unchanged|intact|compatible|as-is)|"
            + "backward[- ]compatible|must\\s+(?:keep|preserve|maintain|remain|use|follow))\\b");
    private static final Pattern MISSING_EXECUTABLE = Pattern.compile(
        "(?i)(?:CreateProcess error=2|Cannot run program|command not found|不是内部或外部命令|CommandNotFoundException)");
    private static final Pattern SHELL_MISSING_COMMAND = Pattern.compile("(?i)(?:不是内部或外部命令|CommandNotFoundException)");
    private static final Pattern VERIFICATION_ENTRY =
        Pattern.compile("^(?:STALE_)?(PASS|FAIL|INCOMPLETE)\\s+\\[([A-Z_]+)]\\s+(.+)\\s+→\\s+(.+)$");
    private static final Pattern DEAD_END_ENTRY =
        Pattern.compile("^(denied|unavailable_tool|blocked_cmd|missing_path|repeated_fail):\\s+(.+?)\\s+—\\s+(.+)$");
    private static final List<String> WRITE_TOOLS = List.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE,
        ToolNames.DELETE_FILE, ToolNames.APPLY_PATCH, ToolNames.MOVE_FILE);

    private ContextPins() {
    }

    static String capture(List<Message> messages, int end, String source) {
        return capture(messages, end, source, name -> null);
    }

    static String capture(List<Message> messages, int end, String source, Function<String, Tool> toolLookup) {
        int safeEnd = messages == null ? 0 : Math.min(end, messages.size());
        LimitSlots slots = new LimitSlots(1, source == null ? "" : source, Math.max(0, safeEnd - 1));
        if (safeEnd <= 1) {
            return slots.rendered();
        }
        Function<String, Tool> lookup = toolLookup == null ? name -> null : toolLookup;
        CaptureState state = new CaptureState();
        for (Message message : messages.subList(1, safeEnd)) {
            String text = message.content();
            if ("user".equals(message.role()) && isHandoff(text)) {
                mergeHandoff(text, state);
            } else if ("user".equals(message.role())) {
                addActivatedSkill(text, state.skills);
                if (!isInternal(text)) {
                    state.requests.add(text);
                    extractUserConstraints(text, state.userConstraints);
                }
            }
            if (message.hasToolCalls()) {
                for (ToolCall call : message.toolCalls()) {
                    state.callsById.put(call.callId(), call);
                }
            }
            // 只从原始工具消息取引用、激活技能、环境受限、死路与改动/验证状态；摘要 JSON 中已合并的不二次截取。
            if ("tool".equals(message.role())) {
                processToolResult(message, text, state, lookup);
            }
        }
        slots.requests.addAll(state.requests);
        slots.references.addAll(state.references);
        slots.userConstraints.addAll(state.userConstraints.values());
        slots.modifiedFiles.addAll(state.modifiedFiles);
        slots.verificationChecks.addAll(state.verificationChecks.values());
        slots.pendingCommands.putAll(state.pendingCommands);
        slots.envConstraints.addAll(state.envConstraints);
        slots.deadEnds.addAll(state.deadEnds.values());
        slots.skills.addAll(state.skills);
        slots.truncatedFields.addAll(state.truncatedFields);
        // 先合并同一目标的重跑、重写，再对最终状态限额，防止后续通过提前挤掉唯一失败。
        if (slots.userConstraints.size() > MAX_USER_CONSTRAINTS) {
            slots.truncatedFields.add("user_constraints");
            while (slots.userConstraints.size() > MAX_USER_CONSTRAINTS) {
                evictConstraint(slots.userConstraints);
            }
        }
        if (slots.modifiedFiles.size() > MAX_MODIFIED_FILES) {
            slots.truncatedFields.add("modified_files");
            slots.modifiedFiles.subList(0, slots.modifiedFiles.size() - MAX_MODIFIED_FILES).clear();
        }
        if (slots.pendingCommands.size() > MAX_PENDING_COMMANDS) {
            slots.truncatedFields.add("pending_commands");
            while (slots.pendingCommands.size() > MAX_PENDING_COMMANDS) {
                slots.pendingCommands.pollFirstEntry();
            }
        }
        while (slots.verificationChecks.size() > MAX_VERIFICATION_CHECKS) {
            slots.evictVerification();
        }
        return slots.rendered();
    }

    static boolean isHandoff(String text) {
        return text != null && (text.startsWith(HANDOFF_PREFIX) || text.startsWith(MANUAL_HANDOFF_PREFIX)
            || text.startsWith(DROPPED_PREFIX));
    }

    /** 交接头和最后的元数据块由程序重新生成，旧正文才可作为历史摘录。 */
    static String handoffBody(String text) {
        int end = text.lastIndexOf(MARKER);
        if (!isHandoff(text) || end < 0 || !text.endsWith(END)) {
            return "";
        }
        int firstLine = text.indexOf('\n');
        return firstLine < end ? text.substring(firstLine + 1, end).strip() : "";
    }

    /** 在正文末尾追加说明；若消息以闭合元数据块收尾，则插在元数据块之前以保持尾部锚定不破坏。 */
    static String appendBodyNote(String content, String note) {
        if (content == null || note == null || note.isEmpty()) {
            return content == null ? "" : content;
        }
        int start = content.lastIndexOf(MARKER);
        int endTag = start < 0 ? -1 : content.lastIndexOf(END);
        if (start >= 0 && endTag > start && endTag + END.length() == content.length()) {
            return content.substring(0, start) + note + content.substring(start);
        }
        return content + note;
    }

    /** 从交接或硬裁剪消息的元数据块中提取已记录的修改文件路径，供文件清单跨硬裁剪继承复用。 */
    static void extractModifiedFiles(String text, Set<String> target) {
        if (text == null || target == null) {
            return;
        }
        JsonNode metadata = parsedMetadata(text);
        if (metadata == null || !metadata.path("modified_files").isArray()) {
            return;
        }
        for (JsonNode item : metadata.path("modified_files")) {
            String path = item.asString("").strip();
            if (ToolCallPaths.validTrackedPath(path)) {
                target.add(path);
            }
        }
    }

    /**
     * 极端超窗裁剪保护：只要消息包含闭合的 {@code <pilot_context_metadata>}，只裁正文并在必要时对元数据走
     * {@link #limit(String, int)}，绝不拦腰截断 JSON 闭合标签。不含元数据块的消息返回 {@code null}。
     */
    static String shaveHandoff(String content, int maxChars) {
        if (content == null || maxChars <= 0) {
            return null;
        }
        int start = content.lastIndexOf(MARKER);
        int endTag = start < 0 ? -1 : content.lastIndexOf(END);
        if (start < 0 || endTag <= start) {
            return null;
        }
        if (content.length() <= maxChars) {
            return content;
        }
        String prefix = content.substring(0, start);
        String suffix = endTag + END.length() < content.length() ? content.substring(endTag + END.length()) : "";
        String body = suffix.isEmpty() ? prefix : prefix + suffix;
        String pins = content.substring(start, endTag + END.length());
        int pinBudget =
            maxChars < 400 ? Math.max(0, maxChars - 80) : Math.min(pins.length(), Math.max(256, maxChars * 2 / 3));
        String keptPins = pins.length() <= pinBudget ? pins : limit(pins, pinBudget);
        int bodyBudget = Math.max(0, maxChars - keptPins.length());
        String trimmedBody = trimHandoffPrefix(body, bodyBudget);
        String combined = trimmedBody + keptPins;
        if (combined.length() > maxChars) {
            keptPins = limit(pins, Math.max(0, maxChars - trimmedBody.length()));
            combined = trimmedBody + keptPins;
        }
        return combined.length() <= maxChars ? combined : "";
    }

    /** 按字段降级，避免截断 JSON。超长首轮和最新纠偏共享预算，任何一条都不能独占整块。 */
    static String limit(String pins, int max) {
        if (pins == null || max <= 0) {
            return "";
        }
        JsonNode metadata = parsedMetadata(pins);
        if (metadata == null) {
            return emptyMetadata(max);
        }
        if (pins.startsWith(MARKER) && pins.endsWith(END) && pins.length() <= max) {
            return pins;
        }

        LimitSlots slots = LimitSlots.from(metadata);
        String fitted = slots.rendered();
        if (fitted.length() <= max) {
            return fitted;
        }
        while (slots.requests.size() > 2 && fitted.length() > max) {
            slots.truncatedFields.add("user_requests");
            slots.requests.remove(1);
            fitted = slots.rendered();
        }
        if (fitted.length() <= max) {
            return fitted;
        }

        // 先为首尾两轮预留原文摘录。其余字段定型后，把剩余空间再还给两轮原文。
        List<String> originals = List.copyOf(slots.requests);
        int reserve = Math.max(32, max / 4 / Math.max(1, originals.size()));
        if (originals.stream().anyMatch(request -> request.length() > reserve + TRUNCATED_GOAL_MARK.length())) {
            slots.truncatedFields.add("user_requests");
            slots.requests.replaceAll(request -> excerpt(request, reserve));
            fitted = slots.rendered();
        }
        while (fitted.length() > max) {
            if (!slots.references.isEmpty()) {
                slots.references.removeFirst();
            } else if (!slots.skills.isEmpty()) {
                slots.skills.removeFirst();
            } else if (!slots.deadEnds.isEmpty()) {
                slots.deadEnds.removeFirst();
            } else if (!slots.envConstraints.isEmpty()) {
                slots.envConstraints.removeFirst();
            } else if (!slots.modifiedFiles.isEmpty()) {
                slots.truncatedFields.add("modified_files");
                slots.modifiedFiles.removeFirst();
            } else if (!slots.verificationChecks.isEmpty()) {
                slots.evictVerification();
            } else if (!slots.pendingCommands.isEmpty()) {
                slots.truncatedFields.add("pending_commands");
                slots.pendingCommands.pollFirstEntry();
            } else if (!slots.userConstraints.isEmpty()) {
                slots.truncatedFields.add("user_constraints");
                evictConstraint(slots.userConstraints);
            } else {
                break;
            }
            fitted = slots.rendered();
        }
        if (fitted.length() <= max && originals.equals(slots.requests)) {
            return fitted;
        }
        slots.truncatedFields.add("user_requests");
        String result = slots.fitRequests(originals, max);
        if (!result.isEmpty()) {
            return result;
        }
        // 极小预算下宁可只保留用户原文，也不让溢出提示把目标全部挤掉。
        slots.truncatedFields.clear();
        result = slots.fitRequests(originals, max);
        if (result.isEmpty() && originals.size() == 2) {
            result = slots.fitRequests(List.of(originals.getFirst()), max);
        }
        return result.isEmpty() ? emptyMetadata(max) : result;
    }

    private static void processToolResult(Message message, String text, CaptureState state,
        Function<String, Tool> lookup) {
        addReference(text, state.references);
        boolean nestedSandbox = ToolResults.isNestedSandboxFailure(text);
        if (nestedSandbox) {
            addEnvironmentConstraint(text, state.envConstraints);
        }
        ToolCall call = state.callsById.get(message.toolCallId());
        if (call != null && ToolNames.USE_SKILL.equals(call.name()) && call.args() != null
            && call.args().get("name") instanceof String skillName && !skillName.isBlank() && !ToolResults.isError(text)
            && !ToolResults.isSkipped(text)) {
            addBoundedSet(skillName.strip(), state.skills, MAX_ACTIVE_SKILLS);
        }
        if (call == null || ToolResults.isSkipped(text)) {
            return;
        }
        if (commandTool(call.name())) {
            processCommandToolResult(call, text, nestedSandbox, state);
            return;
        }
        processNonCommandToolResult(call, text, state, lookup);
    }

    static boolean commandTool(String name) {
        return ToolNames.RUN_COMMAND.equals(name) || ToolNames.COMMAND_STATUS.equals(name)
            || ToolNames.STOP_COMMAND.equals(name);
    }

    /** 只按命令头判定执行失败，输出区只能提供诊断文本，不参与状态判定。 */
    static String localToolFailure(String tool, String text) {
        if (ToolResults.isError(text)) {
            return text;
        }
        if (!commandTool(tool) || ToolResults.isSkipped(text)) {
            return "";
        }
        String normalized = ToolOutputPresenter.normalizeLineEndings(text);
        String header = commandHeader(normalized);
        Integer exit = extractExitCode(header);
        String status = extractStatus(header);
        if (CommandTaskStatus.active(status)
            || ((exit == null || exit == 0) && (status == null || "COMPLETED".equals(status)))) {
            return "";
        }
        String reason = exit == null || exit == 0 ? status : "exit " + exit;
        String body = normalized.substring(header.length()).stripLeading();
        int firstNewline = body.indexOf('\n');
        String contentBody = firstNewline >= 0 ? body.substring(firstNewline + 1) : "";
        String detail = ToolOutputPresenter.firstDiagnosticLine(contentBody);
        if (detail.isEmpty()) {
            detail =
                contentBody.lines().map(String::strip).filter(line -> !line.isBlank() && !line.startsWith("[工具输出存档 ")
                    && !line.equals("[关键摘要/错误行]") && !line.equals("[输出开头]")).findFirst().orElse("");
        }
        return detail.isEmpty() ? reason : reason + " · " + detail;
    }

    private static void processCommandToolResult(ToolCall call, String text, boolean nestedSandbox,
        CaptureState state) {
        String header = commandHeader(text);
        String rawCmd = extractRawCommandLine(header);
        if (rawCmd.isEmpty() && ToolNames.RUN_COMMAND.equals(call.name()) && call.args() != null
            && call.args().get("command") instanceof String argCmd) {
            rawCmd = singleLine(argCmd);
        }
        String status = extractStatus(header);
        Matcher task = TASK_ID_LINE.matcher(header);
        if (task.find() && status != null) {
            if (CommandTaskStatus.active(status)) {
                String displayCmd = summarizeCommand(rawCmd, MAX_COMMAND_CHARS);
                state.pendingCommands.putLast(task.group(1), (status + " " + displayCmd).strip());
            } else {
                state.pendingCommands.remove(task.group(1));
            }
        }
        if (CommandTaskStatus.active(status) || ToolNames.STOP_COMMAND.equals(call.name())) {
            return;
        }
        Integer exitCode = extractExitCode(header);
        if (ToolResults.isDenied(text)) {
            if (!nestedSandbox) {
                String target = rawCmd.isEmpty() ? ToolCallPaths.describe(call) : rawCmd;
                addDeadEnd(state.deadEnds, "denied", target, briefReason(text));
            }
            return;
        }
        // 必须先对未截断完整命令分类，防止长定向测试命令末尾的 test/verify 被切掉后误判为 OTHER。
        VerificationCheck.Kind kind = VerificationCheck.classifyCommand(rawCmd);
        // 不同模块常在各自工作目录执行完全相同的测试命令，命令和目录一起继承、一起判定重跑。
        Matcher directory = WORKDIR_LINE.matcher(header);
        String workdir = directory.find() ? directory.group(1).strip()
            : call.args() != null && call.args().get("workdir") instanceof String dir ? dir.strip() : "";
        String scoped = workdir.isBlank() || ".".equals(workdir) ? rawCmd : rawCmd + " [workdir=" + workdir + "]";
        String displayCmd = summarizeCommand(scoped, MAX_COMMAND_CHARS);
        // 截掉的中段可能恰好是测试目标，写入稳定标识以便下一次压缩区分同首尾的长命令。
        if (!displayCmd.equals(scoped)) {
            displayCmd += " #" + Sha256.hex(VerificationCheck.commandKey(scoped)).substring(0, 16);
        }
        String cmdKey = VerificationCheck.commandKey(displayCmd);
        boolean untrackedVerify = text.contains(VERIFICATION_UNTRACKED_NOTE);
        boolean failed = ToolResults.isError(text) || ToolResults.isChangeTrackingIncomplete(text) || nestedSandbox
            || untrackedVerify || (exitCode != null && exitCode != 0)
            || (status != null && !"COMPLETED".equals(status));
        boolean passed = !failed && exitCode != null && exitCode == 0;
        if (kind.qualifies() && !cmdKey.isEmpty() && (passed || failed)) {
            String outcome = verificationOutcome(text, exitCode, status, passed, untrackedVerify);
            String result = passed ? "PASS" : "FAIL";
            if (passed && kind == VerificationCheck.Kind.TEST) {
                String veto = testVeto(header, text);
                if (!veto.isEmpty()) {
                    outcome = veto;
                    result = "NO_TESTS".equals(veto) ? "INCOMPLETE" : "FAIL";
                }
            }
            String entry = result + " [" + kind.name() + "] " + displayCmd + " → " + outcome;
            String ref = ToolOutputArchiveReference.trailingReference(text);
            if (ref != null && !"PASS".equals(result)) {
                // 失败证据跟检查一起保留，避免后续大量读取把归档定位信息挤出 evidence_refs。
                int end = ref.indexOf('；');
                String locator = ref.substring("[工具输出存档 ".length(), end < 0 ? ref.length() - 1 : end);
                if (entry.length() + locator.length() + 3 <= MAX_VERIFICATION_CHECK_CHARS) {
                    entry += " [" + locator + "]";
                }
            }
            String previous = state.verificationChecks.get(cmdKey);
            if (!"INCOMPLETE".equals(result) || previous == null || !previous.startsWith("FAIL ")) {
                state.verificationChecks.putLast(cmdKey, Texts.oneLine(entry, MAX_VERIFICATION_CHECK_CHARS));
            }
        }
        if (passed && !rawCmd.isEmpty()) {
            healCommandDeadEnds(state, rawCmd);
            return;
        }
        if (nestedSandbox || !failed) {
            return;
        }
        if (isBlockedOrMissingCommand(text, header, exitCode, kind.qualifies())) {
            String target = rawCmd.isEmpty() ? ToolCallPaths.describe(call) : rawCmd;
            addDeadEnd(state.deadEnds, "blocked_cmd", target, briefReason(text));
        } else if (isMissingPathError(text)) {
            addDeadEnd(state.deadEnds, "missing_path", missingPathTarget(call, text), briefReason(text));
        } else if (!kind.qualifies() && !rawCmd.isEmpty()) {
            String repeatKey = deadEndKey("repeated_fail", rawCmd);
            int count = state.repeatFailureCounts.merge(repeatKey, 1, Integer::sum);
            if (count >= REPEATED_FAILURE_THRESHOLD) {
                addDeadEnd(state.deadEnds, "repeated_fail", rawCmd, briefReason(text));
            }
        }
    }

    /** 清理工具正文前先沿用正式验证器判读测试报告，后续仅继承报告对零退出码的否决。 */
    static String testVeto(String header, String text) {
        if (header.endsWith(TEST_VETO_PREFIX + "TEST_REPORT_FAILED")) {
            return "TEST_REPORT_FAILED";
        }
        if (header.endsWith(TEST_VETO_PREFIX + "NO_TESTS")) {
            return "NO_TESTS";
        }
        String check = VerifyCoordinator.testCheck("", 0, text);
        if (VerificationCheck.isFailing(check)) {
            return "TEST_REPORT_FAILED";
        }
        return check.contains(" → NO_TESTS（") ? "NO_TESTS" : "";
    }

    private static void processNonCommandToolResult(ToolCall call, String text, CaptureState state,
        Function<String, Tool> lookup) {
        if (ToolResults.isDenied(text)) {
            addDeadEnd(state.deadEnds, "denied", ToolCallPaths.describe(call), briefReason(text));
            return;
        }
        if (ToolResults.isError(text)) {
            if (text.startsWith("ERROR: 未知工具 ") || text.contains("当前不可用：")) {
                addDeadEnd(state.deadEnds, "unavailable_tool", call.name(), briefReason(text));
                return;
            }
            if (isMissingPathError(text)) {
                addDeadEnd(state.deadEnds, "missing_path", missingPathTarget(call, text), briefReason(text));
                return;
            }
            if (ToolNames.EDIT_FILE.equals(call.name()) || ToolNames.APPLY_PATCH.equals(call.name())) {
                String targetPath = editTargetPath(call);
                String target = call.name() + (targetPath.isEmpty() ? "" : " " + targetPath);
                String repeatKey = deadEndKey("repeated_fail", target);
                int count = state.repeatFailureCounts.merge(repeatKey, 1, Integer::sum);
                if (count >= REPEATED_FAILURE_THRESHOLD || text.contains("[自纠偏提示]")) {
                    addDeadEnd(state.deadEnds, "repeated_fail", target, briefReason(text));
                }
            }
            return;
        }
        if (text.isBlank()) {
            return;
        }
        state.deadEnds.remove(deadEndKey("unavailable_tool", call.name()));
        Set<String> read = new LinkedHashSet<>();
        Set<String> written = new LinkedHashSet<>();
        ToolCallPaths.collectTouched(call, read, written, lookup);
        for (String path : read) {
            healReadPathDeadEnds(state, path);
        }
        for (String path : written) {
            state.modifiedFiles.addLast(path);
            healWritePathDeadEnds(state, path);
        }
        if (!written.isEmpty() && VerificationCheck.touchesVerifiableCode(written)) {
            markVerificationStale(state.verificationChecks);
            state.truncatedFields.remove("verification_state.failures");
        }
    }

    /** 首 65% + 截断标记 + 尾 35%：目标开头的任务名和结尾的验收条件都留下。 */
    private static String excerpt(String goal, int keep) {
        if (keep + TRUNCATED_GOAL_MARK.length() >= goal.length()) {
            return goal;
        }
        int head = keep * GOAL_HEAD_PERCENT / 100;
        int tailStart = goal.length() - (keep - head);
        // 别把代理对切成两半，否则 JSON 里会留下孤立代理字符。
        if (head > 0 && Character.isHighSurrogate(goal.charAt(head - 1))) {
            head--;
        }
        if (tailStart < goal.length() && Character.isLowSurrogate(goal.charAt(tailStart))) {
            tailStart++;
        }
        return goal.substring(0, head) + TRUNCATED_GOAL_MARK + goal.substring(tailStart);
    }

    /** 截断交接摘要正文时保留首行交接标记（如 `[上下文交接摘要...]`）与尾段关键信息。 */
    private static String trimHandoffPrefix(String prefix, int budget) {
        if (budget <= 0 || prefix.isEmpty()) {
            return "";
        }
        if (prefix.length() <= budget) {
            return prefix;
        }
        int markLen = SHAVED_SUMMARY_MARK.length();
        if (budget <= markLen + 40) {
            int cut = budget;
            if (cut > 0 && Character.isHighSurrogate(prefix.charAt(cut - 1))) {
                cut--;
            }
            return prefix.substring(0, cut);
        }
        int keep = budget - markLen;
        int head = Math.max(40, keep * 2 / 3);
        int tail = Math.max(0, keep - head);
        if (head > 0 && Character.isHighSurrogate(prefix.charAt(head - 1))) {
            head--;
        }
        int tailStart = prefix.length() - tail;
        if (tailStart < prefix.length() && Character.isLowSurrogate(prefix.charAt(tailStart))) {
            tailStart++;
        }
        return prefix.substring(0, head) + SHAVED_SUMMARY_MARK + prefix.substring(tailStart);
    }

    /** 上限小到连空壳都放不下时只能给空串：宁可什么都不钉，也不产出缺闭合标签的残片。 */
    private static String emptyMetadata(int max) {
        String shell = MARKER + JSON.writeValueAsString(Map.of("schema_version", 1, "source_sha256", "",
            "covered_messages", 0, "user_requests", List.of(), "evidence_refs", List.of())) + END;
        return shell.length() <= max ? shell : "";
    }

    /** 仅解析最外层闭合元数据块中的 JSON。 */
    static JsonNode parsedMetadata(String text) {
        int start = text.lastIndexOf(MARKER);
        int endTag = start < 0 ? -1 : text.lastIndexOf(END);
        if (start < 0 || endTag <= start) {
            return null;
        }
        try {
            JsonNode metadata = JSON.readTree(text.substring(start + MARKER.length(), endTag));
            return metadata.path("user_requests").isArray() && metadata.path("evidence_refs").isArray() ? metadata
                : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void mergeHandoff(String text, CaptureState state) {
        JsonNode metadata = parsedMetadata(text);
        if (metadata == null) {
            if (!isInternal(text)) {
                state.requests.add(text);
            }
            return;
        }
        inheritStatus(metadata, state.truncatedFields, state.pendingCommands);
        metadata.path("evidence_refs")
            .forEach(item -> addSlidingSet(state.references, item.asString(""), MAX_EVIDENCE_REFS));
        if (metadata.path("environment_constraints").isArray()) {
            metadata.path("environment_constraints")
                .forEach(item -> addBoundedSet(item.asString(""), state.envConstraints, MAX_ENVIRONMENT_CONSTRAINTS));
        }
        if (metadata.path("active_skills").isArray()) {
            metadata.path("active_skills")
                .forEach(item -> addBoundedSet(item.asString(""), state.skills, MAX_ACTIVE_SKILLS));
        }
        if (metadata.path("user_constraints").isArray()) {
            metadata.path("user_constraints")
                .forEach(item -> addUserConstraint(item.asString(""), state.userConstraints));
        }
        if (metadata.path("modified_files").isArray()) {
            metadata.path("modified_files").forEach(item -> {
                String path = item.asString("").strip();
                if (ToolCallPaths.validTrackedPath(path)) {
                    state.modifiedFiles.addLast(path);
                }
            });
        }
        // 旧版文件清单只在正文中查找，元数据里的用户原文可能恰好提及同名标签。
        inheritModifiedFilesFromBody(text.substring(0, text.lastIndexOf(MARKER)), state.modifiedFiles);
        if (metadata.path("dead_ends").isArray()) {
            metadata.path("dead_ends").forEach(item -> inheritDeadEnd(item.asString(""), state.deadEnds));
        }
        JsonNode verification = metadata.path("verification_state");
        if (verification.isObject() && verification.path("checks").isArray()) {
            verification.path("checks")
                .forEach(item -> inheritVerificationCheck(item.asString(""), state.verificationChecks));
        }
        // 手动摘要的旧格式包含界面上仍然保留的前缀。跳过相同前缀，不能对用户重复确认的指令做全局去重。
        int prefix = text.startsWith(MANUAL_HANDOFF_PREFIX) ? state.requests.size() : 0;
        int index = 0;
        for (JsonNode item : metadata.path("user_requests")) {
            String request = item.asString("");
            if (index < prefix && request.equals(state.requests.get(index++))) {
                continue;
            }
            prefix = 0;
            if (!isInternal(request)) {
                state.requests.add(request);
            }
        }
    }

    /** 兼容旧版未将 modified_files 写入 JSON 元数据的交接摘要：从 `<modified_files>` 标签补齐。 */
    private static void inheritModifiedFilesFromBody(String text, LinkedHashSet<String> modifiedFiles) {
        int start = text.indexOf(MODIFIED_FILES_START);
        if (start < 0) {
            return;
        }
        int end = text.indexOf(MODIFIED_FILES_END, start + MODIFIED_FILES_START.length());
        if (end < 0) {
            return;
        }
        String block = text.substring(start + MODIFIED_FILES_START.length(), end);
        for (String line : block.lines().toList()) {
            String path = line.strip();
            if (ToolCallPaths.validTrackedPath(path)) {
                modifiedFiles.addLast(path);
            }
        }
    }

    private static void extractUserConstraints(String text, LinkedHashMap<String, String> constraints) {
        if (text == null || text.isBlank()) {
            return;
        }
        String normalized = ToolOutputPresenter.normalizeLineEndings(text);
        boolean inFence = false;
        for (String rawLine : normalized.split("\n", -1)) {
            String line = rawLine.strip();
            if (line.startsWith("```") || line.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence || line.isEmpty() || isNoiseLine(line)) {
                continue;
            }
            String cleanLine = LIST_PREFIX.matcher(line).replaceFirst("").strip();
            for (String rawClause : CLAUSE_SPLIT.split(cleanLine)) {
                String rawTrimmed = rawClause.strip();
                if (rawTrimmed.endsWith("?") || rawTrimmed.endsWith("？")) {
                    continue;
                }
                String clause = TRAILING_DELIM.matcher(rawTrimmed).replaceFirst("");
                Matcher signal = PROHIBITION.matcher(clause);
                if (!signal.find()) {
                    signal = REQUIREMENT.matcher(clause);
                    if (!signal.find()) {
                        continue;
                    }
                }
                // 禁止项可能埋在一整行的中间。先定位再限长，保留一段前文说明适用对象。
                if (clause.length() > MAX_USER_CONSTRAINT_CHARS) {
                    int start = Math.max(0, signal.start() - MAX_USER_CONSTRAINT_CHARS / 4);
                    if (Character.isLowSurrogate(clause.charAt(start))) {
                        start++;
                    }
                    int end = Math.min(clause.length(), start + MAX_USER_CONSTRAINT_CHARS);
                    if (Character.isHighSurrogate(clause.charAt(end - 1))) {
                        end--;
                    }
                    clause = clause.substring(start, end);
                }
                addUserConstraint(clause, constraints);
            }
        }
    }

    private static boolean isNoiseLine(String line) {
        return line.startsWith(">") || line.startsWith("@@ ") || line.startsWith("+++ ") || line.startsWith("--- ")
            || line.startsWith("diff --git ") || line.startsWith("at ") || line.startsWith("Caused by:")
            || line.startsWith("import ") || line.startsWith("package ") || line.startsWith("{") || line.startsWith("}")
            || line.startsWith("</");
    }

    private static void addUserConstraint(String raw, LinkedHashMap<String, String> constraints) {
        String clause = Texts.oneLine(raw, MAX_USER_CONSTRAINT_CHARS);
        if (clause.length() < MIN_CONSTRAINT_CHARS) {
            return;
        }
        String key = normalizeConstraintKey(clause);
        if (key.isEmpty() || constraints.containsKey(key)) {
            return;
        }
        constraints.put(key, clause);
    }

    private static void inheritDeadEnd(String raw, LinkedHashMap<String, String> deadEnds) {
        String clean = Texts.oneLine(raw, MAX_DEAD_END_CHARS);
        if (clean.isEmpty()) {
            return;
        }
        Matcher matcher = DEAD_END_ENTRY.matcher(clean);
        String key = matcher.matches() ? deadEndKey(matcher.group(1), matcher.group(2)) : "raw:" + normalizeKey(clean);
        putBoundedMap(deadEnds, key, clean, MAX_DEAD_ENDS);
    }

    private static void addDeadEnd(LinkedHashMap<String, String> deadEnds, String kind, String target, String reason) {
        String cleanTarget = clipDeadEndTarget(target);
        if (cleanTarget.isEmpty()) {
            return;
        }
        String cleanReason = Texts.oneLine(reason, 60);
        String entry = Texts.oneLine(kind + ": " + cleanTarget + " — " + (cleanReason.isEmpty() ? "已失败" : cleanReason),
            MAX_DEAD_END_CHARS);
        putBoundedMap(deadEnds, deadEndKey(kind, target), entry, MAX_DEAD_ENDS);
    }

    /** 写入、继承与自愈共用的唯一规范化键入口：统一路径前缀、`\` 分隔符与长度裁剪，杜绝长命令/长路径无法自愈。 */
    private static String deadEndKey(String kind, String rawTarget) {
        String normalized = normalizeDeadEndTarget(rawTarget);
        if (normalized.isEmpty()) {
            return "";
        }
        return kind + ":" + clipDeadEndTarget(normalized).toLowerCase(Locale.ROOT);
    }

    private static String normalizeDeadEndTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String single = singleLine(raw).replace('\\', '/');
        String[] parts = single.split(" ");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            while (part.startsWith("./")) {
                part = part.substring(2);
            }
            parts[i] = part;
        }
        return String.join(" ", parts);
    }

    private static String clipDeadEndTarget(String raw) {
        return summarizeCommand(normalizeDeadEndTarget(raw), MAX_DEAD_END_TARGET_CHARS);
    }

    private static void healCommandDeadEnds(CaptureState state, String rawCmd) {
        state.deadEnds.remove(deadEndKey("blocked_cmd", rawCmd));
        state.deadEnds.remove(deadEndKey("denied", rawCmd));
        String repeatKey = deadEndKey("repeated_fail", rawCmd);
        state.deadEnds.remove(repeatKey);
        state.repeatFailureCounts.remove(repeatKey);
    }

    /** 只读成功仅自愈缺失路径与只读拒绝，绝不误清写工具（如 edit_file）的权限拒绝。 */
    private static void healReadPathDeadEnds(CaptureState state, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        state.deadEnds.remove(deadEndKey("missing_path", path));
        state.deadEnds.remove(deadEndKey("denied", ToolNames.READ_FILE + " " + path));
    }

    private static void healWritePathDeadEnds(CaptureState state, String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        state.deadEnds.remove(deadEndKey("missing_path", path));
        for (String tool : WRITE_TOOLS) {
            String target = tool + " " + path;
            state.deadEnds.remove(deadEndKey("denied", target));
            String repeatKey = deadEndKey("repeated_fail", target);
            state.deadEnds.remove(repeatKey);
            state.repeatFailureCounts.remove(repeatKey);
        }
    }

    private static void inheritVerificationCheck(String raw, LinkedHashMap<String, String> checks) {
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

    private static void markVerificationStale(LinkedHashMap<String, String> checks) {
        for (Map.Entry<String, String> entry : checks.entrySet()) {
            String value = entry.getValue();
            if (!value.startsWith("STALE_")) {
                entry.setValue("STALE_" + value);
            }
        }
    }

    private static String verificationStatus(Collection<String> checks) {
        boolean anyPass = false;
        boolean incomplete = false;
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

    private static String verificationOutcome(String text, Integer exitCode, String status, boolean passed,
        boolean untrackedVerify) {
        if (passed) {
            return "exit 0";
        }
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

    private static boolean isBlockedOrMissingCommand(String text, String header, Integer exitCode,
        boolean qualifyingCommand) {
        if (exitCode != null && (exitCode == 127 || exitCode == 126)) {
            return true;
        }
        if (text.startsWith("ERROR: 无法启动命令") || text.startsWith("ERROR: 只读任务不允许") || text.startsWith("ERROR: 当前运行环境不支持")
            || text.startsWith("ERROR: 该命令需要临时脱离 OS 沙箱")) {
            return true;
        }
        boolean failed = ToolResults.isError(text) || (exitCode != null && exitCode != 0);
        if (!failed) {
            return false;
        }
        if (MISSING_EXECUTABLE.matcher(header).find()) {
            return true;
        }
        String sample = text.length() <= 1_200 ? text : text.substring(0, 1_200);
        // 合格验证命令普通非零退出时，避免测试断言日志里出现 "Cannot run program"/"command not found" 误封测试命令。
        if (qualifyingCommand) {
            return SHELL_MISSING_COMMAND.matcher(sample).find();
        }
        return MISSING_EXECUTABLE.matcher(sample).find();
    }

    private static boolean isMissingPathError(String text) {
        return text.startsWith("ERROR: 文件不存在:") || text.startsWith("ERROR: 不是普通文件:")
            || text.startsWith("ERROR: 二进制文件，无法读取:") || text.startsWith("ERROR: workdir 不是现有目录：")
            || text.startsWith("ERROR: cd 目标不是现有目录：");
    }

    private static String missingPathTarget(ToolCall call, String text) {
        // 先从 "ERROR:" 之后的消息体中提取精确报错目标，避免 "cd nonexistent && ..." 误取合法的 workdir 参数。
        String body = text.startsWith("ERROR:") ? text.substring("ERROR:".length()).strip() : text;
        int colon = firstColon(body);
        if (colon >= 0 && colon + 1 < body.length()) {
            String tail = body.substring(colon + 1).strip();
            int newline = tail.indexOf('\n');
            String extracted = (newline >= 0 ? tail.substring(0, newline) : tail).strip();
            if (!extracted.isEmpty()) {
                return extracted;
            }
        }
        if (call.args() != null) {
            for (String key : List.of("path", "source", "workdir")) {
                if (call.args().get(key) instanceof String value && !value.isBlank()) {
                    return value.strip();
                }
            }
        }
        return ToolCallPaths.describe(call);
    }

    private static int firstColon(String text) {
        int ascii = text.indexOf(':');
        int cn = text.indexOf('：');
        if (ascii >= 0 && cn >= 0) {
            return Math.min(ascii, cn);
        }
        return Math.max(ascii, cn);
    }

    private static String editTargetPath(ToolCall call) {
        if (call.args() == null) {
            return "";
        }
        if (call.args().get("path") instanceof String path && !path.isBlank()) {
            return path.strip();
        }
        if (call.args().get("patch") instanceof String patch) {
            List<String> paths = ToolPaths.fromPatch(patch);
            if (!paths.isEmpty()) {
                return paths.getFirst();
            }
        }
        return "";
    }

    private static String briefReason(String text) {
        String firstLine = ToolOutputPresenter.normalizeLineEndings(text).lines().map(String::strip)
            .filter(line -> !line.isEmpty() && !line.startsWith("任务ID:") && !line.startsWith("工作目录:")).findFirst()
            .orElse("");
        if (firstLine.startsWith("ERROR:")) {
            firstLine = firstLine.substring("ERROR:".length()).strip();
        }
        return Texts.oneLine(firstLine, 60);
    }

    private static void addActivatedSkill(String text, LinkedHashSet<String> skills) {
        if (text == null) {
            return;
        }
        String trimmed = text.stripLeading();
        if (!trimmed.startsWith(Message.SKILL_ACTIVATION_PREFIX)) {
            return;
        }
        String rest = trimmed.substring(Message.SKILL_ACTIVATION_PREFIX.length());
        int comma = rest.indexOf('，');
        if (comma < 0) {
            comma = rest.indexOf(',');
        }
        if (comma < 0) {
            comma = rest.indexOf('\n');
        }
        String name = (comma > 0 ? rest.substring(0, comma) : rest).strip();
        addBoundedSet(name, skills, MAX_ACTIVE_SKILLS);
    }

    private static void addBoundedSet(String value, LinkedHashSet<String> target, int maxSize) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (target.size() >= maxSize && !target.contains(value)) {
            return;
        }
        target.add(value);
    }

    /** 框架以 user 角色注入的提醒、截图、模型切换提醒和临时系统提示都不是用户目标；仓库快照另外单独识别。 */
    private static boolean isInternal(String content) {
        return Message.isInternalUserText(content) || content.stripLeading().startsWith(REPOSITORY_SNAPSHOT_PREFIX);
    }

    private static void addReference(String text, LinkedHashSet<String> references) {
        String ref = ToolOutputArchiveReference.trailingReference(text);
        if (ref != null) {
            addSlidingSet(references, ref, MAX_EVIDENCE_REFS);
        }
    }

    /** 把外层 OS 沙箱导致的嵌套子沙箱受限命令钉入元数据，防止上下文压缩后重复运行同类必然卡死/失败的命令。 */
    private static void addEnvironmentConstraint(String text, LinkedHashSet<String> constraints) {
        String command = summarizeCommand(extractRawCommandLine(commandHeader(text)), MAX_COMMAND_CHARS);
        String entry = command.isEmpty() ? "外层 OS 沙箱禁止嵌套子沙箱（Electron/Chromium/bwrap/sandbox-exec），请勿重复运行同类受限命令"
            : "外层 OS 沙箱禁止嵌套子沙箱（已受阻命令：" + command + "），请勿重复运行同类命令";
        addBoundedSet(entry, constraints, MAX_ENVIRONMENT_CONSTRAINTS);
    }

    /** 安全截取命令结果头部（位于 `输出:` 或 `输出（` 定型块之前），防止命令标准输出伪造退出码或命令头。 */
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

    private static String extractRawCommandLine(String header) {
        int start = 0;
        while (start <= header.length()) {
            int end = header.indexOf('\n', start);
            String line = end < 0 ? header.substring(start) : header.substring(start, end);
            if (line.startsWith("命令: ")) {
                return singleLine(line.substring("命令: ".length()));
            }
            if (end < 0) {
                break;
            }
            start = end + 1;
        }
        return "";
    }

    /** 首尾保留裁剪长命令（保留开头可执行名与末尾 test/verify 目标 token），防止截断破坏语义与去重。 */
    private static String summarizeCommand(String raw, int maxChars) {
        String single = singleLine(raw);
        if (single.length() <= maxChars) {
            return single;
        }
        int headLen = maxChars == MAX_COMMAND_CHARS ? COMMAND_HEAD_CHARS : maxChars * 6 / 10;
        int tailLen = maxChars == MAX_COMMAND_CHARS ? COMMAND_TAIL_CHARS : Math.max(12, maxChars - headLen - 3);
        int headEnd = Math.min(single.length(), headLen);
        if (headEnd > 0 && Character.isHighSurrogate(single.charAt(headEnd - 1))) {
            headEnd--;
        }
        String head = single.substring(0, headEnd).stripTrailing();
        int tailStart = Math.max(head.length(), single.length() - tailLen);
        int space = single.indexOf(' ', tailStart);
        int cutTail = space > 0 && space + 1 < single.length() ? space + 1 : tailStart;
        if (cutTail < single.length() && Character.isLowSurrogate(single.charAt(cutTail))) {
            cutTail++;
        }
        String tail = single.substring(cutTail).stripLeading();
        return head + " … " + tail;
    }

    private static String singleLine(String raw) {
        return raw == null ? "" : raw.replaceAll("\\s+", " ").strip();
    }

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

    private static String extractStatus(String header) {
        Matcher matcher = STATUS_LINE.matcher(header);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String normalizeKey(String raw) {
        return normalizeDeadEndTarget(raw).toLowerCase(Locale.ROOT);
    }

    private static String normalizeConstraintKey(String clause) {
        return clause.toLowerCase(Locale.ROOT).replaceAll("[\\s`\"'“”‘’.,;:!?，。！？；：、()（）\\[\\]]+", "");
    }

    private static void addSlidingSet(LinkedHashSet<String> target, String value, int maxSize) {
        if (value == null || value.isBlank()) {
            return;
        }
        target.remove(value);
        while (target.size() >= maxSize) {
            Iterator<String> iterator = target.iterator();
            if (!iterator.hasNext()) {
                break;
            }
            iterator.next();
            iterator.remove();
        }
        target.add(value);
    }

    private static void putBoundedMap(LinkedHashMap<String, String> target, String key, String value, int maxSize) {
        if (key == null || key.isEmpty() || value == null || value.isBlank()) {
            return;
        }
        target.remove(key);
        while (target.size() >= maxSize) {
            Iterator<String> iterator = target.keySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            iterator.next();
            iterator.remove();
        }
        target.put(key, value);
    }

    /** 优先淘汰一般要求，保留用户的禁止项和取消指令。同级别保留开头两条与最新一次纠偏。 */
    private static void evictConstraint(List<String> constraints) {
        int middle = constraints.size() > PINNED_HEAD_CONSTRAINTS + 1 ? PINNED_HEAD_CONSTRAINTS : 0;
        for (int i = 0; i < constraints.size(); i++) {
            int index = (middle + i) % constraints.size();
            if (!PROHIBITION.matcher(constraints.get(index)).find()) {
                constraints.remove(index);
                return;
            }
        }
        constraints.remove(middle);
    }

    private static void inheritStatus(JsonNode metadata, Set<String> truncated, LinkedHashMap<String, String> pending) {
        metadata.path("truncated_fields").forEach(field -> truncated.add(field.asString("")));
        JsonNode commands = metadata.path("pending_commands");
        if (commands.isObject()) {
            commands.properties().forEach(entry -> pending.putLast(entry.getKey(), entry.getValue().asString("")));
        }
    }

    private static final class CaptureState {
        private final List<String> requests = new ArrayList<>();
        private final LinkedHashSet<String> references = new LinkedHashSet<>();
        private final LinkedHashMap<String, String> userConstraints = new LinkedHashMap<>();
        private final LinkedHashSet<String> modifiedFiles = new LinkedHashSet<>();
        private final LinkedHashMap<String, String> verificationChecks = new LinkedHashMap<>();
        private final LinkedHashSet<String> envConstraints = new LinkedHashSet<>();
        private final LinkedHashMap<String, String> deadEnds = new LinkedHashMap<>();
        private final LinkedHashSet<String> skills = new LinkedHashSet<>();
        private final LinkedHashMap<String, String> pendingCommands = new LinkedHashMap<>();
        private final LinkedHashSet<String> truncatedFields = new LinkedHashSet<>();
        private final Map<String, ToolCall> callsById = new HashMap<>();
        private final Map<String, Integer> repeatFailureCounts = new HashMap<>();
    }

    private static final class LimitSlots {
        private final int schemaVersion;
        private final String source;
        private final int coveredMessages;
        private final List<String> requests = new ArrayList<>();
        private final List<String> references = new ArrayList<>();
        private final List<String> userConstraints = new ArrayList<>();
        private final List<String> modifiedFiles = new ArrayList<>();
        private final List<String> verificationChecks = new ArrayList<>();
        private final List<String> envConstraints = new ArrayList<>();
        private final List<String> deadEnds = new ArrayList<>();
        private final List<String> skills = new ArrayList<>();

        private final LinkedHashMap<String, String> pendingCommands = new LinkedHashMap<>();
        private final LinkedHashSet<String> truncatedFields = new LinkedHashSet<>();

        private LimitSlots(int schemaVersion, String source, int coveredMessages) {
            this.schemaVersion = schemaVersion;
            this.source = source;
            this.coveredMessages = coveredMessages;
        }

        private static LimitSlots from(JsonNode metadata) {
            LimitSlots slots = new LimitSlots(metadata.path("schema_version").asInt(1),
                metadata.path("source_sha256").asString(""), metadata.path("covered_messages").asInt(0));
            inheritStatus(metadata, slots.truncatedFields, slots.pendingCommands);
            copyArray(metadata.path("evidence_refs"), slots.references);
            copyArray(metadata.path("user_requests"), slots.requests);
            copyArray(metadata.path("user_constraints"), slots.userConstraints);
            copyArray(metadata.path("modified_files"), slots.modifiedFiles);
            copyArray(metadata.path("verification_state").path("checks"), slots.verificationChecks);
            copyArray(metadata.path("environment_constraints"), slots.envConstraints);
            copyArray(metadata.path("dead_ends"), slots.deadEnds);
            copyArray(metadata.path("active_skills"), slots.skills);
            return slots;
        }

        private static void copyArray(JsonNode node, List<String> target) {
            if (node.isArray()) {
                node.forEach(item -> target.add(item.asString("")));
            }
        }

        private String rendered() {
            return renderedWithRequests(requests);
        }

        private String fitRequests(List<String> originals, int max) {
            int low = 1;
            int high = Math.min(max, originals.stream().mapToInt(String::length).max().orElse(0));
            String best = "";
            while (low <= high) {
                int keep = (low + high) >>> 1;
                List<String> excerpts = originals.stream().map(request -> excerpt(request, keep)).toList();
                String candidate = renderedWithRequests(excerpts);
                if (candidate.length() <= max) {
                    best = candidate;
                    low = keep + 1;
                } else {
                    high = keep - 1;
                }
            }
            return best;
        }

        private void evictVerification() {
            truncatedFields.add("verification_state.checks");
            for (String prefix : List.of("STALE_PASS ", "STALE_INCOMPLETE ", "STALE_FAIL ", "PASS ", "INCOMPLETE ")) {
                for (int i = 0; i < verificationChecks.size(); i++) {
                    if (verificationChecks.get(i).startsWith(prefix)) {
                        verificationChecks.remove(i);
                        return;
                    }
                }
            }
            verificationChecks.removeFirst();
            truncatedFields.add("verification_state.failures");
        }

        private String renderedWithRequests(List<String> reqs) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("schema_version", schemaVersion);
            payload.put("source_sha256", source);
            payload.put("covered_messages", coveredMessages);
            payload.put("user_requests", reqs);
            payload.put("evidence_refs", references);
            if (!userConstraints.isEmpty()) {
                payload.put("user_constraints", userConstraints);
            }
            if (!modifiedFiles.isEmpty()) {
                payload.put("modified_files", modifiedFiles);
            }
            if (!verificationChecks.isEmpty()) {
                String status = verificationStatus(verificationChecks);
                if ("verified".equals(status) && truncatedFields.contains("verification_state.failures")) {
                    status = "incomplete";
                }
                Map<String, Object> verification = new LinkedHashMap<>();
                verification.put("status", status);
                verification.put("checks", verificationChecks);
                payload.put("verification_state", verification);
            }
            if (!pendingCommands.isEmpty()) {
                payload.put("pending_commands", pendingCommands);
            }
            if (!envConstraints.isEmpty()) {
                payload.put("environment_constraints", envConstraints);
            }
            if (!deadEnds.isEmpty()) {
                payload.put("dead_ends", deadEnds);
            }
            if (!skills.isEmpty()) {
                payload.put("active_skills", skills);
            }
            if (!truncatedFields.isEmpty()) {
                payload.put("truncated_fields", truncatedFields);
            }
            if (truncatedFields.contains("user_requests") || truncatedFields.contains("user_constraints")) {
                payload.put("user_history_tool", "read_task_history");
            }
            return MARKER + JSON.writeValueAsString(payload) + END;
        }
    }
}
