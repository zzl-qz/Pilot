package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.operationKey;
import static com.pilot.server.agent.GoalExecutionSupport.sameRequirements;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.command.CommandTaskManager;
import com.pilot.kit.util.Checks;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;

import tools.jackson.databind.ObjectMapper;

/**
 * 工具调用观察与证据入账协作者：捕获浏览器子代理动作、解析后台命令与源码版本归属、
 * 将工具结果与验证 check 落盘，并联动防撤销守卫与全绿检查点记录。
 */
class GoalExecutionObserver {

    private static final int MAX_CONSECUTIVE_RESEARCH_FAILURES = 3; // 连续外部检索失败触发熔断上限
    private static final Set<String> RESEARCH_TOOLS = Set.of(ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH);
    private static final Set<String> COMMAND_TOOLS = Set.of(ToolNames.RUN_COMMAND, ToolNames.COMMAND_STATUS);
    private static final Pattern CHECK_EXIT_ZERO = Pattern.compile("(?s).+ → exit 0");

    private final GoalExecutionStateStore store; // 执行状态存储协作者
    private final ObjectMapper mapper; // JSON 编解码器
    private final GoalExecutionWorkspaceTracker workspace; // 工作区路径与源码版本追踪器
    private final InvestigationTracker investigation; // 调查边际收益追踪器
    private final GoalExecutionRevertGuard revertGuard; // 改后撤销防空转守卫
    private final GoalExecutionVerifierTracker verifierTracker; // 独立审计追踪器
    private final Supplier<GreenCheckpointManager> greenCheckpointsSupplier; // 全绿检查点管理器获取器
    private final BooleanSupplier skipRevertTrackingSupplier; // 是否跳过防撤销追踪（只读/运维目标）
    private final Map<String, List<BrowserEvidenceRecord>> browserEvidence = new LinkedHashMap<>(); // 浏览器子代理证据暂存
    private final Map<String, String> toolStartVersions = new LinkedHashMap<>(); // 工具发起时源码版本
    private final Map<String, TaskControlService.TaskContract> toolStartRequirements = new LinkedHashMap<>(); // 发起时契约
    private Function<String, CommandTaskManager.Task> commandLookup = ignored -> null; // 后台命令元数据查询回调
    private int consecutiveResearchFailures; // 连续外部检索失败次数
    private boolean researchRouteUnavailable; // 外部检索链路是否已触发熔断

