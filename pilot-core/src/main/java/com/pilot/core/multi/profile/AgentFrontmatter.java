package com.pilot.core.multi.profile;

import com.pilot.core.util.Frontmatter;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 代理定义文件（<name>.md）头部 YAML frontmatter 解析器
 * <p>
 * 仅接受白名单内的字段键；语法错误、未知键或取值非法一律抛出 IllegalArgumentException，
 * 由 AgentProfileCatalog 捕获并记入无效条目，避免半解析角色进入派发。
 */
final class AgentFrontmatter {

    private static final List<String> KEYS = List.of("name", "description", "tools", "files", "deny-files",
            "commands", "deny-commands", "writable", "model", "isolation", "max-steps");
    private static final Set<String> LIST_KEYS = Set.of("tools", "files", "deny-files", "commands", "deny-commands");
    private static final Set<String> SCALAR_TEXT_KEYS = Set.of("name", "description", "model", "isolation");
    private static final Pattern YAML_NULL = Pattern.compile("^(?:~|null|Null|NULL|)$");
    private static final Pattern BLOCK_SCALAR_HEADER = Pattern.compile("^[|>][+-]?\\d*[+-]?(?:\\s+#.*)?$");
    private static final int MAX_DESCRIPTION_CHARS = 500;
    private static final int MAX_HEADER_CHARS = Frontmatter.MAX_HEADER_CHARS;

    private AgentFrontmatter() {
    }

    /**
     * frontmatter 各键解析结果与剥离声明头后的角色提示词正文
     */
    @Getter
    static class Parsed {
        private final String name; // 可选名称声明（须与文件名一致）
        private final String description; // 触发描述（必填）
        private final List<String> tools; // 允许的工具白名单
        private final List<String> files; // 可读文件白名单
        private final List<String> denyFiles; // 禁止访问文件黑名单
        private final List<String> commands; // 允许执行的命令白名单
        private final List<String> denyCommands; // 禁止执行的命令黑名单
        private final boolean writable; // 是否声明可写
        private final String model; // 可选指定模型
        private final String isolation; // 隔离方式（none / worktree / 空串）
        private final int maxSteps; // 可选步数上限（0 表示未指定）
        private final String body; // 角色提示词正文

        Parsed(String name, String description, List<String> tools, List<String> files, List<String> denyFiles,
               List<String> commands, List<String> denyCommands, boolean writable, String model, String isolation,
               int maxSteps, String body) {
            this.name = name;
            this.description = description;
            this.tools = tools;
            this.files = files;
            this.denyFiles = denyFiles;
            this.commands = commands;
            this.denyCommands = denyCommands;
            this.writable = writable;
            this.model = model;
            this.isolation = isolation;
            this.maxSteps = maxSteps;
            this.body = body;
        }
    }

    /**
     * 解析代理定义全文；缺少分隔符、未知键、重复键或字段非法时抛出 IllegalArgumentException
     */
    static Parsed parse(String text) {
        Frontmatter.Split split = Frontmatter.split(text, "代理定义");
        String header = preprocessHeader(split.headerLines());
        Checks.isTrue(header.length() <= MAX_HEADER_CHARS, "frontmatter 超过 " + MAX_HEADER_CHARS + " 字符上限");

        // 1. 解析 YAML 映射并校验字段白名单
        Map<?, ?> values = parseYamlMap(header);
        for (Object rawKey : values.keySet()) {
            String key = String.valueOf(rawKey);
            Checks.isTrue(KEYS.contains(key),
                    "不支持的键：" + key + "（只支持 " + String.join(" / ", KEYS) + "）");
        }

        // 2. 校验基础标量字段（name 可选但不可为空，description 必填且限长）
        String name = stringValue(values, "name");
        Checks.isTrue(!values.containsKey("name") || (name != null && !name.isEmpty()),
                "name 为空（以文件名为准，可不写）");
        String description = stringValue(values, "description");
        Checks.isTrue(values.containsKey("description"), "缺少 description（必填）");
        Checks.isTrue(description != null && !description.isEmpty(),
                "description 必填：模型靠它判断何时引用该代理");
        Checks.isTrue(description.length() <= MAX_DESCRIPTION_CHARS,
                "description 超过 " + MAX_DESCRIPTION_CHARS + " 字符上限（当前 " + description.length() + "）");

        // 3. 解析权限清单与可选运行时扩展字段
        List<String> tools = listValue(values.get("tools"), "tools");
        List<String> files = listValue(values.get("files"), "files");
        List<String> denyFiles = listValue(values.get("deny-files"), "deny-files");
        List<String> commands = listValue(values.get("commands"), "commands");
        List<String> denyCommands = listValue(values.get("deny-commands"), "deny-commands");
        boolean writable = parseWritable(values.get("writable"));
        String model = stringValue(values, "model");
        String isolation = parseIsolation(values.get("isolation"));
        int maxSteps = parseMaxSteps(values.get("max-steps"));

        return new Parsed(name, description, tools, files, denyFiles, commands, denyCommands, writable,
                model == null ? "" : model, isolation, maxSteps, split.body());
    }

