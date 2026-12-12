package com.pilot.core.loop;

import java.util.function.Supplier;

import com.pilot.core.message.Message;

/**
 * 审批通过不等于仍可执行；开始产生副作用前再消费一次控制信号。
 *
 * <p>工具执行前调用 {@link #get()}，返回非 null 时按“跳过且不回填错误”处理；
 * 执行期间收到的用户纠正保存在 {@link #correction()}，由调用方在整批结果补齐后追加。
 */
final class ToolStartGuard implements Supplier<String> {
    private final Cancellation cancellation;
    private final Supplier<Message> pendingInput;
    private Message correction;

    ToolStartGuard(Cancellation cancellation, Supplier<Message> pendingInput) {
        this.cancellation = cancellation;
        this.pendingInput = pendingInput;
    }

    @Override
    public String get() {
        if (cancellation.cancelledBeforeTool()) {
            return "运行已暂停或取消，本次调用未执行。";
        }
        if (correction == null || !correction.hasInput()) {
            Message next = pendingInput.get();
            if (next != null && next.hasInput()) {
                correction = next;
            }
        }
        if (cancellation.cancelledBeforeTool()) {
            return "运行已暂停或取消，本次调用未执行。";
        }
        return correction != null && correction.hasInput() ? "用户已纠正当前任务，本次调用未执行，请重新规划。" : null;
    }

    Message correction() {
        return correction;
    }
}
