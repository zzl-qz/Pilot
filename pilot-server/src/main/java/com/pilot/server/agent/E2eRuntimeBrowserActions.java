package com.pilot.server.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.pilot.core.browser.BrowserTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecRunner;

import lombok.Getter;

/**
 * {@link E2eRuntimeBrowserAdapter} 的浏览器交互动作校验、参数构造与步骤序列执行工具。
 */
final class E2eRuntimeBrowserActions {

    private E2eRuntimeBrowserActions() {
    }

    @Getter
    static class RuntimeCounts {

        static final RuntimeCounts ZERO = new RuntimeCounts(0, 0, 0);

        private final int consoleErrors; // 控制台错误数
        private final int pageErrors; // 未捕获页面异常数
        private final int failedRequests; // 失败网络请求数

        RuntimeCounts(int consoleErrors, int pageErrors, int failedRequests) {
            this.consoleErrors = consoleErrors;
            this.pageErrors = pageErrors;
            this.failedRequests = failedRequests;
        }

        static RuntimeCounts of(BrowserTool.BrowserRuntimeHealth health) {
            return health == null ? ZERO
                : new RuntimeCounts(health.consoleErrors(), health.pageErrors(), health.failedRequests());
        }

        RuntimeCounts maxWith(RuntimeCounts other) {
            return new RuntimeCounts(Math.max(consoleErrors, other.consoleErrors),
                Math.max(pageErrors, other.pageErrors), Math.max(failedRequests, other.failedRequests));
        }
    }

    @Getter
    static class ActionSequenceResult {

        private final RuntimeCounts counts; // 动作序列期间累计的最大运行态错误计数
        private final E2eSpecRunner.BrowserAssertionResult failure; // 失败提前终止结果（全部成功时为 null）

        ActionSequenceResult(RuntimeCounts counts, E2eSpecRunner.BrowserAssertionResult failure) {
            this.counts = counts;
            this.failure = failure;
        }
    }

    static ActionSequenceResult executeActions(BrowserTool browser, List<E2eAcceptanceSpec.BrowserAction> actions,
        RuntimeCounts initialCounts) {
        RuntimeCounts accumulated = initialCounts == null ? RuntimeCounts.ZERO : initialCounts;
        if (actions == null || actions.isEmpty()) {
            return new ActionSequenceResult(accumulated, null);
        }
        if (actions.size() > E2eAcceptanceSpec.MAX_BROWSER_ACTIONS) {
            String msg = "浏览器交互步数超过硬上限（" + actions.size() + " > " + E2eAcceptanceSpec.MAX_BROWSER_ACTIONS + "）";
            return new ActionSequenceResult(accumulated, failedResult(accumulated, msg));
        }
        for (int i = 0; i < actions.size(); i++) {
            int stepNo = i + 1;
            E2eAcceptanceSpec.BrowserAction action = actions.get(i);
            String validationError = validateActionBeforeRun(action);
            if (validationError != null) {
                String actionName = action == null ? "null" : nonBlankOr(action.action(), "unknown");
                return new ActionSequenceResult(accumulated,
                    actionFailure(accumulated, stepNo, actionName, validationError));
            }
            ToolResult result = browser.executeResult(buildBrowserActionArgs(action));
            BrowserTool.BrowserRuntimeHealth health = browser.lastRuntimeHealth().orElse(null);
            accumulated = accumulated.maxWith(RuntimeCounts.of(health));
            E2eSpecRunner.BrowserAssertionResult failure = checkStepFailure(result, health, accumulated, stepNo, action);
            if (failure != null) return new ActionSequenceResult(accumulated, failure);
        }
        return new ActionSequenceResult(accumulated, null);
    }

    private static E2eSpecRunner.BrowserAssertionResult checkStepFailure(ToolResult result,
        BrowserTool.BrowserRuntimeHealth health, RuntimeCounts accumulated, int stepNo,
        E2eAcceptanceSpec.BrowserAction action) {
        if (isToolError(result)) {
            return toolErrorFailure(result, accumulated, stepNo, action.action());
        }
        if (isBlockedOrErrorHealth(health)) {
            return actionFailure(accumulated, stepNo, action.action(),
                nonBlankOr(result.text(), "动作被拦截或运行态异常: " + health.status()));
        }
        return null;
    }

