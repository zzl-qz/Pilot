package com.pilot.core.session;

import com.pilot.kit.util.Checks;

/**
 * 临时预览聚合窗口与实时快照内存预算配置
 */
public record PreviewLimits(
        long mergeMillis,
        int mergeBytes,
        int snapshotBytes,
        long totalSnapshotBytes,
        int sessions) {

    // 校验预览合并窗口、单会话快照与全局快照预算的递进约束
    public PreviewLimits {
        Checks.isTrue(mergeMillis >= 1
                && mergeBytes >= 4
                && snapshotBytes >= mergeBytes
                && totalSnapshotBytes >= snapshotBytes
                && sessions >= 1,
                "临时输出预算无效");
    }

    public static PreviewLimits defaults() {
        return new PreviewLimits(50, 8192, 128 * 1024, 16L * 1024 * 1024, 256);
    }
}
