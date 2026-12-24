package com.pilot.server.agent;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 页面或接口改过以后，判断这一版有没有真的运行过、检查过，以及先前观察到的错误是否已经修好。
 */
final class GoalE2eEvidence {

    static final String BACKEND_INTEGRATION_MARKER = "[BACKEND_INTEGRATION_TEST]"; // 后端集成测试证据标记
    private static final Pattern LAYOUT_PASSED = Pattern.compile("^(?:[0-9]+×[0-9]+ )?DOM 和运行时检查通过(?:，|$)");
    // 前端 UI / Web 资源后缀（不含 .d.ts 类型声明与测试文件）
    private static final Set<String> UI_WEB_SUFFIXES =
        Set.of(".tsx", ".ts", ".jsx", ".vue", ".svelte", ".css", ".scss", ".sass", ".less", ".html", ".htm");
    // 后端或全栈常见代码后缀（用于识别服务端 Controller / Route / API 路径）
    private static final Set<String> SERVER_CODE_SUFFIXES =
        Set.of(".java", ".kt", ".kts", ".groovy", ".js", ".mjs", ".cjs", ".py", ".go", ".rb", ".php", ".rs", ".cs");
    private static final Set<String> SERVER_WEB_API_DIRS = Set.of("controller", "controllers", "route", "routes",
        "router", "routers", "endpoint", "endpoints", "api", "web", "frontend", "pages", "views", "components");
    private static final Pattern SERVER_WEB_API_STEM =
        Pattern.compile(".*(?:controller|restcontroller|route|routes|router|endpoint|endpoints)$");
    // 明确属于后端数据存储/配置/领域/工具类的文件名后缀；即便位于 route/api/web 包下也不应触发浏览器 UI 门禁
    private static final Set<String> NON_WEB_BACKEND_STEM_SUFFIXES =
        Set.of("store", "storeimpl", "repository", "repositoryimpl", "dao", "mapper", "entity", "model", "dto",
            "schema", "config", "configuration", "properties", "options", "settings", "service", "serviceimpl",
            "manager", "client", "codec", "serializer", "deserializer", "parser", "validator", "formatter", "util",
            "utils", "helper", "exception", "event", "record", "state", "snapshot", "cache", "metrics", "registry",
            "loader", "factory", "builder", "adapter", "provider", "spec", "policy");
    private static final Pattern TEST_FILE_NAME = Pattern.compile(
        ".*(?:(?:\\.test|\\.spec|_test|_spec)\\.[^.]+|(?:test|tests|spec)\\.(?:java|kt|groovy|cs|go|py|rb|rs))$");
    private static final Pattern E2E_COMMAND_PATTERN =
        Pattern.compile(
            "(?:\\b(?:playwright|cypress|puppeteer|selenium|webdriver|wdio|testcafe|e2e|end-to-end)\\b"
                + "|test:e2e|e2e[-_.]test|e2e\\.spec|[a-z0-9_]+e2e(?:test|tests|spec|it)\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INTEGRATION_COMMAND_PATTERN = Pattern.compile(
        "(?:(?i:\\b(?:integration[-_.]?test|integrationtest|failsafe:integration-test|verify)\\b)|[A-Za-z0-9_]+(?:IntegrationTest|WebTest|MvcTest|HttpTest|ApiTest|IT)\\b)");
    private static final Pattern INTEGRATION_RESULT_CLASS = Pattern
        .compile("(?:Running|-- in)\\s+[A-Za-z0-9_.$]*(?:IntegrationTest|WebTest|MvcTest|HttpTest|ApiTest|IT)\\b");
    private static final Pattern NARROW_TEST_SELECTOR =
        Pattern.compile("(?i)(?:-Dtest=|--tests\\b|--test-name-pattern\\b|(?:^|\\s)-k\\s|(?:^|\\s)-run\\s)");
    // 仅认真正的整包/类通配选择器（如 -Dtest=com.rover.admin.**），绝不放行多个普通单测类的逗号清单
    private static final Pattern BROAD_BACKEND_SELECTOR = Pattern.compile("(?i)(?:-Dtest=\\S*\\*|--tests\\s+\\S*\\*)");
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

    private GoalE2eEvidence() {
    }

