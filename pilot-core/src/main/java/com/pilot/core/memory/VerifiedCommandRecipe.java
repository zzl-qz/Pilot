package com.pilot.core.memory;

import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 工作区已验证命令菜谱记录与紧凑提示词渲染器
 * <p>
 * 菜谱严格按模块、类别与脱敏后命令排序，渲染结果不输出时间戳，确保新会话首轮拼接时 KV Cache 前缀稳定。
 */
@Getter
@EqualsAndHashCode
public class VerifiedCommandRecipe {

    public static final int DEFAULT_MAX_PROMPT_TOKENS = 300; // 提示词渲染默认 Token 上限
    private static final int MAX_COMMAND_CHARS = 180; // 单条命令最大保留字符数
    private static final String MASK = "***"; // 敏感环境变量替换掩码
    private static final Pattern LEADING_DASHES = Pattern.compile("^-+");
    private static final Set<String> SENSITIVE_ENV_TOKENS = Set.of("KEY", "TOKEN", "SECRET", "PASS", "PASSWORD",
            "PASSWD", "AUTH", "CREDENTIAL", "COOKIE", "PRIVATE");

    public static final Comparator<VerifiedCommandRecipe> DETERMINISTIC_ORDER =
            Comparator.comparing(VerifiedCommandRecipe::module)
                    .thenComparingInt(recipe -> recipe.category().ordinal())
                    .thenComparing(VerifiedCommandRecipe::command);

    private final String module; // 归一化模块相对路径（根目录为 "."）
    private final Category category; // 命令类别
    private final String command; // 脱敏后的最快成功命令
    private final long fastestDurationMs; // 历史最快成功耗时（毫秒）
    private final long averageDurationMs; // 历史平均成功耗时（毫秒）
    private final long lastDurationMs; // 最近一次成功耗时（毫秒）
    private final int successCount; // 累计成功次数
    private final String updatedAt; // 最近更新时间戳（仅落盘，不进入提示词）

    /**
     * 已验证命令类别，覆盖构建、测试、规范检查、类型检查与服务启动
     */
    public enum Category {
        BUILD("build"),
        TEST("test"),
        LINT("lint"),
        TYPECHECK("typecheck"),
        START("start");

        private final String wireName; // 稳定序列化名称

