package com.pilot.core.loop;

import java.util.List;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.ToolDefinition;

/** 收尾催办会不会把已经接近窗口的请求顶爆。 */
final class CompletionPressure {
    private CompletionPressure() {
    }

    static boolean tooFull(List<Message> messages, List<ToolDefinition> tools, int contextLimit) {
        return tooFull(messages, tools, contextLimit, ModelCapacity.active());
    }

    /** 估算当前上下文占比：超过输入上限 88% 就说明窗口快满了，不能再追加普通收尾催办 */
    static boolean tooFull(List<Message> messages, List<ToolDefinition> tools, int contextLimit,
        ModelCapacity capacity) {
        RequestBudget.Assessment admission = RequestBudget.assessRequest(messages, tools, contextLimit, capacity);
        // 留出约 12% 缓冲给下一轮输出和硬停兜底提示，避免催办本身把请求顶爆
        return admission.inputLimit() > 0 && admission.estimatedInputTokens() * 100 > admission.inputLimit() * 88;
    }
}
