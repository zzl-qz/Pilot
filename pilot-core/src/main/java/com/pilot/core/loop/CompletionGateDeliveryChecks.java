package com.pilot.core.loop;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.pilot.core.flow.GoalIntent;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.quality.IndependentCodeReviewer;
import com.pilot.core.quality.RefactorEvidenceGate;
import com.pilot.core.quality.TextChange;
import com.pilot.core.util.Texts;

import lombok.extern.slf4j.Slf4j;

/**
 * 收尾门交付完整性与质量检查：负责计划补勾、未动手/口头承诺继续/自我标阻塞拦截、
 * 临时文件清理、Cargo Workspace 覆盖、断言防弱化、多诉求 Diff 核对、证据门与独立/自审提醒。
 */
@Slf4j
class CompletionGateDeliveryChecks {

    private static final int MAX_PLAN_PROMPTS = 2;
    private static final int MAX_ASSERTION_GUARD_PROMPTS = 1;
    private static final int MAX_REVIEW_PROMPTS = 1;
    private static final int MAX_ACTION_PROMPTS = 1;
    private static final int MAX_EVIDENCE_PROMPTS = 1;
    private static final int MAX_SCRATCH_PROMPTS = 1;
    private static final int MAX_DEFERRED_PROMPTS = 2;
    private static final int MAX_SELF_BLOCK_PROMPTS = 1;
    private static final int MAX_UNSTARTED_DELIVERY_PROMPTS = 1;
    private static final int MAX_CARGO_WORKSPACE_PROMPTS = 1;
    private static final int MAX_REQUIREMENT_RECONCILE_PROMPTS = 1;
    private static final String CARGO_WORKSPACE_NUDGE_PROMPT =
        "检测到当前为 Cargo Workspace 且修改了成员 crate 代码，但目前仅运行了局部 -p crate 测试，尚未覆盖根目录 tests/ 与跨 crate 集成回归。"
            + "请运行 cargo test --workspace（或对应集成测试目标）确认全仓测试通过后再交付。";

    private final CompletionGateState state;
    private final String goal;
    private final boolean selfReviewEnabled;
    private final RefactorEvidenceGate evidenceGate;
    private final DeliveryDiffGuard diffGuard = new DeliveryDiffGuard();

    private int planPrompts;
    private int assertionGuardPrompts;
    private int reviewPrompts;
    private int actionPrompts;
    private int evidencePrompts;
    private int scratchPrompts;
    private int deferredPrompts;
    private int selfBlockPrompts;
    private int unstartedDeliveryPrompts;
    private int cargoWorkspacePrompts;
    private int requirementReconcilePrompts;
    private boolean independentCodeReviewed;

    CompletionGateDeliveryChecks(CompletionGateState state, String goal, boolean selfReviewEnabled) {
        this.state = state;
        this.goal = goal;
        this.selfReviewEnabled = selfReviewEnabled;
        this.evidenceGate = new RefactorEvidenceGate(goal);
    }

    CompletionGate.Nudge checkOpenPlan(CompletionGate.GateContext ctx, boolean readOnlyTask) {
        if (readOnlyTask || ctx.getReview().isIndependentReview() || ctx.getOpenSteps().isEmpty()
            || planPrompts >= MAX_PLAN_PROMPTS) {
            return null;
        }
        planPrompts++;
        return new CompletionGate.Nudge("原始用户目标：" + (goal == null ? "见持久任务上下文" : goal) + "\n计划进度："
            + ctx.getPlan().stream().filter(PlanItem::done).count() + "/" + ctx.getPlan().size() + "\n仍未完成的计划：\n"
            + CompletionGateTextRules.bullets(ctx.getOpenSteps())
            + "\n若上述步骤已实际完成且具备验证证据，请直接调用 update_plan 将对应项标记为 completed（同步计划状态，避免面板与实际进度脱节）；"
            + "若尚有可执行工作，请继续完成后再调用 update_plan 更新。不要删除或缩小要求来通过完成检查；"
            + "确实无法执行的步骤标 blocked 并写明原因，用户同意跳过的标 skipped；不要假装完成。", "计划仍有未完成项，继续执行并核对原始目标", planPrompts,
            MAX_PLAN_PROMPTS);
    }