    /** 判断路径是否属于 UI / Web 前端代码或服务端 Controller / Route 代码（排除纯测试、文档与临时文件）。 */
    static boolean isUiWebOrApiPath(String path) {
        if (path == null || path.isBlank() || !VerificationCheck.isVerifiableFile(path)) {
            return false;
        }
        String normalized = normalizePath(path);
        // 单改类型声明或测试代码，不代表用户实际看到的页面或接口发生了变化。
        if (normalized.isEmpty() || normalized.endsWith(".d.ts") || isTestPath(normalized)) {
            return false;
        }
        if (UI_WEB_SUFFIXES.stream().anyMatch(normalized::endsWith)) {
            return true;
        }
        // 后端文件还得看目录和文件名，避免普通业务类也触发页面验收。
        if (SERVER_CODE_SUFFIXES.stream().noneMatch(normalized::endsWith)) {
            return false;
        }
        return matchesServerWebApiPath(normalized);
    }

    /** 判断本次 Goal 的实际代码改动是否涉及 UI / Web / API 层。 */
    static boolean touchesUiWebOrApiCode(Collection<String> changedPaths,
        List<TaskControlService.Evidence> evidenceList) {
        if (changedPaths != null && changedPaths.stream().anyMatch(GoalE2eEvidence::isUiWebOrApiPath)) {
            return true;
        }
        return evidenceList != null && evidenceList.stream().anyMatch(e -> ToolNames.FILE_EDITS.contains(e.tool())
            && GoalEvidence.successfulEvidence(e) && isUiWebOrApiPath(e.target()));
    }

    /** 判断改动是否触及前端 UI 资源（排除服务端纯 API 代码）。 */
    static boolean touchesFrontendUiCode(Collection<String> changedPaths,
        List<TaskControlService.Evidence> evidenceList) {
        if (changedPaths != null && changedPaths.stream().anyMatch(GoalE2eEvidence::isFrontendUiPath)) {
            return true;
        }
        return evidenceList != null && evidenceList.stream().anyMatch(e -> ToolNames.FILE_EDITS.contains(e.tool())
            && GoalEvidence.successfulEvidence(e) && isFrontendUiPath(e.target()));
    }

    /** 单独判断前端页面改动，方便和只改服务端接口的情况区分。 */
    private static boolean isFrontendUiPath(String path) {
        if (path == null || path.isBlank() || !VerificationCheck.isVerifiableFile(path)) {
            return false;
        }
        String normalized = normalizePath(path);
        return !normalized.isEmpty() && !normalized.endsWith(".d.ts") && !isTestPath(normalized)
            && UI_WEB_SUFFIXES.stream().anyMatch(normalized::endsWith);
    }

    /** 当前源码版本是否存在已通过的后端集成/全模块测试且无未恢复真实失败。 */
    static boolean hasPassingCurrentIntegrationTest(List<TaskControlService.Evidence> evidenceList,
        String currentVersion) {
        if (evidenceList == null || evidenceList.isEmpty() || currentVersion == null || currentVersion.isBlank()) {
            return false;
        }
        // 同一条检查可能跑过多次，只看最后一次对应的版本。
        Map<String, TaskControlService.Evidence> latest = GoalEvidence.latestChecks(evidenceList);
        boolean hasPass = false;
        for (TaskControlService.Evidence check : latest.values()) {
            if (!currentVersion.equals(check.endVersion()) || EvidenceStatus.STALE.is(check.status())) {
                continue;
            }
            String key = VerificationCheck.commandKey(check.check());
            String result = Objects.toString(check.result(), "");
            // 有些命令没明说跑集成测试，实际输出里的测试类名也能说明跑了什么。
            boolean matchedResult =
                result.contains(BACKEND_INTEGRATION_MARKER) || INTEGRATION_RESULT_CLASS.matcher(result).find();
            if (key.isBlank() || (!isIntegrationOrFullModuleTest(key) && !matchedResult)) {
                continue;
            }
            // 找到通过记录还要继续看，后面可能有另一项没通过。
            if (GoalEvidence.isQualifyingVerification(check)) {
                hasPass = true;
            } else if (!EvidenceStatus.RUNNING.is(check.status()) && !GoalEvidence.recovered(check, latest.values())
                && !GoalExecutionPolicy.isBroadEnvOnlySuiteFailure(check)) {
                return false;
            }
        }
        return hasPass;
    }

