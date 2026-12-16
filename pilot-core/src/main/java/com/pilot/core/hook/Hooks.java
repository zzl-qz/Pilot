package com.pilot.core.hook;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.contract.Contracts;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/**
 * 确定性钩子：与 Claude Code / Codex 一致，把「编辑后自动格式化」「写文件前跑检查」这类
 * 每次都要做、又不该消耗模型注意力的事情从提示词里拿出来，交给配置决定。
 *
 * <p>配置来自工作区 {@code .pilot/settings.json} 与用户级 {@code ~/.pilot/settings.json}（工作区优先），
 * 格式兼容 Claude Code：
 * <pre>{@code
 * {
 *   "hooks": {
 *     "PostToolUse": [
 *       { "matcher": "edit_file|create_file|apply_patch",
 *         "hooks": [ { "type": "command", "command": "mvn -q spotless:apply" } ] }
 *     ],
 *     "PreToolUse": [
 *       { "matcher": "run_command", "command": "echo ok", "blockOnFailure": true }
 *     ]
 *   }
 * }
 * }</pre>
 *
 * <p>配置不是执行授权：工作区钩子必须逐条确认，所有钩子遵守当前命令权限和执行后端。
 * PreToolUse 被拒绝或跳过时阻止原工具；已执行命令退出失败时按 {@code blockOnFailure} 处理。
 */
public final class Hooks {

    public enum Event {
        PRE_TOOL_USE("PreToolUse"), POST_TOOL_USE("PostToolUse"), POST_TOOL_USE_FAILURE("PostToolUseFailure"),
        USER_PROMPT_SUBMIT("UserPromptSubmit"), STOP("Stop"), PRE_COMPACT("PreCompact"), SESSION_START("SessionStart"),
        SESSION_END("SessionEnd"), SUBAGENT_START("SubagentStart"), SUBAGENT_STOP("SubagentStop"),
        NOTIFICATION("Notification");

        private final String wireName;

        Event(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Event parse(String value) {
            if (value == null) {
                return null;
            }
            String normalized = value.strip().toLowerCase(Locale.ROOT).replace("_", "");
            for (Event event : values()) {
                if (event.wireName().toLowerCase(Locale.ROOT).equals(normalized)) {
                    return event;
                }
            }
            return null;
        }
    }

    /**
     * @param blockOnFailure PreToolUse / UserPromptSubmit / Stop / SubagentStart 退出码非 0 时阻止
     * @param readOnly       显式声明该钩子命令仅执行只读检查；在 READ_ONLY 模式下仍须非工作区来源且通过只读安全校验
     */
    public record Spec(String matcher, String command, long timeoutSeconds, boolean blockOnFailure, boolean readOnly) {
        public Spec(String matcher, String command, long timeoutSeconds, boolean blockOnFailure) {
            this(matcher, command, timeoutSeconds, blockOnFailure, false);
        }

        public Spec {
            matcher = Copies.trimmedOr(matcher, "*");
            command = Copies.trimmed(command);
            timeoutSeconds = timeoutSeconds <= 0 ? 60 : Math.min(timeoutSeconds, 300);
        }

        /** {@code *} 全部命中，{@code a|b} 任一命中，末尾 {@code *} 做前缀匹配。 */
        public boolean matches(String toolName) {
            String target = toolName == null ? "" : toolName;
            return Arrays.stream(matcher.split("\\|")).map(String::strip).filter(part -> !part.isBlank())
                .anyMatch(part -> part.equals("*") || part.equalsIgnoreCase(target)
                    || part.endsWith("*") && target.regionMatches(true, 0, part, 0, part.length() - 1));
        }
    }

    /** 钩子标准输出中的结构化 JSON 决策（兼容 Claude Code 与 Pilot 钩子协议）。 */
    public record Decision(String decision, String reason, String additionalContext, Map<String, Object> updatedInput) {
        public static final Decision NONE = new Decision("", "", "", Map.of());

