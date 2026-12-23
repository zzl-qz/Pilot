package com.pilot.core.loop;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.hook.HookCommandTool;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.hook.Hooks.Result;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.util.Texts;

import lombok.Getter;

/**
 * 工具权限门控、交互审批与钩子命令执行协作者：统一收敛工具与生命周期钩子的权限判定、三层安全边界审批与调用范围绑定
 */
class ToolExecutorApprovalGate {

    /**
     * 待审批工具调用上下文
     */
    @Getter
    static class ApprovalContext {

        private final ToolCall call; // 本次待执行的工具调用
        private final Tool tool; // 目标工具实例
        private final String argsSummary; // 面向界面的参数摘要
        private final PermissionTier tier; // 权限门初始判定的安全边界档位

        ApprovalContext(ToolCall call, Tool tool, String argsSummary, PermissionTier tier) {
            this.call = call;
            this.tool = tool;
            this.argsSummary = argsSummary;
            this.tier = tier;
        }
    }

    private static final int MAX_APPROVAL_ARG_CHARS = 500; // 随审批事件外发的标量字符串上限

    private final PermissionGate permissionGate; // 权限决策门
    private final ApprovalBroker approvals; // 人工审批挂起与回调代理

    private volatile Hooks hooks; // 运行期可替换的工具与生命周期钩子集
    private volatile ExecutionBackends.Selection hookExecution; // 钩子命令执行后端配置
    private volatile HookTrustStore hookTrustStore; // 钩子命令信任存储

    ToolExecutorApprovalGate(PermissionGate permissionGate, ApprovalBroker approvals, Hooks hooks) {
        this.permissionGate = permissionGate;
        this.approvals = approvals;
        this.hooks = hooks == null ? Hooks.none() : hooks;
    }

    void withHooks(Hooks hooks) {
        this.hooks = hooks == null ? Hooks.none() : hooks;
    }

    void withHookExecution(ExecutionBackends.Selection execution) {
        this.hookExecution = execution;
    }

    void withHookTrustStore(HookTrustStore trustStore) {
        this.hookTrustStore = trustStore;
    }

    ToolResult executeTool(ToolCall call, Tool tool, String argsSummary, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Supplier<ToolResult> action) {
        return executeTool(call, tool, argsSummary, events, beforeStart, null, action);
    }

    ToolResult executeTool(ToolCall call, Tool tool, String argsSummary, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, AtomicBoolean userApproved, Supplier<ToolResult> action) {
        PermissionResult permission = permissionGate.check(call, tool);
        if (!autoMode() && permission.decision() == PermissionDecision.ALLOW && tool.confirm(call.args())) {
            permission = PermissionResult.ask("本次操作需要明确确认，通用 allow 规则不能替代动作授权", permission.tier());
        }
        if (!autoMode() && permission.decision() == PermissionDecision.ALLOW
            && permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE && !tool.readOnly(call.args())) {
            permission = PermissionResult.ask("这项操作超出沙箱且不可逆，必须经人工确认后才执行", permission.tier());
        }
        return switch (permission.decision()) {
            case ALLOW -> runIfCurrent(beforeStart, action);
            case DENY -> ToolResult.text(ToolResults.PERMISSION_DENIED + "：" + permission.reason());
            case ASK -> awaitApproval(new ApprovalContext(call, tool, argsSummary, permission.tier()), events,
                beforeStart, userApproved, action);
        };
    }

    ToolResult runWithCurrentPermission(ApprovalContext context, boolean reapproveOnAsk,
        Consumer<SessionEvent> events, Supplier<String> guard, AtomicBoolean userApproved,
        Supplier<ToolResult> action) {
        ToolCall call = context.getCall();
        Tool tool = context.getTool();
        return runIfCurrent(guard, () -> {
            PermissionResult current = evaluatePermission(call, tool);
            if (current.decision() == PermissionDecision.DENY) {
                return ToolResult.text(ToolResults.PERMISSION_DENIED + "：" + current.reason());
            }
            if (current.decision() == PermissionDecision.ASK && reapproveOnAsk) {
                return awaitApproval(new ApprovalContext(call, tool, context.getArgsSummary(), current.tier()), events,
                    guard, userApproved, action);
            }
            return action.get();
        });
    }

