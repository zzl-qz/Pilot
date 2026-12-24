package com.pilot.core.loop;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.event.RunUsageUpdated;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.ToolDefinition;

/**
 * 单次运行内的模型用量累计器：请求发出时推送在途估算，收到响应后以端点 usage 校准，
 * 传输失败或取消则回滚在途估算；所有对外数字均通过 {@link RunUsageUpdated} 事件发布
 */
class LoopUsageTracker {

    private final Consumer<SessionEvent> events; // 用量更新事件输出通道
    private final Consumer<ModelUsage> observer; // 端点实报用量回调（用于观测缓存命中）
    private final Supplier<ModelCapacity> capacity; // 当前活跃模型窗口容量提供者
    private int requests; // 已完成的计费模型请求数
    private long inputTokens; // 累计输入 token 数
    private long outputTokens; // 累计输出 token 数
    private long cachedInputTokens; // 累计精确观测到的缓存命中输入 token 数
    private long pendingInput; // 当前在途请求的估算输入 token 数
    private long lastEstimatedInput; // 最近一次请求的本地估算输入 token 数
    private boolean inFlight; // 当前是否存在尚未结束的在途请求
    private int contextTokens; // 最近一次请求的上下文占用 token 数
    private int contextLimit = 1; // 当前生效的上下文输入上限
    private boolean allExact = true; // 历史所有已完成请求是否均为端点精确计费

    LoopUsageTracker(Consumer<SessionEvent> events, Consumer<ModelUsage> observer, Supplier<ModelCapacity> capacity) {
        this.events = events;
        this.observer = observer;
        this.capacity = capacity;
    }

    void start(List<Message> messages, int limit) {
        start(messages, limit, List.of());
    }

    // 发请求前记一笔在途估算并立刻推给界面，让用户实时看到上下文进度条
    void start(List<Message> messages, int limit, List<ToolDefinition> tools) {
        pendingInput = RequestBudget.assessRequest(messages, tools, limit, capacity.get()).estimatedInputTokens();
        lastEstimatedInput = pendingInput;
        contextTokens = (int)Math.min(Integer.MAX_VALUE, pendingInput);
        contextLimit = Math.max(1, limit);
        inFlight = true;
        publish(false);
    }

    // 收到模型响应后落账：端点给了实报 usage 就用实报校准，没给就按本地估算补账
    void finish(ModelResponse response) {
        requests++;
        inFlight = false;
        ModelUsage reported = response == null ? ModelUsage.unknown() : response.usage();
        if (reported != null && reported.present()) {
            observer.accept(reported);
            inputTokens += reported.inputTokens() > 0 ? reported.inputTokens() : pendingInput;
            outputTokens += reported.outputTokens();
            // 仅在端点给出精确输入用量时累加缓存命中，避免本地估算拉偏命中率
            if (reported.exact() && reported.inputTokens() > 0) {
                cachedInputTokens += reported.cachedInputTokens();
            }
            allExact = allExact && reported.exact() && reported.inputTokens() > 0;
        } else {
            inputTokens += pendingInput;
            outputTokens += estimateOutput(response);
            allExact = false;
        }
        pendingInput = 0;
        publish(allExact);
    }

    // 请求失败或取消时清掉未落账的在途估算，避免把没计费的请求算进总消耗
    void abort() {
        if (!inFlight && pendingInput <= 0) {
            return;
        }
        // 请求在收到计费响应前失败或取消时回滚在途估算，防止虚增请求数与输入 token
        inFlight = false;
        pendingInput = 0;
        publish(requests > 0 && allExact);
    }

    long lastEstimatedInput() {
        return lastEstimatedInput;
    }

    // 端点没返回 outputTokens 时，按响应正文和工具调用名/参数粗估输出 token
    private long estimateOutput(ModelResponse response) {
        if (response == null) {
            return 0;
        }
        long total = ContextCompactor.estimateTokens(response.content());
        for (ToolCall call : response.toolCalls() == null ? List.<ToolCall>of() : response.toolCalls()) {
            total += ContextCompactor.estimateTokens(call.name());
            total += ContextCompactor.estimateTokens(String.valueOf(call.args()));
        }
        return total;
    }

    // 把累计用量叠加当前在途估算后推成 RunUsageUpdated 事件
    private void publish(boolean exact) {
        int visibleRequests = requests + (inFlight ? 1 : 0);
        long visibleInput = inputTokens + pendingInput;
        events.accept(new RunUsageUpdated(visibleRequests, visibleInput, outputTokens, cachedInputTokens, contextTokens,
            contextLimit, exact && !inFlight && pendingInput == 0));
    }
}
