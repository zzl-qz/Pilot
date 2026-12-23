package com.pilot.core.loop;

import java.util.function.Supplier;

import com.pilot.core.message.Message;

/**
 * 工具真正产生副作用前的最终控制信号守卫：在审批通过后再次消费取消与用户插话信号，
 * 返回非空原因时跳过本次调用，捕获到的用户纠正留待批次补齐后追加
 */
class ToolStartGuard implements Supplier<String> {

    private final Cancellation cancellation; // 运行取消检测器
    private final Supplier<Message> pendingInput; // 待消费的用户插话队列供给器
    private Message correction; // 执行前捕获到的用户纠正消息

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
            if (next != null) {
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
