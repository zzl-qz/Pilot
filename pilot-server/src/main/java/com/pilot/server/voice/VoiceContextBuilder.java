package com.pilot.server.voice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 构建语音转写上下文提示词，并对转写文本执行确定性的项目术语与标识符纠偏。 */
public final class VoiceContextBuilder {
    public static final int MAX_PROMPT_CHARS = 800;
    private static final int MAX_TERMS = 40;
    private static final int MAX_TERM_LENGTH = 80;
    private static final int MAX_TERMS_SECTION_CHARS = 360;
    private static final int MAX_RECENT_CONTEXT_CHARS = 240;
    private static final int MAX_CURSOR_TEXT_CHARS = 160;
    private static final int MAX_EXPLICIT_SHARED_CHARS = 240;

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}]+");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern SECRET_BEARER = Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern SECRET_TOKEN = Pattern
        .compile("\\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9]{12,}|AKIA[0-9A-Z]{12,}|AIza[0-9A-Za-z_-]{20,}"
            + "|xox[baprs]-[A-Za-z0-9-]{10,})\\b");
    private static final Pattern SECRET_KV =
        Pattern.compile("(?i)\\b(?:api[_-]?key|access[_-]?token|auth[_-]?token|secret|password|passwd|private[_-]?key)"
            + "\\s*[:=]\\s*[\"']?[^\\s,;'\"`]{4,}[\"']?");
    private static final Pattern SECRET_URL_AUTH = Pattern.compile("https?://[^/\\s:@]+:[^/\\s@]+@");
    private static final Pattern CAMEL_SPLIT = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");
    private static final Pattern CODE_FILENAME = Pattern.compile(
        "(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9_-]{1,60}\\.(?:java|ts|tsx|js|jsx|mjs|cjs|py|go|rs|kt|vue|css|scss"
            + "|html|json|yaml|yml|xml|sql|md|sh))(?![A-Za-z0-9_])");
    private static final Pattern CODE_CAMEL =
        Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9]*[a-z0-9][A-Z][A-Za-z0-9]*)(?![A-Za-z0-9_])");
    private static final Pattern CODE_SNAKE =
        Pattern.compile("(?<![A-Za-z0-9_])([A-Za-z][A-Za-z0-9]*_[A-Za-z0-9_]+)(?![A-Za-z0-9_])");
    private static final Pattern KNOWN_EXT =
        Pattern.compile("\\.(?:java|ts|tsx|js|jsx|mjs|cjs|py|go|rs|kt|vue|css|scss|html|json|yaml|yml|xml|sql|md|sh)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ASCII_TERM = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern ACRONYM_TERM = Pattern.compile("[A-Z][A-Z0-9]{2,7}");

    private static final List<String> BUILTIN_TERMS = List.of("TypeScript", "JavaScript", "Playwright", "WebSocket",
        "GraphQL", "PostgreSQL", "SQLite", "OpenAI", "GitHub", "GitLab", "FastAPI", "Node.js", "Next.js", "MySQL",
        "MongoDB", "Redis", "Tailwind", "Electron", "Kubernetes", "Webpack", "ESLint", "Vitest", "Zustand", "Immer",
        "Checkstyle", "Spotless", "Mockito", "JUnit", "Maven", "Gradle");

    private VoiceContextBuilder() {
    }

    /** 解析前端传入的术语字段：同时兼容 JSON 字符串数组与逗号/分号/换行分隔文本。 */
    public static List<String> parseTerms(String rawTerms) {
        if (rawTerms == null || rawTerms.isBlank()) {
            return List.of();
        }
        String trimmed = rawTerms.strip();
        List<String> rawItems = trimmed.startsWith("[") && trimmed.endsWith("]") ? parseJsonStringArray(trimmed)
            : List.of(trimmed.split("[\\r\\n,;]+"));
        return normalizeTerms(rawItems);
    }

    /** 清理并拼接语音转写提示词，去除敏感凭据与换行，严格限制在 {@value #MAX_PROMPT_CHARS} 字符以内。 */
    public static String buildPrompt(String explicitPrompt, List<String> terms, String recentContext,
        String cursorText) {
        List<String> cleanTerms = normalizeTerms(terms);
        String recent = sanitizeSegment(recentContext, MAX_RECENT_CONTEXT_CHARS);
        String cursor = sanitizeSegment(cursorText, MAX_CURSOR_TEXT_CHARS);
        boolean hasContext = !cleanTerms.isEmpty() || !recent.isEmpty() || !cursor.isEmpty();
        String explicit = sanitizeSegment(explicitPrompt, hasContext ? MAX_EXPLICIT_SHARED_CHARS : MAX_PROMPT_CHARS);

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

    /** 对外部传入的原始提示词做脱敏、单行化与长度截断。 */
    public static String sanitizePrompt(String rawPrompt) {
        return sanitizeSegment(rawPrompt, MAX_PROMPT_CHARS);
    }

    /** 合并显式术语与对话/光标上下文中出现的代码标识符，用于浏览器或服务端转写后纠偏。 */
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

    /** 对转写文本做确定性术语纠偏：按最长非重叠原则还原项目标识符与技术术语大小写，不破坏中文正文。 */
    public static String applyGlossaryCorrection(String rawText, List<String> terms) {
        if (rawText == null || rawText.isBlank()) {
            return rawText;
        }
        List<GlossaryRule> rules = buildGlossaryRules(terms);
        if (rules.isEmpty()) {
            return rawText;
        }
        boolean[] claimed = new boolean[rawText.length()];
        List<MatchSpan> matches = new ArrayList<>();
        for (GlossaryRule rule : rules) {
            collectRuleMatches(rawText, rule, claimed, matches);
        }
        if (matches.isEmpty()) {
            return rawText;
        }
        matches.sort(Comparator.comparingInt(MatchSpan::start));
        StringBuilder out = new StringBuilder(rawText.length() + 16);
        int cursor = 0;
        for (MatchSpan span : matches) {
            out.append(rawText, cursor, span.start());
            out.append(span.replacement());
            cursor = span.end();
        }
        out.append(rawText, cursor, rawText.length());
        return out.toString();
    }

    private static List<String> parseJsonStringArray(String json) {
        List<String> items = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 1; i < json.length() - 1; i++) {
            char ch = json.charAt(i);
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
        if (!current.isEmpty()) {
            items.add(current.toString());
        }
        return items;
    }

    private static List<String> normalizeTerms(List<String> rawItems) {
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
            String candidate = extractBasename(cleaned);
            if (candidate.isEmpty()) {
                continue;
            }
            unique.putIfAbsent(candidate.toLowerCase(Locale.ROOT), candidate);
            if (unique.size() >= MAX_TERMS) {
                break;
            }
        }
        return List.copyOf(unique.values());
    }

    private static String extractBasename(String value) {
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        if (slash >= 0 && slash + 1 < value.length()) {
            return value.substring(slash + 1).strip();
        }
        return value;
    }

    private static String formatTermsSection(List<String> terms) {
        if (terms.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("Terms: ");
        boolean first = true;
        for (String term : terms) {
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
        return first ? "" : sb.toString();
    }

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

    private static List<GlossaryRule> buildGlossaryRules(List<String> terms) {
        Map<String, GlossaryEntry> entries = new LinkedHashMap<>();
        for (String builtin : BUILTIN_TERMS) {
            entries.put(builtin.toLowerCase(Locale.ROOT), new GlossaryEntry(builtin, false));
        }
        for (String term : expandGlossaryTerms(terms)) {
            if (isGlossaryEligible(term)) {
                entries.put(term.toLowerCase(Locale.ROOT), new GlossaryEntry(term, true));
            }
        }
        List<GlossaryEntry> sorted = new ArrayList<>(entries.values());
        sorted.sort(Comparator.comparingInt((GlossaryEntry e) -> e.canonical().length()).reversed()
            .thenComparing((GlossaryEntry e) -> !e.explicit()));
        List<GlossaryRule> rules = new ArrayList<>(sorted.size());
        for (GlossaryEntry entry : sorted) {
            Pattern pattern = compileTermPattern(entry.canonical());
            if (pattern != null) {
                rules.add(new GlossaryRule(pattern, entry.canonical()));
            }
        }
        return rules;
    }

    private static List<String> expandGlossaryTerms(List<String> rawTerms) {
        if (rawTerms == null || rawTerms.isEmpty()) {
            return List.of();
        }
        Set<String> expanded = new LinkedHashSet<>();
        for (String item : normalizeTerms(rawTerms)) {
            expanded.add(item);
            Matcher ext = KNOWN_EXT.matcher(item);
            if (ext.find()) {
                String stem = item.substring(0, ext.start());
                if (stem.length() >= 3) {
                    expanded.add(stem);
                }
            }
        }
        return List.copyOf(expanded);
    }

    private static boolean isGlossaryEligible(String term) {
        if (term.length() < 3 || term.length() > MAX_TERM_LENGTH || !ASCII_TERM.matcher(term).matches()) {
            return false;
        }
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasSeparator = false;
        for (int i = 0; i < term.length(); i++) {
            char ch = term.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                hasUpper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                hasLower = true;
            } else if (ch == '.' || ch == '-' || ch == '_') {
                hasSeparator = true;
            }
        }
        if (!hasUpper && !hasLower) {
            return false;
        }
        return (hasUpper && hasLower) || hasSeparator || ACRONYM_TERM.matcher(term).matches();
    }

    private static Pattern compileTermPattern(String canonical) {
        String[] dotSegments = canonical.split("\\.", -1);
        boolean hasDot = dotSegments.length > 1;
        StringBuilder regex = new StringBuilder("(?i)(?<![A-Za-z0-9_])");
        for (int i = 0; i < dotSegments.length; i++) {
            String segment = dotSegments[i];
            if (segment.isEmpty()) {
                return null;
            }
            if (i > 0) {
                regex.append("\\.");
            }
            appendSegmentPattern(regex, segment, hasDot);
        }
        regex.append("(?![A-Za-z0-9_])");
        return Pattern.compile(regex.toString());
    }

    private static void appendSegmentPattern(StringBuilder regex, String segment, boolean hasDot) {
        List<String> parts = splitIdentifierParts(segment);
        if (parts.size() <= 1) {
            regex.append(Pattern.quote(segment));
            return;
        }
        boolean mixedCase = hasMixedCase(segment);
        String joiner = mixedCase || hasDot ? "[\\s_-]*" : "[\\s_-]+";
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                regex.append(joiner);
            }
            regex.append(Pattern.quote(parts.get(i)));
        }
    }

    private static List<String> splitIdentifierParts(String segment) {
        List<String> parts = new ArrayList<>();
        for (String chunk : segment.split("[-_]+")) {
            if (chunk.isEmpty()) {
                continue;
            }
            for (String hump : CAMEL_SPLIT.split(chunk)) {
                if (!hump.isEmpty()) {
                    parts.add(hump);
                }
            }
        }
        return parts;
    }

    private static boolean hasMixedCase(String text) {
        boolean upper = false;
        boolean lower = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                upper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                lower = true;
            }
        }
        return upper && lower;
    }

    private static void collectRuleMatches(String rawText, GlossaryRule rule, boolean[] claimed,
        List<MatchSpan> matches) {
        Matcher matcher = rule.pattern().matcher(rawText);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            if (isRangeClaimed(claimed, start, end)) {
                continue;
            }
            for (int i = start; i < end; i++) {
                claimed[i] = true;
            }
            if (!rawText.substring(start, end).equals(rule.canonical())) {
                matches.add(new MatchSpan(start, end, rule.canonical()));
            }
        }
    }

    private static boolean isRangeClaimed(boolean[] claimed, int start, int end) {
        for (int i = start; i < end; i++) {
            if (claimed[i]) {
                return true;
            }
        }
        return false;
    }

    private record GlossaryEntry(String canonical, boolean explicit) {
    }

    private record GlossaryRule(Pattern pattern, String canonical) {
    }

    private record MatchSpan(int start, int end, String replacement) {
    }
}
