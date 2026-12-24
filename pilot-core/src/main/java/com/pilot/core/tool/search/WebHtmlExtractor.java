package com.pilot.core.tool.search;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 网页编码探测、HTML 标题与主体正文提取以及结构化纯文本归一化工具
 */
final class WebHtmlExtractor {

    private static final int MIN_MAIN_BLOCK_CHARS = 200; // 主内容区（article/main）有效字符阈值

    private static final Pattern CHARSET_HEADER = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([a-zA-Z0-9._-]+)"); // Content-Type 字符集提取模式
    private static final Pattern META_CHARSET = Pattern.compile("(?i)<meta[^>]+charset\\s*=\\s*[\"']?([a-zA-Z0-9._-]+)"); // HTML meta 字符集提取模式
    private static final Pattern TITLE_PATTERN = Pattern.compile("(?is)<title[^>]*>(.*?)</title>"); // <title> 标题模式
    private static final Pattern OG_TITLE_PATTERN = Pattern.compile(
            "(?is)<meta[^>]+(?:property|name)\\s*=\\s*[\"'](?:og:title|twitter:title)[\"'][^>]+content\\s*=\\s*[\"']([^\"']+)[\"']"); // OpenGraph/Twitter 标题模式
    private static final Pattern OG_TITLE_REVERSED = Pattern.compile(
            "(?is)<meta[^>]+content\\s*=\\s*[\"']([^\"']+)[\"'][^>]+(?:property|name)\\s*=\\s*[\"'](?:og:title|twitter:title)[\"']"); // 反向属性顺序 OG 标题模式
    private static final Pattern H1_PATTERN = Pattern.compile("(?is)<h1\\b[^>]*>(.*?)</h1>"); // <h1> 兜底标题模式
    private static final Pattern STRIP_NOISE = Pattern.compile(
            "(?is)<(script|style|noscript|svg|iframe|template)\\b[^>]*>.*?</\\1>"); // 脚本与嵌入式非正文块剥离模式
    private static final Pattern HTML_COMMENT = Pattern.compile("(?s)<!--.*?-->"); // HTML 注释剥离模式
    private static final Pattern BLOCK_BREAK = Pattern.compile(
            "(?i)</?(?:p|div|section|article|main|h[1-6]|li|tr|blockquote|pre|hr|br)\\b[^>]*>"); // 块级元素换行替换模式
    private static final Pattern ANY_TAG = Pattern.compile("(?s)<[^>]+>"); // 任意剩余 HTML 标签清理模式
    private static final Pattern TAG_TOKEN = Pattern.compile("(?is)<(/?)([a-zA-Z][a-zA-Z0-9]*)\\b([^>]*)>"); // 嵌套标签词法扫描模式
    private static final Pattern HORIZONTAL_SPACES = Pattern.compile("[ \\t\\x0B\\f]+"); // 行内水平空白折叠模式
    private static final List<Pattern> TITLE_PATTERNS = List.of(
            TITLE_PATTERN, OG_TITLE_PATTERN, OG_TITLE_REVERSED, H1_PATTERN); // 标题回退匹配顺序
    private static final List<String> MAIN_TAGS = List.of("article", "main"); // 优先提取的主体语义标签
    private static final Set<String> CHROME_TAGS = Set.of("nav", "footer", "aside", "header", "form"); // 页面外围导航与噪声标签集合

    private WebHtmlExtractor() {
    }

    // 探测响应字符集：先看 HTTP Content-Type 头，没有时再从 HTML 前 4KB 的 meta 标签里嗅探，兜底 UTF-8
    static Charset detectCharset(String contentType, byte[] body, boolean html) {
        Charset fromHeader = parseCharset(contentType, CHARSET_HEADER);
        if (fromHeader != null) return fromHeader;
        if (!html || body.length == 0) return StandardCharsets.UTF_8;
        int probeLen = Math.min(body.length, 4096);
        String head = new String(body, 0, probeLen, StandardCharsets.ISO_8859_1);
        Charset fromMeta = parseCharset(head, META_CHARSET);
        return fromMeta != null ? fromMeta : StandardCharsets.UTF_8;
    }

