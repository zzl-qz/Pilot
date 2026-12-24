package com.pilot.core.skill;

import com.pilot.core.util.Frontmatter;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * SKILL.md 头部标准 YAML frontmatter 解析器；扩展元数据可以保留，但不会提升工具权限或执行代码
 */
final class SkillFrontmatter {

    private static final Pattern COMMAND = Pattern.compile("^/[a-z][a-z0-9_-]{0,31}$"); // 快捷指令格式（/ 开头小写词）
    private static final int MAX_DESCRIPTION_CHARS = 2048; // 接受略长于建议的生态描述，仍保留上下文上限
    private static final int MAX_HEADER_CHARS = Frontmatter.MAX_HEADER_CHARS; // YAML 头部最大字符数上限

    private SkillFrontmatter() {
    }

    /**
     * SKILL.md frontmatter 各字段与正文解析结果
     */
    @Getter
    static class Parsed {
        private final String name; // 可选名称声明（须与目录名一致）
        private final String description; // 触发描述（必填）
        private final String command; // 可选快捷指令（如 /review）
        private final String argumentHint; // 可选参数提示
        private final List<String> allowedTools; // 声明使用的工具列表（仅展示）
        private final List<String> requires; // 必需契约列表
        private final List<String> requiresOptional; // 可选契约列表
        private final boolean eager; // 是否声明默认常驻目录
        private final String body; // 技能指引正文

        /**
         * 封装解析完成的 frontmatter 字段和正文
         */
        Parsed(String name, String description, String command, String argumentHint, List<String> allowedTools,
               List<String> requires, List<String> requiresOptional, boolean eager, String body) {
            this.name = name;
            this.description = description;
            this.command = command;
            this.argumentHint = argumentHint;
            this.allowedTools = allowedTools;
            this.requires = requires;
            this.requiresOptional = requiresOptional;
            this.eager = eager;
            this.body = body;
        }
    }

    /**
     * 拆分并校验 SKILL.md 的 YAML 头部与正文；任一字段不合规直接抛 IllegalArgumentException
     */
    static Parsed parse(String text) {
        Frontmatter.Split split = Frontmatter.split(text, "SKILL.md");
        String header = String.join("\n", split.headerLines());
        Checks.isTrue(header.length() <= MAX_HEADER_CHARS, "frontmatter 超过 " + MAX_HEADER_CHARS + " 字符上限");

        // 1. 解析受限 YAML 映射（禁用不安全类型构造与重复键）
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(Frontmatter.loaderOptions(MAX_HEADER_CHARS))).load(header);
        } catch (YAMLException failure) {
            throw new IllegalArgumentException("frontmatter YAML 无效：" + failure.getMessage());
        }
        if (loaded == null) {
            loaded = Map.of();
        }
        Checks.isTrue(loaded instanceof Map<?, ?>, "frontmatter 必须是字段映射");
        Map<?, ?> values = (Map<?, ?>) loaded;

        // 2. 校验基础元信息与快捷指令格式
        String name = string(values, "name", false);
        Checks.isTrue(!values.containsKey("name") || (name != null && !name.isBlank()), "name 不能为空");
        String description = string(values, "description", true);
        Checks.isTrue(description.length() <= MAX_DESCRIPTION_CHARS, "description 超过 2048 字符上限");
        String command = string(values, "command", false);
        Checks.isTrue(command == null || COMMAND.matcher(command).matches(), "command 必须是 / 加小写连字符词");

        // 兼容 Pilot 原有未加引号的 [参数] 写法（标准 YAML 中会被解析为单元素/多元素列表）
        Object hint = values.get("argument-hint");
        String argumentHint = hint instanceof List<?> list
                ? "[" + String.join(", ", strings(list)) + "]"
                : string(values, "argument-hint", false);

        // 3. 解析工具清单、契约声明与常驻标记
        Object allowed = values.get("allowed-tools");
        List<String> tools = allowed instanceof List<?> list
                ? strings(list)
                : allowed == null
                        ? List.of()
                        : Arrays.stream(string(values, "allowed-tools", true).split("[,，\\s]+"))
                                .filter(value -> !value.isBlank())
                                .toList();
        Checks.isTrue(tools.stream().distinct().count() == tools.size(), "allowed-tools 存在重复项");

        List<String> requires = contractList(values.get("requires"));
        List<String> requiresOptional = contractList(values.get("requires-optional"));
        for (String reference : requires) {
            Checks.isTrue(!requiresOptional.contains(reference),
                    "契约 " + reference + " 不能同时出现在 requires 与 requires-optional");
        }
        boolean eager = bool(values, "eager");

        return new Parsed(name, description, command, argumentHint, List.copyOf(tools), requires, requiresOptional,
                eager, split.body());
    }

    /**
     * 读取可选布尔字段；缺省当 false，类型不对就报错
     */
    private static boolean bool(Map<?, ?> values, String key) {
        Object value = values.get(key);
        if (value == null) {
            return false;
        }
        Checks.isTrue(value instanceof Boolean, key + " 必须是布尔值");
        return (Boolean) value;
    }

    /**
     * 契约清单同时接受列表与逗号/空白分隔文本，与 allowed-tools 写法保持一致
     */
    private static List<String> contractList(Object value) {
        if (value == null) {
            return List.of();
        }
        List<String> items = value instanceof List<?> list
                ? strings(list)
                : Arrays.stream(String.valueOf(value).split("[,，\\s]+"))
                        .filter(item -> !item.isBlank())
                        .toList();
        Checks.isTrue(items.stream().distinct().count() == items.size(), "requires 存在重复项");
        return List.copyOf(items);
    }

    /**
     * 读取字符串字段并去掉首尾空白；必填项为空时直接拦截
     */
    private static String string(Map<?, ?> values, String key, boolean required) {
        Object value = values.get(key);
        Checks.isTrue(value == null || value instanceof String, key + " 必须是文本");
        String result = value == null ? null : ((String) value).strip();
        if (result == null || result.isEmpty()) {
            Checks.isTrue(!required, "缺少 " + key + "（必填）");
            return null;
        }
        return result;
    }

    /**
     * 把 YAML 列表逐项校验并提取为非空字符串列表
     */
    private static List<String> strings(List<?> values) {
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            Checks.isTrue(value instanceof String && !((String) value).isBlank(), "列表项必须是非空文本");
            result.add(((String) value).strip());
        }
        return result;
    }
}
