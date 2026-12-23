package com.pilot.core.prompt;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelProfile;
import com.pilot.kit.util.Copies;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 提示词动态指引生成器：按模型家族匹配薄尾部补丁，并按本轮启用工具集渲染精简用法规则
 */
final class PromptGuidance {

    private static final Set<String> CODING_WORKFLOW_TOOLS = Set.of(
            ToolNames.READ_FILE, ToolNames.EDIT_FILE, ToolNames.CLASSIFY_REQUEST, ToolNames.REQUEST_PLAN_APPROVAL);
    private static final Set<String> DIRECT_CODING_TOOLS = Set.of(
            ToolNames.READ_FILE, ToolNames.EDIT_FILE, ToolNames.RUN_COMMAND);
    private static final Set<String> PATCH_CODING_TOOLS = Set.of(
            ToolNames.READ_FILE, ToolNames.APPLY_PATCH, ToolNames.RUN_COMMAND);

    /**
     * 按端点厂商或归一化模型家族与实际暴露工具集声明薄尾部增量指引（首条命中生效）
     */
    private static final List<ModelGuidanceRule> MODEL_GUIDANCE_RULES = List.of(
            new ModelGuidanceRule(ModelProfile.PROVIDER_DEEPSEEK, CODING_WORKFLOW_TOOLS, "model/deepseek-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_DEEPSEEK, DIRECT_CODING_TOOLS, "model/deepseek-direct"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_OPENAI, PATCH_CODING_TOOLS, "model/openai-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_ANTHROPIC, DIRECT_CODING_TOOLS, "model/claude-coding"),
            new ModelGuidanceRule(ModelProfile.PROVIDER_GEMINI, DIRECT_CODING_TOOLS, "model/gemini-coding"));

    private static final Set<String> MODEL_GUIDANCE_FAMILIES = MODEL_GUIDANCE_RULES.stream()
            .map(ModelGuidanceRule::getFamily)
            .collect(Collectors.toUnmodifiableSet());

    private PromptGuidance() {
    }

    /**
     * 单条模型家族薄补丁匹配规则
     */
    @Getter
    private static class ModelGuidanceRule {
        private final String family; // 归一化后的模型家族标识
        private final Set<String> requiredTools; // 生效所需的暴露工具集合
        private final String section; // 对应的尾部增量模板名

        ModelGuidanceRule(String family, Set<String> requiredTools, String section) {
            this.family = family;
            this.requiredTools = requiredTools;
            this.section = section;
        }

        boolean matches(ModelProfile profile, Set<String> toolNames) {
            return family.equals(normalizedModelFamily(profile)) && toolNames.containsAll(requiredTools);
        }
    }

    /**
     * 归一化模型家族：优先识别官方 provider，同时从模型名剥离网关前缀识别中转端点上的同家族模型
     */
    static String normalizedModelFamily(ModelProfile profile) {
        if (profile == null) {
            return "";
        }
        String provider = Copies.trimmed(profile.provider()).toLowerCase(Locale.ROOT);
        if (ModelProfile.PROVIDER_DEEPSEEK.equals(provider)) {
            return ModelProfile.PROVIDER_DEEPSEEK;
        }
        String model = Copies.trimmed(profile.model()).toLowerCase(Locale.ROOT);
        int slash = model.lastIndexOf('/');
        String base = slash >= 0 ? model.substring(slash + 1) : model;
        if (base.startsWith("deepseek")) {
            return ModelProfile.PROVIDER_DEEPSEEK;
        }
        if (base.startsWith("claude")) {
            return ModelProfile.PROVIDER_ANTHROPIC;
        }
        if (base.startsWith("gpt-") || base.startsWith("codex") || base.startsWith("o1")
                || base.startsWith("o3") || base.startsWith("o4")) {
            return ModelProfile.PROVIDER_OPENAI;
        }
        if (base.startsWith("gemini")) {
            return ModelProfile.PROVIDER_GEMINI;
        }
        if (base.startsWith("glm")) {
            return ModelProfile.PROVIDER_GLM;
        }
        if (ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE.equals(provider)) {
            return ModelProfile.PROVIDER_ANTHROPIC;
        }
        return provider;
    }

    static boolean hasModelGuidance(ModelProfile profile) {
        return profile != null && MODEL_GUIDANCE_FAMILIES.contains(normalizedModelFamily(profile));
    }

    static String resolveModelGuidanceSection(ModelProfile profile, Set<String> toolNames) {
        for (ModelGuidanceRule rule : MODEL_GUIDANCE_RULES) {
            if (rule.matches(profile, toolNames)) {
                return rule.getSection();
            }
        }
        return null;
    }

