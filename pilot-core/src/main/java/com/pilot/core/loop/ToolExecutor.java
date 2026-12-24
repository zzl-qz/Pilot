package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.hook.Hooks.Result;
import com.pilot.core.lint.LintGate;
import com.pilot.core.loop.ToolExecutorApprovalGate.ApprovalContext;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.trace.TraceRecorder;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 单次工具调用执行器门面：串联可用性校验、工作流门控、沙箱拒绝短路、权限审批与钩子执行、后置诊断回注与事件上报，
 * 权限/审批/钩子委托给 {@link ToolExecutorApprovalGate}，账本/反馈/归档委托给 {@link ToolExecutorPostProcessor}
 */
@Slf4j
public class ToolExecutor {

    public enum OutcomeStatus {
        SUCCESS, EMPTY, TRANSIENT_FAILURE, PERMANENT_FAILURE, RESULT_UNKNOWN, DENIED, RUNNING, CANCELLED, SKIPPED
    }

    public record Outcome(String toolName, String result, List<String> changedPaths, List<String> checks,
        OutcomeStatus status, List<Attachment> images, String failureDigest, String failureSignature) {

        public Outcome(String toolName, String result, List<String> changedPaths, List<String> checks,
            OutcomeStatus status, List<Attachment> images) {
            this(toolName, result, changedPaths, checks, status, images, "", "");
        }

        public Outcome(String toolName, String result, List<String> changedPaths, List<String> checks,
            OutcomeStatus status) {
            this(toolName, result, changedPaths, checks, status, List.of(), "", "");
        }

        public Outcome(String toolName, String result, String changedPath, String check) {
            this(toolName, result, ToolExecutorPostProcessor.singleton(changedPath),
                ToolExecutorPostProcessor.singleton(check),
                ToolExecutorPostProcessor.classify(result, ToolExecutorPostProcessor.singleton(check)));
        }

        public Outcome(String toolName, String result, String changedPath, String check, OutcomeStatus status) {
            this(toolName, result, ToolExecutorPostProcessor.singleton(changedPath),
                ToolExecutorPostProcessor.singleton(check), status);
        }

        public Outcome {
            changedPaths = ToolExecutorPostProcessor.normalized(changedPaths);
            checks = ToolExecutorPostProcessor.normalized(checks);
            images = Copies.list(images);
            failureDigest = Copies.trimmed(failureDigest);
            failureSignature = Copies.trimmed(failureSignature);
        }

        /** 兼容只产生单个路径的既有调用方 */
        public String changedPath() {
            return changedPaths.isEmpty() ? null : changedPaths.getFirst();
        }

        /** 兼容只产生单个检查项的既有调用方 */
        public String check() {
            return checks.isEmpty() ? null : checks.getFirst();
        }

        public boolean usableEvidence() {
            return status == OutcomeStatus.SUCCESS;
        }
    }

    /**
     * 单次工具调用执行期状态记录
     */
    @Getter
    @Setter
    private static class Invocation {

        private final String argsSummary; // 面向事件流的参数摘要
        private boolean invoked; // 是否已真正进入底层工具执行
        private boolean shortCircuited; // 是否被同轮沙箱拒绝缓存短路拦截
        private String preContext = ""; // PreToolUse 钩子附加的上下文说明
        private ToolCallJournal.Recorded replayed; // 命中的幂等重放记录（可空）

        private Invocation(String argsSummary) {
            this.argsSummary = argsSummary;
        }
    }

    private final ToolRegistry tools; // 工具注册表
    private final TraceRecorder traceRecorder; // 调用耗时与结果追踪记录器
    private final ToolExecutorApprovalGate approvalGate; // 权限门控、交互审批与钩子执行协作者
    private final ToolExecutorPostProcessor postProcessor; // 账本、编辑反馈、失败摘要与输出归档协作者
    private final RuntimeGuidance.SandboxDenialTracker sandboxDenials = new RuntimeGuidance.SandboxDenialTracker(); // 同轮沙箱拒绝短路缓存

    private volatile WorkflowGuard workflowGuard = WorkflowGuard.disabled(); // 研发工作流阶段门控

    public ToolExecutor(ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals) {
        this(tools, permissionGate, approvals, (call, result, latencyMs) -> {
        });
    }

