package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 浏览器导航、观测、DevTools 探针与运行期控制动作的分派与参数校验工具
 */
final class BrowserCommandControl {

    private static final int MAX_SCRIPT_CHARS = 32_000; // script 动作最大字符数
    private static final Set<String> SNAPSHOT_SCOPES = Set.of("viewport", "subtree", "full_page");
    private static final Set<String> TASK_SPACE_MODES = Set.of("status", "adopt", "release", "finish");
    private static final Set<String> EMULATE_COLOR_SCHEMES = Set.of("dark", "light", "no-preference");
    private static final Set<String> EMULATE_REDUCED_MOTIONS = Set.of("reduce", "no-preference");
    private static final Set<String> EMULATE_DEVICES = Set.of("desktop", "tablet", "mobile");
    private static final Set<String> RECORD_MODES = Set.of("start", "stop", "status");
    private static final Set<String> STORAGE_STATE_MODES = Set.of("save", "load", "clear", "list");
    private static final Set<String> MOCK_ROUTE_MODES = Set.of("add", "clear", "list");

    private BrowserCommandControl() {
    }

    /**
     * 按动作家族分派到各自的参数校验；返回非空表示参数错误
     */
    static String dispatch(String action, Map<String, Object> args, Map<String, Object> command,
            PathValidator paths, Predicate<String> allowPrivateLanHost) {
        return switch (action) {
            case "navigate" -> navigateUrl(args, command, true, allowPrivateLanHost);
            case "new_tab", "open" -> navigateUrl(args, command, false, allowPrivateLanHost);
            case "click", "dblclick", "right_click" -> BrowserCommandInteraction.click(action, args, command);
            case "hover" -> BrowserCommandInteraction.hover(args, command);
            case "switch_tab", "close_tab", "stop_tab", "press", "evaluate" -> requiredArgument(action, args, command);
            case "stop_lane" -> stopLane(args, command);
            case "fill", "type" -> BrowserCommandInteraction.text(action, args, command);
            case "paste" -> BrowserCommandInteraction.paste(args, command);
            case "cdp" -> cdp(args, command);
            case "fetch" -> pageFetch(args, command, paths);
            case "script" -> script(args, command, paths);
            case "task_space" -> taskSpace(args, command);
            case "fill_form" -> BrowserCommandInteraction.fillForm(args, command);
            case "select" -> BrowserCommandInteraction.select(args, command);
            case "scroll" -> BrowserCommandInteraction.scroll(args, command);
            case "drag" -> BrowserCommandInteraction.drag(args, command);
            case "dialog" -> BrowserCommandInteraction.dialog(args, command);
            case "batch" -> BrowserCommandBatch.batch(args, command, paths, allowPrivateLanHost);
            case "record" -> record(args, command);
            case "storage_state" -> storageState(args, command);
            case "mock_route" -> mockRoute(args, command);
            case "upload" -> BrowserCommandFiles.upload(args, command, paths);
            case "resize" -> resize(args, command);
            case "emulate" -> emulate(args, command);
            case "snapshot" -> snapshotOptions(args, command, false);
            case "observe" -> snapshotOptions(args, command, true);
            case "screenshot" -> BrowserCommandFiles.screenshot(args, command, paths);
            case "inspect" -> {
                BrowserCommandArgs.copyFlag(args, command, "fullPage");
                BrowserCommandArgs.copyFlag(args, command, "layout");
                yield null;
            }
            case "inspect_element" -> inspectElement(args);
            case "console", "network" -> logs(action, args, command);
            case "network_detail" -> networkDetail(args, command);
            case "wait" -> BrowserCommandInteraction.waitFor(args, command);
            // reload / back / forward / check / uncheck / close 没有额外参数
            default -> null;
        };
    }

    static String navigateUrl(Map<String, Object> args, Map<String, Object> command, boolean required,
            Predicate<String> allowPrivateLanHost) {
        return navigateUrl(args, command, required, Boolean.TRUE.equals(args.get("external")), allowPrivateLanHost);
    }