    // 用 SnakeYAML SafeConstructor + StringOnlyResolver 安全解析头段，禁掉自定义类型构造与隐式类型转换
    private static Map<?, ?> parseYamlMap(String header) {
        var options = Frontmatter.loaderOptions(MAX_HEADER_CHARS);
        var dumper = new DumperOptions();

        // 强制以纯文本标量解析，避免 YAML 把 yes/no/数字偷偷转成 Boolean/Integer 破坏后续统一校验
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options), new Representer(dumper), dumper, options,
                    new StringOnlyResolver()).load(header);
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("frontmatter YAML 无效：" + failure.getMessage());
        }
        if (loaded == null) {
            return Map.of();
        }
        Checks.isTrue(loaded instanceof Map<?, ?>, "frontmatter 必须是字段映射");
        return (Map<?, ?>) loaded;
    }

    /**
     * 禁用 YAML 1.1 隐式布尔/数字/日期转换，避免 yes/no/on/off 在列表或文本字段里被改写
     */
    private static class StringOnlyResolver extends Resolver {
        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.NULL, YAML_NULL, "~nN\0");
        }
    }

    /**
     * 预处理 frontmatter 行：
     * 1) 保留多行块标量内部文本原样不动；
     * 2) 兼容未加引号且含 ": " 的单行文本值；
     * 3) 兼容未加引号且以 * 开头的列表 glob，避免被 YAML 误判为别名。
     */
    private static String preprocessHeader(List<String> headerLines) {
        StringBuilder out = new StringBuilder();
        String currentKey = null;
        int blockScalarIndent = -1;

        for (int i = 0; i < headerLines.size(); i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = headerLines.get(i);
            int indent = leadingSpaces(line);
            String trimmed = line.strip();

            // 块标量内部行原样透传，直到缩进回退到声明层或更外层
            if (blockScalarIndent >= 0 && (trimmed.isEmpty() || indent > blockScalarIndent)) {
                out.append(line);
                continue;
            }
            blockScalarIndent = -1;
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.append(line);
                continue;
            }
            int colon = indent == 0 && !trimmed.startsWith("- ") ? line.indexOf(':') : -1;
            if (colon > 0) {
                currentKey = line.substring(0, colon).strip();
                String rawValue = line.substring(colon + 1).strip();
                boolean blockScalar = BLOCK_SCALAR_HEADER.matcher(rawValue).matches();
                blockScalarIndent = blockScalar ? indent : -1;
                out.append(blockScalar ? line : preprocessKeyLine(line, colon, currentKey, rawValue));
                continue;
            }
            if (trimmed.startsWith("- ") && currentKey != null && LIST_KEYS.contains(currentKey)) {
                out.append(preprocessListItemLine(line, trimmed));
                continue;
            }
            out.append(line);
        }
        return out.toString();
    }

    // 预处理顶层 key: value 行，给裸写的 ": " 描述文本和 * 开头 glob 通配符补单引号防 YAML 语法报错
    private static String preprocessKeyLine(String line, int colon, String key, String rawValue) {
        // 1. 标量文本键（如 description）里含 ": " 时不加引号会被 YAML 当成嵌套映射，顺手包上单引号
        if (SCALAR_TEXT_KEYS.contains(key)) {
            if (!rawValue.isEmpty() && !isQuoted(rawValue) && rawValue.contains(": ")) {
                return line.substring(0, colon + 1) + " " + singleQuote(rawValue);
            }
            return line;
        }
        if (!LIST_KEYS.contains(key) || rawValue.isEmpty() || isQuoted(rawValue)) {
            return line;
        }

        // 2. 列表键里的 * 开头通配符（如 *.java）在 YAML 里会被当成别名引用，给流式数组项和单值都补单引号
        String valueNoComment = stripInlineComment(rawValue);
        if (valueNoComment.startsWith("[") && valueNoComment.endsWith("]")) {
            String inner = valueNoComment.substring(1, valueNoComment.length() - 1);
            if (!inner.contains("*")) {
                return line;
            }
            List<String> parts = splitFlowItems(inner).stream().map(part -> {
                String s = part.strip();
                return s.startsWith("*") ? singleQuote(s) : s;
            }).toList();
            return line.substring(0, colon + 1) + " [" + String.join(", ", parts) + "]";
        }
        if (valueNoComment.startsWith("*")) {
            return line.substring(0, colon + 1) + " " + singleQuote(valueNoComment);
        }
        return line;
    }

    // 预处理块级列表项（- *.java），避免以 * 开头的路径模式被 YAML 当别名解析
    private static String preprocessListItemLine(String line, String trimmed) {
        String item = stripInlineComment(trimmed.substring(2).strip());
        if (item.startsWith("*")) {
            int dashEnd = line.indexOf("- ") + 2;
            return line.substring(0, dashEnd) + singleQuote(item);
        }
        return line;
    }

    private static int leadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    private static boolean isQuoted(String value) {
        return value.startsWith("'") || value.startsWith("\"");
    }

    /**
     * 剥离引号外的 YAML 行内注释（# 前须有空白）
     */
    private static String stripInlineComment(String value) {
        // 跟踪单/双引号状态与转义符，只截断引号外面且前面有空白的 # 注释
        char quote = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quote == '"' && c == '\\' && i + 1 < value.length()) {
                i++;
                continue;
            }
            if (quote != 0 && c == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '#' && i > 0 && Character.isWhitespace(value.charAt(i - 1))) {
                return value.substring(0, i).stripTrailing();
            }
        }
        return value;
    }

    /**
     * 按引号外的逗号拆分 YAML 流式数组项，避免破坏引号内的逗号
     */
    private static List<String> splitFlowItems(String inner) {
        // 状态机逐字扫描：仅在未进入引号时按逗号切片，保留双引号内转义字符
        List<String> result = new ArrayList<>();
        int start = 0;
        char quote = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (quote == '"' && c == '\\' && i + 1 < inner.length()) {
                i++;
                continue;
            }
            if (quote != 0 && c == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == ',') {
                result.add(inner.substring(start, i));
                start = i + 1;
            }
        }
        result.add(inner.substring(start));
        return result;
    }

    private static String singleQuote(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String stringValue(Map<?, ?> values, String key) {
        Object value = values.get(key);
        if (value == null) {
            return null;
        }
        Checks.isTrue(value instanceof String, key + " 必须是文本");
        return ((String) value).strip();
    }

    /**
     * 兼容 YAML 列表与逗号分隔文本；仅按逗号拆分以保留带空格的命令前缀（如 mvn test）
     */
    private static List<String> listValue(Object raw, String key) {
        if (raw == null) return List.of();
        List<String> items;
        if (raw instanceof List<?> list) {
            items = parseListEntries(list, key);
        } else if (raw instanceof String text) {
            items = parseCommaSeparated(text);
        } else {
            throw new IllegalArgumentException(key + " 必须是列表或逗号分隔文本");
        }
        Checks.isTrue(items.stream().distinct().count() == items.size(), key + " 存在重复项：" + raw);
        return List.copyOf(items);
    }

    private static List<String> parseListEntries(List<?> list, String key) {
        List<String> items = new ArrayList<>();
        for (Object entry : list) {
            if (entry == null) continue;
            Checks.isTrue(entry instanceof String, key + " 的元素必须是文本：" + entry);
            String item = ((String) entry).strip();
            if (!item.isEmpty()) items.add(item);
        }
        return items;
    }

    private static List<String> parseCommaSeparated(String text) {
        List<String> items = new ArrayList<>();
        for (String part : text.split("[,，]")) {
            String item = part.strip();
            if (!item.isEmpty()) items.add(item);
        }
        return items;
    }

    // 解析 writable 布尔开关，兼容 true/yes/1 与 false/no/0，默认只读
    private static boolean parseWritable(Object raw) {
        if (raw == null) {
            return false;
        }
        Checks.isTrue(raw instanceof String, "writable 只接受 true/false：" + raw);
        String text = ((String) raw).strip().toLowerCase(Locale.ROOT);
        return switch (text) {
            case "true", "yes", "1" -> true;
            case "false", "no", "0", "" -> false;
            default -> throw new IllegalArgumentException("writable 只接受 true/false：" + raw);
        };
    }

    // 解析 isolation 隔离模式，只放行空串、none 或 worktree
    private static String parseIsolation(Object raw) {
        if (raw == null) {
            return "";
        }
        Checks.isTrue(raw instanceof String, "isolation 只接受 none 或 worktree：" + raw);
        String text = ((String) raw).strip().toLowerCase(Locale.ROOT);
        return switch (text) {
            case "", "none", "worktree" -> text;
            default -> throw new IllegalArgumentException("isolation 只接受 none 或 worktree：" + raw);
        };
    }

    // 解析可选 max-steps 步数上限（未填返回 0 表示走默认，填了则必须落在 2–60 之间）
    private static int parseMaxSteps(Object raw) {
        if (raw == null) {
            return 0;
        }
        Checks.isTrue(raw instanceof String, "max-steps 必须是 2 到 60 之间的整数：" + raw);
        String text = ((String) raw).strip();
        if (text.isEmpty()) {
            return 0;
        }

        // 转整数并卡住 2–60 合理区间，防止子代理步数设成 0 或无限大失控
        int parsed;
        try {
            parsed = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("max-steps 必须是 2 到 60 之间的整数：" + raw);
        }
        Checks.isTrue(parsed >= 2 && parsed <= 60, "max-steps 必须是 2 到 60 之间的整数：" + raw);
        return parsed;
    }
}
