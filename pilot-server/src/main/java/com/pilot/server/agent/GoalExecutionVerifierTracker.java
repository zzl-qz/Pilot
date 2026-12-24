package com.pilot.server.agent;

import static com.pilot.server.agent.GoalExecutionSupport.string;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.loop.ToolExecutor;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.server.run.EvidenceStatus;
import com.pilot.server.run.TaskControlService;

import lombok.Getter;

/**
 * 独立只读 verifier 审计追踪器：负责判断复杂改动是否需要派生新鲜上下文的只读 verifier、
 * 跟踪前后台 verifier 结算结果并拼装核验提示上下文。
 */
class GoalExecutionVerifierTracker {

    static final int VERIFIER_MIN_SUBSTANTIVE_CODE_FILES = 3; // 触发独立 verifier 的最少代码文件改动数
    static final int VERIFIER_MIN_MULTI_CLAUSE_CRITERIA = 3; // 触发独立 verifier 的最少必选条件数
    static final String VERIFIER_EVIDENCE_TARGET = "verifier:fresh"; // 新鲜上下文 verifier 证据目标标记
    static final String VERIFIER_GAP_PREFIX = "待完成独立只读 verifier 审计"; // 缺口描述前缀

    private final Set<String> verifiedSourceVersions = new LinkedHashSet<>(); // 已完成独立审计的源码版本
    private final Map<String, String> pendingBackgroundVerifiers = new LinkedHashMap<>(); // 后台在途 verifier -> 启动版本
    private boolean verifierRequested; // 本轮运行是否已派发过独立审计提醒

    @Getter
    static class Observation {

        static final Observation NONE = new Observation(false, null, null);

        private final boolean verified; // 本次观察是否构成已完成的独立审计
        private final String startVersion; // 后台 verifier 启动时的源码版本覆写（前台为 null）
        private final String targetOverride; // 证据 target 覆写值（无覆写时为 null）

        Observation(boolean verified, String startVersion, String targetOverride) {
            this.verified = verified;
            this.startVersion = startVersion;
            this.targetOverride = targetOverride;
        }
    }

    void onSteering() {
        verifierRequested = false;
        pendingBackgroundVerifiers.clear();
    }

    void markVerified(String version) {
        verifiedSourceVersions.add(version);
    }

    void markRequested() {
        verifierRequested = true;
    }

    boolean shouldRequest(TaskControlService.Execution state, String currentVersion, boolean spawnAgentAvailable,
        Set<String> codeFiles, boolean hasRemainingBudget, boolean checksPass, String reactorGap) {
        if (verifierRequested || state.gap().startsWith(VERIFIER_GAP_PREFIX)) {
            return false;
        }
        if (!requiresIndependentVerifier(state, spawnAgentAvailable, codeFiles) || !hasRemainingBudget) {
            return false;
        }
        if (!checksPass || reactorGap != null) {
            return false;
        }
        return !hasVerifierForVersion(state, currentVersion);
    }

    String buildNextAction(Set<String> codeFiles) {
        String files = codeFiles.stream().sorted().limit(12).collect(Collectors.joining(", "));
        return "调用 spawn_agent(agent=\"verifier\", mode=\"read\", fork_turns=\"none\", task=\"独立只读审计当前改动[" + files
            + "]（先做只读代码与覆盖度审计，再按需补测，不要一上来重复重跑当前版本刚通过的慢测试脚本）：" + "1) 逐条 1-to-1 对照用户原始需求核查已改文件与 diff 证据；"
            + "2) 全仓搜索排查是否存在未触碰的同级兄弟入口文件（同类表单/抽屉/弹窗/页面/控制器/路由/脚本）；" + "3) 逐行审查新增与改动逻辑的边界条件、状态回滚与 props/key 匹配；"
            + "4) 仅当当前版本尚缺对应验证或需复现可疑 Bug 时再跑定向测试，汇报通过项与任何遗漏缺口\")";
    }

    Observation observe(ToolCall call, ToolExecutor.Outcome outcome, String startVersion, String endVersion) {
        if (call == null || outcome == null) {
            return Observation.NONE;
        }
        if (ToolNames.SPAWN_AGENT.equals(call.name())) {
            return observeSpawnVerifier(call, outcome, startVersion);
        }
        if (ToolNames.WAIT_AGENTS.equals(call.name())) {
            return observeWaitVerifier(outcome, endVersion);
        }
        return Observation.NONE;
    }

    static boolean isCurrentVerifierEvidence(TaskControlService.Evidence evidence, String currentVersion) {
        boolean verifierTool = evidence != null
            && (ToolNames.SPAWN_AGENT.equals(evidence.tool()) || ToolNames.WAIT_AGENTS.equals(evidence.tool()));
        return verifierTool && VERIFIER_EVIDENCE_TARGET.equals(evidence.target())
            && GoalEvidence.successfulEvidence(evidence) && !EvidenceStatus.STALE.is(evidence.status())
            && Objects.equals(currentVersion, evidence.endVersion())
            && Objects.equals(evidence.startVersion(), evidence.endVersion());
    }

