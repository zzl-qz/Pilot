package com.pilot.core.tool;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelProfile;

/**
 * 首轮精简核心工具暴露策略：控制主会话 Turn-1 的正交核心原语与互斥编辑集合，
 * 将其余低频或重叠工具收归延迟目录（由 {@code enable_tools} 或直调按需激活）。
 */
public final class CoreToolExposure {
    /** 覆盖主会话规范编辑工具模式的配置键（支持 auto / edit / patch，便于按模型族做 A/B 实测）。 */
    public static final String EDIT_MODE_PROPERTY = "pilot.agent.edit-tool-mode";
    public static final String EDIT_MODE_ENV = "PILOT_AGENT_EDIT_TOOL_MODE";

    /** 互斥的规范编辑工具组：默认/通用模型暴露 edit_file + create_file + write_file，补丁优先模型族可切至 apply_patch。 */
    public enum EditMode {
        EDIT_AND_CREATE, PATCH_ONLY
    }

    /** 按原生工具与提示先验归类的主要模型家族（独立于中转端点供应商）。 */
    public enum ModelFamily {
        OPENAI, CLAUDE, GEMINI, DEEPSEEK, OTHER
    }

    /** 跨模型恒定暴露的日常高频非编辑核心原语（manage_service、spawn_agent 及高频只读 git/文件工具始终首轮可见、绝不延迟）。 */
    public static final Set<String> CORE_NON_EDIT_TOOLS = Set.of(ToolNames.READ_FILE, ToolNames.LIST_DIR,
        ToolNames.GLOB_FILES, ToolNames.SEARCH_TEXT, ToolNames.DELETE_FILE, ToolNames.MOVE_FILE, ToolNames.RUN_COMMAND,
        ToolNames.MANAGE_SERVICE, ToolNames.COMMAND_STATUS, ToolNames.COMMAND_LOGS, ToolNames.STOP_COMMAND,
        "code_diagnostics", "git_status", "git_diff", ToolNames.ASK_USER, ToolNames.UPDATE_PLAN, "enable_tools",
        ToolNames.USE_SKILL, ToolNames.SPAWN_AGENT);

    private static final Set<String> ALL_EDIT_TOOLS = Set.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE,
        ToolNames.WRITE_FILE, ToolNames.APPLY_PATCH, ToolNames.ANCHORED_EDIT);

    private static final Set<String> BASE_SESSION_DEFERRED =
        Set.of("code_symbol", ToolNames.READ_SYMBOL, ToolNames.IMPACT_RADIUS, "git_log", ToolNames.GIT_BRANCH,
            ToolNames.GIT_COMMIT, ToolNames.GIT_STASH, ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH);

    private static final Set<String> DEFAULT_SESSION_DEFERRED = buildSessionDeferred(EditMode.EDIT_AND_CREATE);
    private static final Set<String> PATCH_ONLY_SESSION_DEFERRED = buildSessionDeferred(EditMode.PATCH_ONLY);

    private CoreToolExposure() {
    }

    /**
     * 按模型画像识别原生工具/提示对齐所属家族（兼容中转网关前缀如 {@code openrouter/anthropic/claude-*}）。
     *
     * <p>示例：{@code CoreToolExposure.ModelFamily family = CoreToolExposure.resolveModelFamily(profile);}
     */
    public static ModelFamily resolveModelFamily(ModelProfile profile) {
        if (profile == null) {
            return ModelFamily.OTHER;
        }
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
        String provider = profile.provider() == null ? "" : profile.provider().strip().toLowerCase(Locale.ROOT);
        return switch (provider) {
            case ModelProfile.PROVIDER_OPENAI -> ModelFamily.OPENAI;
            case ModelProfile.PROVIDER_ANTHROPIC, ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE -> ModelFamily.CLAUDE;
            case ModelProfile.PROVIDER_GEMINI -> ModelFamily.GEMINI;
            case ModelProfile.PROVIDER_DEEPSEEK -> ModelFamily.DEEPSEEK;
            default -> ModelFamily.OTHER;
        };
    }

    /**
     * 判断当前暴露工具集是否同时混合了冲突的编辑范式（{@code apply_patch} 与 {@code edit_file/create_file/write_file}）。
     *
     * <p>示例：{@code boolean conflicting = CoreToolExposure.hasConflictingEditParadigms(exposedToolNames);}
     */
    public static boolean hasConflictingEditParadigms(Set<String> exposedTools) {
        if (exposedTools == null || exposedTools.isEmpty()) {
            return false;
        }
        boolean hasPatch = exposedTools.contains(ToolNames.APPLY_PATCH);
        boolean hasEdit = exposedTools.contains(ToolNames.EDIT_FILE) || exposedTools.contains(ToolNames.CREATE_FILE)
            || exposedTools.contains(ToolNames.WRITE_FILE);
        return hasPatch && hasEdit;
    }

    /**
     * 按模型画像与显式配置解析本轮规范编辑工具模式（{@code auto} / {@code edit} / {@code patch}）。
     *
     * <p>{@code auto} 根据模型画像路由：OpenAI GPT-5/6/Codex 系列（含中转网关）自动切至 {@link EditMode#PATCH_ONLY}，
     * Claude / Gemini / DeepSeek 等其余模型族保持 {@link EditMode#EDIT_AND_CREATE}，避免同时暴露冲突编辑范式；
     * 显式传入 {@code edit} 或 {@code patch} 时始终优先服从配置。
     */
    public static EditMode resolveEditMode(ModelProfile profile, String configuredMode) {
        String normalized = configuredMode == null ? "" : configuredMode.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || "auto".equals(normalized)) {
            return profile != null && profile.prefersPatchEdit() ? EditMode.PATCH_ONLY : EditMode.EDIT_AND_CREATE;
        }
        return switch (normalized) {
            case "edit", "edit_and_create", "edit-and-create" -> EditMode.EDIT_AND_CREATE;
            case "patch", "patch_only", "patch-only", "apply_patch" -> EditMode.PATCH_ONLY;
            default -> throw new IllegalArgumentException("不支持的编辑工具模式（" + configuredMode + "），仅支持 auto、edit 或 patch");
        };
    }

    /** 判断工具名是否属于互斥编辑工具族（edit_file / create_file / write_file / apply_patch / anchored_edit）。 */
    public static boolean isEditTool(String toolName) {
        return toolName != null && ALL_EDIT_TOOLS.contains(toolName);
    }

    /** 返回指定编辑模式下主会话应延迟加载的工具集合（保证 manage_service 永不在其中）。 */
    public static Set<String> sessionDeferred(EditMode mode) {
        return mode == EditMode.PATCH_ONLY ? PATCH_ONLY_SESSION_DEFERRED : DEFAULT_SESSION_DEFERRED;
    }

    /** 返回指定编辑模式下允许首轮直接暴露的互斥编辑工具名集合。 */
    public static Set<String> canonicalEditTools(EditMode mode) {
        return mode == EditMode.PATCH_ONLY ? Set.of(ToolNames.APPLY_PATCH)
            : Set.of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.WRITE_FILE);
    }

    /** 判断工具名在指定编辑模式下是否应作为主会话首轮延迟工具登记。 */
    public static boolean isSessionDeferred(String toolName, EditMode mode) {
        return toolName != null && !ToolNames.MANAGE_SERVICE.equals(toolName)
            && sessionDeferred(mode).contains(toolName);
    }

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
