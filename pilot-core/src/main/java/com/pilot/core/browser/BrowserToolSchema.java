package com.pilot.core.browser;

import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 模型能调用哪些浏览器操作、每次能等多久，以及面板上给用户看的操作提示。
 */
final class BrowserToolSchema {

    static final Set<String> OBSERVATIONS = Set.of("navigate", "new_tab", "handoff", "reload", "back", "forward",
            "observe", "snapshot", "screenshot", "console", "network", "network_detail", "wait", "close", "text",
            "links", "tabs", "inspect", "inspect_element", "resize", "record");
    static final Set<String> INTERACTIONS = Set.of("click", "dblclick", "right_click", "hover", "fill", "fill_form",
            "type", "press", "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "batch", "script",
            "upload", "download", "switch_tab", "close_tab", "storage_state", "mock_route", "emulate", "fetch",
            "task_space", "cdp");
    /**
     * 用户接管（paused）时拦截的动作：交互类与会打断用户的导航/新标签/关闭/脚本；观察类与 handoff 放行
     */
    static final Set<String> PAUSED_BLOCKS =
            union(INTERACTIONS, Set.of("navigate", "new_tab", "reload", "back", "forward", "close", "evaluate",
                    "resize"));
    static final List<String> ACTIONS = List.of("navigate", "new_tab", "handoff", "reload", "back", "forward",
            "observe", "snapshot", "click", "dblclick", "right_click", "hover", "fill", "fill_form", "type", "press",
            "paste", "select", "check", "uncheck", "scroll", "drag", "dialog", "batch", "script", "upload", "download",
            "screenshot", "record", "console", "network", "network_detail", "storage_state", "mock_route", "fetch",
            "cdp", "task_space", "text", "links", "tabs", "switch_tab", "close_tab", "wait", "evaluate", "close",
            "inspect", "inspect_element", "resize", "emulate");
    static final List<String> ACTIONS_NO_EVALUATE =
            ACTIONS.stream().filter(action -> !"evaluate".equals(action) && !"cdp".equals(action)).toList();

    static final Duration NAVIGATION_TIMEOUT = Duration.ofSeconds(45); // 打开、刷新、后退、前进等待页面加载
    static final Duration CAPTURE_TIMEOUT = Duration.ofSeconds(30); // 截图、下载和显式等待
    static final Duration ACTION_TIMEOUT = Duration.ofSeconds(25); // 其余点击、输入等普通操作

    private static final long MAX_BATCH_TIMEOUT_SECONDS = 300L; // 批量操作最大总超时上限
    private static final long MAX_FILL_FORM_TIMEOUT_SECONDS = 120L; // 多字段表单填写最大超时上限

    private BrowserToolSchema() {
    }

