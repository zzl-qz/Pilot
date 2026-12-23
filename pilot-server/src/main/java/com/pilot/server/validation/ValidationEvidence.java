package com.pilot.server.validation;

import java.time.Instant;
import java.util.List;

import com.pilot.kit.util.Copies;

/**
 * 单次校验证据（受 schema-types.json 协议契约保护）：将任务成功绑定到具体产物指纹、执行命令、运行环境与结果
 */
public record ValidationEvidence(String id, String sessionId, String runId, String candidateHash, List<String> files,
    List<String> checks, String status, String environmentFingerprint, String source, Instant recordedAt) {
    public static final String PASSED = "passed"; // 校验通过
    public static final String FAILED = "failed"; // 校验失败
    public static final String SKIPPED = "skipped"; // 校验未跑完或跳过

    public ValidationEvidence {
        files = Copies.list(files);
        checks = Copies.list(checks);
        status = Copies.trimmedOr(status, SKIPPED);
        environmentFingerprint = Copies.text(environmentFingerprint);
        source = Copies.text(source);
        recordedAt = recordedAt == null ? Instant.EPOCH : recordedAt;
    }

    /** 当前证据是否表示校验通过 */
    public boolean passed() {
        return PASSED.equals(status);
    }
}
