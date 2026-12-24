package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 浏览器批量操作（batch / turbo batch）步骤校验、外网与私网站点边界检查及断言子步骤构造工具
 */
final class BrowserCommandBatch {

    private static final int MAX_BATCH_STEPS = 50; // 纯微交互 batch 最大步数
    private static final Set<String> ASSERT_SELECTOR_STATES = Set.of("visible", "hidden", "attached", "detached");
    private static final Set<String> SIDECAR_BATCH_ACTIONS = Set.of("click", "dblclick", "right_click", "hover",
            "fill", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "wait", "dialog");
    private static final Set<String> TURBO_BATCH_EXTRA_ACTIONS = Set.of("navigate", "reload", "back", "forward",
            "fill_form", "assert_text", "assert_value", "assert_url", "assert_selector", "assert_no_errors", "upload",
            "switch_tab", "console", "network", "network_detail", "observe", "screenshot", "snapshot",
            "inspect_element", "text", "resize", "emulate");

    private BrowserCommandBatch() {
    }

    static String batch(Map<String, Object> args, Map<String, Object> command, PathValidator paths,
            Predicate<String> allowPrivateLanHost) {
        Object rawSteps = args.get("steps");
        if (!(rawSteps instanceof List<?> list) || list.isEmpty() || list.size() > MAX_BATCH_STEPS) {
            return "batch 的 steps 必须是包含 1–" + MAX_BATCH_STEPS + " 项动作对象的数组";
        }
        boolean batchExternal = Boolean.TRUE.equals(args.get("external"));
        String pinnedExternalHost = BrowserCommandUrls.hostOf(ToolSupport.stringArg(args, "expected_url"));
        String approvedPrivateLanHost = "";
        boolean hasTurboAction = false;
        List<Map<String, Object>> normalizedSteps = new ArrayList<>();

        // 1. 逐条校验子步骤并锁定同源外网/私网主机边界
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> subCmd = new LinkedHashMap<>();
            String problem = validateBatchStep(i + 1, list.get(i), subCmd, paths, batchExternal, pinnedExternalHost,
                    allowPrivateLanHost);
            if (problem != null) {
                return problem;
            }
            String op = String.valueOf(subCmd.get("op"));
            hasTurboAction = hasTurboAction || TURBO_BATCH_EXTRA_ACTIONS.contains(op);
            pinnedExternalHost = nextBatchPinnedHost(op, subCmd, batchExternal, pinnedExternalHost);
            BatchLanBoundary lan = checkBatchPrivateLanStep(i + 1, op, subCmd, batchExternal, approvedPrivateLanHost);
            if (lan.getError() != null) {
                return lan.getError();
            }
            approvedPrivateLanHost = lan.getApprovedHost();
            if (!approvedPrivateLanHost.isEmpty() && pinnedExternalHost.isEmpty()) {
                pinnedExternalHost = approvedPrivateLanHost;
            }
            normalizedSteps.add(subCmd);
        }

