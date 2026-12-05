package com.pilot.server.agent;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.model.ModelClient;

/**
 * 运行执行期的上下文：在准备结果之上补齐测量后的模型客户端、循环配置、目标策略与用量累计。
 */
record ExecutionRunContext(PreparedRunContext prepared, RunUsageAccumulator runUsage,
    AtomicReference<RunCompleted> lastCompleted, Consumer<SessionEvent> sink, ModelClient measuredMain,
    AgentLoop.Config config, GoalExecutionPolicy goalPolicy, ModelClient executionClient) {
}
