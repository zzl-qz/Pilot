package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.classifyGitRevert;
import static com.pilot.server.agent.GoalExecutionSupport.strings;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.pilot.core.message.ToolNames;
import com.pilot.core.quality.MavenReactorCoverage;
import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.code.CodeDiagnosticsTool;
import com.pilot.core.util.Texts;
import com.pilot.core.util.WireEnum;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;

import tools.jackson.databind.ObjectMapper;

/**
 * Goal 执行证据门禁与核验评估工具：汇总检查记录、校验覆盖度与新鲜度、评估 UI/Web/API 与 Maven Reactor 缺口，
 * 并负责普通执行收尾阶段与进展指纹计算。
 */
final class GoalExecutionEvidenceGate {

    static final String ENV_ONLY_SUITE_MARKER = "[ENV_ONLY_SUITE_ERROR]"; // 宽范围环境独占故障标记
    private static final Set<String> RESEARCH_TOOLS = Set.of(ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH);
    private static final Pattern COMPLETED_STATUS = Pattern.compile("(?is).*状态:\\s*COMPLETED\\b.*");

    private GoalExecutionEvidenceGate() {
    }

    /** 普通执行收尾只归纳真实检查状态；CHECKS_PASSED 仅代表检查通过，VERIFIED 专用于 Goal 核验。 */
    static TaskControlService.Execution computeDirectFinishPhase(TaskControlService.Execution state, String version,
        boolean verifiableCodeChanged) {
        Map<String, TaskControlService.Evidence> checks = GoalEvidence.latestChecks(state.evidence());
        boolean emptyRun =
            checks.values().stream().anyMatch(e -> version.equals(e.endVersion()) && GoalEvidence.emptyTestRun(e));
        List<TaskControlService.Evidence> failedChecks =
            checks.values().stream().filter(e -> !GoalEvidence.emptyTestRun(e))
                .filter(e -> version.equals(e.endVersion())
                    && !WireEnum.in(e.status(), EvidenceStatus.STALE, EvidenceStatus.RUNNING)
                    && !GoalEvidence.isQualifyingVerification(e))
                .toList();
        // 同一批用例换开关重跑已通过时，先前失败不再代表当前结论；换测试子集的失败仍然算数
        List<TaskControlService.Evidence> recoveredFailures =
            failedChecks.stream().filter(e -> GoalEvidence.recovered(e, checks.values())).toList();
        List<TaskControlService.Evidence> currentFailures =
            failedChecks.stream().filter(e -> !recoveredFailures.contains(e)).toList();
        List<String> realFailed = extractCheckNames(currentFailures, false);
        List<String> sandboxBlocked = extractCheckNames(currentFailures, true);
        Set<String> passedCurrentScopes = checks.values().stream()
            .filter(e -> version.equals(e.endVersion()) && GoalEvidence.isQualifyingVerification(e))
            .map(GoalEvidence::verificationScope).collect(Collectors.toSet());
        boolean hasPassed = !passedCurrentScopes.isEmpty();
        boolean failed = !realFailed.isEmpty() || (!sandboxBlocked.isEmpty() && !hasPassed);
        boolean running = checks.values().stream().anyMatch(e -> EvidenceStatus.RUNNING.is(e.status()));
        boolean stale =
            checks.values().stream().filter(e -> EvidenceStatus.STALE.is(e.status()) || !version.equals(e.endVersion()))
                .anyMatch(e -> !passedCurrentScopes.contains(GoalEvidence.verificationScope(e)));
        ExecutionPhase phase = failed ? ExecutionPhase.CHECKS_FAILED
            : running || emptyRun ? ExecutionPhase.UNVERIFIED : stale ? ExecutionPhase.CHECKS_STALE
                : checks.isEmpty() ? ExecutionPhase.UNVERIFIED : ExecutionPhase.CHECKS_PASSED;
        String detail = !failed && !running && emptyRun ? "尚未运行有效用例，请检查筛选条件、跳过参数和测试入口。"
            : directVerificationDetail(phase, realFailed.isEmpty() ? sandboxBlocked : realFailed, sandboxBlocked,
                running, checks.isEmpty(), verifiableCodeChanged, recoveredFailures);
        return state.withPhase(phase.name(), detail);
    }

