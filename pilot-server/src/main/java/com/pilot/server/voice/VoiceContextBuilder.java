package com.pilot.server.voice;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 语音转写上下文构建器：负责术语解析、凭据脱敏、提示词拼接与代码标识符提取，
 * 确定性术语纠偏委托给 {@link VoiceGlossaryCorrector}。
 */
public final class VoiceContextBuilder {

    public static final int MAX_PROMPT_CHARS = 800; // 转写提示词最大字符预算
    static final int MAX_TERM_LENGTH = 80; // 单个术语允许的最大字符长度

    private static final int MAX_TERMS = 40; // 单次上下文最多保留的术语数量
    private static final int MAX_TERMS_SECTION_CHARS = 360; // Terms 段落字符预算
    private static final int MAX_RECENT_CONTEXT_CHARS = 240; // 最近对话上下文字符预算
    private static final int MAX_CURSOR_TEXT_CHARS = 160; // 光标附近文本字符预算
    private static final int MAX_EXPLICIT_SHARED_CHARS = 240; // 存在上下文时显式提示词字符预算

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]+"); // 控制字符与换行
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+"); // 连续空白折叠
    private static final Pattern TERM_DELIMITERS = Pattern.compile("[\\r\\n,;]+"); // 文本列表分隔符
    private static final Pattern SECRET_BEARER =
        Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}"); // Bearer 令牌脱敏
    private static final Pattern SECRET_TOKEN = Pattern
        .compile("\\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{12,}|AKIA[0-9A-Z]{12,}|AIza[0-9A-Za-z_-]{20,}"
            + "|xox[baprs]-[A-Za-z0-9-]{10,})\\b"); // 常见云服务/平台静态密钥脱敏
    private static final Pattern SECRET_KV = Pattern.compile(
        "(?i)\\b(?:api[_-]?key|access[_-]?token|auth[_-]?token|secret|password|passwd|private[_-]?key)"
            + "\\s*[:=]\\s*[\"']?[^\\s,;'\"`]{4,}[\"']?"); // 键值对敏感字段脱敏
    private static final Pattern SECRET_URL_AUTH = Pattern.compile("https?://[^/\\s:@]+:[^/\\s@]+@"); // URL 内嵌账密脱敏
    private static final Pattern CODE_FILENAME = Pattern.compile(
        "(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9_-]{1,60}\\.(?:java|ts|tsx|js|jsx|mjs|cjs|py|go|rs|kt|vue|css|scss"
            + "|html|json|yaml|yml|xml|sql|md|sh))(?![A-Za-z0-9_])"); // 源码文件名提取
    private static final Pattern CODE_CAMEL =
        Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9]*[a-z0-9][A-Z][A-Za-z0-9]*)(?![A-Za-z0-9_])"); // 驼峰标识符提取
    private static final Pattern CODE_SNAKE =
        Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9]*_[A-Za-z0-9_]+)(?![A-Za-z0-9_])"); // 蛇形标识符提取

    private VoiceContextBuilder() {
    }

    /** 解析前端传入的术语字段，兼容 JSON 字符串数组与逗号/分号/换行分隔文本 */
    public static List<String> parseTerms(String rawTerms) {
        if (rawTerms == null || rawTerms.isBlank()) {
            return List.of();
        }
        String trimmed = rawTerms.strip();
        List<String> rawItems = trimmed.startsWith("[") && trimmed.endsWith("]") ? parseJsonStringArray(trimmed)
            : List.of(TERM_DELIMITERS.split(trimmed));
        return normalizeTerms(rawItems);
    }

    /** 清理并拼接语音转写提示词，去除敏感凭据与换行，限制在 {@value #MAX_PROMPT_CHARS} 字符以内 */
    public static String buildPrompt(String explicitPrompt, List<String> terms, String recentContext,
        String cursorText) {
        List<String> cleanTerms = normalizeTerms(terms);
        String recent = sanitizeSegment(recentContext, MAX_RECENT_CONTEXT_CHARS);
        String cursor = sanitizeSegment(cursorText, MAX_CURSOR_TEXT_CHARS);
        // 有术语或上下文时给它们留出位置，只有用户提示词时才能用满总长度。
        boolean hasContext = !cleanTerms.isEmpty() || !recent.isEmpty() || !cursor.isEmpty();
        String explicit = sanitizeSegment(explicitPrompt, hasContext ? MAX_EXPLICIT_SHARED_CHARS : MAX_PROMPT_CHARS);

        // 超长时从末尾截断，所以先放用户指定的提示词和术语，再补上下文。
        List<String> parts = new ArrayList<>(4);
        if (!explicit.isEmpty()) {
            parts.add(explicit);
        }
        String termsSection = formatTermsSection(cleanTerms);
        if (!termsSection.isEmpty()) {
            parts.add(termsSection);
        }
        if (!recent.isEmpty()) {
            parts.add("Context: " + recent);
        }
        if (!cursor.isEmpty()) {
            parts.add("Cursor: " + cursor);
        }
        if (parts.isEmpty()) {
            return "";
        }
        return truncateClean(String.join(". ", parts), MAX_PROMPT_CHARS);
    }

    /** 对外部传入的原始提示词做脱敏、单行化与长度截断 */
    public static String sanitizePrompt(String rawPrompt) {
        return sanitizeSegment(rawPrompt, MAX_PROMPT_CHARS);
    }

    /** 合并显式术语与对话/光标上下文中出现的代码标识符，供后续术语纠偏使用 */
    public static List<String> extractTermsFromContext(List<String> explicitTerms, String recentContext,
        String cursorText) {
        List<String> combined = new ArrayList<>();
        if (explicitTerms != null) {
            combined.addAll(explicitTerms);
        }
        extractIdentifiers(cursorText, combined);
        extractIdentifiers(recentContext, combined);
        return normalizeTerms(combined);
    }

    /** 对转写文本执行确定性术语纠偏：按最长非重叠原则还原项目标识符与技术术语大小写 */
    public static String applyGlossaryCorrection(String rawText, List<String> terms) {
        return VoiceGlossaryCorrector.apply(rawText, terms);
    }

    /** 整理转写时要特别留意的术语，保留第一次出现时的顺序和大小写。 */
    static List<String> normalizeTerms(List<String> rawItems) {
        if (rawItems == null || rawItems.isEmpty()) {
            return List.of();
        }
        Map<String, String> unique = new LinkedHashMap<>();
        for (String item : rawItems) {
            if (item == null) {
                continue;
            }
            String cleaned = sanitizeSegment(item, MAX_TERM_LENGTH);
            if (cleaned.isEmpty()) {
                continue;
            }
            // 粘贴的是文件路径时只留下文件名，转写提示里用不着父目录。
            String candidate = extractBasename(cleaned);
            if (candidate.isEmpty()) {
                continue;
            }
            // 大小写不同仍算同一项，真正纠正转写结果时还要用到原来的拼法。
            unique.putIfAbsent(candidate.toLowerCase(Locale.ROOT), candidate);
            if (unique.size() >= MAX_TERMS) {
                break;
            }
        }
        return List.copyOf(unique.values());
    }

    /** 读取术语数组里的各项，允许术语本身含有逗号和引号。 */
    private static List<String> parseJsonStringArray(String json) {
        List<String> items = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 1; i < json.length() - 1; i++) {
            char ch = json.charAt(i);
            // 反斜杠后面的引号属于术语内容，不能提前结束这一项。
            if (escaped) {
                current.append(ch);
                escaped = false;
            } else if (ch == '\\' && inQuotes) {
                escaped = true;
            } else if (ch == '"') {
                inQuotes = !inQuotes;
            } else if (ch == ',' && !inQuotes) {
                items.add(current.toString());
                current.setLength(0);
            } else if (inQuotes || !Character.isWhitespace(ch)) {
                current.append(ch);
            }
        }
        // 最后一项后面没有逗号，循环退出后再补上它。
        if (!current.isEmpty()) {
            items.add(current.toString());
        }
        return items;
    }

    private static String extractBasename(String value) {
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < value.length()) {
            return value.substring(slash + 1).strip();
        }
        return value;
    }

    /** 在长度范围内尽量放下完整的术语，避免只把半个名字交给转写服务。 */
    private static String formatTermsSection(List<String> terms) {
        if (terms.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("Terms: ");
        boolean first = true;
        for (String term : terms) {
            // 从第二个术语开始，前面的逗号和空格也要占两个位置。
            int nextLen = sb.length() + (first ? 0 : 2) + term.length();
            if (nextLen > MAX_TERMS_SECTION_CHARS) {
                break;
            }
            if (!first) {
                sb.append(", ");
            }
            sb.append(term);
            first = false;
        }
        // 一个词都放不下时连标题也省掉。
        return first ? "" : sb.toString();
    }

    /** 从上下文里找文件名、驼峰和下划线命名的标识符，帮助还原代码里的拼写。 */
    private static void extractIdentifiers(String text, List<String> out) {
        String safe = sanitizeSegment(text, MAX_PROMPT_CHARS);
        if (safe.isEmpty()) {
            return;
        }
        collectPatternGroup(CODE_FILENAME, safe, out);
        collectPatternGroup(CODE_CAMEL, safe, out);
        collectPatternGroup(CODE_SNAKE, safe, out);
    }

    private static void collectPatternGroup(Pattern pattern, String text, List<String> out) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            out.add(matcher.group(1));
        }
    }

    /** 先去除上下文里常见的密钥和网址凭据，再压成一行并限制长度。 */
    private static String sanitizeSegment(String raw, int maxChars) {
        if (raw == null || raw.isBlank() || maxChars <= 0) {
            return "";
        }
        String text = CONTROL_CHARS.matcher(raw).replaceAll(" ");
        text = SECRET_BEARER.matcher(text).replaceAll(" ");
        text = SECRET_TOKEN.matcher(text).replaceAll(" ");
        text = SECRET_KV.matcher(text).replaceAll(" ");
        text = SECRET_URL_AUTH.matcher(text).replaceAll("https://");
        text = MULTI_SPACE.matcher(text).replaceAll(" ").strip();
        return truncateClean(text, maxChars);
    }

    /** 截断位置附近有空格就退到词尾，避免截断单词，也避免为此丢掉太多文字。 */
    private static String truncateClean(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        String cut = text.substring(0, maxChars);
        int lastSpace = cut.lastIndexOf(' ');
        if (lastSpace > maxChars * 2 / 3) {
            cut = cut.substring(0, lastSpace);
        }
        return cut.stripTrailing();
    }
}
