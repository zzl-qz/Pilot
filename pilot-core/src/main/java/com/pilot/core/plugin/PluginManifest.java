package com.pilot.core.plugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 插件五件套目录包清单（{@code plugin.json}）：声明插件标识、元信息、默认启用态及各组件相对路径。
 */
public record PluginManifest(String id, String name, String version, String description, String author, boolean enabled,
    Components components) {

    public static final String FILE_NAME = "plugin.json";
    public static final long MAX_MANIFEST_BYTES = 128L * 1024;
    public static final Pattern VALID_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");

    /**
     * 插件包内六类组件的相对路径约定（默认 {@code skills/}、{@code agents/}、{@code rules/}、
     * {@code mcp.json}、{@code hooks.json}、{@code tools/}）。
     */
    public record Components(String skillsDir, String agentsDir, String rulesDir, String mcpConfig, String hooksConfig,
        String toolsDir) {

        private static final String DEFAULT_SKILLS = "skills";
        private static final String DEFAULT_AGENTS = "agents";
        private static final String DEFAULT_RULES = "rules";
        private static final String DEFAULT_MCP = "mcp.json";
        private static final String DEFAULT_HOOKS = "hooks.json";
        private static final String DEFAULT_TOOLS = "tools";

        public static final Components DEFAULT =
            new Components(DEFAULT_SKILLS, DEFAULT_AGENTS, DEFAULT_RULES, DEFAULT_MCP, DEFAULT_HOOKS, DEFAULT_TOOLS);

        public Components {
            skillsDir = normalizeRelativePath(skillsDir, DEFAULT_SKILLS);
            agentsDir = normalizeRelativePath(agentsDir, DEFAULT_AGENTS);
            rulesDir = normalizeRelativePath(rulesDir, DEFAULT_RULES);
            mcpConfig = normalizeRelativePath(mcpConfig, DEFAULT_MCP);
            hooksConfig = normalizeRelativePath(hooksConfig, DEFAULT_HOOKS);
            toolsDir = normalizeRelativePath(toolsDir, DEFAULT_TOOLS);
        }

        private static String normalizeRelativePath(String raw, String fallback) {
            String value = Copies.trimmedOr(raw, fallback).replace('\\', '/');
            while (value.startsWith("./")) {
                value = value.substring(2);
            }
            String candidate = value;
            Checks.isTrue(isSafeRelativePath(candidate),
                () -> new IllegalArgumentException("插件组件路径非法（不允许绝对路径或跨目录跳转）：" + candidate));
            return candidate;
        }

        static boolean isSafeRelativePath(String candidate) {
            if (candidate == null || candidate.isBlank()) {
                return false;
            }
            if (candidate.startsWith("/") || candidate.contains(":") || candidate.indexOf('\0') >= 0) {
                return false;
            }
            for (String segment : candidate.split("/")) {
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                    return false;
                }
            }
            return true;
        }
    }

    public PluginManifest {
        id = Copies.trimmed(id);
        String idForMessage = id;
        Checks.isTrue(isValidId(idForMessage),
            () -> new IllegalArgumentException("插件 id 非法（仅允许小写字母、数字、点、短横线、下划线，且禁止路径穿越）：" + idForMessage));
        name = Copies.trimmedOr(name, id);
        version = Copies.trimmedOr(version, "0.1.0");
        description = Copies.trimmed(description);
        author = Copies.trimmed(author);
        components = components == null ? Components.DEFAULT : components;
    }

    /** 校验插件标识是否安全可用作目录名（拒绝空白、非法字符、路径分隔符与 {@code ..}）。 */
    public static boolean isValidId(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        String trimmed = candidate.strip();
        if (!trimmed.equals(candidate) || trimmed.contains("..") || ".".equals(trimmed)) {
            return false;
        }
        return VALID_ID.matcher(trimmed).matches();
    }

    /** 从插件目录下的 {@code plugin.json} 读取并校验清单（拒绝符号链接与超大文件）。 */
    public static PluginManifest load(Path manifestFile) throws IOException {
        Checks.isNotNull(manifestFile, () -> new IllegalArgumentException("插件清单路径不能为空"));
        Checks.isTrue(!Files.isSymbolicLink(manifestFile),
            () -> new IllegalArgumentException("插件清单不允许使用符号链接：" + manifestFile));
        Checks.isTrue(Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS),
            () -> new IOException("插件清单不存在：" + manifestFile));
        Checks.isTrue(Files.size(manifestFile) <= MAX_MANIFEST_BYTES,
            () -> new IllegalArgumentException("插件清单超过 128KB 上限：" + manifestFile));
        String content = Files.readString(manifestFile, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = Jsons.readTree(content);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("插件清单 JSON 解析失败：" + e.getMessage(), e);
        }
        return fromJson(root);
    }

    /** 从 JSON 树构建清单；缺省 {@code enabled} 默认为 {@code true}，缺省 {@code components} 使用标准约定路径。 */
    public static PluginManifest fromJson(JsonNode root) {
        Checks.isTrue(root != null && root.isObject(), () -> new IllegalArgumentException("插件清单根节点必须是 JSON 对象"));
        String id = textField(root, "id");
        String name = textField(root, "name");
        String version = textField(root, "version");
        String description = textField(root, "description");
        String author = textField(root, "author");
        boolean enabled = !root.has("enabled") || root.path("enabled").asBoolean(true);
        Components components = parseComponents(root.path("components"));
        return new PluginManifest(id, name, version, description, author, enabled, components);
    }

    private static Components parseComponents(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Components.DEFAULT;
        }
        String skills = firstText(node, "skillsDir", "skills");
        String agents = firstText(node, "agentsDir", "agents");
        String rules = firstText(node, "rulesDir", "rules");
        String mcp = firstText(node, "mcpConfig", "mcp");
        String hooks = firstText(node, "hooksConfig", "hooks");
        String tools = firstText(node, "toolsDir", "tools");
        return new Components(skills, agents, rules, mcp, hooks, tools);
    }

    private static String firstText(JsonNode node, String primary, String alias) {
        String value = textField(node, primary);
        return value.isEmpty() ? textField(node, alias) : value;
    }

    private static String textField(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isString() ? child.asString("").strip() : "";
    }
}