        // 2. 校验 turbo batch 步数上限并写入最终批次选项
        if (hasTurboAction && normalizedSteps.size() > BrowserCommand.MAX_TURBO_BATCH_STEPS) {
            return "含导航/表单/断言/观测的 turbo batch 最多包含 " + BrowserCommand.MAX_TURBO_BATCH_STEPS + " 步（当前 "
                    + normalizedSteps.size() + " 步）";
        }
        finalizeBatchCommand(args, command, normalizedSteps, batchExternal, approvedPrivateLanHost);
        return null;
    }

    static boolean isTurboBatchCommand(Map<String, Object> command) {
        if (command == null || !(command.get("steps") instanceof List<?> steps)) {
            return false;
        }
        for (Object item : steps) {
            if (item instanceof Map<?, ?> step && step.get("op") instanceof String op
                    && TURBO_BATCH_EXTRA_ACTIONS.contains(op.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 提取 batch 中所有 navigate 子步骤的目标 URL，供审批与支付/外网边界校验使用
     */
    static List<String> batchStepUrls(Map<String, Object> args) {
        if (args == null || !(args.get("steps") instanceof List<?> list)) return List.of();
        List<String> urls = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> step = BrowserCommandArgs.toStringKeyMap(item);
            if (step == null || !"navigate".equals(batchSubAction(step))) continue;
            String url = ToolSupport.stringArg(step, "url");
            if (url != null) urls.add(url);
        }
        return List.copyOf(urls);
    }

    /**
     * 提取 batch 中所有 upload 子步骤参数，供审批与敏感文件校验使用
     */
    static List<Map<String, Object>> batchUploadSteps(Map<String, Object> args) {
        if (args == null || !(args.get("steps") instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> uploads = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> step = BrowserCommandArgs.toStringKeyMap(item);
            if (step != null && "upload".equals(batchSubAction(step))) {
                uploads.add(step);
            }
        }
        return List.copyOf(uploads);
    }

    private static String nextBatchPinnedHost(String op, Map<String, Object> subCmd, boolean batchExternal,
            String currentPinned) {
        if ("navigate".equals(op) && batchExternal && currentPinned.isEmpty()) {
            return BrowserCommandUrls.hostOf(String.valueOf(subCmd.get("url")));
        }
        return currentPinned;
    }

    private static BatchLanBoundary checkBatchPrivateLanStep(int stepNo, String op, Map<String, Object> subCmd,
            boolean batchExternal, String approvedLanHost) {
        if (!"navigate".equals(op) || batchExternal || !Boolean.TRUE.equals(subCmd.get("approvedPrivateLan"))) {
            return new BatchLanBoundary(approvedLanHost, null);
        }
        String lanHost = BrowserCommandUrls.hostOf(String.valueOf(subCmd.get("url")));
        if (approvedLanHost.isEmpty()) {
            return new BatchLanBoundary(lanHost, null);
        }
        if (!BrowserCommandUrls.sameBatchExternalHost(lanHost, approvedLanHost)) {
            return new BatchLanBoundary(approvedLanHost,
                    "batch 第 " + stepNo + " 步越过已放行局域网主机边界：" + lanHost + "（预期：" + approvedLanHost + "）");
        }
        return new BatchLanBoundary(approvedLanHost, null);
    }

    private static void finalizeBatchCommand(Map<String, Object> args, Map<String, Object> command,
            List<Map<String, Object>> normalizedSteps, boolean batchExternal, String approvedPrivateLanHost) {
        if (!batchExternal && !approvedPrivateLanHost.isEmpty()) {
            command.put("approvedExternal", true);
            command.put("approvedPrivateLan", true);
            command.put("approvedHost", approvedPrivateLanHost);
        }
        command.put("steps", List.copyOf(normalizedSteps));
        if (args.get("stopOnError") instanceof Boolean stopOnError) {
            command.put("stopOnError", stopOnError);
        }
        if (args.get("delayMs") instanceof Number delayMs) {
            command.put("delayMs", Math.max(0, Math.min(1000, delayMs.intValue())));
        }
    }

    private static String validateBatchStep(int stepNumber, Object rawItem, Map<String, Object> subCmd,
            PathValidator paths, boolean batchExternal, String pinnedExternalHost,
            Predicate<String> allowPrivateLanHost) {
        Map<String, Object> stepArgs = BrowserCommandArgs.toStringKeyMap(rawItem);
        if (stepArgs == null) {
            return "batch 第 " + stepNumber + " 步必须是对象";
        }
        String lower = batchSubAction(stepArgs);
        if (lower == null) {
            return "batch 第 " + stepNumber + " 步缺少 action";
        }
        if (!SIDECAR_BATCH_ACTIONS.contains(lower) && !TURBO_BATCH_EXTRA_ACTIONS.contains(lower)) {
            return "batch 第 " + stepNumber + " 步不支持动作 " + lower;
        }
        if (Boolean.TRUE.equals(stepArgs.get("external"))) {
            return "batch 子步骤不允许单独设置 external";
        }
        subCmd.put("op", lower);
        String stepProblem = buildBatchStep(lower, stepArgs, subCmd, paths, batchExternal, allowPrivateLanHost);
        if (stepProblem != null) {
            return "batch 第 " + stepNumber + " 步参数错误：" + stepProblem;
        }
        if (!"navigate".equals(lower) || !batchExternal || pinnedExternalHost.isEmpty()) return null;
        String navHost = BrowserCommandUrls.hostOf(String.valueOf(subCmd.get("url")));
        if (!BrowserCommandUrls.sameBatchExternalHost(navHost, pinnedExternalHost)) {
            return "batch 第 " + stepNumber + " 步越过已审批外网站点边界：" + navHost + "（预期：" + pinnedExternalHost + "）";
        }
        return null;
    }

    private static String batchSubAction(Map<String, Object> stepArgs) {
        String subAction = ToolSupport.stringArg(stepArgs, "action");
        if (subAction == null) {
            subAction = ToolSupport.stringArg(stepArgs, "op");
        }
        return subAction == null ? null : subAction.toLowerCase(Locale.ROOT);
    }

    private static String buildBatchStep(String lower, Map<String, Object> stepArgs, Map<String, Object> subCmd,
            PathValidator paths, boolean batchExternal, Predicate<String> allowPrivateLanHost) {
        if ("navigate".equals(lower)) {
            return BrowserCommandControl.navigateUrl(stepArgs, subCmd, true, batchExternal, allowPrivateLanHost);
        }
        if ("assert_text".equals(lower)) {
            return assertText(stepArgs, subCmd);
        }
        if ("assert_value".equals(lower)) {
            return assertValue(stepArgs, subCmd);
        }
        if ("assert_url".equals(lower)) {
            return assertUrl(stepArgs, subCmd);
        }
        if ("assert_selector".equals(lower)) {
            return assertSelector(stepArgs, subCmd);
        }
        if ("assert_no_errors".equals(lower)) {
            return assertNoErrors(stepArgs, subCmd);
        }
        String problem = BrowserCommandControl.dispatch(lower, stepArgs, subCmd, paths, allowPrivateLanHost);
        if (problem == null && "screenshot".equals(lower)) {
            BrowserCommandArgs.copy(stepArgs, subCmd, "outputPath");
        }
        if (problem == null && BrowserCommandArgs.needsTarget(lower, stepArgs)) {
            problem = BrowserCommandArgs.target(stepArgs, subCmd);
        }
        return problem;
    }

    private static String assertText(Map<String, Object> args, Map<String, Object> command) {
        String text = ToolSupport.stringArg(args, "text");
        if (text == null) {
            return "assert_text 需要非空 text";
        }
        command.put("text", text);
        BrowserCommandArgs.copy(args, command, "frame");
        BrowserCommandArgs.copyFlag(args, command, "absent");
        BrowserCommandArgs.copyFlag(args, command, "caseSensitive");
        BrowserCommandArgs.copyWaitMs(args, command);
        return null;
    }

    private static String assertValue(Map<String, Object> args, Map<String, Object> command) {
        String targetProblem = BrowserCommandArgs.target(args, command);
        if (targetProblem != null) {
            return "assert_value " + targetProblem;
        }
        Object rawValue = args.containsKey("value") ? args.get("value") : args.get("expected");
        if (rawValue instanceof String s) {
            command.put("value", s);
        } else if (rawValue instanceof Boolean b) {
            command.put("value", String.valueOf(b));
        } else if (rawValue instanceof Number n && Double.isFinite(n.doubleValue())) {
            command.put("value", String.valueOf(n));
        } else {
            return "assert_value 需要 value（文本、布尔或数字）";
        }
        BrowserCommandArgs.copyFlag(args, command, "contains");
        BrowserCommandArgs.copyFlag(args, command, "absent");
        BrowserCommandArgs.copyWaitMs(args, command);
        return null;
    }

    private static String assertUrl(Map<String, Object> args, Map<String, Object> command) {
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) {
            return "assert_url 需要非空 url";
        }
        command.put("url", url);
        BrowserCommandArgs.copyFlag(args, command, "exact");
        BrowserCommandArgs.copyFlag(args, command, "absent");
        BrowserCommandArgs.copyWaitMs(args, command);
        return null;
    }

    private static String assertSelector(Map<String, Object> args, Map<String, Object> command) {
        String selector = ToolSupport.stringArg(args, "selector");
        if (selector == null) return "assert_selector 需要非空 selector";
        command.put("selector", selector);
        BrowserCommandArgs.copy(args, command, "frame");
        String problem = copyAssertSelectorState(args, command);
        if (problem != null) return problem;
        problem = copyAssertSelectorCount(args, command, "count");
        if (problem != null) return problem;
        problem = copyAssertSelectorCount(args, command, "minCount");
        if (problem != null) return problem;
        BrowserCommandArgs.copyWaitMs(args, command);
        return null;
    }

    private static String copyAssertSelectorState(Map<String, Object> args, Map<String, Object> command) {
        String state = ToolSupport.stringArg(args, "state");
        if (state == null) return null;
        String normalized = state.toLowerCase(Locale.ROOT);
        if (!ASSERT_SELECTOR_STATES.contains(normalized)) {
            return "assert_selector 的 state 必须是 visible、hidden、attached 或 detached";
        }
        command.put("state", normalized);
        return null;
    }

    private static String copyAssertSelectorCount(Map<String, Object> args, Map<String, Object> command, String key) {
        if (args.get(key) == null) return null;
        Integer value = BrowserCommandArgs.intInRange(args.get(key), 0, 10_000);
        if (value == null) return "assert_selector 的 " + key + " 必须是 0–10000 的整数";
        command.put(key, value);
        return null;
    }

    private static String assertNoErrors(Map<String, Object> args, Map<String, Object> command) {
        BrowserCommandArgs.copyFlag(args, command, "allowConsoleErrors");
        BrowserCommandArgs.copyFlag(args, command, "allowPageErrors");
        BrowserCommandArgs.copyFlag(args, command, "allowFailedRequests");
        return null;
    }

    @Getter
    private static class BatchLanBoundary {

        private final String approvedHost; // 本批次已锁定的私有局域网主机
        private final String error; // 越界错误信息；null 表示通过

        private BatchLanBoundary(String approvedHost, String error) {
            this.approvedHost = approvedHost;
            this.error = error;
        }
    }
}
