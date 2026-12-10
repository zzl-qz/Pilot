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

import lombok.extern.slf4j.Slf4j;

/**
 * 将单轮运行产物绑定到工作区指纹与真实检查记录，并在证据过期时撤销人工验收勾选、
 * 在成功终态按策略文件执行 fail-closed 验证门禁。
 */
@Slf4j
final class RunValidationRecorder {
    private final ValidationLedger validations;
    private final ValidationStatusService validationStatus;
    private final RunSnapshotService snapshots;
    private final WorkspaceToolFactory toolFactory;
    private final TaskControlService taskControls;
    private final Supplier<VerificationPolicyService> policiesSupplier;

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
            if (shouldSkipEvidenceWrite(files, effectiveChecks, artifactTracker)) {
                finalizePolicyAndAcceptance(sessionId, workspace, files, effectiveChecks, enforcePolicy);
                return;
            }
            String status = resolveValidationStatus(sessionId, effectiveChecks, enforcePolicy, artifactTracker);
            writeEvidence(new EvidenceContext(sessionId, runId, resolvedWorkspace, files, candidate, effectiveChecks),
                status, artifactTracker);
            finalizePolicyAndAcceptance(sessionId, workspace, files, effectiveChecks, enforcePolicy);
        } catch (RuntimeException e) {
            log.debug("记录校验证据失败：session={}, run={}", sessionId, runId, e);
        }
    }

    private record EvidenceContext(String sessionId, String runId, Path workspace, List<String> files, String candidate,
        List<String> checks) {
    }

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

    private String resolveValidationStatus(String sessionId, List<String> effectiveChecks, boolean enforcePolicy,
        RunArtifactValidationTracker artifactTracker) {
        boolean hasQualifying = effectiveChecks.stream().anyMatch(c -> VerificationCheck.passingKind(c).qualifies());
        boolean hasFailing = effectiveChecks.stream().anyMatch(VerificationCheck::isFailing);
        TaskControlService.TaskContract task = taskControls.load(sessionId);
        String phase =
            task == null || task.execution() == null ? ExecutionPhase.UNVERIFIED.name() : task.execution().phase();
        boolean failed = ExecutionPhase.CHECKS_FAILED.is(phase) || ExecutionPhase.VERIFICATION_FAILED.is(phase)
            || (!enforcePolicy && hasFailing);
        boolean dirtyCode = artifactTracker != null && artifactTracker.isCodeDirtySincePassingCheck();
        boolean staleOrIncomplete = ExecutionPhase.CHECKS_STALE.is(phase) || dirtyCode
            || (!enforcePolicy && (ExecutionPhase.UNVERIFIED.is(phase) || ExecutionPhase.BLOCKED.is(phase)));
        if (failed) {
            return ValidationEvidence.FAILED;
        }
        return hasQualifying && !staleOrIncomplete ? ValidationEvidence.PASSED : ValidationEvidence.SKIPPED;
    }

    private void writeEvidence(EvidenceContext ctx, String status, RunArtifactValidationTracker artifactTracker) {
        List<String> recordedFiles = ctx.files();
        String recordedCandidate = ctx.candidate();
        if (!ValidationEvidence.PASSED.equals(status) && artifactTracker != null) {
            List<String> unverifiedFiles =
                ctx.files().stream().filter(path -> !artifactTracker.isArtifactCleanlyVerified(path)).toList();
            if (!unverifiedFiles.isEmpty() && unverifiedFiles.size() < ctx.files().size()) {
                recordedFiles = unverifiedFiles;
                recordedCandidate = WorkspaceFingerprint.of(ctx.workspace(), recordedFiles);
            }
        }
        if (!recordedCandidate.isBlank()) {
            validations.record(new ValidationEvidence("val_" + UUID.randomUUID(), ctx.sessionId(), ctx.runId(),
                recordedCandidate, recordedFiles, ctx.checks(), status, WorkspaceFingerprint.environmentFingerprint(),
                "run", Instant.now()));
        }
    }

    private void finalizePolicyAndAcceptance(String sessionId, String workspace, List<String> files,
        List<String> effectiveChecks, boolean enforcePolicy) {
        revokeAcceptanceIfEvidenceStale(sessionId, workspace);
        if (enforcePolicy) {
            enforceVerificationPolicy(sessionId, workspace, files, effectiveChecks);
        }
    }

    private void revokeAcceptanceIfEvidenceStale(String sessionId, String workspace) {
        if (validationStatus == null || taskControls == null) {
            return;
        }
        var snapshot = validationStatus.snapshot(sessionId, toolFactory.resolve(workspace), null);
        if (!snapshot.stale()) {
            return;
        }
        int revoked = taskControls.revokeAcceptanceForStaleEvidence(sessionId);
        if (revoked > 0) {
            log.info("校验证据过期，已撤销 {} 条验收勾选：session={}", revoked, sessionId);
        }
    }

    private void enforceVerificationPolicy(String sessionId, String workspace, List<String> files,
        List<String> checks) {
        VerificationPolicyService policies = policiesSupplier.get();
        if (policies == null) {
            return;
        }
        try {
            var report = policies.evaluate(toolFactory.resolve(workspace), files, checks);
            if (report.configured() && !report.passed()) {
                taskControls.status(sessionId, TaskControlStatus.VERIFICATION_FAILED);
                log.info("验证策略未通过：session={}, missing={}", sessionId, report.missing());
            }
        } catch (RuntimeException e) {
            taskControls.status(sessionId, TaskControlStatus.VERIFICATION_FAILED);
            log.warn("验证策略评估失败，任务标记为验证失败：session={}", sessionId, e);
        }
    }
}
