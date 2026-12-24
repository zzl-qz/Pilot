package com.pilot.core.tool;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelProfile;
import com.pilot.kit.util.Copies;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 首轮精简核心工具暴露策略：控制主会话 Turn-1 的正交核心原语与互斥编辑集合，
 * 将其余低频或重叠工具收归延迟目录（由 enable_tools 或直调按需激活）
 */
public final class CoreToolExposure {

    public static final String EDIT_MODE_PROPERTY = "pilot.agent.edit-tool-mode"; // 编辑工具模式系统属性键（auto/edit/patch）
    public static final String EDIT_MODE_ENV = "PILOT_AGENT_EDIT_TOOL_MODE"; // 编辑工具模式环境变量键

    /**
     * 互斥的规范编辑工具组：通用模型暴露 edit_file/create_file/write_file，补丁优先模型族切换至 apply_patch
     */
    public enum EditMode {
        EDIT_AND_CREATE,
        PATCH_ONLY
    }

    /**
     * 按原生工具与提示先验归类的主要模型家族（独立于中转端点供应商）
     */
    public enum ModelFamily {
        OPENAI,
        CLAUDE,
        GEMINI,
        DEEPSEEK,
        OTHER
    }

    /**
     * 跨模型恒定暴露的日常高频非编辑核心原语（manage_service、spawn_agent 及高频只读工具首轮可见、绝不延迟）
     */
    public static final Set<String> CORE_NON_EDIT_TOOLS = Set.of(
            ToolNames.READ_FILE, ToolNames.LIST_DIR, ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT,
            ToolNames.DELETE_FILE, ToolNames.MOVE_FILE, ToolNames.RUN_COMMAND, ToolNames.MANAGE_SERVICE,
            ToolNames.COMMAND_STATUS, ToolNames.COMMAND_LOGS, ToolNames.STOP_COMMAND,
            "code_diagnostics", "git_status", "git_diff", ToolNames.ASK_USER, ToolNames.UPDATE_PLAN,
            "enable_tools", ToolNames.USE_SKILL, ToolNames.SPAWN_AGENT);

    private static final Set<String> ALL_EDIT_TOOLS = Set.of(
            ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.WRITE_FILE,
            ToolNames.APPLY_PATCH, ToolNames.ANCHORED_EDIT); // 全部互斥编辑工具名

    private static final Set<String> BASE_SESSION_DEFERRED = Set.of(
            "code_symbol", ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, "git_log",
            ToolNames.GIT_BRANCH, ToolNames.GIT_COMMIT, ToolNames.GIT_STASH,
            ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH); // 各模式公共的主会话延迟工具

    private static final Set<String> DEFAULT_SESSION_DEFERRED = buildSessionDeferred(EditMode.EDIT_AND_CREATE); // 编辑优先模式延迟集
    private static final Set<String> PATCH_ONLY_SESSION_DEFERRED = buildSessionDeferred(EditMode.PATCH_ONLY); // 补丁优先模式延迟集

    private CoreToolExposure() {
    }

