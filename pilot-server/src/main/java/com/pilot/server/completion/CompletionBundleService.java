package com.pilot.server.completion;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.browser.BrowserEvidenceRecord;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.browser.BrowserEvidenceService;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.session.lookup.SessionLookup;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationReason;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.workspace.ChangeService;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 可复核完成包服务：汇总任务契约、验证证据、产物指纹、文件改动与策略结论，生成可导出凭证。
 * 文件再被改动时，{@link #verify(String)} 会立即给出 stale，而不沿用旧结论。
 */
@Slf4j
@Service
public class CompletionBundleService {

    private static final int BUNDLE_VERSION = 1; // 完成包协议版本号
    private static final int MAX_BROWSER_EVIDENCE = 40; // 单份完成包附带的浏览器证据上限

    private final SessionService sessions; // 会话查询服务
    private final TaskControlService tasks; // 任务契约读写服务
    private final ValidationLedger validations; // 校验账本（读取历史证据）
    private final ValidationStatusService validationStatus; // 产物指纹与校验状态计算服务
    private final VerificationPolicyService policies; // 可选工作区验证策略服务（为空时按未配置处理）
    private final RunSnapshotService snapshots; // 运行改动快照查询服务
    private BrowserEvidenceService browserEvidence; // 可选浏览器验证证据服务

    public CompletionBundleService(SessionService sessions, TaskControlService tasks, ValidationLedger validations,
        ValidationStatusService validationStatus, VerificationPolicyService policies, RunSnapshotService snapshots) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.tasks = Checks.isNotNull(tasks, "TaskControlService 不能为空");
        this.validations = Checks.isNotNull(validations, "ValidationLedger 不能为空");
        this.validationStatus = Checks.isNotNull(validationStatus, "ValidationStatusService 不能为空");
        this.policies = policies;
        this.snapshots = Checks.isNotNull(snapshots, "RunSnapshotService 不能为空");
    }

    @Autowired(required = false)
    public void setBrowserEvidence(BrowserEvidenceService browserEvidence) {
        this.browserEvidence = browserEvidence;
    }

    public record CompletionBundle(int version, String generatedAt, String sessionId, String taskId, String goal,
        List<String> constraints, List<TaskControlService.Acceptance> acceptance, List<String> corrections,
        String status, String mode, String phase, String gap, String workspace, ValidationSnapshot verification,
        VerificationPolicyService.PolicyReport policy, List<ValidationEvidence> evidence,
        List<ChangeService.RunFileChange> changes, int added, int removed, boolean changesTruncated,
        String changesError, List<String> nextSteps, List<BrowserEvidenceRecord> browserEvidence) {
        public CompletionBundle {
            // 早期记录可能没写版本，按第一版解读。
            version = version <= 0 ? 1 : version;
            generatedAt = Copies.text(generatedAt);
            sessionId = Copies.text(sessionId);
            taskId = Copies.text(taskId);
            goal = Copies.text(goal);
            constraints = Copies.list(constraints);
            acceptance = Copies.list(acceptance);
            corrections = Copies.list(corrections);
            status = Copies.text(status);
            mode = Copies.text(mode);
            phase = Copies.text(phase);
            gap = Copies.text(gap);
            workspace = Copies.text(workspace);
            // 文件列表和证据都留一份生成时的副本，后续变动不应改到这份凭证。
            evidence = Copies.list(evidence);
            changes = Copies.list(changes);
            changesError = Copies.text(changesError);
            nextSteps = Copies.list(nextSteps);
            browserEvidence = Copies.list(browserEvidence);
        }

        /** 兼容还没收集浏览器证据时的调用，缺少的部分按空列表处理。 */
        public CompletionBundle(int version, String generatedAt, String sessionId, String taskId, String goal,
            List<String> constraints, List<TaskControlService.Acceptance> acceptance, List<String> corrections,
            String status, String mode, String phase, String gap, String workspace, ValidationSnapshot verification,
            VerificationPolicyService.PolicyReport policy, List<ValidationEvidence> evidence,
            List<ChangeService.RunFileChange> changes, int added, int removed, boolean changesTruncated,
            String changesError, List<String> nextSteps) {
            this(version, generatedAt, sessionId, taskId, goal, constraints, acceptance, corrections, status, mode,
                phase, gap, workspace, verification, policy, evidence, changes, added, removed, changesTruncated,
                changesError, nextSteps, List.of());
        }
    }

    public record VerifyReport(String status, String code, String reason, String currentCandidateHash,
        String evidenceCandidateHash, String evidenceRunId, VerificationPolicyService.PolicyReport policy,
        String note) {
        /** 没有验证状态时按未验证处理，不能默认通过。 */
        public VerifyReport {
            status = status == null ? ValidationSnapshot.UNVERIFIED : status;
            code = Copies.text(code);
            reason = Copies.text(reason);
            currentCandidateHash = Copies.text(currentCandidateHash);
            evidenceCandidateHash = Copies.text(evidenceCandidateHash);
            evidenceRunId = Copies.text(evidenceRunId);
            note = Copies.text(note);
        }
    }

    /** 生成当前会话的完成包；不重新执行命令，只汇总服务端已有记录。 */
    public CompletionBundle build(String sessionId) {
        EvaluationContext ctx = evaluate(sessionId);
        TaskControlService.TaskContract task = ctx.getTask();
        ValidationEvidence latest = ctx.getLatest();
        // 文件差异跟着最新证据的运行 ID 走，避免把另一轮的改动算进来。
        ChangeService.RunChangeReport report = latest == null ? null : changes(latest.runId());
        List<ChangeService.RunFileChange> changes = report == null ? List.of() : report.files();
        List<String> nextSteps = nextSteps(task, ctx.getVerification(), ctx.getPolicy());
        List<BrowserEvidenceRecord> browserRecords =
            browserEvidence == null ? List.of() : browserEvidence.list(sessionId, "", MAX_BROWSER_EVIDENCE);

        // 没建任务的会话也能导出，目标和验收项留空，已有证据照常展示。
        return new CompletionBundle(BUNDLE_VERSION, Instant.now().toString(), sessionId,
            task == null ? "" : task.taskId(), task == null ? "" : task.originalGoal(),
            task == null ? List.of() : task.constraints(), task == null ? List.of() : task.acceptance(),
            task == null ? List.of() : task.corrections(), task == null ? "" : task.status(),
            executionValue(task, TaskControlService.Execution::mode),
            executionValue(task, TaskControlService.Execution::phase),
            executionValue(task, TaskControlService.Execution::gap), ctx.getWorkspace().toString(),
            ctx.getVerification(), ctx.getPolicy(), ctx.getEvidence(), changes, report == null ? 0 : report.added(),
            report == null ? 0 : report.removed(), report != null && report.truncated(),
            report == null ? "" : report.error(), nextSteps, browserRecords);
    }

    /** 只核对证据是否仍覆盖当前文件；不会自动重跑测试。 */
    public VerifyReport verify(String sessionId) {
        EvaluationContext ctx = evaluate(sessionId);
        ValidationSnapshot verification = ctx.getVerification();
        ValidationEvidence latest = ctx.getLatest();
        return new VerifyReport(verification.status(), verification.code(), verification.reason(),
            verification.candidateHash(), latest == null ? "" : latest.candidateHash(),
            latest == null ? "" : latest.runId(), ctx.getPolicy(), "仅核对现有证据与当前策略及产物指纹。重新验证需执行策略里的命令。");
    }

    /** 面向人阅读的交付凭证；内容与 JSON 同源。 */
    public String markdown(CompletionBundle bundle) {
        return CompletionBundleMarkdown.render(bundle);
    }

    // 统一加载会话、契约、最新证据并计算策略与校验结论，确保 build 与 verify 口径一致
    private EvaluationContext evaluate(String sessionId) {
        Session session = SessionLookup.require(sessions, sessionId);
        Path workspace = SessionLookup.workspaceOf(session);
        TaskControlService.TaskContract task = tasks.load(sessionId);
        List<ValidationEvidence> evidence = validations.recent(sessionId);
        ValidationEvidence latest = evidence.isEmpty() ? null : evidence.getLast();
        List<String> files = latest == null ? fallbackFiles(task) : latest.files();
        List<String> checks = latest == null ? List.of() : latest.checks();
        VerificationPolicyService.PolicyReport policy = currentPolicy(workspace, files, checks);
        ValidationSnapshot verification = currentVerification(sessionId, workspace, task, policy);
        return new EvaluationContext(workspace, task, evidence, latest, policy, verification);
    }

    /** 没有策略服务时仍能核对已有证据，策略部分标明未配置。 */
    private VerificationPolicyService.PolicyReport currentPolicy(Path workspace, List<String> files,
        List<String> checks) {
        VerificationPolicyService.PolicyReport report =
            policies == null ? null : policies.evaluate(workspace, files, checks);
        return report == null ? VerificationPolicyService.PolicyReport.notConfigured() : report;
    }

    // 旧账本记录原样保留；文件未变时，仍需叠加核对新增项目策略与任务终态
    private ValidationSnapshot currentVerification(String sessionId, Path workspace,
        TaskControlService.TaskContract task, VerificationPolicyService.PolicyReport policy) {
        ValidationSnapshot snapshot = validationStatus.snapshot(sessionId, workspace, null);
        if (!snapshot.verified()) {
            return snapshot;
        }
        // 文件和证据能对得上，还要看项目要求的检查有没有跑全。
        if (!policy.passed()) {
            String reason = policy.error().isBlank() ? "缺少策略要求的检查：" + String.join("、", policy.missing())
                : "验证策略错误：" + policy.error();
            return ValidationSnapshot.unverified(reason, ValidationReason.FAILED, snapshot.candidateHash());
        }
        // 任务本身记了验证失败时，不能只凭旧证据给出通过结论。
        if (task != null && TaskControlStatus.VERIFICATION_FAILED.is(task.status())) {
            return ValidationSnapshot.unverified("任务验证未通过", ValidationReason.FAILED, snapshot.candidateHash());
        }
        return snapshot;
    }

    /** 先列任务留下的问题，再补策略和验证还差什么。重复的提醒只留第一条。 */
    private static List<String> nextSteps(TaskControlService.TaskContract task, ValidationSnapshot verification,
        VerificationPolicyService.PolicyReport policy) {
        Set<String> steps = new LinkedHashSet<>();
        appendExecutionNextSteps(task, steps);
        appendPolicyNextSteps(policy, steps);
        if (verification.stale()) {
            steps.add("产物已变化，重新运行验证后再导出凭证。");
        } else if (!verification.verified() && !verification.reason().isBlank()) {
            steps.add("验证结论未通过：" + verification.reason());
        }
        if (task != null && !TaskControlStatus.COMPLETED.is(task.status())) {
            steps.add("任务状态为 " + task.status() + "，完成后重新生成凭证。");
        }
        return List.copyOf(new ArrayList<>(steps));
    }

    /** 交接时既要保留明确没做完的事，也要带上还没查清的疑问。 */
    private static void appendExecutionNextSteps(TaskControlService.TaskContract task, Set<String> steps) {
        if (task == null || task.execution() == null) return;
        if (task.execution().gap() != null && !task.execution().gap().isBlank()) {
            steps.add(task.execution().gap());
        }
        for (String item : task.execution().unknowns()) {
            if (item != null && !item.isBlank()) steps.add(item);
        }
    }

    /** 少跑了检查就补跑，策略文件有问题则得先修文件。 */
    private static void appendPolicyNextSteps(VerificationPolicyService.PolicyReport policy, Set<String> steps) {
        if (!policy.configured() || policy.passed()) return;
        if (!policy.missing().isEmpty()) {
            steps.add("补跑策略要求的检查：" + String.join("、", policy.missing()));
        }
        if (!policy.error().isBlank()) steps.add("修复验证策略文件：" + policy.error());
    }

    /** 找不到最近的验证记录时，用任务里记过的目标文件来判断适用哪些检查。 */
    private static List<String> fallbackFiles(TaskControlService.TaskContract task) {
        if (task == null || task.execution() == null) {
            return List.of();
        }
        return task.execution().evidence().stream().map(TaskControlService.Evidence::target)
            .filter(target -> target != null && !target.isBlank()).distinct().toList();
    }

    /** 旧运行的改动快照可能已被清理，读不到时其余凭证仍可导出。 */
    private ChangeService.RunChangeReport changes(String runId) {
        if (runId == null || runId.isBlank()) {
            return null;
        }
        try {
            return snapshots.changes(runId);
        } catch (RuntimeException e) {
            log.debug("读取运行改动快照失败，runId={}", runId, e);
            return null;
        }
    }

    private static String executionValue(TaskControlService.TaskContract task,
        Function<TaskControlService.Execution, String> getter) {
        return task == null || task.execution() == null ? "" : getter.apply(task.execution());
    }

    @Getter
    private static class EvaluationContext {
        private final Path workspace; // 会话绑定的工作区目录
        private final TaskControlService.TaskContract task; // 当前任务契约（可能为空）
        private final List<ValidationEvidence> evidence; // 会话历史校验证据列表
        private final ValidationEvidence latest; // 最新一条校验证据（可能为空）
        private final VerificationPolicyService.PolicyReport policy; // 当前工作区验证策略结论
        private final ValidationSnapshot verification; // 综合产物指纹与策略后的最新校验结论

        EvaluationContext(Path workspace, TaskControlService.TaskContract task, List<ValidationEvidence> evidence,
            ValidationEvidence latest, VerificationPolicyService.PolicyReport policy,
            ValidationSnapshot verification) {
            this.workspace = workspace;
            this.task = task;
            this.evidence = evidence;
            this.latest = latest;
            this.policy = policy;
            this.verification = verification;
        }
    }
}