    // 所有动作共用一份参数表。这里只统一要求 action，具体还缺什么由对应动作检查
    static Map<String, Object> parameters(boolean allowEvaluate) {
        // 禁用了脚本求值，就别再把 evaluate 和 cdp 列给模型选
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("action", Map.of("type", "string", "enum", allowEvaluate ? ACTIONS : ACTIONS_NO_EVALUATE,
                "description",
                "要执行的动作；推荐 navigate 后直接 observe（一次拿到带编号标注的视觉截图 + 视口交互清单），再通过 ref / targetText / role / (x,y) 精准操作"));
        properties.put("url", ToolSchemas.string(
                "navigate / new_tab 地址（默认回环；私有局域网 RFC1918 在白名单或 external=true 审批后支持 http/https；公网公开 HTTPS 需 external=true 和 purpose）；wait 时可作等待包含的 URL"));
        properties.put("external", ToolSchemas.bool(
                "打开公开 HTTPS 或未加白名单的 RFC1918 私有局域网测试机时设 true。完全放行直接打开；其他档位仍要确认。登录和验证码仍要用户在页面上完成"));
        properties.put("expected_url", ToolSchemas.string("外网高影响交互的当前页面 URL，审批后页面变化则拒绝执行"));
        properties.put("purpose", ToolSchemas.string("外网操作的目标、最终提交内容和影响；提交申请/发送前明确列出对象与内容"));

        // 先看能不能按页面元素定位，画布一类没有元素编号的控件还可以传坐标
        properties.put("ref", ToolSchemas.string("元素引用，形如 e3，来自最近一次 observe 或 snapshot；页面变化后旧 ref 可能失效"));
        properties.put("selector", ToolSchemas.string("ref 之外的备选：CSS 选择器（取第一个匹配）"));
        properties.put("targetText", ToolSchemas.string("语义定位：按可见按钮/链接/标签/占位符文本定位目标元素（免查 ref）"));
        properties.put("role", ToolSchemas.string("语义定位：按 ARIA 角色（如 button/link/textbox/tab/menuitem/checkbox）定位，可配 targetText"));
        properties.put("exact", ToolSchemas.bool("语义定位 targetText/role 时是否精确匹配文本，默认 false"));
        properties.put("frame", ToolSchemas.string("可选：目标所属同源 iframe 编号（如 f1 或 f1>f2）；来自 observe/snapshot 输出，使用 ref 时可自动匹配"));
        properties.put("x", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description",
                "视觉坐标横坐标（CSS 像素）；Canvas/自定义控件无 DOM ref 时可作 click/hover/drag/scroll 坐标兜底"));
        properties.put("y", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "视觉坐标纵坐标（CSS 像素）"));
        properties.put("targetRef", ToolSchemas.string("drag 终点元素引用（来自 snapshot）"));
        properties.put("targetSelector", ToolSchemas.string("drag 终点 CSS 选择器"));
        properties.put("targetX", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "drag 终点横坐标（CSS 像素）"));
        properties.put("targetY", Map.of("type", "integer", "minimum", 0, "maximum", 4096, "description", "drag 终点纵坐标（CSS 像素）"));
        properties.put("dragSteps", Map.of("type", "integer", "minimum", 2, "maximum", 40, "description", "drag 平滑移动步数，默认 12"));
        properties.put("accept", ToolSchemas.bool("dialog 预设下一次 confirm/prompt/alert 确认(true)或取消(false)"));
        properties.put("promptText", ToolSchemas.string("dialog 为 prompt 且 accept=true 时填入的文本"));

        // steps 是一串操作，fields 是一次表单里要填的多项内容
        properties.put("steps", Map.of("type", "array", "items", Map.of("type", "object"), "description",
                "batch 批量子动作数组（含 navigate/fill_form/assert_text/assert_value/assert_url/assert_selector/assert_no_errors/upload/switch_tab/console/network/observe/screenshot(支持outputPath)/snapshot 的验证链最多 20 步，纯微交互最多 50 步；每项含 action 与对应参数）"));
        properties.put("fields", Map.of("type", "array", "items", Map.of("type", "object"), "description",
                "fill_form 的表单字段数组（1–40 项），每项支持 ref / selector / targetText / role / label 与 value（文本或布尔）"));
        properties.put("submitRef", ToolSchemas.string("fill_form 填完后点击的提交按钮 ref"));
        properties.put("submitSelector", ToolSchemas.string("fill_form 填完后点击的提交按钮 selector"));
        properties.put("stopOnError", ToolSchemas.bool("batch 单步失败时是否立即中止，默认 true"));
        properties.put("delayMs", Map.of("type", "integer", "minimum", 0, "maximum", 1000, "description", "batch 各步之间的等待毫秒数（0–1000）"));

        // 录像、登录状态和模拟网络响应都用 mode，具体支持哪些值要看 action
        properties.put("mode", Map.of("type", "string",
                "enum", List.of("start", "stop", "status", "save", "load", "clear", "list", "add"),
                "description", "record（start/stop/status）、storage_state（save/load/clear/list）或 mock_route（add/clear/list）的子模式"));
        properties.put("name", ToolSchemas.string("storage_state 的状态名称（1-64 位字母数字下划线连字符，默认 default）"));
        properties.put("urlPattern", ToolSchemas.string("mock_route(add) 要拦截的本地 URL 子串或含 * 的通配模式"));
        properties.put("method", ToolSchemas.string("network / wait(responseUrl) / mock_route(add) 的 HTTP 方法过滤，例如 POST。默认匹配全部"));
        properties.put("status", Map.of("type", "integer", "minimum", 100, "maximum", 599, "description", "mock_route(add) 返回的 HTTP 状态码（默认 200）"));
        properties.put("contentType", ToolSchemas.string("mock_route(add) 响应 Content-Type（默认 application/json）"));
        properties.put("body", ToolSchemas.string("mock_route(add) 返回的响应正文"));
        properties.put("includeBody", ToolSchemas.bool("network 是否包含已脱敏的 fetch/xhr 响应体预览；默认 false"));

        // 这些开关决定看多大范围、要不要标号，以及动作完成后要不要再看一遍页面
        properties.put("aria", ToolSchemas.bool("observe / snapshot 是否附加无障碍结构树（ARIA Tree）；默认 false（精简输出）"));
        properties.put("diff", ToolSchemas.bool("snapshot / observe 是否与上次同页快照做增量对比（仅输出新增/变更/移除的元素）"));
        properties.put("viewportOnly", ToolSchemas.bool("observe / snapshot 是否仅输出当前视口内可见元素；observe 默认 true，snapshot 默认 false"));
        properties.put("annotate", ToolSchemas.bool("observe / screenshot 是否在截图中叠加 Set-of-Marks 元素编号角标（e1..eN）；observe 默认 true，screenshot 默认 false"));
        properties.put("observeAfter", ToolSchemas.bool("navigate/click/fill/fill_form/scroll/batch/emulate 等执行后附带 observe 视口快照与编号截图。"
                + "inspect(layout=true) 时附同一视口的无编号截图，需另做视觉核验。默认 false"));
        properties.put("tabId", ToolSchemas.string("标签编号，来自 tabs 动作（用于 switch_tab / close_tab）"));
        properties.put("kind", Map.of("type", "string", "enum", List.of("auth", "captcha", "payment", "manual"),
                "description", "handoff 的接管类型：auth（登录/MFA）、captcha（人机验证）、payment（支付）、manual（人工协助）"));
        properties.put("reason", ToolSchemas.string("handoff 请求用户接管的原因与希望用户在页面完成的操作"));

        // text 在输入时是要填的值，在 wait 里则是要等到的页面内容
        properties.put("text", ToolSchemas.string("fill / type 要输入的文本；wait 时表示等待页面出现或消失的文字"));
        properties.put("submit", ToolSchemas.bool("fill / type / fill_form 之后是否按 Enter 提交"));
        properties.put("key", ToolSchemas.string("press 的按键，例如 Enter、Escape、Control+A"));
        properties.put("values", Map.of("type", "array", "items", Map.of("type", "string"), "description", "select 要选的选项（value 或可见文本）"));
        properties.put("direction", Map.of("type", "string", "enum", List.of("up", "down", "left", "right"),
                "description", "scroll 的滚动方向；仅传 ref/selector 不传 direction 时将该元素居中滚入视口"));
        properties.put("amount", Map.of("type", "integer", "minimum", 1, "maximum", 5000, "description", "scroll 的滚动像素距离（默认约为视口高度的 75%）"));
        properties.put("state", Map.of("type", "string", "enum", List.of("visible", "hidden", "attached", "detached"),
                "description", "wait 等待 text/selector 达到的状态：visible（默认，出现）、hidden（消失）、attached（挂载到 DOM）或 detached（从 DOM 移除）"));
        properties.put("loadState", Map.of("type", "string", "enum", List.of("domcontentloaded", "load", "networkidle"),
                "description", "wait 等待页面状态：domcontentloaded / load / networkidle"));
        properties.put("responseUrl", ToolSchemas.string("wait 等待后续匹配此 URL 子串的响应。已经返回的响应请用 network(filter, method) 查"));
        properties.put("files", Map.of("type", "array", "items", Map.of("type", "string"), "description",
                "upload 的文件，工作区内的相对路径；ref 指向 <input type=file>"));

        // 要对比不同设备下的布局，先设好视口，再用同一尺寸检查、截图
        properties.put("fullPage", ToolSchemas.bool("screenshot 是否截取整页，默认只截可视区域"));
        properties.put("outputPath", ToolSchemas.string("screenshot 可选输出路径（工作区内相对路径，如 artifacts/final.png，支持 .png/.jpg/.jpeg）；同时保留内部证据截图"));
        properties.put("layout", ToolSchemas.bool("inspect 是否检查 DOM 几何布局和当前页面的控制台、网络错误。建议配合 observeAfter=true 留图，发现问题后在相同视口复查。默认 false"));
        properties.put("width", Map.of("type", "integer", "minimum", 280, "maximum", 1920, "description", "resize 的视口宽度（CSS 像素），如桌面 1440、平板 768、手机 390"));
        properties.put("height", Map.of("type", "integer", "minimum", 220, "maximum", 1600, "description", "resize 的视口高度（CSS 像素），例如 840"));
        properties.put("colorScheme", Map.of("type", "string", "enum", List.of("dark", "light", "no-preference"),
                "description", "emulate 模拟配色主题：dark / light / no-preference"));
        properties.put("reducedMotion", Map.of("type", "string", "enum", List.of("reduce", "no-preference"),
                "description", "emulate 模拟减弱动态效果：reduce / no-preference"));
        properties.put("offline", ToolSchemas.bool("emulate 是否模拟离线断网"));
        properties.put("device", Map.of("type", "string", "enum", List.of("desktop", "tablet", "mobile"),
                "description", "emulate 设备预设：desktop / tablet / mobile"));
        properties.put("expression", ToolSchemas.string("evaluate 在页面内执行的 JavaScript 表达式，返回值会以 JSON 返回"));

        // 查已经发生的请求走 network，要追某一条的详情再带上 requestId
        properties.put("filter", ToolSchemas.string("network 按 URL 子串过滤"));
        properties.put("requestId", ToolSchemas.string("network / network_detail 要查询详情的单条网络请求 ID（如 req-1，来自 network 列表）"));
        properties.put("maxBodyChars", Map.of("type", "integer", "minimum", 100, "maximum", 2000, "description",
                "network / network_detail 响应正文片段最大字符数（100–2000，默认 1500，已强制脱敏）"));
        properties.put("failedOnly", ToolSchemas.bool("network 只看失败或 4xx/5xx 的请求"));
        properties.put("level", ToolSchemas.string("console 只看某一类：error、warning、log、pageerror 等"));
        properties.put("clear", ToolSchemas.bool("type 输入前是否清空原内容，或 console / network 读取后清空当前标签该类记录（含未匹配项）"));
        properties.put("ms", ToolSchemas.integer("wait 的最长等待毫秒数（最大 15000）"));
        addEngineV2Parameters(properties);
        return ToolSchemas.object(properties, List.of("action"));
    }

    // 这是 Java 端等浏览器回消息的时间，一次调用里可能要做很多步
    static Duration timeout(String action, Map<String, Object> args) {
        // 按操作数或字段数多留些时间，同时给整次调用设个上限
        if ("batch".equals(action)) {
            int steps = args != null && args.get("steps") instanceof List<?> list ? Math.max(1, list.size()) : 1;
            long seconds = Math.min(MAX_BATCH_TIMEOUT_SECONDS,
                    Math.max(NAVIGATION_TIMEOUT.toSeconds(), steps * 10L + 15L));
            return Duration.ofSeconds(seconds);
        }
        if ("fill_form".equals(action)) {
            int fields = args != null && args.get("fields") instanceof List<?> list ? Math.max(1, list.size()) : 1;
            long seconds = Math.min(MAX_FILL_FORM_TIMEOUT_SECONDS, Math.max(30L, fields * 6L + 15L));
            return Duration.ofSeconds(seconds);
        }
        if ("script".equals(action)) {
            // 脚本本身用毫秒计时，换算时向上取整，再给浏览器留出回传结果的时间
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

    static String action(Map<String, Object> args) {
        String value = ToolSupport.stringArg(args, "action");
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    // 核对操作对象时，优先用审批时约定的页面地址
    static String targetUrl(Map<String, Object> args) {
        String expected = ToolSupport.stringArg(args, "expected_url");
        if (expected != null) {
            return expected;
        }
        String url = ToolSupport.stringArg(args, "url");
        return url == null ? "" : url;
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    static String gateKindOf(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            return str(map.get("kind"));
        }
        return "";
    }

    static String controlLabel(String action, Map<String, Object> args) {
        // 面板可以显示“填写：手机号”，但不该把用户填进去的号码也展示出来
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

    private static void addEngineV2Parameters(Map<String, Object> properties) {
        properties.put("label", ToolSchemas.string("指针动作（click/dblclick/right_click/hover/drag）的可选简短语义标签，随光标展示"));
        properties.put("scope", Map.of("type", "string", "enum", List.of("viewport", "subtree", "full_page"),
                "description", "observe / snapshot 采集范围：viewport（视口）、subtree（配合 root 定向展开 iframe）或 full_page"));
        properties.put("root", ToolSchemas.string("scope=subtree 时的根帧标识（如 f1 或 x1）"));
        properties.put("html", ToolSchemas.string("paste 动作可选的富文本 HTML 内容（与 text 配合走三平台原生剪贴板事务粘贴并还原原剪贴板）"));
        properties.put("script", ToolSchemas.string("script 动作的单轮多步编排 JS 代码（可使用 task/page/mouse/keyboard/fetch/sleep 等异步 SDK）"));
        properties.put("timeoutMs", Map.of("type", "integer", "minimum", 500, "maximum", 180000, "description",
                "script / fetch / evaluate 的超时毫秒数"));

        // 允许传调试命令的参数，连接哪个浏览器会话仍由宿主决定
        properties.put("params", Map.of("type", "object", "description", "cdp 动作的 JSON 参数对象（禁止传入 sessionId）"));
        properties.put("allowProfileClear", ToolSchemas.bool("cdp 执行整档清理 Cookie/缓存前必须显式用户审批并设 true"));
        properties.put("headers", Map.of("type", "object", "description", "fetch 页内请求的自定义请求头映射"));
        properties.put("saveAs", ToolSchemas.string("fetch 将二进制响应直接保存到的工作区相对路径"));
        properties.put("keep", Map.of("type", "array", "items", Map.of("type", "string"), "description",
                "task_space(mode=finish) 时要保留的标签 tabId 列表，其余智能体创建的中间标签自动关闭，用户自建标签受保护"));
    }

    // e3 这类编号只有配着当时的快照才看得懂，提示里尽量用按钮文字或控件类型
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

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> combined = new HashSet<>(first);
        combined.addAll(second);
        return Set.copyOf(combined);
    }
}