    static String navigateUrl(Map<String, Object> args, Map<String, Object> command, boolean required,
            boolean external, Predicate<String> allowPrivateLanHost) {
        BrowserCommandArgs.copy(args, command, "tabId");
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) {
            return required ? "navigate 需要 url" : null;
        }
        String problem = external ? BrowserCommandUrls.checkExternalUrl(url)
                : BrowserCommandUrls.checkUrl(url, allowPrivateLanHost);
        if (problem != null) {
            return problem;
        }
        command.put("url", url);
        if (external) return null;
        String host = BrowserCommandUrls.hostOf(url);
        if (!BrowserHostPolicy.isPrivateLanIpv4(host)) return null;
        command.put("approvedExternal", true);
        command.put("approvedPrivateLan", true);
        command.put("approvedHost", host);
        return null;
    }

    private static String inspectElement(Map<String, Object> args) {
        if (args.containsKey("expression") || args.containsKey("script")) {
            return "inspect_element 为纯只读探针，不接受任意脚本参数（expression / script）";
        }
        return null;
    }

    private static String networkDetail(Map<String, Object> args, Map<String, Object> command) {
        String requestId = ToolSupport.stringArg(args, "requestId");
        if (requestId == null || !BrowserCommandArgs.REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            return "network_detail 需要合法的 requestId（如 req-1，来自 network 列表）";
        }
        command.put("requestId", requestId);
        return BrowserCommandArgs.copyMaxBodyChars(args, command);
    }

    private static String stopLane(Map<String, Object> args, Map<String, Object> command) {
        String lane = ToolSupport.stringArg(args, "lane");
        if (lane == null) {
            lane = ToolSupport.stringArg(args, "agentId");
        }
        if (lane == null) {
            return "stop_lane 需要 lane";
        }
        BrowserCommandArgs.putBounded(command, "lane", lane, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        return null;
    }

    private static String snapshotOptions(Map<String, Object> args, Map<String, Object> command, boolean observeMode) {
        if (args.get("aria") instanceof Boolean aria) {
            command.put("aria", aria);
        }
        if (args.get("viewportOnly") instanceof Boolean viewportOnly) {
            command.put("viewportOnly", viewportOnly);
        }
        if (observeMode && args.get("annotate") instanceof Boolean annotate) {
            command.put("annotate", annotate);
        }
        if (observeMode) {
            BrowserCommandArgs.copyFlag(args, command, "fullPage");
        }
        BrowserCommandArgs.copyFlag(args, command, "diff");
        String problem = copySnapshotScope(args, command);
        if (problem != null) return problem;
        BrowserCommandArgs.copy(args, command, "root");
        return null;
    }

    private static String copySnapshotScope(Map<String, Object> args, Map<String, Object> command) {
        String scope = ToolSupport.stringArg(args, "scope");
        if (scope == null) return null;
        String normalized = scope.toLowerCase(Locale.ROOT);
        if (!SNAPSHOT_SCOPES.contains(normalized)) return "scope 必须是 viewport、subtree 或 full_page";
        command.put("scope", normalized);
        return null;
    }

    private static String cdp(Map<String, Object> args, Map<String, Object> command) {
        String method = ToolSupport.stringArg(args, "method");
        if (method == null || !method.matches("[A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]*")) {
            return "cdp 需要合法 method（形如 Domain.method 或 pilotStealth.status）";
        }
        command.put("method", method);
        copyCdpParams(args, command);
        BrowserCommandArgs.copyFlag(args, command, "allowProfileClear");
        return null;
    }

    private static void copyCdpParams(Map<String, Object> args, Map<String, Object> command) {
        if (!(args.get("params") instanceof Map<?, ?> rawParams)) return;
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawParams.entrySet()) {
            if (entry.getKey() != null) clean.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        command.put("params", Map.copyOf(clean));
    }

    private static String pageFetch(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) return "fetch 需要 url（相对路径或当前站点可访问地址）";
        command.put("url", url);
        BrowserCommandArgs.copy(args, command, "method");
        copyFetchHeaders(args, command);
        if (args.get("body") instanceof String body) command.put("body", body);
        if (args.get("timeoutMs") instanceof Number ms) {
            command.put("timeoutMs", Math.clamp(ms.intValue(), 500, 30_000));
        }
        String saveError = copyFetchSaveAs(args, command, paths);
        if (saveError != null) return saveError;
        command.put("workspaceRoot", paths.resolve(".").toString());
        return null;
    }

    private static void copyFetchHeaders(Map<String, Object> args, Map<String, Object> command) {
        if (!(args.get("headers") instanceof Map<?, ?> rawHeaders)) return;
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawHeaders.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        command.put("headers", Map.copyOf(headers));
    }

    private static String copyFetchSaveAs(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        String saveAs = ToolSupport.stringArg(args, "saveAs");
        if (saveAs == null) return null;
        try {
            command.put("saveAs", paths.resolve(saveAs).toString());
            return null;
        } catch (RuntimeException e) {
            return "fetch 的 saveAs 必须在工作区内：" + saveAs;
        }
    }

    private static String script(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        String code = ToolSupport.stringArg(args, "script");
        if (code == null) {
            return "script 需要非空脚本代码";
        }
        if (code.length() > MAX_SCRIPT_CHARS) {
            return "script 长度超出上限（最大 " + MAX_SCRIPT_CHARS + " 字符）";
        }
        command.put("script", code);
        command.put("workspaceRoot", paths.resolve(".").toString());
        if (args.get("timeoutMs") instanceof Number ms) {
            command.put("timeoutMs", Math.clamp(ms.intValue(), 1000, 180_000));
        }
        return null;
    }

    private static String taskSpace(Map<String, Object> args, Map<String, Object> command) {
        String rawMode = ToolSupport.stringArg(args, "mode");
        String mode = rawMode == null ? "status" : rawMode.toLowerCase(Locale.ROOT);
        if (!TASK_SPACE_MODES.contains(mode)) {
            return "task_space 的 mode 必须是 status、adopt、release 或 finish";
        }
        command.put("mode", mode);
        BrowserCommandArgs.copy(args, command, "tabId");
        List<String> keep = BrowserCommandArgs.strings(args.get("keep"));
        if (!keep.isEmpty()) {
            command.put("keep", List.copyOf(keep));
        }
        return null;
    }

    /**
     * switch_tab / close_tab / stop_tab / press / evaluate：一个必填字符串，键名随动作变化
     */
    private static String requiredArgument(String action, Map<String, Object> args, Map<String, Object> command) {
        String key = switch (action) {
            case "press" -> "key";
            case "evaluate" -> "expression";
            default -> "tabId";
        };
        String value = ToolSupport.stringArg(args, key);
        if (value == null) {
            return action + " 需要 " + key;
        }
        command.put(key, value);
        return null;
    }

    private static String record(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        if (mode == null) {
            return "record 需要 mode（start / stop / status）";
        }
        String lower = mode.toLowerCase(Locale.ROOT);
        if (!RECORD_MODES.contains(lower)) {
            return "record 的 mode 必须是 start、stop 或 status";
        }
        command.put("mode", lower);
        return null;
    }

    private static String storageState(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        String lower = mode == null ? "list" : mode.toLowerCase(Locale.ROOT);
        if (!STORAGE_STATE_MODES.contains(lower)) {
            return "storage_state 的 mode 必须是 save、load、clear 或 list";
        }
        command.put("mode", lower);
        String name = ToolSupport.stringArg(args, "name");
        if (name == null) return null;
        if (!name.matches("[A-Za-z0-9_-]{1,64}")) {
            return "storage_state 的 name 只允许 1-64 位字母、数字、下划线或连字符";
        }
        command.put("name", name);
        return null;
    }

    private static String mockRoute(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        String lower = mode == null ? "list" : mode.toLowerCase(Locale.ROOT);
        if (!MOCK_ROUTE_MODES.contains(lower)) return "mock_route 的 mode 必须是 add、clear 或 list";
        command.put("mode", lower);
        if (!"add".equals(lower)) return null;
        String pattern = ToolSupport.stringArg(args, "urlPattern");
        if (pattern == null) return "mock_route(add) 需要 urlPattern";
        command.put("urlPattern", pattern);
        BrowserCommandArgs.copy(args, command, "method");
        BrowserCommandArgs.copy(args, command, "contentType");
        if (args.get("body") instanceof String body) command.put("body", body);
        if (args.get("status") == null) return null;
        Integer status = BrowserCommandArgs.intInRange(args.get("status"), 100, 599);
        if (status == null) return "mock_route 的 status 必须是 100–599 的整数";
        command.put("status", status);
        return null;
    }

    private static String resize(Map<String, Object> args, Map<String, Object> command) {
        String problem = BrowserCommandArgs.dimension(args, command, "width", 280, 1920);
        return problem != null ? problem : BrowserCommandArgs.dimension(args, command, "height", 220, 1600);
    }

    private static String emulate(Map<String, Object> args, Map<String, Object> command) {
        if (args.get("colorScheme") == null && args.get("reducedMotion") == null
                && args.get("offline") == null && args.get("device") == null) {
            return "emulate 至少需要提供 colorScheme、reducedMotion、offline 或 device 之一";
        }
        String problem = copyEmulateOption(args, command, "colorScheme", EMULATE_COLOR_SCHEMES,
                "emulate 的 colorScheme 必须是 dark、light 或 no-preference");
        if (problem != null) return problem;
        problem = copyEmulateOption(args, command, "reducedMotion", EMULATE_REDUCED_MOTIONS,
                "emulate 的 reducedMotion 必须是 reduce 或 no-preference");
        if (problem != null) return problem;
        problem = copyEmulateOffline(args, command);
        if (problem != null) return problem;
        return copyEmulateOption(args, command, "device", EMULATE_DEVICES,
                "emulate 的 device 必须是 desktop、tablet 或 mobile");
    }

    private static String copyEmulateOption(Map<String, Object> args, Map<String, Object> command, String key,
            Set<String> allowed, String error) {
        Object raw = args.get(key);
        if (raw == null) return null;
        String normalized = BrowserCommandArgs.normalizeOption(raw);
        if (!allowed.contains(normalized)) return error;
        command.put(key, normalized);
        return null;
    }

    private static String copyEmulateOffline(Map<String, Object> args, Map<String, Object> command) {
        Object rawOffline = args.get("offline");
        if (rawOffline == null) return null;
        if (!(rawOffline instanceof Boolean offline)) return "emulate 的 offline 必须是布尔值 true/false";
        command.put("offline", offline);
        return null;
    }

    /**
     * console / network：过滤条件随动作不同，clear 两者通用；network 支持按 requestId 查单条详情
     */
    private static String logs(String action, Map<String, Object> args, Map<String, Object> command) {
        if ("console".equals(action)) {
            BrowserCommandArgs.copy(args, command, "level");
            BrowserCommandArgs.copyFlag(args, command, "clear");
            return null;
        }
        String reqErr = copyNetworkRequestId(args, command);
        if (reqErr != null) return reqErr;
        String maxErr = BrowserCommandArgs.copyMaxBodyChars(args, command);
        if (maxErr != null) return maxErr;
        BrowserCommandArgs.copy(args, command, "filter");
        BrowserCommandArgs.copy(args, command, "method");
        BrowserCommandArgs.copyFlag(args, command, "failedOnly");
        BrowserCommandArgs.copyFlag(args, command, "includeBody");
        BrowserCommandArgs.copyFlag(args, command, "clear");
        return null;
    }

    private static String copyNetworkRequestId(Map<String, Object> args, Map<String, Object> command) {
        if (args.get("requestId") == null) return null;
        String requestId = ToolSupport.stringArg(args, "requestId");
        if (requestId == null || !BrowserCommandArgs.REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            return "network 的 requestId 格式无效（应形如 req-1，来自 network 列表）";
        }
        command.put("requestId", requestId);
        return null;
    }
}
