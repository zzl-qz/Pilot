package com.pilot.core.loop;

import lombok.Getter;
import lombok.Setter;

/**
 * 单次模型请求循环内的可变重试与自救状态，随每次 {@link LoopModelCaller#call} 重新创建
 */
@Getter
@Setter
class LoopModelCallState {

    /**
     * 流式正文或思考过程命中逐行复读时抛出的内部快速中断信号
     */
    static class StreamRepeatException extends RuntimeException {

        StreamRepeatException() {
            super("模型输出逐行重复", null, false, false);
        }
    }

    private int attempt; // 当前请求已发生的重试次数
    private int repeatAborts; // 因流式复读中止重来的次数
    private int overflowRetries; // 因上下文超限收缩历史重试的次数
    private int invalidImageRetries; // 因坏图或不支持图片降级重试的次数
    private int malformedToolRetries; // 因工具调用参数 JSON 非法重试的次数
    private boolean planRequestCounted; // 本次请求是否已向 PlanGate 记账
    private boolean timeoutRelaxed; // 本次请求是否已应用过一次超时放宽
    private double timeoutScale = 1.0; // 当前请求生效的超时缩放倍数
    private String retainedGuidance; // 在重试周期内保留合并的临时引导文案
    private final long[] clockMark; // [墙钟毫秒, 单调钟纳秒] 休眠跳变检测基线

    LoopModelCallState(long wallMs, long monoNanos) {
        this.clockMark = new long[] {wallMs, monoNanos};
    }

    int incrementRepeatAborts() {
        return ++repeatAborts;
    }

    int incrementOverflowRetries() {
        return ++overflowRetries;
    }

    int incrementInvalidImageRetries() {
        return ++invalidImageRetries;
    }

    int incrementMalformedToolRetries() {
        return ++malformedToolRetries;
    }
}
