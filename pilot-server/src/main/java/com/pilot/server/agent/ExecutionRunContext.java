package com.pilot.server.agent;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.model.ModelClient;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 运行执行期上下文：在准备结果之上汇总计量模型客户端、循环配置、目标执行策略与用量累计器。
 */
@Getter
class ExecutionRunContext {

    private final PreparedRunContext prepared; // 运行准备阶段上下文
    private final RunUsageAccumulator runUsage; // 本轮用量累计器
    private final AtomicReference<RunCompleted> lastCompleted; // 最近一次完成事件引用
    private final Consumer<SessionEvent> sink; // 运行事件输出汇
    private final ModelClient measuredMain; // 带计量包装的主模型客户端
    private final AgentLoop.Config config; // 代理循环配置
    private final GoalExecutionPolicy goalPolicy; // 可选目标执行策略
    private final ModelClient executionClient; // 实际执行使用的模型客户端

    ExecutionRunContext(PreparedRunContext prepared, RunUsageAccumulator runUsage,
        AtomicReference<RunCompleted> lastCompleted, Consumer<SessionEvent> sink, ModelClient measuredMain,
        AgentLoop.Config config, GoalExecutionPolicy goalPolicy, ModelClient executionClient) {
        this.prepared = Checks.isNotNull(prepared, "prepared 不能为空");
        this.runUsage = Checks.isNotNull(runUsage, "runUsage 不能为空");
        this.lastCompleted = Checks.isNotNull(lastCompleted, "lastCompleted 不能为空");
        this.sink = Checks.isNotNull(sink, "sink 不能为空");
        this.measuredMain = Checks.isNotNull(measuredMain, "measuredMain 不能为空");
        this.config = Checks.isNotNull(config, "config 不能为空");
        this.goalPolicy = goalPolicy;
        this.executionClient = Checks.isNotNull(executionClient, "executionClient 不能为空");
    }
}
