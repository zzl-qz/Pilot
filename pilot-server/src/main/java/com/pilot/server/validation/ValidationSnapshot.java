package com.pilot.server.validation;

import java.time.Instant;

import com.pilot.kit.util.Copies;

/**
 * 产物的即时验证结论快照（受 schema-types.json 协议契约保护）：
 * 将当前文件内容与账本证据比对，区分为已验证（verified）、已过期（stale）与未验证（unverified）三种互斥状态
 */
public record ValidationSnapshot(String status, String reason, String code, String candidateHash, String evidenceId,
    Instant recordedAt) {
    public static final String VERIFIED = "verified"; // 最新通过证据仍覆盖当前产物
    public static final String STALE = "stale"; // 曾有证据但文件已变更
    public static final String UNVERIFIED = "unverified"; // 无证据、校验失败或未覆盖该文件

    public ValidationSnapshot {
        status = Copies.trimmedOr(status, UNVERIFIED);
        reason = Copies.text(reason);
        code = code == null || code.isBlank() ? ValidationReason.NO_EVIDENCE : code;
        candidateHash = Copies.text(candidateHash);
        evidenceId = Copies.text(evidenceId);
        recordedAt = recordedAt == null ? Instant.EPOCH : recordedAt;
    }

    /** 构造无产物指纹的未验证快照 */
    public static ValidationSnapshot unverified(String reason, String code) {
        return new ValidationSnapshot(UNVERIFIED, reason, code, "", "", Instant.EPOCH);
    }

    /** 构造带当前产物指纹的未验证快照 */
    public static ValidationSnapshot unverified(String reason, String code, String candidateHash) {
        return new ValidationSnapshot(UNVERIFIED, reason, code, candidateHash, "", Instant.EPOCH);
    }

    /** 当前产物是否已被有效证据验证通过 */
    public boolean verified() {
        return VERIFIED.equals(status);
    }

    /** 曾经有证据但当前文件已变更，原证据不再有效 */
    public boolean stale() {
        return STALE.equals(status);
    }
}