    CompletionGate.Nudge checkNoAction(CompletionGate.GateContext ctx, boolean readOnlyTask, boolean researching) {
        // 实现类目标却零改动收尾时温和提醒一次；具备独立目标核验时交由策略核验
        if (readOnlyTask || state.isExternalBlockerObserved() || ctx.getReview().isIndependentReview() || ctx.changed()
            || researching || state.isPureRoutineVcsRun() || !GoalIntent.looksLikeAction(goal)) {
            return null;
        }
        if (actionPrompts < MAX_ACTION_PROMPTS) {
            actionPrompts++;
            String prompt =
                LoopPromptCatalog.render("completion/act", Map.of("goal", Texts.oneLine(goal, 500))).strip();
            return new CompletionGate.Nudge(prompt, "实现类目标尚无任何改动，已要求直接动手", actionPrompts, MAX_ACTION_PROMPTS);
        }
        return null;
    }

    CompletionGate.Nudge checkScratchFiles(CompletionGate.GateContext ctx) {
        if (!ctx.changed() || scratchPrompts >= MAX_SCRATCH_PROMPTS) {
            return null;
        }
        List<String> scratchFiles =
            CompletionGateWorkspaceScanner.remainingScratchFiles(goal, ctx.getChangedFiles(), ctx.getWorkspace());
        if (scratchFiles.isEmpty()) {
            return null;
        }
        scratchPrompts++;
        String prompt = "本轮改动中仍残留以下临时/备份文件：\n" + CompletionGateTextRules.bullets(scratchFiles)
            + "\n若它们仅用于中途暂存或验证，请先删除清理并确认工作区干净后再交付；若确为任务要求的产物，请说明用途。";
        return new CompletionGate.Nudge(prompt, "工作区残留本轮产生的临时文件，已要求清理", scratchPrompts, MAX_SCRATCH_PROMPTS);
    }

    /** 拦截既有测试文件中删除或明显放宽断言的改动，最多提醒一次 */
    CompletionGate.Nudge checkTestAssertionWeakening(Set<String> changedFiles, Path workspace) {
        if (state.isReadOnlySession() || assertionGuardPrompts >= MAX_ASSERTION_GUARD_PROMPTS || workspace == null
            || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }
        List<DeliveryDiffGuard.Finding> findings = diffGuard.inspectWorkspace(workspace, changedFiles);
        if (findings.isEmpty()) {
            return null;
        }
        assertionGuardPrompts++;
        String summary = findings.stream().map(DeliveryDiffGuard.Finding::describe).collect(Collectors.joining("\n"));
        String prompt = "[交付门禁：检测到测试断言被删除或放宽]\n以下既有测试文件的 git diff 存在断言净减少或宽松匹配替换：\n" + summary
            + "\n\n请立即核对 `git diff`：\n1. 确认是否误删或放宽了原有回归断言（严禁靠删除/放宽断言让测试通过）；\n"
            + "2. 若为误删或过度放宽，请恢复原断言并修复实现代码后重跑测试；\n" + "3. 若确因需求变更需要调整断言，请核对全部用户诉求均已真实落地，并在最终回复中说明原因。";
        return new CompletionGate.Nudge(prompt, "检测到既有测试断言净减少或被放宽，已要求核实", assertionGuardPrompts,
            MAX_ASSERTION_GUARD_PROMPTS);
    }

    /** Cargo Workspace 修改成员 crate 源码却仅运行局部 -p 测试时提醒补跑全仓或根集成测试（最多 1 次） */
    CompletionGate.Nudge checkCargoWorkspaceCoverage(Set<String> changedFiles, List<String> checks, Path workspace) {
        if (state.isReadOnlySession() || state.isPureRoutineVcsRun() || state.isExternalBlockerObserved()
            || cargoWorkspacePrompts >= MAX_CARGO_WORKSPACE_PROMPTS || workspace == null || changedFiles == null
            || changedFiles.isEmpty()) {
            return null;
        }
        List<String> safeChecks = checks == null ? List.of() : checks;
        if (state.isCodeDirtySincePassingCheck() || state.hasCurrentVersionFailure(safeChecks)) {
            return null;
        }
        List<String> passingTests = state.preferredPassingTests(safeChecks);
        if (!CargoWorkspaceCoverage.hasScopedMemberTestGap(workspace, changedFiles, passingTests)) {
            return null;
        }
        cargoWorkspacePrompts++;
        return new CompletionGate.Nudge(CARGO_WORKSPACE_NUDGE_PROMPT, "Cargo Workspace 修改了成员 crate 但仅运行了局部测试，要求补跑全仓或根集成测试",
            cargoWorkspacePrompts, MAX_CARGO_WORKSPACE_PROMPTS);
    }