    static String stripBom(String text) {
        return text != null && !text.isEmpty() && text.charAt(0) == '\uFEFF' ? text.substring(1) : text;
    }

    // 粗判是否撞上了纯 JS 渲染的空壳 SPA（源码很长且带 script，但抽出来的字不到 40 个）
    static boolean looksLikeEmptySpa(String rawHtml, String extractedText) {
        if (!extractedText.isEmpty() && extractedText.length() >= 40) {
            return false;
        }
        return rawHtml.length() >= 1_024 && rawHtml.toLowerCase(Locale.ROOT).contains("<script");
    }

    // 按 <title> -> og:title/twitter:title -> <h1> 顺序兜底提取页面标题并限制在 160 字符内
    static String extractTitle(String html) {
        for (Pattern pattern : TITLE_PATTERNS) {
            Matcher matcher = pattern.matcher(html);
            if (!matcher.find()) continue;
            String raw = ANY_TAG.matcher(matcher.group(1)).replaceAll(" ");
            String cleaned = WebSearchRanker.collapseSpace(WebSearchHttpSupport.decodeEntities(raw));
            if (!cleaned.isEmpty()) return cleaned.length() > 160 ? cleaned.substring(0, 159) + "…" : cleaned;
        }
        return "";
    }

    // 抽取 HTML 可读正文：先删脚本和注释，优先取 article/main，再降级剔除导航/页脚等外围块
    static String extractHtmlText(String html) {
        String cleaned = STRIP_NOISE.matcher(html).replaceAll(" ");
        cleaned = HTML_COMMENT.matcher(cleaned).replaceAll(" ");

        // 优先提取 <article>/<main> 主体区域，不足时退化为剔除导航外围后的全文
        String preferred = extractMainBlock(cleaned);
        if (preferred != null) {
            return preferred;
        }
        String withoutChrome = htmlFragmentToText(stripTagBlocks(cleaned, CHROME_TAGS));
        if (withoutChrome.length() >= MIN_MAIN_BLOCK_CHARS) {
            return withoutChrome;
        }
        return htmlFragmentToText(cleaned);
    }

    /**
     * 支持嵌套同名标签的块内容提取，避免非贪婪正则在内层闭合标签处提前截断正文
     */
    static List<String> extractTagBlocks(String html, String targetTag) {
        List<String> blocks = new ArrayList<>();
        Matcher matcher = TAG_TOKEN.matcher(html);
        int depth = 0;
        int contentStart = -1;

        // 用嵌套深度计数配对开闭标签，只在最外层 depth 归零时截取完整块，防止嵌套同名标签提前截断
        while (matcher.find()) {
            String tagName = matcher.group(2).toLowerCase(Locale.ROOT);
            if (!targetTag.equals(tagName)) {
                continue;
            }
            boolean closing = "/".equals(matcher.group(1));
            boolean selfClosing = !closing && matcher.group(3).stripTrailing().endsWith("/");
            if (selfClosing) {
                continue;
            }
            if (!closing) {
                contentStart = depth == 0 ? matcher.end() : contentStart;
                depth++;
                continue;
            }
            if (depth <= 0) continue;
            depth--;
            if (depth == 0 && contentStart >= 0) {
                blocks.add(html.substring(contentStart, matcher.start()));
                contentStart = -1;
            }
        }
        return blocks;
    }

    /**
     * 支持嵌套同名标签的噪声区段剔除（如嵌套 nav / header / footer / aside / form）
     */
    static String stripTagBlocks(String html, Set<String> stripTags) {
        Matcher matcher = TAG_TOKEN.matcher(html);
        StringBuilder out = new StringBuilder(html.length());
        int cursor = 0;
        String activeTag = null;
        int depth = 0;

        // 遇到首个待剔除标签就记下 activeTag 跳过内部所有内容，直到对应同名闭合标签把深度减回 0 再恢复拷贝
        while (matcher.find()) {
            String tagName = matcher.group(2).toLowerCase(Locale.ROOT);
            if (!stripTags.contains(tagName)) continue;
            boolean closing = "/".equals(matcher.group(1));
            boolean selfClosing = !closing && matcher.group(3).stripTrailing().endsWith("/");
            if (selfClosing) continue;
            if (activeTag == null && closing) continue;
            if (activeTag == null) {
                out.append(html, cursor, matcher.start()).append(' ');
                activeTag = tagName;
                depth = 1;
                continue;
            }
            if (!activeTag.equals(tagName)) continue;
            if (!closing) {
                depth++;
                continue;
            }
            depth--;
            if (depth == 0) {
                cursor = matcher.end();
                activeTag = null;
            }
        }
        if (activeTag == null && cursor < html.length()) out.append(html, cursor, html.length());
        return out.toString();
    }

