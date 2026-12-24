package com.pilot.core.hook;

import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.exec.ExecutionIsolation;
import com.pilot.core.exec.ExecutionLimits;
import com.pilot.core.exec.ExecutionRequest;
import com.pilot.core.exec.ExecutionResult;
import com.pilot.core.exec.ExecutionSettings;
import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.tool.Tool;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内部钩子命令执行适配器：由工具执行器按需构造（不暴露给模型），统一复用 run_command 的权限、审批与沙箱隔离链路
 */
@Slf4j
public class HookCommandTool implements Tool {

    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final int MAX_STDIN_RESPONSE_CHARS = 8_000; // 透传到 stdin 的工具响应最大字符数

    private final Hooks.Command command; // 待执行的钩子命令描述
    private final ExecutionBackends.Selection selection; // 外部注入的执行后端选择（null 时按系统属性解析）
    private final HookTrustStore trustStore; // 工作区钩子指纹信任库
    private final PermissionMode permissionMode; // 当前运行权限模式
    private Hooks.CommandResult result; // 最近一次执行结果

    public HookCommandTool(Hooks.Command command, ExecutionBackends.Selection selection) {
        this(command, selection, null, null);
    }

    public HookCommandTool(Hooks.Command command, ExecutionBackends.Selection selection, HookTrustStore trustStore) {
        this(command, selection, trustStore, null);
    }

    public HookCommandTool(Hooks.Command command, ExecutionBackends.Selection selection, HookTrustStore trustStore,
            PermissionMode permissionMode) {
        this.command = command;
        this.selection = selection;
        this.trustStore = trustStore;
        this.permissionMode = permissionMode;
    }

    @Override
    public String name() {
        return ToolNames.RUN_COMMAND;
    }

    @Override
    public String description() {
        return "执行配置钩子；遵守当前命令权限与隔离策略";
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of("type", "object");
    }

    @Override
    public boolean readOnly() {
        return Hooks.isAllowedInReadOnly(command);
    }

    /**
     * 判断本次钩子执行前是否需要弹窗审批：用户级免审，工作区级查指纹信任库，没信任过就必须审
     */
    @Override
    public boolean confirm(Map<String, Object> args) {
        if (!command.requiresTrust()) {
            return false;
        }
        return trustStore == null || !trustStore.isTrusted(command.workspace(), command.fingerprint());
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return confirm(args);
    }

    /**
     * 拼出给用户看的审批说明，明确标出来源、触发事件、指纹和实际要跑的命令
     */
    @Override
    public String approvalDescription(Map<String, Object> args) {
        return "配置钩子将执行 shell 命令。本次确认只适用于此命令：\n来源=" + command.source() + "\n工作区=" + command.workspace() + "\n触发="
                + args.get("event") + " / " + args.get("trigger_tool") + "\n指纹=" + command.fingerprint() + "\n命令="
                + command.spec().command();
    }

