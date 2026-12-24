package com.pilot.core.browser;

import com.pilot.core.tool.ToolSupport;
import com.pilot.core.workspace.PathValidator;
import lombok.Getter;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 浏览器命令构造与安全边界门面：将工具参数校验并转换为 sidecar 命令，统一对外暴露 URL、上传下载与所有权辅助方法
 */
public final class BrowserCommand {

    static final long MAX_UPLOAD_FILE_BYTES = 25L * 1024L * 1024L; // 单文件上传上限（25 MiB）
    static final long MAX_UPLOAD_TOTAL_BYTES = 50L * 1024L * 1024L; // 单次批量上传总上限（50 MiB）
    static final int MAX_TURBO_BATCH_STEPS = 20; // turbo batch 最大步数上限

    public static final Set<String> OPENED_BY_VALUES = Set.of("user", "agent", "subagent");

    private static final Set<String> EXTERNAL_NO_EXPECTED_URL = Set.of("navigate", "new_tab", "open", "observe",
            "snapshot", "screenshot", "inspect", "inspect_element", "console", "network", "network_detail", "text",
            "links", "tabs", "wait", "scroll", "hover", "close", "task_space", "stop_lane", "stop_tab");
    private static final Set<String> OBSERVE_AFTER_ACTIONS = Set.of("navigate", "click", "dblclick", "right_click",
            "fill", "fill_form", "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "batch",
            "emulate");

    /**
     * 截图工作区输出路径解析结果
     */
    @Getter
    static class OutputPathResolution {

        private final Path target; // 解析后的工作区可写目标路径
        private final String error; // 校验错误信息；null 表示合法

        OutputPathResolution(Path target, String error) {
            this.target = target;
            this.error = error;
        }

        Path target() {
            return target;
        }

        String error() {
            return error;
        }
    }

    private BrowserCommand() {
    }

    /**
     * 校验并拼装 sidecar 命令；返回非空表示参数错误
     */
    static String build(String action, Map<String, Object> args, Map<String, Object> command, PathValidator paths) {
        return build(action, args, command, paths, host -> false);
    }

    /**
     * 校验并拼装 sidecar 命令（支持私有局域网显式白名单回调）；返回非空表示参数错误
     */
    static String build(String action, Map<String, Object> args, Map<String, Object> command, PathValidator paths,
            Predicate<String> allowPrivateLanHost) {
        // 1. 外网作用域与公共元素目标前置校验
        String problem = externalScope(action, args, command);
        if (problem != null) return problem;
        problem = BrowserCommandArgs.needsTarget(action, args) ? BrowserCommandArgs.target(args, command) : null;
        if (problem != null) return problem;

        // 2. 分派到具体动作构造器并补充所有权与 observeAfter 标记
        String result = BrowserCommandControl.dispatch(action, args, command, paths, allowPrivateLanHost);
        if (result == null) {
            result = applyOwnership(args, command);
        }
        if (result == null && (OBSERVE_AFTER_ACTIONS.contains(action)
                || ("inspect".equals(action) && Boolean.TRUE.equals(command.get("layout"))))) {
            BrowserCommandArgs.copyFlag(args, command, "observeAfter");
        }
        return result;
    }