    /** 防范无根据的“自我标 blocked 并提前退出”（最多 1 次建设性续推） */
    CompletionGate.Nudge checkUngroundedSelfBlocking(Set<String> changedFiles, List<PlanItem> plan,
        List<String> openSteps, boolean independentReview, String candidateAnswer) {
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || selfBlockPrompts >= MAX_SELF_BLOCK_PROMPTS
            || CompletionGateTextRules.isUserConfirmationPrompt(candidateAnswer)) {
            return null;
        }
        List<String> blockedSteps =
            plan == null ? List.of() : plan.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        boolean hasBlocked = !blockedSteps.isEmpty();
        boolean hasOpenWithPartialEdits = changedFiles != null && !changedFiles.isEmpty() && openSteps != null
            && !openSteps.isEmpty() && CompletionGateTextRules.looksLikeUnfinishedOrDeferred(candidateAnswer)
            && !CompletionGateTextRules.citesExternalEnvironmentBlocker(candidateAnswer);
        if (!hasBlocked && !hasOpenWithPartialEdits) {
            return null;
        }
        selfBlockPrompts++;
        unstartedDeliveryPrompts = MAX_UNSTARTED_DELIVERY_PROMPTS;
        if (hasBlocked) {
            String prompt = "当前计划中仍有标记为 blocked 的步骤：\n" + CompletionGateTextRules.bullets(blockedSteps)
                + "\n但本轮工具执行并未遇到权限拒绝、沙箱限制或外部环境阻塞。请不要将仍可通过修改代码或运行测试解决的工作提前标为 blocked 后退出；"
                + "请直接继续完成剩余实现与验证，并调用 update_plan 同步更新计划状态。若确属无法绕过的外部条件限制，请在核实并说明具体外部阻塞点后再收尾。";
            return new CompletionGate.Nudge(prompt, "未遇到外部阻塞却将计划步骤标为 blocked，继续完成剩余实现与验证", selfBlockPrompts,
                MAX_SELF_BLOCK_PROMPTS);
        }
        String prompt = "你已完成部分文件改动，但计划中仍有未完成步骤且本轮未遇到权限或外部环境阻塞：\n" + CompletionGateTextRules.bullets(openSteps)
            + "\n请不要半途停止；请直接继续完成剩余实现与验证，并调用 update_plan 同步更新计划状态。";
        return new CompletionGate.Nudge(prompt, "已有部分改动且未遇到外部阻塞，继续完成剩余计划步骤与验证", selfBlockPrompts,
            MAX_SELF_BLOCK_PROMPTS);
    }

    /** 防范有未完成计划或尚未动手时仅口头输出“我会继续”却未调用工具的半途停顿 */
    CompletionGate.Nudge checkDeferredContinuation(Set<String> changedFiles, List<String> openSteps,
        boolean independentReview, String candidateAnswer) {
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || deferredPrompts >= MAX_DEFERRED_PROMPTS
            || !CompletionGateTextRules.looksLikeDeferredContinuation(candidateAnswer)) {
            return null;
        }
        boolean hasOpenPlan = openSteps != null && !openSteps.isEmpty();
        boolean unstartedAction = (changedFiles == null || changedFiles.isEmpty()) && GoalIntent.looksLikeAction(goal);
        if (!hasOpenPlan && !unstartedAction) {
            return null;
        }
        deferredPrompts++;
        unstartedDeliveryPrompts = MAX_UNSTARTED_DELIVERY_PROMPTS;
        String pendingNote = hasOpenPlan ? "\n当前仍有未完成计划步骤：\n" + CompletionGateTextRules.bullets(openSteps) : "";
        return new CompletionGate.Nudge(
            "你刚才只输出了进度说明或后续打算，没有调用任何工具执行改动。" + pendingNote
                + "\n请不要只口头承诺「接下来继续」，请立即直接调用工具（如文件编辑工具或 run_command）落地实现并完成验证；"
                + "若确有外部阻塞无法继续，请明确说明具体阻塞原因并停止承诺继续。",
            "模型仅输出了后续打算但未调用工具，自动继续执行", deferredPrompts, MAX_DEFERRED_PROMPTS);
    }

    /** 防范“零改动 + 未完成计划 / 声明未完成状态”的未动手退出 */
    CompletionGate.Nudge checkUnstartedDelivery(Set<String> changedFiles, List<String> openSteps,
        boolean independentReview, String candidateAnswer) {
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || unstartedDeliveryPrompts >= MAX_UNSTARTED_DELIVERY_PROMPTS
            || (changedFiles != null && !changedFiles.isEmpty())
            || CompletionGateTextRules.isUserConfirmationPrompt(candidateAnswer)
            || CompletionGateTextRules.citesExternalEnvironmentBlocker(candidateAnswer)) {
            return null;
        }
        boolean hasOpenPlan =
            state.isCanEditFiles() && openSteps != null && !openSteps.isEmpty() && !GoalIntent.isResearchOnly(goal);
        boolean declaresUnfinished = CompletionGateTextRules.looksLikeUnfinishedStatus(candidateAnswer);
        if (!hasOpenPlan && !declaresUnfinished) {
            return null;
        }
        unstartedDeliveryPrompts++;
        String pendingNote = hasOpenPlan ? "\n当前仍有未完成计划步骤：\n" + CompletionGateTextRules.bullets(openSteps) : "";
        String prompt = "本轮尚未对工作区执行任何修改，且未遇到权限拒绝、沙箱限制或外部环境阻塞。" + pendingNote
            + "\n请不要停留在未完成状态直接结束：请直接调用工具落地具体修改并运行相关验证；若确实需要用户澄清或查证后确认无需修改，请给出明确问题或完整结论后再结束。";
        return new CompletionGate.Nudge(prompt, "尚未执行任何修改且存在未完成计划或未完成声明，继续落地实现与验证", unstartedDeliveryPrompts,
            MAX_UNSTARTED_DELIVERY_PROMPTS);
    }

    /** 轻量单次基于 Diff 的多诉求收尾核对（最多 1 次，非硬停） */
    CompletionGate.Nudge checkRequirementDiffReconciliation(Set<String> changedFiles, List<String> openSteps,
        Path workspace, Map<String, TextChange> qualityChanges) {
        if (!isReconciliationEligible(changedFiles, workspace)) {
            return null;
        }
        List<String> substantiveCodeFiles = CompletionGateWorkspaceScanner.substantiveCodeFiles(changedFiles);
        if (substantiveCodeFiles.isEmpty()) {
            return null;
        }
        List<String> safeOpenSteps = openSteps == null ? List.of() : openSteps;
        if (!requiresReconciliationForComplexity(substantiveCodeFiles.size(), safeOpenSteps)) {
            return null;
        }
        List<String> duplicateHints =
            CompletionGateWorkspaceScanner.detectCrossFileDuplicateBlocks(workspace, substantiveCodeFiles, qualityChanges);
        boolean hasOpenSteps = !safeOpenSteps.isEmpty();
        boolean missingDiff = !state.isDiffInspectedOnCurrentCode();
        boolean hasDuplicates = !duplicateHints.isEmpty();
        if (!hasOpenSteps && !missingDiff && !hasDuplicates
            && (state.isWideDiffInspectedOnCurrentCode() || !CompletionGateTextRules.hasExplicitMultiItemGoal(goal))) {
            return null;
        }
        requirementReconcilePrompts++;
        return buildRequirementReconcileNudge(missingDiff, safeOpenSteps, duplicateHints);
    }

    CompletionGate.Nudge checkEvidence(CompletionGate.GateContext ctx, boolean readOnlyTask, boolean needsVerify) {
        if (readOnlyTask || state.isPureRoutineVcsRun() || evidencePrompts >= MAX_EVIDENCE_PROMPTS) {
            return null;
        }
        String evidenceIssue = evidenceGate.evaluate(ctx.getWorkspace(), ctx.getChangedFiles(),
            ctx.getReview().getQualityChanges(), !needsVerify, ctx.getReview().getCandidateAnswer());
        if (evidenceIssue == null || evidenceIssue.isBlank()) {
            return null;
        }
        evidencePrompts++;
        return new CompletionGate.Nudge(evidenceIssue, "重构/性能/边界硬证据不足，已要求补齐可核验证据", evidencePrompts,
            MAX_EVIDENCE_PROMPTS);
    }

    CompletionGate.Nudge checkIndependentReview(CompletionGate.GateContext ctx, boolean needsVerify) {
        CompletionGate.ReviewScope review = ctx.getReview();
        if (review.isIndependentReview() || !ctx.changed() || review.getCodeReviewer() == null
            || independentCodeReviewed || state.isPureRoutineVcsRun()) {
            return null;
        }
        independentCodeReviewed = true;
        IndependentCodeReviewer.ReviewOutcome outcome =
            review.getCodeReviewer().reviewDetailed(goal, review.getQualityChanges());
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.REFACTOR_REQUIRED && outcome.guidance() != null
            && !outcome.guidance().isBlank()) {
            reviewPrompts = MAX_REVIEW_PROMPTS;
            requirementReconcilePrompts = MAX_REQUIREMENT_RECONCILE_PROMPTS;
            return new CompletionGate.Nudge(outcome.guidance(), "独立代码精简审查发现可安全收敛的重复逻辑或魔法值", 1, 1);
        }
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.FAILED) {
            log.warn("Independent code review failed ({}); falling back to self-review", outcome.errorDetail());
            return null;
        }
        // 仅当独立审查真实返回 PASSED 且测试已通过、计划无剩余步骤时才免去冗余自审；审查失败绝不跳过自审
        if (outcome.verdict() == IndependentCodeReviewer.Verdict.PASSED && !needsVerify
            && ctx.getOpenSteps().isEmpty()) {
            reviewPrompts = MAX_REVIEW_PROMPTS;
            requirementReconcilePrompts = MAX_REQUIREMENT_RECONCILE_PROMPTS;
        }
        return null;
    }

    CompletionGate.Nudge checkSelfReview(CompletionGate.GateContext ctx) {
        if (!selfReviewEnabled || ctx.getReview().isIndependentReview() || reviewPrompts >= MAX_REVIEW_PROMPTS
            || state.isPureRoutineVcsRun()) {
            return null;
        }
        reviewPrompts++;
        String goalText = goal == null ? "（续跑，无原始输入）" : Texts.oneLine(goal, 500);
        String prompt;
        if (ctx.changed()) {
            int done = (int)ctx.getPlan().stream().filter(PlanItem::done).count();
            prompt = LoopPromptCatalog.render("completion/review",
                Map.of("goal", goalText, "toolCalls", String.valueOf(state.getToolCalls()), "changedFiles",
                    CompletionGateTextRules.bullets(ctx.getChangedFiles()), "planProgress",
                    ctx.getPlan().isEmpty() ? "（本轮没有维护计划）" : done + "/" + ctx.getPlan().size() + " 已完成", "openSteps",
                    ctx.getOpenSteps().isEmpty() ? "（无）" : CompletionGateTextRules.bullets(ctx.getOpenSteps()),
                    "checks", ctx.getChecks().isEmpty() ? "（未执行验证）" : CompletionGateTextRules.bullets(ctx.getChecks()),
                    "constraints", ""));
        } else {
            Set<String> inspected = state.getInspected();
            prompt = LoopPromptCatalog.render("completion/review-readonly",
                Map.of("goal", goalText, "toolCalls", String.valueOf(state.getToolCalls()), "inspected",
                    inspected.isEmpty() ? "（未记录具体路径）" : CompletionGateTextRules.bullets(inspected)));
        }
        return new CompletionGate.Nudge(prompt.strip(), "收尾前自审：核对目标与结论是否真的覆盖完整", reviewPrompts, MAX_REVIEW_PROMPTS);
    }

    private boolean isReconciliationEligible(Set<String> changedFiles, Path workspace) {
        return state.isEditedCodeDirectly() && state.isCanInspectDiff()
            && CompletionGateWorkspaceScanner.isGitWorkspace(workspace) && !state.isReadOnlySession()
            && !state.isPureRoutineVcsRun() && !state.isExternalBlockerObserved()
            && requirementReconcilePrompts < MAX_REQUIREMENT_RECONCILE_PROMPTS && changedFiles != null
            && !changedFiles.isEmpty();
    }

    private boolean requiresReconciliationForComplexity(int substantiveCodeCount, List<String> openSteps) {
        boolean hasUnnudgedOpenSteps = !openSteps.isEmpty() && planPrompts == 0;
        return substantiveCodeCount >= 2 || CompletionGateTextRules.hasMultiRequirementGoal(goal)
            || hasUnnudgedOpenSteps;
    }

    private CompletionGate.Nudge buildRequirementReconcileNudge(boolean missingDiff, List<String> openSteps,
        List<String> duplicateHints) {
        boolean hasOpenSteps = !openSteps.isEmpty();
        String goalText = goal == null || goal.isBlank() ? "（见持久任务上下文）"
            : CompletionGateTextRules.capText(goal.strip(), CompletionGateTextRules.RECONCILE_GOAL_MAX_CHARS);
        String dupSection = duplicateHints.isEmpty() ? ""
            : "\n\n[跨文件重复逻辑块提示]\n以下 ≥3 个修改文件新增了相同的 ≥8 行逻辑块，建议先抽取单一共享 helper/工具函数再逐处调用：\n"
                + CompletionGateTextRules.bullets(duplicateHints);
        if (!missingDiff && !hasOpenSteps) {
            if (!duplicateHints.isEmpty()
                && (state.isWideDiffInspectedOnCurrentCode() || !CompletionGateTextRules.hasExplicitMultiItemGoal(goal))) {
                String prompt = "[交付前跨文件重复逻辑收敛建议]" + dupSection
                    + "\n\n请评估并将上述重复逻辑抽取为单一公共 helper 后逐处接入，重跑对应验证后再交付；若各处确需独立演进而保留，请在最终回复中简述理由。";
                return new CompletionGate.Nudge(prompt, "检测到 ≥3 个文件新增相同重复逻辑块，建议先抽公共 helper 再交付",
                    requirementReconcilePrompts, MAX_REQUIREMENT_RECONCILE_PROMPTS);
            }
            String prompt = "[交付前多诉求全量上下文核对]\n当前任务包含多条显式需求；默认的窄上下文 3 行 diff 与粗粒度计划很容易漏掉补丁块外紧邻的遗留分支、重复调用或同级控件。\n"
                + "\n原始用户目标：\n" + goalText + dupSection + "\n\n请执行以下一次性全量核对后再交付：\n"
                + "1. 重新逐条阅读原始用户目标中的每一条编号/独立子诉求，1-to-1 对照实现，确认没有遗漏或仅部分落地的条目；\n"
                + "2. 不要只依赖默认 3 行 diff：请使用 `git diff -U15` 或 `read_file` 查看每个被修改函数/模块周围的宽上下文，核查改动块之外是否存在未更新的遗留分支、重复调用或遗漏的同级控件；\n"
                + "3. 逐条核对精确行为语义（如隐藏与禁用的区别、成功/重试后的状态或 pending 重置、终态与非终态分支处理、边界/空值/重复输入）并确认测试已覆盖；\n"
                + "4. 若发现任何缺失或部分实现，请就地补齐并重新验证后再交付；若对照完整上下文确认全部条款均已准确实现，请直接简洁交付。";
            return new CompletionGate.Nudge(prompt, "复杂多诉求任务在交付前执行一次性宽上下文逐条核对", requirementReconcilePrompts,
                MAX_REQUIREMENT_RECONCILE_PROMPTS);
        }
        StringBuilder missing = new StringBuilder();
        if (missingDiff) {
            missing.append("- 最后一次改码后尚未查看 git_diff\n");
        }
        if (hasOpenSteps) {
            missing.append("- 计划中仍有未完成步骤：\n").append(CompletionGateTextRules.bullets(openSteps)).append('\n');
        }
        String prompt = "[交付前需求与 Diff 逐项核对]\n待补齐项：\n" + missing + "\n原始用户目标：\n" + goalText + dupSection
            + "\n\n请执行以下一次性核对后再交付：\n" + "1. 调用 `git_diff`（或 `run_command` 运行 `git diff -U15`）查看最新全部代码改动及周围宽上下文；\n"
            + "2. 对照原始目标逐条 1-to-1 核对每项需求、精确枚举/常量/字段名，以及是否遗漏紧邻旧分支、同级控件或破坏非终态/边界分支；\n"
            + "3. 如有遗漏、重复逻辑或偏差，就地补齐/抽取公共 helper 并重跑相关验证；确认全部覆盖后调用 `update_plan` 将已完成步骤标为 `completed` 再交付。";
        String reason = missingDiff && hasOpenSteps ? "最后一次改码后尚未查看 git_diff 且计划仍有未完成步骤，要求逐项核对"
            : missingDiff ? "最后一次改码后尚未查看 git_diff，要求对照原始目标逐项核对" : "计划仍有未完成步骤，要求对照 git_diff 与原始目标逐项核对";
        return new CompletionGate.Nudge(prompt, reason, requirementReconcilePrompts, MAX_REQUIREMENT_RECONCILE_PROMPTS);
    }
}