    /** 基于完整未截断命令或实际 Surefire/JUnit 运行输出，识别真正跑过的后端集成/Web 测试。 */
    static boolean isBackendIntegrationOutput(String actualCommand, String checkLine, String rawOutput) {
        String key = VerificationCheck.commandKey(checkLine);
        if (VerificationCheck.classifyCommand(key) != VerificationCheck.Kind.TEST
            && VerificationCheck.classifyCommand(Objects.toString(actualCommand, "")) != VerificationCheck.Kind.TEST) {
            return false;
        }
        if (actualCommand != null && INTEGRATION_COMMAND_PATTERN.matcher(actualCommand).find()) {
            return true;
        }
        return rawOutput != null && INTEGRATION_RESULT_CLASS.matcher(rawOutput).find();
    }

    /** 明确跑集成测试的命令直接认，普通测试命令还要检查它覆盖的范围。 */
    private static boolean isIntegrationOrFullModuleTest(String commandKey) {
        if (INTEGRATION_COMMAND_PATTERN.matcher(commandKey).find()) {
            return true;
        }
        return VerificationCheck.classifyCommand(commandKey) == VerificationCheck.Kind.TEST
            && (!NARROW_TEST_SELECTOR.matcher(commandKey).find() || BROAD_BACKEND_SELECTOR.matcher(commandKey).find());
    }

    /** 判断验证命令是否属于 E2E 端到端测试。 */
    static boolean isE2eCommand(String command) {
        String key = VerificationCheck.commandKey(command);
        if (key.isBlank()) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.equals(ToolNames.RUN_E2E_SPEC) || lower.startsWith(ToolNames.RUN_E2E_SPEC + " ")
            || E2E_COMMAND_PATTERN.matcher(key).find();
    }

    /** 检测文本是否表明浏览器运行时缺失或不可用，供 E2E 断言适配器优雅降级。 */
    static boolean isBrowserUnavailableText(String text) {
        return text != null && !text.isBlank() && BROWSER_UNAVAILABLE_PATTERN.matcher(text).find();
    }

    /** 当前源码版本是否存在已通过的 E2E 测试且无未恢复的 E2E 测试失败。 */
    static boolean hasPassingCurrentE2eTest(List<TaskControlService.Evidence> evidenceList, String currentVersion) {
        if (evidenceList == null || evidenceList.isEmpty() || currentVersion == null || currentVersion.isBlank()) {
            return false;
        }
        Map<String, TaskControlService.Evidence> latest = GoalEvidence.latestChecks(evidenceList);
        boolean hasPass = false;
        for (TaskControlService.Evidence check : latest.values()) {
            // 只认当前改动版本上的端到端命令，旧版本通过不能替这次作证。
            if (!currentVersion.equals(check.endVersion()) || EvidenceStatus.STALE.is(check.status())
                || !isE2eCommand(check.check())) {
                continue;
            }
            // 记住通过的检查，继续找有没有明确失败的另一项。
            if (GoalEvidence.isQualifyingVerification(check)) {
                hasPass = true;
            } else if (!EvidenceStatus.RUNNING.is(check.status()) && !GoalEvidence.recovered(check, latest.values())) {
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
        // 只有观察和检查页面得到的状态能说明页面运行是否正常。
        if (!Set.of("observe", "inspect").contains(Objects.toString(evidence.target(), ""))) {
            return false;
        }
        if (isFailedEvidenceStatus(evidence.status())) {
            return true;
        }
        // 工具本身可能执行成功，但返回内容里仍然记录着页面异常。
        String result = Objects.toString(evidence.result(), "");
        if (BROWSER_RUNTIME_FAILURE_TEXT.matcher(result).find()) {
            return true;
        }
        return hasJsonRuntimeFailure(mapper, result);
    }

    /** 判断单条浏览器证据是否为当前版本有效的运行时验证通过（observe 或 layout=true 的 inspect）。 */
    static boolean isPassingBrowserRuntimeCheck(ObjectMapper mapper, TaskControlService.Evidence evidence) {
        if (evidence == null || !ToolNames.BROWSER.equals(evidence.tool())
            || !GoalEvidence.successfulEvidence(evidence)) {
            return false;
        }
        String action = Objects.toString(evidence.target(), "");
        String result = Objects.toString(evidence.result(), "");
        // 被拦截的页面也可能返回成功，不能拿来证明功能正常。
        if (isBrowserBlockedOutput(result) || hasBrowserRuntimeFailure(mapper, evidence)) {
            return false;
        }
        // 布局检查要看到明确通过的结果，普通观察至少要有实际内容。
        if ("inspect".equals(action)) {
            return LAYOUT_PASSED.matcher(result).find()
                || (mapper != null && GoalEvidence.passedLayoutInspection(mapper, result));
        }
        return "observe".equals(action) && !result.isBlank();
    }

    /** 评估当前源码版本是否满足 UI/Web/API 改动的真实浏览器运行时验证门禁；返回 {@code null} 表示已满足。 */
    static String browserRuntimeVerificationGap(ObjectMapper mapper, List<TaskControlService.Evidence> evidenceList,
        String currentVersion) {
        if (evidenceList == null || currentVersion == null || currentVersion.isBlank()) {
            return "改动涉及 UI/Web/API 且已注册浏览器工具，需补充当前版本的真实浏览器运行时验证（observe 或 inspect(layout=true)）或通过 E2E 测试";
        }
        BrowserRuntimeState state = evaluateBrowserRuntimeState(mapper, evidenceList, currentVersion);
        // 先指出尚未修复的具体失败，最后才提示还缺一次成功检查。
        if (state.unrecoveredLayoutFailure) {
            return "当前版本浏览器布局检查存在未修复失败，请修复后重新执行 browser inspect(layout=true) 验证";
        }
        if (state.unrecoveredRuntimeFailure) {
            return "当前版本浏览器运行时存在未修复的控制台/网络错误，请修复后重新执行 browser observe 或 inspect(layout=true) 验证";
        }
        if (!state.hasPass) {
            return "改动涉及 UI/Web/API 且已注册浏览器工具，需补充当前版本的真实浏览器运行时验证（browser observe 或 inspect(layout=true) 且无布局/控制台/网络失败）或通过 E2E 测试";
        }
        return null;
    }

    /** 检测浏览器工具在当前会话中是否已明确报错不可用，以便门禁优雅降级避免无限催办。 */
    static boolean isBrowserToolUnavailable(List<TaskControlService.Evidence> evidenceList) {
        if (evidenceList == null || evidenceList.isEmpty()) {
            return false;
        }
        boolean unavailable = false;
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!ToolNames.BROWSER.equals(evidence.tool()) && !ToolNames.BROWSER_AGENT.equals(evidence.tool())) {
                continue;
            }
            // 后一次调用能成功，说明前面浏览器不可用的情况已经解除。
            if (GoalEvidence.successfulEvidence(evidence)) {
                unavailable = false;
                continue;
            }
            String result = Objects.toString(evidence.result(), "");
            // 只有报错内容也指向浏览器不可用，才把失败归到环境上。
            if (isFailedEvidenceStatus(evidence.status()) && BROWSER_UNAVAILABLE_PATTERN.matcher(result).find()) {
                unavailable = true;
            }
        }
        return unavailable;
    }