        public boolean blocks() {
            return "block".equalsIgnoreCase(decision) || "deny".equalsIgnoreCase(decision);
        }
    }

    /**
     * 钩子执行汇总结果。
     *
     * @param output            回注给模型或日志的文本输出
     * @param blocked           是否要求阻止当前动作（PreToolUse / UserPromptSubmit / Stop / SubagentStart）
     * @param additionalContext 钩子 JSON 协议返回的附加提示上下文
     * @param updatedInput      PreToolUse 钩子 JSON 协议返回的参数改写（空映射表示不改写）
     */
    public record Result(String output, boolean blocked, String additionalContext, Map<String, Object> updatedInput) {
        public static final Result NONE = new Result("", false, "", Map.of());

        public Result {
            output = Copies.text(output);
            additionalContext = Copies.text(additionalContext);
            updatedInput = Copies.map(updatedInput);
        }

        public Result(String output, boolean blocked) {
            this(output, blocked, "", Map.of());
        }
    }

    /**
     * 因契约不满足而被跳过的钩子组。
     *
     * @param matcher 配置里写的 matcher，便于用户对照配置文件
     * @param reason  具体缺什么；升级前体检和能力页直接展示这句
     */
    public record Skipped(String matcher, String reason) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Hooks.class);
    private static final int MAX_OUTPUT_CHARS = 8_000;

    private final Map<Event, List<Command>> specs;
    /** 因契约不满足而没有加载的钩子组；只用于诊断与升级前预览，不参与执行。 */
    private final List<Skipped> skipped;
    private final PermissionMode permissionMode;
    private final Boolean workspaceTrusted;
    private final HookTrustStore trustStore;

    private Hooks(Map<Event, List<Command>> specs, List<Skipped> skipped) {
        this(specs, skipped, null, null, null);
    }

    private Hooks(Map<Event, List<Command>> specs, List<Skipped> skipped, PermissionMode permissionMode,
        Boolean workspaceTrusted, HookTrustStore trustStore) {
        this.specs = Map.copyOf(specs);
        this.skipped = List.copyOf(skipped);
        this.permissionMode = permissionMode;
        this.workspaceTrusted = workspaceTrusted;
        this.trustStore = trustStore;
    }

    public static Hooks none() {
        return new Hooks(Map.of(), List.of());
    }

    /** 绑定当前运行的权限模式；{@link PermissionMode#READ_ONLY} 下阻断所有可能产生写副作用的钩子与全部工作区钩子。 */
    public Hooks withPermissionMode(PermissionMode mode) {
        if (this.permissionMode == mode) {
            return this;
        }
        return new Hooks(specs, skipped, mode, workspaceTrusted, trustStore);
    }

    /** 便捷开关：启用/关闭严格只读模式守卫。 */
    public Hooks withReadOnly(boolean readOnly) {
        return withPermissionMode(readOnly ? PermissionMode.READ_ONLY : null);
    }

    /** 显式设置工作区级钩子（如 {@code .pilot/hooks.json} / {@code .pilot/settings.json}）的信任开关；{@code false} 时一律跳过不执行。 */
    public Hooks withWorkspaceTrust(boolean trusted) {
        return new Hooks(specs, skipped, permissionMode, trusted, trustStore);
    }

    /** 绑定工作区钩子 SHA-256 指纹信任库；启用后未信任的工作区钩子在执行前直接被拦截并记审计日志。 */
    public Hooks withTrustStore(HookTrustStore trustStore) {
        return new Hooks(specs, skipped, permissionMode, workspaceTrusted, trustStore);
    }

    public PermissionMode permissionMode() {
        return permissionMode;
    }

    public boolean readOnlyMode() {
        return permissionMode == PermissionMode.READ_ONLY;
    }

    /**
     * 判断钩子是否允许在 {@code READ_ONLY} 模式下执行：
     * 工作区级钩子一律禁止；用户级钩子仅在显式声明 {@code readOnly=true} 且通过 {@link HookReadOnlyValidator} 校验时放行。
     */
    public static boolean isAllowedInReadOnly(Command command) {
        return command != null && !command.requiresTrust() && command.spec().readOnly()
            && HookReadOnlyValidator.isSafeReadOnlyCommand(command.spec().command());
    }

