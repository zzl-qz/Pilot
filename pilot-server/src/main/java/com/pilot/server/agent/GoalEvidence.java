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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 归并目标执行记录中的命令与验证证据。 */
final class GoalEvidence {
    private static final Set<String> CLICKS = Set.of("click", "dblclick", "right_click");
    private static final Pattern LAYOUT_PASSED = Pattern.compile("^(?:[0-9]+×[0-9]+ )?DOM 和运行时检查通过(?:，|$)");
    private static final Pattern LAYOUT_AUDIT =
        Pattern.compile("布局审计|水平溢出|横向溢出|元素重叠|对比度不足|\\b(?:layout audit|horizontal overflow|low contrast)\\b");
    private static final String TEXT_MARKER = "(?:(不再|不|未|没有)(?:显示|出现)|显示|出现|看到|提示)\\s*";
    private static final Pattern TASK_ID = Pattern.compile("(?m)^任务ID: ([A-Za-z0-9_-]+)$");
    /** 前端 UI / Web 资源后缀（不含 .d.ts 类型声明与测试文件）。 */
    private static final Set<String> UI_WEB_SUFFIXES =
        Set.of(".tsx", ".ts", ".jsx", ".vue", ".svelte", ".css", ".scss", ".sass", ".less", ".html", ".htm");
    /** 后端或全栈常见代码后缀（用于识别服务端 Controller / Route / API 路径）。 */
    private static final Set<String> SERVER_CODE_SUFFIXES =
        Set.of(".java", ".kt", ".kts", ".groovy", ".js", ".mjs", ".cjs", ".py", ".go", ".rb", ".php", ".rs", ".cs");
    private static final Set<String> SERVER_WEB_API_DIRS = Set.of("controller", "controllers", "route", "routes",
        "router", "routers", "endpoint", "endpoints", "api", "web", "frontend", "pages", "views", "components");
    private static final Pattern SERVER_WEB_API_STEM =
        Pattern.compile(".*(?:controller|restcontroller|route|routes|router|endpoint|endpoints)$");
    private static final Pattern TEST_FILE_NAME = Pattern.compile(
        ".*(?:(?:\\.test|\\.spec|_test|_spec)\\.[^.]+|(?:test|tests|spec)\\.(?:java|kt|groovy|cs|go|py|rb|rs))$");
    private static final Pattern E2E_COMMAND_PATTERN =
        Pattern.compile(
            "(?:\\b(?:playwright|cypress|puppeteer|selenium|webdriver|wdio|testcafe|e2e|end-to-end)\\b"
                + "|test:e2e|e2e[-_.]test|e2e\\.spec|[a-z0-9_]+e2e(?:test|tests|spec|it)\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BROWSER_RUNTIME_FAILURE_TEXT = Pattern.compile(
        "(?:浏览器布局检查未通过|DOM\\s*和运行时检查未通过" + "|(?:控制台错误|console\\s*errors?)\\s*[:：=]\\s*[1-9]\\d*"
            + "|(?:网络错误|失败请求|network\\s*errors?|failed\\s*requests?)\\s*[:：=]\\s*[1-9]\\d*"
            + "|(?:页面异常|未捕获异常|page\\s*errors?|uncaught\\s*(?:error|exception))\\s*[:：=]\\s*[1-9]\\d*"
            + "|(?:水平溢出|横向溢出|元素重叠|对比度不足|horizontal\\s+overflow|element\\s+overlap)\\s*[:：=]?\\s*[1-9]\\d*)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern BROWSER_UNAVAILABLE_PATTERN =
        Pattern.compile("(?:浏览器不可用|浏览器未安装|浏览器启动失败|无法启动浏览器|未检测到浏览器|未启用浏览器|浏览器被禁用|浏览器服务不可用|无法连接.{0,12}(?:浏览器|cdp)"
            + "|\\bbrowser\\s+(?:is\\s+)?(?:unavailable|disabled|not\\s+installed|not\\s+available|failed\\s+to\\s+launch|executable\\s+not\\s+found)"
            + "|(?:chromium|chrome|playwright|puppeteer).{0,40}(?:not\\s+found|not\\s+installed|executable\\s+doesn't\\s+exist|failed\\s+to\\s+launch|unavailable|missing)"
            + "|failed\\s+to\\s+launch\\s+(?:the\\s+)?browser"
            + "|cdp\\s+(?:endpoint\\s+)?(?:unavailable|unreachable|connection\\s+refused)"
            + "|no\\s+usable\\s+sandbox|missing\\s+x\\s+server|cannot\\s+open\\s+display)", Pattern.CASE_INSENSITIVE);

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
        boolean explicitRun = text.matches("(?s).*(?:运行|执行|跑一下|跑完)(?:项目的?|全部|相关|定向|单元|集成|回归|端到端)*测试.*")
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

    /** 按规范化工作目录和检查类别核对历史记录。 */
    static String verificationScope(TaskControlService.Evidence evidence) {
        String target = Objects.toString(evidence == null ? "" : evidence.target(), "").replace('\\', '/').strip();
        while (target.startsWith("./")) {
            target = target.substring(2);
        }
        if (target.isEmpty()) {
            target = ".";
        }
        VerificationCheck.Kind kind =
            VerificationCheck.classifyCommand(commandFromCheck(evidence).toLowerCase(Locale.ROOT));
        return target + "|" + kind.name();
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

    /** 同一验证目标之后有更新的合格通过时，先前那条失败不再代表当前结论。 */
    static boolean recovered(TaskControlService.Evidence failure, Iterable<TaskControlService.Evidence> latest) {
        String subject = verificationSubject(failure);
        for (TaskControlService.Evidence candidate : latest) {
            if (isQualifyingVerification(candidate)
                && candidate.observedAtEpochMillis() > failure.observedAtEpochMillis()
                && subject.equals(verificationSubject(candidate))) {
                return true;
            }
        }
        return false;
    }

    static boolean isQualifyingVerification(TaskControlService.Evidence evidence) {
        return successfulEvidence(evidence) && VerificationCheck.passingKind(evidence.check()).qualifies();
    }

    /** 判断路径是否属于 UI / Web 前端代码或服务端 Controller / Route 代码（排除纯测试、文档与临时文件）。 */
    static boolean isUiWebOrApiPath(String path) {
        if (path == null || path.isBlank() || !VerificationCheck.isVerifiableFile(path)) {
            return false;
        }
        String normalized = path.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        if (normalized.isEmpty() || normalized.endsWith(".d.ts")) {
            return false;
        }
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        if (normalized.startsWith("src/test/") || normalized.contains("/src/test/")
            || normalized.contains("/__tests__/") || normalized.contains("/__mocks__/")
            || TEST_FILE_NAME.matcher(leaf).matches()) {
            return false;
        }
        if (UI_WEB_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return true;
        }
        if (SERVER_CODE_SUFFIXES.stream().noneMatch(normalized::endsWith)) {
            return false;
        }
        int dot = leaf.lastIndexOf('.');
        String stem = dot > 0 ? leaf.substring(0, dot) : leaf;
        if (SERVER_WEB_API_STEM.matcher(stem).matches()) {
            return true;
        }
        if (slash > 0) {
            for (String segment : normalized.substring(0, slash).split("/")) {
                if (SERVER_WEB_API_DIRS.contains(segment)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 判断本次 Goal 的实际代码改动是否涉及 UI / Web / API 层。 */
    static boolean touchesUiWebOrApiCode(Collection<String> changedPaths,
        List<TaskControlService.Evidence> evidenceList) {
        if (changedPaths != null && changedPaths.stream().anyMatch(GoalEvidence::isUiWebOrApiPath)) {
            return true;
        }
        if (evidenceList == null) {
            return false;
        }
        return evidenceList.stream().anyMatch(
            e -> ToolNames.FILE_EDITS.contains(e.tool()) && successfulEvidence(e) && isUiWebOrApiPath(e.target()));
    }

    /** 判断验证命令是否属于 E2E 端到端测试（如 Playwright/Cypress/Selenium/test:e2e/*E2ETest）。 */
    static boolean isE2eCommand(String command) {
        String key = VerificationCheck.commandKey(command);
        return !key.isBlank() && E2E_COMMAND_PATTERN.matcher(key).find();
    }

    /** 当前源码版本是否存在已通过的 E2E 测试且无未恢复的 E2E 测试失败。 */
    static boolean hasPassingCurrentE2eTest(List<TaskControlService.Evidence> evidenceList, String currentVersion) {
        if (evidenceList == null || evidenceList.isEmpty() || currentVersion == null || currentVersion.isBlank()) {
            return false;
        }
        Map<String, TaskControlService.Evidence> latest = latestChecks(evidenceList);
        boolean hasPass = false;
        for (TaskControlService.Evidence check : latest.values()) {
            if (!currentVersion.equals(check.endVersion()) || EvidenceStatus.STALE.is(check.status())
                || !isE2eCommand(check.check())) {
                continue;
            }
            if (isQualifyingVerification(check)) {
                hasPass = true;
            } else if (!EvidenceStatus.RUNNING.is(check.status()) && !recovered(check, latest.values())) {
                return false;
            }
        }
        return hasPass;
    }

    /** 检测单条浏览器证据是否包含未通过的布局、控制台或网络失败。 */
    static boolean hasBrowserRuntimeFailure(ObjectMapper mapper, TaskControlService.Evidence evidence) {
        if (evidence == null || !ToolNames.BROWSER.equals(evidence.tool())) {
            return false;
        }
        String action = Objects.toString(evidence.target(), "");
        if (!Set.of("observe", "inspect").contains(action)) {
            return false;
        }
        if (!EvidenceStatus.SUCCESS.is(evidence.status()) && !WireEnum.in(evidence.status(), EvidenceStatus.RUNNING,
            EvidenceStatus.SKIPPED, EvidenceStatus.STALE, EvidenceStatus.STOPPING)) {
            return true;
        }
        String result = Objects.toString(evidence.result(), "");
        if (BROWSER_RUNTIME_FAILURE_TEXT.matcher(result).find()) {
            return true;
        }
        if (mapper == null) {
            return false;
        }
        String jsonLine = firstJsonLine(result);
        if (jsonLine.isEmpty()) {
            return false;
        }
        try {
            JsonNode payload = mapper.readTree(jsonLine);
            JsonNode audit = payload.path("layoutAudit");
            if (audit.isObject() && ((!audit.path("pass").isMissingNode() && !audit.path("pass").asBoolean(true))
                || audit.path("truncated").asBoolean(false))) {
                return true;
            }
            return hasNonEmptyErrorField(payload, "consoleErrors", "networkErrors", "pageErrors", "failedRequests",
                "consoleErrorCount", "networkErrorCount", "pageErrorCount", "failedRequestCount");
        } catch (JacksonException ignored) {
            return false;
        }
    }

    private static String firstJsonLine(String result) {
        if (result == null || result.isBlank()) {
            return "";
        }
        return result.lines().limit(4).map(String::strip).filter(line -> line.startsWith("{")).findFirst().orElse("");
    }

    private static boolean hasNonEmptyErrorField(JsonNode payload, String... fields) {
        for (String field : fields) {
            JsonNode node = payload.path(field);
            if (node.isArray() && !node.isEmpty()) {
                return true;
            }
            if (node.isNumber() && node.asInt(0) > 0) {
                return true;
            }
        }
        return false;
    }

    /** 判断单条浏览器证据是否为当前版本有效的运行时验证通过（observe 或 layout=true 的 inspect）。 */
    static boolean isPassingBrowserRuntimeCheck(ObjectMapper mapper, TaskControlService.Evidence evidence) {
        if (evidence == null || !ToolNames.BROWSER.equals(evidence.tool()) || !successfulEvidence(evidence)) {
            return false;
        }
        String action = Objects.toString(evidence.target(), "");
        String result = Objects.toString(evidence.result(), "");
        if (result.startsWith("敏感登录或支付页面已隐藏") || result.startsWith("用户已接管浏览器") || result.startsWith("已拦截敏感支付")) {
            return false;
        }
        if (hasBrowserRuntimeFailure(mapper, evidence)) {
            return false;
        }
        if ("inspect".equals(action)) {
            return LAYOUT_PASSED.matcher(result).find() || (mapper != null && passedLayoutInspection(mapper, result));
        }
        return "observe".equals(action) && !result.isBlank();
    }

    /**
     * 评估当前源码版本是否满足 UI/Web/API 改动的真实浏览器运行时验证门禁。
     * 返回 {@code null} 表示已具备有效的 observe/inspect(layout=true) 证据且无未修复布局/控制台/网络失败。
     */
    static String browserRuntimeVerificationGap(ObjectMapper mapper, List<TaskControlService.Evidence> evidenceList,
        String currentVersion) {
        if (evidenceList == null || currentVersion == null || currentVersion.isBlank()) {
            return "改动涉及 UI/Web/API 且已注册浏览器工具，需补充当前版本的真实浏览器运行时验证（observe 或 inspect(layout=true)）或通过 E2E 测试";
        }
        boolean hasPass = false;
        boolean unrecoveredLayoutFailure = false;
        boolean unrecoveredRuntimeFailure = false;
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!ToolNames.BROWSER.equals(evidence.tool()) || !currentVersion.equals(evidence.endVersion())
                || EvidenceStatus.STALE.is(evidence.status())) {
                continue;
            }
            String action = Objects.toString(evidence.target(), "");
            String result = Objects.toString(evidence.result(), "");
            if ("handoff".equals(action) || result.startsWith("敏感登录或支付页面已隐藏") || result.startsWith("用户已接管浏览器")
                || result.startsWith("已拦截敏感支付")) {
                hasPass = false;
                continue;
            }
            if ("inspect".equals(action)) {
                if (hasBrowserRuntimeFailure(mapper, evidence)) {
                    unrecoveredLayoutFailure = true;
                    unrecoveredRuntimeFailure = true;
                } else if (isPassingBrowserRuntimeCheck(mapper, evidence)) {
                    hasPass = true;
                    unrecoveredLayoutFailure = false;
                    unrecoveredRuntimeFailure = false;
                }
            } else if ("observe".equals(action)) {
                if (hasBrowserRuntimeFailure(mapper, evidence)) {
                    unrecoveredRuntimeFailure = true;
                } else if (isPassingBrowserRuntimeCheck(mapper, evidence)) {
                    hasPass = true;
                    unrecoveredRuntimeFailure = false;
                }
            }
        }
        if (unrecoveredLayoutFailure) {
            return "当前版本浏览器布局检查存在未修复失败，请修复后重新执行 browser inspect(layout=true) 验证";
        }
        if (unrecoveredRuntimeFailure) {
            return "当前版本浏览器运行时存在未修复的控制台/网络错误，请修复后重新执行 browser observe 或 inspect(layout=true) 验证";
        }
        if (!hasPass) {
            return "改动涉及 UI/Web/API 且已注册浏览器工具，需补充当前版本的真实浏览器运行时验证（browser observe 或 inspect(layout=true) 且无布局/控制台/网络失败）或通过 E2E 测试";
        }
        return null;
    }

    /**
     * 检测浏览器工具在当前会话中是否已明确报错不可用（如 Chromium 未安装、CDP 连接拒绝、无图形环境等），
     * 以便门禁优雅降级，防止在环境缺失时无限催办死循环。
     */
    static boolean isBrowserToolUnavailable(List<TaskControlService.Evidence> evidenceList) {
        if (evidenceList == null || evidenceList.isEmpty()) {
            return false;
        }
        boolean unavailable = false;
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!ToolNames.BROWSER.equals(evidence.tool()) && !ToolNames.BROWSER_AGENT.equals(evidence.tool())) {
                continue;
            }
            String result = Objects.toString(evidence.result(), "");
            boolean matchesUnavailable = BROWSER_UNAVAILABLE_PATTERN.matcher(result).find();
            if (matchesUnavailable) {
                unavailable = true;
            } else if (successfulEvidence(evidence)) {
                unavailable = false;
            }
        }
        return unavailable;
    }

    static String hash(String text) {
        return Sha256.hex(Objects.toString(text, ""));
    }
}
