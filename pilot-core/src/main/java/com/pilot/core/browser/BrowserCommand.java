package com.pilot.core.browser;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.Urls;
import com.pilot.core.workspace.PathValidator;

/** 将工具参数转换为浏览器后端的命令。 */
public final class BrowserCommand {
    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserCommand.class);
    private static final Set<String> SENSITIVE_UPLOAD_EXACT_NAMES =
        Set.of(".env", "id_rsa", "id_ed25519", "id_dsa", "id_ecdsa", ".npmrc", ".netrc", ".pypirc");
    private static final Set<String> SENSITIVE_UPLOAD_EXTENSIONS =
        Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore");
    private static final int MAX_UPLOAD_FILES = 10;
    static final long MAX_UPLOAD_FILE_BYTES = 25L * 1024L * 1024L;
    static final long MAX_UPLOAD_TOTAL_BYTES = 50L * 1024L * 1024L;
    private static final Set<String> PAYMENT_HOSTS = Set.of("checkout.stripe.com", "paypal.com", "www.paypal.com");
    private static final Set<String> AUTH_HOSTS = Set.of("accounts.google.com", "login.microsoftonline.com",
        "login.live.com", "appleid.apple.com", "idmsa.apple.com");
    private static final Pattern PAYMENT_HOST_PATTERN =
        Pattern.compile("(^|\\.)(?:checkout|payments?)\\.", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAYMENT_PATH_PATTERN =
        Pattern.compile("/(?:checkout|payments?|pay|billing|cashier)(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_HOST_PATTERN =
        Pattern.compile("(^|\\.)(?:accounts?|auth|identity|login|signin)\\.", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_PATH_PATTERN = Pattern.compile(
        "/(?:login|log-in|sign-?in|sign_in|oauth|authorize|sso|mfa|2fa|auth)(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXTENSION_TOKEN_PATTERN =
        Pattern.compile("\\.([a-z0-9]{2,10})(?=$|[\\s?&#\"')\\]>,;])", Pattern.CASE_INSENSITIVE);
    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Set<String> SENSITIVE_DOWNLOAD_EXTENSIONS =
        Set.of("exe", "msi", "msp", "dmg", "pkg", "deb", "rpm", "apk", "app", "appimage", "sh", "bash", "zsh", "bat",
            "cmd", "ps1", "psm1", "js", "jse", "mjs", "vbs", "vbe", "jar", "scr", "dll", "sys", "iso", "img", "lnk",
            "hta", "reg", "zip", "tar", "gz", "tgz", "7z", "rar", "bz2", "xz", "docm", "xlsm", "pptm", "pdf", "pem",
            "key", "p12", "pfx", "cer", "crt", "ovpn", "env", "sql", "db", "sqlite");
    private static final Set<String> SAFE_DOWNLOAD_EXTENSIONS =
        Set.of("txt", "csv", "json", "png", "jpg", "jpeg", "gif", "webp", "svg", "md", "log", "xml", "yaml", "yml");

    private static final int MAX_BATCH_STEPS = 50;
    static final int MAX_TURBO_BATCH_STEPS = 20;
    private static final int MAX_FILL_FORM_FIELDS = 40;
    private static final int MAX_SCRIPT_CHARS = 32_000;
    private static final int MAX_OWNERSHIP_ID_CHARS = 128;
    public static final Set<String> OPENED_BY_VALUES = Set.of("user", "agent", "subagent");
    private static final Set<String> WAIT_LOAD_STATES = Set.of("domcontentloaded", "load", "networkidle");
    private static final Set<String> SNAPSHOT_SCOPES = Set.of("viewport", "subtree", "full_page");
    private static final Set<String> TASK_SPACE_MODES = Set.of("status", "adopt", "release", "finish");
    private static final Set<String> EMULATE_COLOR_SCHEMES = Set.of("dark", "light", "no-preference");
    private static final Set<String> EMULATE_REDUCED_MOTIONS = Set.of("reduce", "no-preference");
    private static final Set<String> EMULATE_DEVICES = Set.of("desktop", "tablet", "mobile");
    private static final Set<String> SIDECAR_BATCH_ACTIONS = Set.of("click", "dblclick", "right_click", "hover", "fill",
        "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "wait", "dialog");
    private static final Set<String> TURBO_BATCH_EXTRA_ACTIONS =
        Set.of("navigate", "reload", "back", "forward", "fill_form", "assert_text", "assert_value", "assert_url",
            "assert_selector", "assert_no_errors", "upload", "switch_tab", "console", "network", "network_detail",
            "observe", "screenshot", "snapshot", "inspect_element", "text", "resize", "emulate");
    private static final Set<String> EXTERNAL_NO_EXPECTED_URL = Set.of("navigate", "new_tab", "open", "observe",
        "snapshot", "screenshot", "inspect", "inspect_element", "console", "network", "network_detail", "text", "links",
        "tabs", "wait", "scroll", "hover", "close", "task_space", "stop_lane", "stop_tab");
    private static final Set<String> OBSERVE_AFTER_ACTIONS =
        Set.of("navigate", "click", "dblclick", "right_click", "fill", "fill_form", "type", "press", "paste", "select",
            "check", "uncheck", "scroll", "drag", "batch", "emulate");
    private static final Map<String, String> SCREENSHOT_OUTPUT_FORMATS =
        Map.of(".png", "png", ".jpg", "jpg", ".jpeg", "jpg");

    record OutputPathResolution(Path target, String error) {
    }

    private BrowserCommand() {
    }

    /** 校验并拼装 sidecar 命令；返回非空表示参数错误。 */
    static String build(String action, Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        return build(action, args, command, paths, host -> false);
    }

    /** 校验并拼装 sidecar 命令（支持私有局域网显式白名单回调）；返回非空表示参数错误。 */
    static String build(String action, Map<String, Object> args, Map<String, Object> command, PathValidator paths,
        Predicate<String> allowPrivateLanHost) {
        String problem = externalScope(action, args, command);
        if (problem != null) {
            return problem;
        }
        if (needsTarget(action, args)) {
            problem = target(args, command);
            if (problem != null) {
                return problem;
            }
        }
        String result = dispatch(action, args, command, paths, allowPrivateLanHost);
        if (result == null) {
            result = applyOwnership(args, command);
        }
        if (result == null && (OBSERVE_AFTER_ACTIONS.contains(action)
            || ("inspect".equals(action) && Boolean.TRUE.equals(command.get("layout"))))) {
            copyFlag(args, command, "observeAfter");
        }
        return result;
    }

    /** 校验并拷贝可选标签所有权与后台打开字段（background / openedBy / agentId / profileId / lane / busy）。 */
    public static String applyOwnership(Map<String, Object> args, Map<String, Object> command) {
        if (args == null || command == null) {
            return null;
        }
        Object rawBackground = args.get("background");
        if (rawBackground != null) {
            if (!(rawBackground instanceof Boolean background)) {
                return "background 必须是布尔值 true/false";
            }
            command.put("background", background);
        }
        Object rawBusy = args.get("busy");
        if (rawBusy != null) {
            if (!(rawBusy instanceof Boolean busy)) {
                return "busy 必须是布尔值 true/false";
            }
            command.put("busy", busy);
        }
        Object rawOpenedBy = args.get("openedBy");
        if (rawOpenedBy != null) {
            String normalized = normalizeOption(rawOpenedBy);
            if (!OPENED_BY_VALUES.contains(normalized)) {
                return "openedBy 必须是 user、agent 或 subagent";
            }
            command.put("openedBy", normalized);
        }
        copyBounded(args, command, "agentId", MAX_OWNERSHIP_ID_CHARS);
        copyBounded(args, command, "profileId", MAX_OWNERSHIP_ID_CHARS);
        copyBounded(args, command, "lane", MAX_OWNERSHIP_ID_CHARS);
        return null;
    }

    /** 基于已有命令附加标签所有权与后台打开选项，不修改入参 Map。 */
    public static Map<String, Object> withOwnership(Map<String, Object> base, Boolean background, String openedBy,
        String agentId, String profileId, String lane) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (base != null) {
            base.forEach((k, v) -> {
                if (k != null && v != null) {
                    out.put(k, v);
                }
            });
        }
        if (background != null) {
            out.put("background", background);
        }
        if (openedBy != null && !openedBy.isBlank()) {
            String normalized = openedBy.strip().toLowerCase(Locale.ROOT);
            if (OPENED_BY_VALUES.contains(normalized)) {
                out.put("openedBy", normalized);
            }
        }
        putBounded(out, "agentId", agentId, MAX_OWNERSHIP_ID_CHARS);
        putBounded(out, "profileId", profileId, MAX_OWNERSHIP_ID_CHARS);
        putBounded(out, "lane", lane, MAX_OWNERSHIP_ID_CHARS);
        return out;
    }

    /** 构造定向停止单个子代理泳道的 sidecar 命令。 */
    public static Map<String, Object> stopLaneCommand(String lane) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", "stop_lane");
        command.put("userInitiated", true);
        putBounded(command, "lane", lane, MAX_OWNERSHIP_ID_CHARS);
        return command;
    }

    /** 构造定向停止单个标签页的 sidecar 命令。 */
    public static Map<String, Object> stopTabCommand(String tabId, String lane) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", "stop_tab");
        command.put("userInitiated", true);
        putBounded(command, "tabId", tabId, MAX_OWNERSHIP_ID_CHARS);
        putBounded(command, "lane", lane, MAX_OWNERSHIP_ID_CHARS);
        return command;
    }

    /** 外网动作先要 purpose；高影响交互还要用 expected_url 绑定审批时的页面。 */
    private static String externalScope(String action, Map<String, Object> args, Map<String, Object> command) {
        if (!Boolean.TRUE.equals(args.get("external"))) {
            return null;
        }
        String purpose = ToolSupport.stringArg(args, "purpose");
        if (purpose == null) {
            return "外网操作需要 purpose 说明目标、最终内容和影响";
        }
        if (!EXTERNAL_NO_EXPECTED_URL.contains(action) && ToolSupport.stringArg(args, "expected_url") == null) {
            return "外网交互需要 expected_url 绑定审批时的页面";
        }
        command.put("approvedExternal", true);
        copy(args, command, "expected_url");
        return null;
    }

    /** 必须先有 ref、selector 或语义目标的动作；screenshot / inspect / scroll / paste 只在显式指定目标时才要求。 */
    private static boolean needsTarget(String action, Map<String, Object> args) {
        return switch (action) {
            case "download", "fill", "type", "select", "check", "uncheck", "upload", "inspect_element" -> true;
            case "screenshot", "inspect", "scroll", "paste" -> hasTargetArg(args);
            default -> false;
        };
    }

    private static boolean hasTargetArg(Map<String, Object> args) {
        return args.get("ref") != null || args.get("selector") != null || args.get("targetText") != null
            || args.get("role") != null;
    }

    /** 按动作家族分派到各自的参数校验；返回非空表示参数错误。 */
    private static String dispatch(String action, Map<String, Object> args, Map<String, Object> command,
        PathValidator paths, Predicate<String> allowPrivateLanHost) {
        return switch (action) {
            case "navigate" -> navigateUrl(args, command, true, allowPrivateLanHost);
            case "new_tab", "open" -> navigateUrl(args, command, false, allowPrivateLanHost);
            case "click", "dblclick", "right_click" -> click(action, args, command);
            case "hover" -> hover(args, command);
            case "switch_tab", "close_tab", "stop_tab", "press", "evaluate" -> requiredArgument(action, args, command);
            case "stop_lane" -> stopLane(args, command);
            case "fill", "type" -> text(action, args, command);
            case "paste" -> paste(args, command);
            case "cdp" -> cdp(args, command);
            case "fetch" -> pageFetch(args, command, paths);
            case "script" -> script(args, command, paths);
            case "task_space" -> taskSpace(args, command);
            case "fill_form" -> fillForm(args, command);
            case "select" -> select(args, command);
            case "scroll" -> scroll(args, command);
            case "drag" -> drag(args, command);
            case "dialog" -> dialog(args, command);
            case "batch" -> batch(args, command, paths, allowPrivateLanHost);
            case "record" -> record(args, command);
            case "storage_state" -> storageState(args, command);
            case "mock_route" -> mockRoute(args, command);
            case "upload" -> upload(args, command, paths);
            case "resize" -> resize(args, command);
            case "emulate" -> emulate(args, command);
            case "snapshot" -> snapshotOptions(args, command, false);
            case "observe" -> snapshotOptions(args, command, true);
            case "screenshot" -> screenshot(args, command, paths);
            case "inspect" -> {
                copyFlag(args, command, "fullPage");
                copyFlag(args, command, "layout");
                yield null;
            }
            case "inspect_element" -> inspectElement(args);
            case "console", "network" -> logs(action, args, command);
            case "network_detail" -> networkDetail(args, command);
            case "wait" -> waitFor(args, command);
            // reload / back / snapshot / check / uncheck / close 没有额外参数
            default -> null;
        };
    }

    private static String navigateUrl(Map<String, Object> args, Map<String, Object> command, boolean required,
        Predicate<String> allowPrivateLanHost) {
        return navigateUrl(args, command, required, Boolean.TRUE.equals(args.get("external")), allowPrivateLanHost);
    }

    private static String navigateUrl(Map<String, Object> args, Map<String, Object> command, boolean required,
        boolean external, Predicate<String> allowPrivateLanHost) {
        copy(args, command, "tabId");
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) {
            return required ? "navigate 需要 url" : null;
        }
        String problem = external ? checkExternalUrl(url) : checkUrl(url, allowPrivateLanHost);
        if (problem != null) {
            return problem;
        }
        command.put("url", url);
        if (!external) {
            String host = hostOf(url);
            if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
                command.put("approvedExternal", true);
                command.put("approvedPrivateLan", true);
                command.put("approvedHost", host);
            }
        }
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
        if (requestId == null || !REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            return "network_detail 需要合法的 requestId（如 req-1，来自 network 列表）";
        }
        command.put("requestId", requestId);
        return copyMaxBodyChars(args, command);
    }

    private static String copyMaxBodyChars(Map<String, Object> args, Map<String, Object> command) {
        Object rawMax = args.get("maxBodyChars");
        if (rawMax == null) {
            return null;
        }
        Integer max = intInRange(rawMax, 100, 2000);
        if (max == null) {
            return "maxBodyChars 必须是 100–2000 的整数";
        }
        command.put("maxBodyChars", max);
        return null;
    }

    private static String stopLane(Map<String, Object> args, Map<String, Object> command) {
        String lane = ToolSupport.stringArg(args, "lane");
        if (lane == null) {
            lane = ToolSupport.stringArg(args, "agentId");
        }
        if (lane == null) {
            return "stop_lane 需要 lane";
        }
        putBounded(command, "lane", lane, MAX_OWNERSHIP_ID_CHARS);
        return null;
    }

    /** click / dblclick / right_click 共用 click op，支持 ref/selector 或坐标 (x, y) 与光标标签 label。 */
    private static String click(String action, Map<String, Object> args, Map<String, Object> command) {
        command.put("op", "click");
        if ("dblclick".equals(action)) {
            command.put("clickCount", 2);
        } else if ("right_click".equals(action)) {
            command.put("button", "right");
        }
        copy(args, command, "label");
        copy(args, command, "onDialog");
        copy(args, command, "dialogAction");
        copy(args, command, "promptText");
        return targetOrCoords(args, command, "x", "y");
    }

    private static String hover(Map<String, Object> args, Map<String, Object> command) {
        copy(args, command, "label");
        return targetOrCoords(args, command, "x", "y");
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
            copyFlag(args, command, "fullPage");
        }
        copyFlag(args, command, "diff");
        String scope = ToolSupport.stringArg(args, "scope");
        if (scope != null) {
            String normalized = scope.toLowerCase(Locale.ROOT);
            if (!SNAPSHOT_SCOPES.contains(normalized)) {
                return "scope 必须是 viewport、subtree 或 full_page";
            }
            command.put("scope", normalized);
        }
        copy(args, command, "root");
        return null;
    }

    private static String screenshot(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        copyFlag(args, command, "fullPage");
        copyFlag(args, command, "annotate");
        return resolveScreenshotOutputPath(args, paths).error();
    }

    /** 校验并解析 screenshot 可选的 workspace 输出路径；未传时返回空目标且无错误。 */
    static OutputPathResolution resolveScreenshotOutputPath(Map<String, Object> args, PathValidator paths) {
        if (args == null || !args.containsKey("outputPath") || args.get("outputPath") == null) {
            return new OutputPathResolution(null, null);
        }
        Object rawObj = args.get("outputPath");
        if (!(rawObj instanceof String rawStr) || rawStr.isBlank()) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须是非空字符串");
        }
        String raw = rawStr.strip();
        if (paths == null) {
            return new OutputPathResolution(null, "当前会话未配置工作区，无法保存 outputPath");
        }
        Path resolved;
        try {
            resolved = paths.resolveWritableLeaf(raw);
        } catch (RuntimeException e) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须在工作区内且可写：" + e.getMessage());
        }
        if (resolved.getParent() == null) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 路径非法：" + raw);
        }
        if (containsSymlinkUnderWorkspace(paths, raw, resolved)) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 不允许包含符号链接：" + raw);
        }
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        if (guard.checkFile(raw, resolved).blocked()) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 命中敏感或忽略文件保护规则，禁止写入：" + raw);
        }
        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)
            && !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 必须是普通文件路径，不能指向目录：" + raw);
        }
        if (screenshotOutputExtension(resolved) == null) {
            return new OutputPathResolution(null, "screenshot 的 outputPath 仅支持 .png、.jpg 或 .jpeg 文件：" + raw);
        }
        return new OutputPathResolution(resolved, null);
    }

    static String screenshotOutputExtension(Path path) {
        if (path == null || path.getFileName() == null) {
            return null;
        }
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> entry : SCREENSHOT_OUTPUT_FORMATS.entrySet()) {
            String ext = entry.getKey();
            if (name.length() > ext.length() && name.endsWith(ext)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean containsSymlinkUnderWorkspace(PathValidator paths, String raw, Path resolved) {
        if (Files.isSymbolicLink(resolved)) {
            return true;
        }
        Path given = paths.root().getFileSystem().getPath(raw);
        Path normalized = (given.isAbsolute() ? given : paths.root().resolve(given)).normalize();
        Path base = findOwningPrefix(normalized, paths.roots());
        if (base == null) {
            return false;
        }
        Path cursor = base;
        for (Path segment : base.relativize(normalized)) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                return true;
            }
        }
        return false;
    }

    private static Path findOwningPrefix(Path normalized, List<Path> roots) {
        for (Path root : roots) {
            if (normalized.startsWith(root)) {
                return root;
            }
        }
        Path ancestor = normalized.getParent();
        while (ancestor != null) {
            if (Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Path real = ancestor.toRealPath();
                    if (roots.contains(real)) {
                        return ancestor;
                    }
                } catch (IOException e) {
                    LOGGER.debug("解析工作区前缀真实路径失败：{}", ancestor, e);
                    return null;
                }
            }
            ancestor = ancestor.getParent();
        }
        return null;
    }

    private static String paste(Map<String, Object> args, Map<String, Object> command) {
        String plain = args.get("text") instanceof String s ? s : null;
        String html = args.get("html") instanceof String s ? s : null;
        if ((plain == null || plain.isEmpty()) && (html == null || html.isEmpty())) {
            return "paste 需要 text 或 html";
        }
        if (plain != null) {
            command.put("text", plain);
        }
        if (html != null) {
            command.put("html", html);
        }
        return null;
    }

    private static String cdp(Map<String, Object> args, Map<String, Object> command) {
        String method = ToolSupport.stringArg(args, "method");
        if (method == null || !method.matches("[A-Za-z][A-Za-z0-9]*\\.[A-Za-z][A-Za-z0-9]*")) {
            return "cdp 需要合法 method（形如 Domain.method 或 pilotStealth.status）";
        }
        command.put("method", method);
        if (args.get("params") instanceof Map<?, ?> rawParams) {
            Map<String, Object> clean = new LinkedHashMap<>();
            rawParams.forEach((k, v) -> {
                if (k != null) {
                    clean.put(String.valueOf(k), v);
                }
            });
            command.put("params", Map.copyOf(clean));
        }
        copyFlag(args, command, "allowProfileClear");
        return null;
    }

    private static String pageFetch(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) {
            return "fetch 需要 url（相对路径或当前站点可访问地址）";
        }
        command.put("url", url);
        copy(args, command, "method");
        if (args.get("headers") instanceof Map<?, ?> rawHeaders) {
            Map<String, String> headers = new LinkedHashMap<>();
            rawHeaders.forEach((k, v) -> {
                if (k != null && v != null) {
                    headers.put(String.valueOf(k), String.valueOf(v));
                }
            });
            command.put("headers", Map.copyOf(headers));
        }
        if (args.get("body") instanceof String body) {
            command.put("body", body);
        }
        if (args.get("timeoutMs") instanceof Number ms) {
            command.put("timeoutMs", Math.clamp(ms.intValue(), 500, 30_000));
        }
        String saveAs = ToolSupport.stringArg(args, "saveAs");
        if (saveAs != null) {
            try {
                command.put("saveAs", paths.resolve(saveAs).toString());
            } catch (RuntimeException e) {
                return "fetch 的 saveAs 必须在工作区内：" + saveAs;
            }
        }
        command.put("workspaceRoot", paths.resolve(".").toString());
        return null;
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
        copy(args, command, "tabId");
        List<String> keep = strings(args.get("keep"));
        if (!keep.isEmpty()) {
            command.put("keep", List.copyOf(keep));
        }
        return null;
    }

    /** switch_tab / close_tab / press / evaluate：一个必填字符串，键名随动作变化。 */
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

    /** fill / type：text 必须是字符串，空串照收（用于清空输入框）。 */
    private static String text(String action, Map<String, Object> args, Map<String, Object> command) {
        Object raw = args.get("text");
        if (!(raw instanceof String value)) {
            return action + " 需要 text";
        }
        command.put("text", value);
        copyFlag(args, command, "submit");
        copyFlag(args, command, "clear");
        return null;
    }

    private static String fillForm(Map<String, Object> args, Map<String, Object> command) {
        Object rawFields = args.get("fields");
        if (!(rawFields instanceof List<?> list) || list.isEmpty() || list.size() > MAX_FILL_FORM_FIELDS) {
            return "fill_form 的 fields 必须是包含 1–" + MAX_FILL_FORM_FIELDS + " 项字段对象的数组";
        }
        List<Map<String, Object>> normalizedFields = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Object rawItem = list.get(i);
            if (!(rawItem instanceof Map<?, ?> rawMap)) {
                return "fill_form 第 " + (i + 1) + " 项必须是对象";
            }
            Map<String, Object> fieldArgs = new LinkedHashMap<>();
            rawMap.forEach((k, v) -> {
                if (k != null) {
                    fieldArgs.put(String.valueOf(k), v);
                }
            });
            Map<String, Object> field = normalizeFormField(fieldArgs);
            if (field == null) {
                return "fill_form 第 " + (i + 1) + " 项缺少定位键（ref / selector / targetText / role / label）";
            }
            Object rawValue = fieldArgs.get("value");
            if (rawValue instanceof String || rawValue instanceof Boolean) {
                field.put("value", rawValue);
            } else if (rawValue instanceof Number n && Double.isFinite(n.doubleValue())) {
                field.put("value", String.valueOf(n));
            } else {
                return "fill_form 第 " + (i + 1) + " 项缺少有效 value（支持文本、布尔或数字）";
            }
            String kind = ToolSupport.stringArg(fieldArgs, "kind");
            if (kind != null) {
                field.put("kind", kind.toLowerCase(Locale.ROOT));
            }
            copy(fieldArgs, field, "frame");
            copyFlag(fieldArgs, field, "exact");
            normalizedFields.add(field);
        }
        command.put("fields", List.copyOf(normalizedFields));
        copyFlag(args, command, "submit");
        copy(args, command, "submitRef");
        copy(args, command, "submitSelector");
        return null;
    }

    private static Map<String, Object> normalizeFormField(Map<String, Object> fieldArgs) {
        Map<String, Object> field = new LinkedHashMap<>();
        copy(fieldArgs, field, "ref");
        copy(fieldArgs, field, "selector");
        copy(fieldArgs, field, "targetText");
        copy(fieldArgs, field, "role");
        copy(fieldArgs, field, "label");
        return field.isEmpty() ? null : field;
    }

    private static String select(Map<String, Object> args, Map<String, Object> command) {
        List<String> values = strings(args.get("values"));
        if (values.isEmpty()) {
            return "select 需要 values";
        }
        command.put("values", values);
        return null;
    }

    private static String scroll(Map<String, Object> args, Map<String, Object> command) {
        String direction = ToolSupport.stringArg(args, "direction");
        if (direction != null) {
            String normalized = direction.toLowerCase(Locale.ROOT);
            if (!Set.of("up", "down", "left", "right").contains(normalized)) {
                return "scroll 的 direction 必须是 up、down、left 或 right";
            }
            command.put("direction", normalized);
        }
        Object rawAmount = args.get("amount");
        if (rawAmount != null) {
            Integer amount = intInRange(rawAmount, 1, 5000);
            if (amount == null) {
                return "scroll 的 amount 必须是 1–5000 的整数";
            }
            command.put("amount", amount);
        }
        if (args.get("x") != null || args.get("y") != null) {
            return coords(args, command, "x", "y", "scroll");
        }
        copy(args, command, "frame");
        return null;
    }

    private static String drag(Map<String, Object> args, Map<String, Object> command) {
        String problem = targetOrCoords(args, command, "x", "y");
        if (problem != null) {
            return "drag 起点需要 ref/selector 或坐标 (x, y)";
        }
        String targetRef = ToolSupport.stringArg(args, "targetRef");
        String targetSelector = ToolSupport.stringArg(args, "targetSelector");
        if (targetRef != null) {
            command.put("targetRef", targetRef);
            copy(args, command, "frame");
        } else if (targetSelector != null) {
            command.put("targetSelector", targetSelector);
            copy(args, command, "frame");
        } else if (args.get("targetX") != null || args.get("targetY") != null) {
            String dstProblem = coords(args, command, "targetX", "targetY", "drag 终点");
            if (dstProblem != null) {
                return dstProblem;
            }
        } else {
            return "drag 终点需要 targetRef / targetSelector 或坐标 (targetX, targetY)";
        }
        Object rawSteps = args.get("dragSteps");
        if (rawSteps != null) {
            Integer steps = intInRange(rawSteps, 2, 40);
            if (steps == null) {
                return "drag 的 dragSteps 必须是 2–40 的整数";
            }
            command.put("steps", steps);
        }
        return null;
    }

    private static String dialog(Map<String, Object> args, Map<String, Object> command) {
        Object accept = args.get("accept");
        if (accept != null) {
            if (!(accept instanceof Boolean value)) {
                return "dialog 的 accept 必须是布尔值 true/false";
            }
            command.put("accept", value);
            if (args.get("promptText") instanceof String promptText) {
                command.put("promptText", promptText);
            }
        }
        return null;
    }

    private static String batch(Map<String, Object> args, Map<String, Object> command, PathValidator paths,
        Predicate<String> allowPrivateLanHost) {
        Object rawSteps = args.get("steps");
        if (!(rawSteps instanceof List<?> list) || list.isEmpty() || list.size() > MAX_BATCH_STEPS) {
            return "batch 的 steps 必须是包含 1–" + MAX_BATCH_STEPS + " 项动作对象的数组";
        }
        boolean batchExternal = Boolean.TRUE.equals(args.get("external"));
        String pinnedExternalHost = hostOf(ToolSupport.stringArg(args, "expected_url"));
        String approvedPrivateLanHost = "";
        boolean hasTurboAction = false;
        List<Map<String, Object>> normalizedSteps = new ArrayList<>();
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
            if (lan.error() != null) {
                return lan.error();
            }
            approvedPrivateLanHost = lan.approvedHost();
            if (!approvedPrivateLanHost.isEmpty() && pinnedExternalHost.isEmpty()) {
                pinnedExternalHost = approvedPrivateLanHost;
            }
            normalizedSteps.add(subCmd);
        }
        if (hasTurboAction && normalizedSteps.size() > MAX_TURBO_BATCH_STEPS) {
            return "含导航/表单/断言/观测的 turbo batch 最多包含 " + MAX_TURBO_BATCH_STEPS + " 步（当前 " + normalizedSteps.size()
                + " 步）";
        }
        finalizeBatchCommand(args, command, normalizedSteps, batchExternal, approvedPrivateLanHost);
        return null;
    }

    private record BatchLanBoundary(String approvedHost, String error) {
    }

    private static String nextBatchPinnedHost(String op, Map<String, Object> subCmd, boolean batchExternal,
        String currentPinned) {
        if ("navigate".equals(op) && batchExternal && currentPinned.isEmpty()) {
            return hostOf(String.valueOf(subCmd.get("url")));
        }
        return currentPinned;
    }

    private static BatchLanBoundary checkBatchPrivateLanStep(int stepNo, String op, Map<String, Object> subCmd,
        boolean batchExternal, String approvedLanHost) {
        if (!"navigate".equals(op) || batchExternal || !Boolean.TRUE.equals(subCmd.get("approvedPrivateLan"))) {
            return new BatchLanBoundary(approvedLanHost, null);
        }
        String lanHost = hostOf(String.valueOf(subCmd.get("url")));
        if (approvedLanHost.isEmpty()) {
            return new BatchLanBoundary(lanHost, null);
        }
        if (!sameBatchExternalHost(lanHost, approvedLanHost)) {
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
        PathValidator paths, boolean batchExternal, String pinnedExternalHost, Predicate<String> allowPrivateLanHost) {
        Map<String, Object> stepArgs = toStringKeyMap(rawItem);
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
        if ("navigate".equals(lower) && batchExternal && !pinnedExternalHost.isEmpty()) {
            String navHost = hostOf(String.valueOf(subCmd.get("url")));
            if (!sameBatchExternalHost(navHost, pinnedExternalHost)) {
                return "batch 第 " + stepNumber + " 步越过已审批外网站点边界：" + navHost + "（预期：" + pinnedExternalHost + "）";
            }
        }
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

    /** 提取 batch 中所有 navigate 子步骤的目标 URL，供审批与支付/外网边界校验使用。 */
    static List<String> batchStepUrls(Map<String, Object> args) {
        if (args == null || !(args.get("steps") instanceof List<?> list)) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> step = toStringKeyMap(item);
            if (step == null) {
                continue;
            }
            String sub = batchSubAction(step);
            if ("navigate".equals(sub)) {
                String url = ToolSupport.stringArg(step, "url");
                if (url != null) {
                    urls.add(url);
                }
            }
        }
        return List.copyOf(urls);
    }

    /** 提取 batch 中所有 upload 子步骤参数，供审批与敏感文件校验使用。 */
    static List<Map<String, Object>> batchUploadSteps(Map<String, Object> args) {
        if (args == null || !(args.get("steps") instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> uploads = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> step = toStringKeyMap(item);
            if (step != null && "upload".equals(batchSubAction(step))) {
                uploads.add(step);
            }
        }
        return List.copyOf(uploads);
    }

    private static Map<String, Object> toStringKeyMap(Object raw) {
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        rawMap.forEach((k, v) -> {
            if (k != null) {
                copy.put(String.valueOf(k), v);
            }
        });
        return copy;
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
            return navigateUrl(stepArgs, subCmd, true, batchExternal, allowPrivateLanHost);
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
        String problem = dispatch(lower, stepArgs, subCmd, paths, allowPrivateLanHost);
        if (problem == null && "screenshot".equals(lower)) {
            copy(stepArgs, subCmd, "outputPath");
        }
        if (problem == null && needsTarget(lower, stepArgs)) {
            problem = target(stepArgs, subCmd);
        }
        return problem;
    }

    private static String assertText(Map<String, Object> args, Map<String, Object> command) {
        String text = ToolSupport.stringArg(args, "text");
        if (text == null) {
            return "assert_text 需要非空 text";
        }
        command.put("text", text);
        copy(args, command, "frame");
        copyFlag(args, command, "absent");
        copyFlag(args, command, "caseSensitive");
        copyWaitMs(args, command);
        return null;
    }

    private static String assertValue(Map<String, Object> args, Map<String, Object> command) {
        String targetProblem = target(args, command);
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
        copyFlag(args, command, "contains");
        copyFlag(args, command, "absent");
        copyWaitMs(args, command);
        return null;
    }

    private static String assertUrl(Map<String, Object> args, Map<String, Object> command) {
        String url = ToolSupport.stringArg(args, "url");
        if (url == null) {
            return "assert_url 需要非空 url";
        }
        command.put("url", url);
        copyFlag(args, command, "exact");
        copyFlag(args, command, "absent");
        copyWaitMs(args, command);
        return null;
    }

    private static String assertSelector(Map<String, Object> args, Map<String, Object> command) {
        String selector = ToolSupport.stringArg(args, "selector");
        if (selector == null) {
            return "assert_selector 需要非空 selector";
        }
        command.put("selector", selector);
        copy(args, command, "frame");
        String state = ToolSupport.stringArg(args, "state");
        if (state != null) {
            String normalized = state.toLowerCase(Locale.ROOT);
            if (!Set.of("visible", "hidden", "attached", "detached").contains(normalized)) {
                return "assert_selector 的 state 必须是 visible、hidden、attached 或 detached";
            }
            command.put("state", normalized);
        }
        if (args.get("count") != null) {
            Integer count = intInRange(args.get("count"), 0, 10_000);
            if (count == null) {
                return "assert_selector 的 count 必须是 0–10000 的整数";
            }
            command.put("count", count);
        }
        if (args.get("minCount") != null) {
            Integer minCount = intInRange(args.get("minCount"), 0, 10_000);
            if (minCount == null) {
                return "assert_selector 的 minCount 必须是 0–10000 的整数";
            }
            command.put("minCount", minCount);
        }
        copyWaitMs(args, command);
        return null;
    }

    private static String assertNoErrors(Map<String, Object> args, Map<String, Object> command) {
        copyFlag(args, command, "allowConsoleErrors");
        copyFlag(args, command, "allowPageErrors");
        copyFlag(args, command, "allowFailedRequests");
        return null;
    }

    private static void copyWaitMs(Map<String, Object> args, Map<String, Object> command) {
        if (args.get("ms") instanceof Number ms) {
            command.put("ms", Math.max(0, Math.min(15_000, ms.longValue())));
        }
    }

    static boolean sameBatchExternalHost(String candidateHost, String approvedHost) {
        if (candidateHost == null || candidateHost.isBlank() || approvedHost == null || approvedHost.isBlank()) {
            return false;
        }
        String candidate = BrowserHostPolicy.normalizeHost(candidateHost);
        String approved = BrowserHostPolicy.normalizeHost(approvedHost);
        if (BrowserHostPolicy.isBareIpAddress(approved)) {
            return candidate.equals(approved);
        }
        return candidate.equals(approved) || candidate.endsWith("." + approved);
    }

    private static String record(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        if (mode == null) {
            return "record 需要 mode（start / stop / status）";
        }
        String lower = mode.toLowerCase(Locale.ROOT);
        if (!Set.of("start", "stop", "status").contains(lower)) {
            return "record 的 mode 必须是 start、stop 或 status";
        }
        command.put("mode", lower);
        return null;
    }

    private static String storageState(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        String lower = mode == null ? "list" : mode.toLowerCase(Locale.ROOT);
        if (!Set.of("save", "load", "clear", "list").contains(lower)) {
            return "storage_state 的 mode 必须是 save、load、clear 或 list";
        }
        command.put("mode", lower);
        String name = ToolSupport.stringArg(args, "name");
        if (name != null) {
            if (!name.matches("[A-Za-z0-9_-]{1,64}")) {
                return "storage_state 的 name 只允许 1-64 位字母、数字、下划线或连字符";
            }
            command.put("name", name);
        }
        return null;
    }

    private static String mockRoute(Map<String, Object> args, Map<String, Object> command) {
        String mode = ToolSupport.stringArg(args, "mode");
        String lower = mode == null ? "list" : mode.toLowerCase(Locale.ROOT);
        if (!Set.of("add", "clear", "list").contains(lower)) {
            return "mock_route 的 mode 必须是 add、clear 或 list";
        }
        command.put("mode", lower);
        if ("add".equals(lower)) {
            String pattern = ToolSupport.stringArg(args, "urlPattern");
            if (pattern == null) {
                return "mock_route(add) 需要 urlPattern";
            }
            command.put("urlPattern", pattern);
            copy(args, command, "method");
            copy(args, command, "contentType");
            if (args.get("body") instanceof String body) {
                command.put("body", body);
            }
            if (args.get("status") != null) {
                Integer status = intInRange(args.get("status"), 100, 599);
                if (status == null) {
                    return "mock_route 的 status 必须是 100–599 的整数";
                }
                command.put("status", status);
            }
        }
        return null;
    }

    /** upload：数量与大小有上限，每个文件都要解析成工作区或产物目录内的普通文件。 */
    private static String upload(Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        List<String> files = strings(args.get("files"));
        if (files.isEmpty()) {
            return "upload 需要 files";
        }
        if (files.size() > MAX_UPLOAD_FILES) {
            return "upload 一次最多 " + MAX_UPLOAD_FILES + " 个文件";
        }
        List<String> resolved = new ArrayList<>();
        long totalBytes = 0L;
        for (String file : files) {
            try {
                Path path = uploadable(paths, file);
                if (!Files.isRegularFile(path)) {
                    return "文件不存在或不是普通文件: " + file;
                }
                long size = Files.size(path);
                if (size > MAX_UPLOAD_FILE_BYTES) {
                    return "文件超过单文件上传上限（25 MiB）: " + file;
                }
                totalBytes += size;
                if (totalBytes > MAX_UPLOAD_TOTAL_BYTES) {
                    return "上传文件总大小超过上限（50 MiB）";
                }
                resolved.add(path.toString());
            } catch (IOException e) {
                return "无法读取文件大小: " + file;
            } catch (RuntimeException e) {
                return "文件不在工作区内或不可读: " + file;
            }
        }
        command.put("files", resolved);
        return null;
    }

    static boolean hasSensitiveUploadFile(Map<String, Object> args) {
        return hasSensitiveUploadFile(args, null);
    }

    static boolean hasSensitiveUploadFile(Map<String, Object> args, PathValidator paths) {
        if (args == null) {
            return false;
        }
        SensitiveFileGuard.WorkspaceGuard guard = paths == null ? null : SensitiveFileGuard.forWorkspace(paths.root());
        for (String raw : strings(args.get("files"))) {
            if (isSensitiveUploadPath(raw)) {
                return true;
            }
            if (paths != null) {
                try {
                    Path resolved = paths.resolve(raw);
                    if (isSensitiveUploadPath(resolved.toString())
                        || (guard != null && guard.checkFile(raw, resolved).blocked())) {
                        return true;
                    }
                } catch (RuntimeException e) {
                    LOGGER.debug("跳过无法在工作区内解析的上传敏感性检查路径：{}", raw, e);
                }
            }
        }
        return false;
    }

    /** 校验 upload 的全部文件均严格位于工作区内且不属于敏感文件，供本地回环自治围栏判定使用。 */
    static boolean areAllWorkspaceNonSensitiveUploadFiles(Map<String, Object> args, PathValidator paths) {
        if (args == null || paths == null) {
            return false;
        }
        List<String> files = strings(args.get("files"));
        if (files.isEmpty() || files.size() > MAX_UPLOAD_FILES) {
            return false;
        }
        SensitiveFileGuard.WorkspaceGuard guard = SensitiveFileGuard.forWorkspace(paths.root());
        for (String raw : files) {
            if (isSensitiveUploadPath(raw)) {
                return false;
            }
            try {
                Path resolved = paths.resolve(raw);
                if (isSensitiveUploadPath(resolved.toString()) || guard.checkFile(raw, resolved).blocked()) {
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSensitiveUploadPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        if (SensitiveFileGuard.isSensitivePath(raw)) {
            return true;
        }
        Path fileName = Path.of(raw.replace('\\', '/')).getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        if (SENSITIVE_UPLOAD_EXACT_NAMES.contains(name) || name.startsWith(".env.")) {
            return true;
        }
        for (String ext : SENSITIVE_UPLOAD_EXTENSIONS) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        return name.contains("credentials") || name.contains("secret");
    }

    static List<String> uploadSummaries(Map<String, Object> args, PathValidator paths) {
        if (args == null || paths == null) {
            return List.of();
        }
        List<String> summaries = new ArrayList<>();
        for (String raw : strings(args.get("files"))) {
            try {
                Path resolved = uploadable(paths, raw);
                if (Files.isRegularFile(resolved)) {
                    long bytes = Files.size(resolved);
                    String sizeText =
                        bytes >= 1024 * 1024 ? String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0))
                            : Math.max(1L, Math.round(bytes / 1024.0)) + " KiB";
                    summaries.add(raw + " (" + sizeText + ")");
                    continue;
                }
            } catch (IOException | RuntimeException ignored) {
                // 展示原始路径，避免 approvalDescription 抛异常
            }
            summaries.add(raw);
        }
        return List.copyOf(summaries);
    }

    private static String resize(Map<String, Object> args, Map<String, Object> command) {
        String problem = dimension(args, command, "width", 280, 1920);
        return problem != null ? problem : dimension(args, command, "height", 220, 1600);
    }

    private static String emulate(Map<String, Object> args, Map<String, Object> command) {
        boolean provided = false;
        Object rawColorScheme = args.get("colorScheme");
        if (rawColorScheme != null) {
            String normalized = normalizeOption(rawColorScheme);
            if (!EMULATE_COLOR_SCHEMES.contains(normalized)) {
                return "emulate 的 colorScheme 必须是 dark、light 或 no-preference";
            }
            command.put("colorScheme", normalized);
            provided = true;
        }
        Object rawReducedMotion = args.get("reducedMotion");
        if (rawReducedMotion != null) {
            String normalized = normalizeOption(rawReducedMotion);
            if (!EMULATE_REDUCED_MOTIONS.contains(normalized)) {
                return "emulate 的 reducedMotion 必须是 reduce 或 no-preference";
            }
            command.put("reducedMotion", normalized);
            provided = true;
        }
        Object rawOffline = args.get("offline");
        if (rawOffline != null) {
            if (!(rawOffline instanceof Boolean offline)) {
                return "emulate 的 offline 必须是布尔值 true/false";
            }
            command.put("offline", offline);
            provided = true;
        }
        Object rawDevice = args.get("device");
        if (rawDevice != null) {
            String normalized = normalizeOption(rawDevice);
            if (!EMULATE_DEVICES.contains(normalized)) {
                return "emulate 的 device 必须是 desktop、tablet 或 mobile";
            }
            command.put("device", normalized);
            provided = true;
        }
        if (!provided) {
            return "emulate 至少需要提供 colorScheme、reducedMotion、offline 或 device 之一";
        }
        return null;
    }

    private static String normalizeOption(Object raw) {
        return raw instanceof String s ? s.strip().toLowerCase(Locale.ROOT) : "";
    }

    private static String dimension(Map<String, Object> args, Map<String, Object> command, String key, int min,
        int max) {
        Integer value = intInRange(args.get(key), min, max);
        if (value == null) {
            return "resize 的 " + key + " 必须是 " + min + "–" + max + " 的整数";
        }
        command.put(key, value);
        return null;
    }

    private static Integer intInRange(Object raw, int min, int max) {
        if (!(raw instanceof Number n)) {
            return null;
        }
        double value = n.doubleValue();
        if (!Double.isFinite(value) || value != Math.rint(value) || value < min || value > max) {
            return null;
        }
        return n.intValue();
    }

    /** console / network：过滤条件随动作不同，clear 两者通用；network 支持按 requestId 查单条详情。 */
    private static String logs(String action, Map<String, Object> args, Map<String, Object> command) {
        if ("console".equals(action)) {
            copy(args, command, "level");
        } else {
            if (args.get("requestId") != null) {
                String requestId = ToolSupport.stringArg(args, "requestId");
                if (requestId == null || !REQUEST_ID_PATTERN.matcher(requestId).matches()) {
                    return "network 的 requestId 格式无效（应形如 req-1，来自 network 列表）";
                }
                command.put("requestId", requestId);
            }
            String maxErr = copyMaxBodyChars(args, command);
            if (maxErr != null) {
                return maxErr;
            }
            copy(args, command, "filter");
            copy(args, command, "method");
            copyFlag(args, command, "failedOnly");
            copyFlag(args, command, "includeBody");
        }
        copyFlag(args, command, "clear");
        return null;
    }

    /** wait：ms 收敛到 0–15000，支持 text / selector / url / responseUrl / loadState / frame 与 state(visible/hidden/attached/detached)。 */
    private static String waitFor(Map<String, Object> args, Map<String, Object> command) {
        copy(args, command, "text");
        copy(args, command, "selector");
        copy(args, command, "url");
        copy(args, command, "frame");
        Object rawResponseUrl = args.get("responseUrl");
        if (rawResponseUrl != null) {
            if (!(rawResponseUrl instanceof String raw) || raw.isBlank()) {
                return "wait 的 responseUrl 必须是非空字符串";
            }
            command.put("responseUrl", raw.strip());
            copy(args, command, "method");
        }
        String state = ToolSupport.stringArg(args, "state");
        if (state != null) {
            String normalized = state.toLowerCase(Locale.ROOT);
            if (!Set.of("visible", "hidden", "attached", "detached").contains(normalized)) {
                return "wait 的 state 必须是 visible、hidden、attached 或 detached";
            }
            command.put("state", normalized);
        }
        Object rawLoadState = args.get("loadState");
        if (rawLoadState != null) {
            String normalized = normalizeOption(rawLoadState);
            if (!WAIT_LOAD_STATES.contains(normalized)) {
                return "wait 的 loadState 必须是 domcontentloaded、load 或 networkidle";
            }
            command.put("loadState", normalized);
        }
        if (args.get("ms") instanceof Number ms) {
            command.put("ms", Math.max(0, Math.min(15_000, ms.longValue())));
        }
        return null;
    }

    private static String target(Map<String, Object> args, Map<String, Object> command) {
        String ref = ToolSupport.stringArg(args, "ref");
        String selector = ToolSupport.stringArg(args, "selector");
        String targetText = ToolSupport.stringArg(args, "targetText");
        String role = ToolSupport.stringArg(args, "role");
        if (ref == null && selector == null && targetText == null && role == null) {
            return "需要 ref（来自 snapshot）或 selector（也支持 targetText / role）";
        }
        if (ref != null) {
            command.put("ref", ref);
        } else if (selector != null) {
            command.put("selector", selector);
        } else {
            if (role != null) {
                command.put("role", role);
            }
            if (targetText != null) {
                command.put("targetText", targetText);
            }
            copyFlag(args, command, "exact");
        }
        copy(args, command, "frame");
        return null;
    }

    private static String targetOrCoords(Map<String, Object> args, Map<String, Object> command, String xKey,
        String yKey) {
        if (hasTargetArg(args)) {
            return target(args, command);
        }
        if (args.get(xKey) != null || args.get(yKey) != null) {
            return coords(args, command, xKey, yKey, "操作");
        }
        return "需要 ref（来自 snapshot）、selector 或坐标 (" + xKey + ", " + yKey + ")（也支持 targetText / role）";
    }

    private static String coords(Map<String, Object> args, Map<String, Object> command, String xKey, String yKey,
        String prefix) {
        Object rx = args.get(xKey);
        Object ry = args.get(yKey);
        if (!(rx instanceof Number nx) || !(ry instanceof Number ny) || !Double.isFinite(nx.doubleValue())
            || !Double.isFinite(ny.doubleValue())) {
            return prefix + " 需要成对的数字坐标 (" + xKey + ", " + yKey + ")";
        }
        int x = Math.max(0, Math.min(4096, (int)Math.round(nx.doubleValue())));
        int y = Math.max(0, Math.min(4096, (int)Math.round(ny.doubleValue())));
        command.put(xKey, x);
        command.put(yKey, y);
        return null;
    }

    private static void copy(Map<String, Object> args, Map<String, Object> command, String key) {
        String value = ToolSupport.stringArg(args, key);
        if (value != null) {
            command.put(key, value);
        }
    }

    private static void copyBounded(Map<String, Object> args, Map<String, Object> command, String key, int maxChars) {
        putBounded(command, key, ToolSupport.stringArg(args, key), maxChars);
    }

    private static void putBounded(Map<String, Object> command, String key, String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.strip();
        command.put(key, trimmed.length() > maxChars ? trimmed.substring(0, maxChars) : trimmed);
    }

    private static void copyFlag(Map<String, Object> args, Map<String, Object> command, String key) {
        if (Boolean.TRUE.equals(args.get(key))) {
            command.put(key, true);
        }
    }

    private static List<String> strings(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).strip());
                }
            }
        } else if (value instanceof String single && !single.isBlank()) {
            out.add(single.strip());
        }
        return out;
    }

    /** 上传来源：工作区内的文件，或本工具自己产出的截图。 */
    private static Path uploadable(PathValidator paths, String raw) {
        try {
            return paths.resolve(raw);
        } catch (RuntimeException e) {
            Path artifacts = ToolArtifacts.directory("").toAbsolutePath().normalize();
            Path candidate = Path.of(raw).toAbsolutePath().normalize();
            if (candidate.startsWith(artifacts)) {
                return candidate;
            }
            throw e;
        }
    }

    /** 返回规范化小写主机名（去掉方括号与尾点）；无效或非 HTTP(S) 返回空串。 */
    public static String hostOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return "";
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return "";
            }
            String lower = host.strip().toLowerCase(Locale.ROOT);
            if (lower.startsWith("[") && lower.endsWith("]")) {
                lower = lower.substring(1, lower.length() - 1);
            }
            while (lower.endsWith(".")) {
                lower = lower.substring(0, lower.length() - 1);
            }
            return lower;
        } catch (URISyntaxException e) {
            return "";
        }
    }

    /**
     * 判断下载目标是否属于需要人工审批的特定/高风险类型（含可执行程序、脚本、压缩包、安装包、证书/密钥、PDF/宏文档、外网下载或未声明扩展名的未知目标）。
     * 仅当本机页面明确下载纯文本/常见图片/结构化数据时返回 {@code false}。
     */
    public static boolean isSensitiveDownloadTarget(Map<String, Object> args, String targetUrl) {
        List<String> hints = new ArrayList<>();
        if (args != null) {
            for (String key : List.of("filename", "targetText", "selector", "url", "expected_url")) {
                String value = ToolSupport.stringArg(args, key);
                if (value != null) {
                    hints.add(value);
                }
            }
        }
        if (targetUrl != null && !targetUrl.isBlank()) {
            hints.add(targetUrl.strip());
        }
        boolean foundSafe = false;
        for (String hint : hints) {
            var matcher = EXTENSION_TOKEN_PATTERN.matcher(hint);
            while (matcher.find()) {
                String ext = matcher.group(1).toLowerCase(Locale.ROOT);
                if (SENSITIVE_DOWNLOAD_EXTENSIONS.contains(ext)) {
                    return true;
                }
                if (SAFE_DOWNLOAD_EXTENSIONS.contains(ext)) {
                    foundSafe = true;
                }
            }
        }
        if (isExternalUrl(targetUrl) || (args != null && Boolean.TRUE.equals(args.get("external")))) {
            return true;
        }
        return !foundSafe;
    }

    /** 返回规范化 HTTP(S) origin（如 http://localhost:5173 或 https://example.com）；无效或非 HTTP(S) 返回 null。 */
    public static String originOf(String raw) {
        return Urls.originOf(raw);
    }

    public static boolean isLoopbackHost(String host) {
        return Urls.isLoopbackHost(host);
    }

    /** 是否为严格的本机回环 HTTP(S) URL（不含用户信息，且主机严格属于回环地址）。 */
    public static boolean isLoopbackUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(raw.strip());
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return false;
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return ("http".equals(scheme) || "https".equals(scheme)) && isLoopbackHost(uri.getHost());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** 是否为非本机回环的 HTTP(S) 外网地址，用于识别针对已打开外网页面的后续交互。 */
    public static boolean isExternalUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            return ("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null
                && !isLoopbackHost(uri.getHost());
        } catch (URISyntaxException e) {
            return false;
        }
    }

    public static boolean isPaymentUrl(String raw) {
        return matchesSensitiveUrl(raw, PAYMENT_HOSTS, PAYMENT_HOST_PATTERN, PAYMENT_PATH_PATTERN);
    }

    public static boolean isAuthUrl(String raw) {
        return matchesSensitiveUrl(raw, AUTH_HOSTS, AUTH_HOST_PATTERN, AUTH_PATH_PATTERN);
    }

    private static boolean matchesSensitiveUrl(String raw, Set<String> hosts, Pattern hostPattern,
        Pattern pathPattern) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(raw.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return false;
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return hosts.contains(host) || hostPattern.matcher(host).find() || pathPattern.matcher(path).find();
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static String checkUrl(String url, Predicate<String> allowPrivateLanHost) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return "url 格式不正确: " + url;
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            return "url 不允许包含用户名或密码凭据: " + url;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return "url 只支持 http / https: " + url;
        }
        String host = BrowserHostPolicy.normalizeHost(uri.getHost());
        if (host.isEmpty()) {
            return "url 缺少有效主机名: " + url;
        }
        if (isLoopbackHost(host)) {
            return null;
        }
        if (BrowserHostPolicy.isLinkLocalOrMetadataHost(host)) {
            return "已拦截受保护的云元数据或链路本地地址: " + url;
        }
        if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
            if (allowPrivateLanHost != null && allowPrivateLanHost.test(host)) {
                return null;
            }
            return "私有局域网地址 " + host + " 未在白名单（PILOT_BROWSER_ALLOW_HOSTS）中；请加入白名单，或传 external=true 与 purpose 申请审批后访问: "
                + url;
        }
        return "browser 只能打开本机地址（localhost / 127.0.0.1 / [::1]）: " + url + "；外部网页内容请用 web_fetch";
    }

    private static String checkExternalUrl(String value) {
        try {
            URI uri = new URI(value);
            if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
                return "外网与局域网地址均不允许包含用户名/密码";
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return "仅支持 http / https 地址";
            }
            String host = BrowserHostPolicy.normalizeHost(uri.getHost());
            if (host.isEmpty()) {
                return "外网 URL 无效";
            }
            if (BrowserHostPolicy.isLinkLocalOrMetadataHost(host)) {
                return "已拦截受保护的云元数据或链路本地地址（禁止访问 169.254.0.0/16、fe80::/10 等）";
            }
            if (isLoopbackHost(host)) {
                return "外网流程不接受本机或 IP 地址；请使用公开 HTTPS 域名或受控 RFC1918 私有局域网地址";
            }
            if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
                return null;
            }
            if (BrowserHostPolicy.isBareIpAddress(host)) {
                return "外网流程不接受公网裸 IP 或未授权 IP 地址；请使用公开 HTTPS 域名或受控 RFC1918 私有局域网地址";
            }
            if (!"https".equals(scheme)) {
                return "外网仅支持无用户名/密码的 HTTPS 地址";
            }
            return null;
        } catch (URISyntaxException e) {
            return "外网 URL 无效";
        }
    }
}