    /**
     * 按模型画像识别所属模型家族（兼容中转网关前缀如 openrouter/anthropic/claude-*）
     */
    public static ModelFamily resolveModelFamily(ModelProfile profile) {
        if (profile == null) {
            return ModelFamily.OTHER;
        }

        // 1. 优先按模型名归类的家族特征识别
        String family = profile.modelFamily();
        if (ModelProfile.FAMILY_CODEX.equals(family) || ModelProfile.FAMILY_GPT_5.equals(family)
                || ModelProfile.FAMILY_GPT_6.equals(family) || ModelProfile.supportsOpenAiCacheKey(profile.model())) {
            return ModelFamily.OPENAI;
        }
        if (ModelProfile.FAMILY_CLAUDE.equals(family)) {
            return ModelFamily.CLAUDE;
        }
        if (ModelProfile.FAMILY_GEMINI.equals(family)) {
            return ModelFamily.GEMINI;
        }
        if (ModelProfile.FAMILY_DEEPSEEK.equals(family)) {
            return ModelFamily.DEEPSEEK;
        }

        // 2. 自定义别名等未命中模型名特征时回落供应商标识
        String provider = Copies.trimmed(profile.provider()).toLowerCase(Locale.ROOT);
        return switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> ModelFamily.OPENAI;
            case ModelProfile.PROVIDER_ANTHROPIC, ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE -> ModelFamily.CLAUDE;
            case ModelProfile.PROVIDER_GEMINI -> ModelFamily.GEMINI;
            case ModelProfile.PROVIDER_DEEPSEEK -> ModelFamily.DEEPSEEK;
            default -> ModelFamily.OTHER;
        };
    }

    /**
     * 判断当前暴露工具集是否同时混合了冲突的编辑范式（apply_patch 与 edit_file/create_file/write_file）
     */
    public static boolean hasConflictingEditParadigms(Set<String> exposedTools) {
        if (exposedTools == null || exposedTools.isEmpty()) {
            return false;
        }
        boolean hasPatch = exposedTools.contains(ToolNames.APPLY_PATCH);
        boolean hasEdit = exposedTools.contains(ToolNames.EDIT_FILE)
                || exposedTools.contains(ToolNames.CREATE_FILE)
                || exposedTools.contains(ToolNames.WRITE_FILE);
        return hasPatch && hasEdit;
    }

    /**
     * 按模型画像与显式配置解析本轮规范编辑工具模式（auto / edit / patch）
     * <p>
     * auto 模式下优先遵循模型画像路由，显式配置 edit 或 patch 时始终服从配置。
     */
    public static EditMode resolveEditMode(ModelProfile profile, String configuredMode) {
        String normalized = Copies.trimmed(configuredMode).toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || "auto".equals(normalized)) {
            return profile != null && profile.prefersPatchEdit() ? EditMode.PATCH_ONLY : EditMode.EDIT_AND_CREATE;
        }
        return switch (normalized) {
            case "edit", "edit_and_create", "edit-and-create" -> EditMode.EDIT_AND_CREATE;
            case "patch", "patch_only", "patch-only", "apply_patch" -> EditMode.PATCH_ONLY;
            default -> throw new IllegalArgumentException(
                    "不支持的编辑工具模式（" + configuredMode + "），仅支持 auto、edit 或 patch");
        };
    }

    /**
     * 判断工具名是否属于互斥编辑工具族
     */
    public static boolean isEditTool(String toolName) {
        return toolName != null && ALL_EDIT_TOOLS.contains(toolName);
    }

    /**
     * 返回指定编辑模式下主会话应延迟加载的工具集合（保证 manage_service 永不在其中）
     */
    public static Set<String> sessionDeferred(EditMode mode) {
        return mode == EditMode.PATCH_ONLY ? PATCH_ONLY_SESSION_DEFERRED : DEFAULT_SESSION_DEFERRED;
    }

    /**
     * 返回指定编辑模式下允许首轮直接暴露的互斥编辑工具名集合
     */
    public static Set<String> canonicalEditTools(EditMode mode) {
        return mode == EditMode.PATCH_ONLY
                ? Set.of(ToolNames.APPLY_PATCH)
                : Set.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.WRITE_FILE);
    }

    /**
     * 判断工具名在指定编辑模式下是否应作为主会话首轮延迟工具登记
     */
    public static boolean isSessionDeferred(String toolName, EditMode mode) {
        return toolName != null && !ToolNames.MANAGE_SERVICE.equals(toolName)
                && sessionDeferred(mode).contains(toolName);
    }

    // 组装指定编辑模式下的主会话延迟工具集：把非本模式的互斥编辑工具收进延迟表，确保 manage_service 永不延迟
    private static Set<String> buildSessionDeferred(EditMode mode) {
        Set<String> deferred = new LinkedHashSet<>(BASE_SESSION_DEFERRED);
        Set<String> canonical = canonicalEditTools(mode);
        for (String editTool : ALL_EDIT_TOOLS) {
            if (!canonical.contains(editTool)) {
                deferred.add(editTool);
            }
        }
        deferred.remove(ToolNames.MANAGE_SERVICE);
        return Set.copyOf(deferred);
    }
}
