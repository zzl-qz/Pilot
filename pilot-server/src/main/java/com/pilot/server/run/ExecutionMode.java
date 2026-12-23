package com.pilot.server.run;

import com.pilot.core.util.WireEnum;

/** 任务执行方式；枚举名即任务文件 execution.mode 的持久化字符串。 */
public enum ExecutionMode implements WireEnum {
    DIRECT, // 普通任务：直接执行，收尾仅汇总实际检查，不做独立核验
    GOAL // 目标任务：跨轮追踪，收尾由核验器独立判断是否完成
}
