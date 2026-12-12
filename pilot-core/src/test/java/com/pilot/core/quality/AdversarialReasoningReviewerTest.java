package com.pilot.core.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;

class AdversarialReasoningReviewerTest {

    @Test
    void triggersOnComplexDebuggingArchitectureAndProdIncidentNotSimpleQa() {
        String longAnswer = "经过日志与线程栈分析，我们定位到连接池耗尽发生在下游回调超时之后，同时建议重构异步回调队列，拆出隔离线程池并增加背压指标监控。".repeat(3);
        assertTrue(AdversarialReasoningReviewer.shouldReview("排查线上支付服务偶发死锁与超时根因", 2, longAnswer));
        assertTrue(AdversarialReasoningReviewer.shouldReview("架构决策：是否把同步订单流改造成事件驱动架构", 0, longAnswer));
        assertFalse(AdversarialReasoningReviewer.shouldReview("把按钮颜色改成蓝色", 1, "已把按钮颜色改成蓝色。"));
        String genericResearchAnswer = "当前项目模块结构清晰，前后端通过本地接口通信并支持多会话管理。".repeat(25);
        assertFalse(AdversarialReasoningReviewer.shouldReview("介绍一下这个仓库的大致结构", 12, genericResearchAnswer),
            "普通只读问答达到 12 次工具时不应过度触发额外对抗审查");
        assertTrue(AdversarialReasoningReviewer.shouldReview("介绍一下这个仓库的大致结构", 20, genericResearchAnswer),
            "超长深度调研（20+ 次工具）仍保留兜底对抗审查");
    }

    @Test
    void skipsAdversarialReviewForRoutineVcsTasksEvenWithManyToolCalls() {
        String longAnswer = "已按功能拆分为 4 个清晰提交并完成本地推送与远端分支同步校验，当前工作区干净。".repeat(20);
        assertTrue(longAnswer.length() >= 600);
        assertFalse(AdversarialReasoningReviewer.shouldReview("把代码按照功能提交推送一下", 30, longAnswer));
        assertFalse(
            AdversarialReasoningReviewer.shouldReview("git commit and push changes by feature", 25, longAnswer));
        assertTrue(AdversarialReasoningReviewer.shouldReview("排查线上死锁后修复并提交代码", 3, longAnswer));
    }

    @Test
    void runsAsyncWithCleanContextAndForcesMainAgentToRespondToLogicalChallenges() {
        AtomicReference<List<Message>> reviewerInput = new AtomicReference<>();
        AtomicReference<String> reviewerThreadName = new AtomicReference<>();
        ModelClient reviewerModel = (List<Message> messages, List<ToolDefinition> defs) -> {
            reviewerInput.set(messages);
            reviewerThreadName.set(Thread.currentThread().getName());
            return new ModelResponse("""
                {
                  "verdict": "CHALLENGE_REQUIRED",
                  "challenges": [
                    {
                      "fallacy": "相关性当因果",
                      "claim": "Redis 重启导致订单超时",
                      "challenge": "工具结果显示数据库慢查询 12s 早在 Redis 重启前 3 分钟就已经发生，属于忽略反证且混淆相关与因果。",
                      "required_action": "请结合数据库慢查询时间线重新核对根因，不能仅凭时间接近归咎于 Redis。"
                    }
                  ]
                }
                """, List.of());
        };

        ToolRegistry tools = new ToolRegistry();
        tools.register(fakeLogReaderTool());

        AtomicInteger mainTurns = new AtomicInteger();
        ModelClient mainModel = (List<Message> messages, List<ToolDefinition> defs) -> {
            int turn = mainTurns.incrementAndGet();
            if (turn == 1) {
                return new ModelResponse("先查数据库日志",
                    List.of(new ToolCall("t1", "read_file", Map.of("path", "logs/db.log")),
                        new ToolCall("t2", "read_file", Map.of("path", "logs/redis.log"))));
            }
            if (turn == 2) {
                return new ModelResponse(
                    "经过线上日志排查，我判断本次生产超时事故的根因是 10:03:05 的 Redis 重连抖动引发了整条订单链路阻塞，建议直接调大 Redis 连接超时与重连重试次数即可彻底解决本次问题，无需调整数据库侧索引或锁粒度。"
                        .repeat(2),
                    List.of(), null, ModelResponse.FinishReason.STOP, "看到 redis reconnect 日志，直接归因为 Redis 问题");
            }
            assertTrue(
                messages.stream()
                    .anyMatch(m -> m.content().contains("【对抗性审查质疑】") && m.content().contains("相关性当因果")
                        && m.content().contains("用户看不到") && m.content().contains("上一版说错了")),
                "主 Agent 必须收到对抗性审查质疑且明确禁止暴露内部审稿草稿话术");
            return new ModelResponse(
                "回应质疑并修正根因：核对时间线后确认 10:00:01 的 orders_table 锁等待慢查询（12.4s）早于 Redis 重连 3 分钟，真正根因是数据库锁竞争而非 Redis。",
                List.of());
        };

        List<Message> priorHistory = List.of(Message.user("SECRET_PRIOR_CONVERSATION_TOKEN_DO_NOT_LEAK"),
            Message.assistant("旧对话历史不应被审查 Agent 继承", List.of()));

        AgentLoop loop = new AgentLoop(mainModel, tools, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, s, a) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(8, 3, 5, "MAIN_SYSTEM_PROMPT_PRIVATE", List::of, 60_000, false))
            .withReadOnlySession(true).withSelfReview(false)
            .withAdversarialReviewer(new AdversarialReasoningReviewer(reviewerModel, () -> false));