    private static class BrowserRuntimeState {

        boolean hasPass; // 是否已观察到有效通过证据
        boolean unrecoveredLayoutFailure; // 是否存在未修复的布局检查失败
        boolean unrecoveredRuntimeFailure; // 是否存在未修复的控制台/网络失败
    }

    /** 按实际发生顺序看当前版本的检查，后续成功可能已经消除了之前的问题。 */
    private static BrowserRuntimeState evaluateBrowserRuntimeState(ObjectMapper mapper,
        List<TaskControlService.Evidence> evidenceList, String currentVersion) {
        BrowserRuntimeState state = new BrowserRuntimeState();
        for (TaskControlService.Evidence evidence : evidenceList) {
            if (!isCurrentBrowserEvidence(evidence, currentVersion)) {
                continue;
            }
            applyBrowserEvidence(mapper, evidence, state);
        }
        return state;
    }

    private static boolean isCurrentBrowserEvidence(TaskControlService.Evidence evidence, String currentVersion) {
        return ToolNames.BROWSER.equals(evidence.tool()) && currentVersion.equals(evidence.endVersion())
            && !EvidenceStatus.STALE.is(evidence.status());
    }

    /** 根据这次浏览器操作，更新哪些问题仍要复查。 */
    private static void applyBrowserEvidence(ObjectMapper mapper, TaskControlService.Evidence evidence,
        BrowserRuntimeState state) {
        String action = Objects.toString(evidence.target(), "");
        String result = Objects.toString(evidence.result(), "");
        // 交给用户接管或碰到拦截后，需要重新取证。
        if ("handoff".equals(action) || isBrowserBlockedOutput(result)) {
            state.hasPass = false;
            return;
        }
        // 布局检查和普通观察能证明的事情不同，要分开更新。
        if ("inspect".equals(action)) {
            applyInspectEvidence(mapper, evidence, state);
            return;
        }
        if ("observe".equals(action)) {
            applyObserveEvidence(mapper, evidence, state);
        }
    }

