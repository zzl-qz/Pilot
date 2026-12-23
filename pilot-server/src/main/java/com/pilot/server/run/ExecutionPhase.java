package com.pilot.server.run;

import com.pilot.core.util.WireEnum;

/** 任务执行所处的阶段；枚举名即任务文件中 execution.phase 的持久化与前端展示值。 */
public enum ExecutionPhase implements WireEnum {
    EXECUTING,
    VERIFYING,
    VERIFIED,
    UNVERIFIED,

    // 普通任务收尾时对实际检查结果的汇总状态
    CHECKS_PASSED,
    CHECKS_FAILED,
    CHECKS_STALE,

    VERIFICATION_FAILED,

    // 目标任务核验后停下的原因，与 ReviewDecision 对应取值同名
    WAIT,
    NEED_INPUT,
    BLOCKED,
    IMPOSSIBLE,
    NO_PROGRESS;

    /** 普通任务是否已收尾（已有检查结论或明确记为未核验）。 */
    public static boolean directFinished(String phase) {
        return WireEnum.in(phase, CHECKS_PASSED, CHECKS_FAILED, CHECKS_STALE, UNVERIFIED);
    }
}