        AgentLoop.Result result = loop.run("排查线上生产事故的超时根因", priorHistory, event -> {
        });

        assertEquals(3, mainTurns.get(), "收到质疑后主 Agent 必须再执行一轮回应/修正，且最多质疑 1 轮防止死循环");
        assertTrue(result.finalText().contains("数据库锁竞争"), result.finalText());
        assertTrue(reviewerThreadName.get() != null && reviewerThreadName.get().startsWith("pilot-adversarial-review-"),
            "审查 Agent 应在独立异步虚拟线程上执行：" + reviewerThreadName.get());
        assertEquals(2, reviewerInput.get().size(), "审查 Agent 仅接收独立系统提示 + 客观证据包");
        String reviewerPayload = reviewerInput.get().get(1).content();
        assertFalse(reviewerPayload.contains("SECRET_PRIOR_CONVERSATION_TOKEN_DO_NOT_LEAK"), "审查 Agent 严禁继承主对话历史");
        assertTrue(reviewerPayload.contains("slow query 12400ms"), "审查 Agent 必须收到客观工具结果");
        assertTrue(reviewerPayload.contains("Redis 重连抖动"), "审查 Agent 必须收到主 Agent 推理/结论摘要");
    }

    @Test
    void reviewerFailureFailsOpenWithoutBlockingMainAgent() {
        ModelClient brokenReviewer = (messages, defs) -> {
            throw new IllegalStateException("upstream 503");
        };
        AdversarialReasoningReviewer reviewer = new AdversarialReasoningReviewer(brokenReviewer, () -> false);
        var outcome = reviewer
            .reviewAsync(
                new AdversarialReasoningReviewer.EvidencePacket("排查死锁", "结论", List.of("stack"), List.of(), List.of()))
            .join();
        assertEquals(AdversarialReasoningReviewer.Verdict.FAILED, outcome.verdict());
    }

    private static Tool fakeLogReaderTool() {
        return new Tool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "读日志";
            }

            @Override
            public Map<String, Object> parameters() {
                return Map.of("type", "object");
            }

            @Override
            public boolean readOnly() {
                return true;
            }

            @Override
            public String execute(Map<String, Object> args) {
                String path = String.valueOf(args.getOrDefault("path", ""));
                if (path.contains("db")) {
                    return "10:00:01 WARN slow query 12400ms on orders_table (lock wait)";
                }
                return "10:03:05 INFO redis reconnect completed in 80ms";
            }
        };
    }
}
