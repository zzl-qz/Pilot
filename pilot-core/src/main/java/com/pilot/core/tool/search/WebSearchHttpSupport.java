package com.pilot.core.tool.search;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.util.SecretScrubber;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 搜索客户端共用的受限 HTTP 收发、GZIP 安全解压与文本清洗辅助类
 */
final class WebSearchHttpSupport {

    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024; // 单次搜索响应最大读取字节数
    static final int MAX_SNIPPET_CHARS = 360; // 搜索摘要截断字符上限
    static final String USER_AGENT = "Pilot-WebSearch/2.0"; // 搜索客户端统一 UA

    private static final Pattern HTML_TAG = Pattern.compile("(?s)<[^>]+>"); // HTML 标签剥离模式
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?[0-9a-fA-F]+);"); // 数字 HTML 实体解码模式

    private WebSearchHttpSupport() {
    }

    /**
     * 读取受限文本响应并自动按需解压 GZIP
     */
    static HttpText sendText(HttpClient client, HttpRequest request, Duration timeout)
            throws IOException, InterruptedException {
        try (BoundedHttp.Exchange exchange = BoundedHttp.open(client, request, timeout, MAX_RESPONSE_BYTES)) {
            int limit = exchange.statusCode() >= 200 && exchange.statusCode() < 300
                    ? MAX_RESPONSE_BYTES
                    : BoundedHttp.ERROR_BYTES;
            boolean gzip = exchange.headers().firstValue("content-encoding")
                    .map(v -> v.toLowerCase(Locale.ROOT).contains("gzip"))
                    .orElse(false);
            String rateLimitRemaining = exchange.headers().firstValue("x-ratelimit-remaining").orElse("");
            byte[] raw = exchange.body().readNBytes(limit);
            byte[] decoded = gzip ? gunzipBounded(raw, limit) : raw;
            return new HttpText(exchange.statusCode(), new String(decoded, StandardCharsets.UTF_8), rateLimitRemaining);
        }
    }

    /**
     * 发送请求并对上游瞬时 502/503/504 或非断连 IO 抖动执行一次短退避重试
     */
    static HttpText sendTextWithTransientRetry(HttpClient client, HttpRequest request, Duration timeout)
            throws IOException, InterruptedException {
        HttpText first = trySendOnce(client, request, timeout);
        if (first != null) return first;
        Thread.sleep(250L);
        return sendText(client, request, timeout);
    }

    // 尝试发送一次请求：仅遇到 502/503/504 或非断连 IO 抖动时返回 null 触发外层重试，超时和断连直接上抛
    private static HttpText trySendOnce(HttpClient client, HttpRequest request, Duration timeout)
            throws IOException, InterruptedException {
        try {
            HttpText response = sendText(client, request, timeout);
            int code = response.getStatusCode();
            return (code == 502 || code == 503 || code == 504) ? null : response;
        } catch (HttpTimeoutException e) {
            throw e;
        } catch (IOException e) {
            if (!isConnectionDown(e)) return null;
            throw e;
        }
    }

    /**
     * 带输出字节上限的 GZIP 解压，防止压缩炸弹耗尽内存
     */
    static byte[] gunzipBounded(byte[] compressed, int maxBytes) throws IOException {
        // 不是 gzip 魔数（0x1F 0x8B）就直接原样返回，兼容有些站点标了 gzip 头实际发了明文
        if (compressed.length < 2 || (compressed[0] & 0xFF) != 0x1F || (compressed[1] & 0xFF) != 0x8B) {
            return compressed;
        }

        // 边解压边累计字节数，一超 maxBytes 立刻中断抛出，防止小体积 gzip 炸弹撑爆堆内存
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed));
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                Checks.isTrue(total <= maxBytes,
                        () -> new BoundedHttp.ResponseLimitException("解压后响应超过 " + maxBytes + " 字节上限"));
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /**
     * 将错误响应正文脱敏、折叠空白并截断，用于拼接可读报错后缀
     */
    static String detailSnippet(String body, String secretToScrub) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String scrubbed = SecretScrubber.scrub(body);
        if (secretToScrub != null && !secretToScrub.isBlank()) {
            scrubbed = scrubbed.replace(secretToScrub, "***");
        }
        String compact = truncate(WebSearchRanker.collapseSpace(scrubbed), 180);
        return compact.isEmpty() ? "" : "（" + compact + "）";
    }

    /**
     * 去除内联 HTML 标签、解码常见实体并折叠多余空白
     */
    static String cleanText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String noTags = HTML_TAG.matcher(raw).replaceAll(" ");
        return WebSearchRanker.collapseSpace(decodeEntities(noTags));
    }

    /**
     * 解码常见命名与十进制/十六进制 HTML 实体
     */
    static String decodeEntities(String text) {
        if (text == null || text.indexOf('&') < 0) {
            return text == null ? "" : text;
        }

        // 1. 先批量替换高频命名 HTML 实体
        String replaced = text.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–")
                .replace("&hellip;", "…")
                .replace("&middot;", "·")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”");

        // 2. 再把剩余十进制（&#123;）和十六进制（&#x1F600;）数字实体还原成对应 Unicode 字符
        Matcher matcher = NUMERIC_ENTITY.matcher(replaced);
        if (!matcher.find()) {
            return replaced;
        }
        StringBuilder out = new StringBuilder();
        int last = 0;
        do {
            out.append(replaced, last, matcher.start());
            out.append(decodeNumericEntity(matcher.group(1), matcher.group(0)));
            last = matcher.end();
        } while (matcher.find());
        out.append(replaced, last, replaced.length());
        return out.toString();
    }

    // 把单个十进制或十六进制码点转成字符，遇到非法码点原样保留不报错
    private static String decodeNumericEntity(String rawCode, String original) {
        try {
            int code = rawCode.startsWith("x") || rawCode.startsWith("X")
                    ? Integer.parseInt(rawCode.substring(1), 16)
                    : Integer.parseInt(rawCode, 10);
            return Character.isValidCodePoint(code) && code > 0 ? Character.toString(code) : original;
        } catch (NumberFormatException e) {
            return original;
        }
    }

    // 尽量把 ISO 日期时间截成 yyyy-MM-dd，非标准日期（如 "2 days ago"）限长保留
    static String normalizeDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        if (trimmed.length() >= 10 && Character.isDigit(trimmed.charAt(0))
                && trimmed.charAt(4) == '-' && trimmed.charAt(7) == '-') {
            return trimmed.substring(0, 10);
        }
        return truncate(trimmed, 32);
    }

    static String truncate(String text, int max) {
        if (text == null || text.length() <= max) {
            return text == null ? "" : text;
        }
        return text.substring(0, Math.max(0, max - 1)) + "…";
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static String stripTrailingSlash(String text) {
        while (text.endsWith("/") && text.length() > "http://a".length()) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    static String formatInfobox(String title, String content, String url) {
        if (title.isEmpty() && content.isEmpty()) return "";
        StringBuilder line = new StringBuilder(title);
        if (!content.isEmpty()) line.append(line.isEmpty() ? "" : "： ").append(content);
        if (url != null && !url.isEmpty()) line.append(" (").append(url).append(')');
        return line.toString();
    }

    // 当上游有返回但站内域名过滤后全被剔除时，补一条诊断说明免得用户误以为接口挂了
    static List<String> siteFilterWarnings(List<SearchHit> raw, List<SearchHit> ranked, String site) {
        if (!raw.isEmpty() && ranked.isEmpty() && site != null && !site.isBlank()) {
            return List.of("上游返回 " + raw.size() + " 条结果均不属于限定站点 " + site + "，已过滤");
        }
        return List.of();
    }

    /**
     * 沿异常链判断是否属于连接被拒绝（服务未启动）错误
     */
    static boolean isConnectionDown(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ConnectException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.contains("Connection refused")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 解码后的 HTTP 文本响应快照
     */
    @Getter
    static class HttpText {

        private final int statusCode; // HTTP 状态码
        private final String body; // UTF-8 响应正文
        private final String rateLimitRemaining; // 限流剩余配额响应头

        HttpText(int statusCode, String body, String rateLimitRemaining) {
            this.statusCode = statusCode;
            this.body = body;
            this.rateLimitRemaining = rateLimitRemaining;
        }
    }
}
