package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** 归并目标执行记录中的命令与验证证据。 */
final class GoalEvidence {
    private static final Set<String> CLICKS = Set.of("click", "dblclick", "right_click");
    private static final Pattern LAYOUT_PASSED = Pattern.compile("^(?:[0-9]+×[0-9]+ )?DOM 和运行时检查通过(?:，|$)");
    private static final Pattern LAYOUT_AUDIT =
        Pattern.compile("布局审计|水平溢出|横向溢出|元素重叠|对比度不足|\\b(?:layout audit|horizontal overflow|low contrast)\\b");
    private static final String TEXT_MARKER = "(?:(不再|不|未|没有)(?:显示|出现)|显示|出现|看到|提示)\\s*";
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Set<String> COMMAND_OUTPUT_TOOLS =
        Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS, ToolNames.COMMAND_LOGS);
    private static final Pattern CHECKSTYLE_SUMMARY_LINE = Pattern.compile("(?i)Checkstyle violations");
    private static final Pattern MAVEN_TESTS_RUN_LINE = Pattern.compile("(?i)Tests run:\\s*\\d+");
    private static final Pattern MAVEN_PER_CLASS_TEST_LINE = Pattern.compile("(?i)(?:--\\s+in\\s+\\S+|Time elapsed:)");
    private static final Pattern BUILD_STATUS_LINE = Pattern.compile("(?i)\\bBUILD\\s+(?:SUCCESS|FAILURE)\\b");
    private static final Pattern OTHER_TEST_SUMMARY_LINE = Pattern.compile(
        "(?i)(?:test result:\\s*(?:ok|FAILED)|\\b\\d+\\s+(?:passed|passing|failed|failing)\\b|^ok\\s+\\S+|^(?:PASS|FAIL)\\b)");

    private GoalEvidence() {
    }

    /** 永久保留改动、有效验证和仍在运行的后台命令；普通观察只保留最近窗口。 */
    static ArrayList<TaskControlService.Evidence> trimEvidence(List<TaskControlService.Evidence> all) {
        if (all.size() <= 160) {
            return new ArrayList<>(all);
        }
        LinkedHashMap<String, TaskControlService.Evidence> retained = new LinkedHashMap<>();
        Set<String> completedTasks = completedTasks(all);
        all.stream().filter(e -> ToolNames.FILE_EDITS.contains(e.tool())
            || (ToolNames.RECORD_RESEARCH.equals(e.tool()) && EvidenceStatus.SUCCESS.is(e.status()))
            || isVerificationAttempt(e)
            || (ToolNames.RUN_COMMAND.equals(e.tool()) && isBackgroundLaunch(e) && !completedTasks.contains(taskId(e))))
            .forEach(e -> retained.put(e.id(), e));
        recentHistoricalWaits(all).forEach(e -> retained.put(e.id(), e));
        int ordinaryStart = Math.max(0, all.size() - 120);
        all.subList(ordinaryStart, all.size()).forEach(e -> retained.put(e.id(), e));
        ArrayList<TaskControlService.Evidence> result = new ArrayList<>(retained.values());
        if (result.size() <= 220) {
            return result;
        }
        // 无论普通窗口多大，未结束 task 的启动版本都不能被尾裁掉。
        List<TaskControlService.Evidence> pending = result.stream().filter(
            e -> ToolNames.RUN_COMMAND.equals(e.tool()) && isBackgroundLaunch(e) && !completedTasks.contains(taskId(e)))
            .toList();
        LinkedHashMap<String, TaskControlService.Evidence> bounded = new LinkedHashMap<>();
        pending.forEach(e -> bounded.put(e.id(), e));
        latestChecks(all).values().forEach(e -> bounded.put(e.id(), e));
        result.stream().filter(e -> ToolNames.RECORD_RESEARCH.equals(e.tool()) && EvidenceStatus.SUCCESS.is(e.status()))
            .reduce((a, b) -> b).ifPresent(e -> bounded.put(e.id(), e));
        recentHistoricalWaits(all).forEach(e -> bounded.put(e.id(), e));
        int remaining = Math.max(0, 220 - bounded.size());
        result.subList(Math.max(0, result.size() - remaining), result.size()).forEach(e -> bounded.put(e.id(), e));
        // 固定保留的检查仍按原始时间顺序输出，不能让旧失败在裁剪后覆盖较新的通过。
        return all.stream().filter(e -> bounded.containsKey(e.id())).collect(Collectors.toCollection(ArrayList::new));
    }

    /** 有界保留最近的等待预约，避免续跑观察挤掉无法重新执行的历史事实。 */
    static List<TaskControlService.Evidence> recentHistoricalWaits(List<TaskControlService.Evidence> all) {
        List<TaskControlService.Evidence> waits =
            all.stream().filter(e -> ToolNames.WAIT_UNTIL.equals(e.tool()) && successfulEvidence(e)).toList();
        return waits.subList(Math.max(0, waits.size() - 4), waits.size());
    }

    private static boolean isBackgroundLaunch(TaskControlService.Evidence evidence) {
        return EvidenceStatus.RUNNING.is(evidence.status()) && !taskId(evidence).isBlank();
    }

    private static Set<String> completedTasks(List<TaskControlService.Evidence> evidenceList) {
        return evidenceList.stream().filter(e -> ToolNames.COMMAND_STATUS.equals(e.tool()))
            .filter(e -> !WireEnum.in(e.status(), EvidenceStatus.RUNNING, EvidenceStatus.STOPPING))
            .map(GoalEvidence::taskId).filter(value -> !value.isBlank()).collect(Collectors.toSet());
    }

    static String taskId(TaskControlService.Evidence evidence) {
        return taskId(evidence == null ? null : evidence.result());
    }

    static String taskId(String result) {
        Matcher matcher = TASK_ID.matcher(Objects.toString(result, ""));
        return matcher.find() ? matcher.group(1) : "";
    }

    /** 每个命令和工作目录只保留最近结果；不同测试不能相互掩盖失败。 */
    static Map<String, TaskControlService.Evidence> latestChecks(List<TaskControlService.Evidence> evidenceList) {
        Map<String, TaskControlService.Evidence> latest = new LinkedHashMap<>();
        Set<String> completedTasks = completedTasks(evidenceList);
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!isVerificationAttempt(evidence)) {
                continue;
            }
            if (EvidenceStatus.RUNNING.is(evidence.status()) && completedTasks.contains(taskId(evidence))) {
                continue;
            }
            String command = commandFromCheck(evidence);
            String operation = evidence.operationKey();
            String identity =
                operation.startsWith("command:") ? operation.replaceFirst(":(?:check:[0-9]+|pending-check)$", "")
                    : "command:" + hash(Objects.toString(evidence.target(), "") + "\n" + command);
            var previous = latest.get(identity);
            if (emptyTestRun(evidence) && previous != null
                && Objects.equals(previous.endVersion(), evidence.endVersion())
                && EvidenceStatus.PERMANENT_FAILURE.is(previous.status()) && !emptyTestRun(previous)) {
                continue;
            }
            latest.put(identity, evidence);
        }
        return latest;
    }

    static boolean keepEvidence(TaskControlService.Evidence evidence) {
        return evidence != null && evidence.result() != null && !evidence.result().isBlank()
            && !EvidenceStatus.SKIPPED.is(evidence.status());
    }

    static boolean successfulEvidence(TaskControlService.Evidence evidence) {
        return keepEvidence(evidence) && EvidenceStatus.SUCCESS.is(evidence.status());
    }

    static boolean isVerificationAttempt(TaskControlService.Evidence evidence) {
        return evidence != null
            && VerificationCheck.classifyCommand(commandFromCheck(evidence).toLowerCase()).qualifies();
    }

    private static String commandFromCheck(TaskControlService.Evidence evidence) {
        return VerificationCheck.commandKey(evidence.check());
    }

    static boolean emptyTestRun(TaskControlService.Evidence evidence) {
        return Objects.toString(evidence.check(), "").contains(" → NO_TESTS（");
    }

    /** 只对用户明确点名的实测行为施加约束；源码解释和静态核查仍可引用阅读结果。 */
    static String observationGap(String criterion, List<TaskControlService.Evidence> observations) {
        String text = criterion.toLowerCase(Locale.ROOT);
        boolean explicitRun = text.matches("(?s).*(?:运行|执行|跑一下|跑完)(?:项目的?|全部|相关|定向|单元|集成|回归|端到端)*+测试.*")
            || text.matches("(?s).*\\brun (?:the )?(?:unit |integration )?tests\\b.*");
        if (explicitRun && !text.matches("(?s).*(?:无需|不必|不用|不要|禁止|如何|怎么|do not|don't).{0,6}(?:跑|运行|执行|run).*")
            && observations.stream()
                .noneMatch(e -> VerificationCheck.passingKind(e.check()) == VerificationCheck.Kind.TEST)) {
            return "需要引用当前版本实际运行并通过的测试记录";
        }
        boolean browser =
            text.matches("(?s).*(?:(?:使用|用|在|打开|通过)(?:真实|本地)?浏览器|(?:in|using) (?:a |the )?(?:real )?browser).*");
        if (!browser || text.matches("(?s).*(?:无需|不必|不用|不要|禁止|如何|怎么|do not|don't).{0,10}(?:浏览器|browser).*")) {
            return null;
        }
        return browserObservationGap(criterion, text, observations);
    }

    /** 直接调用先解析完整的单行 inspect JSON，避免截断后遗漏失败或误读网页文字、截图路径。 */
    static boolean passedLayoutInspection(ObjectMapper mapper, String result) {
        try {
            var payload = mapper.readTree(result.lines().findFirst().orElse(""));
            var audit = payload.path("layoutAudit");
            return audit.path("pass").isBoolean() && audit.path("pass").asBoolean()
                && !audit.path("truncated").asBoolean(false);
        } catch (JacksonException invalid) {
            return false;
        }
    }

    /** 仅保留本次委派的宿主动作和观察。接管后需重取证据，跨标签页不能拼接一次操作。 */
    static List<TaskControlService.Evidence> browserObservations(String session, TaskControlService.Evidence parent,
        List<BrowserEvidenceRecord> records) {
        List<TaskControlService.Evidence> observations = new ArrayList<>();
        for (BrowserEvidenceRecord record : records) {
            if (!session.equals(record.sessionId()) || record.browserSessionId().isBlank()) {
                continue;
            }
            if ("handoff".equals(record.action()) || !record.gateKind().isBlank()) {
                observations.clear();
                continue;
            }
            boolean click = CLICKS.contains(record.action());
            boolean observationOnlyFailed = click && "error".equals(record.status())
                && BrowserEvidenceRecord.OBSERVATION_FAILED.equals(record.summary());
            if (!"ok".equals(record.status()) && !observationOnlyFailed) {
                continue;
            }
            if (!click
                && !Set.of("snapshot", "observe", "inspect", "screenshot", "text", "wait").contains(record.action())) {
                continue;
            }
            // 无标签编号时只能证明单步，不能推定点击和下一次观察来自同一页面。
            String tab = record.tabId().isBlank() ? "unknown:" + record.id() : "tab:" + record.tabId();
            String scope = "browser-tab:" + hash(parent.id() + "\n" + record.browserSessionId() + "\n" + tab);
            observations.add(new TaskControlService.Evidence(record.id(), ToolNames.BROWSER, record.action(),
                SecretScrubber.scrub(record.summary()), parent.endVersion(), null, parent.status(),
                parent.startVersion(), parent.endVersion(), record.timestamp().toEpochMilli(), scope));
        }
        return observations;
    }

    private static String browserObservationGap(String criterion, String text,
        List<TaskControlService.Evidence> observations) {
        boolean click = text.contains("点击") || text.contains("click ");
        BrowserText expected = expectedBrowserText(criterion);
        boolean audit = LAYOUT_AUDIT.matcher(text.replace(expected.literal().toLowerCase(Locale.ROOT), "")).find();
        boolean visible = audit || text.matches("(?s).*(?:验证|确认|检查|看到|显示|出现|提示|可见|verify|confirm|visible|check ).*");
        if (!visible && !click) {
            return null;
        }
        Map<String, List<TaskControlService.Evidence>> byTab = new LinkedHashMap<>();
        String clickedTab = null;
        for (var observation : observations) {
            if (!ToolNames.BROWSER.equals(observation.tool()) || !successfulEvidence(observation)) {
                continue;
            }
            String scope = observation.operationKey().startsWith("browser-tab:") ? observation.operationKey() : "";
            String action = observation.target();
            String result = Objects.toString(observation.result(), "");
            if (result.startsWith("敏感登录或支付页面已隐藏") || result.startsWith("用户已接管浏览器") || result.startsWith("已拦截敏感支付")
                || "handoff".equals(action)) {
                clickedTab = null;
                byTab.clear();
                continue;
            }
            if (CLICKS.contains(action)) {
                clickedTab = scope;
                if (!visible) {
                    return null;
                }
            } else if (!click || scope.equals(clickedTab)) {
                byTab.computeIfAbsent(scope, ignored -> new ArrayList<>()).add(observation);
            }
        }
        if (click && clickedTab == null) {
            return "需引用真实浏览器的点击操作及后续观察";
        }
        boolean layout = text.matches("(?s).*(?:布局|溢出|重叠|对比度|断链图|layout|overflow|contrast).*");
        if (byTab.values().stream().anyMatch(tab -> matchesObservation(tab, expected, layout, audit))) {
            return null;
        }
        return expected.gap(click, audit);
    }

    private record BrowserText(String literal, boolean hidden) {
        String gap(boolean click, boolean audit) {
            String message = "需引用浏览器" + (click ? "操作后同一标签的" : "的") + "页面观察";
            if (audit) {
                message += "，需 inspect(layout=true) 检查通过";
            }
            if (!literal.isEmpty()) {
                message += (hidden ? "，用 wait(state=hidden) 确认不再显示“" : "，核对“") + literal + "”";
            }
            return message + (click ? "。已记录点击，请单独观察，不要重复提交" : "");
        }
    }

    private static BrowserText expectedBrowserText(String criterion) {
        Matcher quoted = Pattern.compile(TEXT_MARKER + "[“「\"]([^”」\"\\n]{1,100})[”」\"]").matcher(criterion);
        if (quoted.find()) {
            return new BrowserText(quoted.group(2), quoted.group(1) != null);
        }
        // 没有引号时只认明确的状态文案或显式标注的文本，不把“显示正常”等观察要求当成页面原文。
        Matcher plain =
            Pattern
                .compile(TEXT_MARKER + "(?:(?:文字|文案|文本|消息)\\s*[：:]\\s*([^，。！？,;；\\n]{1,80})"
                    + "|([\\p{IsHan}\\w-]{0,24}(?:成功|失败|完成|错误|超时|已保存|已提交))(?:的?提示)?(?=[，。！？,;；\\s]|$))")
                .matcher(criterion);
        return plain.find() ? new BrowserText(Objects.requireNonNullElse(plain.group(2), plain.group(3)).strip(),
            plain.group(1) != null) : new BrowserText("", false);
    }

    private static boolean matchesObservation(List<TaskControlService.Evidence> tab, BrowserText expected,
        boolean layout, boolean audit) {
        // 明确点名的布局检查与文案要求须在同一标签分别取得证据。
        boolean passed = (audit || layout)
            && tab.stream().anyMatch(e -> "inspect".equals(e.target()) && LAYOUT_PASSED.matcher(e.result()).find());
        if (audit && !passed) {
            return false;
        }
        if (passed && expected.literal().isEmpty()) {
            return true;
        }
        return tab.stream().anyMatch(e -> observesBrowserText(e.target(), e.result(), expected));
    }

    private static boolean observesBrowserText(String action, String result, BrowserText expected) {
        String literal = expected.literal();
        if (expected.hidden()) {
            return "wait".equals(action) && result.equals("文本状态已达成（hidden）：" + literal);
        }
        if ("wait".equals(action)) {
            String prefix = "文本状态已达成（visible）：";
            return result.startsWith(prefix) && !result.substring(prefix.length()).isBlank()
                && result.substring(prefix.length()).contains(literal);
        }
        if ("evaluate".equals(action) && Set.of("undefined", "false", "null", "[]", "{}").contains(result.strip())) {
            return false;
        }
        if (!Set.of("snapshot", "observe", "evaluate", "text").contains(action)) {
            return false;
        }
        return !result.isBlank() && (literal.isEmpty() || result.contains(literal));
    }

    /** 规范化验证命令的工作目录（不含检查类别），供更宽生命周期验证跨 Kind（如 compile -> test）安全覆盖。 */
    private static String verificationTarget(TaskControlService.Evidence evidence) {
        String target = Objects.toString(evidence == null ? "" : evidence.target(), "").replace('\\', '/').strip();
        while (target.startsWith("./")) {
            target = target.substring(2);
        }
        return target.isEmpty() ? "." : target;
    }

    /** 按规范化工作目录和检查类别核对历史记录。 */
    static String verificationScope(TaskControlService.Evidence evidence) {
        VerificationCheck.Kind kind =
            VerificationCheck.classifyCommand(commandFromCheck(evidence).toLowerCase(Locale.ROOT));
        return verificationTarget(evidence) + "|" + kind.name();
    }

    /**
     * 同一验证目标的判定键：覆盖域 + 测试选择器。同一批用例换无关开关重跑仍算同一目标，
     * 换测试子集则是另一个目标，不能互相掩盖。
     */
    static String verificationSubject(TaskControlService.Evidence evidence) {
        String command = commandFromCheck(evidence);
        if (command.isEmpty() || command.contains("…") || command.contains("...")) {
            // 显示层截断过的命令看不出是不是同一批用例，只按这条证据自己算，禁止跨证据覆盖。
            return "truncated|" + Objects.toString(evidence.id(), "");
        }
        return verificationScope(evidence) + "|" + VerificationCheck.commandKey(command);
    }

    /** 同一验证目标（或严格更宽的验证范围）之后有更新的合格通过时，先前那条失败不再代表当前结论。 */
    static boolean recovered(TaskControlService.Evidence failure, Iterable<TaskControlService.Evidence> latest) {
        String subject = verificationSubject(failure);
        String failureCmd = commandFromCheck(failure);
        String failureTarget = verificationTarget(failure);
        boolean failureTruncated = failureCmd.isEmpty() || failureCmd.contains("…") || failureCmd.contains("...");
        String failureKey = failureTruncated ? "" : VerificationCheck.commandKey(failureCmd);
        for (TaskControlService.Evidence candidate : latest) {
            if (!isQualifyingVerification(candidate)
                || candidate.observedAtEpochMillis() <= failure.observedAtEpochMillis()) {
                continue;
            }
            if (subject.equals(verificationSubject(candidate))) {
                return true;
            }
            if (!failureTruncated && failureTarget.equals(verificationTarget(candidate))) {
                String candCmd = commandFromCheck(candidate);
                if (!candCmd.isEmpty() && !candCmd.contains("…") && !candCmd.contains("...")
                    && VerificationCheck.supersedes(VerificationCheck.commandKey(candCmd), failureKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isQualifyingVerification(TaskControlService.Evidence evidence) {
        return successfulEvidence(evidence) && VerificationCheck.passingKind(evidence.check()).qualifies();
    }

    static boolean isUiWebOrApiPath(String path) {
        return GoalE2eEvidence.isUiWebOrApiPath(path);
    }

    static boolean touchesUiWebOrApiCode(Collection<String> changedPaths,
        List<TaskControlService.Evidence> evidenceList) {
        return GoalE2eEvidence.touchesUiWebOrApiCode(changedPaths, evidenceList);
    }

    static boolean isE2eCommand(String command) {
        return GoalE2eEvidence.isE2eCommand(command);
    }

    static boolean hasPassingCurrentE2eTest(List<TaskControlService.Evidence> evidenceList, String currentVersion) {
        return GoalE2eEvidence.hasPassingCurrentE2eTest(evidenceList, currentVersion);
    }

    static boolean hasBrowserRuntimeFailure(ObjectMapper mapper, TaskControlService.Evidence evidence) {
        return GoalE2eEvidence.hasBrowserRuntimeFailure(mapper, evidence);
    }

    static boolean isPassingBrowserRuntimeCheck(ObjectMapper mapper, TaskControlService.Evidence evidence) {
        return GoalE2eEvidence.isPassingBrowserRuntimeCheck(mapper, evidence);
    }

    static String browserRuntimeVerificationGap(ObjectMapper mapper, List<TaskControlService.Evidence> evidenceList,
        String currentVersion) {
        return GoalE2eEvidence.browserRuntimeVerificationGap(mapper, evidenceList, currentVersion);
    }

    static boolean isBrowserToolUnavailable(List<TaskControlService.Evidence> evidenceList) {
        return GoalE2eEvidence.isBrowserToolUnavailable(evidenceList);
    }

    /** 命令输出保留头部元信息、关键验证摘要与尾部输出，避免长日志丢掉中间 Checkstyle 或末尾 Tests run / BUILD SUCCESS。 */
    static String clipStoredResult(String tool, String value, int max) {
        String text = value == null ? "" : value;
        if (text.length() <= max) {
            return text;
        }
        if (COMMAND_OUTPUT_TOOLS.contains(tool) && max > 400) {
            String summary = verificationSummaryLine(text);
            String marker = summary.isEmpty() ? "\n...[中间输出已省略]...\n" : "\n...[中间输出已省略；关键摘要: " + summary + "]...\n";
            int head = Math.min(700, max / 4);
            int tail = Math.max(120, max - head - marker.length());
            if (head + marker.length() + tail > max) {
                head = Math.max(120, max - marker.length() - tail);
            }
            return text.substring(0, Math.min(head, text.length())) + marker
                + text.substring(Math.max(0, text.length() - tail));
        }
        return text.substring(0, max) + "\n[展示已截断，可按目标定向补查]";
    }

    /** 按类别提取验证命令输出中的关键统计与终态行（Checkstyle + 汇总测试数 + BUILD 状态），避免单类 Tests run 挤掉 Checkstyle 与总计。 */
    static String verificationSummaryLine(String commandResult) {
        if (commandResult == null || commandResult.isBlank()) {
            return "";
        }
        String checkstyle = "";
        String aggregateTests = "";
        String perClassTests = "";
        String buildStatus = "";
        List<String> otherTests = new ArrayList<>();
        for (String raw : commandResult.lines().toList()) {
            String line = raw.strip();
            if (isVerificationNoiseLine(line)) {
                continue;
            }
            if (CHECKSTYLE_SUMMARY_LINE.matcher(line).find()) {
                checkstyle = line;
            } else if (MAVEN_TESTS_RUN_LINE.matcher(line).find()) {
                if (MAVEN_PER_CLASS_TEST_LINE.matcher(line).find()) {
                    perClassTests = line;
                } else {
                    aggregateTests = line;
                }
            } else if (BUILD_STATUS_LINE.matcher(line).find()) {
                buildStatus = line;
            } else if (OTHER_TEST_SUMMARY_LINE.matcher(line).find()) {
                otherTests.remove(line);
                otherTests.add(line);
            }
        }
        return formatVerificationSummary(checkstyle, aggregateTests, perClassTests, otherTests, buildStatus);
    }

    private static boolean isVerificationNoiseLine(String line) {
        return line.isEmpty() || line.startsWith("隔离：") || line.startsWith("任务ID:") || line.startsWith("命令:")
            || line.startsWith("工作目录:") || line.startsWith("日志:");
    }

    private static String formatVerificationSummary(String checkstyle, String aggregateTests, String perClassTests,
        List<String> otherTests, String buildStatus) {
        List<String> summary = new ArrayList<>();
        if (!checkstyle.isEmpty()) {
            summary.add(checkstyle);
        }
        if (!aggregateTests.isEmpty()) {
            summary.add(aggregateTests);
        } else if (!otherTests.isEmpty()) {
            int start = Math.max(0, otherTests.size() - 2);
            summary.addAll(otherTests.subList(start, otherTests.size()));
        } else if (!perClassTests.isEmpty()) {
            summary.add(perClassTests);
        }
        if (!buildStatus.isEmpty()) {
            summary.add(buildStatus);
        }
        return summary.isEmpty() ? "" : Texts.oneLine(String.join(" | ", summary), 300);
    }

    /** 为 Goal 独立核验账本生成高信息密度结果摘要：命令跳过沙箱头直出关键验证/尾部输出，文件读取跳过分隔线。 */
    static String reviewResultPreview(TaskControlService.Evidence evidence) {
        String result = Objects.toString(evidence == null ? null : evidence.result(), "");
        if (result.isBlank()) {
            return "";
        }
        String tool = evidence.tool();
        if (COMMAND_OUTPUT_TOOLS.contains(tool)) {
            if (evidence.check() != null && !evidence.check().isBlank()) {
                return Texts.oneLine(result, 480);
            }
            String summary = compactCommandForReview(result);
            return Texts.oneLine(summary.isBlank() ? result : summary, 480);
        }
        if (ToolNames.READ_FILE.equals(tool)) {
            String cleaned = result.lines().filter(line -> !isDividerLine(line)).collect(Collectors.joining("\n"));
            return Texts.oneLine(cleaned.isBlank() ? result : cleaned, 480);
        }
        return Texts.oneLine(result, 360);
    }

    private static final List<String> COMMAND_BOILERPLATE_PREFIXES =
        List.of("隔离：", "任务ID:", "状态:", "工作目录:", "后台运行:", "超时秒数:", "PID:", "耗时:", "日志:");

    private static String compactCommandForReview(String result) {
        String command = "";
        String exitCode = "";
        List<String> bodyLines = new ArrayList<>();
        boolean inOutput = false;
        for (String raw : result.lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (!inOutput) {
                if (line.startsWith("命令:")) {
                    command = line;
                    continue;
                }
                if (line.startsWith("退出码:")) {
                    exitCode = line;
                    continue;
                }
                if (line.startsWith("输出:") || line.startsWith("输出（")) {
                    inOutput = true;
                    continue;
                }
                if (isCommandBoilerplate(line)) {
                    continue;
                }
            }
            bodyLines.add(line);
        }
        List<String> parts = new ArrayList<>();
        if (!command.isEmpty()) {
            parts.add(command);
        }
        if (!exitCode.isEmpty()) {
            parts.add(exitCode);
        }
        String verifySummary = verificationSummaryLine(result);
        if (!verifySummary.isEmpty()) {
            parts.add(verifySummary);
        } else if (!bodyLines.isEmpty()) {
            List<String> tail = bodyLines.subList(Math.max(0, bodyLines.size() - 4), bodyLines.size());
            parts.add(String.join(" | ", tail));
        }
        return String.join(" ; ", parts);
    }

    private static boolean isCommandBoilerplate(String line) {
        return COMMAND_BOILERPLATE_PREFIXES.stream().anyMatch(line::startsWith);
    }

    private static boolean isDividerLine(String raw) {
        String stripped = raw.strip();
        int pipe = stripped.indexOf(" | ");
        if (pipe > 0 && stripped.substring(0, pipe).chars().allMatch(Character::isDigit)) {
            stripped = stripped.substring(pipe + 3).strip();
        }
        if (stripped.length() < 8) {
            return false;
        }
        char first = stripped.charAt(0);
        if (first != '-' && first != '=' && first != '*') {
            return false;
        }
        for (int i = 1; i < stripped.length(); i++) {
            if (stripped.charAt(i) != first) {
                return false;
            }
        }
        return true;
    }

    static String hash(String text) {
        return Sha256.hex(Objects.toString(text, ""));
    }
}