    public ToolExecutor(ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        TraceRecorder traceRecorder) {
        this(tools, permissionGate, approvals, traceRecorder, Hooks.none());
    }

    public ToolExecutor(ToolRegistry tools, PermissionGate permissionGate, ApprovalBroker approvals,
        TraceRecorder traceRecorder, Hooks hooks) {
        this.tools = Checks.isNotNull(tools, "tools 不能为空");
        PermissionGate checkedGate = Checks.isNotNull(permissionGate, "permissionGate 不能为空");
        ApprovalBroker checkedApprovals = Checks.isNotNull(approvals, "approvals 不能为空");
        this.traceRecorder = Checks.isNotNull(traceRecorder, "traceRecorder 不能为空");
        this.approvalGate = new ToolExecutorApprovalGate(checkedGate, checkedApprovals, hooks);
        this.postProcessor = new ToolExecutorPostProcessor(this.tools);
    }

    public ToolExecutor withLint(LintGate gate, Path workspace) {
        postProcessor.withLint(gate, workspace);
        return this;
    }

    public ToolExecutor withHookExecution(ExecutionBackends.Selection execution) {
        approvalGate.withHookExecution(execution);
        return this;
    }

    public ToolExecutor withHookTrustStore(HookTrustStore trustStore) {
        approvalGate.withHookTrustStore(trustStore);
        return this;
    }

    public ToolExecutor withWorkflowGuard(WorkflowGuard guard) {
        this.workflowGuard = guard == null ? WorkflowGuard.disabled() : guard;
        return this;
    }

    public ToolExecutor withHooks(Hooks hooks) {
        approvalGate.withHooks(hooks);
        return this;
    }

    public ToolExecutor withJournal(String runId, ToolCallJournal journal) {
        postProcessor.withJournal(runId, journal);
        return this;
    }

    public ToolExecutor withSpilloverDir(Path dir) {
        postProcessor.withSpilloverDir(dir);
        return this;
    }

    Path spilloverDir() {
        return postProcessor.spilloverDir();
    }

    /** 新一轮运行开始时清空本轮 OS 沙箱拒绝缓存，确保跨 run 互不影响 */
    void resetSandboxDenials() {
        sandboxDenials.reset();
    }

    public Outcome execute(ToolCall call, Consumer<SessionEvent> events) {
        return execute(call, events, () -> null);
    }

    /**
     * 执行单次工具调用；beforeStart 返回非空原因时跳过本次执行
     */
    public Outcome execute(ToolCall call, Consumer<SessionEvent> events, Supplier<String> beforeStart) {
        return execute(call, events, beforeStart, false);
    }

    /**
     * 仅运行时收尾验证命令可置 verification=true 以豁免单文件编辑范围检查
     */
    Outcome execute(ToolCall call, Consumer<SessionEvent> events, Supplier<String> beforeStart, boolean verification) {
        Checks.isNotNull(call, "call 不能为空");
        Checks.isNotNull(events, "events 不能为空");
        Checks.isNotNull(beforeStart, "beforeStart 不能为空");

        // 先广播 ToolStarted 并打点计时，确保前端卡片先挂出来
        String argsSummary = summarizeArgs(call);
        events.accept(new ToolStarted(call.callId(), call.name(), argsSummary));
        long startedAt = System.nanoTime();

        // 命中延迟加载工具就按需激活，再依次走前置派发与后置收尾
        tools.enableIfDeferred(call.name());
        Optional<Tool> tool = tools.find(call.name());
        Invocation invocation = new Invocation(argsSummary);
        ToolResult execution = dispatch(call, tool, events, beforeStart, invocation, verification);
        return finishInvocation(call, tool, events, beforeStart, invocation, execution, startedAt);
    }

