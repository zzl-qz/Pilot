package com.pilot.core.prompt;

import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提示词模板加载、frontmatter 解析与变量插值协作者
 * <p>
 * 外部目录存在覆盖文件时实时读盘以便调优，缺失时回落并缓存不可变的 classpath 资源；
 * frontmatter 与变量缺失一律快速失败，防止破损提示词静默进入模型。
 */
class PromptTemplateLoader {

    private static final String CLASSPATH_ROOT = "prompts/"; // classpath 模板根目录
    private static final String SUFFIX = ".md"; // 模板文件扩展名
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}"); // {{name}} 占位符
    private static final Pattern TOOL_LIST_SEP = Pattern.compile("[,，]"); // frontmatter 工具列表分隔符

    private final Path externalDir; // 外部覆盖目录，null 表示仅读 classpath
    private final Map<String, String> cache = new ConcurrentHashMap<>(); // classpath 模板原文缓存

    /**
     * frontmatter 解析结果：声明的依赖工具集与去掉声明头后的正文
     */
    @Getter
    static class Parsed {
        private final Set<String> requires; // 段落声明的必需工具集合
        private final String body; // 去除 frontmatter 后的模板正文

        Parsed(Set<String> requires, String body) {
            this.requires = requires;
            this.body = body;
        }
    }

    PromptTemplateLoader(Path externalDir) {
        this.externalDir = externalDir;
    }

    /**
     * 读取模板原文（外部目录优先且不缓存，缺失时回落 classpath 缓存）
     */
    String get(String name) {
        requireValidName(name);
        if (externalDir == null) return cache.computeIfAbsent(name, this::readClasspath);
        Path file = externalDir.resolve(name + SUFFIX);
        if (Files.isRegularFile(file)) return readFile(file);
        return cache.computeIfAbsent(name, this::readClasspath);
    }

    /**
     * 解析模板头部 frontmatter（仅支持 requires 键）；无声明头时原文即正文，格式非法立即抛异常
     */
    static Parsed parseFrontmatter(String name, String template) {
        String text = template == null ? "" : template;
        List<String> lines = text.lines().toList();
        if (lines.isEmpty() || !"---".equals(lines.get(0).strip())) {
            return new Parsed(Set.of(), text);
        }

        // 1. 定位结束分隔符 ---
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        Checks.isTrue(end >= 0, "提示词 " + name + " 的 frontmatter 缺少结束分隔符 ---");

        // 2. 逐行校验并提取 requires 工具列表
        Set<String> requires = new LinkedHashSet<>();
        for (int i = 1; i < end; i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            Checks.isTrue(colon >= 0, "提示词 " + name + " 的 frontmatter 行无法解析：" + line);
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            Checks.isTrue("requires".equals(key),
                    "提示词 " + name + " 的 frontmatter 不支持的键：" + key + "（只支持 requires）");
            requires.addAll(toolList(value));
        }

        String body = String.join("\n", lines.subList(end + 1, lines.size()));
        return new Parsed(Set.copyOf(requires), body);
    }

    /**
     * 替换模板中的 {{var}} 占位符，任一引用变量未提供时立即失败
     */
    static String interpolate(String name, String template, Map<String, String> variables) {
        Matcher matcher = VARIABLE.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 64);
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = Checks.isNotNull(variables == null ? null : variables.get(key),
                    "提示词 " + name + " 引用了未提供的变量 {{" + key + "}}；已提供：" + keys(variables));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * 从系统属性或环境变量解析外部提示词目录；未配置返回 null，目录不存在抛异常
     */
    static Path configuredDir() {
        String configured = System.getProperty(PromptLibrary.DIR_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(PromptLibrary.DIR_ENV);
        }
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path dir = Path.of(configured.strip()).toAbsolutePath().normalize();
        Checks.isTrue(Files.isDirectory(dir), () -> new IllegalStateException(
                "提示词目录不存在：" + dir + "（来自系统属性 " + PromptLibrary.DIR_PROPERTY
                        + " 或环境变量 " + PromptLibrary.DIR_ENV + "）"));
        return dir;
    }

    /**
     * 解析 frontmatter 里的 requires 列表（兼容带方括号与裸逗号分隔两种写法）
     */
    private static List<String> toolList(String value) {
        String list = value.strip();
        Checks.isTrue(list.startsWith("[") == list.endsWith("]"), "frontmatter requires 列表括号不成对：" + value);
        if (list.startsWith("[")) {
            list = list.substring(1, list.length() - 1);
        }
        return Arrays.stream(TOOL_LIST_SEP.split(list))
                .map(String::strip)
                .filter(item -> !item.isEmpty())
                .toList();
    }

    private static String keys(Map<String, String> variables) {
        return variables == null || variables.isEmpty() ? "（空）" : String.join(", ", variables.keySet());
    }

    /**
     * 防路径穿越：模板名不能为空，也不允许带 .. 或以斜杠开头
     */
    private static void requireValidName(String name) {
        Checks.isNotBlank(name, "提示词名字不能为空");
        Checks.isTrue(!name.contains("..") && !name.startsWith("/") && !name.startsWith("\\"),
                "非法的提示词名字：" + name);
    }

    /**
     * 从打包后的 classpath prompts/ 目录读取模板全文，缺资源直接抛错暴露打包问题
     */
    private String readClasspath(String name) {
        String resource = CLASSPATH_ROOT + name + SUFFIX;
        try (InputStream in = PromptLibrary.class.getClassLoader().getResourceAsStream(resource)) {
            Checks.isTrue(in != null, () -> new IllegalStateException(
                    "找不到提示词资源 " + resource + "；确认它位于 pilot-core/src/main/resources/prompts 并且已打包"));
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词资源失败：" + resource, e);
        }
    }

    /**
     * 读取外部覆盖目录里的 UTF-8 提示词文件
     */
    private static String readFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词文件失败：" + file, e);
        }
    }
}
