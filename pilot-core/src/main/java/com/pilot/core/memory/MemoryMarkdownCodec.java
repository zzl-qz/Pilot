package com.pilot.core.memory;

import com.pilot.core.memory.MemoryStore.Entry;
import com.pilot.core.memory.MemoryStore.IndexView;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 记忆文本校验、YAML frontmatter 编解码与 MEMORY.md 薄索引渲染工具
 */
final class MemoryMarkdownCodec {

    private static final int MAX_FRONTMATTER_CHARS = 8_192; // YAML 头部最大字符数
    private static final String INDEX_HEADER = "# 记忆索引（由 Pilot 维护，需要详情时调用 read_memory）\n";
    private static final Pattern SLUG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");
    private static final Pattern NON_ASCII_ALNUM = Pattern.compile("[^a-z0-9]+");
    private static final Pattern EDGE_DASHES = Pattern.compile("^-+|-+$");
    private static final Pattern TRAILING_DASHES = Pattern.compile("-+$");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern DEDUP_NOISE = Pattern.compile("[\\s\\p{Punct}，。、；：！？（）【】《》“”‘’]+");

    private MemoryMarkdownCodec() {
    }

    /**
     * 校验记忆标识 slug 格式（1–64 位小写字母、数字或连字符）
     */
    static void validateSlug(String slug) {
        Checks.isTrue(isValidSlug(slug), "记忆标识 slug 须为 1–64 位小写字母、数字或连字符");
    }

    /**
     * 判断给定字符串是否为合法 slug
     */
    static boolean isValidSlug(String slug) {
        return slug != null && SLUG_PATTERN.matcher(slug).matches();
    }

    /**
     * 校验并归一化作用域（仅允许 project 或 user）
     */
    static String validateScope(String scope) {
        String normalized = scope == null ? "" : scope.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(MemoryStore.SCOPE_PROJECT.equals(normalized) || MemoryStore.SCOPE_USER.equals(normalized),
                "记忆作用域只支持 project 或 user");
        return normalized;
    }

    /**
     * 从标题或正文派生稳定的 ASCII slug，纯非 ASCII 标题回落为哈希前缀
     */
    static String slugOf(String title, String note) {
        String seed = (title == null || title.isBlank()) ? (note == null ? "" : note) : title;
        String collapsed = NON_ASCII_ALNUM.matcher(seed.toLowerCase(Locale.ROOT)).replaceAll("-");
        String ascii = EDGE_DASHES.matcher(collapsed).replaceAll("");
        if (ascii.isEmpty()) {
            return "mem-" + Sha256.hex(seed).substring(0, 10);
        }
        if (ascii.length() > 56) {
            ascii = TRAILING_DASHES.matcher(ascii.substring(0, 56)).replaceAll("");
        }
        return ascii.isEmpty() ? "mem-" + Sha256.hex(seed).substring(0, 10) : ascii;
    }

    /**
     * 校验必填文本并在必要时压平为单行
     */
    static String validateText(String raw, String label, int maxChars, boolean flatten) {
        Checks.isNotBlank(raw, label + "不能为空");
        String text = flatten
                ? WHITESPACE.matcher(raw.replace('\r', ' ').replace('\n', ' ')).replaceAll(" ").strip()
                : raw.replace("\r\n", "\n").strip();
        Checks.isTrue(text.length() <= maxChars, label + "超过 " + maxChars + " 字符上限");
        return text;
    }