    /**
     * 把钩子指纹与工作区绑定到审批上下文，供审批通过后写入指纹信任库
     */
    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return Map.of("hookFingerprint", command.fingerprint(), "hookWorkspace", command.workspace().toString(),
                "source", command.source().toString());
    }

    /**
     * 在权限、隔离和 OS 沙箱约束下实际跑这条钩子命令，并把结果缓存到 result 供调用方读取
     */
    @Override
    public String execute(Map<String, Object> args) {
        // 只读模式下执行前二次守卫，阻断任何未通过只读校验的钩子命令
        if (permissionMode == PermissionMode.READ_ONLY && !Hooks.isAllowedInReadOnly(command)) {
            log.warn("AUDIT HookCommandTool blocked in READ_ONLY mode: source={}, requiresTrust={}, declaredReadOnly={}",
                    command.source(), command.requiresTrust(), command.spec().readOnly());
            result = new Hooks.CommandResult(
                    "ERROR: [AUDIT] READ_ONLY 模式禁止执行可能产生写副作用或来自工作区的钩子命令（" + command.source().getFileName() + "）",
                    false, false);
            return result.output();
        }

        // 校验执行后端与容器隔离可用性
        ExecutionBackends.Selection selected =
                selection == null ? ExecutionBackends.select(ExecutionSettings.fromSystemProperties()) : selection;
        if (selected.degraded() || !selected.backend().available()
                || selected.requested() == ExecutionIsolation.CONTAINER && !selected.isolated()) {
            result = new Hooks.CommandResult("ERROR: 钩子所需隔离不可用，未执行：" + selected.reason(), false, false);
            return result.output();
        }

        // 组装受限执行请求，并在非容器隔离下套用 OS 沙箱
        ExecutionLimits base = selected.settings().limits();
        ExecutionLimits limits = new ExecutionLimits(
                Math.min(command.spec().timeoutSeconds(), base.timeoutSeconds() > 0 ? base.timeoutSeconds() : 300),
                Math.min(32000, base.maxOutputBytes()), base.memoryMb(), base.cpus(), base.pidsLimit());
        Map<String, String> env = hookEnv(args);
        String stdinPayload = hookStdinJson(args);
        ExecutionRequest request = new ExecutionRequest(ProcessSupport.hookShell(command.spec().command()),
                command.spec().command(), command.workspace(), command.workspace(), env, selected.settings().network(),
                limits).withStdin(stdinPayload);
        OsSandbox.Launch sandbox = selected.isolated() ? null : wrapOsSandbox(request);
        if (sandbox != null && sandbox.command().isEmpty()) {
            sandbox.cleanup();
            result = new Hooks.CommandResult("ERROR: " + sandbox.label(), false, false);
            return result.output();
        }
        String sandboxLabel = sandbox == null ? "" : "\n" + sandbox.label();
        if (sandbox != null) {
            request = applySandboxLaunch(request, sandbox);
        }

        // 真正执行命令，finally 里务必清理沙箱临时目录免得泄露
        ExecutionResult executed;
        try {
            executed = selected.backend().run(request);
        } finally {
            if (sandbox != null) {
                sandbox.cleanup();
            }
        }

        // 整理输出文本并记下原始 stdout 与退出码，供后续 JSON 决策解析使用
        String rawStdout = executed.output() == null ? "" : executed.output().strip();
        String output = executed.ok() ? rawStdout : "ERROR: 钩子退出码 " + executed.exitCode()
                + (executed.timedOut() ? "（超时）" : "") + "：" + executed.error() + "\n" + executed.output();
        result = new Hooks.CommandResult(output + sandboxLabel, executed.ok(), true, rawStdout, executed.exitCode());
        return result.output();
    }

    /**
     * 按当前权限和钩子只读声明选定沙箱级别，并包一层 OS 级沙箱启动命令
     */
    private OsSandbox.Launch wrapOsSandbox(ExecutionRequest request) {
        SandboxMode sandboxMode = (permissionMode == PermissionMode.READ_ONLY || readOnly())
                ? SandboxMode.READ_ONLY : OsSandbox.currentMode();
        return OsSandbox.wrap(request.argv(), command.workspace(), List.of(), sandboxMode);
    }

    /**
     * 用沙箱改写后的命令行与隔离临时目录环境变量替换原执行请求
     */
    private static ExecutionRequest applySandboxLaunch(ExecutionRequest request, OsSandbox.Launch sandbox) {
        Map<String, String> launchEnv = withSandboxTempEnv(request.env(), sandbox);
        return new ExecutionRequest(sandbox.command(), request.script(), request.workdir(),
                request.workspaceRoot(), launchEnv, request.network(), request.limits(),
                request.dependencyCache(), request.stdin());
    }

    /**
     * 沙箱分配了独立临时目录时，同步覆盖 TMPDIR/TEMP/TMP 三个跨平台临时目录变量
     */
    private static Map<String, String> withSandboxTempEnv(Map<String, String> baseEnv, OsSandbox.Launch sandbox) {
        if (sandbox.tempDir() == null) return baseEnv;
        Map<String, String> launchEnv = new LinkedHashMap<>(baseEnv);
        String isolatedTemp = sandbox.tempDir().toString();
        launchEnv.put("TMPDIR", isolatedTemp);
        launchEnv.put("TEMP", isolatedTemp);
        launchEnv.put("TMP", isolatedTemp);
        return launchEnv;
    }

    /**
     * 组装透传给钩子进程的 PILOT_* 环境变量（含工作区、触发工具与生命周期上下文）
     */
    private Map<String, String> hookEnv(Map<String, Object> args) {
        // 先塞基础工作区与钩子来源，即使没有触发参数也能定位上下文
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PILOT_WORKSPACE", command.workspace().toString());
        env.put("PILOT_HOOK_SOURCE", command.source().toString());
        if (args == null) return env;

        // 透传当前触发事件、工具名、调用 ID 和目标文件路径
        putIfPresent(env, "PILOT_HOOK_EVENT", args.get("event"));
        putIfPresent(env, "PILOT_TOOL_NAME", args.get("trigger_tool"));
        putIfPresent(env, "PILOT_TOOL_CALL_ID", args.get("trigger_call_id"));
        putIfPresent(env, "PILOT_TOOL_ERROR", args.get("trigger_error"));
        if (args.get("trigger_args") instanceof Map<?, ?> toolArgs) {
            putIfPresent(env, "PILOT_TOOL_PATH", toolArgs.get("path"));
        }

        // 若是会话/子代理/通知类生命周期钩子，再补齐对应 ID 环境变量
        if (!(args.get("lifecycle_payload") instanceof Map<?, ?> lifecycle)) return env;
        putIfPresent(env, "PILOT_SESSION_ID", lifecycle.get("session_id"));
        putIfPresent(env, "PILOT_RUN_ID", lifecycle.get("run_id"));
        putIfPresent(env, "PILOT_SUBAGENT_ID", lifecycle.get("agent_id"));
        putIfPresent(env, "PILOT_NOTIFICATION_TYPE", lifecycle.get("notification_type"));
        return env;
    }

    /**
     * 把钩子事件上下文序列化成一行 JSON 喂给子进程 stdin（兼容 Claude Code 钩子协议）
     */
    private String hookStdinJson(Map<String, Object> args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("hook_event_name", args == null ? "" : String.valueOf(args.getOrDefault("event", "")));
        payload.put("tool_name", args == null ? "" : String.valueOf(args.getOrDefault("trigger_tool", "")));
        payload.put("cwd", command.workspace().toString());
        payload.put("workspace", command.workspace().toString());
        populateStdinPayload(payload, args);
        try {
            return MAPPER.writeValueAsString(payload) + "\n";
        } catch (RuntimeException ignored) {
            return "{}\n";
        }
    }

    /**
     * 往 stdin JSON 里补充调用 ID、入参、截断后的响应和生命周期附加字段
     */
    private static void populateStdinPayload(Map<String, Object> payload, Map<String, Object> args) {
        if (args == null) return;

        // 填入工具调用标识与原始入参，供 Pre/PostToolUse 钩子做细粒度判断
        Object callId = args.get("trigger_call_id");
        if (callId != null && !callId.toString().isBlank()) {
            payload.put("tool_call_id", callId.toString());
        }
        if (args.get("trigger_args") instanceof Map<?, ?> toolArgs) {
            payload.put("tool_input", toolArgs);
        }

        // 工具响应过长时截断，避免把超大输出直接灌进钩子进程 stdin 卡住管道
        Object response = args.get("trigger_response");
        if (response != null) {
            String text = response.toString();
            payload.put("tool_response", text.length() > MAX_STDIN_RESPONSE_CHARS
                    ? text.substring(0, MAX_STDIN_RESPONSE_CHARS) + "…" : text);
        }

        // 透传失败标记与生命周期扩展字段
        Object isError = args.get("trigger_error");
        if (isError != null) {
            payload.put("is_error", Boolean.parseBoolean(isError.toString()));
        }
        mergeLifecyclePayload(payload, args.get("lifecycle_payload"));
    }

    /**
     * 把生命周期扩展字段按 putIfAbsent 合入 payload，避免覆盖顶层标准字段
     */
    private static void mergeLifecyclePayload(Map<String, Object> payload, Object raw) {
        if (!(raw instanceof Map<?, ?> extra)) return;
        for (Map.Entry<?, ?> entry : extra.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            payload.putIfAbsent(entry.getKey().toString(), entry.getValue());
        }
    }

    /**
     * 仅在值非空时写入环境变量，防止出现空串覆盖
     */
    private static void putIfPresent(Map<String, String> env, String key, Object value) {
        if (value == null) return;
        String text = value.toString().strip();
        if (!text.isEmpty()) env.put(key, text);
    }

    public Hooks.CommandResult result(String deniedOutput) {
        return result == null ? new Hooks.CommandResult(deniedOutput, false, false) : result;
    }
}