    /** 读取用户级与工作区级配置并合并；任何读取或格式问题都退化为「没有钩子」，不阻断运行。 */
    public static Hooks load(Path workspace) {
        return load(workspace, Path.of(System.getProperty("user.home", ".")));
    }

    public static Hooks load(Path workspace, Path userHome) {
        return load(workspace, userHome, List.of());
    }

    /** 读取用户级、工作区级、活跃插件包与附加钩子配置并合并；任何读取或格式问题不阻断运行。 */
    public static Hooks load(Path workspace, Path userHome, List<Path> extraHookFiles) {
        Map<Event, List<Command>> merged = new LinkedHashMap<>();
        List<Skipped> skipped = new ArrayList<>();
        merge(merged, userHome.resolve(".pilot").resolve("settings.json"), workspace, false, skipped);
        merge(merged, userHome.resolve(".pilot").resolve("settings.local.json"), workspace, false, skipped);
        if (workspace != null) {
            merge(merged, workspace.resolve(".pilot").resolve("settings.json"), workspace, true, skipped);
            merge(merged, workspace.resolve(".pilot").resolve("settings.local.json"), workspace, true, skipped);
            merge(merged, workspace.resolve(".pilot").resolve("hooks.json"), workspace, true, skipped);
        }
        Set<Path> bundleHooks = new LinkedHashSet<>();
        Path userPlugins = userHome == null ? null : userHome.resolve(".pilot").resolve("plugins");
        bundleHooks.addAll(PluginBundleRegistry.forWorkspace(userPlugins, workspace).activeHookFiles());
        if (extraHookFiles != null) {
            for (Path extra : extraHookFiles) {
                if (extra != null) {
                    bundleHooks.add(extra.toAbsolutePath().normalize());
                }
            }
        }
        for (Path hookFile : bundleHooks) {
            merge(merged, hookFile, workspace, false, skipped);
        }
        return merged.isEmpty() && skipped.isEmpty() ? none() : new Hooks(merged, skipped);
    }