    private static E2eSpecRunner.BrowserAssertionResult toolErrorFailure(ToolResult result, RuntimeCounts accumulated,
        int stepNo, String actionName) {
        String errText = result == null || result.text() == null ? "动作执行返回空结果" : result.text();
        if (GoalE2eEvidence.isBrowserUnavailableText(errText)) {
            return E2eSpecRunner.BrowserAssertionResult.unavailable(errText);
        }
        return actionFailure(accumulated, stepNo, actionName, errText);
    }

    static String validateLoopbackUrl(String url) {
        try {
            E2eSpecRunner.validateLoopbackUri(url);
            return null;
        } catch (IllegalArgumentException | SecurityException e) {
            return e.getMessage() == null || e.getMessage().isBlank() ? "非法的本机回环 URL: " + url : e.getMessage();
        }
    }

    static E2eSpecRunner.BrowserAssertionResult failedResult(RuntimeCounts counts, String detail) {
        return new E2eSpecRunner.BrowserAssertionResult(true, false, "", counts.getConsoleErrors(),
            counts.getPageErrors(), counts.getFailedRequests(), false, false, detail);
    }

    static boolean isBlockedOrErrorHealth(BrowserTool.BrowserRuntimeHealth health) {
        return health != null
            && (health.observationFailed() || "blocked".equals(health.status()) || "error".equals(health.status()));
    }

    static boolean isToolError(ToolResult result) {
        return result == null || result.text() == null || result.text().startsWith("ERROR:");
    }

    static String nonBlankOr(String text, String fallback) {
        return text == null || text.isBlank() ? fallback : text.strip();
    }

    private static String validateActionBeforeRun(E2eAcceptanceSpec.BrowserAction action) {
        if (action == null) {
            return "交互动作不能为空";
        }
        if (!E2eAcceptanceSpec.ALLOWED_BROWSER_ACTIONS.contains(action.action())) {
            return "不支持的浏览器交互动作（仅允许 fill/click/press/select/wait/navigate）: " + action.action();
        }
        return "navigate".equals(action.action()) ? validateLoopbackUrl(action.url()) : null;
    }

    private static Map<String, Object> buildBrowserActionArgs(E2eAcceptanceSpec.BrowserAction action) {
        Map<String, Object> args = new LinkedHashMap<>();
        String type = action.action();
        args.put("action", type);
        switch (type) {
            case "fill" -> {
                putLocatorArgs(args, action);
                if (action.text() != null) {
                    args.put("text", action.text());
                }
            }
            case "click" -> putLocatorArgs(args, action);
            case "press" -> putIfNotBlank(args, "key", action.key());
            case "select" -> {
                putLocatorArgs(args, action);
                if (action.values() != null) {
                    args.put("values", action.values());
                }
            }
            case "wait" -> putWaitArgs(args, action);
            case "navigate" -> putIfNotBlank(args, "url", action.url());
            default -> throw new IllegalArgumentException("不支持的浏览器交互动作: " + type);
        }
        return args;
    }

    private static void putLocatorArgs(Map<String, Object> args, E2eAcceptanceSpec.BrowserAction action) {
        putIfNotBlank(args, "selector", action.selector());
        putIfNotBlank(args, "targetText", action.targetText());
        putIfNotBlank(args, "role", action.role());
        if (action.exact() != null) {
            args.put("exact", action.exact());
        }
    }

    private static void putWaitArgs(Map<String, Object> args, E2eAcceptanceSpec.BrowserAction action) {
        boolean hasCondition = false;
        if (action.text() != null && !action.text().isBlank()) {
            args.put("text", action.text());
            hasCondition = true;
        } else if (action.targetText() != null && !action.targetText().isBlank()) {
            args.put("text", action.targetText());
            hasCondition = true;
        }
        if (action.selector() != null && !action.selector().isBlank()) {
            args.put("selector", action.selector());
            hasCondition = true;
        }
        if (action.url() != null && !action.url().isBlank()) {
            args.put("url", action.url());
            hasCondition = true;
        }
        putIfNotBlank(args, "state", action.state());
        if (action.ms() != null) {
            args.put("ms", action.ms());
        } else if (!hasCondition) {
            args.put("ms", action.effectiveWaitMs());
        }
    }

    private static void putIfNotBlank(Map<String, Object> args, String key, String value) {
        if (value != null && !value.isBlank()) {
            args.put(key, value);
        }
    }

    private static E2eSpecRunner.BrowserAssertionResult actionFailure(RuntimeCounts counts, int stepNo, String action,
        String reason) {
        return failedResult(counts, "浏览器交互步骤 #" + stepNo + "（" + action + "）失败: " + nonBlankOr(reason, "未知错误"));
    }
}