    /** 仅当宽范围全模块运行 0 断言/编译/Checkstyle 失败且仅因 OS 临时目录锁/UDS 环境报错时，不阻断已有当前版本定向通过。 */
    static boolean isBroadEnvOnlySuiteFailure(TaskControlService.Evidence check) {
        String cmd = Objects.toString(check.check(), "");
        String result = Objects.toString(check.result(), "");
        return result.contains(ENV_ONLY_SUITE_MARKER) || VerificationCheck.isBroadEnvOnlySuiteFailure(cmd, result);
    }

    static Map<String, TaskControlService.Evidence> latestCurrentChecks(TaskControlService.Execution state,
        String version) {
        Map<String, TaskControlService.Evidence> latest = GoalEvidence.latestChecks(state.evidence());
        latest.entrySet().removeIf(entry -> !version.equals(entry.getValue().endVersion())
            || EvidenceStatus.STALE.is(entry.getValue().status()));
        return latest;
    }

    static boolean isAllGreenChecks(Map<String, TaskControlService.Evidence> latest,
        boolean allowNestedSandboxFailure) {
        if (latest.isEmpty()) {
            return false;
        }
        boolean hasPass = false;
        for (TaskControlService.Evidence check : latest.values()) {
            if (EvidenceStatus.RUNNING.is(check.status()) || GoalEvidence.emptyTestRun(check)) return false;
            if (GoalEvidence.isQualifyingVerification(check)) {
                hasPass = true;
                continue;
            }
            if (GoalEvidence.recovered(check, latest.values())) continue;
            if (allowNestedSandboxFailure
                && (ToolResults.isNestedSandboxFailure(check.result()) || isBroadEnvOnlySuiteFailure(check))) {
                continue;
            }
            return false;
        }
        return hasPass;
    }

    static boolean passingCurrentCheck(TaskControlService.Execution state, String currentVersion) {
        return isAllGreenChecks(latestCurrentChecks(state, currentVersion), true);
    }

    static boolean hasFailingCurrentChecks(ObjectMapper mapper, TaskControlService.Execution state, String version) {
        Map<String, TaskControlService.Evidence> latest = latestCurrentChecks(state, version);
        boolean checkFailed = latest.values().stream()
            .anyMatch(e -> !EvidenceStatus.RUNNING.is(e.status()) && !GoalEvidence.isQualifyingVerification(e)
                && !GoalEvidence.recovered(e, latest.values()) && !isBroadEnvOnlySuiteFailure(e));
        return checkFailed || hasUnrecoveredBrowserFailureAtVersion(mapper, state, version);
    }

    static boolean hasUnrecoveredBrowserFailureAtVersion(ObjectMapper mapper, TaskControlService.Execution state,
        String version) {
        boolean[] flags = new boolean[2]; // [0]=unrecoveredLayout, [1]=unrecoveredRuntime
        for (TaskControlService.Evidence evidence : state.evidence()) {
            if (!ToolNames.BROWSER.equals(evidence.tool()) || !version.equals(evidence.endVersion())
                || EvidenceStatus.STALE.is(evidence.status())) {
                continue;
            }
            updateBrowserFailureFlags(mapper, evidence, flags);
        }
        return flags[0] || flags[1];
    }

    private static void updateBrowserFailureFlags(ObjectMapper mapper, TaskControlService.Evidence evidence,
        boolean[] flags) {
        String action = Objects.toString(evidence.target(), "");
        if ("inspect".equals(action)) {
            if (GoalEvidence.hasBrowserRuntimeFailure(mapper, evidence)) {
                flags[0] = true;
                flags[1] = true;
            } else if (GoalEvidence.isPassingBrowserRuntimeCheck(mapper, evidence)) {
                flags[0] = false;
                flags[1] = false;
            }
            return;
        }
        if (!"observe".equals(action)) return;
        if (GoalEvidence.hasBrowserRuntimeFailure(mapper, evidence)) flags[1] = true;
        else if (GoalEvidence.isPassingBrowserRuntimeCheck(mapper, evidence)) flags[1] = false;
    }

