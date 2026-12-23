package com.pilot.core.model;

import com.pilot.core.message.Message;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 模型客户端统一契约：封装对话调用、流式增量回调、能力查询、参数降级与主备切换
 */
public interface ModelClient {

    /**
     * 冻结当前请求的端点、模型及计价配置，热更新从下一次请求生效
     */
    default ModelClient snapshot() {
        return this;
    }

    default ModelProfile profile() {
        return ModelProfile.generic();
    }

    /**
     * 当前客户端对应的模型容量窗口；未显式绑定时回落全局激活容量
     */
    default ModelCapacity capacity() {
        return ModelCapacity.active();
    }

    /**
     * 由模型服务端原生处理而非本地 Pilot 工具执行的能力集合
     */
    default Set<NativeCapability> nativeCapabilities() {
        return Set.of();
    }

    /**
     * 仅明确的参数拒绝允许去掉优化参数重试一次，网络失败不走此路径
     */
    default boolean disableRejectedCache(Throwable failure) {
        return false;
    }

    /**
     * 实际端点明确拒绝原生工具时恢复本地工具；网络/权限错误不能通过此入口重放
     */
    default boolean disableRejectedNativeTools(Throwable failure) {
        return false;
    }

    /**
     * 主模型因限流、额度耗尽、服务端故障或断连无法继续时尝试切换备用预设；返回非空说明表示切换成功
     */
    default String failover(Throwable failure) {
        return "";
    }

    ModelResponse chat(List<Message> messages, List<ToolDefinition> tools);

    default ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta) {
        return chat(messages, tools, textDelta, null);
    }

    /**
     * 流式对话调用；reasoningDelta 用于接收独立推理通道增量，无此通道的实现可忽略
     */
    default ModelResponse chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> textDelta,
            Consumer<String> reasoningDelta) {
        ModelResponse response = chat(messages, tools);
        if (textDelta != null && response.content() != null && !response.content().isEmpty()) {
            textDelta.accept(response.content());
        }
        return response;
    }
}
