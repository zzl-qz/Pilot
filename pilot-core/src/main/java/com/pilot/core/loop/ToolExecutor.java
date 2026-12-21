package com.pilot.core.loop;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.LoggerFactory;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ApprovalDecision;
import com.pilot.core.event.ApprovalRequired;
import com.pilot.core.event.ApprovalResolved;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.event.ToolCompleted;
import com.pilot.core.event.ToolStarted;
import com.pilot.core.exec.ExecutionBackends;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.hook.HookCommandTool;
import com.pilot.core.hook.HookTrustStore;
import com.pilot.core.hook.Hooks;
import com.pilot.core.hook.Hooks.Result;
import com.pilot.core.lint.LintGate;
import com.pilot.core.lint.SiblingHints;
import com.pilot.core.message.Attachment;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.Availability;
import com.pilot.core.tool.ProducesCheck;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ToolCallJournal;
import com.pilot.core.tool.runtime.ToolOutputArchiveReference;
import com.pilot.core.trace.TraceRecorder;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerificationFailureExtractor;
import com.pilot.kit.util.Copies;

/**
 * 执行单次工具调用：权限检查 → （必要时）挂起等待审批 → 执行 → 钩子回注 → 上报事件。
 * 审批在这里阻塞 Agent 线程，不轮询；超时由 {@link ApprovalBroker} 以拒绝结束。
 */