    static String uiWebApiVerificationGap(ObjectMapper mapper, TaskControlService.Execution state,
        Set<String> effectiveChangedPaths, String currentVersion) {
        boolean frontendTouched = GoalE2eEvidence.touchesFrontendUiCode(effectiveChangedPaths, state.evidence());
        if (hasPassingE2eOrBackendIntegration(mapper, state, currentVersion, frontendTouched)) return null;
        String gap = GoalEvidence.browserRuntimeVerificationGap(mapper, state.evidence(), currentVersion);
        if (gap != null && !frontendTouched && gap.endsWith("或通过 E2E 测试")) {
            return gap + "、后端集成测试（*IntegrationTest / *IT / mvn verify）";
        }
        return gap;
    }

    private static boolean hasPassingE2eOrBackendIntegration(ObjectMapper mapper, TaskControlService.Execution state,
        String currentVersion, boolean frontendTouched) {
        if (hasUnrecoveredBrowserFailureAtVersion(mapper, state, currentVersion)) return false;
        if (GoalEvidence.hasPassingCurrentE2eTest(state.evidence(), currentVersion)) return true;
        // 纯后端 API/Controller 改动允许通过当前版本集成测试放行；普通单测不绕过本门禁
        return !frontendTouched && GoalE2eEvidence.hasPassingCurrentIntegrationTest(state.evidence(), currentVersion);
    }

    static String mavenReactorCoverageGap(Path root, TaskControlService.Execution state,
        Set<String> effectiveChangedPaths, String currentVersion) {
        List<String> currentPassingChecks = state.evidence().stream()
            .filter(e -> currentVersion.equals(e.endVersion()) && !EvidenceStatus.STALE.is(e.status())
                && GoalEvidence.isQualifyingVerification(e) && e.check() != null && !e.check().isBlank())
            .map(TaskControlService.Evidence::check).toList();
        return MavenReactorCoverage.staleUpstreamGap(root, effectiveChangedPaths, currentPassingChecks);
    }