    /**
     * 触发非工具级生命周期钩子（SessionStart / UserPromptSubmit / PreCompact / Stop 等）
     */
    public Result runLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, Supplier<String> guard) {
        return runLifecycleHook(event, target, payload, events, guard, false);
    }

    /**
     * 触发非工具级生命周期钩子；nonInteractive=true 时跳过交互弹窗审批
     */
    public Result runLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, Supplier<String> guard, boolean nonInteractive) {
        return approvalGate.runLifecycleHook(event, target, payload, events, guard, nonInteractive);
    }

    // 依次过工具可用性、工作流阶段门、沙箱拒绝短路、幂等账本重放，最后才进权限审批与钩子执行
    private ToolResult dispatch(ToolCall call, Optional<Tool> tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Invocation invocation, boolean verification) {
        Availability availability = tool.map(ToolRegistry::available).orElse(Availability.ready());
        if (tool.isEmpty()) {
            return ToolResult.text("ERROR: 未知工具 " + call.name() + "，可用工具: " + availableNames());
        }
        if (!availability.available()) {
            return ToolResult.text("ERROR: 工具 " + call.name() + " 当前不可用：" + availability.reason()
                + "。不要重复调用；如实告诉用户该能力缺失，并改用其他可用工具或说明无法验证的部分。");
        }

        // 检查工作流阶段门控
        boolean scopedTest = verification && ToolNames.RUN_COMMAND.equals(call.name())
            && workflowGuard.phase() == WorkflowGuard.Phase.SCOPED_EDIT;
        String workflowBlock = scopedTest ? null : workflowGuard.checkToolCall(call.name(),
            tool.get() instanceof WritesFiles, tool.get().readOnly(call.args()), call.args());
        if (workflowBlock != null) {
            return ToolResult.text(workflowBlock);
        }

        // 同轮已知沙箱拒绝直接短路，避免重复起子进程
        Optional<String> sandboxShortCircuit = sandboxDenials.checkShortCircuit(call);
        if (sandboxShortCircuit.isPresent()) {
            ToolResult execution = ToolExecutorApprovalGate.runIfCurrent(beforeStart,
                () -> ToolResult.text(sandboxShortCircuit.get()));
            invocation.setShortCircuited(!ToolResults.isSkipped(execution.text()));
            return execution;
        }

        // 写文件类工具优先尝试幂等账本重放，未命中时走权限审批与钩子执行
        invocation.setReplayed(postProcessor.replay(call, tool.get()));
        postProcessor.syncReadGuardAfterReplay(tool.get(), invocation.getReplayed());
        if (invocation.getReplayed() != null) {
            return ToolResult.text(invocation.getReplayed().result()
                + "\n\n[幂等重放] 这个调用在本次运行中已成功执行过，且文件内容仍与当时一致；本次直接复用结果，没有重复写入。");
        }

        AtomicBoolean userApproved = new AtomicBoolean(false);
        return approvalGate.executeTool(call, tool.get(), invocation.getArgsSummary(), events, beforeStart,
            userApproved, () -> invokeAfterHooks(call, tool.get(), events, beforeStart, userApproved, invocation,
                verification));
    }

    // 权限审批放行后先跑 PreToolUse 钩子；若钩子改了参数要复核权限再真正调工具
    private ToolResult invokeAfterHooks(ToolCall call, Tool tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, AtomicBoolean userApproved, Invocation invocation, boolean verification) {
        Result pre = approvalGate.runToolHooks(Hooks.Event.PRE_TOOL_USE, call, null, false, events, beforeStart);
        if (pre.blocked()) {
            return ToolResult.text("ERROR: PreToolUse 钩子阻止了 " + call.name() + "：" + pre.output());
        }
        if (!pre.additionalContext().isBlank()) {
            invocation.setPreContext(pre.additionalContext());
        }

        HookRewrite rewrite = applyHookUpdatedInput(call, tool, pre.updatedInput(), userApproved, verification);
        if (rewrite.rejection != null) return rewrite.rejection;
        ToolCall finalCall = rewrite.call;
        boolean approvedForRun = userApproved.get();
        boolean argsRewritten = pre != Result.NONE && !Objects.equals(call.args(), finalCall.args());
        Supplier<ToolResult> invoke = () -> {
            invocation.setInvoked(true);
            return ToolExecutorApprovalGate.invokeTool(tool, finalCall, approvedForRun);
        };
        // PreToolUse 改写参数后按新参数重算权限并在需要时重新触发审批
        return pre == Result.NONE ? ToolExecutorApprovalGate.runIfCurrent(beforeStart, invoke)
            : approvalGate.runWithCurrentPermission(
                new ApprovalContext(finalCall, tool, invocation.getArgsSummary(), PermissionTier.IN_SANDBOX),
                argsRewritten, events, beforeStart, userApproved, invoke);
    }

    // 工具跑完后的统一收口：拼接前后置钩子反馈、提取失败摘要与编辑提示、更新沙箱缓存、写追踪与归档并广播 ToolCompleted
    private Outcome finishInvocation(ToolCall call, Optional<Tool> tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Invocation invocation, ToolResult execution, long startedAt) {
        ToolCallJournal.Recorded replayed = invocation.getReplayed();
        String result = execution.text();
        String primaryResult = result;
        if (!invocation.getPreContext().isBlank()) {
            result = result + "\n\n[PreToolUse]\n" + invocation.getPreContext();
        }

        // 先计算原生命令检查结果再派发后置钩子，确保失败命令触发 PostToolUseFailure
        String nativeCheck = !invocation.isShortCircuited() && !ToolExecutorPostProcessor.blocked(primaryResult)
            && replayed == null && tool.orElse(null) instanceof ProducesCheck produces
                ? produces.checkSummary(call, primaryResult) : null;
        boolean commandFailed = VerificationCheck.isFailing(nativeCheck);
        String postHookSection = invocation.isInvoked()
            ? approvalGate.postHookFeedback(call, primaryResult, commandFailed, events, beforeStart) : "";
        result += postHookSection;

        ArrayList<String> changedPaths =
            new ArrayList<>(replayed != null ? replayed.changedPaths() : execution.changedPaths());
        ArrayList<String> checks = new ArrayList<>(replayed != null ? replayed.checks() : execution.checks());
        VerificationFailureExtractor.FailureDigest extracted = recordToolArtifacts(call, tool, result, primaryResult,
            nativeCheck, commandFailed, startedAt, changedPaths, checks);
        String failureDigest = extracted == null ? "" : extracted.formatted();
        String failureSignature = extracted == null ? "" : extracted.signature();
        if (!failureDigest.isEmpty()) result = result + "\n\n" + failureDigest;

        result = postProcessor.applyEditFeedback(call, invocation.isInvoked(), result, changedPaths);
        sandboxDenials.observe(call, primaryResult,
            ToolExecutorPostProcessor.succeeded(primaryResult) && !commandFailed,
            ToolExecutorPostProcessor.blocked(primaryResult), invocation.isShortCircuited());
        postProcessor.remember(call, replayed, result, changedPaths, checks);

        long latencyMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
        try {
            traceRecorder.record(call, result, latencyMs);
        } catch (RuntimeException ignored) {
            log.debug("无法写入工具追踪 {}", call.name(), ignored);
        }

        // 外层状态仅依据原始正文与本工具自产检查，避免存档元数据把空结果变成成功证据
        OutcomeStatus status =
            ToolExecutorPostProcessor.classify(primaryResult, ToolExecutorPostProcessor.singleton(nativeCheck));
        result = postProcessor.archiveObservation(call, result, postHookSection);
        events.accept(new ToolCompleted(call.callId(), Texts.oneLine(result, 120), latencyMs));
        List<Attachment> images = ToolExecutorPostProcessor.succeeded(result)
            && !ToolExecutorPostProcessor.blocked(result) ? execution.images() : List.of();
        return new Outcome(call.name(), result, changedPaths, checks, status, images, failureDigest, failureSignature);
    }

    // 承载 PreToolUse 钩子改写参数后的结果（要么放行新调用，要么直接拦截报错）
    private static class HookRewrite {

        private final ToolCall call; // 合并 updatedInput 后的最终调用
        private final ToolResult rejection; // 非空表示钩子改参触发了门禁拒绝

        private HookRewrite(ToolCall call, ToolResult rejection) {
            this.call = call;
            this.rejection = rejection;
        }
    }

    // 合并 PreToolUse 钩子返回的参数补丁，并防住三类越权：改坏验证命令、绕过工作流门、篡改高危确认参数
    private HookRewrite applyHookUpdatedInput(ToolCall call, Tool tool, Map<String, Object> updatedInput,
        AtomicBoolean userApproved, boolean verification) {
        if (updatedInput.isEmpty()) return new HookRewrite(call, null);
        Map<String, Object> mergedArgs = new LinkedHashMap<>();
        if (call.args() != null) mergedArgs.putAll(call.args());
        mergedArgs.putAll(updatedInput);
        if (verification && !mergedArgs.equals(call.args())) {
            return new HookRewrite(call, ToolResult.text("ERROR: 验证命令的参数已被钩子改变，无法确认原测试范围。"));
        }
        ToolCall effectiveCall = new ToolCall(call.callId(), call.name(), mergedArgs);
        String recheckedWorkflow = workflowGuard.checkToolCall(effectiveCall.name(), tool instanceof WritesFiles,
            tool.readOnly(effectiveCall.args()), effectiveCall.args());
        if (recheckedWorkflow != null) return new HookRewrite(call, ToolResult.text(recheckedWorkflow));
        // 防止 PreToolUse 钩子篡改高危参数绕过用户明确确认
        if (tool.confirm(effectiveCall.args())
            && (!userApproved.get() || !Objects.equals(call.args(), effectiveCall.args()))) {
            return new HookRewrite(call,
                ToolResult.text(ToolResults.PERMISSION_DENIED + "：PreToolUse 钩子修改了需要用户明确确认的调用参数，已拒绝执行"));
        }
        return new HookRewrite(effectiveCall, null);
    }

    // 补记写文件工具声明的改动路径、命令类工具产出的检查行，并对非沙箱原因的命令失败提取失败摘要
    private VerificationFailureExtractor.FailureDigest recordToolArtifacts(ToolCall call, Optional<Tool> tool,
        String result, String primaryResult, String nativeCheck, boolean commandFailed, long startedAt,
        List<String> changedPaths, List<String> checks) {
        if (tool.isEmpty() || ToolExecutorPostProcessor.blocked(result)) return null;
        if (ToolExecutorPostProcessor.succeeded(result) && tool.get() instanceof WritesFiles writes) {
            ToolExecutorPostProcessor.addUnique(changedPaths, writes.changedPath(call));
        }
        if (nativeCheck == null) return null;
        ToolExecutorPostProcessor.addUnique(checks, nativeCheck);
        if (!commandFailed || ToolResults.isNestedSandboxFailure(primaryResult)) return null;
        VerificationFailureExtractor.FailureDigest extracted =
            postProcessor.extractFailureDigest(nativeCheck, primaryResult, startedAt);
        return extracted.hasDetails() ? extracted : null;
    }

    // 拼出当前所有可用工具名列表，方便报错提示模型改用合法工具
    private String availableNames() {
        List<String> names = tools.availableTools().stream().map(Tool::name).toList();
        return names.isEmpty() ? "(无)" : String.join(", ", names);
    }

    // 生成发往事件流的简短参数摘要：ask_user 按前端约定格式编码，其余优先摘 path/pattern 并截到 120 字
    private static String summarizeArgs(ToolCall call) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        // ask_user 要把问题和选项按特殊分隔符拼出来，前端靠它直接渲染提问卡片
        if (ToolNames.ASK_USER.equals(call.name())) {
            Object options = args.get("options");
            String joined = options instanceof List<?> list
                ? list.stream().map(String::valueOf).collect(Collectors.joining("\u001f")) : "";
            return "ASK\n" + args.getOrDefault("question", "") + "\n" + joined;
        }
        // 文件和检索工具优先突出 path/pattern，找不到再退回按 key 排序的规范串
        for (String key : List.of("path", "pattern")) {
            Object value = args.get(key);
            if (value != null) {
                return Texts.oneLine(key + "=" + value, 120);
            }
        }
        return Texts.oneLine(canonical(args), 120);
    }

    // 把嵌套 Map/List 按 key 字典序序列化，保证同样参数每次展示出来的摘要顺序稳定
    private static String canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream().sorted(Comparator.comparing(entry -> String.valueOf(entry.getKey())))
                .map(entry -> entry.getKey() + "=" + canonical(entry.getValue()))
                .collect(Collectors.joining(",", "{", "}"));
        }
        if (value instanceof List<?> list) {
            return list.stream().map(ToolExecutor::canonical).collect(Collectors.joining(",", "[", "]"));
        }
        return String.valueOf(value);
    }
}
