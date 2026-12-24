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
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import lombok.Getter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * 归并目标执行记录中的命令、浏览器观察与验证证据，摘要裁剪委托给 {@link GoalEvidenceSummary}。
 */
final class GoalEvidence {

    private static final Set<String> CLICKS = Set.of("click", "dblclick", "right_click");
    private static final Pattern LAYOUT_PASSED = Pattern.compile("^(?:[0-9]+×[0-9]+ )?DOM 和运行时检查通过(?:，|$)");
    private static final Pattern LAYOUT_AUDIT =
        Pattern.compile("布局审计|水平溢出|横向溢出|元素重叠|对比度不足|\\b(?:layout audit|horizontal overflow|low contrast)\\b");
    private static final String TEXT_MARKER = "(?:(不再|不|未|没有)(?:显示|出现)|显示|出现|看到|提示)\\s*";
    private static final Pattern QUOTED_BROWSER_TEXT = Pattern.compile(TEXT_MARKER + "[“「\"]([^”」\"\\n]{1,100})[”」\"]");
    private static final Pattern PLAIN_BROWSER_TEXT = Pattern.compile(
        TEXT_MARKER + "(?:(?:文字|文案|文本|消息)\\s*[：:]\\s*([^，。！？,;；\\n]{1,80})"
            + "|([\\p{IsHan}\\w-]{0,24}(?:成功|失败|完成|错误|超时|已保存|已提交))(?:的?提示)?(?=[，。！？,;；\\s]|$))");
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    private static final Pattern CHECK_OPERATION_SUFFIX = Pattern.compile(":(?:check:[0-9]+|pending-check)$");
    private static final Pattern EXPLICIT_RUN_ZH =
        Pattern.compile("(?s).*(?:运行|执行|跑一下|跑完)(?:项目的?|全部|相关|定向|单元|集成|回归|端到端)*+测试.*");
    private static final Pattern EXPLICIT_RUN_EN = Pattern.compile("(?s).*\\brun (?:the )?(?:unit |integration )?tests\\b.*");
    private static final Pattern EXPLICIT_RUN_NEGATION =
        Pattern.compile("(?s).*(?:无需|不必|不用|不要|禁止|如何|怎么|do not|don't).{0,6}(?:跑|运行|执行|run).*");
    private static final Pattern BROWSER_MENTION =
        Pattern.compile("(?s).*(?:(?:使用|用|在|打开|通过)(?:真实|本地)?浏览器|(?:in|using) (?:a |the )?(?:real )?browser).*");
    private static final Pattern BROWSER_NEGATION =
        Pattern.compile("(?s).*(?:无需|不必|不用|不要|禁止|如何|怎么|do not|don't).{0,10}(?:浏览器|browser).*");
    private static final Pattern BROWSER_VISIBLE =
        Pattern.compile("(?s).*(?:验证|确认|检查|看到|显示|出现|提示|可见|verify|confirm|visible|check ).*");
    private static final Pattern BROWSER_LAYOUT =
        Pattern.compile("(?s).*(?:布局|溢出|重叠|对比度|断链图|layout|overflow|contrast).*");

    private GoalEvidence() {
    }

