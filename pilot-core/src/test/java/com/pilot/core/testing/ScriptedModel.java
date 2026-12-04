package com.pilot.core.testing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;

/**
 * 共享脚本化模型夹具（P1）：按序返回预设响应、流式增量或异常，并记录每次调用的消息与工具定义，
 * 替代各测试文件中重复手写的匿名 {@code ModelClient} 与 {@code ScriptedModelClient}。
 */
public final class ScriptedModel implements ModelClient {
    @FunctionalInterface
    public interface Step {
        ModelResponse respond(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta);
    }

    private final Deque<Step> steps = new ArrayDeque<>();
    private final List<List<Message>> requests = new CopyOnWriteArrayList<>();
    private final List<List<ToolDefinition>> toolDefinitions = new CopyOnWriteArrayList<>();

    public ScriptedModel(ModelResponse... responses) {
        for (ModelResponse response : responses) {
            then(response);
        }
    }

    public static ScriptedModel of(ModelResponse... responses) {
        return new ScriptedModel(responses);
    }

    public ScriptedModel then(ModelResponse response) {
        steps.add((messages, tools, textDelta, reasoningDelta) -> {
            if (response.reasoningContent() != null && !response.reasoningContent().isEmpty()
                && reasoningDelta != null) {
                reasoningDelta.accept(response.reasoningContent());
            }
            if (response.content() != null && !response.content().isEmpty() && textDelta != null) {
                textDelta.accept(response.content());
            }
            return response;
        });
        return this;
    }

    public ScriptedModel thenText(String content) {
        return then(new ModelResponse(content, List.of()));
    }

    public ScriptedModel thenToolCall(String callId, String toolName, Map<String, Object> args) {
        return then(new ModelResponse("", List.of(new ToolCall(callId, toolName, args))));
    }

    public ScriptedModel thenToolCalls(ToolCall... calls) {
        return then(new ModelResponse("", List.of(calls)));
    }

    public ScriptedModel thenError(RuntimeException failure) {
        steps.add((messages, tools, textDelta, reasoningDelta) -> {
            throw failure;
        });
        return this;
    }

    public ScriptedModel thenDynamic(BiFunction<List<Message>, List<ToolDefinition>, ModelResponse> handler) {
        steps.add((messages, tools, textDelta, reasoningDelta) -> handler.apply(messages, tools));
        return this;
    }

    public ScriptedModel thenStep(Step step) {
        steps.add(step);
        return this;
    }

    public List<List<Message>> requests() {
        return List.copyOf(requests);
    }

    public List<List<ToolDefinition>> toolDefinitions() {
        return List.copyOf(toolDefinitions);
    }

    public int callCount() {
        return requests.size();
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
        return chat(messages, tools, null, null);
    }

    @Override
    public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
        Consumer<String> reasoningDelta) {
        List<Message> snapshotMessages = List.copyOf(messages);
        List<ToolDefinition> snapshotTools = List.copyOf(tools);
        requests.add(snapshotMessages);
        toolDefinitions.add(snapshotTools);
        Step next = steps.pollFirst();
        if (next == null) {
            throw new AssertionError("ScriptedModel 脚本已用完（已调用 " + requests.size() + " 次）");
        }
        return next.respond(new ArrayList<>(snapshotMessages), new ArrayList<>(snapshotTools), textDelta,
            reasoningDelta);
    }
}