    /**
     * 若调用方未显式传入 toolGuidance 变量，则按本轮可用工具动态补充
     */
    static Map<String, String> withDynamicToolGuidance(Map<String, String> variables, Set<String> availableTools) {
        if (variables != null && variables.containsKey("toolGuidance")) {
            return variables;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (variables != null) {
            merged.putAll(variables);
        }
        merged.put("toolGuidance", renderToolGuidance(availableTools));
        return merged;
    }

    /**
     * 按本轮实际启用的工具动态渲染精简 1 行用法规则，绝不注入未启用工具的死规则
     */
    static String renderToolGuidance(Set<String> availableTools) {
        List<String> lines = new ArrayList<>();
        appendReadGuidance(lines, availableTools);
        appendEditGuidance(lines, availableTools);
        appendCommandGuidance(lines, availableTools);
        appendControlGuidance(lines, availableTools);
        return String.join("\n", lines);
    }

    private static boolean hasTool(Set<String> availableTools, String name, boolean includeWhenUnfiltered) {
        return availableTools == null ? includeWhenUnfiltered : availableTools.contains(name);
    }

    private static void appendReadGuidance(List<String> lines, Set<String> tools) {
        List<String> readTools = new ArrayList<>(3);
        if (hasTool(tools, ToolNames.READ_FILE, true)) {
            readTools.add("`read_file`");
        }
        if (hasTool(tools, ToolNames.GLOB_FILES, true)) {
            readTools.add("`glob_files`");
        }
        if (hasTool(tools, ToolNames.SEARCH_TEXT, true)) {
            readTools.add("`search_text`");
        }
        if (!readTools.isEmpty()) {
            lines.add("- **读与搜**：优先用 " + String.join(" / ", readTools) + "（支持图片/PDF），不用 shell `cat`/`grep`/`find`。");
        }
    }

    private static void appendEditGuidance(List<String> lines, Set<String> tools) {
        boolean hasEdit = hasTool(tools, ToolNames.EDIT_FILE, true);
        boolean hasCreate = hasTool(tools, ToolNames.CREATE_FILE, true);
        boolean hasPatch = hasTool(tools, ToolNames.APPLY_PATCH, false);
        if (!hasEdit && !hasCreate && !hasPatch) {
            return;
        }
        if (hasPatch && !hasEdit && !hasCreate) {
            lines.add("- **改与写**：统一用 `apply_patch` 完成文件增删改（关联改动合为单次原子补丁，每 hunk 带 2–3 行唯一上下文，无需再启用其他编辑工具）。");
            return;
        }
        List<String> clauses = new ArrayList<>(3);
        if (hasEdit) {
            clauses.add("已有文件用 `edit_file`（单文件多处合为 `edit_file(edits=[...])`，跨文件用 `files=[...]` 或并行发出"
                    + (hasPatch ? "" : "，无需再启用补丁工具") + "）");
        }
        if (hasCreate) {
            clauses.add("新建用 `create_file`");
        }
        if (hasPatch) {
            clauses.add("补丁用 `apply_patch`");
        }
        lines.add("- **改与写**：" + String.join("，", clauses) + "。");
    }

    private static void appendCommandGuidance(List<String> lines, Set<String> tools) {
        if (hasTool(tools, ToolNames.MANAGE_SERVICE, true)) {
            lines.add("- **本地服务**：用 `manage_service(action=\"detect\")` / `start` 起停探活，勿用裸 `run_command` 挂服务。");
        }
        if (hasTool(tools, ToolNames.RUN_COMMAND, true)) {
            String statusHint = hasTool(tools, ToolNames.COMMAND_STATUS, true) ? "，转后台用 `command_status`" : "";
            lines.add("- **命令**：构建/测试/lint/git 用 `run_command`（默认前台" + statusHint + "）。");
        }
        if (hasTool(tools, "code_diagnostics", false)) {
            lines.add("- **诊断**：改码后可用 `code_diagnostics` 核对编译与类型错误。");
        }
    }

    private static void appendControlGuidance(List<String> lines, Set<String> tools) {
        if (hasTool(tools, ToolNames.ASK_USER, true)) {
            lines.add("- **澄清**：实质需求分歧时先读代码再用 `ask_user` 给 2–3 选项（首项 `(Recommended)`）。");
        }
        if (hasTool(tools, ToolNames.UPDATE_PLAN, true)) {
            lines.add("- **进度**：≥3 步复杂任务用 `update_plan` 同步。");
        }
        if (hasTool(tools, "enable_tools", true)) {
            lines.add("- **扩展**：缺能力（联网/办公/浏览器/MCP）时用 `enable_tools` 按需开启。");
        }
        if (hasTool(tools, ToolNames.REQUEST_PLAN_APPROVAL, false)) {
            lines.add("- **审批**：先用 `request_plan_approval` 提交含 `verification` 的计划获批再改码。");
        }
    }
}
