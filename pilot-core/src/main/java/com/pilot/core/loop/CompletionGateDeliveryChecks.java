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

    private static final int MAX_PLAN_PROMPTS = 2; // 未完成计划最多催 2 次
    private static final int MAX_ASSERTION_GUARD_PROMPTS = 1; // 删/放宽断言最多提醒 1 次
    private static final int MAX_REVIEW_PROMPTS = 1; // 收尾自审最多触发 1 次
    private static final int MAX_ACTION_PROMPTS = 1; // 实现目标零改动最多催 1 次
    private static final int MAX_EVIDENCE_PROMPTS = 1; // 重构/性能证据不足最多催 1 次
    private static final int MAX_SCRATCH_PROMPTS = 1; // 临时文件残留最多催 1 次
    private static final int MAX_DEFERRED_PROMPTS = 2; // “我会继续”空口头承诺最多推 2 次
    private static final int MAX_SELF_BLOCK_PROMPTS = 1; // 无根据自我标 blocked 最多推 1 次
    private static final int MAX_UNSTARTED_DELIVERY_PROMPTS = 1; // 零改动未动手退出最多推 1 次
    private static final int MAX_CARGO_WORKSPACE_PROMPTS = 1; // Cargo 局部测试漏全仓最多催 1 次
    private static final int MAX_REQUIREMENT_RECONCILE_PROMPTS = 1; // 多诉求宽上下文 Diff 核对最多催 1 次
    private static final String CARGO_WORKSPACE_NUDGE_PROMPT =
        "检测到当前为 Cargo Workspace 且修改了成员 crate 代码，但目前仅运行了局部 -p crate 测试，尚未覆盖根目录 tests/ 与跨 crate 集成回归。"
            + "请运行 cargo test --workspace（或对应集成测试目标）确认全仓测试通过后再交付。";

    private final CompletionGateState state; // 共享的收尾门运行态账本
    private final String goal; // 原始用户目标
    private final boolean selfReviewEnabled; // 是否开启收尾自审提醒
    private final RefactorEvidenceGate evidenceGate; // 重构/性能/边界硬证据校验器
    private final DeliveryDiffGuard diffGuard = new DeliveryDiffGuard(); // 既有测试断言防弱化守卫

    private int planPrompts; // 各规则已发出的催办次数（防止同一门禁反复死缠）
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
    private boolean independentCodeReviewed; // 独立代码审查本轮最多跑一次，避免重复消耗模型

    // 初始化交付检查器并绑定同目标的证据门
    CompletionGateDeliveryChecks(CompletionGateState state, String goal, boolean selfReviewEnabled) {
        this.state = state;
        this.goal = goal;
        this.selfReviewEnabled = selfReviewEnabled;
        this.evidenceGate = new RefactorEvidenceGate(goal);
    }

    /** 计划里还有未勾完的步骤时催促继续执行或同步 update_plan 状态 */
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

    /** 明显是动手实现类目标却没动过任何文件时，温和催促直接落地修改 */
    CompletionGate.Nudge checkNoAction(CompletionGate.GateContext ctx, boolean readOnlyTask, boolean researching) {
        // 实现类目标却零改动收尾时温和提醒一次；具备独立目标核验时交由策略核验
        if (readOnlyTask || state.isExternalBlockerObserved() || ctx.getReview().isIndependentReview() || ctx.changed()
            || researching || state.isPureRoutineVcsRun() || !GoalIntent.looksLikeAction(goal)) {
            return null;
        }
        if (actionPrompts >= MAX_ACTION_PROMPTS) return null;
        actionPrompts++;
        String prompt =
            LoopPromptCatalog.render("completion/act", Map.of("goal", Texts.oneLine(goal, 500))).strip();
        return new CompletionGate.Nudge(prompt, "实现类目标尚无任何改动，已要求直接动手", actionPrompts, MAX_ACTION_PROMPTS);
    }

    /** 扫描本轮改过且磁盘上还留着的临时/备份文件，提醒清理干净再交付 */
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
        // 只读会话、已提醒过或拿不到工作区与改动清单时跳过
        if (state.isReadOnlySession() || assertionGuardPrompts >= MAX_ASSERTION_GUARD_PROMPTS || workspace == null
            || changedFiles == null || changedFiles.isEmpty()) {
            return null;
        }

        // 用 git diff 检查改动过的既有测试文件有没有断言净减少或宽松匹配替换
        List<DeliveryDiffGuard.Finding> findings = diffGuard.inspectWorkspace(workspace, changedFiles);
        if (findings.isEmpty()) {
            return null;
        }

        // 命中后组装一次性核查提示，防止靠删/改松断言把红灯洗绿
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
        // 只读、常规 VCS、已遇外部阻塞或已提醒过时不打扰
        if (state.isReadOnlySession() || state.isPureRoutineVcsRun() || state.isExternalBlockerObserved()
            || cargoWorkspacePrompts >= MAX_CARGO_WORKSPACE_PROMPTS || workspace == null || changedFiles == null
            || changedFiles.isEmpty()) {
            return null;
        }

        // 还没过基础测试或改码后没重测时先交给前面的验证门禁，等局部测试绿了再看有没有漏全仓
        List<String> safeChecks = checks == null ? List.of() : checks;
        if (state.isCodeDirtySincePassingCheck() || state.hasCurrentVersionFailure(safeChecks)) {
            return null;
        }

        // 结合 Cargo.toml 工作区布局和实际跑过的命令判定是否存在跨 crate 漏测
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
        // 真遇到外部阻塞，或模型是在向用户发确认提问，都放行不要硬推
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || selfBlockPrompts >= MAX_SELF_BLOCK_PROMPTS
            || CompletionGateTextRules.isUserConfirmationPrompt(candidateAnswer)) {
            return null;
        }

        // 识别两类半途撂挑子：把计划标 blocked 了，或改了一半代码就嘴上喊“未完成/待继续”
        List<String> blockedSteps =
            plan == null ? List.of() : plan.stream().filter(PlanItem::blocked).map(PlanItem::step).toList();
        boolean hasBlocked = !blockedSteps.isEmpty();
        boolean hasOpenWithPartialEdits = changedFiles != null && !changedFiles.isEmpty() && openSteps != null
            && !openSteps.isEmpty() && CompletionGateTextRules.looksLikeUnfinishedOrDeferred(candidateAnswer)
            && !CompletionGateTextRules.citesExternalEnvironmentBlocker(candidateAnswer);
        if (!hasBlocked && !hasOpenWithPartialEdits) {
            return null;
        }

        // 顺手把 unstartedDeliveryPrompts 置满，避免后面那条规则再重复催一次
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
        // 只有候选回复像“接下来我将继续……”这种只说不做的话术才进入检查
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || deferredPrompts >= MAX_DEFERRED_PROMPTS
            || !CompletionGateTextRules.looksLikeDeferredContinuation(candidateAnswer)) {
            return null;
        }

        // 确实还有未完计划，或行动类目标至今零改动，说明模型卡在嘴上计划没调工具
        boolean hasOpenPlan = openSteps != null && !openSteps.isEmpty();
        boolean unstartedAction = (changedFiles == null || changedFiles.isEmpty()) && GoalIntent.looksLikeAction(goal);
        if (!hasOpenPlan && !unstartedAction) {
            return null;
        }

        // 推回让它立刻调工具落地，同时关掉 unstartedDeliveryPrompts 防连环催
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
        // 已经改过文件、真有外部阻塞或正在向用户确认问题时，不属于“没动手就想溜”
        if (state.isReadOnlySession() || independentReview || state.isExternalBlockerObserved()
            || unstartedDeliveryPrompts >= MAX_UNSTARTED_DELIVERY_PROMPTS
            || (changedFiles != null && !changedFiles.isEmpty())
            || CompletionGateTextRules.isUserConfirmationPrompt(candidateAnswer)
            || CompletionGateTextRules.citesExternalEnvironmentBlocker(candidateAnswer)) {
            return null;
        }

        // 可写会话里还有未完计划，或回复里自己都写了“尚未修复/无法交付”，拉回来把活干完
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
        // 1. 先过前置门槛：必须直接改过码、有能力看 git diff，且达到多文件/多诉求复杂度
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

        // 2. 顺带做零 LLM 跨文件查重，并汇总“未看 diff / 未完步骤 / 跨文件重复 / 多条款未看宽上下文”四类缺口
        List<String> duplicateHints =
            CompletionGateWorkspaceScanner.detectCrossFileDuplicateBlocks(workspace, substantiveCodeFiles, qualityChanges);
        boolean hasOpenSteps = !safeOpenSteps.isEmpty();
        boolean missingDiff = !state.isDiffInspectedOnCurrentCode();
        boolean hasDuplicates = !duplicateHints.isEmpty();
        // 如果都已经看全了（显式多条款任务还要求看过宽上下文 diff）且无重复块，直接放行
        if (!hasOpenSteps && !missingDiff && !hasDuplicates
            && (state.isWideDiffInspectedOnCurrentCode() || !CompletionGateTextRules.hasExplicitMultiItemGoal(goal))) {
            return null;
        }
        requirementReconcilePrompts++;
        return buildRequirementReconcileNudge(missingDiff, safeOpenSteps, duplicateHints);
    }

    /** 校验重构/性能/边界类目标是否附带了可核验硬证据 */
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

    /** 调用独立代码审查器检查重复逻辑与魔法值；审查通过且无剩余项时可免去后续自审 */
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

    /** 收尾前最后一道自审提醒：按有改动和纯只读调研分别渲染对应核对清单 */
    CompletionGate.Nudge checkSelfReview(CompletionGate.GateContext ctx) {
        if (!selfReviewEnabled || ctx.getReview().isIndependentReview() || reviewPrompts >= MAX_REVIEW_PROMPTS
            || state.isPureRoutineVcsRun()) {
            return null;
        }
        reviewPrompts++;
        String goalText = goal == null ? "（续跑，无原始输入）" : Texts.oneLine(goal, 500);
        String prompt;

        // 改过文件的任务核对改动清单、计划进度与验证记录；只读调研任务核对已查路径是否覆盖目标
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

    /** 判断本轮是否满足多诉求 Diff 核对的前置条件（必须直接改过源码且处于可用 Git 仓） */
    private boolean isReconciliationEligible(Set<String> changedFiles, Path workspace) {
        return state.isEditedCodeDirectly() && state.isCanInspectDiff()
            && CompletionGateWorkspaceScanner.isGitWorkspace(workspace) && !state.isReadOnlySession()
            && !state.isPureRoutineVcsRun() && !state.isExternalBlockerObserved()
            && requirementReconcilePrompts < MAX_REQUIREMENT_RECONCILE_PROMPTS && changedFiles != null
            && !changedFiles.isEmpty();
    }

    /** 避免给简单单文件小修添乱：改动 >=2 个源码文件、多诉求目标或存在未催过的剩余步骤才触发核对 */
    private boolean requiresReconciliationForComplexity(int substantiveCodeCount, List<String> openSteps) {
        boolean hasUnnudgedOpenSteps = !openSteps.isEmpty() && planPrompts == 0;
        return substantiveCodeCount >= 2 || CompletionGateTextRules.hasMultiRequirementGoal(goal)
            || hasUnnudgedOpenSteps;
    }

    /** 按缺失维度组装一次性核对提示：纯跨文件重复、宽上下文多条款核对、或补看 git_diff + 剩余步骤 */
    private CompletionGate.Nudge buildRequirementReconcileNudge(boolean missingDiff, List<String> openSteps,
        List<String> duplicateHints) {
        // 1. 先准备好截断后的原始目标与跨文件重复提示片段，三条分支都会复用
        boolean hasOpenSteps = !openSteps.isEmpty();
        String goalText = goal == null || goal.isBlank() ? "（见持久任务上下文）"
            : CompletionGateTextRules.capText(goal.strip(), CompletionGateTextRules.RECONCILE_GOAL_MAX_CHARS);
        String dupSection = duplicateHints.isEmpty() ? ""
            : "\n\n[跨文件重复逻辑块提示]\n以下 ≥3 个修改文件新增了相同的 ≥8 行逻辑块，建议先抽取单一共享 helper/工具函数再逐处调用：\n"
                + CompletionGateTextRules.bullets(duplicateHints);

        // 2. 已经看过 diff 且没有未完步骤：分“仅收敛重复逻辑”和“多诉求补看宽上下文 git diff -U15”两种提示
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

        // 3. 还缺 git_diff 或还有未完成步骤时，把两类待补齐项合并成一次提示带回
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
