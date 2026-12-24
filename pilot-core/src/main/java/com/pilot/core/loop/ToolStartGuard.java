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

    /**
     * 执行前复查取消与插话信号：先查取消、再试探一次插话、再查取消，有任一信号就返回跳过文案
     */
    @Override
    public String get() {
        if (cancellation.cancelledBeforeTool()) return "运行已暂停或取消，本次调用未执行。";
        pollPendingCorrection();
        if (cancellation.cancelledBeforeTool()) return "运行已暂停或取消，本次调用未执行。";
        return correction != null && correction.hasInput() ? "用户已纠正当前任务，本次调用未执行，请重新规划。" : null;
    }

    /**
     * 只在还没抓到有效用户纠偏时拉取一次队列，避免覆盖已捕获的插话
     */
    private void pollPendingCorrection() {
        if (correction != null && correction.hasInput()) return;
        Message next = pendingInput.get();
        if (next != null) correction = next;
    }

    Message correction() {
        return correction;
    }
}