public final class ToolExecutor {
    /**
     * @param changedPath 写工具实际改动的文件（展示用相对路径），未改动为 {@code null}
     * @param check       验证类工具产生的一行结果摘要，例如 {@code mvn -q test → exit 0}
     */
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
            this(toolName, result, singleton(changedPath), singleton(check), classify(result, singleton(check)));
        }

        public Outcome(String toolName, String result, String changedPath, String check, OutcomeStatus status) {
            this(toolName, result, singleton(changedPath), singleton(check), status);
        }

        public Outcome {
            changedPaths = normalized(changedPaths);
            checks = normalized(checks);
            images = Copies.list(images);
            failureDigest = Copies.trimmed(failureDigest);
            failureSignature = Copies.trimmed(failureSignature);
        }

        /** 兼容只产生单个路径的既有调用方。 */
        public String changedPath() {
            return changedPaths.isEmpty() ? null : changedPaths.getFirst();
        }

        /** 兼容只产生单个检查项的既有调用方。 */
        public String check() {
            return checks.isEmpty() ? null : checks.getFirst();
        }

        public boolean usableEvidence() {
            return status == OutcomeStatus.SUCCESS;
        }
    }

    private final ToolRegistry tools;
    private final PermissionGate permissionGate;
    private final ApprovalBroker approvals;
    private final TraceRecorder traceRecorder;
    /** 运行时可替换：AgentLoop 先构造执行器，再按工作区挂上配置好的钩子。 */
    private volatile Hooks hooks;
    private volatile WorkflowGuard workflowGuard = WorkflowGuard.disabled();
    private volatile LintGate lintGate = LintGate.disabled();
    private volatile Path lintWorkspace;
    /** 本轮写入提示：每个文件一次，超过上限就不再扫，避免反复对照把改写拖成循环。 */
    private final SiblingHints siblingHints = new SiblingHints();
    /** 未注册 ReadFileTool 时的兜底编辑振荡与连续失败追踪器；存在 ReadFileTool 时统一共享其 ReadGuard 绑定的实例。 */
    private final EditOscillationTracker fallbackOscillationTracker = new EditOscillationTracker();
    /** 同轮 OS 沙箱拒绝追踪器：相同 (workdir, command) 第二次命中 [SANDBOX_DENIED] 时 0ms 短路拦截，新 run 清空。 */
    private final RuntimeGuidance.SandboxDenialTracker sandboxDenials = new RuntimeGuidance.SandboxDenialTracker();
    private ExecutionBackends.Selection hookExecution;
    private HookTrustStore hookTrustStore;

    /** 写入成功后立刻跑仓库 lint，把修正指令贴进这次工具结果。 */
    public ToolExecutor withLint(LintGate gate, Path workspace) {
        this.lintGate = gate == null ? LintGate.disabled() : gate;
        this.lintWorkspace = workspace;
        return this;
    }

    public ToolExecutor withHookExecution(ExecutionBackends.Selection execution) {
        this.hookExecution = execution;
        return this;
    }

    public ToolExecutor withHookTrustStore(HookTrustStore trustStore) {
        this.hookTrustStore = trustStore;
        return this;
    }

    public ToolExecutor withWorkflowGuard(WorkflowGuard guard) {
        this.workflowGuard = guard == null ? WorkflowGuard.disabled() : guard;
        return this;
    }

    /** 工具调用幂等账本；为空表示不记录也不重放。 */
    private volatile ToolCallJournal journal = ToolCallJournal.none();
    private volatile String journalRunId;
    private volatile ToolOutputSpillover spillover = ToolOutputSpillover.defaultTemp();
    private volatile boolean spilloverWithoutJournal;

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
        this.tools = Objects.requireNonNull(tools, "tools must not be null");
        this.permissionGate = Objects.requireNonNull(permissionGate, "permissionGate must not be null");
        this.approvals = Objects.requireNonNull(approvals, "approvals must not be null");
        this.traceRecorder = Objects.requireNonNull(traceRecorder, "traceRecorder must not be null");
        this.hooks = hooks == null ? Hooks.none() : hooks;
    }

    public ToolExecutor withHooks(Hooks hooks) {
        this.hooks = hooks == null ? Hooks.none() : hooks;
        return this;
    }

    /** 挂上幂等账本：同一 run 内参数完全相同的写文件调用只真正执行一次。 */
    public ToolExecutor withJournal(String runId, ToolCallJournal journal) {
        this.journalRunId = runId == null || runId.isBlank() ? null : runId;
        this.journal = journal == null ? ToolCallJournal.none() : journal;
        return this;
    }

    /** 指定超长工具输出溢出目录（无账本场景显式启用首写首尾截断与落盘句柄）。 */
    public ToolExecutor withSpilloverDir(Path dir) {
        this.spillover = ToolOutputSpillover.under(dir);
        this.spilloverWithoutJournal = dir != null;
        return this;
    }

    Path spilloverDir() {
        return spillover.baseDir();
    }

    /** 新一轮运行开始时清空本轮 OS 沙箱拒绝缓存，确保跨 run 互不影响。 */
    void resetSandboxDenials() {
        sandboxDenials.reset();
    }

    public Outcome execute(ToolCall call, Consumer<SessionEvent> events) {
        return execute(call, events, () -> null);
    }

    /**
     * @param beforeStart 真正进入工具前（含审批结束后）的最后检查；非空原因表示跳过此次执行。
     */
    public Outcome execute(ToolCall call, Consumer<SessionEvent> events, Supplier<String> beforeStart) {
        return execute(call, events, beforeStart, false);
    }

    /** 只有运行时在收尾阶段生成的原始测试命令可用于单文件模式，模型参数不能指定该来源。 */
    Outcome execute(ToolCall call, Consumer<SessionEvent> events, Supplier<String> beforeStart, boolean verification) {
        Objects.requireNonNull(call, "call must not be null");
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(beforeStart, "beforeStart must not be null");

        String argsSummary = summarizeArgs(call);
        events.accept(new ToolStarted(call.callId(), call.name(), argsSummary));
        long startedAt = System.nanoTime();

        tools.enableIfDeferred(call.name());
        Optional<Tool> tool = tools.find(call.name());
        Invocation invocation = new Invocation(argsSummary);
        ToolResult execution = dispatch(call, tool, events, beforeStart, invocation, verification);
        return finishInvocation(call, tool, events, beforeStart, invocation, execution, startedAt);
    }

    private static final class Invocation {
        private final String argsSummary;
        private boolean invoked;
        private boolean shortCircuited;
        private String preContext = "";
        private ToolCallJournal.Recorded replayed;

        private Invocation(String argsSummary) {
            this.argsSummary = argsSummary;
        }
    }

    private ToolResult dispatch(ToolCall call, Optional<Tool> tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Invocation invocation, boolean verification) {
        ToolResult execution;
        Availability availability = tool.map(ToolRegistry::available).orElse(Availability.ready());
        if (tool.isEmpty()) {
            execution = ToolResult.text("ERROR: 未知工具 " + call.name() + "，可用工具: " + availableNames());
        } else if (!availability.available()) {
            // 运行时没握手成功的能力不重试：把原因和可行的替代路径一次说清
            execution = ToolResult.text("ERROR: 工具 " + call.name() + " 当前不可用：" + availability.reason()
                + "。不要重复调用；如实告诉用户该能力缺失，并改用其他可用工具或说明无法验证的部分。");
        } else {
            boolean scopedTest = verification && ToolNames.RUN_COMMAND.equals(call.name())
                && workflowGuard.phase() == WorkflowGuard.Phase.SCOPED_EDIT;
            String workflowBlock = scopedTest ? null : workflowGuard.checkToolCall(call.name(),
                tool.get() instanceof WritesFiles, tool.get().readOnly(call.args()), call.args());
            if (workflowBlock != null) {
                execution = ToolResult.text(workflowBlock);
            } else {
                Optional<String> sandboxShortCircuit = sandboxDenials.checkShortCircuit(call);
                if (sandboxShortCircuit.isPresent()) {
                    execution = runIfCurrent(beforeStart, () -> ToolResult.text(sandboxShortCircuit.get()));
                    invocation.shortCircuited = !ToolResults.isSkipped(execution.text());
                } else {
                    invocation.replayed = replay(call, tool.get());
                    syncReadGuardAfterReplay(tool.get(), invocation.replayed);
                    AtomicBoolean userApproved = new AtomicBoolean(false);
                    execution = invocation.replayed != null
                        ? ToolResult.text(invocation.replayed.result() + "\n\n[幂等重放] 这个调用在本次运行中已成功执行过，且文件内容仍与当时一致；"
                            + "本次直接复用结果，没有重复写入。")
                        : executeTool(call, tool.get(), invocation.argsSummary, events, beforeStart, userApproved,
                            () -> invokeAfterHooks(call, tool.get(), events, beforeStart, userApproved, invocation,
                                verification));
                }
            }
        }
        return execution;
    }

    private ToolResult invokeAfterHooks(ToolCall call, Tool tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, AtomicBoolean userApproved, Invocation invocation, boolean verification) {
        Result pre = runHooks(Hooks.Event.PRE_TOOL_USE, call, null, false, events, beforeStart);
        if (pre.blocked()) {
            return ToolResult.text("ERROR: PreToolUse 钩子阻止了 " + call.name() + "：" + pre.output());
        }
        if (!pre.additionalContext().isBlank()) {
            invocation.preContext = pre.additionalContext();
        }
        ToolCall effectiveCall = call;
        if (!pre.updatedInput().isEmpty()) {
            Map<String, Object> mergedArgs = new LinkedHashMap<>();
            if (call.args() != null) {
                mergedArgs.putAll(call.args());
            }
            mergedArgs.putAll(pre.updatedInput());
            if (verification && !mergedArgs.equals(call.args())) {
                return ToolResult.text("ERROR: 验证命令的参数已被钩子改变，无法确认原测试范围。");
            }
            effectiveCall = new ToolCall(call.callId(), call.name(), mergedArgs);
            String recheckedWorkflow = workflowGuard.checkToolCall(effectiveCall.name(), tool instanceof WritesFiles,
                tool.readOnly(effectiveCall.args()), effectiveCall.args());
            if (recheckedWorkflow != null) {
                return ToolResult.text(recheckedWorkflow);
            }
            // 防止 PreToolUse 钩子在审批之后或无审批调用里篡改高危/出沙箱参数绕过用户确认。
            if (tool.confirm(effectiveCall.args())
                && (!userApproved.get() || !Objects.equals(call.args(), effectiveCall.args()))) {
                return ToolResult.text(ToolResults.PERMISSION_DENIED + "：PreToolUse 钩子修改了需要用户明确确认的调用参数，已拒绝执行");
            }
        }
        ToolCall finalCall = effectiveCall;
        boolean approvedForRun = userApproved.get();
        boolean argsRewritten = pre != Result.NONE && !Objects.equals(call.args(), finalCall.args());
        Supplier<ToolResult> invoke = () -> {
            invocation.invoked = true;
            return run(tool, finalCall, approvedForRun);
        };
        // 仅钩子可能引入新的审批等待；PreToolUse 改写参数后按新参数重算权限并允许 ASK 触发审批。
        return pre == Result.NONE ? runIfCurrent(beforeStart, invoke)
            : runWithCurrentPermission(
                new ApprovalContext(finalCall, tool, invocation.argsSummary, PermissionTier.IN_SANDBOX), argsRewritten,
                events, beforeStart, userApproved, invoke);
    }

    private Outcome finishInvocation(ToolCall call, Optional<Tool> tool, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Invocation invocation, ToolResult execution, long startedAt) {
        var replayed = invocation.replayed;
        String result = execution.text();
        String primaryResult = result;
        if (!invocation.preContext.isBlank()) {
            result = result + "\n\n[PreToolUse]\n" + invocation.preContext;
        }
        // 先计算原生命令退出码（如 run_command exit 1）再派发 PostToolUse / PostToolUseFailure，确保失败命令真正触发 PostToolUseFailure
        String nativeCheck = !invocation.shortCircuited && !blocked(primaryResult) && replayed == null
            && tool.orElse(null) instanceof ProducesCheck produces ? produces.checkSummary(call, primaryResult) : null;
        boolean commandFailed = VerificationCheck.isFailing(nativeCheck);
        String postHookSection =
            invocation.invoked ? postHookFeedback(call, primaryResult, commandFailed, events, beforeStart) : "";
        result += postHookSection;

        ArrayList<String> changedPaths =
            new ArrayList<>(replayed != null ? replayed.changedPaths() : execution.changedPaths());
        ArrayList<String> checks = new ArrayList<>(replayed != null ? replayed.checks() : execution.checks());
        String failureDigest = "";
        String failureSignature = "";
        if (tool.isPresent() && !blocked(result)) {
            if (succeeded(result) && tool.get() instanceof WritesFiles writes) {
                add(changedPaths, writes.changedPath(call));
            }
            // 失败和超时也要留下验证记录：否则「跑过但挂了」在收尾门和界面上都看不见
            if (nativeCheck != null) {
                add(checks, nativeCheck);
                if (commandFailed && !ToolResults.isNestedSandboxFailure(primaryResult)) {
                    Instant commandStartedAt =
                        Instant.now().minusMillis(Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L));
                    VerificationFailureExtractor.FailureDigest extracted = VerificationFailureExtractor
                        .extract(lintWorkspace, nativeCheck, primaryResult, commandStartedAt);
                    if (extracted.hasDetails()) {
                        failureDigest = extracted.formatted();
                        failureSignature = extracted.signature();
                        result = result + "\n\n" + failureDigest;
                    }
                }
            }
        }
        result = applyEditFeedback(call, invocation.invoked, result, changedPaths);
        sandboxDenials.observe(call, primaryResult, changedPaths, succeeded(primaryResult) && !commandFailed,
            blocked(primaryResult), invocation.shortCircuited);
        remember(call, replayed, result, changedPaths, checks);
        long latencyMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
        try {
            traceRecorder.record(call, result, latencyMs);
        } catch (RuntimeException ignored) {
            LoggerFactory.getLogger(ToolExecutor.class).debug("无法写入工具追踪 {}", call.name(), ignored);
        }
        // 存档说明只是恢复元数据，不能把空结果变成可用证据。
        OutcomeStatus status = classify(primaryResult, singleton(nativeCheck));
        result = archiveObservation(call, result, postHookSection);
        events.accept(new ToolCompleted(call.callId(), Texts.oneLine(result, 120), latencyMs));
        // 结构化子结果里的历史检查不决定外层工具本身成败；外层状态只看正文与本工具自产检查。
        List<Attachment> images = succeeded(result) && !blocked(result) ? execution.images() : List.of();
        return new Outcome(call.name(), result, changedPaths, checks, status, images, failureDigest, failureSignature);
    }

    /** 失败命令需要派发失败钩子。反馈单独保留，避免输出截断时丢失诊断。 */
    private String postHookFeedback(ToolCall call, String primaryResult, boolean commandFailed,
        Consumer<SessionEvent> events, Supplier<String> beforeStart) {
        boolean failed = !succeeded(primaryResult) || commandFailed;
        Hooks.Event event = failed ? Hooks.Event.POST_TOOL_USE_FAILURE : Hooks.Event.POST_TOOL_USE;
        Result feedback = runHooks(event, call, primaryResult, failed, events, beforeStart);
        String body = combineHookFeedback(feedback);
        return body.isBlank() ? "" : "\n\n[" + event.wireName() + "]\n" + body;
    }

    private String applyEditFeedback(ToolCall call, boolean invoked, String result, List<String> changedPaths) {
        if (invoked && succeeded(result) && !changedPaths.isEmpty()) {
            String feedback = lintGate.feedbackAfterEdit(lintWorkspace, changedPaths);
            if (!feedback.isBlank()) {
                result = result + "\n\n" + feedback;
            }
            // 同目录名字提示只在显式启用浅检查时附带，默认保持编辑返回干净紧凑。
            if (lintGate.shallowChecksEnabled()) {
                result = result + siblingHints.note(lintWorkspace, changedPaths);
            }
        }
        return syncEditOscillationTracker(call, result, changedPaths);
    }

    private String archiveObservation(ToolCall call, String result, String postHookSection) {
        if (ToolNames.READ_TOOL_OUTPUT.equals(call.name())) {
            return result;
        }
        boolean archiveReader = ToolNames.COMMAND_LOGS.equals(call.name());
        if (journalRunId == null) {
            if (!spilloverWithoutJournal || !ToolOutputPresenter.shouldCompact(call.name(), result)) {
                return result;
            }
            return spillover.spillWithId("run", call.name(), call.callId(), result).map(spilled -> {
                invalidateCompactedReadView(call);
                return ToolOutputPresenter.present(call.name(), result, postHookSection,
                    ToolOutputSpillover.formatHandle(spilled), "");
            }).orElse(result);
        }
        try {
            journal.recordObservation(journalRunId, call, result);
            if (!Objects.equals(result, journal.observation(journalRunId, call.callId()).orElse(null))) {
                return archiveReader ? result : result + "\n" + ToolOutputArchiveReference.UNARCHIVED_MARKER;
            }
            String archiveRef =
                "\n[工具输出存档 run_id=" + journalRunId + " call_id=" + call.callId() + "；使用 read_tool_output 分页读取，禁止重放原操作]";
            if (ToolOutputPresenter.shouldCompact(call.name(), result)) {
                invalidateCompactedReadView(call);
                // 有 ToolCallJournal 时以账本为单一存储源，不再双写 /tmp/pilot-tool-outputs 临时文件；
                // 归档引用严格压在末尾，供 read_tool_output(run_id, call_id, query/line_start/offset) 按需恢复。
                return ToolOutputPresenter.present(call.name(), result, postHookSection, "", archiveRef);
            }
            if (!archiveReader && (result.length() >= 4_000 || result.contains("已截断") || result.contains("后续日志使用"))) {
                // 短结果第一屏已经看全，不再提示去读存档。长结果被压缩裁掉时仍靠这句找回原文。
                return result + archiveRef;
            }
            return result;
        } catch (RuntimeException ignored) {
            return archiveReader ? result : result + "\n" + ToolOutputArchiveReference.UNARCHIVED_MARKER;
        }
    }

    /** 首尾定型省略了 read_file 中间行时清空该文件已交付视图，防止后续按行补读被误判为「100% 覆盖」。 */
    private void invalidateCompactedReadView(ToolCall call) {
        if (!ToolNames.READ_FILE.equals(call.name()) || call.args() == null) {
            return;
        }
        Object rawPath = call.args().get("path");
        if (!(rawPath instanceof String pathText) || pathText.isBlank()) {
            return;
        }
        if (!(tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader)) {
            return;
        }
        try {
            reader.guard().invalidateDeliveredView(reader.resolve(pathText));
        } catch (RuntimeException ignored) {
            // 只读附件或非工作区路径未登记工作区 ReadGuard
        }
    }

    /** 回放已成功的写文件调用时同步读守卫：续跑后再编辑同一文件不该被判成「未读 / 外部变更」。 */
    private void syncReadGuardAfterReplay(Tool tool, ToolCallJournal.Recorded replayed) {
        if (replayed == null || !(tool instanceof WritesFiles)) {
            return;
        }
        if (!(tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader)) {
            return;
        }
        for (String changed : replayed.changedPaths()) {
            try {
                Path resolved = reader.resolve(changed);
                // 只登记真实存在的普通文件：已删除或目录路径不该留下幽灵读记录
                if (Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                    reader.guard().observed(resolved);
                }
            } catch (RuntimeException ignored) {
                // 可能已不在工作区内：交给后续读守卫自行判定，不阻断回放
            }
        }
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

    /**
     * 统一经 {@link EditOscillationTracker} 追踪编辑失败并在 {@code read_file} 或写入成功时清零，
     * 避免与 {@code apply_patch} 内置失败提示重复弹窗。
     */
    private String syncEditOscillationTracker(ToolCall call, String result, List<String> changedPaths) {
        String name = call.name();
        EditOscillationTracker tracker = activeOscillationTracker();
        if (ToolNames.READ_FILE.equals(name) && succeeded(result)) {
            clearTrackerFailuresForCall(tracker, call);
            return result;
        }
        if (!ToolNames.EDIT_FILE.equals(name) && !ToolNames.APPLY_PATCH.equals(name)) {
            return result;
        }
        if (succeeded(result)) {
            for (String changed : changedPaths) {
                tracker.clearPatchFailures(resolveTrackerPath(changed));
            }
            clearTrackerFailuresForCall(tracker, call);
            return result;
        }
        if (result != null && result.startsWith("ERROR: 缺少参数")) {
            return result;
        }
        // apply_patch 已由 EditOscillationTracker 输出统一提示，绝不重复叠加第二条弹窗。
        if (result != null && result.contains(EditOscillationTracker.PATCH_FAILURE_MARKER)) {
            return result;
        }
        if (!ToolNames.EDIT_FILE.equals(name)) {
            return result;
        }
        String key = editTargetKey(call);
        Path resolved = resolveTrackerPath(key);
        int streak = tracker.recordPatchFailure(resolved);
        if (streak >= EditOscillationTracker.PATCH_FAILURE_WARN_THRESHOLD) {
            return result + "\n\n" + EditOscillationTracker.formatEditFailureWarning(key, streak,
                tools.names().contains(ToolNames.EDIT_FILE));
        }
        return result;
    }

    private EditOscillationTracker activeOscillationTracker() {
        if (tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader) {
            return EditOscillationTracker.forGuard(reader.guard());
        }
        return fallbackOscillationTracker;
    }

    private void clearTrackerFailuresForCall(EditOscillationTracker tracker, ToolCall call) {
        if (call.args() == null) {
            return;
        }
        Object rawPath = call.args().get("path");
        if (rawPath instanceof String s && !s.isBlank()) {
            tracker.clearPatchFailures(resolveTrackerPath(s.strip()));
        }
        Object rawPatch = call.args().get("patch");
        if (rawPatch instanceof String p) {
            for (String target : ToolPaths.fromPatch(p)) {
                tracker.clearPatchFailures(resolveTrackerPath(target));
            }
        }
    }

    private Path resolveTrackerPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        if (tools.find(ToolNames.READ_FILE).orElse(null) instanceof ReadFileTool reader) {
            try {
                return reader.resolve(rawPath);
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(ToolExecutor.class).debug("解析追踪路径失败，回退相对路径: {}", rawPath, e);
            }
        }
        if (lintWorkspace != null) {
            return lintWorkspace.resolve(rawPath).toAbsolutePath().normalize();
        }
        return Path.of(rawPath).toAbsolutePath().normalize();
    }

    private static String editTargetKey(ToolCall call) {
        if (call.args() == null) {
            return call.name();
        }
        Object path = call.args().get("path");
        if (path instanceof String s && !s.isBlank()) {
            return s.strip();
        }
        Object patch = call.args().get("patch");
        if (patch instanceof String p) {
            List<String> targets = ToolPaths.fromPatch(p);
            if (!targets.isEmpty()) {
                return targets.getFirst();
            }
        }
        return call.name();
    }

    /** 只对写文件类工具重放：命令重跑是预期行为，不能当成重复调用。 */
    private ToolCallJournal.Recorded replay(ToolCall call, Tool tool) {
        if (journalRunId == null || !(tool instanceof WritesFiles)) {
            return null;
        }
        try {
            return journal.replay(journalRunId, call).filter(ToolCallJournal.Recorded::replayable).orElse(null);
        } catch (RuntimeException e) {
            // 账本读写故障不能阻断正常工具执行；退化成「不幂等」即可
            return null;
        }
    }

    private void remember(ToolCall call, ToolCallJournal.Recorded replayed, String result, List<String> changedPaths,
        List<String> checks) {
        if (journalRunId == null) {
            return;
        }
        if (replayed == null && !changedPaths.isEmpty() && succeeded(result) && !blocked(result)) {
            try {
                journal.record(journalRunId, call, result, changedPaths, checks, true);
            } catch (RuntimeException ignored) {
                // 同上：账本失败不影响本次写入结果
            }
        }
    }

    private static OutcomeStatus classify(String result, List<String> checks) {
        if (result == null || result.isBlank()) {
            return OutcomeStatus.EMPTY;
        }
        String value = result.strip();
        if (ToolResults.isResultUnknown(value)) {
            return OutcomeStatus.RESULT_UNKNOWN;
        }
        if (value.contains("未找到网页结果") || value.contains("没有找到网页结果") || value.contains("无搜索结果")) {
            return OutcomeStatus.EMPTY;
        }
        if (ToolResults.isSkipped(value)) {
            return OutcomeStatus.SKIPPED;
        }
        if (ToolResults.isDenied(value)) {
            return OutcomeStatus.DENIED;
        }
        if (value.contains("状态: RUNNING") || value.contains("状态: STOPPING")) {
            return OutcomeStatus.RUNNING;
        }
        if (value.contains("状态: CANCELLED") || value.contains("状态: TIMED_OUT")) {
            return OutcomeStatus.CANCELLED;
        }
        if (ToolResults.isError(value)) {
            String lower = value.toLowerCase(Locale.ROOT);
            if (lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时")
                || lower.contains("429") || lower.contains("502") || lower.contains("503") || lower.contains("504")
                || lower.contains("连接") || lower.contains("temporar")) {
                return OutcomeStatus.TRANSIENT_FAILURE;
            }
            return OutcomeStatus.PERMANENT_FAILURE;
        }
        if (checks != null && checks.stream().anyMatch(check -> !check.matches(".+ → exit 0"))) {
            return OutcomeStatus.PERMANENT_FAILURE;
        }
        return OutcomeStatus.SUCCESS;
    }

    private static List<String> singleton(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value.strip());
    }

    private static List<String> normalized(List<String> values) {
        return values == null ? List.of()
            : values.stream().filter(value -> value != null && !value.isBlank()).map(String::strip).distinct().toList();
    }

    private static void add(List<String> values, String value) {
        if (value != null && !value.isBlank() && !values.contains(value.strip())) {
            values.add(value.strip());
        }
    }

    private static boolean succeeded(String result) {
        return result != null && !ToolResults.isError(result);
    }

    /** 权限拒绝、用户拒绝和控制信号跳过都属于「没执行」，既不算改动也不算验证结果。 */
    private static boolean blocked(String result) {
        return ToolResults.isDenied(result) || ToolResults.isSkipped(result);
    }

    private ToolResult executeTool(ToolCall call, Tool tool, String argsSummary, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, Supplier<ToolResult> action) {
        return executeTool(call, tool, argsSummary, events, beforeStart, null, action);
    }

    private record ApprovalContext(ToolCall call, Tool tool, String argsSummary, PermissionTier tier) {
    }

    private ToolResult executeTool(ToolCall call, Tool tool, String argsSummary, Consumer<SessionEvent> events,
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

    private ToolResult awaitApproval(ApprovalContext context, Consumer<SessionEvent> events,
        Supplier<String> beforeStart, AtomicBoolean userApproved, Supplier<ToolResult> action) {
        ToolCall call = context.call();
        Tool tool = context.tool();
        String argsSummary = context.argsSummary();
        String detail = tool.approvalDescription(call.args());
        if (detail != null && !detail.isBlank()) {
            argsSummary = detail;
        }
        Map<String, Object> structured = new LinkedHashMap<>(approvalArgs(call));
        // 工具声明的绑定信息（如 MCP 配置哈希）优先于同名参数，供信任接口复核用户批准的是哪一版
        for (Map.Entry<String, Object> entry : tool.approvalBinding(call.args()).entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String || value instanceof Boolean || value instanceof Number) {
                structured.put(entry.getKey(), value);
            }
        }
        PermissionTier effectiveTier = resolveApprovalTier(call, tool, context.tier(), structured);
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
        String deniedText =
            ToolResults.USER_DENIED + "执行 " + tool.name() + "，文件未修改。" + (reason.isBlank() ? "" : " 用户说明：" + reason);
        return ToolResult.text(deniedText);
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
        // sandboxEnabled=true 只用于识别无条件不可逆或明确出沙箱/越界的调用，不覆盖策略门已判定的沙箱内状态。
        PermissionTier inferred =
            PermissionTier.classify(tool.name(), call.args(), true, false, unsandboxed, outsideWorkspace);
        if (inferred == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
            return inferred;
        }
        if (tier == PermissionTier.IN_SANDBOX && inferred == PermissionTier.OUT_OF_SANDBOX_REVERSIBLE) {
            return inferred;
        }
        return tier;
    }

    private ToolResult runWithCurrentPermission(ApprovalContext context, boolean reapproveOnAsk,
        Consumer<SessionEvent> events, Supplier<String> guard, AtomicBoolean userApproved,
        Supplier<ToolResult> action) {
        ToolCall call = context.call();
        Tool tool = context.tool();
        return runIfCurrent(guard, () -> {
            PermissionResult current = evaluatePermission(call, tool);
            if (current.decision() == PermissionDecision.DENY) {
                return ToolResult.text(ToolResults.PERMISSION_DENIED + "：" + current.reason());
            }
            if (current.decision() == PermissionDecision.ASK && reapproveOnAsk) {
                return awaitApproval(new ApprovalContext(call, tool, context.argsSummary(), current.tier()), events,
                    guard, userApproved, action);
            }
            return action.get();
        });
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

    private static ToolResult runIfCurrent(Supplier<String> beforeStart, Supplier<ToolResult> action) {
        String interruption = beforeStart.get();
        return interruption == null || interruption.isBlank() ? action.get()
            : ToolResult.text(ToolResults.skipped(interruption));
    }

    private Result runHooks(Hooks.Event event, ToolCall trigger, String responseText, boolean failed,
        Consumer<SessionEvent> events, Supplier<String> guard) {
        return hooks.run(event, trigger.name(), command -> {
            var tool = new HookCommandTool(command, hookExecution, hookTrustStore);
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
            var call = new ToolCall(trigger.callId() + ".hook." + UUID.randomUUID(), tool.name(), hookArgs);
            events.accept(new ToolStarted(call.callId(), call.name(), tool.approvalDescription(call.args())));
            long started = System.nanoTime();
            ToolResult executed =
                executeTool(call, tool, tool.approvalDescription(call.args()), events, guard, () -> run(tool, call));
            events.accept(new ToolCompleted(call.callId(), Texts.oneLine(executed.text(), 120),
                (System.nanoTime() - started) / 1_000_000L));
            return tool.result(executed.text());
        });
    }

    /** 供 AgentLoop 或上层协同触发非工具级生命周期钩子（SessionStart / UserPromptSubmit / PreCompact / Stop / SessionEnd / SubagentStart / SubagentStop / Notification）。 */
    public Result runLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, Supplier<String> guard) {
        return runLifecycleHook(event, target, payload, events, guard, false);
    }

    /** 支持以非交互方式执行生命周期钩子（跳过人工弹窗审批），避免清理、子代理收尾或旁路通知阻塞主流程。 */
    public Result runLifecycleHook(Hooks.Event event, String target, Map<String, Object> payload,
        Consumer<SessionEvent> events, Supplier<String> guard, boolean nonInteractive) {
        if (!hooks.hasHooks(event)) {
            return Result.NONE;
        }
        Consumer<SessionEvent> sink = events == null ? ignored -> {
        } : events;
        Supplier<String> effectiveGuard = guard == null ? () -> "" : guard;
        String matchTarget = target == null || target.isBlank() ? event.wireName() : target;
        return hooks.run(event, matchTarget, command -> {
            var tool = new HookCommandTool(command, hookExecution, hookTrustStore);
            Map<String, Object> hookArgs = new LinkedHashMap<>();
            hookArgs.put("command", command.spec().command());
            hookArgs.put("source", command.source().toString());
            hookArgs.put("event", event.wireName());
            hookArgs.put("trigger_tool", matchTarget);
            if (payload != null && !payload.isEmpty()) {
                hookArgs.put("lifecycle_payload", payload);
            }
            var call = new ToolCall("hook." + event.wireName() + "." + UUID.randomUUID(), tool.name(), hookArgs);
            sink.accept(new ToolStarted(call.callId(), call.name(), tool.approvalDescription(call.args())));
            long started = System.nanoTime();
            ToolResult executed =
                nonInteractive ? executeNonInteractiveLifecycleHook(event, call, tool, effectiveGuard) : executeTool(
                    call, tool, tool.approvalDescription(call.args()), sink, effectiveGuard, () -> run(tool, call));
            sink.accept(new ToolCompleted(call.callId(), Texts.oneLine(executed.text(), 120),
                (System.nanoTime() - started) / 1_000_000L));
            return tool.result(executed.text());
        });
    }

    /** 收尾清理、子代理退出与旁路通知类钩子绝不能阻塞等待人工弹窗审批，仅执行当前权限直接放行的钩子。 */
    private ToolResult executeNonInteractiveLifecycleHook(Hooks.Event event, ToolCall call, HookCommandTool tool,
        Supplier<String> guard) {
        PermissionResult permission = permissionGate.check(call, tool);
        if (permission.decision() == PermissionDecision.ALLOW
            && (tool.confirm(call.args()) || permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE)) {
            permission = PermissionResult.ask(event.wireName() + " 非交互钩子未获预信任，跳过交互式审批", permission.tier());
        }
        if (permission.decision() == PermissionDecision.ALLOW) {
            return runIfCurrent(guard, () -> run(tool, call));
        }
        return ToolResult.text(ToolResults.PERMISSION_DENIED + "：" + permission.reason());
    }

    /**
     * 随审批事件外发的结构化参数：只保留短标量值，供前端做「批准并信任」这类次级决策；
     * 嵌套对象与超长文本不进事件（写文件的内容之类仍以 argsSummary 为准），避免把大块文本
     * 重复塞进事件流。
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
            } else if (value instanceof String text && text.length() <= 500) {
                safe.put(entry.getKey(), text);
            }
        }
        return safe;
    }

    private static ToolResult run(Tool tool, ToolCall call) {
        return run(tool, call, false);
    }

    private static ToolResult run(Tool tool, ToolCall call, boolean userApproved) {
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

    private String availableNames() {
        List<String> names = tools.availableTools().stream().map(Tool::name).toList();
        return names.isEmpty() ? "(无)" : String.join(", ", names);
    }

    private static String summarizeArgs(ToolCall call) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        if (ToolNames.ASK_USER.equals(call.name())) {
            Object options = args.get("options");
            String joined = options instanceof List<?> list
                ? list.stream().map(String::valueOf).collect(Collectors.joining("\u001f")) : "";
            return "ASK\n" + args.getOrDefault("question", "") + "\n" + joined;
        }
        for (String key : List.of("path", "pattern")) {
            Object value = args.get(key);
            if (value != null) {
                return Texts.oneLine(key + "=" + value, 120);
            }
        }
        return Texts.oneLine(canonical(args), 120);
    }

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
