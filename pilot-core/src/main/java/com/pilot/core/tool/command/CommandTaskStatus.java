package com.pilot.core.tool.command;

import com.pilot.core.util.WireEnum;

/**
 * 受管命令任务状态枚举；枚举名直接作为任务文件、工具输出与接口协议字段值
 */
public enum CommandTaskStatus implements WireEnum {
    RUNNING,
    STOPPING, // 已请求停止，进程树尚未退出完成
    COMPLETED,
    FAILED,
    CANCELLED,
    TIMED_OUT,
    INTERRUPTED,
    OUTPUT_LIMIT; // 输出超过上限被强制终止

    /**
     * 进程是否仍处于活跃态（运行中或停止中）
     */
    public static boolean active(String status) {
        return WireEnum.in(status, RUNNING, STOPPING);
    }
}
