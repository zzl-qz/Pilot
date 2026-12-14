package com.pilot.core.skill;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import com.pilot.core.util.Frontmatter;
import com.pilot.kit.util.Checks;

/** 标准 YAML frontmatter；扩展元数据可以保留，但不会提升工具权限或执行代码。 */
final class SkillFrontmatter {
    private static final Pattern COMMAND = Pattern.compile("^/[a-z][a-z0-9_-]{0,31}$");
    // 接受生态中略长于规范建议的描述，仍保留明确的上下文上限。
    private static final int MAX_DESCRIPTION_CHARS = 2048;
    private static final int MAX_HEADER_CHARS = 16384;

    private SkillFrontmatter() {
    }

    record Parsed(String name, String description, String command, String argumentHint, List<String> allowedTools,
        List<String> requires, List<String> requiresOptional, boolean eager, String body) {
    }

    static Parsed parse(String text) {
        Frontmatter.Split split = Frontmatter.split(text, "SKILL.md");
        String header = String.join("\n", split.headerLines());
        Checks.isTrue(header.length() <= MAX_HEADER_CHARS,
            () -> new IllegalArgumentException("frontmatter 超过 16384 字符上限"));
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(Frontmatter.loaderOptions(MAX_HEADER_CHARS))).load(header);
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("frontmatter YAML 无效：" + failure.getMessage());
        }
        if (loaded == null) {
            loaded = Map.of();
        }
        Checks.isTrue(loaded instanceof Map<?, ?>, () -> new IllegalArgumentException("frontmatter 必须是字段映射"));
        Map<?, ?> values = (Map<?, ?>)loaded;
        String name = string(values, "name", false);
        Checks.isTrue(!values.containsKey("name") || (name != null && !name.isBlank()),
            () -> new IllegalArgumentException("name 不能为空"));
        String description = string(values, "description", true);
        Checks.isTrue(description.length() <= MAX_DESCRIPTION_CHARS,
            () -> new IllegalArgumentException("description 超过 2048 字符上限"));
        String command = string(values, "command", false);
        Checks.isTrue(command == null || COMMAND.matcher(command).matches(),
            () -> new IllegalArgumentException("command 必须是 / 加小写连字符词"));
        Object hint = values.get("argument-hint");
        // 兼容 Pilot 原有未加引号的 [参数] 写法，标准 YAML 中它是列表。
        String argumentHint = hint instanceof List<?> list ? "[" + String.join(", ", strings(list)) + "]"
            : string(values, "argument-hint", false);
        Object allowed = values.get("allowed-tools");
        List<String> tools = allowed instanceof List<?> list ? strings(list) : allowed == null ? List.of() : Arrays
            .stream(string(values, "allowed-tools", true).split("[,，\\s]+")).filter(value -> !value.isBlank()).toList();
        Checks.isTrue(tools.stream().distinct().count() == tools.size(),
            () -> new IllegalArgumentException("allowed-tools 存在重复项"));
        // 契约声明：插件依赖的是契约，不是核心版本号。缺必需契约不加载，缺可选契约降级加载。
        List<String> requires = contractList(values.get("requires"));
        List<String> requiresOptional = contractList(values.get("requires-optional"));
        for (String reference : requires) {
            Checks.isTrue(!requiresOptional.contains(reference),
                () -> new IllegalArgumentException("契约 " + reference + " 不能同时出现在 requires 与 requires-optional"));
        }
        boolean eager = bool(values, "eager");
        return new Parsed(name, description, command, argumentHint, List.copyOf(tools), requires, requiresOptional,
            eager, split.body());
    }

    private static boolean bool(Map<?, ?> values, String key) {
        Object value = values.get(key);
        if (value == null) {
            return false;
        }
        Checks.isTrue(value instanceof Boolean, () -> new IllegalArgumentException(key + " 必须是布尔值"));
        return (Boolean)value;
    }

    /** 契约清单既接受列表也接受逗号分隔文本，与 allowed-tools 的两种写法保持一致。 */
    private static List<String> contractList(Object value) {
        if (value == null) {
            return List.of();
        }
        List<String> items = value instanceof List<?> list ? strings(list)
            : Arrays.stream(String.valueOf(value).split("[,，\\s]+")).filter(item -> !item.isBlank()).toList();
        Checks.isTrue(items.stream().distinct().count() == items.size(),
            () -> new IllegalArgumentException("requires 存在重复项"));
        return List.copyOf(items);
    }

    private static String string(Map<?, ?> values, String key, boolean required) {
        Object value = values.get(key);
        Checks.isTrue(value == null || value instanceof String, () -> new IllegalArgumentException(key + " 必须是文本"));
        String result = value == null ? null : ((String)value).strip();
        if (result == null || result.isEmpty()) {
            Checks.isTrue(!required, () -> new IllegalArgumentException("缺少 " + key + "（必填）"));
            return null;
        }
        return result;
    }

    private static List<String> strings(List<?> values) {
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            Checks.isTrue(value instanceof String && !((String)value).isBlank(),
                () -> new IllegalArgumentException("列表项必须是非空文本"));
            String text = (String)value;
            result.add(text.strip());
        }
        return result;
    }
}
