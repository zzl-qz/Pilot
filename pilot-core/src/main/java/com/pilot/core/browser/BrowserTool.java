package com.pilot.core.browser;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.message.Attachment;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.LocalInteraction;
import com.pilot.core.tool.PromptedTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.ImageFiles;
import com.pilot.core.workspace.PathValidator;

/**
 * 在隔离的浏览器里验证本机 Web 应用：打开页面、读 DOM 快照、点击 / 输入 / 上传、截图，
 * 并查看控制台与网络记录。独立浏览器上下文按会话隔离存储；桌面标签按会话归属，共享工作区浏览器分区。
 *
 * <p>能力随运行时握手声明（{@link #availability()}）：浏览器没装或没起来时模型根本看不到这个工具。
 * 默认打开回环地址。公开 HTTPS 在完全放行时直接打开；其他档位仍要确认。
 * 在页面里执行任意脚本（evaluate）始终审批。上传的文件必须在工作区内。
 *
 * <p>权限按动作区分：看（导航 / 快照 / 截图 / 控制台 / 网络 / 等待）视为只读；
 * 点击、输入、选择、上传是本机交互（{@link LocalInteraction}），READ_ONLY 拒绝、ASK 审批、AUTO_EDIT 放行；
 * 在页面里执行任意脚本（evaluate）默认每次审批，除非用户为这个站点单独记住了授权。
 */
