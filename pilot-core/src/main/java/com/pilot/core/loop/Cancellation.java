package com.pilot.core.loop;

import com.pilot.core.event.RunFailureCode;

/**
 * 取消信号：在每个模型步骤与工具调用前检查，由接入层翻转状态；
 * 无法强制中断进行中的网络请求，但保证当前步骤结束后立即停止
 */
@FunctionalInterface
public interface Cancellation {

    boolean cancelled();

    /**
     * 具体停止原因；默认将已取消信号映射为用户取消
     */
    default String reason() {
        return cancelled() ? RunFailureCode.CANCELLED.name() : null;
    }

    /**
     * 工具产生副作用前的取消检查，不消耗已完成响应的收尾额度
     */
    default boolean cancelledBeforeTool() {
        return cancelled();
    }

    static Cancellation none() {
        return () -> false;
    }
}
