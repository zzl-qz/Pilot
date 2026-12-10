package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolNames;

class PhaseRoutingModelClientTest {

    @Test
    void routesPlanningToExecutionAndEscalatesBackToPlannerWhenStuckOrFailing() {
        List<String> calls = new ArrayList<>();
        ModelClient planner = (messages, tools) -> {
            calls.add("planner");
            return new ModelResponse("plan", List.of(), null, null, null);
        };
        ModelClient executor = (messages, tools) -> {
            calls.add("executor");
            return new ModelResponse("exec", List.of(), null, null, null);
        };

        PhaseRoutingModelClient router = new PhaseRoutingModelClient(planner, executor);
        assertEquals(PhaseRoutingModelClient.Phase.PLANNING, router.currentPhase());

        // 1. 初始规划回合走强推理规划模型
        router.chat(List.of(Message.user("实现新模块")), List.of());
        assertEquals(List.of("planner"), calls);

        // 2. 仅调用 update_plan 仍处于规划审批期，不提前切走；确认后开始改代码（hasCodeChange=true）才切换到轻快执行模型
        router.onToolOutcome(ToolNames.UPDATE_PLAN, false, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.PLANNING, router.currentPhase());
        router.onToolOutcome(ToolNames.EDIT_FILE, false, true, false);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());
        router.chat(List.of(Message.user("继续")), List.of());
        assertEquals(List.of("planner", "executor"), calls);

        // 3. 执行阶段连续两次工具失败 -> 自动把控制权交回规划模型
        router.onToolOutcome(ToolNames.EDIT_FILE, true, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());
        router.onToolOutcome(ToolNames.EDIT_FILE, true, false, false);
        assertEquals(PhaseRoutingModelClient.Phase.REPLAN, router.currentPhase());
        assertEquals(1, router.escalationCount());

        // 4. 规划模型执行一轮重规划后自动交还执行模型
        router.chat(List.of(Message.user("重规划")), List.of());
        assertEquals(List.of("planner", "executor", "planner"), calls);
        assertEquals(PhaseRoutingModelClient.Phase.EXECUTION, router.currentPhase());

        // 5. 构建/测试验证失败 -> 立即交回规划模型诊断
        router.onToolOutcome(ToolNames.RUN_COMMAND, true, false, true);
        assertEquals(PhaseRoutingModelClient.Phase.REPLAN, router.currentPhase());
        assertEquals(2, router.escalationCount());
        router.chat(List.of(Message.user("分析测试失败")), List.of());
        assertEquals(List.of("planner", "executor", "planner", "planner"), calls);
        assertTrue(router.transitions().size() >= 4);
    }
}