        Category(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        /**
         * 将外部字符串解析为命令类别（大小写不敏感）
         */
        public static Optional<Category> parseName(String rawName) {
            if (rawName == null || rawName.isBlank()) {
                return Optional.empty();
            }
            String normalized = rawName.strip().toLowerCase(Locale.ROOT);
            for (Category candidate : values()) {
                if (candidate.wireName.equals(normalized)) {
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * 单次命令执行观测，只有真实成功（exitCode == 0）才会进入菜谱缓存
     */
    @Getter
    @EqualsAndHashCode
    public static class Observation {

        private final String module; // 所属模块路径
        private final Category category; // 命令类别
        private final String command; // 原始执行命令
        private final int exitCode; // 进程退出码
        private final long durationMs; // 执行耗时（毫秒）

        // 记录单次命令执行的模块、类别、原始命令、退出码与耗时
        public Observation(String module, Category category, String command, int exitCode, long durationMs) {
            this.module = module;
            this.category = category;
            this.command = command;
            this.exitCode = exitCode;
            this.durationMs = durationMs;
        }

        public String module() {
            return module;
        }

        public Category category() {
            return category;
        }

        public String command() {
            return command;
        }

        public int exitCode() {
            return exitCode;
        }

        public long durationMs() {
            return durationMs;
        }
    }

    // 要把命令留给以后用，先去掉敏感内容，把同一个模块的不同路径写法统一起来
    public VerifiedCommandRecipe(String module, Category category, String command, long fastestDurationMs,
            long averageDurationMs, long lastDurationMs, int successCount, String updatedAt) {
        this.module = normalizeModule(module);
        this.category = Checks.isNotNull(category, "命令类别 category 不能为空");
        this.command = sanitizeCommand(command);
        this.fastestDurationMs = Math.max(0L, fastestDurationMs);
        this.averageDurationMs = Math.max(0L, averageDurationMs);
        this.lastDurationMs = Math.max(0L, lastDurationMs);
        this.successCount = Math.max(1, successCount);
        this.updatedAt = Copies.trimmed(updatedAt);
    }

    public String module() {
        return module;
    }

    public Category category() {
        return category;
    }

    public String command() {
        return command;
    }

    public long fastestDurationMs() {
        return fastestDurationMs;
    }

    public long averageDurationMs() {
        return averageDurationMs;
    }

    public long lastDurationMs() {
        return lastDurationMs;
    }

    public int successCount() {
        return successCount;
    }

    public String updatedAt() {
        return updatedAt;
    }

    /**
     * 归一化模块路径：统一斜杠，空路径或当前目录归一化为 "."
     */
    public static String normalizeModule(String rawModule) {
        if (rawModule == null || rawModule.isBlank()) {
            return ".";
        }
        String normalized = rawModule.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? "." : normalized;
    }

    /**
     * 对命令文本执行脱敏与单行规整，清除内联环境变量凭据与常见密钥令牌
     */
    public static String sanitizeCommand(String rawCommand) {
        if (rawCommand == null || rawCommand.isBlank()) {
            return "";
        }
        String scrubbed = SecretScrubber.scrub(rawCommand);
        String maskedInline = maskInlineAssignments(scrubbed);
        return Texts.oneLine(maskedInline, MAX_COMMAND_CHARS);
    }

    /**
     * 将菜谱列表确定性渲染为不超过指定 Token 上限（默认 300）的紧凑文本块
     */
    public static String renderCompactPrompt(List<VerifiedCommandRecipe> recipes, int maxTokens) {
        if (recipes == null || recipes.isEmpty()) {
            return "";
        }
        int tokenBudget = maxTokens <= 0 ? DEFAULT_MAX_PROMPT_TOKENS : Math.min(maxTokens, DEFAULT_MAX_PROMPT_TOKENS);
        List<VerifiedCommandRecipe> sorted = recipes.stream().sorted(DETERMINISTIC_ORDER).toList();
        return assembleLinesWithinBudget(sorted, tokenBudget);
    }

    /**
     * 保守估算文本占用的 Token 数，确保渲染输出严格落在预算内
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }

        // 保守按英文每 4 字符 1 token、非 ASCII（汉字等）每字 1 token 估算，保证不会超预算
        int asciiChars = 0;
        int nonAsciiChars = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) {
                asciiChars++;
            } else {
                nonAsciiChars++;
            }
        }
        return (asciiChars + 3) / 4 + nonAsciiChars;
    }

    // 逐条往 [Verified Commands] 后拼接菜谱行，一旦下一条会超 Token 预算就立刻停手
    private static String assembleLinesWithinBudget(List<VerifiedCommandRecipe> sorted, int tokenBudget) {
        String header = "[Verified Commands]";
        if (estimateTokens(header) > tokenBudget) {
            return "";
        }

        // 按确定性顺序逐行塞入，保证同样菜谱每次渲染出的前缀字节级一致（保 KV Cache）
        StringBuilder output = new StringBuilder(header);
        int included = 0;
        for (VerifiedCommandRecipe recipe : sorted) {
            String line = formatRecipeLine(recipe);
            if (line.isEmpty()) {
                continue;
            }
            if (estimateTokens(output + line) > tokenBudget) {
                break;
            }
            output.append(line);
            included++;
        }
        return included == 0 ? "" : output.toString();
    }

    // 格式化单条菜谱为 "- 类别 (模块): 命令 (~平均耗时)"（刻意不带 updatedAt 时间戳）
    private static String formatRecipeLine(VerifiedCommandRecipe recipe) {
        if (recipe.command().isBlank()) {
            return "";
        }
        return "\n- " + recipe.category().wireName() + " (" + recipe.module() + "): " + recipe.command() + " (~"
                + formatDuration(recipe.averageDurationMs()) + ")";
    }

    // 把毫秒耗时渲染成易读短串（小于 1 秒显示 ms，大于等于 1 秒保留 1 位小数秒）
    private static String formatDuration(long durationMs) {
        if (durationMs < 1_000L) {
            return durationMs + "ms";
        }
        long tenths = Math.round(durationMs / 100.0);
        return (tenths / 10) + "." + (tenths % 10) + "s";
    }

    // 逐个词元扫描命令里的 KEY=VALUE 内联赋值，把敏感环境变量或令牌打码
    private static String maskInlineAssignments(String command) {
        List<String> tokens = splitWhitespaceTokens(command);
        List<String> masked = new ArrayList<>(tokens.size());
        for (String token : tokens) {
            masked.add(maskSingleToken(token));
        }
        return String.join(" ", masked);
    }

    // 手写空白切词避免正则开销，同时把连续空白折叠成单个空格
    private static List<String> splitWhitespaceTokens(String text) {
        List<String> tokens = new ArrayList<>();
        int index = 0;
        int length = text.length();

        // 跳过前导空白，再扫出一段连续非空白词元加入结果
        while (index < length) {
            while (index < length && Character.isWhitespace(text.charAt(index))) {
                index++;
            }
            int start = index;
            while (index < length && !Character.isWhitespace(text.charAt(index))) {
                index++;
            }
            if (index > start) {
                tokens.add(text.substring(start, index));
            }
        }
        return tokens;
    }

    // 检查单个 key=value 词元：键名带敏感词或值长得像密钥时把等号右侧打成 ***
    private static String maskSingleToken(String token) {
        int equalsIndex = token.indexOf('=');
        if (equalsIndex <= 0 || equalsIndex >= token.length() - 1) {
            return token;
        }
        String key = token.substring(0, equalsIndex);
        String value = token.substring(equalsIndex + 1);
        if (!isSensitiveKey(key) && !SecretScrubber.containsSecretPattern(value)) {
            return token;
        }
        return key + "=" + MASK;
    }

    // 去掉 CLI 参数前导横杠后判断键名是否命中敏感环境变量关键词
    private static boolean isSensitiveKey(String rawKey) {
        String normalized = LEADING_DASHES.matcher(rawKey).replaceFirst("").toUpperCase(Locale.ROOT);
        for (String sensitive : SENSITIVE_ENV_TOKENS) {
            if (normalized.contains(sensitive)) {
                return true;
            }
        }
        return false;
    }
}
