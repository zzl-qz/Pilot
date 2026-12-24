package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP Apps 只读 UI 资源载荷与协议安全约束
 * <p>
 * 负责 {@code initialize} 阶段的只读 UI 能力声明、{@code resources/read} URI 白名单协议校验、
 * 512 KiB 载荷体积上限、内容类型白名单与只读 CSP 纵深防御清洗。
 */
public record McpAppResource(String uri, String mimeType, String text, String csp, boolean readOnly) {

    public static final int MAX_PAYLOAD_BYTES = 512 * 1024; // 单资源最大文本字节数（512 KiB）
    public static final int MAX_URI_LENGTH = 2048; // 资源 URI 最大字符长度
    public static final String UI_EXTENSION_ID = "io.modelcontextprotocol/ui"; // MCP UI 扩展标识
    public static final Set<String> ALLOWED_MIME_TYPES = Set.of("text/html", "text/plain", "application/json"); // 允许的内容类型白名单
    public static final String READ_ONLY_CSP =
            "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none';"; // 严格只读 CSP 策略

    private static final Set<String> FORBIDDEN_SCHEMES =
            Set.of("javascript", "data", "vbscript", "file", "blob", "about", "ftp", "ws", "wss"); // 禁止的资源协议
    private static final Pattern META_TAG_RE = Pattern.compile("(?is)<meta\\b(?:[^>\"']++|\"[^\"]*+\"|'[^']*+')*+>"); // 占有量词匹配 meta 标签
    private static final Pattern HTTP_EQUIV_ATTR = Pattern.compile("(?i)\\bhttp-equiv\\b"); // 匹配 http-equiv 属性
    private static final Pattern BASE_TAG_RE = Pattern.compile("(?is)<base\\b(?:[^>\"']++|\"[^\"]*+\"|'[^']*+')*+>"); // 占有量词匹配 base 标签

    public McpAppResource {
        uri = uri == null ? "" : uri.strip();
        mimeType = normalizeMimeType(mimeType);
        text = text == null ? "" : text;
        csp = READ_ONLY_CSP;
        readOnly = true;
    }

    /**
     * 构造 MCP {@code initialize} 参数，声明只读 UI 扩展能力并兼容存量服务器
     */
    static Map<String, Object> initializeParams(String protocolVersion) {
        // 声明只读 UI 能力，只开放 html / plain / json 三种文本类型
        Map<String, Object> uiCapability = new LinkedHashMap<>();
        uiCapability.put("readOnly", true);
        uiCapability.put("mimeTypes", List.of("text/html", "text/plain", "application/json"));

        // 同时挂到 experimental 和 extensions 下面，兼容新老 MCP 服务器写法
        Map<String, Object> experimental = new LinkedHashMap<>();
        experimental.put("ui", uiCapability);
        experimental.put(UI_EXTENSION_ID, uiCapability);

        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put(UI_EXTENSION_ID, uiCapability);

        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("experimental", experimental);
        capabilities.put("extensions", extensions);

        // 组装标准 initialize 请求体
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("protocolVersion", protocolVersion);
        params.put("capabilities", capabilities);
        params.put("clientInfo", Map.of("name", "pilot", "version", "0.1"));
        return params;
    }

    /**
     * 校验只读 UI 资源 URI：拒绝控制字符、空白、超长与危险协议，只接受 {@code ui://} 或已声明资源 URI
     */
    public static String validateUri(String rawUri, Set<String> declaredUris) {
        // 第一关：判空、限长、拦空白和控制字符，防止畸形 URI 绕过协议校验
        String trimmed = Checks.isNotBlank(rawUri, () -> new McpException("MCP App 资源 URI 不能为空"));
        Checks.isTrue(trimmed.length() <= MAX_URI_LENGTH,
                () -> new McpException("MCP App 资源 URI 超过长度上限（" + MAX_URI_LENGTH + "）"));
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            Checks.isTrue(c > 0x20 && c != 0x7f, () -> new McpException("MCP App 资源 URI 包含非法空白或控制字符"));
        }

        // 第二关：解析 URI 并拦截 javascript/file/data 等危险协议
        URI parsed;
        try {
            parsed = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new McpException("MCP App 资源 URI 格式无效：" + e.getMessage());
        }
        String scheme = parsed.getScheme();
        Checks.isTrue(scheme != null && !scheme.isBlank(), () -> new McpException("MCP App 资源 URI 缺少协议前缀"));
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        Checks.isTrue(!FORBIDDEN_SCHEMES.contains(lowerScheme),
                () -> new McpException("MCP App 资源 URI 协议不受允许：" + lowerScheme));

