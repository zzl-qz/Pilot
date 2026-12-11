package com.pilot.server.ide.run;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * IDE 运行配置领域模型与纯业务不变式校验（类型、环境变量键名、Before Launch 拼接、Compound 环检测）。
 */
public record RunConfiguration(String id, String name, String kind, String command, String debugCommand, String workdir,
    Map<String, String> env, String mainClass, String modulePath, List<String> compoundIds, boolean autoDetected,
    String sourceFile, String debugKind, String beforeLaunchCommand) {

    public static final String KIND_SPRING_BOOT = "spring_boot";
    public static final String KIND_JAVA_MAIN = "java_main";
    public static final String KIND_MAVEN = "maven";
    public static final String KIND_GRADLE = "gradle";
    public static final String KIND_NPM = "npm";
    public static final String KIND_NODE = "node";
    public static final String KIND_PYTHON = "python";
    public static final String KIND_GO = "go";
    public static final String KIND_RUST = "rust";
    public static final String KIND_SHELL = "shell";
    public static final String KIND_COMPOUND = "compound";

    public static final Set<String> SUPPORTED_KINDS = Set.of(KIND_SPRING_BOOT, KIND_JAVA_MAIN, KIND_MAVEN, KIND_GRADLE,
        KIND_NPM, KIND_NODE, KIND_PYTHON, KIND_GO, KIND_RUST, KIND_SHELL, KIND_COMPOUND);

    public static final String DEBUG_JAVA_JDI = "java_jdi";
    public static final String DEBUG_NODE_INSPECTOR = "node_inspector";
    public static final String DEBUG_NONE = "none";

    public static final Set<String> SUPPORTED_DEBUG_KINDS = Set.of(DEBUG_JAVA_JDI, DEBUG_NODE_INSPECTOR, DEBUG_NONE);

    public static final String DEBUG_PORT_PLACEHOLDER = "{{DEBUG_PORT}}";
    public static final String JDWP_ARG =
        "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:" + DEBUG_PORT_PLACEHOLDER;
    public static final String NODE_INSPECT_ARG = "--inspect-brk=127.0.0.1:" + DEBUG_PORT_PLACEHOLDER;

    public static final int MAX_NAME_LENGTH = 200;
    public static final int MAX_COMMAND_LENGTH = 4_096;
    public static final int MAX_COMBINED_COMMAND_LENGTH = 8_192;
    public static final int MAX_ENV_ENTRIES = 128;
    public static final int MAX_ENV_VALUE_LENGTH = 8_192;
    public static final int MAX_COMPOUND_CHILDREN = 16;
    public static final int MAX_COMPOUND_DEPTH = 8;

    public static final Pattern VALID_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    public static final Pattern VALID_ENV_KEY_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");

    public RunConfiguration {
        id = Copies.trimmed(id);
        name = Copies.trimmed(name);
        kind = normalizeKind(kind);
        command = Copies.trimmed(command);
        debugCommand = Copies.trimmed(debugCommand);
        workdir = normalizeRelativePath(workdir);
        env = copyOrderedEnv(env);
        mainClass = Copies.trimmed(mainClass);
        modulePath = normalizeRelativePath(modulePath);
        compoundIds = copyOrderedIds(compoundIds);
        sourceFile = normalizeRelativePath(sourceFile);
        debugKind = normalizeDebugKind(debugKind, kind, debugCommand);
        beforeLaunchCommand = Copies.trimmed(beforeLaunchCommand);
    }

    public boolean isCompound() {
        return KIND_COMPOUND.equals(kind);
    }

    public boolean supportsDebug() {
        return !isCompound() && (!DEBUG_NONE.equals(debugKind) || !debugCommand.isBlank());
    }

    /** 探测列表默认展示优先级：优先 Spring Boot 主入口与全栈联调，其次前端 dev 脚本、常规入口与构建测试命令。 */
    public int displayPriority() {
        return switch (kind) {
            case KIND_SPRING_BOOT -> 0;
            case KIND_COMPOUND -> 1;
            case KIND_NPM -> isDevScriptId(id) ? 2 : 5;
            case KIND_NODE, KIND_GO, KIND_RUST, KIND_PYTHON -> 3;
            case KIND_JAVA_MAIN -> 4;
            case KIND_MAVEN, KIND_GRADLE -> 5;
            default -> 6;
        };
    }

    private static boolean isDevScriptId(String configId) {
        String lower = Copies.trimmed(configId).toLowerCase(Locale.ROOT);
        return lower.endsWith(":dev") || lower.contains(":dev-") || lower.contains(":dev:") || lower.endsWith(":start")
            || lower.contains(":start-");
    }

    public RunConfiguration withAutoDetected(boolean flag) {
        return new RunConfiguration(id, name, kind, command, debugCommand, workdir, env, mainClass, modulePath,
            compoundIds, flag, sourceFile, debugKind, beforeLaunchCommand);
    }

    /** 屏蔽 env 值，避免任何日志或异常栈意外输出敏感环境变量明文。 */
    @Override
    public String toString() {
        return "RunConfiguration[id=" + id + ", name=" + name + ", kind=" + kind + ", workdir=" + workdir
            + ", debugKind=" + debugKind + ", autoDetected=" + autoDetected + ", envKeys=" + env.keySet() + "]";
    }

    public static Builder builder() {
        return new Builder();
    }

    public static String normalizeKind(String raw) {
        String value = Copies.trimmed(raw).toLowerCase(Locale.ROOT);
        return value.isEmpty() ? KIND_SHELL : value;
    }

    public static String normalizeDebugKind(String raw, String kind, String debugCommand) {
        String value = Copies.trimmed(raw).toLowerCase(Locale.ROOT);
        if (!value.isEmpty()) {
            return value;
        }
        String normalizedKind = normalizeKind(kind);
        if (KIND_SPRING_BOOT.equals(normalizedKind) || KIND_JAVA_MAIN.equals(normalizedKind)) {
            return DEBUG_JAVA_JDI;
        }
        String dbg = Copies.trimmed(debugCommand);
        if (KIND_NODE.equals(normalizedKind) || dbg.contains("--inspect")) {
            return DEBUG_NODE_INSPECTOR;
        }
        return dbg.contains("-agentlib:jdwp") ? DEBUG_JAVA_JDI : DEBUG_NONE;
    }

    /** 归一化相对路径为正斜杠形式，根目录统一为空串。 */
    public static String normalizeRelativePath(String raw) {
        String value = Copies.trimmed(raw).replace('\\', '/');
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        while (value.endsWith("/") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        return ".".equals(value) || "/".equals(value) ? "" : value;
    }

    /** 将名称或路径转为 URL 安全的稳定 ID 片段。 */
    public static String slug(String raw) {
        String lower = Copies.trimmed(raw).toLowerCase(Locale.ROOT);
        String cleaned = lower.replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        return cleaned.isEmpty() ? "config" : cleaned;
    }

    /** 跨平台串行拼接 Before Launch 与主命令。 */
    public static String chainBeforeLaunch(String beforeLaunchCommand, String mainCommand) {
        String before = Copies.trimmed(beforeLaunchCommand);
        String main = Copies.trimmed(mainCommand);
        return before.isEmpty() ? main : before + " && " + main;
    }

    public static String resolveOrGenerateId(String rawId, String name) {
        String trimmed = Copies.trimmed(rawId);
        if (trimmed.isEmpty()) {
            return "custom:" + slug(name) + "-" + UUID.randomUUID().toString().substring(0, 8);
        }
        Checks.isTrue(VALID_ID_PATTERN.matcher(trimmed).matches(),
            () -> new IllegalArgumentException("运行配置 ID 格式非法（仅允许字母、数字、._:-，长度 1–128）"));
        return trimmed;
    }

    public static String validateCommandText(String raw, String fieldName, boolean optional) {
        String value = Copies.trimmed(raw);
        if (!optional) {
            Checks.isTrue(!value.isEmpty(), () -> new IllegalArgumentException(fieldName + " 不能为空"));
        }
        Checks.isTrue(value.length() <= MAX_COMMAND_LENGTH,
            () -> new IllegalArgumentException(fieldName + " 长度不能超过 " + MAX_COMMAND_LENGTH + " 字符"));
        Checks.isTrue(value.indexOf('\0') < 0, () -> new IllegalArgumentException(fieldName + " 不能包含空字符"));
        return value;
    }

    public static String validateDebugKind(String raw, String kind, String debugCommand) {
        String trimmed = Copies.trimmed(raw).toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            return normalizeDebugKind("", kind, debugCommand);
        }
        Checks.isTrue(SUPPORTED_DEBUG_KINDS.contains(trimmed),
            () -> new IllegalArgumentException("不支持的调试类型：" + trimmed));
        return trimmed;
    }

    public static Map<String, String> validateEnvMap(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return Map.of();
        }
        Checks.isTrue(env.size() <= MAX_ENV_ENTRIES,
            () -> new IllegalArgumentException("环境变量数量不能超过 " + MAX_ENV_ENTRIES + " 项"));
        Map<String, String> validated = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : env.entrySet()) {
            String key = validateEnvEntry(entry.getKey(), entry.getValue());
            validated.put(key, entry.getValue());
        }
        return validated;
    }

    public static String validateEnvEntry(String rawKey, String value) {
        String key = Copies.trimmed(rawKey);
        Checks.isTrue(VALID_ENV_KEY_PATTERN.matcher(key).matches(),
            () -> new IllegalArgumentException("环境变量名非法（仅允许字母/下划线开头及字母数字下划线）：" + key));
        Checks.isNotNull(value, () -> new IllegalArgumentException("环境变量值不能为 null：" + key));
        Checks.isTrue(value.length() <= MAX_ENV_VALUE_LENGTH && value.indexOf('\0') < 0,
            () -> new IllegalArgumentException("环境变量值超长或包含非法空字符：" + key));
        return key;
    }

    /** 校验 Compound 配置引用存在性、深度上限及无环图不变式。 */
    public static List<String> validateCompoundIds(String selfId, List<String> rawIds,
        Map<String, RunConfiguration> existingById) {
        List<String> unique = copyOrderedIds(rawIds);
        Checks.isTrue(!unique.isEmpty(), () -> new IllegalArgumentException("复合配置必须至少引用一个子运行配置"));
        Checks.isTrue(unique.size() <= MAX_COMPOUND_CHILDREN,
            () -> new IllegalArgumentException("复合配置最多引用 " + MAX_COMPOUND_CHILDREN + " 个子项"));
        Checks.isTrue(!unique.contains(selfId), () -> new IllegalArgumentException("复合配置不能引用自身，检测到循环引用：" + selfId));
        Map<String, RunConfiguration> graph = new LinkedHashMap<>(existingById);
        for (String childId : unique) {
            Checks.isTrue(graph.containsKey(childId), () -> new IllegalArgumentException("复合配置引用了不存在的子配置：" + childId));
        }
        graph.put(selfId, builder().id(selfId).name(selfId).kind(KIND_COMPOUND).compoundIds(unique).build());
        dfsCheckCycles(selfId, graph, new HashMap<>(), 0);
        return unique;
    }

    /** 展开 Compound 配置为去重后的有序叶子配置列表，同时进行环与嵌套深度兜底防护。 */
    public static List<RunConfiguration> resolveCompoundLeaves(RunConfiguration compound,
        Map<String, RunConfiguration> byId) {
        List<RunConfiguration> leaves = new ArrayList<>();
        collectLeaves(compound, byId, new HashSet<>(), new HashSet<>(), leaves, 0);
        return List.copyOf(leaves);
    }

    private static void dfsCheckCycles(String currentId, Map<String, RunConfiguration> graph,
        Map<String, Integer> state, int depth) {
        Checks.isTrue(depth <= MAX_COMPOUND_DEPTH,
            () -> new IllegalArgumentException("复合配置嵌套层级超过上限 " + MAX_COMPOUND_DEPTH));
        Integer mark = state.get(currentId);
        if (Integer.valueOf(1).equals(mark)) {
            throw new IllegalArgumentException("复合配置存在循环引用：" + currentId);
        }
        if (Integer.valueOf(2).equals(mark)) {
            return;
        }
        state.put(currentId, 1);
        RunConfiguration node = graph.get(currentId);
        if (node != null && node.isCompound()) {
            for (String childId : node.compoundIds()) {
                dfsCheckCycles(childId, graph, state, depth + 1);
            }
        }
        state.put(currentId, 2);
    }

    private static void collectLeaves(RunConfiguration current, Map<String, RunConfiguration> byId,
        Set<String> visiting, Set<String> emittedLeaves, List<RunConfiguration> leaves, int depth) {
        Checks.isTrue(depth <= MAX_COMPOUND_DEPTH,
            () -> new IllegalArgumentException("复合配置嵌套层级超过上限 " + MAX_COMPOUND_DEPTH));
        Checks.isTrue(visiting.add(current.id()), () -> new IllegalArgumentException("复合配置存在循环引用：" + current.id()));
        for (String childId : current.compoundIds()) {
            RunConfiguration child =
                Checks.isNotNull(byId.get(childId), () -> new IllegalArgumentException("复合配置引用的子配置不存在：" + childId));
            if (child.isCompound()) {
                collectLeaves(child, byId, visiting, emittedLeaves, leaves, depth + 1);
            } else if (emittedLeaves.add(child.id())) {
                leaves.add(child);
            }
        }
        visiting.remove(current.id());
    }

    private static Map<String, String> copyOrderedEnv(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey().strip(), entry.getValue());
            }
        }
        return copy.isEmpty() ? Map.of() : Collections.unmodifiableMap(copy);
    }

    private static List<String> copyOrderedIds(List<String> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String item : source) {
            String trimmed = Copies.trimmed(item);
            if (!trimmed.isEmpty()) {
                unique.add(trimmed);
            }
        }
        return unique.isEmpty() ? List.of() : List.copyOf(new ArrayList<>(unique));
    }

    /** 构造器：避免调用点传 14 个位置参数。 */
    public static final class Builder {
        private String id = "";
        private String name = "";
        private String kind = KIND_SHELL;
        private String command = "";
        private String debugCommand = "";
        private String workdir = "";
        private Map<String, String> env = Map.of();
        private String mainClass = "";
        private String modulePath = "";
        private List<String> compoundIds = List.of();
        private boolean autoDetected;
        private String sourceFile = "";
        private String debugKind = "";
        private String beforeLaunchCommand = "";

        public Builder id(String value) {
            this.id = value;
            return this;
        }

        public Builder name(String value) {
            this.name = value;
            return this;
        }

        public Builder kind(String value) {
            this.kind = value;
            return this;
        }

        public Builder command(String value) {
            this.command = value;
            return this;
        }

        public Builder debugCommand(String value) {
            this.debugCommand = value;
            return this;
        }

        public Builder workdir(String value) {
            this.workdir = value;
            return this;
        }

        public Builder env(Map<String, String> value) {
            this.env = value;
            return this;
        }

        public Builder mainClass(String value) {
            this.mainClass = value;
            return this;
        }

        public Builder modulePath(String value) {
            this.modulePath = value;
            return this;
        }

        public Builder compoundIds(List<String> value) {
            this.compoundIds = value;
            return this;
        }

        public Builder autoDetected(boolean value) {
            this.autoDetected = value;
            return this;
        }

        public Builder sourceFile(String value) {
            this.sourceFile = value;
            return this;
        }

        public Builder debugKind(String value) {
            this.debugKind = value;
            return this;
        }

        public Builder beforeLaunchCommand(String value) {
            this.beforeLaunchCommand = value;
            return this;
        }

        public RunConfiguration build() {
            return new RunConfiguration(id, name, kind, command, debugCommand, workdir, env, mainClass, modulePath,
                compoundIds, autoDetected, sourceFile, debugKind, beforeLaunchCommand);
        }
    }
}
