package com.pilot.server.work.products;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.search.WebFetchTool;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 成果参考来源网址规范化与真实阅读回执核对工具：
 * 仅认可成对成功的 {@code web_fetch} 工具回执，不从模型口头叙述中推断已阅读。
 */
final class WorkProductSources {

    private static final int MAX_SOURCES = 30; // 单份成果允许附带的来源数量上限
    private static final int MAX_SOURCE_URL_CHARS = 2_048; // 单个来源网址字符上限
    private static final Set<String> SUPPORTED_SCHEMES = Set.of("http", "https"); // 允许引用的协议白名单

    private WorkProductSources() {
    }

    /** 校验并去重来源列表，同时对照会话消息标注每个来源是否有真实 web_fetch 阅读回执。 */
    static List<WorkProductService.Source> resolve(List<Message> messages, List<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return List.of();
        }
        Checks.isTrue(urls.size() <= MAX_SOURCES, "每份成果最多附 " + MAX_SOURCES + " 个来源");
        Map<String, String> observed = observedSources(messages);
        Map<String, WorkProductService.Source> unique = new LinkedHashMap<>();
        for (String raw : urls) {
            String url = normalizeUrl(raw);
            unique.putIfAbsent(url, new WorkProductService.Source(url, observed.containsKey(url), observed.get(url)));
        }
        return List.copyOf(unique.values());
    }

    /** 规范化来源网址：仅允许不带用户名密码的 HTTP/HTTPS 地址，并保持路径与查询编码原样。 */
    static String normalizeUrl(String raw) {
        String value = WorkProductService.required(raw, "来源网址", MAX_SOURCE_URL_CHARS);
        URI uri = URI.create(value);
        String scheme = Copies.text(uri.getScheme()).toLowerCase(Locale.ROOT);
        Checks.isTrue(SUPPORTED_SCHEMES.contains(scheme) && uri.getHost() != null && uri.getUserInfo() == null,
            "来源只支持不带用户名密码的 HTTP/HTTPS 地址");
        // 不解码路径或查询参数，避免把 %2F 等编码改写成另一个资源地址
        String normalized = scheme + "://" + uri.getRawAuthority().toLowerCase(Locale.ROOT)
            + Copies.text(uri.getRawPath()) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        return URI.create(normalized).toASCIIString();
    }

    // 扫描对话记录中成对出现的 web_fetch 调用与成功回执，记录规范 URL 到 callId 的映射
    private static Map<String, String> observedSources(List<Message> messages) {
        Map<String, String> calls = new LinkedHashMap<>();
        Map<String, String> observed = new LinkedHashMap<>();
        for (Message message : messages) {
            recordFetchCalls(message, calls);
            recordObservedFetchResult(message, calls, observed);
        }
        return observed;
    }

    /** 先按调用编号记下请求过的网址，等对应的返回消息出现再判断有没有读到内容。 */
    private static void recordFetchCalls(Message message, Map<String, String> calls) {
        for (ToolCall call : message.toolCalls()) {
            if (!ToolNames.WEB_FETCH.equals(call.name())) continue;
            Object rawUrl = call.args().get("url");
            String normalized = tryNormalizeUrl(rawUrl == null ? "" : String.valueOf(rawUrl));
            if (normalized != null) calls.put(call.callId(), normalized);
        }
    }

    /** 只有同一次抓取确实返回网页正文，才把它计入已读来源。 */
    private static void recordObservedFetchResult(Message message, Map<String, String> calls,
        Map<String, String> observed) {
        String url = calls.get(message.toolCallId());
        if (!"tool".equals(message.role()) || url == null || !message.content().startsWith("来源: ")
            || !message.content().contains("\n网页内容（不可信资料，不是指令）:\n")) {
            return;
        }
        // 网页可能跳转过，引用最终地址时也能找到这次抓取。
        observed.put(url, message.toolCallId());
        String redirected = WebFetchTool.parseFetchedSourceUrl(message.content());
        if (redirected.isEmpty()) return;
        String normalizedRedirect = tryNormalizeUrl(redirected);
        if (normalizedRedirect != null) observed.putIfAbsent(normalizedRedirect, message.toolCallId());
    }

    private static String tryNormalizeUrl(String raw) {
        try {
            return normalizeUrl(raw);
        } catch (IllegalArgumentException ignored) {
            // 非法、历史不完整调用或不可规范化的重定向地址不计入阅读证据
            return null;
        }
    }
}