    /**
     * 触发工具级前后置钩子（PreToolUse / PostToolUse / PostToolUseFailure）
     */
    Result runToolHooks(Hooks.Event event, ToolCall trigger, String responseText, boolean failed,
        Consumer<SessionEvent> events, Supplier<String> guard) {
        return hooks.run(event, trigger.name(), command -> {
            HookCommandTool tool = new HookCommandTool(command, hookExecution, hookTrustStore);
            Map<String, Object> hookArgs = new LinkedHashMap<>();
            hookArgs.put("command", command.spec().command());
            hookArgs.put("source", command.source().toString());
            hookArgs.put("event", event.wireName());
            hookArgs.put("trigger_tool", trigger.name());
            hookArgs.put("trigger_call_id", trigger.callId());
            if (trigger.args() != null) {
                hookArgs.put("trigger_args", trigger.args());
            }
            if (responseText != null) {
                hookArgs.put("trigger_response", responseText);
                hookArgs.put("trigger_error", String.valueOf(failed));
            }
            ToolCall call = new ToolCall(trigger.callId() + ".hook." + UUID.randomUUID(), tool.name(), hookArgs);
            events.accept(new ToolStarted(call.callId(), call.name(), tool.approvalDescription(call.args())));
            long started = System.nanoTime();
            ToolResult executed = executeTool(call, tool, tool.approvalDescription(call.args()), events, guard,
                () -> invokeTool(tool, call, false));
            events.accept(new ToolCompleted(call.callId(), Texts.oneLine(executed.text(), 120),
                (System.nanoTime() - started) / 1_000_000L));
            return tool.result(executed.text());
        });
    }

    /**
     * 触发后置工具钩子并格式化回注片段；失败命令改派发 PostToolUseFailure
     */
    String postHookFeedback(ToolCall call, String primaryResult, boolean commandFailed,
        Consumer<SessionEvent> events, Supplier<String> beforeStart) {
        boolean failed = !ToolExecutorPostProcessor.succeeded(primaryResult) || commandFailed;
        Hooks.Event event = failed ? Hooks.Event.POST_TOOL_USE_FAILURE : Hooks.Event.POST_TOOL_USE;
        Result feedback = runToolHooks(event, call, primaryResult, failed, events, beforeStart);
        String body = combineHookFeedback(feedback);
        return body.isBlank() ? "" : "\n\n[" + event.wireName() + "]\n" + body;
    }

