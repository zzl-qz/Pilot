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

    @Override
    public String approvalDescription(Map<String, Object> args) {
        return "配置钩子将执行 shell 命令。本次确认只适用于此命令：\n来源=" + command.source() + "\n工作区=" + command.workspace() + "\n触发="
                + args.get("event") + " / " + args.get("trigger_tool") + "\n指纹=" + command.fingerprint() + "\n命令="
                + command.spec().command();
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return Map.of("hookFingerprint", command.fingerprint(), "hookWorkspace", command.workspace().toString(),
                "source", command.source().toString());
    }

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

        ExecutionResult executed;
        try {
            executed = selected.backend().run(request);
        } finally {
            if (sandbox != null) {
                sandbox.cleanup();
            }
        }
        String rawStdout = executed.output() == null ? "" : executed.output().strip();
        String output = executed.ok() ? rawStdout : "ERROR: 钩子退出码 " + executed.exitCode()
                + (executed.timedOut() ? "（超时）" : "") + "：" + executed.error() + "\n" + executed.output();
        result = new Hooks.CommandResult(output + sandboxLabel, executed.ok(), true, rawStdout, executed.exitCode());
        return result.output();
    }

    private OsSandbox.Launch wrapOsSandbox(ExecutionRequest request) {
        SandboxMode sandboxMode = (permissionMode == PermissionMode.READ_ONLY || readOnly())
                ? SandboxMode.READ_ONLY : OsSandbox.currentMode();
        return OsSandbox.wrap(request.argv(), command.workspace(), List.of(), sandboxMode);
    }

    private static ExecutionRequest applySandboxLaunch(ExecutionRequest request, OsSandbox.Launch sandbox) {
        Map<String, String> launchEnv = withSandboxTempEnv(request.env(), sandbox);
        return new ExecutionRequest(sandbox.command(), request.script(), request.workdir(),
                request.workspaceRoot(), launchEnv, request.network(), request.limits(),
                request.dependencyCache(), request.stdin());
    }

    private static Map<String, String> withSandboxTempEnv(Map<String, String> baseEnv, OsSandbox.Launch sandbox) {
        if (sandbox.tempDir() == null) return baseEnv;
        Map<String, String> launchEnv = new LinkedHashMap<>(baseEnv);
        String isolatedTemp = sandbox.tempDir().toString();
        launchEnv.put("TMPDIR", isolatedTemp);
        launchEnv.put("TEMP", isolatedTemp);
        launchEnv.put("TMP", isolatedTemp);
        return launchEnv;
    }

    private Map<String, String> hookEnv(Map<String, Object> args) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PILOT_WORKSPACE", command.workspace().toString());
        env.put("PILOT_HOOK_SOURCE", command.source().toString());
        if (args == null) return env;
        putIfPresent(env, "PILOT_HOOK_EVENT", args.get("event"));
        putIfPresent(env, "PILOT_TOOL_NAME", args.get("trigger_tool"));
        putIfPresent(env, "PILOT_TOOL_CALL_ID", args.get("trigger_call_id"));
        putIfPresent(env, "PILOT_TOOL_ERROR", args.get("trigger_error"));
        if (args.get("trigger_args") instanceof Map<?, ?> toolArgs) {
            putIfPresent(env, "PILOT_TOOL_PATH", toolArgs.get("path"));
        }
        if (!(args.get("lifecycle_payload") instanceof Map<?, ?> lifecycle)) return env;
        putIfPresent(env, "PILOT_SESSION_ID", lifecycle.get("session_id"));
        putIfPresent(env, "PILOT_RUN_ID", lifecycle.get("run_id"));
        putIfPresent(env, "PILOT_SUBAGENT_ID", lifecycle.get("agent_id"));
        putIfPresent(env, "PILOT_NOTIFICATION_TYPE", lifecycle.get("notification_type"));
        return env;
    }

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

    private static void populateStdinPayload(Map<String, Object> payload, Map<String, Object> args) {
        if (args == null) return;
        Object callId = args.get("trigger_call_id");
        if (callId != null && !callId.toString().isBlank()) {
            payload.put("tool_call_id", callId.toString());
        }
        if (args.get("trigger_args") instanceof Map<?, ?> toolArgs) {
            payload.put("tool_input", toolArgs);
        }
        Object response = args.get("trigger_response");
        if (response != null) {
            String text = response.toString();
            payload.put("tool_response", text.length() > MAX_STDIN_RESPONSE_CHARS
                    ? text.substring(0, MAX_STDIN_RESPONSE_CHARS) + "…" : text);
        }
        Object isError = args.get("trigger_error");
        if (isError != null) {
            payload.put("is_error", Boolean.parseBoolean(isError.toString()));
        }
        mergeLifecyclePayload(payload, args.get("lifecycle_payload"));
    }

    private static void mergeLifecyclePayload(Map<String, Object> payload, Object raw) {
        if (!(raw instanceof Map<?, ?> extra)) return;
        for (Map.Entry<?, ?> entry : extra.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            payload.putIfAbsent(entry.getKey().toString(), entry.getValue());
        }
    }

    private static void putIfPresent(Map<String, String> env, String key, Object value) {
        if (value == null) return;
        String text = value.toString().strip();
        if (!text.isEmpty()) env.put(key, text);
    }

    public Hooks.CommandResult result(String deniedOutput) {
        return result == null ? new Hooks.CommandResult(deniedOutput, false, false) : result;
    }
}
