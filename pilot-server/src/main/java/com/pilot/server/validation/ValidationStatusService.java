package com.pilot.server.validation;

import java.nio.file.Path;
import java.util.List;

import org.springframework.stereotype.Service;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.kit.util.Checks;

/**
 * 产物验证状态判定服务：统一比对当前文件内容指纹与账本证据，供成果登记、任务卡与诊断接口复用
 */
@Service
public class ValidationStatusService {

    private final ValidationLedger ledger; // 会话级校验证据账本

    public ValidationStatusService(ValidationLedger ledger) {
        this.ledger = Checks.isNotNull(ledger, "ledger 不能为空");
    }

    /**
     * 计算产物当前的验证结论；artifactPath 为空时按账本最新证据覆盖的文件集合判断，非空时要求证据覆盖该文件
     */
    public ValidationSnapshot snapshot(String sessionId, Path workspace, String artifactPath) {
        return snapshot(sessionId, workspace, artifactPath, List.of(), false);
    }

    /**
     * 计算产物当前的验证结论；未限定单个产物且本轮无需要校验的代码改动时返回 NO_CHANGES
     */
    public ValidationSnapshot snapshot(String sessionId, Path workspace, String artifactPath,
        List<String> recentChangedFiles, boolean hasRun) {
        List<ValidationEvidence> recent = ledger.recent(sessionId);
        boolean scopedArtifact = artifactPath != null && !artifactPath.isBlank();

        // 账本尚无记录时先排查存储降级，再区分无代码改动与缺失证据
        if (recent.isEmpty()) {
            ValidationLedger.Report degraded = ledger.report(sessionId, "", true);
            if (ValidationReason.STORAGE_DEGRADED.equals(degraded.code())) {
                return ValidationSnapshot.unverified(degraded.reason(), degraded.code(), "");
            }
            if (!scopedArtifact && hasRun && !VerificationCheck.touchesVerifiableCode(recentChangedFiles)) {
                return ValidationSnapshot.unverified("本轮没有需要校验的代码改动", ValidationReason.NO_CHANGES);
            }
            return ValidationSnapshot.unverified("还没有任何校验证据", ValidationReason.NO_EVIDENCE);
        }
        if (workspace == null) {
            return ValidationSnapshot.unverified("没有可校验的工作区", ValidationReason.NO_WORKSPACE);
        }

        // 定位目标证据：指定产物时选取覆盖该文件的最新证据，否则取会话最新一条
        Path normalizedWorkspace = workspace.toAbsolutePath().normalize();
        ValidationEvidence target = scopedArtifact ? latestCovering(recent, artifactPath) : recent.getLast();
        if (target == null) {
            ValidationLedger.Report degraded = ledger.report(sessionId, "", true);
            if (ValidationReason.STORAGE_DEGRADED.equals(degraded.code())) {
                return ValidationSnapshot.unverified(degraded.reason(), degraded.code(), "");
            }
            String currentArtifactHash = WorkspaceFingerprint.of(normalizedWorkspace, List.of(artifactPath));
            return ValidationSnapshot.unverified("最近一次校验没有覆盖这个文件", ValidationReason.NOT_COVERED, currentArtifactHash);
        }

        // 计算当前产物指纹并与账本核对
        String current = WorkspaceFingerprint.of(normalizedWorkspace, target.files());
        ValidationLedger.Report report = ledger.report(sessionId, target, current);
        if (ValidationReason.STORAGE_DEGRADED.equals(report.code())) {
            return ValidationSnapshot.unverified(report.reason(), report.code(), current);
        }
        if (current.isBlank()) {
            return ValidationSnapshot.unverified("这次运行没有记录到产物变化，无需校验", ValidationReason.NO_CHANGES);
        }
        if (ValidationReason.STALE_CANDIDATE.equals(report.code())) {
            return new ValidationSnapshot(ValidationSnapshot.STALE, "证据针对的是旧产物，文件已经变化",
                ValidationReason.STALE_CANDIDATE, current, target.id(), target.recordedAt());
        }
        if (ValidationReason.SKIPPED.equals(report.code())) {
            return ValidationSnapshot.unverified(report.reason(), ValidationReason.SKIPPED, current);
        }
        if (ValidationReason.FAILED.equals(report.code())) {
            return ValidationSnapshot.unverified(report.reason(), ValidationReason.FAILED, current);
        }
        return new ValidationSnapshot(ValidationSnapshot.VERIFIED, "", ValidationReason.OK, current, target.id(),
            target.recordedAt());
    }

    /** 从最近的校验往前找，跳过没有检查这份文件的记录。 */
    private static ValidationEvidence latestCovering(List<ValidationEvidence> recent, String artifactPath) {
        for (int index = recent.size() - 1; index >= 0; index--) {
            ValidationEvidence candidate = recent.get(index);
            if (covers(candidate.files(), artifactPath)) {
                return candidate;
            }
        }
        return null;
    }

    // 统一分隔符后比对路径，兼容不同平台风格写法
    private static boolean covers(List<String> files, String artifactPath) {
        String target = normalize(artifactPath);
        return files.stream().map(ValidationStatusService::normalize).anyMatch(target::equals);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replace('\\', '/').strip();
    }
}
