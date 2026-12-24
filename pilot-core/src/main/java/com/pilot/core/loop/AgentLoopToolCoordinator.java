package com.pilot.core.loop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.flow.WorkflowGuard;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionTier;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.code.LocalCodeChecker;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 工具批调度与防空转巡检协作者：负责把单步工具批交给 {@link ToolTurn} 串并行执行，
 * 随后串联重复调用、动态轮询、验证死循环、OS 沙箱短路、同错连败熔断与编码中途诊断检查点
 */
@Slf4j
class AgentLoopToolCoordinator {

    private static final int MIN_NON_ERROR_REPEAT_ABORT = 12; // 非报错类相同调用的兜底熔断下限

    private final AgentLoopState state; // 共享循环状态容器
    private final AgentLoopContextSupport contextSupport; // 上下文与插话支撑
    private final AgentLoopOutcomeRecorder outcomeRecorder; // 单条工具结果记账器

    AgentLoopToolCoordinator(AgentLoopState state, AgentLoopContextSupport contextSupport,
        AgentLoopOutcomeRecorder outcomeRecorder) {
        this.state = state;
        this.contextSupport = contextSupport;
        this.outcomeRecorder = outcomeRecorder;
    }

    /**
     * 执行当前步工具批并依次检查各类空转与失败循环信号；用户取消时返回取消结果，否则返回 null
     */
    AgentLoop.Result handleToolCalls(List<ToolCall> calls, LoopContext context, RepeatState repeatState,
        DynamicPollTracker dynamicPolls) {
        String signature = LoopMessageSupport.signature(calls);
        // 先判断是否为合法后台轮询，避免对同一 taskId 连续查状态被 RepeatState 误杀
        boolean awaitingDynamicObservation = dynamicPolls.canObserveAgain(signature, calls);
        long batchStartedAt = System.currentTimeMillis();
        ToolTurn.Result batch = createToolTurn(context, repeatState).run(calls);
        long batchElapsedMs = Math.max(0L, System.currentTimeMillis() - batchStartedAt);
        if (batch.cancelled() != null) {
            return batch.cancelled();
        }
        // 强工作流启用时计划由 workflowGuard 接管，避免通用 PlanGate 重复催办
        if (!state.getWorkflowGuard().enabled()
            && batch.outcomes().stream().anyMatch(o -> !ToolResults.isSkipped(o.result()))) {
            state.getPlanGate().observeToolTurn();
        }
        // 本批中途被用户插话打断时跳过旧路线的空转/连败检查，避免旧账误伤新方向
        if (batch.interrupted()) return null;
        boolean repeatReminded = checkRepeatState(calls, signature, awaitingDynamicObservation, batch.outcomes(),
            context, repeatState);
        checkDynamicPolls(dynamicPolls, signature, calls, batch.outcomes(), context);
        checkVerificationLoop(calls, batch.outcomes(), batchElapsedMs, context);
        checkSandboxDenialShortCircuit(batch.outcomes(), context);
        // 即使已发重复调用提醒仍照常计入连败熔断器，仅抑制同轮叠发第二条提醒
        checkFailureCircuitBreaker(calls, batch.outcomes(), context, repeatReminded);
        runMidCodingCheckpointIfDue(context);
        return null;
    }

    /**
     * 组装单步工具批执行器：把结果记账、插话合并、图片刷出、并行安全策略与取消回调绑定进去
     */
    private ToolTurn createToolTurn(LoopContext context, RepeatState repeatState) {
        // 绑定主线程回调：每条工具结果如何落账、遇到用户插话怎么合、整批完事怎么刷图和查空转
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (call, outcome) -> outcomeRecorder.recordToolOutcome(call, outcome, context.changedFiles(),
                context.checks(), context.messages()),
            correction -> contextSupport.applySteering(context.messages(), context.events(), correction),
            outcomes -> {
                outcomeRecorder.flushToolImages(context.messages());
                outcomeRecorder.stopIfObservationWentIdle(outcomes, context);
            }, repeatState::reset,
            () -> contextSupport.stopForCancellation(context.messages(), context.events()));

