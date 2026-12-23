package com.pilot.core.memory;

import com.pilot.core.memory.VerifiedCommandRecipe.Category;
import com.pilot.core.memory.VerifiedCommandRecipe.Observation;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 工作区已验证命令菜谱持久化存储（落盘至 .pilot/verified-recipes.json）
 * <p>
 * 仅接受真实退出码为 0 的命令观测，按 (module, category) 维护最快成功命令与平均耗时，
 * 落盘前严格脱敏，读取异常时安全降级为空集合，避免影响主会话启动。
 */
@Slf4j
public class VerifiedCommandRecipeStore {

    public static final String RELATIVE_PATH = ".pilot/verified-recipes.json"; // 工作区内菜谱相对路径
    private static final int FORMAT_VERSION = 1; // 持久化文件格式版本号
    private static final long MAX_FILE_BYTES = 256L * 1024L; // 菜谱文件体积上限
    private static final ObjectMapper MAPPER = Jsons.mapper(); // JSON 读写器

    private final Clock clock; // 记录更新时间所用时钟

    /**
     * 菜谱索引复合键（按模块路径与命令类别唯一确定）
     */
    @Getter
    @EqualsAndHashCode
    private static class RecipeKey {
        private final String module; // 归一化模块路径
        private final Category category; // 命令类别

        RecipeKey(String module, Category category) {
            this.module = module;
            this.category = category;
        }
    }

    public VerifiedCommandRecipeStore() {
        this(Clock.systemUTC());
    }

    public VerifiedCommandRecipeStore(Clock clock) {
        this.clock = Checks.isNotNull(clock, "时钟 clock 不能为空");
    }

    /**
     * 解析工作区对应的菜谱持久化文件路径
     */
    public static Path resolveRecipeFile(Path workspace) {
        Path normalized = Checks.isNotNull(workspace, "工作区 workspace 不能为空").toAbsolutePath().normalize();
        return normalized.resolve(".pilot").resolve("verified-recipes.json");
    }

    /**
     * 记录一次真实成功（exit 0）的命令执行，并原子更新工作区菜谱缓存
     */
    public synchronized boolean recordSuccess(Path workspace, Observation observation) {
        if (workspace == null || observation == null || observation.exitCode() != 0 || observation.category() == null) {
            return false;
        }
        String safeCommand = VerifiedCommandRecipe.sanitizeCommand(observation.command());
        if (safeCommand.isBlank()) {
            return false;
        }

        // 1. 读取当前菜谱并按 (module, category) 合并最快命令与平均耗时
        Map<RecipeKey, VerifiedCommandRecipe> indexed = loadIndexed(workspace);
        String normalizedModule = VerifiedCommandRecipe.normalizeModule(observation.module());
        RecipeKey recipeKey = new RecipeKey(normalizedModule, observation.category());
        long durationMs = Math.max(0L, observation.durationMs());
        indexed.put(recipeKey, mergeRecipe(indexed.get(recipeKey), recipeKey, safeCommand, durationMs));

        // 2. 按确定性顺序原子写回磁盘
        return writeIndexed(workspace, indexed);
    }

    /**
     * 读取工作区已持久化的全部菜谱（按确定性顺序返回）
     */
    public synchronized List<VerifiedCommandRecipe> loadRecipes(Path workspace) {
        if (workspace == null) {
            return List.of();
        }
        return loadIndexed(workspace).values().stream()
                .sorted(VerifiedCommandRecipe.DETERMINISTIC_ORDER)
                .toList();
    }

    /**
     * 查找指定模块与类别的已验证命令菜谱
     */
    public synchronized Optional<VerifiedCommandRecipe> findRecipe(Path workspace, String module, Category category) {
        if (workspace == null || category == null) {
            return Optional.empty();
        }
        RecipeKey recipeKey = new RecipeKey(VerifiedCommandRecipe.normalizeModule(module), category);
        return Optional.ofNullable(loadIndexed(workspace).get(recipeKey));
    }

    /**
     * 渲染工作区菜谱的紧凑提示词片段（默认不超过 300 tokens，KV Cache 前缀稳定）
     */
    public String renderCompactPrompt(Path workspace) {
        return renderCompactPrompt(workspace, VerifiedCommandRecipe.DEFAULT_MAX_PROMPT_TOKENS);
    }

    /**
     * 按自定义 Token 上限渲染工作区菜谱的紧凑提示词片段
     */
    public String renderCompactPrompt(Path workspace, int maxTokens) {
        return VerifiedCommandRecipe.renderCompactPrompt(loadRecipes(workspace), maxTokens);
    }