    /** 永久保留改动、有效验证和仍在运行的后台命令；普通观察只保留最近窗口。 */
    static ArrayList<TaskControlService.Evidence> trimEvidence(List<TaskControlService.Evidence> all) {
        if (all.size() <= 160) return new ArrayList<>(all);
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
        if (result.size() <= 220) return result;
        // 无论普通窗口多大，未结束 task 的启动版本都不能被尾裁掉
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
        // 固定保留的检查仍按原始时间顺序输出，不能让旧失败在裁剪后覆盖较新的通过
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

    /** 找出已经拿到最终状态的后台命令，免得旧的启动记录一直显示运行中。 */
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
        // 同一任务可能既有启动记录又有结束记录，后者到了就不用再等前者。
        Set<String> completedTasks = completedTasks(evidenceList);
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!isVerificationAttempt(evidence)) continue;
            if (EvidenceStatus.RUNNING.is(evidence.status()) && completedTasks.contains(taskId(evidence))) continue;
            String command = commandFromCheck(evidence);
            String operation = evidence.operationKey();
            // 去掉单次检查的序号，同一目录下重复跑的同一条命令只保留一份结果。
            String identity =
                operation.startsWith("command:") ? CHECK_OPERATION_SUFFIX.matcher(operation).replaceFirst("")
                    : "command:" + hash(Objects.toString(evidence.target(), "") + "\n" + command);
            var previous = latest.get(identity);
            // 这次一个测试都没跑，不能把同一版本上真实发生过的失败冲掉。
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
        boolean explicitRun = EXPLICIT_RUN_ZH.matcher(text).matches() || EXPLICIT_RUN_EN.matcher(text).matches();
        if (explicitRun && !EXPLICIT_RUN_NEGATION.matcher(text).matches()
            && observations.stream()
                .noneMatch(e -> VerificationCheck.passingKind(e.check()) == VerificationCheck.Kind.TEST)) {
            return "需要引用当前版本实际运行并通过的测试记录";
        }
        boolean browser = BROWSER_MENTION.matcher(text).matches();
        if (!browser || BROWSER_NEGATION.matcher(text).matches()) {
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

    /** 仅保留本次委派的宿主动作和观察；接管后需重取证据，跨标签页不能拼接一次操作。 */
    static List<TaskControlService.Evidence> browserObservations(String session, TaskControlService.Evidence parent,
        List<BrowserEvidenceRecord> records) {
        List<TaskControlService.Evidence> observations = new ArrayList<>();
        for (BrowserEvidenceRecord record : records) {
            if (!session.equals(record.sessionId()) || record.browserSessionId().isBlank()) continue;
            if ("handoff".equals(record.action()) || !record.gateKind().isBlank()) {
                observations.clear();
                continue;
            }
            boolean click = CLICKS.contains(record.action());
            boolean observationOnlyFailed = click && "error".equals(record.status())
                && BrowserEvidenceRecord.OBSERVATION_FAILED.equals(record.summary());
            if (!"ok".equals(record.status()) && !observationOnlyFailed) continue;
            if (!click
                && !Set.of("snapshot", "observe", "inspect", "screenshot", "text", "wait").contains(record.action())) {
                continue;
            }
            // 无标签编号时只能证明单步，不能推定点击和下一次观察来自同一页面
            String tab = record.tabId().isBlank() ? "unknown:" + record.id() : "tab:" + record.tabId();
            String scope = "browser-tab:" + hash(parent.id() + "\n" + record.browserSessionId() + "\n" + tab);
            observations.add(new TaskControlService.Evidence(record.id(), ToolNames.BROWSER, record.action(),
                SecretScrubber.scrub(record.summary()), parent.endVersion(), null, parent.status(),
                parent.startVersion(), parent.endVersion(), record.timestamp().toEpochMilli(), scope));
        }
        return observations;
    }

    /** 验收要求先点击再看结果时，两步得发生在同一个标签页，顺序也不能反。 */
    private static String browserObservationGap(String criterion, String text,
        List<TaskControlService.Evidence> observations) {
        boolean click = text.contains("点击") || text.contains("click ");
        BrowserText expected = expectedBrowserText(criterion);
        // 先排除用户要求核对的文字，避免把按钮名称里的“布局检查”当成另一条要求。
        boolean audit = LAYOUT_AUDIT.matcher(text.replace(expected.getLiteral().toLowerCase(Locale.ROOT), "")).find();
        boolean visible = audit || BROWSER_VISIBLE.matcher(text).matches();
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
            // 中间被拦截或转交用户，前后的观察不能再拼成一次完整操作。
            if (isBlockedBrowserAction(action, result)) {
                clickedTab = null;
                byTab.clear();
                continue;
            }
            if (CLICKS.contains(action) && !visible) return null;
            if (CLICKS.contains(action)) {
                clickedTab = scope;
                continue;
            }
            // 要求点击后再看的，只收点击所在标签页的后续观察。
            if (!click || scope.equals(clickedTab)) {
                byTab.computeIfAbsent(scope, ignored -> new ArrayList<>()).add(observation);
            }
        }
        if (click && clickedTab == null) {
            return "需引用真实浏览器的点击操作及后续观察";
        }
        boolean layout = BROWSER_LAYOUT.matcher(text).matches();
        if (byTab.values().stream().anyMatch(tab -> matchesObservation(tab, expected, layout, audit))) {
            return null;
        }
        return expected.gap(click, audit);
    }

    private static boolean isBlockedBrowserAction(String action, String result) {
        return "handoff".equals(action) || result.startsWith("敏感登录或支付页面已隐藏") || result.startsWith("用户已接管浏览器")
            || result.startsWith("已拦截敏感支付");
    }

    @Getter
    private static class BrowserText {

        private final String literal; // 期望在页面中出现或消失的文本
        private final boolean hidden; // 是否要求确认文本不再显示

        BrowserText(String literal, boolean hidden) {
            this.literal = literal;
            this.hidden = hidden;
        }

        /** 已经点过就只让模型核对结果，别为了补证据再提交一遍。 */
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

    /** 优先按引号取完整原文，同时区分要看到它还是等它消失。 */
    private static BrowserText expectedBrowserText(String criterion) {
        Matcher quoted = QUOTED_BROWSER_TEXT.matcher(criterion);
        if (quoted.find()) {
            return new BrowserText(quoted.group(2), quoted.group(1) != null);
        }
        // 没有引号时只认明确的状态文案或显式标注的文本，不把“显示正常”等观察要求当成页面原文
        Matcher plain = PLAIN_BROWSER_TEXT.matcher(criterion);
        if (!plain.find()) {
            return new BrowserText("", false);
        }
        String matched = plain.group(2) != null ? plain.group(2) : plain.group(3);
        return new BrowserText(matched.strip(), plain.group(1) != null);
    }

