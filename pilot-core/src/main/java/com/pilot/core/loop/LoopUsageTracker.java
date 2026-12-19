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
 * 一次 run 内累计模型用量：请求开始先推在途估算，响应回来后用端点 usage 校准，未完成失败则回滚在途估算。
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
    private boolean inFlight;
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
        inFlight = true;
        publish(false);
    }

    void finish(ModelResponse response) {
        requests++;
        inFlight = false;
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
        if (!inFlight && pendingInput <= 0) {
            return;
        }
        // 请求在收到服务端计费响应前即失败（连接异常/EOF/流中断/取消），回滚在途估算，
        // 避免向 run.usage 虚增未计费的 inputTokens 与 modelRequests、拉低缓存命中率或破坏 exact。
        inFlight = false;
        pendingInput = 0;
        publish(requests > 0 && allExact);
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
        int visibleRequests = requests + (inFlight ? 1 : 0);
        long visibleInput = inputTokens + pendingInput;
        events.accept(new RunUsageUpdated(visibleRequests, visibleInput, outputTokens, cachedInputTokens, contextTokens,
            contextLimit, exact && !inFlight && pendingInput == 0));
    }
}