public final class BrowserTool extends PromptedTool implements LocalInteraction {
    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserTool.class);
    private static final Set<String> OBSERVATIONS = Set.of("navigate", "new_tab", "handoff", "reload", "back",
        "forward", "observe", "snapshot", "screenshot", "console", "network", "network_detail", "wait", "close", "text",
        "links", "tabs", "inspect", "inspect_element", "resize", "record");
    private static final Set<String> INTERACTIONS =
        Set.of("click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press", "paste", "select",
            "check", "uncheck", "scroll", "drag", "dialog", "batch", "script", "upload", "download", "switch_tab",
            "close_tab", "storage_state", "mock_route", "emulate", "fetch", "task_space", "cdp");
    /** 用户接管（paused）时拦截的动作：交互类 + 会打断用户的导航/新标签/关闭/脚本。观察类与 handoff 放行。 */
    private static final Set<String> PAUSED_BLOCKS =
        union(INTERACTIONS, Set.of("navigate", "new_tab", "reload", "back", "forward", "close", "evaluate", "resize"));
    private static final List<String> ACTIONS = List.of("navigate", "new_tab", "handoff", "reload", "back", "forward",
        "observe", "snapshot", "click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press",
        "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "batch", "script", "upload", "download",
        "screenshot", "record", "console", "network", "network_detail", "storage_state", "mock_route", "fetch", "cdp",
        "task_space", "text", "links", "tabs", "switch_tab", "close_tab", "wait", "evaluate", "close", "inspect",
        "inspect_element", "resize", "emulate");
    private static final List<String> ACTIONS_NO_EVALUATE =
        ACTIONS.stream().filter(action -> !"evaluate".equals(action) && !"cdp".equals(action)).toList();
    private static final int MAX_SCREENSHOTS_KEPT = 40;
    private static final int MAX_DOWNLOADS_KEPT = 40;
    private static final int MAX_RECORDINGS_KEPT = 20;
    /** 打开、刷新、后退、前进要等页面加载，给得最宽。 */
    private static final Duration NAVIGATION_TIMEOUT = Duration.ofSeconds(45);
    /** 批量操作最大总超时上限（按步数动态放宽，避免多步表单超时误杀）。 */
    private static final long MAX_BATCH_TIMEOUT_SECONDS = 300L;
    /** 多字段表单填写最大超时上限。 */
    private static final long MAX_FILL_FORM_TIMEOUT_SECONDS = 120L;
    /** 截图、下载和显式等待。 */
    private static final Duration CAPTURE_TIMEOUT = Duration.ofSeconds(30);
    /** 其余点击、输入等普通操作。 */
    private static final Duration ACTION_TIMEOUT = Duration.ofSeconds(25);
    private static final Duration HANDOFF_TIMEOUT = Duration.ofMinutes(10);
    /** 无交互浏览器控制面板连接时的接管宽限时长；避免无人值守/API 会话白等 10 分钟。 */
    private static final Duration UNATTENDED_HANDOFF_TIMEOUT = Duration.ofSeconds(15);
    /** 连续后端执行失败多少次时给出换路提示 / 触发防空转熔断。 */
    private static final int CONSECUTIVE_ERROR_HINT_AT = 3;
    private static final int CONSECUTIVE_ERROR_ABORT_AT = 5;
    /** 同一页面地址与状态摘要连续无进展多少次时给出提示 / 触发防空转熔断。 */
    private static final int STAGNANT_STATE_HINT_AT = 4;
    private static final int STAGNANT_STATE_ABORT_AT = 6;
    private static final Set<String> NON_STALL_ACTIONS = Set.of("close", "record", "task_space");

    private final BrowserBackend backend;
    private final String sessionId;
    private final PathValidator paths;
    private final AtomicLong shots = new AtomicLong();
    private String parentSessionId;
    private String runId = "";
    private String agentId = "";
    private BrowserEvidenceRecorder evidenceRecorder;
    private BrowserHandoffBroker handoffBroker;
    private BiPredicate<String, Map<String, Object>> siteTrust = (action, args) -> false;
    private Predicate<String> domainAllowed = host -> false;
    private String configuredAllowHosts = defaultEnv("PILOT_BROWSER_ALLOW_HOSTS");
    private String configuredDenyHosts = defaultEnv("PILOT_BROWSER_DENY_HOSTS");
    private BooleanSupplier autoApprove = () -> false;
    private BooleanSupplier autonomousLocalFence = () -> false;
    private Consumer<BrowserRuntimeHealth> runtimeHealthListener;
    private volatile BrowserRuntimeHealth lastRuntimeHealth;
    private boolean allowEvaluate = true;
    private Duration handoffTimeout = HANDOFF_TIMEOUT;
    private Duration unattendedHandoffTimeout = UNATTENDED_HANDOFF_TIMEOUT;
    private int consecutiveBackendErrors;
    private String lastPageStateDigest = "";
    private int stagnantPageStreak;

    public BrowserTool(BrowserBackend backend, String sessionId, PathValidator paths) {
        super(ToolNames.BROWSER);
        this.backend = backend;
        this.sessionId = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
        this.parentSessionId = this.sessionId;
        this.paths = paths;
    }

    public BrowserTool withRunContext(String parentSessionId, String runId, String agentId) {
        if (parentSessionId != null && !parentSessionId.isBlank()) {
            this.parentSessionId = parentSessionId.strip();
        }
        this.runId = runId == null ? "" : runId.strip();
        this.agentId = agentId == null ? "" : agentId.strip();
        return this;
    }

    public BrowserTool withEvidenceRecorder(BrowserEvidenceRecorder recorder) {
        this.evidenceRecorder = recorder;
        return this;
    }

    public BrowserTool withHandoffBroker(BrowserHandoffBroker broker) {
        this.handoffBroker = broker;
        return this;
    }

    /**
     * 站点级授权断言：用户在审批卡上「记住这个站点」后，{@code evaluate} 不再逐次打断。
     *
     * <p>只影响 {@code evaluate}；上传、下载与敏感页面的确认不受影响。
     */
    public BrowserTool withSiteTrust(BiPredicate<String, Map<String, Object>> trust) {
        this.siteTrust = trust == null ? (action, args) -> false : trust;
        return this;
    }

    /**
     * 外网域名白名单断言：返回 true 表示该域名已在本会话或永久白名单内，普通页面访问免重复弹窗审批。
     * 登录/支付页、文件上传与特定类型文件下载不受域名白名单豁免，仍会暂停确认。
     */
    public BrowserTool withDomainAllowlist(Predicate<String> allowed) {
        this.domainAllowed = allowed == null ? host -> false : allowed;
        return this;
    }

    /** 显式配置主机放行/拒绝清单（覆盖进程环境变量 {@code PILOT_BROWSER_ALLOW_HOSTS} / {@code PILOT_BROWSER_DENY_HOSTS}）。 */
    public BrowserTool withHostPolicy(String allowHosts, String denyHosts) {
        this.configuredAllowHosts = allowHosts == null ? "" : allowHosts.strip();
        this.configuredDenyHosts = denyHosts == null ? "" : denyHosts.strip();
        return this;
    }

    /**
     * 完全放行（AUTO）模式断言：为 true 时内置浏览器操作直接放行、不再逐次弹窗询问；
     * 支付页防误付交接引导与危险可执行下载内容审查仍由执行层自动兜底。
     */
    public BrowserTool withAutoApprove(BooleanSupplier autoApprove) {
        this.autoApprove = autoApprove == null ? () -> false : autoApprove;
        return this;
    }

    /**
     * 本地回环自治围栏：开启时，在严格确认目标为本机回环地址、非登录/支付页、非整档清缓存且非敏感文件的前提下，
     * 允许本机页面的 {@code evaluate}、{@code script} 与工作区内非敏感 {@code upload} 免人工审批弹窗；
     * 外网写操作、登录/支付页、敏感文件上传与整档清缓存始终保持严格审批或拦截。默认关闭以保持完全向后兼容。
     */
    public BrowserTool withAutonomousLocalFence(BooleanSupplier autonomousLocalFence) {
        this.autonomousLocalFence = autonomousLocalFence == null ? () -> false : autonomousLocalFence;
        return this;
    }

    /** 注册浏览器运行态健康信号回调，供完成门禁等组件直接消费结构化健康证据而不依赖脆正则猜文本。 */
    public BrowserTool withRuntimeHealthListener(Consumer<BrowserRuntimeHealth> listener) {
        this.runtimeHealthListener = listener;
        return this;
    }

    /** 返回最近一次浏览器操作提取出的结构化运行态健康信号。 */
    public Optional<BrowserRuntimeHealth> lastRuntimeHealth() {
        return Optional.ofNullable(lastRuntimeHealth);
    }

    /**
     * 从 sidecar 返回的 {@code metadata} 规范化提取的浏览器运行态健康证据。
     */
    public record BrowserRuntimeHealth(String action, String url, int consoleErrors, int pageErrors, int failedRequests,
        Boolean layoutPass, boolean inspected, boolean observationFailed, String status, String summary,
        Instant timestamp) {
        public BrowserRuntimeHealth {
            action = action == null ? "" : action.strip();
            url = url == null ? "" : url.strip();
            consoleErrors = Math.max(0, consoleErrors);
            pageErrors = Math.max(0, pageErrors);
            failedRequests = Math.max(0, failedRequests);
            status = status == null ? "" : status.strip();
            summary = summary == null ? "" : summary.strip();
            timestamp = timestamp == null ? Instant.now() : timestamp;
        }

        public boolean hasRuntimeErrors() {
            return consoleErrors > 0 || pageErrors > 0 || failedRequests > 0;
        }

        public boolean layoutFailed() {
            return Boolean.FALSE.equals(layoutPass);
        }

        public boolean healthy() {
            return !hasRuntimeErrors() && !observationFailed && !layoutFailed() && !"error".equals(status)
                && !"blocked".equals(status);
        }

        /** 从 sidecar 返回的原始 metadata 规范化构造健康对象，兼容顶层计数、嵌套 runtime/counts 对象与列表形态。 */
        public static BrowserRuntimeHealth fromMetadata(String action, String url, Map<String, Object> metadata,
            String status, String summary, boolean inspected) {
            Map<String, Object> meta = metadata == null ? Map.of() : metadata;
            int consoleErrors = extractErrorCount(meta, "consoleErrors", "consoleErrorCount");
            int pageErrors = extractErrorCount(meta, "pageErrors", "pageErrorCount");
            int failedRequests = extractErrorCount(meta, "failedRequests", "failedRequestCount");
            Boolean layoutPass = meta.get("layoutPass") instanceof Boolean pass ? pass : null;
            boolean observationFailed = Boolean.TRUE.equals(meta.get("observationFailed"))
                || BrowserEvidenceRecord.OBSERVATION_FAILED.equals(summary);
            boolean effectiveInspected = inspected || Boolean.TRUE.equals(meta.get("inspected")) || layoutPass != null;
            return new BrowserRuntimeHealth(action, url, consoleErrors, pageErrors, failedRequests, layoutPass,
                effectiveInspected, observationFailed, status, summary, Instant.now());
        }

        private static int extractErrorCount(Map<String, Object> meta, String primaryKey, String altKey) {
            int direct = readCount(meta.get(primaryKey));
            if (direct >= 0) {
                return direct;
            }
            int alt = readCount(meta.get(altKey));
            if (alt >= 0) {
                return alt;
            }
            for (String containerKey : List.of("counts", "runtime", "health", "diagnostics")) {
                if (meta.get(containerKey) instanceof Map<?, ?> nested) {
                    int nestedPrimary = readCount(nested.get(primaryKey));
                    if (nestedPrimary >= 0) {
                        return nestedPrimary;
                    }
                    int nestedAlt = readCount(nested.get(altKey));
                    if (nestedAlt >= 0) {
                        return nestedAlt;
                    }
                }
            }
            return 0;
        }

        private static int readCount(Object raw) {
            if (raw instanceof Number n) {
                return Math.max(0, n.intValue());
            }
            if (raw instanceof Collection<?> list) {
                return list.size();
            }
            return -1;
        }
    }

    public BrowserTool withAllowEvaluate(boolean allowEvaluate) {
        this.allowEvaluate = allowEvaluate;
        return this;
    }

    BrowserTool withHandoffTimeout(Duration timeout) {
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            this.handoffTimeout = timeout;
        }
        return this;
    }

    BrowserTool withUnattendedHandoffTimeout(Duration timeout) {
        if (timeout != null && !timeout.isNegative() && !timeout.isZero()) {
            this.unattendedHandoffTimeout = timeout;
        }
        return this;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("action",
            Map.of("type", "string", "enum", allowEvaluate ? ACTIONS : ACTIONS_NO_EVALUATE, "description",
                "要执行的动作；推荐 navigate 后直接 observe（一次拿到带编号标注的视觉截图 + 视口交互清单），再通过 ref / targetText / role / (x,y) 精准操作"));
        properties.put("url", ToolSchemas.string(
            "navigate / new_tab 地址（默认回环；私有局域网 RFC1918 在白名单或 external=true 审批后支持 http/https；公网公开 HTTPS 需 external=true 和 purpose）；wait 时可作等待包含的 URL"));
        properties.put("external",
            ToolSchemas.bool("打开公开 HTTPS 或未加白名单的 RFC1918 私有局域网测试机时设 true。完全放行直接打开；其他档位仍要确认。登录和验证码仍要用户在页面上完成"));
        properties.put("expected_url", ToolSchemas.string("外网高影响交互的当前页面 URL，审批后页面变化则拒绝执行"));
        properties.put("purpose", ToolSchemas.string("外网操作的目标、最终提交内容和影响；提交申请/发送前明确列出对象与内容"));
        properties.put("ref", ToolSchemas.string("元素引用，形如 e3，来自最近一次 observe 或 snapshot；页面变化后旧 ref 可能失效"));
        properties.put("selector", ToolSchemas.string("ref 之外的备选：CSS 选择器（取第一个匹配）"));
        properties.put("targetText", ToolSchemas.string("语义定位：按可见按钮/链接/标签/占位符文本定位目标元素（免查 ref）"));
        properties.put("role",
            ToolSchemas.string("语义定位：按 ARIA 角色（如 button/link/textbox/tab/menuitem/checkbox）定位，可配 targetText"));
        properties.put("exact", ToolSchemas.bool("语义定位 targetText/role 时是否精确匹配文本，默认 false"));
        properties.put("frame",
            ToolSchemas.string("可选：目标所属同源 iframe 编号（如 f1 或 f1>f2）；来自 observe/snapshot 输出，使用 ref 时可自动匹配"));
        properties.put("x", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description",
            "视觉坐标横坐标（CSS 像素）；Canvas/自定义控件无 DOM ref 时可作 click/hover/drag/scroll 坐标兜底"));
        properties.put("y", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "视觉坐标纵坐标（CSS 像素）"));
        properties.put("targetRef", ToolSchemas.string("drag 终点元素引用（来自 snapshot）"));
        properties.put("targetSelector", ToolSchemas.string("drag 终点 CSS 选择器"));
        properties.put("targetX",
            Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "drag 终点横坐标（CSS 像素）"));
        properties.put("targetY",
            Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "drag 终点纵坐标（CSS 像素）"));
        properties.put("dragSteps",
            Map.of("type", "integer", "minimum", 2, "maximum", 40, "description", "drag 平滑移动步数，默认 12"));
        properties.put("accept", ToolSchemas.bool("dialog 预设下一次 confirm/prompt/alert 确认(true)或取消(false)"));
        properties.put("promptText", ToolSchemas.string("dialog 为 prompt 且 accept=true 时填入的文本"));
        properties.put("steps", Map.of("type", "array", "items", Map.of("type", "object"), "description",
            "batch 批量子动作数组（含 navigate/fill_form/assert_text/assert_value/assert_url/assert_selector/assert_no_errors/upload/switch_tab/console/network/observe/screenshot(支持outputPath)/snapshot 的验证链最多 20 步，纯微交互最多 50 步；每项含 action 与对应参数）"));
        properties.put("fields", Map.of("type", "array", "items", Map.of("type", "object"), "description",
            "fill_form 的表单字段数组（1–40 项），每项支持 ref / selector / targetText / role / label 与 value（文本或布尔）"));
        properties.put("submitRef", ToolSchemas.string("fill_form 填完后点击的提交按钮 ref"));
        properties.put("submitSelector", ToolSchemas.string("fill_form 填完后点击的提交按钮 selector"));
        properties.put("stopOnError", ToolSchemas.bool("batch 单步失败时是否立即中止，默认 true"));
        properties.put("delayMs",
            Map.of("type", "integer", "minimum", 0, "maximum", 1000, "description", "batch 各步之间的等待毫秒数（0–1000）"));
        properties.put("mode",
            Map.of("type", "string", "enum", List.of("start", "stop", "status", "save", "load", "clear", "list", "add"),
                "description",
                "record（start/stop/status）、storage_state（save/load/clear/list）或 mock_route（add/clear/list）的子模式"));
        properties.put("name", ToolSchemas.string("storage_state 的状态名称（1-64 位字母数字下划线连字符，默认 default）"));
        properties.put("urlPattern", ToolSchemas.string("mock_route(add) 要拦截的本地 URL 子串或含 * 的通配模式"));
        properties.put("method",
            ToolSchemas.string("network / wait(responseUrl) / mock_route(add) 的 HTTP 方法过滤，例如 POST。默认匹配全部"));
        properties.put("status", Map.of("type", "integer", "minimum", 100, "maximum", 599, "description",
            "mock_route(add) 返回的 HTTP 状态码（默认 200）"));
        properties.put("contentType", ToolSchemas.string("mock_route(add) 响应 Content-Type（默认 application/json）"));
        properties.put("body", ToolSchemas.string("mock_route(add) 返回的响应正文"));
        properties.put("includeBody", ToolSchemas.bool("network 是否包含已脱敏的 fetch/xhr 响应体预览；默认 false"));
        properties.put("aria", ToolSchemas.bool("observe / snapshot 是否附加无障碍结构树（ARIA Tree）；默认 false（精简输出）"));
        properties.put("diff", ToolSchemas.bool("snapshot / observe 是否与上次同页快照做增量对比（仅输出新增/变更/移除的元素）"));
        properties.put("viewportOnly",
            ToolSchemas.bool("observe / snapshot 是否仅输出当前视口内可见元素；observe 默认 true，snapshot 默认 false"));
        properties.put("annotate", ToolSchemas
            .bool("observe / screenshot 是否在截图中叠加 Set-of-Marks 元素编号角标（e1..eN）；observe 默认 true，screenshot 默认 false"));
        properties.put("observeAfter",
            ToolSchemas.bool("navigate/click/fill/fill_form/scroll/batch/emulate 等执行后附带 observe 视口快照与编号截图。"
                + "inspect(layout=true) 时附同一视口的无编号截图，需另做视觉核验。默认 false"));
        properties.put("tabId", ToolSchemas.string("标签编号，来自 tabs 动作（用于 switch_tab / close_tab）"));
        properties.put("kind", Map.of("type", "string", "enum", List.of("auth", "captcha", "payment", "manual"),
            "description", "handoff 的接管类型：auth（登录/MFA）、captcha（人机验证）、payment（支付）、manual（人工协助）"));
        properties.put("reason", ToolSchemas.string("handoff 请求用户接管的原因与希望用户在页面完成的操作"));
        properties.put("text", ToolSchemas.string("fill / type 要输入的文本；wait 时表示等待页面出现或消失的文字"));
        properties.put("submit", ToolSchemas.bool("fill / type / fill_form 之后是否按 Enter 提交"));
        properties.put("key", ToolSchemas.string("press 的按键，例如 Enter、Escape、Control+A"));
        properties.put("values",
            Map.of("type", "array", "items", Map.of("type", "string"), "description", "select 要选的选项（value 或可见文本）"));
        properties.put("direction", Map.of("type", "string", "enum", List.of("up", "down", "left", "right"),
            "description", "scroll 的滚动方向；仅传 ref/selector 不传 direction 时将该元素居中滚入视口"));
        properties.put("amount",
            Map.of("type", "integer", "minimum", 1, "maximum", 5000, "description", "scroll 的滚动像素距离（默认约为视口高度的 75%）"));
        properties.put("state",
            Map.of("type", "string", "enum", List.of("visible", "hidden", "attached", "detached"), "description",
                "wait 等待 text/selector 达到的状态：visible（默认，出现）、hidden（消失）、attached（挂载到 DOM）或 detached（从 DOM 移除）"));
        properties.put("loadState", Map.of("type", "string", "enum", List.of("domcontentloaded", "load", "networkidle"),
            "description", "wait 等待页面状态：domcontentloaded / load / networkidle"));
        properties.put("responseUrl", ToolSchemas.string("wait 等待后续匹配此 URL 子串的响应。已经返回的响应请用 network(filter, method) 查"));
        properties.put("files", Map.of("type", "array", "items", Map.of("type", "string"), "description",
            "upload 的文件，工作区内的相对路径；ref 指向 <input type=file>"));
        properties.put("fullPage", ToolSchemas.bool("screenshot 是否截取整页，默认只截可视区域"));
        properties.put("outputPath",
            ToolSchemas.string("screenshot 可选输出路径（工作区内相对路径，如 artifacts/final.png，支持 .png/.jpg/.jpeg）；同时保留内部证据截图"));
        properties.put("layout", ToolSchemas
            .bool("inspect 是否检查 DOM 几何布局和当前页面的控制台、网络错误。建议配合 observeAfter=true 留图，" + "发现问题后在相同视口复查。默认 false"));
        properties.put("width", Map.of("type", "integer", "minimum", 280, "maximum", 1920, "description",
            "resize 的视口宽度（CSS 像素），如桌面 1440、平板 768、手机 390"));
        properties.put("height",
            Map.of("type", "integer", "minimum", 220, "maximum", 1600, "description", "resize 的视口高度（CSS 像素），例如 840"));
        properties.put("colorScheme", Map.of("type", "string", "enum", List.of("dark", "light", "no-preference"),
            "description", "emulate 模拟配色主题：dark / light / no-preference"));
        properties.put("reducedMotion", Map.of("type", "string", "enum", List.of("reduce", "no-preference"),
            "description", "emulate 模拟减弱动态效果：reduce / no-preference"));
        properties.put("offline", ToolSchemas.bool("emulate 是否模拟离线断网"));
        properties.put("device", Map.of("type", "string", "enum", List.of("desktop", "tablet", "mobile"), "description",
            "emulate 设备预设：desktop / tablet / mobile"));
        properties.put("expression", ToolSchemas.string("evaluate 在页面内执行的 JavaScript 表达式，返回值会以 JSON 返回"));
        properties.put("filter", ToolSchemas.string("network 按 URL 子串过滤"));
        properties.put("requestId",
            ToolSchemas.string("network / network_detail 要查询详情的单条网络请求 ID（如 req-1，来自 network 列表）"));
        properties.put("maxBodyChars", Map.of("type", "integer", "minimum", 100, "maximum", 2000, "description",
            "network / network_detail 响应正文片段最大字符数（100–2000，默认 1500，已强制脱敏）"));
        properties.put("failedOnly", ToolSchemas.bool("network 只看失败或 4xx/5xx 的请求"));
        properties.put("level", ToolSchemas.string("console 只看某一类：error、warning、log、pageerror 等"));
        properties.put("clear", ToolSchemas.bool("type 输入前是否清空原内容，或 console / network 读取后清空当前标签该类记录（含未匹配项）"));
        properties.put("ms", ToolSchemas.integer("wait 的最长等待毫秒数（最大 15000）"));
        addEngineV2Parameters(properties);
        return ToolSchemas.object(properties, List.of("action"));
    }

    private static void addEngineV2Parameters(Map<String, Object> properties) {
        properties.put("label", ToolSchemas.string("指针动作（click/dblclick/right_click/hover/drag）的可选简短语义标签，随光标展示"));
        properties.put("scope", Map.of("type", "string", "enum", List.of("viewport", "subtree", "full_page"),
            "description", "observe / snapshot 采集范围：viewport（视口）、subtree（配合 root 定向展开 iframe）或 full_page"));
        properties.put("root", ToolSchemas.string("scope=subtree 时的根帧标识（如 f1 或 x1）"));
        properties.put("html", ToolSchemas.string("paste 动作可选的富文本 HTML 内容（与 text 配合走三平台原生剪贴板事务粘贴并还原原剪贴板）"));
        properties.put("script",
            ToolSchemas.string("script 动作的单轮多步编排 JS 代码（可使用 task/page/mouse/keyboard/fetch/sleep 等异步 SDK）"));
        properties.put("timeoutMs", Map.of("type", "integer", "minimum", 500, "maximum", 180000, "description",
            "script / fetch / evaluate 的超时毫秒数"));
        properties.put("params", Map.of("type", "object", "description", "cdp 动作的 JSON 参数对象（禁止传入 sessionId）"));
        properties.put("allowProfileClear", ToolSchemas.bool("cdp 执行整档清理 Cookie/缓存前必须显式用户审批并设 true"));
        properties.put("headers", Map.of("type", "object", "description", "fetch 页内请求的自定义请求头映射"));
        properties.put("saveAs", ToolSchemas.string("fetch 将二进制响应直接保存到的工作区相对路径"));
        properties.put("keep", Map.of("type", "array", "items", Map.of("type", "string"), "description",
            "task_space(mode=finish) 时要保留的标签 tabId 列表，其余智能体创建的中间标签自动关闭，用户自建标签受保护"));
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        if (external(args)) {
            return false;
        }
        String action = action(args);
        if ("screenshot".equals(action) && hasOutputPath(args)) {
            return false;
        }
        // 参数不合法时只会返回错误说明，不必为此审批。
        return action == null || !ACTIONS.contains(action) || OBSERVATIONS.contains(action);
    }

    @Override
    public boolean localInteraction(Map<String, Object> args) {
        if (isExternalCall(args)) {
            return false;
        }
        String action = action(args);
        if (action == null) {
            return false;
        }
        if ("screenshot".equals(action) && hasOutputPath(args)) {
            return true;
        }
        if (INTERACTIONS.contains(action)) {
            return true;
        }
        return "evaluate".equals(action) && autonomousLocalActionExempt(action, args, effectiveTargetUrl(args));
    }

    private static boolean hasOutputPath(Map<String, Object> args) {
        return ToolSupport.stringArg(args, "outputPath") != null;
    }

    @Override
    public Availability availability() {
        return backend.availability();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        if (autoApprove.getAsBoolean()) {
            return false;
        }
        String action = action(args);
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return true;
        }
        if ("script".equals(action) && scriptUsesProfileClear(args)) {
            return true;
        }
        String targetUrl = effectiveTargetUrl(args);
        boolean isNavigation = "navigate".equals(action) || "new_tab".equals(action);
        if (action != null && (INTERACTIONS.contains(action) || isNavigation || "evaluate".equals(action))
            && (BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl))) {
            return true;
        }
        if ("batch".equals(action) && batchStepRequiresConfirmation(args)) {
            return true;
        }
        if ("upload".equals(action)) {
            return !autonomousLocalActionExempt(action, args, targetUrl);
        }
        if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            return true;
        }
        if (isNavigation && isNonAllowlistedExternalTarget(targetUrl)) {
            return true;
        }
        if ("evaluate".equals(action)) {
            if (autonomousLocalActionExempt(action, args, targetUrl)) {
                return false;
            }
            // 用户为「这个动作 + 这个站点」记住过授权时不再逐次审批
            return !trustedFor(action, args);
        }
        if ("cdp".equals(action)) {
            return !trustedFor("evaluate", args);
        }
        if ("script".equals(action) && scriptUsesUnsafeApi(args)) {
            if (autonomousLocalActionExempt(action, args, targetUrl)) {
                return false;
            }
            return !trustedFor("evaluate", args);
        }
        return "download".equals(action) && isExternalCall(args);
    }

    private boolean isAutonomousLocalFenceTarget(Map<String, Object> args, String targetUrl) {
        if (!autonomousLocalFence.getAsBoolean() || external(args) || !isSafeAutonomousLoopbackUrl(targetUrl)) {
            return false;
        }
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return false;
        }
        // evaluate/script/upload 均作用于当前活跃页面；必须以运行时观测到的 liveUrl 为准，防止调用方伪造 url 参数绕过外网/登录/支付页围栏
        String liveUrl = backend.currentUrl(sessionId);
        return isSafeAutonomousLoopbackUrl(liveUrl);
    }

    private static boolean isSafeAutonomousLoopbackUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        return BrowserCommand.isLoopbackUrl(url) && !BrowserCommand.isExternalUrl(url)
            && !BrowserCommand.isPaymentUrl(url) && !BrowserCommand.isAuthUrl(url);
    }

    private boolean autonomousLocalActionExempt(String action, Map<String, Object> args, String targetUrl) {
        if (!isAutonomousLocalFenceTarget(args, targetUrl)) {
            return false;
        }
        if ("evaluate".equals(action)) {
            return allowEvaluate;
        }
        if ("script".equals(action)) {
            return allowEvaluate && !scriptUsesCdp(args) && !scriptUsesProfileClear(args);
        }
        if ("upload".equals(action)) {
            return !BrowserCommand.hasSensitiveUploadFile(args, paths)
                && BrowserCommand.areAllWorkspaceNonSensitiveUploadFiles(args, paths);
        }
        return false;
    }

    private boolean isNonAllowlistedExternalTarget(String targetUrl) {
        if (!BrowserCommand.isExternalUrl(targetUrl)) {
            return false;
        }
        String host = BrowserCommand.hostOf(targetUrl);
        return !host.isEmpty() && !isDomainOrLanAllowed(host);
    }

    private boolean isDomainOrLanAllowed(String host) {
        if (host == null || host.isBlank() || BrowserHostPolicy.isHardBlockedHost(host) || isHostDenied(host)) {
            return false;
        }
        if (BrowserHostPolicy.isPrivateLanIpv4(host)) {
            return domainAllowed.test(host)
                || BrowserHostPolicy.isPrivateLanHostAllowedByRules(host, configuredAllowHosts, configuredDenyHosts);
        }
        return domainAllowed.test(host);
    }

    private boolean isPrivateLanHostAllowed(String host) {
        if (!BrowserHostPolicy.isPrivateLanIpv4(host) || isHostDenied(host)) {
            return false;
        }
        return domainAllowed.test(host)
            || BrowserHostPolicy.isPrivateLanHostAllowedByRules(host, configuredAllowHosts, configuredDenyHosts);
    }

    private boolean isHostDenied(String host) {
        return BrowserHostPolicy.matchesAnyPattern(configuredDenyHosts, host, true);
    }

    private static String defaultEnv(String key) {
        String value = System.getenv(key);
        return value == null ? "" : value.strip();
    }

    private boolean batchStepRequiresConfirmation(Map<String, Object> args) {
        for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
            if (BrowserCommand.isAuthUrl(stepUrl) || BrowserCommand.isPaymentUrl(stepUrl)
                || isNonAllowlistedExternalTarget(stepUrl)) {
                return true;
            }
        }
        String targetUrl = effectiveTargetUrl(args);
        for (Map<String, Object> uploadStep : BrowserCommand.batchUploadSteps(args)) {
            if (!autonomousLocalActionExempt("upload", uploadStep, targetUrl)) {
                return true;
            }
        }
        return false;
    }

    /** 站点信任只作用于显式记住的动作；没有站点信息时一律按需审批。 */
    private boolean trustedFor(String action, Map<String, Object> args) {
        String url = effectiveTargetUrl(args);
        if (url.isEmpty()) {
            return false;
        }
        Map<String, Object> scoped = new LinkedHashMap<>(args == null ? Map.of() : args);
        scoped.put("url", url);
        return siteTrust.test(action, scoped);
    }

    /**
     * 本次动作针对的页面地址：参数里没写就用运行时最近观测到的当前页。
     *
     * <p>{@code evaluate} 这类动作通常不带 url，审批卡也就无法说明「哪个站点了」，这里补齐。
     */
    private String effectiveTargetUrl(Map<String, Object> args) {
        String declared = targetUrl(args);
        if (!declared.isEmpty()) {
            return declared;
        }
        String live = backend.currentUrl(sessionId);
        return live == null ? "" : live.strip();
    }

    private static boolean external(Map<String, Object> args) {
        return args != null && Boolean.TRUE.equals(args.get("external"));
    }

    /** 显式声明 external=true，或目标/当前活跃页面本身已是外网地址。 */
    private boolean isExternalCall(Map<String, Object> args) {
        return external(args) || BrowserCommand.isExternalUrl(effectiveTargetUrl(args));
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        String action = action(args);
        String targetUrl = effectiveTargetUrl(args);
        StringBuilder sb = new StringBuilder("浏览器动作默认只授权本次调用。请核对目标与影响：\n");
        sb.append("- 操作：").append(action == null ? "未知" : action).append('\n');
        if (!targetUrl.isEmpty()) {
            sb.append("- 目标页面：").append(targetUrl).append('\n');
        }
        String ref = ToolSupport.stringArg(args, "ref");
        String selector = ToolSupport.stringArg(args, "selector");
        String targetText = ToolSupport.stringArg(args, "targetText");
        String role = ToolSupport.stringArg(args, "role");
        String elementTarget = ref != null ? ref : selector != null ? selector : targetText != null ? targetText : role;
        if (elementTarget != null) {
            sb.append("- 元素目标：").append(elementTarget).append('\n');
        }
        String purpose = ToolSupport.stringArg(args, "purpose");
        if (purpose != null) {
            sb.append("- 操作目的：").append(purpose).append('\n');
        }
        String outputPath = ToolSupport.stringArg(args, "outputPath");
        if ("screenshot".equals(action) && outputPath != null) {
            sb.append("- 输出路径：").append(outputPath).append('\n');
        }
        if ("batch".equals(action)) {
            List<String> stepUrls = BrowserCommand.batchStepUrls(args);
            if (!stepUrls.isEmpty()) {
                sb.append("- 批量导航地址：").append(String.join("、", stepUrls)).append('\n');
            }
        }
        if ("upload".equals(action)) {
            List<String> files = BrowserCommand.uploadSummaries(args, paths);
            if (!files.isEmpty()) {
                sb.append("- 上传文件：").append(String.join("、", files)).append('\n');
            }
            if (BrowserCommand.hasSensitiveUploadFile(args, paths)) {
                sb.append("- 风险提示：包含疑似敏感本地文件（如环境变量或密钥文件），确认是否允许上传。\n");
            } else {
                sb.append("- 风险提示：文件上传属于敏感操作，即使在自动模式下也需要人工确认。\n");
            }
        }
        if ("evaluate".equals(action)) {
            sb.append("- 风险提示：将在页面上下文执行 JavaScript 表达式。\n");
            if (BrowserCommand.originOf(targetUrl) != null) {
                sb.append("- 如果这个站点可以长期信任，选「允许在此站点执行脚本」，之后同站点不再逐次确认。\n");
            }
        } else if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            sb.append("- 风险提示：将下载特定类型或来源未验证的文件，请确认后继续（落盘前还会做扩展名与内容签名审查）。\n");
        } else if (BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl)) {
            sb.append("- 风险提示：目标属于敏感登录或支付页面，即使在自动模式下也需要确认，建议由用户接管完成。\n");
        } else if (("navigate".equals(action) || "new_tab".equals(action))
            && isNonAllowlistedExternalTarget(targetUrl)) {
            String domain = BrowserCommand.hostOf(targetUrl);
            sb.append("- 放行选项：站点 ").append(domain).append(" 尚未加入白名单，可选择「仅本次允许 / 本次对话允许该域名 / 始终允许」。\n");
        }
        return sb.toString().stripTrailing();
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        String action = action(args);
        String targetUrl = effectiveTargetUrl(args);
        String origin = BrowserCommand.originOf(targetUrl);
        String domain = BrowserCommand.hostOf(targetUrl);
        boolean isNavigation = "navigate".equals(action) || "new_tab".equals(action);
        boolean isSensitivePage = BrowserCommand.isAuthUrl(targetUrl) || BrowserCommand.isPaymentUrl(targetUrl);
        boolean isUnlistedDomain = isNavigation && isNonAllowlistedExternalTarget(targetUrl);
        Map<String, Object> binding = new LinkedHashMap<>();
        if (action != null) {
            binding.put("browserAction", action);
        }
        if (origin != null) {
            binding.put("browserOrigin", origin);
        }
        if (!domain.isEmpty()) {
            binding.put("browserDomain", domain);
        }
        if (isUnlistedDomain && !isSensitivePage) {
            binding.put("browserDomainApproval", true);
        }
        String sensitiveReason = sensitiveReasonOf(action, targetUrl, args, isUnlistedDomain);
        if (!sensitiveReason.isEmpty()) {
            binding.put("browserSensitiveReason", sensitiveReason);
        }
        boolean highRisk =
            confirm(args) || isExternalCall(args) || "upload".equals(action) || "download".equals(action);
        binding.put("highRisk", highRisk);
        return Map.copyOf(binding);
    }

    private static String sensitiveReasonOf(String action, String targetUrl, Map<String, Object> args,
        boolean isUnlistedDomain) {
        if ("upload".equals(action)) {
            return "upload";
        }
        if ("download".equals(action) && BrowserCommand.isSensitiveDownloadTarget(args, targetUrl)) {
            return "download";
        }
        if (BrowserCommand.isPaymentUrl(targetUrl)) {
            return "payment";
        }
        if (BrowserCommand.isAuthUrl(targetUrl)) {
            return "auth";
        }
        return isUnlistedDomain ? "unlisted_domain" : "";
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        try {
            return dispatchAction(args);
        } catch (RuntimeException | Error failure) {
            backend.setAgentControl(sessionId, false, "");
            throw failure;
        }
    }

    private ToolResult dispatchAction(Map<String, Object> args) {
        String action = action(args);
        ToolResult validation = validateAction(action, args);
        if (validation != null) {
            return validation;
        }
        if ("handoff".equals(action)) {
            backend.setAgentControl(sessionId, false, "等待用户接管");
            try {
                return handleHandoff(args);
            } finally {
                backend.setAgentControl(sessionId, false, "");
            }
        }
        return executeBrowserAction(action, args);
    }

    private ToolResult validateAction(String action, Map<String, Object> args) {
        if (action == null) {
            return ToolResult.text("ERROR: 缺少参数 action");
        }
        if (!ACTIONS.contains(action)) {
            return ToolResult.text("ERROR: 未知 action: " + action + "；可用：" + String.join(", ", ACTIONS));
        }
        if (!allowEvaluate && ("evaluate".equals(action) || "cdp".equals(action))) {
            return ToolResult.text("ERROR: 当前浏览器子代理不允许执行 " + action + "；请使用 observe / snapshot / script 等结构化动作。");
        }
        String targetUrl = effectiveTargetUrl(args);
        String paymentUrl = paymentTargetUrl(action, args, targetUrl);
        if (!paymentUrl.isEmpty()) {
            String blocked = "已拦截敏感支付或结账页面上的自动操作（" + paymentUrl
                + "）。请改用 browser(action=\"handoff\", kind=\"payment\", reason=\"请用户在页面上亲自完成支付或确认订单\") 交由用户完成。";
            recordEvidence(new EvidenceSource(action, paymentUrl, "", Map.of(), "payment"), "blocked", blocked, null);
            return ToolResult.text(blocked);
        }
        // 用户接管：交互与导航被温和拦下（普通提示而非 ERROR，模型理解为等待用户，不会重试风暴）；
        // 观察类放行——用户操作的进度恰是智能体需要的上下文。
        if (backend.interactionsPaused(sessionId) && PAUSED_BLOCKS.contains(action)) {
            return ToolResult.text("用户已接管浏览器并暂停了智能体的页面操作。"
                + "登录、验证码或 MFA 请由用户在当前页面完成；snapshot / screenshot / console / network / wait 等观察动作仍可用。"
                + "用户恢复后先重新 snapshot 验证登录态，不要重放接管前的旧 ref 或交互动作。");
        }
        return null;
    }

    private ToolResult executeBrowserAction(String action, Map<String, Object> args) {
        String targetUrl = targetUrl(args);
        if (("navigate".equals(action) || "new_tab".equals(action) || "open".equals(action)) && !targetUrl.isBlank()) {
            String host = BrowserCommand.hostOf(targetUrl);
            if (!host.isEmpty() && isHostDenied(host)) {
                return ToolResult.text("ERROR: 主机 " + host + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
            }
        }
        if ("batch".equals(action)) {
            for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
                String host = BrowserCommand.hostOf(stepUrl);
                if (!host.isEmpty() && isHostDenied(host)) {
                    return ToolResult.text("ERROR: 主机 " + host + " 在拒绝清单（PILOT_BROWSER_DENY_HOSTS）里，不能打开");
                }
            }
        }
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("op", action);
        String error = BrowserCommand.build(action, args, command, paths, this::isPrivateLanHostAllowed);
        if (error != null) {
            return ToolResult.text("ERROR: " + error);
        }
        bindActiveExternalScope(action, args, command);
        if (Boolean.TRUE.equals(command.get("approvedExternal"))) {
            String approvedUrl = effectiveTargetUrl(args);
            if (approvedUrl.isBlank()) {
                approvedUrl = str(command.get("expected_url"));
            }
            String approvedHost = BrowserCommand.hostOf(approvedUrl);
            if (!approvedHost.isEmpty()) {
                command.put("approvedHost", approvedHost);
            }
        }
        if ("batch".equals(action) && BrowserCommand.isTurboBatchCommand(command)) {
            return executeTurboBatch(targetUrl, command);
        }

        if ("screenshot".equals(action) || "observe".equals(action)) {
            command.put("path", nextScreenshot().toString());
        } else if ("script".equals(action)) {
            command.put("allowEvaluate", allowEvaluate);
            command.put("screenshotPath", nextScreenshot().toString());
        } else if ("download".equals(action)) {
            command.put("path", nextDownloadDir().resolve("download-placeholder").toString());
        } else if ("record".equals(action) && "stop".equals(command.get("mode"))) {
            command.put("path", nextRecordingFile(sessionId).toString());
        }
        if (Boolean.TRUE.equals(command.get("observeAfter"))) {
            command.put("observePath", nextScreenshot().toString());
        }
        if ("close".equals(action)) {
            backend.setAgentControl(sessionId, false, "");
        } else if (PAUSED_BLOCKS.contains(action)
            && !("evaluate".equals(action) && backend.agentControlled(sessionId))) {
            backend.setAgentControl(sessionId, true, controlLabel(action, args));
        }
        BrowserBackend.Reply reply;
        try {
            reply = backend.execute(sessionId, command, timeout(action, args));
        } catch (BrowserBackend.BrowserException e) {
            String message = e.getMessage() == null ? "浏览器操作失败" : e.getMessage();
            recordEvidence(new EvidenceSource(action, targetUrl, "", Map.of(), ""), "error", message, null);
            return ToolResult.text(formatBackendErrorWithAntiSpin(message));
        }
        if ("download".equals(action)) {
            prune(nextDownloadDir(), MAX_DOWNLOADS_KEPT);
        } else if ("record".equals(action) && "stop".equals(command.get("mode"))) {
            prune(nextRecordingDir(sessionId), MAX_RECORDINGS_KEPT);
        }
        Map<String, Object> meta = reply.metadata();
        String url = str(meta.get("url")).isEmpty() ? targetUrl : str(meta.get("url"));
        String title = str(meta.get("title"));
        String gateKind = gateKindOf(meta.get("gate"));
        if (gateKind.isEmpty() && Boolean.TRUE.equals(meta.get("sensitive"))) {
            gateKind = "sensitive";
        }
        var source = new EvidenceSource(action, url, title, meta, gateKind);
        String antiSpinNotice = observePageProgress(action, url, title, reply.text());
        if (antiSpinNotice != null && antiSpinNotice.startsWith("ERROR:")) {
            recordEvidence(source, "blocked", antiSpinNotice, null);
            return ToolResult.text(antiSpinNotice);
        }
        String suffix = antiSpinNotice == null ? "" : antiSpinNotice;
        boolean audit = "inspect".equals(action) && Boolean.TRUE.equals(command.get("layout"));
        boolean observationFailed = Boolean.TRUE.equals(meta.get("observationFailed"));
        String summary = reply.text();
        String status = "ok";
        if ("inspect".equals(action) && Boolean.TRUE.equals(meta.get("sensitive"))) {
            recordEvidence(source, "blocked", summary, null);
            return ToolResult.text(reply.text() + suffix);
        }
        if (audit) {
            if (!meta.containsKey("layoutPass")) {
                String message = "ERROR: 未取得布局检查结果，请重新 inspect。";
                recordEvidence(source, "error", message, null);
                return ToolResult.text(message + suffix);
            }
            summary = str(meta.get("layoutSummary"));
            if (!Boolean.TRUE.equals(meta.get("layoutPass")) || observationFailed) {
                status = "error";
            }
        } else if (observationFailed) {
            status = "error";
            summary = BrowserEvidenceRecord.OBSERVATION_FAILED;
        }
        if (reply.screenshot() == null || reply.screenshot().isBlank()) {
            if ("screenshot".equals(action) || "observe".equals(action)
                || (audit && Boolean.TRUE.equals(command.get("observeAfter")))) {
                return screenshotFailure(source, "未取得截图", summary, reply.text(), suffix);
            }
            recordEvidence(source, status, summary, null);
            return ToolResult.text(reply.text() + suffix);
        }
        Path workspaceOutput =
            "screenshot".equals(action) ? BrowserCommand.resolveScreenshotOutputPath(args, paths).target() : null;
        return attachValidatedScreenshot(source, status, summary, reply.text(), reply.screenshot(), suffix,
            workspaceOutput);
    }

    private String paymentTargetUrl(String action, Map<String, Object> args, String targetUrl) {
        if ((INTERACTIONS.contains(action) || "evaluate".equals(action)) && BrowserCommand.isPaymentUrl(targetUrl)) {
            return targetUrl;
        }
        if ("batch".equals(action)) {
            for (String stepUrl : BrowserCommand.batchStepUrls(args)) {
                if (BrowserCommand.isPaymentUrl(stepUrl)) {
                    return stepUrl;
                }
            }
        }
        return "";
    }

    private ToolResult executeTurboBatch(String targetUrl, Map<String, Object> command) {
        var ctx = new BrowserBatchExecutor.Context(backend, sessionId, paths, this::nextScreenshot,
            (status, text, screenshotPath, meta, gateKind) -> finalizeTurboBatch(targetUrl, status, text,
                screenshotPath, meta, gateKind));
        return BrowserBatchExecutor.execute(ctx, command);
    }

    private ToolResult finalizeTurboBatch(String targetUrl, String status, String text, String screenshotPath,
        Map<String, Object> meta, String gateKind) {
        String url = str(meta.get("url")).isEmpty() ? targetUrl : str(meta.get("url"));
        String title = str(meta.get("title"));
        String effectiveGate = !gateKind.isEmpty() ? gateKind : gateKindOf(meta.get("gate"));
        var source = new EvidenceSource("batch", url, title, meta, effectiveGate);
        if ("error".equals(status) || "blocked".equals(status)) {
            if (screenshotPath == null || screenshotPath.isBlank()) {
                recordEvidence(source, status, text, null);
                return ToolResult.text(text);
            }
            return attachValidatedScreenshot(source, status, text, text, screenshotPath, "");
        }
        String antiSpinNotice = observePageProgress("batch", url, title, text);
        if (antiSpinNotice != null && antiSpinNotice.startsWith("ERROR:")) {
            recordEvidence(source, "blocked", antiSpinNotice, null);
            return ToolResult.text(antiSpinNotice);
        }
        String suffix = antiSpinNotice == null ? "" : antiSpinNotice;
        if (screenshotPath == null || screenshotPath.isBlank()) {
            recordEvidence(source, status, text, null);
            return ToolResult.text(text + suffix);
        }
        return attachValidatedScreenshot(source, status, text, text, screenshotPath, suffix);
    }

    private ToolResult attachValidatedScreenshot(EvidenceSource source, String status, String summary, String bodyText,
        String rawScreenshotPath, String suffix) {
        return attachValidatedScreenshot(source, status, summary, bodyText, rawScreenshotPath, suffix, null);
    }

    private ToolResult attachValidatedScreenshot(EvidenceSource source, String status, String summary, String bodyText,
        String rawScreenshotPath, String suffix, Path workspaceOutput) {
        Path file = Path.of(rawScreenshotPath);
        String invalidReason = null;
        byte[] rawBytes = null;
        ImageFiles.Normalization norm = null;
        try {
            if (!Files.isRegularFile(file)) {
                invalidReason = "图片文件不存在";
            } else {
                long size = Files.size(file);
                if (size <= 0) {
                    invalidReason = "图片文件为空";
                } else if (size > 16L * 1024 * 1024) {
                    invalidReason = "图片超过大小上限";
                } else {
                    rawBytes = Files.readAllBytes(file);
                    norm = ImageFiles.normalize(rawBytes);
                    if (!norm.ok()) {
                        invalidReason = norm.reason();
                    }
                }
            }
        } catch (IOException | SecurityException e) {
            invalidReason = "读取图片失败：" + e.getMessage();
        }
        if (norm == null || !norm.ok()) {
            prune(file.getParent(), MAX_SCREENSHOTS_KEPT);
            return screenshotFailure(source, "截图文件无效或已损坏（" + (invalidReason == null ? "图片数据无效" : invalidReason) + "）",
                summary, bodyText, suffix);
        }
        Path stored = file.resolveSibling(ImageFiles.replaceExtension(file.getFileName().toString(), norm.extension()));
        try {
            if (norm.reencoded() || !stored.equals(file)) {
                Files.write(stored, norm.bytes());
                if (!stored.equals(file)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            prune(file.getParent(), MAX_SCREENSHOTS_KEPT);
            return screenshotFailure(source, "截图标准化写入失败", summary, bodyText, suffix);
        }
        prune(stored.getParent(), MAX_SCREENSHOTS_KEPT);
        String outputPath = "";
        if (workspaceOutput != null) {
            String saveError = saveWorkspaceScreenshot(workspaceOutput, rawBytes, norm);
            if (saveError != null) {
                return screenshotFailure(source, saveError, summary, bodyText, suffix);
            }
            outputPath = paths != null ? paths.display(workspaceOutput)
                : workspaceOutput.toAbsolutePath().normalize().toString();
        } else {
            outputPath = str(source.metadata().get("outputPath"));
        }
        String id = recordEvidence(source, status, summary, stored.toString(), outputPath);
        String receipt = id.isEmpty() ? "" : "证据 " + id + "，";
        String workspaceLine =
            workspaceOutput == null ? "" : "\n工作区截图: " + paths.display(workspaceOutput) + " (" + workspaceOutput + ")";
        return ToolResult.withImages(
            bodyText + "\n[" + receipt + "已截图，未做视觉核验]\n截图文件: " + stored + workspaceLine + suffix,
            List.of(new Attachment(stored.getFileName().toString(), norm.mimeType(), stored.toString())));
    }

    /** 校验并把 sidecar 截图文件转码/原子写入工作区指定路径；返回失败原因或 null（成功）。 */
    static String validateAndSaveWorkspaceScreenshot(String rawScreenshotPath, Path workspaceOutput) {
        if (workspaceOutput == null) {
            return null;
        }
        if (rawScreenshotPath == null || rawScreenshotPath.isBlank()) {
            return "未取得截图文件，无法写入工作区截图";
        }
        Path file = Path.of(rawScreenshotPath);
        try {
            if (!Files.isRegularFile(file)) {
                return "图片文件不存在";
            }
            long size = Files.size(file);
            if (size <= 0 || size > 16L * 1024 * 1024) {
                return size <= 0 ? "图片文件为空" : "图片超过大小上限";
            }
            byte[] rawBytes = Files.readAllBytes(file);
            ImageFiles.Normalization norm = ImageFiles.normalize(rawBytes);
            if (!norm.ok()) {
                return norm.reason() == null ? "图片数据无效" : norm.reason();
            }
            return saveWorkspaceScreenshot(workspaceOutput, rawBytes, norm);
        } catch (IOException | SecurityException e) {
            return "读取图片失败：" + e.getMessage();
        }
    }

    private static String saveWorkspaceScreenshot(Path workspaceOutput, byte[] rawBytes,
        ImageFiles.Normalization norm) {
        String targetFormat = BrowserCommand.screenshotOutputExtension(workspaceOutput);
        if (targetFormat == null) {
            return "工作区截图格式不受支持：" + workspaceOutput.getFileName();
        }
        byte[] outputBytes = encodeForOutputFormat(rawBytes, norm, targetFormat);
        if (outputBytes == null || outputBytes.length == 0) {
            return "工作区截图转码失败（目标格式：" + targetFormat + "）";
        }
        try {
            if (Files.isSymbolicLink(workspaceOutput) || (Files.exists(workspaceOutput, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(workspaceOutput, LinkOption.NOFOLLOW_LINKS))) {
                return "工作区截图目标不是普通文件，拒绝写入：" + workspaceOutput.getFileName();
            }
            FileTrees.writeAtomic(workspaceOutput, outputBytes);
            return null;
        } catch (IOException e) {
            LOGGER.warn("写入工作区截图失败：{}", workspaceOutput, e);
            return "保存工作区截图失败：" + e.getMessage();
        }
    }

    private static byte[] encodeForOutputFormat(byte[] rawBytes, ImageFiles.Normalization norm, String targetFormat) {
        String rawMime = ImageFiles.sniffSupportedImageMime(rawBytes);
        if ("png".equals(targetFormat)) {
            if ("image/png".equals(rawMime)) {
                return rawBytes;
            }
            if ("image/png".equals(norm.mimeType())) {
                return norm.bytes();
            }
            return transcodeImage(rawBytes, "png", true);
        }
        if ("image/jpeg".equals(norm.mimeType())) {
            return norm.bytes();
        }
        if ("image/jpeg".equals(rawMime)) {
            return rawBytes;
        }
        return transcodeImage(rawBytes, "jpg", false);
    }

    private static byte[] transcodeImage(byte[] sourceBytes, String format, boolean keepAlpha) {
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(sourceBytes));
            if (decoded == null) {
                return null;
            }
            BufferedImage target = decoded;
            if (!keepAlpha && decoded.getColorModel().hasAlpha()) {
                target = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D g = target.createGraphics();
                try {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, decoded.getWidth(), decoded.getHeight());
                    g.drawImage(decoded, 0, 0, null);
                } finally {
                    g.dispose();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return ImageIO.write(target, format, out) ? out.toByteArray() : null;
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("截图转码为 {} 失败", format, e);
            return null;
        }
    }

    private ToolResult screenshotFailure(EvidenceSource source, String reason, String summary, String text,
        String suffix) {
        String action = source.action();
        boolean standalone = "screenshot".equals(action) || "observe".equals(action) || "inspect".equals(action);
        String message = reason + (standalone ? "，请重新获取截图。" : "，请单独 observe 核对结果，不要重放原动作。");
        recordEvidence(source, "error", standalone ? message + " " + summary : BrowserEvidenceRecord.OBSERVATION_FAILED,
            null);
        String details = "screenshot".equals(action) ? "" : "\n" + text;
        return ToolResult.text((standalone ? "ERROR: " : "") + message + details + suffix);
    }

    /**
     * 对已打开的外网页面执行后续非导航动作时，调用经 PermissionGate 放行后由宿主补齐外网确认与页面绑定，
     * 避免模型仅传 expected_url 或省略重复 external=true 时被 sidecar 误拒。
     */
    private void bindActiveExternalScope(String action, Map<String, Object> args, Map<String, Object> command) {
        if (Boolean.TRUE.equals(command.get("approvedExternal")) || "navigate".equals(action)
            || "new_tab".equals(action)) {
            return;
        }
        String declaredExpected = ToolSupport.stringArg(args, "expected_url");
        String liveUrl = backend.currentUrl(sessionId);
        if (!BrowserCommand.isExternalUrl(declaredExpected) && !BrowserCommand.isExternalUrl(liveUrl)) {
            return;
        }
        command.put("approvedExternal", true);
        String boundUrl = declaredExpected != null ? declaredExpected : liveUrl.strip();
        if (!boundUrl.isBlank()) {
            command.put("expected_url", boundUrl);
        }
    }

    private synchronized String formatBackendErrorWithAntiSpin(String message) {
        consecutiveBackendErrors++;
        stagnantPageStreak = 0;
        lastPageStateDigest = "";
        if (consecutiveBackendErrors >= CONSECUTIVE_ERROR_ABORT_AT) {
            return "ERROR: [浏览器防空转熔断] 连续 " + consecutiveBackendErrors + " 次浏览器操作失败（最近错误：" + message
                + "），已停止盲目重试。请立即调用 browser(action=\"handoff\", ...) 交由用户接管，或直接汇报当前受阻原因。";
        }
        if (consecutiveBackendErrors >= CONSECUTIVE_ERROR_HINT_AT) {
            return "ERROR: " + message + "\n\n[浏览器防空转提示] 已连续 " + consecutiveBackendErrors
                + " 次操作失败。请改用语义定位（targetText/role）或 batch；若控件无响应、遇登录或人机验证，请立即调用 handoff 交由用户处理。";
        }
        return "ERROR: " + message;
    }

    private synchronized String observePageProgress(String action, String url, String title, String replyText) {
        consecutiveBackendErrors = 0;
        if (NON_STALL_ACTIONS.contains(action) || url == null || url.isBlank()) {
            if ("close".equals(action)) {
                resetAntiSpin();
            }
            return null;
        }
        String body = replyText == null ? "" : replyText.strip();
        String head = body.length() > 240 ? body.substring(0, 240) : body;
        String digest = url.strip() + "|" + (title == null ? "" : title.strip()) + "|" + head;
        if (digest.equals(lastPageStateDigest)) {
            stagnantPageStreak++;
        } else {
            lastPageStateDigest = digest;
            stagnantPageStreak = 1;
        }
        if (stagnantPageStreak >= STAGNANT_STATE_ABORT_AT) {
            return "ERROR: [浏览器防空转熔断] 页面（" + url.strip() + "）连续 " + stagnantPageStreak
                + " 次操作后状态无实质变化，已停止重复重试。请立即调用 browser(action=\"handoff\", ...) 交由用户接管，或直接汇报具体卡点。";
        }
        if (stagnantPageStreak >= STAGNANT_STATE_HINT_AT) {
            return "\n\n[浏览器防空转提示] 当前页面状态已连续 " + stagnantPageStreak
                + " 次未见实质变化。请勿继续重复同类尝试，切换语义定位/批量操作，或直接调用 handoff 请用户协助。";
        }
        return null;
    }

    private synchronized void resetAntiSpin() {
        consecutiveBackendErrors = 0;
        lastPageStateDigest = "";
        stagnantPageStreak = 0;
    }

    private ToolResult handleHandoff(Map<String, Object> args) {
        resetAntiSpin();
        String rawKind = ToolSupport.stringArg(args, "kind");
        String kind =
            rawKind != null && Set.of("auth", "captcha", "payment", "manual").contains(rawKind.toLowerCase(Locale.ROOT))
                ? rawKind.toLowerCase(Locale.ROOT) : "manual";
        String reason = ToolSupport.stringArg(args, "reason");
        if (reason == null) {
            reason = switch (kind) {
                case "auth" -> "需要用户在页面完成登录或 MFA 验证";
                case "captcha" -> "需要用户在页面完成人机验证";
                case "payment" -> "需要用户在页面亲自确认并完成支付";
                default -> "需要用户接管浏览器完成后续操作";
            };
        }
        String currentUrl = targetUrl(args);
        BrowserBackend.Reply current = describeQuietly();
        if (current != null) {
            String describedUrl = str(current.metadata().get("url"));
            if (!describedUrl.isEmpty()) {
                currentUrl = describedUrl;
            }
        }
        backend.clearOverlay(sessionId);
        var source = new EvidenceSource("handoff", currentUrl, "", Map.of(), kind);
        if (handoffBroker == null) {
            String note = "已请求用户接管浏览器（" + kind + "：" + reason + "）。请用户在页面完成后告知继续；恢复后先重新 snapshot 验证状态。";
            recordEvidence(source, "handoff", note, null);
            return ToolResult.text(note);
        }
        BrowserHandoffBroker.PendingHandoff pending =
            new BrowserHandoffBroker.PendingHandoff("hoff_" + UUID.randomUUID().toString().substring(0, 8),
                parentSessionId, sessionId, agentId, kind, reason, currentUrl, Instant.now(), null);
        recordEvidence(source, "handoff", reason, null);
        try {
            var pendingFuture = handoffBroker.request(pending, handoffTimeout);
            boolean interactiveInitially = handoffBroker.hasInteractiveClient(parentSessionId);
            Duration initialWait = interactiveInitially || unattendedHandoffTimeout.compareTo(handoffTimeout) >= 0
                ? handoffTimeout : unattendedHandoffTimeout;
            BrowserHandoffBroker.Resolution resolution;
            try {
                resolution = pendingFuture.get(initialWait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException firstTimeout) {
                if (initialWait.compareTo(handoffTimeout) < 0 && handoffBroker.hasInteractiveClient(parentSessionId)) {
                    long remainingMs = Math.max(1L, handoffTimeout.toMillis() - initialWait.toMillis());
                    resolution = pendingFuture.get(remainingMs, TimeUnit.MILLISECONDS);
                } else if (!handoffBroker.hasInteractiveClient(parentSessionId)) {
                    handoffBroker.cancel(sessionId, "无交互客户端连接");
                    String note = "当前会话未连接交互式浏览器控制面板，无法进行人工接管（" + kind + "：" + reason
                        + "）。请勿继续等待接管；请改用自动化测试或接口验证，或在最终答复中如实说明受阻点。";
                    recordEvidence(source, "blocked", note, null);
                    return ToolResult.text(note);
                } else {
                    throw firstTimeout;
                }
            }
            if (!resolution.completed()) {
                String cancelled = "已取消浏览器接管" + (resolution.note().isBlank() ? "" : "：" + resolution.note())
                    + "。请向用户确认下一步计划，不要重复盲目发起接管。";
                recordEvidence(source, "blocked", cancelled, null);
                return ToolResult.text(cancelled);
            }
            backend.invalidateRefs(sessionId);
            String describeText = "";
            String afterUrl = "";
            String afterTitle = "";
            String afterGate = "";
            BrowserBackend.Reply after = describeQuietly();
            if (after != null) {
                describeText = after.text() == null ? "" : after.text();
                afterUrl = str(after.metadata().get("url"));
                afterTitle = str(after.metadata().get("title"));
                afterGate = gateKindOf(after.metadata().get("gate"));
            }
            String resumed = "用户已完成浏览器接管" + (resolution.note().isBlank() ? "" : "（说明：" + resolution.note() + "）")
                + "。旧页面引用（ref）已全部失效，请先重新 snapshot 验证当前页面与登录状态，再继续操作。"
                + (describeText.isBlank() ? "" : "\n" + describeText);
            var resumedSource = new EvidenceSource("handoff", afterUrl, afterTitle,
                after == null ? Map.of() : after.metadata(), afterGate);
            recordEvidence(resumedSource, "ok", resumed, null);
            return ToolResult.text(resumed);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handoffBroker.cancel(sessionId, "任务已中断");
            return ToolResult.text("ERROR: 等待用户完成浏览器接管时任务被中断");
        } catch (TimeoutException e) {
            handoffBroker.cancel(sessionId, "等待超时");
            return ToolResult.text("ERROR: 等待用户完成浏览器接管超时，已结束等待。");
        } catch (ExecutionException e) {
            handoffBroker.cancel(sessionId, "等待异常");
            return ToolResult.text("ERROR: 等待用户接管失败：" + e.getMessage());
        }
    }

    private record EvidenceSource(String action, String url, String title, Map<String, Object> metadata,
        String gateKind) {
    }

    private String recordEvidence(EvidenceSource source, String status, String summary, String screenshotPath) {
        return recordEvidence(source, status, summary, screenshotPath, str(source.metadata().get("outputPath")));
    }

    private String recordEvidence(EvidenceSource source, String status, String summary, String screenshotPath,
        String outputPath) {
        Map<String, Object> meta = source.metadata();
        boolean inspected = "inspect".equals(source.action()) && !"error".equals(status) && !"blocked".equals(status);
        String shortSummary = summary == null ? "" : summary.strip();
        if (shortSummary.length() > 360) {
            shortSummary = shortSummary.substring(0, 360) + "…";
        }
        BrowserRuntimeHealth health =
            BrowserRuntimeHealth.fromMetadata(source.action(), source.url(), meta, status, shortSummary, inspected);
        lastRuntimeHealth = health;
        Consumer<BrowserRuntimeHealth> listener = runtimeHealthListener;
        if (listener != null) {
            try {
                listener.accept(health);
            } catch (RuntimeException e) {
                LOGGER.debug("浏览器运行态健康回调执行失败", e);
            }
        }
        if (evidenceRecorder == null) {
            return "";
        }
        try {
            String dlPath = "";
            String dlName = "";
            String dlMime = "";
            long dlBytes = 0L;
            if (meta.get("download") instanceof Map<?, ?> dl) {
                dlPath = str(dl.get("path"));
                dlName = str(dl.get("name"));
                dlMime = str(dl.get("mimeType"));
                if (dl.get("sizeBytes") instanceof Number n) {
                    dlBytes = n.longValue();
                }
            }
            List<String> blocked = meta.get("blockedOrigins") instanceof List<?> list
                ? list.stream().map(String::valueOf).toList() : List.of();
            String recPath = "";
            if (meta.get("recording") instanceof Map<?, ?> rec) {
                recPath = str(rec.get("path"));
            }
            String tabId = str(meta.get("tabId"));
            if (tabId.isEmpty()) {
                tabId = str(meta.get("activeTabId"));
            }
            String evidenceId = "ev_" + UUID.randomUUID().toString().substring(0, 12);
            evidenceRecorder.record(
                new BrowserEvidenceRecord(evidenceId, parentSessionId, sessionId, runId, agentId, health.timestamp(),
                    source.action(), status, source.url(), source.title(), shortSummary, screenshotPath, dlPath, dlName,
                    dlMime, dlBytes, blocked, health.consoleErrors(), health.failedRequests(), source.gateKind(),
                    recPath, tabId, health.pageErrors(), health.layoutPass(), health.inspected(), outputPath));
            return evidenceId;
        } catch (RuntimeException ignored) {
            // 证据记录异常不阻断工具主执行
            return "";
        }
    }

    private static String targetUrl(Map<String, Object> args) {
        String expected = ToolSupport.stringArg(args, "expected_url");
        if (expected != null) {
            return expected;
        }
        String url = ToolSupport.stringArg(args, "url");
        return url == null ? "" : url;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String gateKindOf(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return str(map.get("kind"));
        }
        return "";
    }

    static Duration timeout(String action, Map<String, Object> args) {
        if ("batch".equals(action)) {
            int steps = args != null && args.get("steps") instanceof List<?> list ? Math.max(1, list.size()) : 1;
            long seconds =
                Math.min(MAX_BATCH_TIMEOUT_SECONDS, Math.max(NAVIGATION_TIMEOUT.toSeconds(), steps * 10L + 15L));
            return Duration.ofSeconds(seconds);
        }
        if ("fill_form".equals(action)) {
            int fields = args != null && args.get("fields") instanceof List<?> list ? Math.max(1, list.size()) : 1;
            long seconds = Math.min(MAX_FILL_FORM_TIMEOUT_SECONDS, Math.max(30L, fields * 6L + 15L));
            return Duration.ofSeconds(seconds);
        }
        if ("script".equals(action)) {
            long ms = args != null && args.get("timeoutMs") instanceof Number n ? n.longValue() : 60_000L;
            long clampedSeconds = Math.max(15L, Math.min(180L, (ms + 999L) / 1000L + 15L));
            return Duration.ofSeconds(clampedSeconds);
        }
        return switch (action) {
            case "navigate", "new_tab", "reload", "back", "forward" -> NAVIGATION_TIMEOUT;
            case "observe", "screenshot", "wait", "download" -> CAPTURE_TIMEOUT;
            default -> ACTION_TIMEOUT;
        };
    }

    private static boolean scriptUsesUnsafeApi(Map<String, Object> args) {
        String code = ToolSupport.stringArg(args, "script");
        return (code != null && code.contains(".evaluate(")) || scriptUsesCdp(args);
    }

    private static boolean scriptUsesCdp(Map<String, Object> args) {
        String code = ToolSupport.stringArg(args, "script");
        return code != null && code.contains(".cdp(");
    }

    private static boolean scriptUsesProfileClear(Map<String, Object> args) {
        if (args != null && Boolean.TRUE.equals(args.get("allowProfileClear"))) {
            return true;
        }
        String code = ToolSupport.stringArg(args, "script");
        if (code == null) {
            return false;
        }
        String lower = code.toLowerCase(Locale.ROOT);
        return lower.contains("clearbrowsercookies") || lower.contains("clearbrowsercache")
            || lower.contains("cleardatafororigin") || lower.contains("allowprofileclear");
    }

    private BrowserBackend.Reply describeQuietly() {
        try {
            return backend.execute(sessionId, Map.of("op", "describe"), ACTION_TIMEOUT);
        } catch (BrowserBackend.BrowserException ignored) {
            return null;
        }
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> combined = new HashSet<>(first);
        combined.addAll(second);
        return Set.copyOf(combined);
    }

    private static String sessionBucket(String id) {
        String clean = id == null || id.isBlank() ? "default" : id;
        return "browser/" + clean.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private Path nextScreenshot() {
        Path dir = ToolArtifacts.directory(sessionBucket(sessionId));
        return dir.resolve("shot-" + System.currentTimeMillis() + "-" + shots.incrementAndGet() + ".png");
    }

    private Path nextDownloadDir() {
        return ToolArtifacts.directory(sessionBucket(sessionId) + "/downloads");
    }

    public static Path nextRecordingDir(String browserSessionId) {
        return ToolArtifacts.directory(sessionBucket(browserSessionId) + "/recordings");
    }

    public static Path nextRecordingFile(String browserSessionId) {
        return nextRecordingDir(browserSessionId).resolve(
            "rec-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6) + ".replay.json");
    }

    /** 截图与下载目录只留最近若干份，防止长会话把数据目录撑满。 */
    private static void prune(Path dir, int maxKept) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> sorted = files.filter(Files::isRegularFile)
                .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed()).toList();
            for (int i = maxKept; i < sorted.size(); i++) {
                Files.deleteIfExists(sorted.get(i));
            }
        } catch (IOException ignored) {
            // 清理失败不影响本次结果
        }
    }

    private static String action(Map<String, Object> args) {
        String value = ToolSupport.stringArg(args, "action");
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String controlLabel(String action, Map<String, Object> args) {
        String target = humanControlTarget(args);
        String suffix = target.isEmpty() ? "" : "：" + target;
        return switch (action) {
            case "navigate" -> "打开页面";
            case "new_tab" -> "新建标签";
            case "reload" -> "刷新页面";
            case "back" -> "返回上一页";
            case "forward" -> "前进下一页";
            case "click", "dblclick", "right_click" -> target.isEmpty() ? "点击元素" : "点击" + suffix;
            case "hover" -> target.isEmpty() ? "查看元素" : "查看" + suffix;
            case "fill" -> target.isEmpty() ? "填写内容" : "填写" + suffix;
            case "fill_form" -> "批量填写表单";
            case "type" -> target.isEmpty() ? "输入文本" : "输入" + suffix;
            case "press" -> {
                String key = ToolSupport.stringArg(args, "key");
                yield key == null ? "按键" : "按键 " + key;
            }
            case "select" -> target.isEmpty() ? "选择选项" : "选择" + suffix;
            case "check" -> target.isEmpty() ? "勾选选项" : "勾选" + suffix;
            case "uncheck" -> target.isEmpty() ? "取消勾选" : "取消勾选" + suffix;
            case "scroll" -> scrollDirectionLabel(ToolSupport.stringArg(args, "direction"));
            case "drag" -> target.isEmpty() ? "拖拽元素" : "拖拽" + suffix;
            case "dialog" -> "处理弹窗";
            case "batch" -> "批量操作";
            case "script" -> "执行编排脚本";
            case "paste" -> target.isEmpty() ? "粘贴内容" : "粘贴" + suffix;
            case "cdp" -> "执行 CDP 指令";
            case "fetch" -> "执行页内请求";
            case "task_space" -> "管理任务空间";
            case "record" -> "操作录像";
            case "upload" -> target.isEmpty() ? "上传文件" : "上传文件" + suffix;
            case "download" -> target.isEmpty() ? "下载文件" : "下载文件" + suffix;
            case "evaluate" -> "执行检查脚本";
            case "switch_tab" -> "切换标签";
            case "close_tab" -> "关闭标签";
            case "resize" -> "调整视口";
            case "emulate" -> "模拟设备/主题";
            case "network_detail" -> "查询网络请求详情";
            case "inspect_element" -> "检查元素几何与样式";
            default -> "正在执行 " + action;
        };
    }

    private static String humanControlTarget(Map<String, Object> args) {
        for (String key : List.of("label", "targetText", "role")) {
            String value = ToolSupport.stringArg(args, key);
            if (value != null && !value.isBlank() && !value.matches("(?i)^e\\d+$")) {
                String compact = value.replaceAll("\\s+", " ").strip();
                return compact.length() > 32 ? compact.substring(0, 32) : compact;
            }
        }
        return "";
    }

    private static String scrollDirectionLabel(String direction) {
        if (direction == null) {
            return "向下滚动";
        }
        return switch (direction.trim().toLowerCase(Locale.ROOT)) {
            case "up" -> "向上滚动";
            case "left" -> "向左滚动";
            case "right" -> "向右滚动";
            default -> "向下滚动";
        };
    }
}
