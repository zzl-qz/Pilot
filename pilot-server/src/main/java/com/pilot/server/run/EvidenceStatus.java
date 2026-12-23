package com.pilot.server.run;

import com.pilot.core.util.WireEnum;

/** 证据账本单条证据的状态；枚举名即任务文件 evidence.status 的持久化字符串。 */
public enum EvidenceStatus implements WireEnum {
    SUCCESS,
    RUNNING,
    PERMANENT_FAILURE,
    SKIPPED,
    STALE, // 记录后用户要求发生变更，该证据不再证明当前版本
    STOPPING // 后台命令正在停止，仅用于排除尚未结束的命令任务
}