        // 再配上并行判定策略（只读并行安全、写操作按不交路径放行），交给 ToolTurn 驱动
        ToolTurn.ParallelPolicy parallelPolicy = new ToolTurn.ParallelPolicy(
            state.getPermissionGate().supportsParallelPrecheck(), this::parallelSafe, this::parallelWriteTargets,
            state.getParallelWorkerScope());
        return new ToolTurn(
            new ToolTurn.Runtime(state.getToolExecutor(), state.getCancellation(), state.getPendingInput(),
                state.getExecutionPolicy(), parallelPolicy, callbacks),
            context);
    }

    /**
     * 核对相同调用重复次数：连续报错严格按阈值熔断，只读重复放宽下限避免排查时误杀
     */
    private boolean checkRepeatState(List<ToolCall> calls, String signature, boolean awaitingDynamicObservation,
        List<ToolExecutor.Outcome> outcomes, LoopContext context, RepeatState repeatState) {
        if (awaitingDynamicObservation) {
            repeatState.reset();
            return false;
        }
        int repeated = repeatState.record(signature, outcomes);
        // 连续报错严格按 repeatAbortAt 熔断，非报错只读重复放宽至 max(2x, 12) 避免误伤排查
        boolean allFailed = !outcomes.isEmpty()
            && outcomes.stream().allMatch(o -> ToolResults.isError(o.result()) || ToolResults.isSkipped(o.result()));
        AgentLoop.Config config = state.getConfig();
        int abortAt = allFailed ? config.repeatAbortAt()
            : Math.clamp(config.repeatAbortAt() * 2L, MIN_NON_ERROR_REPEAT_ABORT, Integer.MAX_VALUE);
        Checks.isTrue(repeated < abortAt, () -> {
            String toolNames = calls.stream().map(ToolCall::name).distinct().collect(Collectors.joining(", "));
            return new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS, "工具调用 " + toolNames + " 连续 " + repeated
                + " 次以相同参数返回相同" + (allFailed ? "错误" : "结果") + "，已熔断停止以避免空转消耗；请调整思路或补充缺失条件后继续。");
        });
        if (config.repeatRemindAt() <= 0 || repeated < config.repeatRemindAt()) return false;
        if (state.getPhaseRouter() != null) {
            state.getPhaseRouter().escalateToPlanner("执行阶段连续 " + repeated + " 次重复调用无进展");
        }
        context.runtimeGuidance().add(LoopMessageSupport.repeatReminder(calls, repeated));
        context.events().accept(new RunContinued(1, 1, "重复调用提醒：连续第 " + repeated + " 次无新结果"));
        return true;
    }

    /**
     * 观察后台任务轮询是否陷入无变化空转：先给温和提示，超限则暂停高频轮询让用户或稍后再查
     */
    private static void checkDynamicPolls(DynamicPollTracker dynamicPolls, String signature, List<ToolCall> calls,
        List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        DynamicPollTracker.Decision decision = dynamicPolls.observe(signature, calls, outcomes);
        if (decision.remind()) {
            context.runtimeGuidance()
                .add(LoopMessageSupport.stuckReminder(calls, decision.unchangedCount(), "后台任务仍处于运行中，状态与日志没有产生新观察"));
            context.events().accept(new RunContinued(1, 1, "后台状态连续 " + decision.unchangedCount() + " 次未变化，提示换路或等待"));
        }
        Checks.isTrue(!decision.abort(), () -> new ExecutionPolicy.Stop(RunFailureCode.WAITING,
            "后台任务连续 " + decision.unchangedCount() + " 次有界观察都没有新状态，已暂停高频轮询；稍后使用原 taskId 继续查询，观察状态或日志是否发生变化。"));
    }

    /**
     * 把本批验证结果喂给防验证死循环追踪器：触发熔断直接停机，触发提醒就切回规划模型并塞纠偏提示
     */
    private void checkVerificationLoop(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes, long batchElapsedMs,
        LoopContext context) {
        VerificationLoopTracker.Decision decision =
            state.getVerificationLoopTracker().observeBatch(calls, outcomes, batchElapsedMs);
        Checks.isTrue(!decision.abort(),
            () -> new ExecutionPolicy.Stop(RunFailureCode.NO_PROGRESS, decision.abortMessage()));
        if (!decision.hasGuidance()) return;
        if (state.getPhaseRouter() != null) state.getPhaseRouter().escalateToPlanner(decision.eventReason());
        context.runtimeGuidance().add(decision.guidance());
        context.events().accept(new RunContinued(1, 1, decision.eventReason()));
    }

    /**
     * 检查本批有没有撞上 OS 沙箱短路拦截，撞上了立刻提醒模型换参数或改缓存目录，别硬着头皮重跑
     */
    private static void checkSandboxDenialShortCircuit(List<ToolExecutor.Outcome> outcomes, LoopContext context) {
        if (outcomes == null) {
            return;
        }
        for (ToolExecutor.Outcome outcome : outcomes) {
            if (outcome != null && RuntimeGuidance.SandboxDenialTracker.isShortCircuited(outcome.result())) {
                context.runtimeGuidance().addSystemUpdate("重复命令已被 OS 沙箱短路拦截（[SANDBOX_DENIED]），原样重试不会成功。",
                    "请立即按工具结果中的换路建议修改参数（如 --incremental false）或改用工作区内缓存目录后再执行。");
                return;
            }
        }
    }

    /**
     * 喂给同错连败熔断器：同一报错连撞多次就拉响警报并切回规划模型，suppressReminder 防同轮重复刷屏
     */
    private void checkFailureCircuitBreaker(List<ToolCall> calls, List<ToolExecutor.Outcome> outcomes,
        LoopContext context, boolean suppressReminder) {
        var alert = state.getFailureCircuitBreaker().observeBatch(calls, outcomes);
        if (suppressReminder || alert.isEmpty()) {
            return;
        }
        RuntimeGuidance.FailureCircuitBreaker.StrikeAlert strike = alert.get();
        if (state.getPhaseRouter() != null) {
            state.getPhaseRouter().escalateToPlanner("同一错误连续失败 " + strike.count() + " 次，触发策略切换");
        }
        context.runtimeGuidance().addSystemUpdate(strike.line1(), strike.line2());
        context.events().accept(new RunContinued(1, 1, "同一错误连续失败 " + strike.count() + " 次，停止重复修改并重读原始错误"));
    }

    /**
     * 判断工具是否声明可并行且已过权限预检（无需弹窗审批）
     */
    private boolean parallelSafe(ToolCall call) {
        return state.getTools().find(call.name())
            .map(tool -> tool.parallelSafe(call.args()) && state.getPermissionGate().check(call, tool).isAllowed())
            .orElse(false);
    }

    /**
     * 计算写文件调用的目标路径集合，返回空集合表示保守串行；路径冲突由 {@link ToolTurn} 核对
     */
    private Set<String> parallelWriteTargets(ToolCall call) {
        if (!ToolNames.FILE_EDITS.contains(call.name())) {
            return Set.of();
        }
        return state.getTools().find(call.name()).map(tool -> {
            // 任何需要人工确认、硬阻断或沙箱外不可逆写入的调用，统统退回串行保安全
            if (tool.hardBlocked(call.args()) || tool.confirm(call.args())) {
                return Set.<String>of();
            }
            var permission = state.getPermissionGate().check(call, tool);
            if (!permission.isAllowed() || permission.tier() == PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE) {
                return Set.<String>of();
            }

            // 收集所有写入路径；只要有一条路径解析不出或为空就整体放弃并行，免得并发写花同一个文件
            List<String> targets = tool.writtenPaths(call.args());
            if (targets == null || targets.isEmpty()) {
                return Set.<String>of();
            }
            Set<String> out = new LinkedHashSet<>();
            for (String target : targets) {
                if (target == null || target.isBlank()) {
                    return Set.<String>of();
                }
                out.add(target.strip());
            }
            return Set.copyOf(out);
        }).orElse(Set.of());
    }

    /**
     * 编码中途按冷却策略运行一次本地编译/类型诊断，尽早暴露语法与类型错误
     */
    private void runMidCodingCheckpointIfDue(LoopContext context) {
        // 先看工作流是否开了且到了检查点时机；重型构建项目（Maven/Gradle/Cargo）走更长冷却防拖慢节奏
        WorkflowGuard workflowGuard = state.getWorkflowGuard();
        Path workspace = state.getQualityWorkspace();
        if (!workflowGuard.enabled() || workspace == null || state.getCancellation().cancelled()
            || !workflowGuard.isMidCodingCheckpointDue()) {
            return;
        }
        String target = latestVerifiableChangedFile(context.changedFiles());
        long cooldownMs = isHeavyBuildWorkspace(workspace, target) ? WorkflowGuard.HEAVY_CHECKPOINT_COOLDOWN_MS : 0L;
        if (!workflowGuard.consumeMidCodingCheckpointDue(cooldownMs, WorkflowGuard.RECENT_VERIFICATION_AVOIDANCE_MS)) {
            return;
        }

        // 跑一次本地诊断：真查出报错才截断到 1200 字塞进下一轮引导，没装工具或出错静默跳过
        try {
            LocalCodeChecker checker = LocalCodeChecker.installed(workspace);
            if (!checker.available()) {
                return;
            }
            long started = System.nanoTime();
            String diagnostic = checker.diagnose(target);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            log.info("Mid-coding checkpoint completed in {}ms (target={})", elapsedMs, target);
            if (diagnostic != null && !diagnostic.isBlank() && !diagnostic.startsWith("ERROR: 没有可用")
                && !diagnostic.startsWith("当前文件无诊断错误")) {
                String bounded = diagnostic.length() > 1_200 ? diagnostic.substring(0, 1_200) + "\n…（已截断）" : diagnostic;
                context.runtimeGuidance().add("[编码中途检查点] 阶段性编译/类型诊断发现以下问题，请先就地修复再继续下一改动：\n" + bounded);
            }
        } catch (RuntimeException e) {
            log.debug("编码中途检查点跳过: {}", e.getMessage());
        }
    }

    /**
     * 识别 Maven/Gradle/Cargo 等编译较重的项目或对应源码后缀，用来拉长中途诊断冷却时间
     */
    private static boolean isHeavyBuildWorkspace(Path workspace, String target) {
        if (workspace == null) {
            return false;
        }
        // 根目录存在重型构建描述文件，直接算重型项目
        if (Files.isRegularFile(workspace.resolve("pom.xml")) || Files.isRegularFile(workspace.resolve("Cargo.toml"))
            || Files.isRegularFile(workspace.resolve("build.gradle"))
            || Files.isRegularFile(workspace.resolve("build.gradle.kts"))
            || Files.isRegularFile(workspace.resolve("settings.gradle"))
            || Files.isRegularFile(workspace.resolve("settings.gradle.kts"))) {
            return true;
        }
        // 子模块目录没放构建文件时，退而看最近改的文件扩展名
        if (target == null || target.isBlank()) {
            return false;
        }
        String lower = target.toLowerCase(Locale.ROOT);
        return lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts") || lower.endsWith(".rs");
    }

    /**
     * 从本轮改过的文件里挑出最后一个需要编译/类型检查的源码路径作为诊断焦点
     */
    private static String latestVerifiableChangedFile(Set<String> changedFiles) {
        if (changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        String last = null;
        for (String path : changedFiles) {
            if (VerificationCheck.touchesVerifiableCode(List.of(path))) {
                last = path;
            }
        }
        return last;
    }
}