    /** 布局和指定文字要在同一个标签页核对，缺了哪项都不能算通过。 */
    private static boolean matchesObservation(List<TaskControlService.Evidence> tab, BrowserText expected,
        boolean layout, boolean audit) {
        // 明确点名的布局检查与文案要求须在同一标签分别取得证据
        boolean passed = (audit || layout)
            && tab.stream().anyMatch(e -> "inspect".equals(e.target()) && LAYOUT_PASSED.matcher(e.result()).find());
        if (audit && !passed) {
            return false;
        }
        if (passed && expected.getLiteral().isEmpty()) {
            return true;
        }
        return tab.stream().anyMatch(e -> observesBrowserText(e.target(), e.result(), expected));
    }

    /** 可见性要看浏览器实际返回的内容，光有调用记录还不够。 */
    private static boolean observesBrowserText(String action, String result, BrowserText expected) {
        String literal = expected.getLiteral();
        // 快照里没搜到不等于已经隐藏，得等浏览器确认这个状态。
        if (expected.isHidden()) {
            return "wait".equals(action) && result.equals("文本状态已达成（hidden）：" + literal);
        }
        if ("wait".equals(action)) {
            String prefix = "文本状态已达成（visible）：";
            return result.startsWith(prefix) && !result.substring(prefix.length()).isBlank()
                && result.substring(prefix.length()).contains(literal);
        }
        // 脚本执行成功却没返回有效内容，也不能当成页面观察。
        if ("evaluate".equals(action) && Set.of("undefined", "false", "null", "[]", "{}").contains(result.strip())) {
            return false;
        }
        if (!Set.of("snapshot", "observe", "evaluate", "text").contains(action)) {
            return false;
        }
        return !result.isBlank() && (literal.isEmpty() || result.contains(literal));
    }

    // 规范化验证命令的工作目录（不含检查类别），供更宽生命周期验证跨 Kind 安全覆盖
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

    /** 同一验证目标的判定键：覆盖域 + 测试选择器；换测试子集视为不同目标，不能互相掩盖。 */
    static String verificationSubject(TaskControlService.Evidence evidence) {
        String command = commandFromCheck(evidence);
        if (command.isEmpty() || command.contains("…") || command.contains("...")) {
            // 显示层截断过的命令看不出是不是同一批用例，只按这条证据自己算，禁止跨证据覆盖
            return "truncated|" + Objects.toString(evidence.id(), "");
        }
        return verificationScope(evidence) + "|" + VerificationCheck.commandKey(command);
    }

    /** 同一验证目标（或严格更宽的验证范围）之后有更新的合格通过时，先前那条失败不再代表当前结论。 */
    static boolean recovered(TaskControlService.Evidence failure, Iterable<TaskControlService.Evidence> latest) {
        String subject = verificationSubject(failure);
        String failureCmd = commandFromCheck(failure);
        String failureTarget = verificationTarget(failure);
        // 命令被截断时无法可靠判断检查范围，不能拿省略号前面的部分去猜。
        boolean failureTruncated = failureCmd.isEmpty() || failureCmd.contains("…") || failureCmd.contains("...");
        String failureKey = failureTruncated ? "" : VerificationCheck.commandKey(failureCmd);
        for (TaskControlService.Evidence candidate : latest) {
            // 通过记录必须晚于这次失败，之前通过过没有用。
            if (!isQualifyingVerification(candidate)
                || candidate.observedAtEpochMillis() <= failure.observedAtEpochMillis()) {
                continue;
            }
            if (subject.equals(verificationSubject(candidate))) return true;
            if (failureTruncated || !failureTarget.equals(verificationTarget(candidate))) continue;
            if (supersedesCommand(commandFromCheck(candidate), failureKey)) return true;
        }
        return false;
    }

    /** 只有拿到完整命令，才能判断后面的检查是否包含之前失败的范围。 */
    private static boolean supersedesCommand(String candCmd, String failureKey) {
        if (candCmd.isEmpty() || candCmd.contains("…") || candCmd.contains("...")) return false;
        return VerificationCheck.supersedes(VerificationCheck.commandKey(candCmd), failureKey);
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

    static String clipStoredResult(String tool, String value, int max) {
        return GoalEvidenceSummary.clipStoredResult(tool, value, max);
    }

    static String verificationSummaryLine(String commandResult) {
        return GoalEvidenceSummary.verificationSummaryLine(commandResult);
    }

    static String reviewResultPreview(TaskControlService.Evidence evidence) {
        return GoalEvidenceSummary.reviewResultPreview(evidence);
    }

    static String hash(String text) {
        return Sha256.hex(Objects.toString(text, ""));
    }
}