    /**
     * 非 HTML 纯文本/Markdown/JSON/XML 保留原始行首缩进与代码排版，仅统一换行并折叠连续多余空行
     */
    static String normalizeStructuredPlainText(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        StringBuilder out = new StringBuilder(normalized.length());
        int blankRun = 0;

        // 逐行只裁行尾空白、不动行首缩进，连续空行最多保留 2 行
        for (String rawLine : lines) {
            String line = rawLine.stripTrailing();
            if (line.isBlank()) {
                blankRun = appendBlankIfAllowed(out, blankRun, 2);
                continue;
            }
            if (!out.isEmpty()) out.append('\n');
            out.append(line);
            blankRun = 0;
        }
        return out.toString().stripTrailing();
    }

    // 从头信息或 meta 文本里提取编码名，把老中文网页的 gb2312/gbk 统一升格为超集 GB18030 防生僻字乱码
    private static Charset parseCharset(String source, Pattern pattern) {
        if (source == null || source.isBlank()) {
            return null;
        }
        Matcher matcher = pattern.matcher(source);
        if (!matcher.find()) {
            return null;
        }

        // 网页标注 gb2312/gbk 往往实际含扩展汉字，统一按 GB18030 解码兼容最好
        String raw = matcher.group(1).strip().toLowerCase(Locale.ROOT);
        if ("gb2312".equals(raw) || "gbk".equals(raw)) {
            raw = "GB18030";
        }
        try {
            return Charset.isSupported(raw) ? Charset.forName(raw) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // 依次扫描 article/main 标签，拿到够长的正文块就立即采用
    private static String extractMainBlock(String cleanedHtml) {
        String best = "";
        for (String tag : MAIN_TAGS) {
            best = longestBlockText(cleanedHtml, tag, best);
            if (best.length() >= MIN_MAIN_BLOCK_CHARS) return best;
        }
        return null;
    }

    // 在多个同名块里挑剔除导航后正文最长的那一块
    private static String longestBlockText(String cleanedHtml, String tag, String currentBest) {
        String best = currentBest;
        for (String block : extractTagBlocks(cleanedHtml, tag)) {
            String candidate = htmlFragmentToText(stripTagBlocks(block, CHROME_TAGS));
            if (candidate.length() > best.length()) best = candidate;
        }
        return best;
    }

    // 把 HTML 片段拍成纯文本：块级标签换回车、行内标签换空格、最后解码实体并压空白
    private static String htmlFragmentToText(String fragment) {
        String withBreaks = BLOCK_BREAK.matcher(fragment).replaceAll("\n");
        String stripped = ANY_TAG.matcher(withBreaks).replaceAll(" ");
        String decoded = WebSearchHttpSupport.decodeEntities(stripped);
        return normalizePlainText(decoded);
    }

    // 压紧 HTML 提取后的纯文本：折叠行内多余空白并把连续空行压成最多 1 行
    private static String normalizePlainText(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n");
        StringBuilder out = new StringBuilder();
        int blankRun = 0;

        // 逐行压缩水平空白，跳过开头空行，段落之间只留单空行
        for (String line : lines) {
            String compact = HORIZONTAL_SPACES.matcher(line).replaceAll(" ").strip();
            if (compact.isEmpty()) {
                blankRun = appendBlankIfAllowed(out, blankRun, 1);
                continue;
            }
            if (!out.isEmpty()) out.append('\n');
            out.append(compact);
            blankRun = 0;
        }
        return out.toString().strip();
    }

    private static int appendBlankIfAllowed(StringBuilder out, int blankRun, int maxBlankRun) {
        if (out.isEmpty() || blankRun >= maxBlankRun) return blankRun;
        out.append('\n');
        return blankRun + 1;
    }
}