        // 第三关：ui:// 资源要求路径非空且禁止 .. 穿越；其他协议必须提前在受信任工具里声明过
        if ("ui".equals(lowerScheme)) {
            boolean hasTarget = (parsed.getAuthority() != null && !parsed.getAuthority().isBlank())
                    || (parsed.getPath() != null && !parsed.getPath().isBlank() && !"/".equals(parsed.getPath()));
            Checks.isTrue(hasTarget, () -> new McpException("ui:// 资源 URI 缺少有效资源路径"));
            Checks.isTrue(!trimmed.contains(".."), () -> new McpException("ui:// 资源 URI 不能包含路径穿越段"));
            return trimmed;
        }
        boolean declared = declaredUris != null && declaredUris.contains(trimmed);
        Checks.isTrue(declared, () -> new McpException("MCP App 资源 URI 必须使用 ui:// 协议或位于受信任工具声明的资源清单中"));
        return trimmed;
    }

    /**
     * 解析并校验 {@code resources/read} 返回结果（禁止二进制、校验白名单 MIME 与 512 KiB 上限）
     */
    static McpAppResource parse(String requestedUri, JsonNode result) {
        // 先取出匹配的 contents 条目，只读视图明确拒收二进制 blob
        Checks.isTrue(result != null && result.isObject(), () -> new McpException("MCP resources/read 返回结构无效"));
        JsonNode contents = result.path("contents");
        Checks.isTrue(contents.isArray() && !contents.isEmpty(),
                () -> new McpException("MCP resources/read 未返回任何资源内容"));
        JsonNode entry = selectContentEntry(requestedUri, contents);
        Checks.isTrue(entry != null && entry.isObject(), () -> new McpException("MCP resources/read 资源条目结构无效"));
        Checks.isTrue(!entry.has("blob") || entry.path("blob").isNull() || entry.path("blob").asString("").isBlank(),
                () -> new McpException("MCP App 只读视图不支持二进制 blob 资源"));
        Checks.isTrue(entry.has("text") && entry.path("text").isString(),
                () -> new McpException("MCP App 资源缺少文本内容（text）"));

        // 核对白名单 MIME 与 UTF-8 体积上限，再清洗危险 HTML 标签
        String mimeType = normalizeMimeType(entry.path("mimeType").asString(""));
        Checks.isTrue(ALLOWED_MIME_TYPES.contains(mimeType),
                () -> new McpException("MCP App 资源内容类型不在白名单内：" + (mimeType.isEmpty() ? "(空)" : mimeType)));
        String text = entry.path("text").asString("");
        int utf8Bytes = text.getBytes(StandardCharsets.UTF_8).length;
        Checks.isTrue(utf8Bytes <= MAX_PAYLOAD_BYTES,
                () -> new McpException("MCP App 资源载荷超过 512 KiB 大小上限（" + utf8Bytes + " 字节）"));
        String sanitized = sanitizeText(mimeType, text);
        return new McpAppResource(requestedUri, mimeType, sanitized, READ_ONLY_CSP, true);
    }

    /**
     * 归一化媒体类型：剥离分号后的参数并转为小写
     */
    public static String normalizeMimeType(String rawMimeType) {
        if (rawMimeType == null) {
            return "";
        }
        String trimmed = rawMimeType.strip();
        int semi = trimmed.indexOf(';');
        String base = semi >= 0 ? trimmed.substring(0, semi).strip() : trimmed;
        return base.toLowerCase(Locale.ROOT);
    }

    /**
     * 清除 NUL 字节，并在 HTML 载荷中剥离 {@code <meta http-equiv>} 与 {@code <base>} 标签
     */
    public static String sanitizeText(String mimeType, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = text.indexOf('\0') >= 0 ? text.replace("\0", "") : text;
        if ("text/html".equals(normalizeMimeType(mimeType))) {
            cleaned = META_TAG_RE.matcher(cleaned).replaceAll(
                    m -> HTTP_EQUIV_ATTR.matcher(m.group()).find() ? "" : Matcher.quoteReplacement(m.group()));
            cleaned = BASE_TAG_RE.matcher(cleaned).replaceAll("");
        }
        return cleaned;
    }

    // 从 contents 列表里优先找 uri 精确匹配的条目，找不到就退回第一条有效对象
    private static JsonNode selectContentEntry(String requestedUri, JsonNode contents) {
        JsonNode fallback = null;
        for (JsonNode item : contents) {
            if (!item.isObject()) {
                continue;
            }
            // 先记住第一个合法对象当兜底，再看有没有精确命中请求 URI 的条目
            if (fallback == null) {
                fallback = item;
            }
            if (requestedUri.equals(item.path("uri").asString("").strip())) {
                return item;
            }
        }
        return fallback;
    }
}
