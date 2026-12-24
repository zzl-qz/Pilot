package com.pilot.server.agent;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.permission.PermissionGate;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.server.run.TaskControlService;

/**
 * 一次请求准备好、还没进入主循环时的数据。既保留原对话，也保留本轮补过项目说明和技能的版本。
 */
record PreparedRunContext(List<Message> history, TaskControlService.TaskContract executionTask, boolean unattended,
    PlanSink planSink, AgentRunPreparation.PreparedRun prepared, PermissionGate sessionGate, ReadGuard readGuard,
    AtomicReference<AgentLoop> activeLoopRef, Consumer<AgentLoop> configurePreflight, List<Message> activatedHistory,
    Consumer<AgentLoop.Result> logPreflightTelemetry, Supplier<String> taskContextSource, RunUsageAccumulator runUsage,
    AtomicReference<RunCompleted> lastCompleted, Consumer<SessionEvent> sink) {
}