    GoalExecutionObserver(GoalExecutionStateStore store, ObjectMapper mapper, GoalExecutionWorkspaceTracker workspace,
        InvestigationTracker investigation, GoalExecutionRevertGuard revertGuard,
        GoalExecutionVerifierTracker verifierTracker, Supplier<GreenCheckpointManager> greenCheckpointsSupplier,
        BooleanSupplier skipRevertTrackingSupplier) {
        this.store = Checks.isNotNull(store, "store 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.workspace = Checks.isNotNull(workspace, "workspace 不能为空");
        this.investigation = Checks.isNotNull(investigation, "investigation 不能为空");
        this.revertGuard = Checks.isNotNull(revertGuard, "revertGuard 不能为空");
        this.verifierTracker = Checks.isNotNull(verifierTracker, "verifierTracker 不能为空");
        this.greenCheckpointsSupplier = Checks.isNotNull(greenCheckpointsSupplier, "greenCheckpointsSupplier 不能为空");
        this.skipRevertTrackingSupplier =
            Checks.isNotNull(skipRevertTrackingSupplier, "skipRevertTrackingSupplier 不能为空");
    }

    void setCommandLookup(Function<String, CommandTaskManager.Task> lookup) {
        this.commandLookup = lookup == null ? ignored -> null : lookup;
    }

    boolean isResearchRouteUnavailable() {
        return researchRouteUnavailable;
    }

    synchronized void beforeTool(ToolCall call) {
        if (ToolNames.BROWSER_AGENT.equals(call.name())) {
            browserEvidence.put(call.callId(), List.of());
        }
        toolStartVersions.put(call.callId(), workspace.sourceVersion());
        toolStartRequirements.put(call.callId(), store.task());
    }

    synchronized void captureBrowserEvidence(String callId, List<BrowserEvidenceRecord> records) {
        browserEvidence.replace(callId, records);
    }

    synchronized void onSteering() {
        investigation.reset();
        revertGuard.onSteering();
        verifierTracker.onSteering();
    }

    synchronized void observed(ToolCall call, ToolExecutor.Outcome outcome) {
        List<BrowserEvidenceRecord> captured = browserEvidence.remove(call.callId());
        if (outcome == null) {
            return;
        }
        investigation.observe(call, outcome);
        recordResearchToolStatus(call, outcome);

        // 1. 解析目标路径、后台命令元数据与调用前后源码版本
        CommandTaskManager.Task command = commandMetadata(call, outcome.result());
        String path = resolveObservedTarget(call, command);
        workspace.addChangedPaths(outcome.changedPaths());
        String startVersion = toolStartVersions.remove(call.callId());
        if (startVersion == null) {
            startVersion = workspace.sourceVersion();
        }
        String endVersion = workspace.sourceVersion();
        GoalExecutionVerifierTracker.Observation verifierObs =
            verifierTracker.observe(call, outcome, startVersion, endVersion);
        if (verifierObs.getTargetOverride() != null && path.isBlank()) {
            path = verifierObs.getTargetOverride();
        }
        if (verifierObs.getStartVersion() != null) {
            startVersion = verifierObs.getStartVersion();
        }
        CommandLaunchInfo launchInfo = resolveCommandStatusInfo(call, outcome, command, path, startVersion, endVersion);
        path = launchInfo.path;
        startVersion = launchInfo.startVersion;
        endVersion = launchInfo.endVersion;
        boolean knownCommandLaunch = launchInfo.knownLaunch;
        Optional<TaskControlService.Evidence> launchedCommand = launchInfo.launchedCommand;

        TaskControlService.TaskContract task = store.task();
        if (task == null) return;
        TaskControlService.TaskContract startedFor = toolStartRequirements.remove(call.callId());
        boolean currentRequirements = knownCommandLaunch && (startedFor == null || sameRequirements(startedFor, task));
        if (verifierObs.isVerified() && currentRequirements && Objects.equals(startVersion, endVersion)) {
            verifierTracker.markVerified(endVersion);
        }

        // 2. 组装主工具证据、浏览器观测子证据与各条验证 check 证据
        String actualCommand = command == null
            ? Objects.toString(call.args() == null ? null : call.args().get("command"), "").strip() : command.command();
        String operation = resolveOperationKey(call, path, actualCommand, launchedCommand);
        ArrayList<TaskControlService.Evidence> appended = new ArrayList<>();
        String[] normalized = normalizePrimaryResult(call, path, Objects.toString(outcome.result(), ""),
            currentRequirements ? outcome.status().name() : EvidenceStatus.STALE.name());
        appended.add(new TaskControlService.Evidence(UUID.randomUUID().toString(), call.name(), path,
            ToolNames.RECORD_RESEARCH.equals(call.name()) ? normalized[0]
                : GoalEvidence.clipStoredResult(call.name(), normalized[0], 3_000),
            endVersion, null, normalized[1], startVersion, endVersion, System.currentTimeMillis(), operation));
        if (captured != null && ToolNames.BROWSER_AGENT.equals(call.name()) && currentRequirements
            && outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS && startVersion.equals(endVersion)) {
            appended.addAll(GoalEvidence.browserObservations(store.session(), appended.getFirst(), captured));
        }
        appended.addAll(buildCheckEvidenceEntries(call, outcome, path, actualCommand, operation, startVersion,
            endVersion, currentRequirements));

        // 3. 落盘证据并更新防撤销追踪与全绿检查点
        List<TaskControlService.Evidence> deltaEntries = List.copyOf(appended);
        store.commitExecution(current -> {
            ArrayList<TaskControlService.Evidence> merged = new ArrayList<>(current.evidence());
            merged.addAll(deltaEntries);
            return store.stamp(current.withPhase(ExecutionPhase.EXECUTING.name(), current.gap())
                .withEvidence(GoalEvidence.trimEvidence(merged)));
        });
        if (currentRequirements) {
            revertGuard.track(store.session(), call, outcome, path, actualCommand, startVersion, endVersion,
                deltaEntries, skipRevertTrackingSupplier.getAsBoolean());
        }
        if (currentRequirements && store.goalActive()) {
            maybeRecordGreenCheckpoint(store.state());
        }
    }

    private static List<TaskControlService.Evidence> buildCheckEvidenceEntries(ToolCall call,
        ToolExecutor.Outcome outcome, String path, String actualCommand, String operation, String startVersion,
        String endVersion, boolean currentRequirements) {
        List<TaskControlService.Evidence> entries = new ArrayList<>();
        boolean nestedSandboxBlocked = ToolResults.isNestedSandboxFailure(outcome.result());
        String verifySummary = GoalEvidence.verificationSummaryLine(outcome.result());
        for (int index = 0; index < outcome.checks().size(); index++) {
            String check = outcome.checks().get(index);
            EvidenceStatus status = !currentRequirements ? EvidenceStatus.STALE
                : outcome.status() == ToolExecutor.OutcomeStatus.RUNNING ? EvidenceStatus.RUNNING
                    : CHECK_EXIT_ZERO.matcher(check).matches() ? EvidenceStatus.SUCCESS
                        : EvidenceStatus.PERMANENT_FAILURE;
            String checkResult = ToolNames.COMMAND_STATUS.equals(call.name())
                ? "任务ID: " + Objects.toString(call.args().get("taskId"), "") + "\n" + check : check;
            if (!verifySummary.isEmpty() && status != EvidenceStatus.RUNNING) {
                checkResult = checkResult + "\n" + verifySummary;
            }
            if (nestedSandboxBlocked && status == EvidenceStatus.PERMANENT_FAILURE) {
                checkResult = ToolResults.NESTED_SANDBOX_HINT_PREFIX + "\n" + checkResult;
            }
            if (status == EvidenceStatus.PERMANENT_FAILURE
                && VerificationCheck.isBroadEnvOnlySuiteFailure(check, outcome.result())) {
                checkResult = GoalExecutionEvidenceGate.ENV_ONLY_SUITE_MARKER + "\n" + checkResult;
            }
            if (status == EvidenceStatus.SUCCESS
                && GoalE2eEvidence.isBackendIntegrationOutput(actualCommand, check, outcome.result())) {
                checkResult = GoalE2eEvidence.BACKEND_INTEGRATION_MARKER + "\n" + checkResult;
            }
            entries.add(new TaskControlService.Evidence(UUID.randomUUID().toString(), call.name(), path, checkResult,
                endVersion, check, status.name(), startVersion, endVersion, System.currentTimeMillis(),
                operation + ":check:" + index));
        }
        if (!ToolNames.RUN_COMMAND.equals(call.name()) || outcome.status() != ToolExecutor.OutcomeStatus.RUNNING
            || !VerificationCheck.classifyCommand(actualCommand).qualifies()) {
            return entries;
        }
        entries.add(new TaskControlService.Evidence(UUID.randomUUID().toString(), call.name(), path, outcome.result(),
            startVersion, actualCommand,
            (currentRequirements ? EvidenceStatus.RUNNING : EvidenceStatus.STALE).name(), startVersion, startVersion,
            System.currentTimeMillis(), operation + ":pending-check"));
        return entries;
    }

    private static class CommandLaunchInfo {

        final String path;
        final String startVersion;
        final String endVersion;
        final boolean knownLaunch;
        final Optional<TaskControlService.Evidence> launchedCommand;

        CommandLaunchInfo(String path, String startVersion, String endVersion, boolean knownLaunch,
            Optional<TaskControlService.Evidence> launchedCommand) {
            this.path = path;
            this.startVersion = startVersion;
            this.endVersion = endVersion;
            this.knownLaunch = knownLaunch;
            this.launchedCommand = launchedCommand;
        }
    }

    private CommandLaunchInfo resolveCommandStatusInfo(ToolCall call, ToolExecutor.Outcome outcome,
        CommandTaskManager.Task command, String path, String startVersion, String endVersion) {
        if (!ToolNames.COMMAND_STATUS.equals(call.name())) {
            return new CommandLaunchInfo(path, startVersion, endVersion, true, Optional.empty());
        }
        String taskId = Objects.toString(call.args() == null ? null : call.args().get("taskId"), "");
        Optional<TaskControlService.Evidence> launchedCommand = findLaunchedCommand(taskId);
        String launched = launchedCommand.filter(e -> !EvidenceStatus.STALE.is(e.status()))
            .map(TaskControlService.Evidence::startVersion).orElse("");
        String resolvedPath = command == null ? launchedCommand.map(TaskControlService.Evidence::target).orElse("")
            : workspace.commandWorkdir(command.workdir());
        if (launched.isBlank()) {
            return new CommandLaunchInfo(resolvedPath, startVersion, endVersion, false, launchedCommand);
        }
        String resolvedEnd = outcome.changedPaths().isEmpty() ? launched : endVersion;
        return new CommandLaunchInfo(resolvedPath, launched, resolvedEnd, true, launchedCommand);
    }

    private String[] normalizePrimaryResult(ToolCall call, String path, String result, String status) {
        if (!ToolNames.BROWSER.equals(call.name()) || !"inspect".equals(path)
            || !Boolean.TRUE.equals(call.args().get("layout")) || !EvidenceStatus.SUCCESS.is(status)) {
            return new String[] {result, status};
        }
        if (GoalEvidence.passedLayoutInspection(mapper, result)) {
            return new String[] {"DOM 和运行时检查通过，未做视觉核验\n" + result, status};
        }
        return new String[] {"浏览器布局检查未通过或未完成，请重新观察页面。\n" + result, EvidenceStatus.PERMANENT_FAILURE.name()};
    }

    private void maybeRecordGreenCheckpoint(TaskControlService.Execution state) {
        String version = workspace.sourceVersion();
        Map<String, TaskControlService.Evidence> latest = GoalExecutionEvidenceGate.latestCurrentChecks(state, version);
        if (!GoalExecutionEvidenceGate.isAllGreenChecks(latest, false)
            || GoalExecutionEvidenceGate.hasUnrecoveredBrowserFailureAtVersion(mapper, state, version)) {
            return;
        }
        List<String> passedChecks = latest.values().stream().filter(GoalEvidence::isQualifyingVerification)
            .map(e -> Objects.toString(e.check(), "").strip()).filter(s -> !s.isBlank()).distinct().sorted().toList();
        if (!passedChecks.isEmpty()) {
            greenCheckpointsSupplier.get().recordGreen(version, passedChecks);
        }
    }

    private void recordResearchToolStatus(ToolCall call, ToolExecutor.Outcome outcome) {
        if (!RESEARCH_TOOLS.contains(call.name())) {
            return;
        }
        if (outcome.status() == ToolExecutor.OutcomeStatus.SUCCESS) {
            consecutiveResearchFailures = 0;
        } else if (Set.of(ToolExecutor.OutcomeStatus.EMPTY, ToolExecutor.OutcomeStatus.TRANSIENT_FAILURE,
            ToolExecutor.OutcomeStatus.PERMANENT_FAILURE).contains(outcome.status())) {
            consecutiveResearchFailures++;
            researchRouteUnavailable = consecutiveResearchFailures >= MAX_CONSECUTIVE_RESEARCH_FAILURES;
        }
    }

    private String resolveObservedTarget(ToolCall call, CommandTaskManager.Task command) {
        String path = Objects.toString(
            call.args() == null ? null : call.args().get(ToolNames.WEB_FETCH.equals(call.name()) ? "url" : "path"), "")
            .strip();
        if (ToolNames.BROWSER.equals(call.name()) && call.args() != null) {
            path = Objects.toString(call.args().get("action"), "").strip();
        }
        if (ToolNames.RUN_COMMAND.equals(call.name())) {
            path = workspace.commandWorkdir(command == null
                ? Objects.toString(call.args() == null ? null : call.args().get("workdir"), "") : command.workdir());
        }
        return path;
    }

    private String resolveOperationKey(ToolCall call, String path, String actualCommand,
        Optional<TaskControlService.Evidence> launchedCommand) {
        String operation = operationKey(call);
        if (!COMMAND_TOOLS.contains(call.name())) return operation;
        if (!actualCommand.isBlank()) return "command:" + GoalEvidence.hash(path + "\n" + actualCommand);
        if (!ToolNames.COMMAND_STATUS.equals(call.name())) return operation;
        String launchedOperation = launchedCommand.map(TaskControlService.Evidence::operationKey)
            .filter(key -> key.startsWith("command:")).orElse("");
        return launchedOperation.isBlank() ? operation : launchedOperation;
    }

    private Optional<TaskControlService.Evidence> findLaunchedCommand(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        return store.state().evidence().stream()
            .filter(e -> ToolNames.RUN_COMMAND.equals(e.tool()) && taskId.equals(GoalEvidence.taskId(e))).findFirst();
    }

    private CommandTaskManager.Task commandMetadata(ToolCall call, String result) {
        if (!COMMAND_TOOLS.contains(call.name())) {
            return null;
        }
        String taskId = ToolNames.COMMAND_STATUS.equals(call.name()) ? Objects.toString(call.args().get("taskId"), "")
            : GoalEvidence.taskId(result);
        if (taskId.isBlank()) {
            return null;
        }
        try {
            return commandLookup.apply(taskId);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