    /**
     * 校验并拷贝可选标签所有权与后台打开字段（background / openedBy / agentId / profileId / lane / busy）
     */
    public static String applyOwnership(Map<String, Object> args, Map<String, Object> command) {
        if (args == null || command == null) return null;
        String problem = copyOptionalBoolean(args, command, "background");
        if (problem != null) return problem;
        problem = copyOptionalBoolean(args, command, "busy");
        if (problem != null) return problem;
        problem = copyOpenedBy(args, command);
        if (problem != null) return problem;
        BrowserCommandArgs.copyBounded(args, command, "agentId", BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        BrowserCommandArgs.copyBounded(args, command, "profileId", BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        BrowserCommandArgs.copyBounded(args, command, "lane", BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        return null;
    }

    /**
     * 基于已有命令附加标签所有权与后台打开选项，不修改入参 Map
     */
    public static Map<String, Object> withOwnership(Map<String, Object> base, Boolean background, String openedBy,
            String agentId, String profileId, String lane) {
        Map<String, Object> out = new LinkedHashMap<>();
        copyNonNullEntries(base, out);
        if (background != null) out.put("background", background);
        putOpenedByIfValid(out, openedBy);
        BrowserCommandArgs.putBounded(out, "agentId", agentId, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        BrowserCommandArgs.putBounded(out, "profileId", profileId, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        BrowserCommandArgs.putBounded(out, "lane", lane, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        return out;
    }

    /**
     * 构造定向停止单个子代理泳道的 sidecar 命令
     */
    public static Map<String, Object> stopLaneCommand(String lane) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", "stop_lane");
        command.put("userInitiated", true);
        BrowserCommandArgs.putBounded(command, "lane", lane, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        return command;
    }

    /**
     * 构造定向停止单个标签页的 sidecar 命令
     */
    public static Map<String, Object> stopTabCommand(String tabId, String lane) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", "stop_tab");
        command.put("userInitiated", true);
        BrowserCommandArgs.putBounded(command, "tabId", tabId, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        BrowserCommandArgs.putBounded(command, "lane", lane, BrowserCommandArgs.MAX_OWNERSHIP_ID_CHARS);
        return command;
    }

    static OutputPathResolution resolveScreenshotOutputPath(Map<String, Object> args, PathValidator paths) {
        return BrowserCommandFiles.resolveScreenshotOutputPath(args, paths);
    }

    static String screenshotOutputExtension(Path path) {
        return BrowserCommandFiles.screenshotOutputExtension(path);
    }

    static boolean isTurboBatchCommand(Map<String, Object> command) {
        return BrowserCommandBatch.isTurboBatchCommand(command);
    }

    static List<String> batchStepUrls(Map<String, Object> args) {
        return BrowserCommandBatch.batchStepUrls(args);
    }

    static List<Map<String, Object>> batchUploadSteps(Map<String, Object> args) {
        return BrowserCommandBatch.batchUploadSteps(args);
    }

    static boolean sameBatchExternalHost(String candidateHost, String approvedHost) {
        return BrowserCommandUrls.sameBatchExternalHost(candidateHost, approvedHost);
    }

    static boolean hasSensitiveUploadFile(Map<String, Object> args) {
        return BrowserCommandFiles.hasSensitiveUploadFile(args, null);
    }

    static boolean hasSensitiveUploadFile(Map<String, Object> args, PathValidator paths) {
        return BrowserCommandFiles.hasSensitiveUploadFile(args, paths);
    }

    static boolean areAllWorkspaceNonSensitiveUploadFiles(Map<String, Object> args, PathValidator paths) {
        return BrowserCommandFiles.areAllWorkspaceNonSensitiveUploadFiles(args, paths);
    }

    static List<String> uploadSummaries(Map<String, Object> args, PathValidator paths) {
        return BrowserCommandFiles.uploadSummaries(args, paths);
    }

    /**
     * 返回规范化小写主机名（去掉方括号与尾点）；无效或非 HTTP(S) 返回空串
     */
    public static String hostOf(String raw) {
        return BrowserCommandUrls.hostOf(raw);
    }

    /**
     * 判断下载目标是否属于需要人工审批的高风险类型；仅当本机页面明确下载纯文本/图片/结构化数据时返回 false
     */
    public static boolean isSensitiveDownloadTarget(Map<String, Object> args, String targetUrl) {
        return BrowserCommandFiles.isSensitiveDownloadTarget(args, targetUrl);
    }

    /**
     * 返回规范化 HTTP(S) origin（如 http://localhost:5173 或 https://example.com）；无效或非 HTTP(S) 返回 null
     */
    public static String originOf(String raw) {
        return BrowserCommandUrls.originOf(raw);
    }

    public static boolean isLoopbackHost(String host) {
        return BrowserCommandUrls.isLoopbackHost(host);
    }

    /**
     * 是否为严格的本机回环 HTTP(S) URL（不含用户信息，且主机严格属于回环地址）
     */
    public static boolean isLoopbackUrl(String raw) {
        return BrowserCommandUrls.isLoopbackUrl(raw);
    }

    /**
     * 是否为非本机回环的 HTTP(S) 外网地址，用于识别针对已打开外网页面的后续交互
     */
    public static boolean isExternalUrl(String raw) {
        return BrowserCommandUrls.isExternalUrl(raw);
    }

    public static boolean isPaymentUrl(String raw) {
        return BrowserCommandUrls.isPaymentUrl(raw);
    }

    public static boolean isAuthUrl(String raw) {
        return BrowserCommandUrls.isAuthUrl(raw);
    }

    /**
     * 外网动作先要 purpose；高影响交互还要用 expected_url 绑定审批时的页面
     */
    private static String externalScope(String action, Map<String, Object> args, Map<String, Object> command) {
        if (!Boolean.TRUE.equals(args.get("external"))) {
            return null;
        }

        // 外网操作必须写清意图，避免模型悄悄跑去操作外部站点
        String purpose = ToolSupport.stringArg(args, "purpose");
        if (purpose == null) {
            return "外网操作需要 purpose 说明目标、最终内容和影响";
        }

        // 非只读/导航动作必须用 expected_url 锁定审批时看到的页面，防页面跳转后误点
        if (!EXTERNAL_NO_EXPECTED_URL.contains(action) && ToolSupport.stringArg(args, "expected_url") == null) {
            return "外网交互需要 expected_url 绑定审批时的页面";
        }
        command.put("approvedExternal", true);
        BrowserCommandArgs.copy(args, command, "expected_url");
        return null;
    }

    // 校验可选布尔参数（缺失忽略，非布尔值直接报类型错）
    private static String copyOptionalBoolean(Map<String, Object> args, Map<String, Object> command, String key) {
        Object raw = args.get(key);
        if (raw == null) return null;
        if (!(raw instanceof Boolean flag)) return key + " 必须是布尔值 true/false";
        command.put(key, flag);
        return null;
    }

    // 校验并规范化 openedBy 取值（user / agent / subagent）
    private static String copyOpenedBy(Map<String, Object> args, Map<String, Object> command) {
        Object rawOpenedBy = args.get("openedBy");
        if (rawOpenedBy == null) return null;
        String normalized = BrowserCommandArgs.normalizeOption(rawOpenedBy);
        if (!OPENED_BY_VALUES.contains(normalized)) return "openedBy 必须是 user、agent 或 subagent";
        command.put("openedBy", normalized);
        return null;
    }

    // 把基础命令 Map 中键和值都非空的项拷贝到新 Map，避免修改调用方入参
    private static void copyNonNullEntries(Map<String, Object> base, Map<String, Object> out) {
        if (base == null) return;
        for (Map.Entry<String, Object> entry : base.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                out.put(entry.getKey(), entry.getValue());
            }
        }
    }

    // 仅在 openedBy 属于合法枚举值时写入命令 Map
    private static void putOpenedByIfValid(Map<String, Object> out, String openedBy) {
        if (openedBy == null || openedBy.isBlank()) return;
        String normalized = openedBy.strip().toLowerCase(Locale.ROOT);
        if (OPENED_BY_VALUES.contains(normalized)) out.put("openedBy", normalized);
    }
}