    static String compactReviewEvidence(ObjectMapper mapper, TaskControlService.Execution state,
        String currentVersion) {
        List<TaskControlService.Evidence> all = state.evidence().stream().filter(GoalEvidence::keepEvidence).toList();
        LinkedHashMap<String, TaskControlService.Evidence> selected = new LinkedHashMap<>();
        addRecent(selected,
            all.stream().filter(e -> GoalExecutionVerifierTracker.isCurrentVerifierEvidence(e, currentVersion))
                .toList(),
            4);
        addRecent(selected, all, 20);
        addRecent(selected,
            all.stream()
                .filter(e -> Set
                    .of(ToolNames.EDIT_FILE, ToolNames.CREATE_FILE, ToolNames.APPLY_PATCH, ToolNames.SPAWN_AGENT,
                        ToolNames.MERGE_AGENT_WORKTREE, ToolNames.RUN_E2E_SPEC, ToolNames.MANAGE_SERVICE,
                        CodeDiagnosticsTool.NAME)
                    .contains(e.tool()) || GoalEvidence.isVerificationAttempt(e))
                .toList(),
            20);
        addRecent(selected, all.stream().filter(e -> GoalEvidence.successfulEvidence(e)
            && Set.of(ToolNames.WEB_FETCH, ToolNames.READ_FILE).contains(e.tool())).toList(), 12);
        addRecent(selected,
            all.stream().filter(e -> Set.of(ToolNames.BROWSER, ToolNames.BROWSER_AGENT).contains(e.tool())).toList(),
            12);
        addRecent(selected, GoalEvidence.recentHistoricalWaits(all), 4);
        List<Map<String, Object>> rows = selected.values().stream().map(e -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.id());
            row.put("tool", e.tool());
            row.put("target", Texts.oneLine(e.target(), 160));
            row.put("status", e.status());
            row.put("result", GoalEvidence.reviewResultPreview(e));
            row.put("check", Texts.oneLine(Objects.toString(e.check(), ""), 180));
            row.put("source_version", e.endVersion());
            row.put("evidence_scope", ToolNames.WAIT_UNTIL.equals(e.tool()) ? "historical_action"
                : RESEARCH_TOOLS.contains(e.tool()) ? "external_source" : "current_workspace");
            String issue = evidenceIssue(e, currentVersion);
            row.put("eligible_for_coverage", issue == null);
            row.put("ineligible_reason", issue == null ? "" : issue);
            return row;
        }).toList();
        return mapper.writeValueAsString(rows);
    }

    static String coverageIssue(Map<String, Object> answer, TaskControlService.Execution state, String version) {
        if (!(answer.get("coverage") instanceof List<?> rows)) return "coverage 必须是条件覆盖列表";
        Map<String, TaskControlService.Evidence> evidenceById = state.evidence().stream()
            .collect(Collectors.toMap(TaskControlService.Evidence::id, e -> e, (first, last) -> last));
        Set<Integer> covered = new LinkedHashSet<>();
        for (Object item : rows) {
            String rowIssue = validateCoverageRow(item, state, evidenceById, covered, version);
            if (rowIssue != null) return rowIssue;
        }
        for (int index = 0; index < state.criteria().size(); index++) {
            if (state.criteria().get(index).requiredValue() && !covered.contains(index)) {
                return "缺少必需条件 " + index + " 的覆盖记录";
            }
        }
        return null;
    }

    private static String validateCoverageRow(Object item, TaskControlService.Execution state,
        Map<String, TaskControlService.Evidence> evidenceById, Set<Integer> covered, String version) {
        if (!(item instanceof Map<?, ?> row) || !(row.get("criterion") instanceof Number number)) {
            return "条件索引必须是整数";
        }
        int index = number.intValue();
        if (number.doubleValue() != index || index < 0 || index >= state.criteria().size()) {
            return "条件索引越界或不是整数";
        }
        if (!covered.add(index)) return "条件 " + index + " 重复提交";
        boolean satisfied = Boolean.TRUE.equals(row.get("satisfied"));
        List<String> refs = strings(row.get("evidence"));
        if (state.criteria().get(index).requiredValue() && (!satisfied || refs.isEmpty())) {
            return "必需条件 " + index + " 未满足或没有证据引用";
        }
        if (!satisfied && !refs.isEmpty()) return "未满足的条件 " + index + " 不能提交完成证据";
        for (String ref : refs) {
            String issue = evidenceIssue(evidenceById.get(ref), version);
            if (issue != null) return "条件 " + index + " 的证据 " + Texts.oneLine(ref, 80) + " 不可引用：" + issue;
        }
        if (!satisfied || !state.criteria().get(index).requiredValue()) return null;
        var observations = state.evidence().stream().filter(e -> refs.contains(e.id())).toList();
        String gap = GoalEvidence.observationGap(state.criteria().get(index).outcome(), observations);
        return gap == null ? null : "条件 " + index + " " + gap;
    }

    static boolean hasEligibleCoverageEvidence(TaskControlService.Execution state, String currentVersion) {
        return state.evidence().stream().anyMatch(e -> evidenceIssue(e, currentVersion) == null);
    }

    static String evidenceIssue(TaskControlService.Evidence evidence, String currentVersion) {
        if (evidence == null) {
            return "证据 id 不存在";
        }
        if (!GoalEvidence.successfulEvidence(evidence)) {
            return "工具未成功执行";
        }
        if (!coverageEligible(evidence)) {
            return "计划声明或非验证命令的检查记录不能作为完成证据";
        }
        return evidenceFreshForCoverage(evidence, currentVersion) ? null : "证据对应旧文件版本，需当前版本的定向核验";
    }

    /** 基于当前净工作区状态与当前版本有效证据计算进展指纹，避免“改完又撤销”重置 idleReviews。 */
    static String meaningfulProgress(ObjectMapper mapper, List<TaskControlService.Evidence> evidence,
        String currentVersion, boolean researchOnly) {
        List<String> items = new ArrayList<>();
        if (currentVersion != null && !currentVersion.isBlank()) {
            items.add("workspace|" + currentVersion);
        }
        evidence.stream().filter(GoalEvidence::keepEvidence)
            .filter(item -> isNetProgressEvidence(mapper, item, currentVersion, researchOnly))
            .map(GoalExecutionEvidenceGate::progressFingerprint).distinct().sorted().forEach(items::add);
        return GoalEvidence.hash(String.join("\n", items));
    }

    static String buildFailureSignature(TaskControlService.Execution state, String version, String gap) {
        Map<String, TaskControlService.Evidence> latest = latestCurrentChecks(state, version);
        String failedChecks = latest.values().stream()
            .filter(e -> !EvidenceStatus.RUNNING.is(e.status()) && !GoalEvidence.isQualifyingVerification(e)
                && !GoalEvidence.recovered(e, latest.values()))
            .map(e -> Objects.toString(e.check(), e.tool()).strip()).filter(s -> !s.isBlank()).distinct().sorted()
            .collect(Collectors.joining("; "));
        if (!failedChecks.isEmpty()) {
            return Texts.oneLine(failedChecks, 160);
        }
        return Texts.oneLine(gap.isBlank() ? "version:" + version : gap, 160);
    }

    static String buildFailedSummary(String gap, String nextAction, String version) {
        StringBuilder sb = new StringBuilder();
        if (!gap.isBlank()) sb.append(Texts.oneLine(gap, 140));
        if (!nextAction.isBlank()) {
            if (!sb.isEmpty()) sb.append(" | 上次尝试方向: ");
            sb.append(Texts.oneLine(nextAction, 100));
        }
        return sb.isEmpty() ? "版本 " + version + " 验证未通过" : sb.toString();
    }

    private static List<String> extractCheckNames(List<TaskControlService.Evidence> failures, boolean sandboxOnly) {
        return failures.stream().filter(e -> ToolResults.isNestedSandboxFailure(e.result()) == sandboxOnly)
            .map(e -> Objects.toString(e.check(), "").strip()).filter(s -> !s.isBlank()).toList();
    }

    private static String directVerificationDetail(ExecutionPhase phase, List<String> displayedFailures,
        List<String> sandboxBlocked, boolean running, boolean empty, boolean verifiableCodeChanged,
        List<TaskControlService.Evidence> recovered) {
        if (phase == ExecutionPhase.CHECKS_FAILED) {
            return "当前版本仍有未通过的检查（" + String.join("；", displayedFailures) + "）；执行已结束，不能声称验证通过。";
        }
        if (running) {
            return "验证命令仍在后台运行，尚未取得终态与退出码。";
        }
        if (phase == ExecutionPhase.CHECKS_STALE) {
            return "部分检查早于当前代码或用户要求，不能用旧结果证明当前版本。";
        }
        if (empty) {
            return verifiableCodeChanged ? "未记录测试、构建或静态检查证据；执行结束不等于已核验。" : "";
        }
        if (!sandboxBlocked.isEmpty()) {
            return "已记录的当前版本检查通过（另有 " + sandboxBlocked.size() + " 项因外层 OS 沙箱嵌套限制未在沙箱内通过："
                + String.join("；", sandboxBlocked) + "）；结果仅覆盖实际检查范围，不代表全部目标已独立验收。" + recoveredNote(recovered);
        }
        return "已记录的当前版本检查通过；结果仅覆盖实际检查范围，不代表全部目标已独立验收。" + recoveredNote(recovered);
    }

    private static String recoveredNote(List<TaskControlService.Evidence> recovered) {
        if (recovered.isEmpty()) {
            return "";
        }
        return " 先前 " + recovered.size() + " 项同范围失败已被之后的通过覆盖（" + String.join("；", extractCheckNames(recovered, false))
            + "）。";
    }

    private static void addRecent(LinkedHashMap<String, TaskControlService.Evidence> selected,
        List<TaskControlService.Evidence> evidence, int limit) {
        evidence.subList(Math.max(0, evidence.size() - limit), evidence.size())
            .forEach(item -> selected.putIfAbsent(item.id(), item));
    }

    private static final Set<String> NON_COVERAGE_TOOLS = Set.of(ToolNames.PROMOTE_GOAL, ToolNames.UPDATE_PLAN,
        ToolNames.CLASSIFY_REQUEST, ToolNames.REQUEST_PLAN_APPROVAL, ToolNames.RECORD_HYPOTHESIS,
        ToolNames.SWARM_BOARD);

    private static boolean coverageEligible(TaskControlService.Evidence evidence) {
        if (!GoalEvidence.successfulEvidence(evidence) || NON_COVERAGE_TOOLS.contains(evidence.tool())) return false;
        return evidence.check() == null || evidence.check().isBlank()
            || GoalEvidence.isQualifyingVerification(evidence);
    }

    private static boolean evidenceFreshForCoverage(TaskControlService.Evidence evidence, String currentVersion) {
        if (Set.of(ToolNames.WEB_SEARCH, ToolNames.WEB_FETCH, ToolNames.WAIT_UNTIL).contains(evidence.tool())) {
            return true;
        }
        return Objects.equals(currentVersion, evidence.endVersion());
    }

    private static boolean isNetProgressEvidence(ObjectMapper mapper, TaskControlService.Evidence evidence,
        String currentVersion, boolean researchOnly) {
        if (GoalEvidence.successfulEvidence(evidence)
            && (ToolNames.WEB_FETCH.equals(evidence.tool()) || ToolNames.RECORD_RESEARCH.equals(evidence.tool()))) {
            return true;
        }
        if (researchOnly && GoalEvidence.successfulEvidence(evidence) && ToolNames.READ_FILE.equals(evidence.tool())) {
            return true;
        }
        if (!Objects.equals(currentVersion, evidence.endVersion()) || EvidenceStatus.STALE.is(evidence.status())) {
            return false;
        }
        if (GoalEvidence.isQualifyingVerification(evidence)
            || GoalEvidence.isPassingBrowserRuntimeCheck(mapper, evidence)
            || GoalExecutionVerifierTracker.isCurrentVerifierEvidence(evidence, currentVersion)) {
            return true;
        }
        return ToolNames.COMMAND_STATUS.equals(evidence.tool()) && GoalEvidence.successfulEvidence(evidence)
            && COMPLETED_STATUS.matcher(evidence.result()).matches()
            && classifyGitRevert(evidence.result()) == GoalExecutionPolicy.GitRevertKind.NONE;
    }

    private static String progressFingerprint(TaskControlService.Evidence evidence) {
        if (GoalEvidence.isQualifyingVerification(evidence)) {
            return "check|" + Objects.toString(evidence.target(), "") + "|"
                + VerificationCheck.commandKey(evidence.check()) + "|" + evidence.endVersion();
        }
        if (ToolNames.COMMAND_STATUS.equals(evidence.tool())) {
            String key = Objects.toString(evidence.operationKey(), "");
            String stableKey = key.startsWith("command:") ? key : Objects.toString(evidence.target(), "");
            return "cmd|" + stableKey + "|" + evidence.status() + "|" + evidence.endVersion();
        }
        return evidence.tool() + "|" + Objects.toString(evidence.target(), "") + "|"
            + GoalEvidence.hash(evidence.result()) + "|" + evidence.endVersion();
    }
}
