package com.pilot.core.trace;

import com.pilot.core.message.ToolCall;

/**
 * 工具调用轨迹记录器，负责在单次工具执行结束后追加诊断摘要
 */
public interface TraceRecorder {

    /**
     * 记录一次工具调用的执行结果与耗时
     */
    void record(ToolCall call, String result, long latencyMs);
}
