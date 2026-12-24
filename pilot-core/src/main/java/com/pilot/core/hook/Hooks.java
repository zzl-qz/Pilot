package com.pilot.core.hook;

import com.pilot.core.permission.PermissionMode;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 确定性生命周期钩子门面：负责加载用户级/工作区级/插件钩子配置、执行权限与信任守卫，
 * 并汇总结构化 JSON 决策与阻断结果（兼容 Claude Code 与 Pilot 钩子协议）
 */
@Slf4j
public class Hooks {

    public static final int VETO_EXIT_CODE = 2; // 显式否决退出码，无论是否声明 blockOnFailure 均强制阻断

    /**
     * 钩子生命周期事件枚举，名称同时兼容大驼峰协议名与下划线枚举名
     */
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

        /**
         * 忽略大小写与下划线解析事件名，不认识的配置键返回 null
         */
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
     * 单条钩子规格配置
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

        /**
         * {@code *} 全部命中，{@code a|b} 任一命中，末尾 {@code *} 做前缀匹配
         */
        public boolean matches(String toolName) {
            String target = toolName == null ? "" : toolName;
            return Arrays.stream(matcher.split("\\|")).map(String::strip).filter(part -> !part.isBlank())
                    .anyMatch(part -> part.equals("*") || part.equalsIgnoreCase(target)
                            || part.endsWith("*") && target.regionMatches(true, 0, part, 0, part.length() - 1));
        }
    }

    /**
     * 钩子标准输出中的结构化 JSON 决策
     */
    public record Decision(String decision, String reason, String additionalContext, Map<String, Object> updatedInput) {

        public static final Decision NONE = new Decision("", "", "", Map.of());

        public boolean blocks() {
            return "block".equalsIgnoreCase(decision) || "deny".equalsIgnoreCase(decision);
        }
    }

    /**
     * 钩子执行汇总结果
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
     * 因配置解析失败或契约不满足而被跳过的钩子组
     */
    public record Skipped(String matcher, String reason) {
    }

    /**
     * 已绑定的钩子命令条目（配置只描述命令，实际执行交由受控工具执行器完成）
     */
    public record Command(Event event, Spec spec, Path workspace, Path source, boolean requiresTrust) {

        public Command(Spec spec, Path workspace, Path source, boolean requiresTrust) {
            this(Event.PRE_TOOL_USE, spec, workspace, source, requiresTrust);
        }

        /**
         * 计算命令稳定 SHA-256 指纹：来源、事件、matcher、命令、阻断标记、超时与只读声明任一变更均触发重审
         */
        public String fingerprint() {
            String eventName = event == null ? "" : event.wireName();
            return "sha256:" + Sha256.hex(source + "\0" + eventName + "\0" + spec.matcher() + "\0" + spec.command()
                    + "\0" + spec.blockOnFailure() + "\0" + spec.timeoutSeconds() + "\0" + spec.readOnly());
        }
    }

    /**
     * 单条钩子命令执行结果
     */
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

    private final Map<Event, List<Command>> specs; // 按事件分组的已加载钩子命令
    private final List<Skipped> skipped; // 未加载的钩子诊断信息
    private final PermissionMode permissionMode; // 当前运行权限模式
    private final Boolean workspaceTrusted; // 工作区显式信任状态（null 表示交由 trustStore 或交互审批）
    private final HookTrustStore trustStore; // 工作区钩子指纹信任库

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

    /**
     * 绑定当前运行的权限模式；READ_ONLY 下阻断所有可能产生写副作用的钩子与全部工作区钩子
     */
    public Hooks withPermissionMode(PermissionMode mode) {
        if (this.permissionMode == mode) {
            return this;
        }
        return new Hooks(specs, skipped, mode, workspaceTrusted, trustStore);
    }

    /**
     * 便捷开关：启用或关闭严格只读模式守卫
     */
    public Hooks withReadOnly(boolean readOnly) {
        return withPermissionMode(readOnly ? PermissionMode.READ_ONLY : null);
    }

    /**
     * 显式设置工作区级钩子的信任开关；false 时一律跳过不执行
     */
    public Hooks withWorkspaceTrust(boolean trusted) {
        return new Hooks(specs, skipped, permissionMode, trusted, trustStore);
    }

    /**
     * 绑定工作区钩子 SHA-256 指纹信任库；启用后未信任的工作区钩子在执行前直接拦截并记审计日志
     */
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
     * 判断钩子是否允许在 READ_ONLY 模式下执行：
     * 工作区级钩子一律禁止；用户级钩子仅在显式声明 readOnly=true 且通过 {@link HookReadOnlyValidator} 校验时放行
     */
    public static boolean isAllowedInReadOnly(Command command) {
        return command != null && !command.requiresTrust() && command.spec().readOnly()
                && HookReadOnlyValidator.isSafeReadOnlyCommand(command.spec().command());
    }

    /**
     * 读取用户级与工作区级配置并合并；任何读取或格式问题都退化为无钩子，不阻断运行
     */
    public static Hooks load(Path workspace) {
        return load(workspace, Path.of(System.getProperty("user.home", ".")));
    }

    public static Hooks load(Path workspace, Path userHome) {
        return load(workspace, userHome, List.of());
    }

    /**
     * 读取用户级、工作区级、活跃插件包与附加钩子配置并合并；任何读取或格式问题不阻断运行
     */
    public static Hooks load(Path workspace, Path userHome, List<Path> extraHookFiles) {
        HookConfigLoader.LoadedHooks loaded = HookConfigLoader.load(workspace, userHome, extraHookFiles);
        return loaded.getSpecs().isEmpty() && loaded.getSkipped().isEmpty()
                ? none()
                : new Hooks(loaded.getSpecs(), loaded.getSkipped());
    }

    public boolean hasHooks(Event event) {
        return event != null && !specs.getOrDefault(event, List.of()).isEmpty();
    }

    /**
     * 没有执行上下文时拒绝执行，避免新增调用方绕过权限
     */
    public Result run(Event event, String toolName) {
        return run(event, toolName, command -> new CommandResult("ERROR: 钩子缺少受控执行上下文，未执行", false, false));
    }

    /**
     * 依次执行命中当前事件与工具名的所有钩子，汇总输出、附加上下文和入参改写；遇到阻断立刻短路返回
     */
    public Result run(Event event, String toolName, Runner runner) {
        // 先按事件和 matcher 筛出命中的钩子，没命中直接返回空结果
        List<Command> matched = specs.getOrDefault(event, List.of()).stream()
                .filter(command -> command.spec().matches(toolName)).toList();
        if (matched.isEmpty()) {
            return Result.NONE;
        }

        // 只有前置或关口类事件支持阻断主流程；事后通知类事件只收集输出不拦路
        StringBuilder out = new StringBuilder();
        StringBuilder extraContext = new StringBuilder();
        Map<String, Object> updatedInput = new LinkedHashMap<>();
        boolean canBlockEvent = event == Event.PRE_TOOL_USE || event == Event.USER_PROMPT_SUBMIT
                || event == Event.STOP || event == Event.SUBAGENT_START;

        // 顺序逐条跑：先过只读/信任守卫，再跑真实命令并解析退出码 2 否决与 JSON 决策
        for (Command command : matched) {
            String guardDenial = checkExecutionGuard(event, toolName, command);
            CommandResult result =
                    guardDenial != null ? new CommandResult(guardDenial, false, false) : runner.run(command);
            boolean vetoByExitCode = result.executed() && result.exitCode() == VETO_EXIT_CODE;
            Decision decision = result.executed() && (result.ok() || vetoByExitCode)
                    ? HookDecisionParser.parse(result.rawStdout())
                    : Decision.NONE;
            // PreToolUse 如果钩子本身没执行成（被守卫拦截或审批拒绝），必须保守阻断该工具调用
            boolean blocking = (event == Event.PRE_TOOL_USE && !result.executed()) || (canBlockEvent
                    && (vetoByExitCode || (command.spec().blockOnFailure() && !result.ok()) || decision.blocks()));

            // 汇总附加注入上下文、PreToolUse 入参改写和展示文案
            if (!decision.additionalContext().isBlank()) {
                HookDecisionParser.appendLine(extraContext, decision.additionalContext());
            }
            if (event == Event.PRE_TOOL_USE && !decision.updatedInput().isEmpty()) {
                updatedInput.putAll(decision.updatedInput());
            }
            String displayText = HookDecisionParser.resolveDisplayText(decision, result, vetoByExitCode);
            if (displayText != null && !displayText.isBlank()) {
                HookDecisionParser.appendLine(out, displayText);
            }

            // 只要有一条钩子判阻断，立刻短路不再跑后面的钩子
            if (blocking) {
                return new Result(HookDecisionParser.clip(out.toString()), true,
                        HookDecisionParser.clip(extraContext.toString()), updatedInput);
            }
        }
        return new Result(HookDecisionParser.clip(out.toString()), false,
                HookDecisionParser.clip(extraContext.toString()), updatedInput);
    }

    /**
     * 钩子执行前的双重安全守卫：先查只读模式边界，再查工作区指纹信任
     */
    private String checkExecutionGuard(Event event, String toolName, Command command) {
        String sourceName = command.source() == null ? "unknown" : String.valueOf(command.source().getFileName());
        String readOnlyDenial = checkReadOnlyGuard(event, toolName, command, sourceName);
        if (readOnlyDenial != null) return readOnlyDenial;
        return checkWorkspaceTrustGuard(event, toolName, command, sourceName);
    }

    /**
     * 只读模式守卫：拦掉全部工作区钩子以及未通过安全白名单校验的用户级钩子
     */
    private String checkReadOnlyGuard(Event event, String toolName, Command command, String sourceName) {
        if (permissionMode != PermissionMode.READ_ONLY) return null;
        if (command.requiresTrust()) {
            log.warn("AUDIT hook skipped in READ_ONLY mode (workspace hook): event={}, tool={}, source={}",
                    event.wireName(), toolName, command.source());
            return "ERROR: [AUDIT] READ_ONLY 模式禁止执行工作区钩子（" + sourceName + "），已跳过";
        }
        if (isAllowedInReadOnly(command)) return null;
        log.warn(
                "AUDIT hook blocked in READ_ONLY mode (non-readonly command): event={}, tool={}, source={}, declaredReadOnly={}",
                event.wireName(), toolName, command.source(), command.spec().readOnly());
        return "ERROR: [AUDIT] READ_ONLY 模式禁止执行可能产生写副作用的钩子命令（" + sourceName
                + "），需显式声明 readOnly=true 并通过只读安全校验";
    }

    /**
     * 工作区钩子信任守卫：工作区明确不受信任或指纹不在信任库里时，直接拦截并记审计日志
     */
    private String checkWorkspaceTrustGuard(Event event, String toolName, Command command, String sourceName) {
        // 用户级/插件级钩子不走工作区信任校验
        if (!command.requiresTrust()) return null;

        // 显式标了不信任整个工作区，直接全部拦截
        if (Boolean.FALSE.equals(workspaceTrusted)) {
            log.warn("AUDIT workspace hook skipped (untrusted workspace): event={}, tool={}, source={}",
                    event.wireName(), toolName, command.source());
            return "ERROR: [AUDIT] 未受信任工作区禁止执行项目钩子（" + sourceName + "），请先显式信任工作区";
        }

        // 未配信任库（走交互审批）、已整仓信任或指纹已登记的放行，否则拦下
        if (trustStore == null || Boolean.TRUE.equals(workspaceTrusted)
                || trustStore.isTrusted(command.workspace(), command.fingerprint())) {
            return null;
        }
        log.warn(
                "AUDIT workspace hook skipped (untrusted fingerprint): event={}, tool={}, source={}, fingerprint={}",
                event.wireName(), toolName, command.source(), command.fingerprint());
        return "ERROR: [AUDIT] 工作区钩子未获显式指纹信任（" + sourceName + "），已跳过执行";
    }

    static Decision parseDecision(String stdout) {
        return HookDecisionParser.parse(stdout);
    }

    /**
     * 已加载的钩子清单（按事件顺序展开），用于诊断与升级前预览
     */
    public List<Command> commands() {
        List<Command> all = new ArrayList<>();
        for (Event event : Event.values()) {
            all.addAll(specs.getOrDefault(event, List.of()));
        }
        return List.copyOf(all);
    }

    /**
     * 因配置错误或契约不满足而未加载的钩子组
     */
    public List<Skipped> skipped() {
        return skipped;
    }
}
