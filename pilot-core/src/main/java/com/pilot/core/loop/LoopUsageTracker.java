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
 * 一次 run 内累计模型用量：请求开始先推估算，响应回来后用端点 usage 校准，失败时保留已发出的估算。
 *
 * <p>所有对外的数字都通过 {@link RunUsageUpdated} 事件推送，界面只依赖事件，不读这里的字段。
 */
final class LoopUsageTracker {
    private final Consumer<SessionEvent> events;
    /** 每拿到一次端点用量就回传，用来记录本 run 是否出现过缓存命中。 */
    private final Consumer<ModelUsage> observer;
    private final Supplier<ModelCapacity> capacity;
    private int requests;
    private long inputTokens;
    private long outputTokens;
    private long cachedInputTokens;
    private long pendingInput;
    private long lastEstimatedInput;
    private int contextTokens;
    private int contextLimit = 1;
    private boolean allExact = true;

    LoopUsageTracker(Consumer<SessionEvent> events, Consumer<ModelUsage> observer, Supplier<ModelCapacity> capacity) {
        this.events = events;
        this.observer = observer;
        this.capacity = capacity;
    }

    void start(List<Message> messages, int limit) {
        start(messages, limit, List.of());
    }

    void start(List<Message> messages, int limit, List<ToolDefinition> tools) {
        pendingInput = RequestBudget.assessRequest(messages, tools, limit, capacity.get()).estimatedInputTokens();
        lastEstimatedInput = pendingInput;
        contextTokens = (int)Math.min(Integer.MAX_VALUE, pendingInput);
        contextLimit = Math.max(1, limit);
        requests++;
        publish(false);
    }

    void finish(ModelResponse response) {
        ModelUsage reported = response == null ? ModelUsage.unknown() : response.usage();
        if (reported != null && reported.present()) {
            observer.accept(reported);
            inputTokens += reported.inputTokens() > 0 ? reported.inputTokens() : pendingInput;
            outputTokens += reported.outputTokens();
            // 缓存命中只有在端点真的给出了输入用量时才可信；回落到本地估算的那一步
            // 没有缓存观测，计入会让命中率虚高。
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

    void abort() {
        if (pendingInput <= 0) {
            return;
        }
        // 请求可能已经到达端点，但失败响应通常没有 usage；保留已发出的输入估算，
        // 避免界面在失败/重试时先增长又倒退，并明确降为非精确值。
        inputTokens += pendingInput;
        pendingInput = 0;
        allExact = false;
        publish(false);
    }

    long lastEstimatedInput() {
        return lastEstimatedInput;
    }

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

    private void publish(boolean exact) {
        long visibleInput = inputTokens + pendingInput;
        events.accept(new RunUsageUpdated(requests, visibleInput, outputTokens, cachedInputTokens, contextTokens,
            contextLimit, exact && pendingInput == 0));
    }
}