    private static void merge(Map<Event, List<Command>> target, Path file, Path workspace, boolean workspaceConfig,
        List<Skipped> skipped) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<?, ?> root;
        try {
            root = Jsons.readMapFile(file);
        } catch (IOException | RuntimeException e) {
            skipped.add(new Skipped("配置文件", "读取配置失败 " + file + "：" + e.getMessage()));
            return;
        }
        Object hooks = root == null ? null : root.get("hooks");
        Map<?, ?> groups = hooks instanceof Map<?, ?> nested ? nested : root;
        if (groups == null || groups.isEmpty()) {
            return;
        }
        for (Map.Entry<?, ?> entry : groups.entrySet()) {
            Event event = Event.parse(String.valueOf(entry.getKey()));
            if (event == null) {
                continue;
            }
            List<Spec> parsed = parseSpecs(entry.getValue(), skipped);
            if (parsed.isEmpty()) {
                continue;
            }
            Path source;
            try {
                source = file.toRealPath();
            } catch (IOException invalidSource) {
                continue;
            }
            Path canonicalWorkspace = null;
            if (workspace != null) {
                try {
                    canonicalWorkspace = workspace.toRealPath();
                } catch (IOException ignored) {
                    canonicalWorkspace = workspace.toAbsolutePath().normalize();
                }
            }
            boolean needsTrust = workspaceConfig || canonicalWorkspace != null && source.startsWith(canonicalWorkspace);
            Path directory = canonicalWorkspace == null
                ? Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize() : canonicalWorkspace;
            for (Spec spec : parsed) {
                target.computeIfAbsent(event, key -> new ArrayList<>())
                    .add(new Command(event, spec, directory, source, needsTrust));
            }
        }
    }

    private static List<Spec> parseSpecs(Object value, List<Skipped> skipped) {
        List<Spec> specs = new ArrayList<>();
        if (!(value instanceof List<?> items)) {
            return specs;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> group)) {
                continue;
            }
            String matcher = Jsons.asText(group.get("matcher"));
            long timeout = Jsons.asLong(group.get("timeoutSeconds"), 0);
            boolean block = Boolean.parseBoolean(Jsons.asText(group.get("blockOnFailure")));
            boolean readOnly = Boolean.parseBoolean(Jsons.asText(group.get("readOnly")));
            // 契约声明：这一组钩子依赖哪些能力。缺必需契约时整组不加载，并记下原因，
            // 而不是让它悄悄不触发——钩子失效本来就不报错，再静默跳过就根本查不出来。
            List<String> requires = contractRefs(group.get("requires"));
            Contracts.Check check = Contracts.check(requires);
            if (!check.satisfied()) {
                skipped.add(new Skipped(matcher, check.describe()));
                continue;
            }
            // 标准格式：hooks 数组里的 command；简化格式：直接给 command
            if (group.get("hooks") instanceof List<?> nested) {
                for (Object hook : nested) {
                    if (hook instanceof Map<?, ?> entry) {
                        String command = Jsons.asText(entry.get("command"));
                        if (!command.isBlank()) {
                            long itemTimeout = entry.containsKey("timeoutSeconds")
                                ? Jsons.asLong(entry.get("timeoutSeconds"), timeout) : timeout;
                            boolean itemBlock = entry.containsKey("blockOnFailure")
                                ? Boolean.parseBoolean(Jsons.asText(entry.get("blockOnFailure"))) : block;
                            boolean itemReadOnly = entry.containsKey("readOnly")
                                ? Boolean.parseBoolean(Jsons.asText(entry.get("readOnly"))) : readOnly;
                            specs.add(new Spec(matcher, command, itemTimeout, itemBlock, itemReadOnly));
                        }
                    }
                }
            }
            String direct = Jsons.asText(group.get("command"));
            if (!direct.isBlank()) {
                specs.add(new Spec(matcher, direct, timeout, block, readOnly));
            }
        }
        return specs;
    }

    /** 契约声明既接受列表也接受逗号分隔文本。 */
    private static List<String> contractRefs(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list.stream().filter(entry -> entry instanceof String).map(entry -> ((String)entry).strip())
                .filter(entry -> !entry.isBlank()).toList();
        }
        String raw = Jsons.asText(value);
        return raw.isBlank() ? List.of()
            : Arrays.stream(raw.split("[,，\\s]+")).filter(entry -> !entry.isBlank()).toList();
    }

    /** 配置只描述命令；执行必须交给当前工具执行器进行权限、审批和隔离检查。 */
    public record Command(Event event, Spec spec, Path workspace, Path source, boolean requiresTrust) {
        public Command(Spec spec, Path workspace, Path source, boolean requiresTrust) {
            this(Event.PRE_TOOL_USE, spec, workspace, source, requiresTrust);
        }

        /** 命令的稳定 SHA-256 指纹：配置文件、事件类型、matcher、超时、阻断标记、只读声明或命令任一改动都会触发重新审批。 */
        public String fingerprint() {
            String eventName = event == null ? "" : event.wireName();
            return "sha256:" + Sha256.hex(source + "\0" + eventName + "\0" + spec.matcher() + "\0" + spec.command()
                + "\0" + spec.blockOnFailure() + "\0" + spec.timeoutSeconds() + "\0" + spec.readOnly());
        }
    }

    /** 约定退出码 2 为显式否决码（兼容 Antigravity / Claude Code），无论是否声明 blockOnFailure 均强制阻断。 */
    public static final int VETO_EXIT_CODE = 2;

    public record CommandResult(String output, boolean ok, boolean executed, String rawStdout, int exitCode) {
        public CommandResult(String output, boolean ok, boolean executed, String rawStdout) {
            this(output, ok, executed, rawStdout, ok ? 0 : 1);
        }

        public CommandResult(String output, boolean ok, boolean executed) {
            this(output, ok, executed, output == null ? "" : output, ok ? 0 : 1);
        }
    }

    @FunctionalInterface
    public interface Runner {
        CommandResult run(Command command);
    }

    public boolean hasHooks(Event event) {
        return event != null && !specs.getOrDefault(event, List.of()).isEmpty();
    }

    /** 没有执行上下文时拒绝执行，避免新增调用方绕过权限。 */
    public Result run(Event event, String toolName) {
        return run(event, toolName, command -> new CommandResult("ERROR: 钩子缺少受控执行上下文，未执行", false, false));
    }

    public Result run(Event event, String toolName, Runner runner) {
        List<Command> matched =
            specs.getOrDefault(event, List.of()).stream().filter(command -> command.spec().matches(toolName)).toList();
        if (matched.isEmpty()) {
            return Result.NONE;
        }
        StringBuilder out = new StringBuilder();
        StringBuilder extraContext = new StringBuilder();
        Map<String, Object> updatedInput = new LinkedHashMap<>();
        boolean canBlockEvent = event == Event.PRE_TOOL_USE || event == Event.USER_PROMPT_SUBMIT || event == Event.STOP
            || event == Event.SUBAGENT_START;
        for (Command command : matched) {
            String guardDenial = checkExecutionGuard(event, toolName, command);
            CommandResult result =
                guardDenial != null ? new CommandResult(guardDenial, false, false) : runner.run(command);
            boolean vetoByExitCode = result.executed() && result.exitCode() == VETO_EXIT_CODE;
            Decision decision = result.executed() && (result.ok() || vetoByExitCode) ? parseDecision(result.rawStdout())
                : Decision.NONE;
            boolean blocking = (event == Event.PRE_TOOL_USE && !result.executed()) || (canBlockEvent
                && (vetoByExitCode || (command.spec().blockOnFailure() && !result.ok()) || decision.blocks()));
            if (!decision.additionalContext().isBlank()) {
                appendLine(extraContext, decision.additionalContext());
            }
            if (event == Event.PRE_TOOL_USE && !decision.updatedInput().isEmpty()) {
                updatedInput.putAll(decision.updatedInput());
            }
            String displayText = (decision.blocks() || vetoByExitCode) && !decision.reason().isBlank()
                ? decision.reason() : !decision.additionalContext().isBlank() && isPureJsonObject(result.rawStdout())
                    ? decision.additionalContext() : result.output();
            if (displayText != null && !displayText.isBlank()) {
                appendLine(out, displayText);
            }
            if (blocking) {
                return new Result(clip(out.toString()), true, clip(extraContext.toString()), updatedInput);
            }
        }
        return new Result(clip(out.toString()), false, clip(extraContext.toString()), updatedInput);
    }

    private String checkExecutionGuard(Event event, String toolName, Command command) {
        String sourceName = command.source() == null ? "unknown" : String.valueOf(command.source().getFileName());
        if (permissionMode == PermissionMode.READ_ONLY) {
            if (command.requiresTrust()) {
                LOG.warn("AUDIT hook skipped in READ_ONLY mode (workspace hook): event={}, tool={}, source={}",
                    event.wireName(), toolName, command.source());
                return "ERROR: [AUDIT] READ_ONLY 模式禁止执行工作区钩子（" + sourceName + "），已跳过";
            }
            if (!isAllowedInReadOnly(command)) {
                LOG.warn(
                    "AUDIT hook blocked in READ_ONLY mode (non-readonly command): event={}, tool={}, source={}, declaredReadOnly={}",
                    event.wireName(), toolName, command.source(), command.spec().readOnly());
                return "ERROR: [AUDIT] READ_ONLY 模式禁止执行可能产生写副作用的钩子命令（" + sourceName + "），需显式声明 readOnly=true 并通过只读安全校验";
            }
        }
        if (command.requiresTrust()) {
            if (Boolean.FALSE.equals(workspaceTrusted)) {
                LOG.warn("AUDIT workspace hook skipped (untrusted workspace): event={}, tool={}, source={}",
                    event.wireName(), toolName, command.source());
                return "ERROR: [AUDIT] 未受信任工作区禁止执行项目钩子（" + sourceName + "），请先显式信任工作区";
            }
            if (trustStore != null && !Boolean.TRUE.equals(workspaceTrusted)
                && !trustStore.isTrusted(command.workspace(), command.fingerprint())) {
                LOG.warn(
                    "AUDIT workspace hook skipped (untrusted fingerprint): event={}, tool={}, source={}, fingerprint={}",
                    event.wireName(), toolName, command.source(), command.fingerprint());
                return "ERROR: [AUDIT] 工作区钩子未获显式指纹信任（" + sourceName + "），已跳过执行";
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static Decision parseDecision(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return Decision.NONE;
        }
        String trimmed = stdout.strip();
        String candidate = trimmed.startsWith("{") && trimmed.endsWith("}") ? trimmed : lastJsonLine(trimmed);
        if (candidate == null) {
            return Decision.NONE;
        }
        try {
            JsonNode node = Jsons.readTree(candidate);
            if (node == null || !node.isObject()) {
                return Decision.NONE;
            }
            JsonNode specific = node.path("hookSpecificOutput");
            String decision = Copies.firstNonBlank(node.path("decision").asString(""),
                specific.path("permissionDecision").asString(""), node.path("permissionDecision").asString(""));
            if (node.has("continue") && !node.path("continue").asBoolean(true) && decision.isEmpty()) {
                decision = "block";
            }
            String reason = Copies.firstNonBlank(node.path("reason").asString(""),
                specific.path("permissionDecisionReason").asString(""), node.path("systemMessage").asString(""));
            String additionalContext = Copies.firstNonBlank(node.path("additionalContext").asString(""),
                specific.path("additionalContext").asString(""));
            JsonNode inputNode = node.has("updatedInput") ? node.path("updatedInput") : specific.path("updatedInput");
            Map<String, Object> updatedInput = Map.of();
            if (inputNode.isObject()) {
                Map<String, Object> converted = Jsons.mapper().convertValue(inputNode, Map.class);
                if (converted != null && !converted.isEmpty()) {
                    updatedInput = Map.copyOf(converted);
                }
            }
            if (decision.isEmpty() && reason.isEmpty() && additionalContext.isEmpty() && updatedInput.isEmpty()) {
                return Decision.NONE;
            }
            return new Decision(decision, reason, additionalContext, updatedInput);
        } catch (RuntimeException ignored) {
            return Decision.NONE;
        }
    }

    private static boolean isPureJsonObject(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.strip();
        return trimmed.startsWith("{") && trimmed.endsWith("}");
    }

    private static String lastJsonLine(String text) {
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (line.startsWith("{") && line.endsWith("}")) {
                return line;
            }
        }
        return null;
    }

    private static void appendLine(StringBuilder out, String text) {
        if (out.length() > 0) {
            out.append('\n');
        }
        out.append(text);
    }

    /**
     * 已加载的钩子清单，按事件顺序展开。
     *
     * <p>只用于诊断与升级前预览：让用户看到「这条 matcher 指向的工具还在不在」，
     * 不触发任何执行，也不改变加载结果。
     */
    public List<Command> commands() {
        List<Command> all = new ArrayList<>();
        for (Event event : Event.values()) {
            all.addAll(specs.getOrDefault(event, List.of()));
        }
        return List.copyOf(all);
    }

    /** 因契约不满足而没有加载的钩子组；为空表示全部按配置生效。 */
    public List<Skipped> skipped() {
        return skipped;
    }

    /** 输出过长时截断，避免钩子日志把上下文撑爆。 */
    private static String clip(String value) {
        String trimmed = value.strip();
        return trimmed.length() <= MAX_OUTPUT_CHARS ? trimmed : trimmed.substring(0, MAX_OUTPUT_CHARS) + "\n…";
    }

}