    static String auditContext(TaskControlService.Execution state, String currentVersion) {
        List<String> ids = state.evidence().stream().filter(e -> isCurrentVerifierEvidence(e, currentVersion))
            .map(TaskControlService.Evidence::id).toList();
        if (ids.isEmpty()) {
            return "";
        }
        return "\n\n当前版本独立只读 verifier 审计证据 id：" + String.join("、", ids) + "（请将其中关于需求逐条覆盖、同级兄弟入口与实测结果的结论纳入最终判断）。";
    }

    private boolean requiresIndependentVerifier(TaskControlService.Execution state, boolean spawnAgentAvailable,
        Set<String> codeFiles) {
        if (!spawnAgentAvailable || codeFiles.isEmpty()) {
            return false;
        }
        if (codeFiles.size() >= VERIFIER_MIN_SUBSTANTIVE_CODE_FILES) {
            return true;
        }
        long requiredCriteria = state.criteria().stream().filter(TaskControlService.Criterion::requiredValue).count();
        return requiredCriteria >= VERIFIER_MIN_MULTI_CLAUSE_CRITERIA;
    }

    private boolean hasVerifierForVersion(TaskControlService.Execution state, String currentVersion) {
        if (state.evidence().stream().anyMatch(e -> isCurrentVerifierEvidence(e, currentVersion))) {
            return true;
        }
        return !state.evidence().isEmpty() && verifiedSourceVersions.contains(currentVersion);
    }

    private Observation observeSpawnVerifier(ToolCall call, ToolExecutor.Outcome outcome, String startVersion) {
        if (outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS || !isIndependentVerifierRequest(call)) {
            return new Observation(false, null, spawnAgentTarget(call));
        }
        if (!isBackgroundSubagentLaunch(call, outcome)) return new Observation(true, null, VERIFIER_EVIDENCE_TARGET);
        String agentId = parseLaunchedAgentId(outcome.result());
        if (!agentId.isBlank()) pendingBackgroundVerifiers.put(agentId, startVersion);
        return new Observation(false, null, spawnAgentTarget(call));
    }

    private Observation observeWaitVerifier(ToolExecutor.Outcome outcome, String endVersion) {
        if (outcome.status() != ToolExecutor.OutcomeStatus.SUCCESS || pendingBackgroundVerifiers.isEmpty()) {
            return Observation.NONE;
        }
        String text = Objects.toString(outcome.result(), "");
        String matchedVersion = null;
        List<String> settled = new ArrayList<>();
        for (Map.Entry<String, String> entry : pendingBackgroundVerifiers.entrySet()) {
            String heading = "### " + entry.getKey() + "（";
            if (!text.contains(heading) || text.contains(heading + "仍在运行）")) {
                continue;
            }
            settled.add(entry.getKey());
            if (text.contains(heading + "done）")
                && (matchedVersion == null || Objects.equals(endVersion, entry.getValue()))) {
                matchedVersion = entry.getValue();
            }
        }
        settled.forEach(pendingBackgroundVerifiers::remove);
        return matchedVersion == null ? Observation.NONE
            : new Observation(true, matchedVersion, VERIFIER_EVIDENCE_TARGET);
    }

    private static boolean isBackgroundSubagentLaunch(ToolCall call, ToolExecutor.Outcome outcome) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        if (Boolean.TRUE.equals(args.get("background")) || "true".equalsIgnoreCase(string(args, "background"))) {
            return true;
        }
        String result = Objects.toString(outcome.result(), "").stripLeading();
        return result.startsWith("子代理已在后台启动");
    }

    private static String parseLaunchedAgentId(String result) {
        if (result == null || result.isBlank()) {
            return "";
        }
        for (String line : result.lines().toList()) {
            String trimmed = line.strip();
            if (trimmed.startsWith("agent_id:")) {
                return trimmed.substring("agent_id:".length()).strip();
            }
        }
        return "";
    }

    private static boolean isIndependentVerifierRequest(ToolCall call) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        String mode = string(args, "mode").toLowerCase(Locale.ROOT);
        if ("write".equals(mode) || "all".equalsIgnoreCase(string(args, "fork_turns"))) {
            return false;
        }
        String agent = string(args, "agent").toLowerCase(Locale.ROOT);
        if ("verifier".equals(agent)) {
            return true;
        }
        if (!"read".equals(mode)) {
            return false;
        }
        if ("reviewer".equals(agent)) {
            return true;
        }
        String task = string(args, "task");
        return agent.isEmpty() && (task.isEmpty() || containsVerificationIntent(task));
    }

    private static boolean containsVerificationIntent(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("verif") || lower.contains("audit") || lower.contains("review") || lower.contains("check")
            || text.contains("核验") || text.contains("审计") || text.contains("验收") || text.contains("复核")
            || text.contains("检查") || text.contains("兄弟");
    }

    private static String spawnAgentTarget(ToolCall call) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        String agent = string(args, "agent");
        return agent.isBlank() ? string(args, "mode") : agent;
    }
}
