package com.pilot.server.agent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.server.run.ExecutionPhase;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.run.TaskControlStatus;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.validation.VerificationPolicyService;
import com.pilot.server.validation.WorkspaceFingerprint;
import com.pilot.server.workspace.RunSnapshotService;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 任务收尾时核对这版文件做过哪些检查。旧证据过期就撤掉对应的验收勾选，项目要求的检查没完成也不能报通过。
 */
@Slf4j
class RunValidationRecorder {

    private final ValidationLedger validations; // 校验账本（可选）
    private final ValidationStatusService validationStatus; // 证据新鲜度评估服务
    private final RunSnapshotService snapshots; // 运行产物快照服务
    private final WorkspaceToolFactory toolFactory; // 工作区路径解析器
    private final TaskControlService taskControls; // 任务契约状态服务
    private final Supplier<VerificationPolicyService> policiesSupplier; // 验证策略懒加载器

    RunValidationRecorder(ValidationLedger validations, RunSnapshotService snapshots, WorkspaceToolFactory toolFactory,
        TaskControlService taskControls, Supplier<VerificationPolicyService> policiesSupplier) {
        this.validations = validations;
        this.validationStatus = validations == null ? null : new ValidationStatusService(validations);
        this.snapshots = snapshots;
        this.toolFactory = toolFactory;
        this.taskControls = taskControls;
        this.policiesSupplier = policiesSupplier;
    }

    void record(String sessionId, String runId, String workspace, List<String> checks, boolean enforcePolicy,
        RunArtifactValidationTracker artifactTracker) {
        if (validations == null) {
            return;
        }
        try {
            RunSnapshotService.SnapshotMeta meta = snapshots.meta(runId);
            List<String> files =
                meta == null ? List.of() : meta.files().stream().map(RunSnapshotService.SnapshotEntry::path).toList();
            Path resolvedWorkspace = toolFactory.resolve(workspace);
            String candidate = WorkspaceFingerprint.of(resolvedWorkspace, files);
            if (candidate.isBlank()) {
                return;
            }
            List<String> effectiveChecks = checks == null ? List.of() : checks;
            // 先收敛策略与任务状态，不能先写入通过证据再把同一轮标为验证失败
            boolean policyPassed =
                !enforcePolicy || enforceVerificationPolicy(sessionId, resolvedWorkspace, files, effectiveChecks);
            String status =
                policyPassed ? resolveValidationStatus(sessionId, effectiveChecks, enforcePolicy, artifactTracker)
                    : ValidationEvidence.FAILED;
            writeEvidenceIfNeeded(
                new EvidenceContext(sessionId, runId, resolvedWorkspace, files, candidate, effectiveChecks), status,
                artifactTracker);
            revokeAcceptanceIfEvidenceStale(sessionId, resolvedWorkspace);
        } catch (RuntimeException e) {
            log.debug("记录校验证据失败：session={}, run={}", sessionId, runId, e);
        }
    }

    @Getter
    private static class EvidenceContext {

        private final String sessionId; // 会话标识
        private final String runId; // 运行标识
        private final Path workspace; // 解析后的工作区根目录
        private final List<String> files; // 本轮涉及的产物文件列表
        private final String candidate; // 工作区候选指纹
        private final List<String> checks; // 有效检查记录列表

        EvidenceContext(String sessionId, String runId, Path workspace, List<String> files, String candidate,
            List<String> checks) {
            this.sessionId = sessionId;
            this.runId = runId;
            this.workspace = workspace;
            this.files = files;
            this.candidate = candidate;
            this.checks = checks;
        }
    }

    /** 产物已经单独验过，或验完后又被修改时，不能再按整批结果补一条通过。 */
    private static boolean shouldSkipEvidenceWrite(List<String> files, List<String> checks,
        RunArtifactValidationTracker artifactTracker) {
        boolean hasQualifying = checks.stream().anyMatch(c -> VerificationCheck.passingKind(c).qualifies());
        boolean hasFailing = checks.stream().anyMatch(VerificationCheck::isFailing);
        boolean touchesCode = VerificationCheck.touchesVerifiableCode(files);
        if (touchesCode) {
            return false;
        }
        if (!hasQualifying && !hasFailing) {
            return true;
        }
        return artifactTracker != null && hasQualifying && !hasFailing
            && (artifactTracker.recordedAllCleanly(files) || artifactTracker.hasDirtySinceCheck(files));
    }