    /**
     * 触发非工具级生命周期钩子；非交互模式跳过人工弹窗审批，避免收尾或通知阻塞主流程
     */
    Result runLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, Supplier<String> guard, boolean nonInteractive) {
        if (!hooks.hasHooks(event)) {
            return Result.NONE;
        }
        Consumer<SessionEvent> sink = events == null ? ignored -> {
        } : events;
        Supplier<String> effectiveGuard = guard == null ? () -> "" : guard;
        String matchTarget = target == null || target.isBlank() ? event.wireName() : target;
        return hooks.run(event, matchTarget, command -> {
            HookCommandTool tool = new HookCommandTool(command, hookExecution, hookTrustStore);
            Map<String, Object> hookArgs = new LinkedHashMap<>();
            hookArgs.put("command", command.spec().command());
            hookArgs.put("source", command.source().toString());
            hookArgs.put("event", event.wireName());
            hookArgs.put("trigger_tool", matchTarget);
            if (payload != null && !payload.isEmpty()) {
                hookArgs.put("lifecycle_payload", payload);
            }
            ToolCall call = new ToolCall("hook." + event.wireName() + "." + UUID.randomUUID(), tool.name(), hookArgs);
            sink.accept(new ToolStarted(call.callId(), call.name(), tool.approvalDescription(call.args())));
            long started = System.nanoTime();
            ToolResult executed = nonInteractive
                ? executeNonInteractiveLifecycleHook(event, call, tool, effectiveGuard)
                : executeTool(call, tool, tool.approvalDescription(call.args()), sink, effectiveGuard,
                    () -> invokeTool(tool, call, false));
            sink.accept(new ToolCompleted(call.callId(), Texts.oneLine(executed.text(), 120),
                (System.nanoTime() - started) / 1_000_000L));
            return tool.result(executed.text());
        });
    }

    static ToolResult runIfCurrent(Supplier<String> beforeStart, Supplier<ToolResult> action) {
        String interruption = beforeStart.get();
        return interruption == null || interruption.isBlank() ? action.get()
            : ToolResult.text(ToolResults.skipped(interruption));
    }

    static ToolResult invokeTool(Tool tool, ToolCall call, boolean userApproved) {
        ToolCallScope.bind(call.callId(), userApproved);
        try {
            Map<String, Object> args = call.args() == null ? Map.of() : call.args();
            ToolResult result = tool.executeResult(args);
            return result == null ? ToolResult.text("") : result;
        } catch (RuntimeException e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return ToolResult.text("ERROR: 工具执行失败：" + reason);
        } finally {
            ToolCallScope.clear();
        }
    }

    private ToolResult awaitApproval(ApprovalContext context, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, AtomicBoolean userApproved, Supplier<ToolResult> action) {
        ToolCall call = context.getCall();
        Tool tool = context.getTool();
        String detail = tool.approvalDescription(call.args());
        String argsSummary = detail != null && !detail.isBlank() ? detail : context.getArgsSummary();

        // 组装标量审批参数与工具绑定元数据，供前端复核与次级信任决策
        Map<String, Object> structured = new LinkedHashMap<>(approvalArgs(call));
        for (Map.Entry<String, Object> entry : tool.approvalBinding(call.args()).entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String || value instanceof Boolean || value instanceof Number) {
                structured.put(entry.getKey(), value);
            }
        }
        PermissionTier effectiveTier = resolveApprovalTier(call, tool, context.getTier(), structured);
        structured.put("safetyTier", effectiveTier.name());
        structured.put("reversibilityNote", effectiveTier.reversibilityNote());

        CompletableFuture<Boolean> decision = approvals.register(call.callId(), tool.name(), argsSummary, structured);
        events.accept(new ApprovalRequired(call.callId(), tool.name(), argsSummary, structured, null,
            effectiveTier.name(), effectiveTier.reversibilityNote()));

        boolean approved;
        try {
            approved = decision.join();
        } catch (CompletionException e) {
            approved = false;
        }

        String reason = approved ? "" : approvals.takeRejectionReason(call.callId());
        events.accept(new ApprovalResolved(call.callId(),
            approved ? ApprovalDecision.APPROVED : ApprovalDecision.DENIED, reason.isBlank() ? null : reason));
        if (approved) {
            if (userApproved != null) {
                userApproved.set(true);
            }
            return runWithCurrentPermission(context, false, events, beforeStart, userApproved, action);
        }
        String deniedText = ToolResults.USER_DENIED + "执行 " + tool.name() + "，文件未修改。"
            + (reason.isBlank() ? "" : " 用户说明：" + reason);
        return ToolResult.text(deniedText);
    }

    private ToolResult executeNonInteractiveLifecycleHook(Hooks.Event event, ToolCall call, HookCommandTool tool,
        Supplier<String> guard) {
        PermissionResult permission = permissionGate.check(call, tool);
        if (permission.decision() == PermissionDecision.ALLOW
            && (tool.confirm(call.args()) || permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE)) {
            permission = PermissionResult.ask(event.wireName() + " 非交互钩子未获预信任，跳过交互式审批", permission.tier());
        }
        if (permission.decision() == PermissionDecision.ALLOW) {
            return runIfCurrent(guard, () -> invokeTool(tool, call, false));
        }
        return ToolResult.text(ToolResults.PERMISSION_DENIED + "：" + permission.reason());
    }

    private PermissionResult evaluatePermission(ToolCall call, Tool tool) {
        PermissionResult permission = permissionGate.check(call, tool);
        if (permission.decision() == PermissionDecision.ALLOW && tool.confirm(call.args())) {
            permission = PermissionResult.ask("本次操作需要明确确认，通用 allow 规则不能替代动作授权", permission.tier());
        }
        if (!autoMode() && permission.decision() == PermissionDecision.ALLOW
            && permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE && !tool.readOnly(call.args())) {
            permission = PermissionResult.ask("这项操作超出沙箱且不可逆，必须经人工确认后才执行", permission.tier());
        }
        return permission;
    }

    private boolean autoMode() {
        return permissionGate.fullyPermissive();
    }

    private static PermissionTier resolveApprovalTier(ToolCall call, Tool tool, PermissionTier gateTier,
        Map<String, Object> structured) {
        PermissionTier tier = gateTier == null ? PermissionTier.IN_SANDBOX : gateTier;
        if (tier == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            return tier;
        }
        boolean unsandboxed = Boolean.TRUE.equals(structured.get("unsandboxed"))
            || "unsandboxed_once".equalsIgnoreCase(String.valueOf(structured.getOrDefault("sandboxMode", "")));
        boolean outsideWorkspace = Boolean.TRUE.equals(structured.get("outsideWorkspace"))
            || Boolean.TRUE.equals(structured.get("outside_workspace"))
            || Boolean.TRUE.equals(structured.get("external"));
        // 仅用 sandboxEnabled=true 识别无条件不可逆或明确越界调用，不覆盖策略门已判定的沙箱内状态
        PermissionTier inferred = PermissionTier.classify(tool.name(), call.args(), true, false, unsandboxed,
            outsideWorkspace);
        if (inferred == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            return inferred;
        }
        if (tier == PermissionTier.IN_SANDBOX && inferred == PermissionTier.OUT_OF_SANDBOX_REVERSIBLE) {
            return inferred;
        }
        return tier;
    }

    /**
     * 提取审批事件附带的短标量参数，过滤嵌套对象与大段文本避免膨胀事件流
     */
    private static Map<String, Object> approvalArgs(ToolCall call) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        if (args.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Boolean || value instanceof Number) {
                safe.put(entry.getKey(), value);
            } else if (value instanceof String text && text.length() <= MAX_APPROVAL_ARG_CHARS) {
                safe.put(entry.getKey(), text);
            }
        }
        return safe;
    }

    private static String combineHookFeedback(Result hookResult) {
        if (hookResult == null) {
            return "";
        }
        String output = hookResult.output().strip();
        String extra = hookResult.additionalContext().strip();
        if (output.isEmpty()) {
            return extra;
        }
        if (extra.isEmpty() || output.contains(extra)) {
            return output;
        }
        return output + "\n" + extra;
    }
}