    /** 布局检查通过，同时说明页面可观察且布局正常。 */
    private static void applyInspectEvidence(ObjectMapper mapper, TaskControlService.Evidence evidence,
        BrowserRuntimeState state) {
        if (hasBrowserRuntimeFailure(mapper, evidence)) {
            state.unrecoveredLayoutFailure = true;
            state.unrecoveredRuntimeFailure = true;
            return;
        }
        if (!isPassingBrowserRuntimeCheck(mapper, evidence)) return;
        state.hasPass = true;
        state.unrecoveredLayoutFailure = false;
        state.unrecoveredRuntimeFailure = false;
    }

    /** 普通观察成功只能消除运行异常，之前失败的布局仍要重新检查。 */
    private static void applyObserveEvidence(ObjectMapper mapper, TaskControlService.Evidence evidence,
        BrowserRuntimeState state) {
        if (hasBrowserRuntimeFailure(mapper, evidence)) {
            state.unrecoveredRuntimeFailure = true;
            return;
        }
        if (!isPassingBrowserRuntimeCheck(mapper, evidence)) return;
        state.hasPass = true;
        state.unrecoveredRuntimeFailure = false;
    }

    private static boolean isBrowserBlockedOutput(String result) {
        return result.startsWith("敏感登录或支付页面已隐藏") || result.startsWith("用户已接管浏览器") || result.startsWith("已拦截敏感支付");
    }

    private static boolean isFailedEvidenceStatus(String status) {
        return !EvidenceStatus.SUCCESS.is(status) && !WireEnum.in(status, EvidenceStatus.RUNNING,
            EvidenceStatus.SKIPPED, EvidenceStatus.STALE, EvidenceStatus.STOPPING);
    }

    /** 结果里除了可读文字，还可能带着布局结论和运行错误的详细数据。 */
    private static boolean hasJsonRuntimeFailure(ObjectMapper mapper, String result) {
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
            // 布局报告被截断也不能当作完整通过。
            boolean auditFailed =
                audit.isObject() && ((!audit.path("pass").isMissingNode() && !audit.path("pass").asBoolean(true))
                    || audit.path("truncated").asBoolean(false));
            return auditFailed || hasNonEmptyErrorField(payload, "consoleErrors", "networkErrors", "pageErrors",
                "failedRequests", "consoleErrorCount", "networkErrorCount", "pageErrorCount", "failedRequestCount");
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

    /** 浏览器可能给错误列表，也可能只给一个总数，两种写法都认。 */
    private static boolean hasNonEmptyErrorField(JsonNode payload, String... fields) {
        for (String field : fields) {
            JsonNode node = payload.path(field);
            if ((node.isArray() && !node.isEmpty()) || (node.isNumber() && node.asInt(0) > 0)) {
                return true;
            }
        }
        return false;
    }

    /** 统一斜杠、大小写和开头的相对路径写法，方便按目录判断。 */
    private static String normalizePath(String path) {
        String normalized = path.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    /** 有的项目把测试放在专门的目录，有的和源码放一起、只用文件名区分。 */
    private static boolean isTestPath(String normalized) {
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return normalized.startsWith("src/test/") || normalized.contains("/src/test/")
            || normalized.contains("/__tests__/") || normalized.contains("/__mocks__/")
            || TEST_FILE_NAME.matcher(leaf).matches();
    }

    /** 从文件名和所在目录判断这个后端文件是不是在处理网页或接口请求。 */
    private static boolean matchesServerWebApiPath(String normalized) {
        int slash = normalized.lastIndexOf('/');
        String leaf = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        int dot = leaf.lastIndexOf('.');
        String stem = dot > 0 ? leaf.substring(0, dot) : leaf;
        // 文件名已经说明用途时，不要求它一定放在约定的目录里。
        if (SERVER_WEB_API_STEM.matcher(stem).matches()) {
            return true;
        }
        // 再按目录猜之前，先排除明显属于其他层的文件。
        if (slash <= 0 || NON_WEB_BACKEND_STEM_SUFFIXES.stream().anyMatch(stem::endsWith)) {
            return false;
        }
        for (String segment : normalized.substring(0, slash).split("/")) {
            if (SERVER_WEB_API_DIRS.contains(segment)) {
                return true;
            }
        }
        return false;
    }
}