    /** 综合最后的验收阶段和检查后的文件变化，区分失败、通过和没有足够证据。 */
    private String resolveValidationStatus(String sessionId, List<String> effectiveChecks, boolean enforcePolicy,
        RunArtifactValidationTracker artifactTracker) {
        boolean hasQualifying = effectiveChecks.stream().anyMatch(c -> VerificationCheck.passingKind(c).qualifies());
        boolean hasFailing = effectiveChecks.stream().anyMatch(VerificationCheck::isFailing);
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        String phase =
            task == null || task.execution() == null ? ExecutionPhase.UNVERIFIED.name() : task.execution().phase();
        // 任务可能在核验时已经明确失败，不能拿其中一次成功的检查盖过去。
        boolean failed = ExecutionPhase.CHECKS_FAILED.is(phase) || ExecutionPhase.VERIFICATION_FAILED.is(phase)
            || (task != null && TaskControlStatus.VERIFICATION_FAILED.is(task.status()))
            || (!enforcePolicy && hasFailing);
        // 检查过期只说明现在还无法确定通过，和实际检查失败分开记。
        boolean dirtyCode = artifactTracker != null && artifactTracker.isCodeDirtySincePassingCheck();
        boolean staleOrIncomplete = ExecutionPhase.CHECKS_STALE.is(phase) || dirtyCode
            || (!enforcePolicy && (ExecutionPhase.UNVERIFIED.is(phase) || ExecutionPhase.BLOCKED.is(phase)));
        if (failed) {
            return ValidationEvidence.FAILED;
        }
        return hasQualifying && !staleOrIncomplete ? ValidationEvidence.PASSED : ValidationEvidence.SKIPPED;
    }

    /** 如果实际记录的文件变少了，文件指纹也要跟着重新计算。 */
    private void writeEvidenceIfNeeded(EvidenceContext ctx, String status,
        RunArtifactValidationTracker artifactTracker) {
        if (!ValidationEvidence.FAILED.equals(status)
            && shouldSkipEvidenceWrite(ctx.getFiles(), ctx.getChecks(), artifactTracker)) {
            return;
        }
        List<String> recordedFiles = resolveRecordedFiles(ctx, status, artifactTracker);
        String recordedCandidate = recordedFiles.size() == ctx.getFiles().size() ? ctx.getCandidate()
            : WorkspaceFingerprint.of(ctx.getWorkspace(), recordedFiles);
        if (recordedCandidate.isBlank()) return;
        validations.record(new ValidationEvidence("val_" + UUID.randomUUID(), ctx.getSessionId(), ctx.getRunId(),
            recordedCandidate, recordedFiles, ctx.getChecks(), status,
            WorkspaceFingerprint.environmentFingerprint(ctx.getWorkspace()), "run", Instant.now()));
    }

    /** 整批检查没通过时，尽量不要把单独验证成功的文件也标成失败。 */
    private static List<String> resolveRecordedFiles(EvidenceContext ctx, String status,
        RunArtifactValidationTracker artifactTracker) {
        if (ValidationEvidence.PASSED.equals(status) || artifactTracker == null) return ctx.getFiles();
        List<String> unverifiedFiles =
            ctx.getFiles().stream().filter(path -> !artifactTracker.isArtifactCleanlyVerified(path)).toList();
        return !unverifiedFiles.isEmpty() && unverifiedFiles.size() < ctx.getFiles().size() ? unverifiedFiles
            : ctx.getFiles();
    }

    /** 文件变化让原证据失效时，之前依赖这份证据的验收勾选也要撤掉。 */
    private void revokeAcceptanceIfEvidenceStale(String sessionId, Path workspace) {
        if (validationStatus == null || taskControls == null) {
            return;
        }
        var snapshot = validationStatus.snapshot(sessionId, workspace, null);
        if (!snapshot.stale()) {
            return;
        }
        int revoked = taskControls.revokeAcceptanceForStaleEvidence(sessionId);
        if (revoked > 0) {
            log.info("校验证据过期，已撤销 {} 条验收勾选：session={}", revoked, sessionId);
        }
    }

    /** 收尾时按项目要求核对还有哪些验证没做。 */
    private boolean enforceVerificationPolicy(String sessionId, Path workspace, List<String> files,
        List<String> checks) {
        try {
            VerificationPolicyService policies = policiesSupplier == null ? null : policiesSupplier.get();
            // 没配置检查策略可以继续，配置了但检查过程报错则不能当成通过。
            if (policies == null) {
                return true;
            }
            var report = policies.evaluate(workspace, files, checks);
            if (report == null || report.passed()) {
                return true;
            }
            log.info("验证策略未通过：session={}, missing={}", sessionId, report.missing());
        } catch (RuntimeException e) {
            log.warn("验证策略评估失败，任务标记为验证失败：session={}", sessionId, e);
        }
        // 缺必要检查和策略执行报错都会影响任务状态，避免界面仍显示已完成。
        taskControls.status(sessionId, TaskControlStatus.VERIFICATION_FAILED);
        return false;
    }
}