    private VerifiedCommandRecipe mergeRecipe(VerifiedCommandRecipe existing, RecipeKey recipeKey, String safeCommand,
            long durationMs) {
        String nowText = clock.instant().toString();
        if (existing == null) {
            return new VerifiedCommandRecipe(recipeKey.getModule(), recipeKey.getCategory(), safeCommand,
                    durationMs, durationMs, durationMs, 1, nowText);
        }
        int nextCount = existing.successCount() + 1;
        long nextAverage = Math.round(
                ((double) existing.averageDurationMs() * existing.successCount() + durationMs) / nextCount);
        boolean isSameCommand = existing.command().equals(safeCommand);
        boolean isFasterOrEqual = durationMs <= existing.fastestDurationMs();
        String chosenCommand = (isSameCommand || isFasterOrEqual) ? safeCommand : existing.command();
        long chosenFastest = isFasterOrEqual ? durationMs : existing.fastestDurationMs();
        return new VerifiedCommandRecipe(recipeKey.getModule(), recipeKey.getCategory(), chosenCommand,
                chosenFastest, nextAverage, durationMs, nextCount, nowText);
    }

    private Map<RecipeKey, VerifiedCommandRecipe> loadIndexed(Path workspace) {
        Path recipeFile = resolveRecipeFile(workspace);
        if (!Files.isRegularFile(recipeFile)) {
            return new LinkedHashMap<>();
        }
        Optional<JsonNode> rootNode = readJsonFile(recipeFile);
        if (rootNode.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return parseRecipes(rootNode.get(), recipeFile);
    }

    private Optional<JsonNode> readJsonFile(Path recipeFile) {
        try {
            long fileSize = Files.size(recipeFile);
            if (fileSize > MAX_FILE_BYTES) {
                log.warn("命令菜谱文件 {} 超过 {} 字节上限（实际 {} 字节），已忽略", recipeFile, MAX_FILE_BYTES, fileSize);
                return Optional.empty();
            }
            String content = Files.readString(recipeFile, StandardCharsets.UTF_8);
            return Optional.of(MAPPER.readTree(content));
        } catch (IOException | RuntimeException readError) {
            log.warn("读取命令菜谱文件 {} 失败，已按空缓存降级", recipeFile, readError);
            return Optional.empty();
        }
    }

    private Map<RecipeKey, VerifiedCommandRecipe> parseRecipes(JsonNode rootNode, Path recipeFile) {
        int version = rootNode.path("version").asInt(-1);
        if (version != FORMAT_VERSION) {
            log.warn("命令菜谱文件 {} 版本不匹配（实际 {}，期望 {}），已按空缓存降级", recipeFile, version, FORMAT_VERSION);
            return new LinkedHashMap<>();
        }
        JsonNode listNode = rootNode.path("recipes");
        if (!listNode.isArray()) {
            return new LinkedHashMap<>();
        }
        Map<RecipeKey, VerifiedCommandRecipe> indexed = new LinkedHashMap<>();
        for (JsonNode item : listNode) {
            parseSingleRecipe(item)
                    .ifPresent(recipe -> indexed.put(new RecipeKey(recipe.module(), recipe.category()), recipe));
        }
        return indexed;
    }

    private Optional<VerifiedCommandRecipe> parseSingleRecipe(JsonNode item) {
        if (item == null || !item.isObject()) {
            return Optional.empty();
        }
        Optional<Category> category = Category.parseName(item.path("category").asString(""));
        String command = VerifiedCommandRecipe.sanitizeCommand(item.path("command").asString(""));
        if (category.isEmpty() || command.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new VerifiedCommandRecipe(item.path("module").asString("."), category.get(), command,
                item.path("fastestDurationMs").asLong(0L), item.path("averageDurationMs").asLong(0L),
                item.path("lastDurationMs").asLong(0L), item.path("successCount").asInt(1),
                item.path("updatedAt").asString("")));
    }

    private boolean writeIndexed(Path workspace, Map<RecipeKey, VerifiedCommandRecipe> indexed) {
        Path recipeFile = resolveRecipeFile(workspace);
        List<Map<String, Object>> serialized = new ArrayList<>(indexed.size());
        indexed.values().stream()
                .sorted(VerifiedCommandRecipe.DETERMINISTIC_ORDER)
                .forEach(recipe -> serialized.add(toJsonMap(recipe)));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", FORMAT_VERSION);
        payload.put("recipes", serialized);
        try {
            FileTrees.writeAtomic(recipeFile, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(payload));
            return true;
        } catch (IOException | RuntimeException writeError) {
            log.warn("写入命令菜谱文件 {} 失败", recipeFile, writeError);
            return false;
        }
    }

    private static Map<String, Object> toJsonMap(VerifiedCommandRecipe recipe) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("module", recipe.module());
        entry.put("category", recipe.category().wireName());
        entry.put("command", recipe.command());
        entry.put("fastestDurationMs", recipe.fastestDurationMs());
        entry.put("averageDurationMs", recipe.averageDurationMs());
        entry.put("lastDurationMs", recipe.lastDurationMs());
        entry.put("successCount", recipe.successCount());
        entry.put("updatedAt", recipe.updatedAt());
        return entry;
    }
}