    /**
     * 校验可选文本，空白返回空串
     */
    static String validateOptionalText(String raw, String label, int maxChars, boolean flatten) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return validateText(raw, label, maxChars, flatten);
    }

    /**
     * 校验显式标题或从正文首段自动提取短标题
     */
    static String deriveTitle(String title, String note) {
        if (title != null && !title.isBlank()) {
            return validateText(title, "记忆标题", MemoryStore.MAX_TITLE_CHARS, true);
        }
        return oneLine(note, Math.min(60, MemoryStore.MAX_TITLE_CHARS));
    }

    /**
     * 将文本压平为单行并按字符上限安全截断（不拆断 UTF-16 代理对）
     */
    static String oneLine(String text, int maxChars) {
        String line = text == null
                ? ""
                : WHITESPACE.matcher(text.replace('\r', ' ').replace('\n', ' ')).replaceAll(" ").strip();
        if (line.length() <= maxChars) {
            return line;
        }
        int end = Math.max(1, maxChars - 1);
        if (end > 0 && end < line.length() && Character.isHighSurrogate(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(0, end) + "…";
    }

    /**
     * 归一化文本用于草稿近似去重（小写并移除空白与中英文标点）
     */
    static String normalizeForDedup(String text) {
        if (text == null) {
            return "";
        }
        return DEDUP_NOISE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /**
     * 判断两段已归一化草稿是否近似重复（完全相等或包含关系且长度占比 >= 85%）
     */
    static boolean isNearDuplicate(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        int minLen = Math.min(a.length(), b.length());
        int maxLen = Math.max(a.length(), b.length());
        return minLen >= 10 && minLen * 100 >= maxLen * 85 && (a.contains(b) || b.contains(a));
    }

    /**
     * 将记忆条目编码为带 YAML frontmatter 的 Markdown 主题文件正文
     */
    static String encodeTopic(Entry entry) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("name", entry.title());
        header.put("type", entry.type());
        header.put("description", entry.description());
        header.put("updated", entry.updated());

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setWidth(4096);
        String yaml = new Yaml(options).dump(header).stripTrailing();
        return "---\n" + yaml + "\n---\n\n" + entry.body().strip() + "\n";
    }

    /**
     * 解析主题文件 Markdown 原文为结构化条目（兼容无 frontmatter 历史文件与超大正文截断）
     */
    static Optional<Entry> decodeTopic(String rawContent, String slug, String scope) {
        String raw = stripBom(rawContent);
        List<String> lines = raw.lines().toList();

        // 1. 无 frontmatter 声明头时整篇作为 feedback 正文兜底
        if (lines.isEmpty() || !"---".equals(lines.getFirst().strip())) {
            String body = boundedBody(raw.strip());
            return body.isEmpty()
                    ? Optional.empty()
                    : Optional.of(new Entry(slug, scope, MemoryType.FEEDBACK.wire(), slug, oneLine(body, 120), body, ""));
        }

        // 2. 定位 frontmatter 结束边界并限制头部长度
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return Optional.empty();
        }
        String headerText = String.join("\n", lines.subList(1, end));
        if (headerText.length() > MAX_FRONTMATTER_CHARS) {
            return Optional.empty();
        }

        // 3. 安全解析 YAML 元数据并拼装正文
        Map<?, ?> values = parseYaml(headerText);
        String name = stringField(values.get("name"), slug);
        MemoryType type = parseTypeLenient(stringField(values.get("type"), ""));
        String description = stringField(values.get("description"), "");
        String updated = formatDateField(values.get("updated"));
        String body = boundedBody(String.join("\n", lines.subList(end + 1, lines.size())).strip());
        if (description.isEmpty()) {
            description = oneLine(body, 120);
        }
        return Optional.of(new Entry(slug, scope, type.wire(), name, description, body, updated));
    }

    /**
     * 将有序条目列表渲染为 MEMORY.md 索引文件全文
     */
    static String renderIndex(List<Entry> entries) {
        StringBuilder out = new StringBuilder(INDEX_HEADER);
        out.append('\n');
        for (Entry entry : entries) {
            out.append(formatIndexLine(entry)).append('\n');
        }
        return out.toString();
    }

    /**
     * 解析并按行数与字符上限裁剪 MEMORY.md 原文，构造注入提示词的索引视图
     */
    static IndexView parseIndexView(String rawContent) {
        String raw = stripBom(rawContent).replace("\r\n", "\n").replace('\r', '\n').strip();
        if (raw.isEmpty()) {
            return new IndexView("", false, 0);
        }
        int entryCount = (int) raw.lines().filter(line -> line.stripLeading().startsWith("- ")).count();
        return truncateIndex(raw, entryCount);
    }

    private static String stripBom(String raw) {
        return raw.startsWith("\uFEFF") ? raw.substring(1) : raw;
    }

    // 格式化 MEMORY.md 中的单条索引行，过长时按字数截断且不劈断 UTF-16 代理对
    private static String formatIndexLine(Entry entry) {
        String title = oneLine(entry.title(), 60);
        String desc = oneLine(entry.description(), 100);
        String detail = desc.isEmpty() || desc.equals(title) ? title : title + " — " + desc;
        String line = "- [" + entry.slug() + "] (" + entry.type() + ") " + detail;
        if (line.length() <= MemoryStore.MAX_INDEX_ENTRY_CHARS) {
            return line;
        }
        int cut = MemoryStore.MAX_INDEX_ENTRY_CHARS - 1;
        if (Character.isHighSurrogate(line.charAt(cut - 1))) {
            cut--;
        }
        return line.substring(0, cut) + "…";
    }

    // 使用 SafeConstructor 并限制别名/嵌套深度，安全解析 YAML frontmatter（防 YAML 炸弹）
    private static Map<?, ?> parseYaml(String headerText) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(20);
        options.setCodePointLimit(MAX_FRONTMATTER_CHARS);
        try {
            Object loaded = new Yaml(new SafeConstructor(options)).load(headerText);
            return loaded instanceof Map<?, ?> map ? map : Map.of();
        } catch (YAMLException e) {
            return Map.of();
        }
    }

    // 宽松解析记忆类型：识别不了或为空时默认归到 feedback，避免老文件被整篇丢弃
    private static MemoryType parseTypeLenient(String raw) {
        if (raw == null || raw.isBlank()) {
            return MemoryType.FEEDBACK;
        }
        try {
            return MemoryType.parse(raw);
        } catch (IllegalArgumentException e) {
            return MemoryType.FEEDBACK;
        }
    }

    // 把 YAML 里的任意标量值转成去空白字符串，缺失或纯空白时回退默认值
    private static String stringField(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).strip();
        return text.isEmpty() ? fallback : text;
    }

    // 把 SnakeYAML 解析出来的 Date 对象转成 UTC 的 yyyy-MM-dd 日期串
    private static String formatDateField(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Date date) {
            return date.toInstant().atZone(ZoneOffset.UTC).toLocalDate().toString();
        }
        return String.valueOf(value).strip();
    }

    // 对超长主题正文按字符上限截断，并附截断提示避免单条记忆撑爆上下文
    private static String boundedBody(String body) {
        if (body.length() <= MemoryStore.MAX_BODY_CHARS) {
            return body;
        }
        int end = MemoryStore.MAX_BODY_CHARS;
        if (Character.isHighSurrogate(body.charAt(end - 1))) {
            end--;
        }
        return body.substring(0, end) + "\n…（记忆正文过长，已截断）";
    }

    // 依次按行数上限和字符上限裁剪索引文本，超限时在末尾补上检索提示
    private static IndexView truncateIndex(String raw, int entryCount) {
        String lineClipped = clipIndexLines(raw);
        String charClipped = clipIndexChars(lineClipped);
        boolean truncated = lineClipped != raw || charClipped != lineClipped;
        String text = truncated
                ? charClipped.stripTrailing() + "\n…（记忆索引已截断，可用 read_memory 检索）"
                : charClipped;
        return new IndexView(text, truncated, entryCount);
    }

    // 按最大行数上限截断索引
    private static String clipIndexLines(String raw) {
        String[] lines = raw.split("\n", -1);
        if (lines.length <= MemoryStore.MAX_INDEX_LINES) return raw;
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < MemoryStore.MAX_INDEX_LINES; i++) {
            if (i > 0) joined.append('\n');
            joined.append(lines[i]);
        }
        return joined.toString();
    }

    // 按最大字符上限截断索引，优先对齐到最近的换行符，避免把一条索引腰斩
    private static String clipIndexChars(String text) {
        if (text.length() <= MemoryStore.MAX_INDEX_CHARS) return text;
        int end = MemoryStore.MAX_INDEX_CHARS;
        int lineBreak = text.lastIndexOf('\n', end);
        if (lineBreak > MemoryStore.MAX_INDEX_CHARS / 2) {
            end = lineBreak;
        } else if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}
