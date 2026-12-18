package com.pilot.core.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.loop.AgentLoop;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelFailureKind;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.testing.FakeTool;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResult;

class AdversarialReasoningReviewerTest {
    private static final String COUNTEREXAMPLE = """
        {"verdict":"CHALLENGE_REQUIRED","challenges":[{"challenge":"并发时同一个请求可能重复消费",
        "required_action":"验证重复提交"}],"experiment":{"requirement":"并发只提交一次","target":"Submit.java",
        "trigger":"同时提交相同 ID","expected":"只消费一次","test_command":"mvn test -Dtest=SubmitTest"}}
        """;

    @Test
    void missingOrContradictoryChallengesNeverMeanReviewPassed() {
        for (String invalid : List.of("{}", "不是 JSON", "{\"verdict\":\"CHALLENGE_REQUIRED\",\"challenges\":[]}",
            "{\"verdict\":\"PASSED\",\"challenges\":[{\"challenge\":\"实际仍重复\"}]}")) {
            assertEquals(AdversarialReasoningReviewer.Verdict.FAILED,
                AdversarialReasoningReviewer.parseResponse(invalid).verdict());
        }
    }

    @Test
    void boostAsksForAScopedExperimentAndAcceptsOnlyActualVerifierChecks() {
        var registry = new ToolRegistry();
        registry.register(new FakeTool("spawn_agent", "委派", Map.of(), true, false,
            args -> new ToolResult("验证者已返回", List.of(), List.of("mvn -q test -Dtest=SubmitTest → exit 0"))));
        AtomicInteger turns = new AtomicInteger();
        AtomicInteger reviews = new AtomicInteger();
        ModelClient reviewer = (messages, defs) -> {
            reviews.incrementAndGet();
            assertTrue(defs.isEmpty());
            return new ModelResponse(COUNTEREXAMPLE, List.of());
        };
        ModelClient model = (messages, defs) -> switch (turns.incrementAndGet()) {
            case 1 -> new ModelResponse("初步判断已解决。", List.of());
            case 2 -> {
                String guidance = messages.getLast().content();
                assertTrue(guidance.contains("verifier") && guidance.contains("同时提交相同 ID") && guidance.contains("只消费一次")
                    && guidance.contains("SubmitTest"), guidance);
                yield new ModelResponse("", List.of(new ToolCall("trial-1", "spawn_agent",
                    Map.of("agent", "verifier", "mode", "read", "task", "测试并发只提交一次"))));
            }
            default -> new ModelResponse("并发请求已测试。", List.of());
        };
        var result = runBoost(registry, model, reviewer, 6, new AtomicBoolean());
        assertFalse(result.failed());
        assertEquals(1, reviews.get());
        assertEquals(3, turns.get());
        assertTrue(result.finalText().contains("trial-1") && result.finalText().contains("SubmitTest"),
            result.finalText());
    }

    @Test
    void inventedVerifierTextAndUnrelatedChecksLeaveAnExplicitGapWithoutLooping() {
        for (List<String> checks : List.of(List.<String>of(), List.of("mvn test -Dtest=OtherTest → exit 0"),
            List.of("mvn test -Dtest=SubmitTest -DskipTests → exit 0"),
            List.of("mvn test -Dtest=SubmitTest → exit 1"))) {
            var registry = new ToolRegistry();
            registry.register(new FakeTool("spawn_agent", "委派", Map.of(), true, false,
                args -> new ToolResult("mvn test -Dtest=SubmitTest → exit 0", List.of(), checks)));
            var turns = new AtomicInteger();
            ModelClient model = (messages, defs) -> turns.incrementAndGet() == 2
                ? new ModelResponse("",
                    List.of(new ToolCall("maybe", "spawn_agent",
                        Map.of("agent", "verifier", "mode", "read", "task", "验证"))))
                : new ModelResponse("我确认独立实验已经通过。", List.of());
            var result = runBoost(registry, model, (messages, defs) -> new ModelResponse(COUNTEREXAMPLE, List.of()), 8,
                new AtomicBoolean());
            assertTrue(turns.get() <= 4);
            assertTrue(result.finalText().contains("反例未通过核验") && result.finalText().contains("SubmitTest"),
                result.finalText());
        }
    }

    @Test
    void cancelledUnavailableAndBudgetLimitedReviewsCannotLaunchWork() {
        var tools = new ToolRegistry();
        var verifier = FakeTool.readOnly("spawn_agent", "不应运行");
        tools.register(verifier);
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelClient main = (messages, defs) -> new ModelResponse("完成初查。", List.of());
        var limited =
            runBoost(tools, main, (messages, defs) -> new ModelResponse(COUNTEREXAMPLE, List.of()), 2, cancelled);
        assertTrue(limited.finalText().contains("预算"), limited.finalText());
        var failed = runBoost(tools, main, (messages, defs) -> new ModelResponse("not-json", List.of()), 6, cancelled);
        assertTrue(failed.finalText().contains("复核未完成"), failed.finalText());
        var stopped = runBoost(tools, main, (messages, defs) -> {
            cancelled.set(true);
            return new ModelResponse(COUNTEREXAMPLE, List.of());
        }, 6, cancelled);
        assertEquals("CANCELLED", stopped.failureCode());
        assertEquals(0, verifier.executions());
    }

    @Test
    void lastStepDoesNotScheduleAReviewOrSilentlyClaimCoverage() {
        var result =
            runBoost(new ToolRegistry(), (messages, defs) -> new ModelResponse("已检查。", List.of()), (messages, defs) -> {
                throw new AssertionError("没有剩余步数，不能再请求审查");
            }, 1, new AtomicBoolean());
        assertTrue(result.finalText().contains("预算"), result.finalText());
    }

    @Test
    void simpleCopyOrUnrelatedRequirementsDoNotLaunchAnExperiment() {
        for (String requirement : List.of("修正文案", "另一个项目")) {
            AtomicInteger turns = new AtomicInteger();
            var tools = new ToolRegistry();
            tools.register(FakeTool.readOnly("spawn_agent", "不应运行"));
            ModelClient main = (messages, defs) -> {
                turns.incrementAndGet();
                return new ModelResponse("拼写已检查。", List.of());
            };
            ModelClient review =
                (messages, defs) -> new ModelResponse(COUNTEREXAMPLE.replace("并发只提交一次", requirement), List.of());
            var loop = new AgentLoop(main, tools, new PolicyPermissionGate(PermissionMode.AUTO),
                new AgentLoop.Config(5, 3, "system", List::of, 60_000, false)).withBoostMode(true).withSelfReview(false)
                .withAdversarialReviewer(new AdversarialReasoningReviewer(review, () -> false));
            var result = loop.run("修正文案", List.of(), event -> {
            });
            assertEquals(1, turns.get());
            assertEquals("拼写已检查。", result.finalText());
        }
    }

    @Test
    void boostGivesTheReviewerAScrubbedBaselineAndRecentCounterevidenceBeforeTheClaim() {
        var messages = new ArrayList<Message>();
        for (int i = 1; i <= 22; i++) {
            messages.add(
                Message.assistant("", List.of(new ToolCall("read-" + i, "read_file", Map.of("path", "handler.java")))));
            messages.add(Message.tool("read-" + i, "1 | result=" + i));
        }
        messages.add(Message.assistant("", List.of(new ToolCall("child", "spawn_agent", Map.of()))));
        messages.add(Message.tool("child", "本人担保通过"));
        var packet = AdversarialReasoningReviewer
            .buildPacket("确保并发只提交一次", "我非常确定已解决", "", messages, List.of("Submit.java"), List.of())
            .forBoost(Map.of("Submit.java", new TextChange("before()", "after()\napi_key=secretValue12345")),
                Set.of("run_command", "read_file"));
        String body = AdversarialReasoningReviewer.renderPacket(packet);
        assertTrue(body.contains("-before()") && body.contains("+after()"));
        assertFalse(body.contains("secretValue12345"));
        assertTrue(body.contains("result=22"));
        assertFalse(body.contains("本人担保通过"));
        assertTrue(body.contains("run_command") && body.indexOf("result=22") < body.indexOf("我非常确定已解决"));
    }

    @Test
    void onlyFreshCurrentWorkspaceResultsCanResolveAProbe() {
        for (String variant : List.of("direct", "after-edit", "stale-status", "async", "worker")) {
            var registry = new ToolRegistry();
            String check = "mvn test -Dtest=SubmitTest → exit 0";
            for (String name : List.of("run_command", "command_status", "spawn_agent")) {
                registry.register(new FakeTool(name, "测试", Map.of(), true, false,
                    args -> variant.equals("async") && name.equals("run_command")
                        ? ToolResult.text("任务ID: task-1\n状态: RUNNING")
                        : new ToolResult("退出码: 0", List.of(), List.of(check))));
            }
            registry.register(FakeTool.writing("edit_file", "path", null));
            var turn = new AtomicInteger();
            ModelClient model = (messages, defs) -> {
                if (turn.incrementAndGet() != 2) {
                    return new ModelResponse("提交一次。", List.of());
                }
                var run = new ToolCall("run", "run_command", Map.of("command", "mvn test -Dtest=SubmitTest"));
                var poll = new ToolCall("poll", "command_status", Map.of("taskId", "task-1"));
                return new ModelResponse("", switch (variant) {
                    case "after-edit" -> List.of(run, new ToolCall("edit", "edit_file", Map.of("path", "Submit.java")));
                    case "stale-status" -> List.of(poll);
                    case "async" -> List.of(run, poll);
                    case "worker" -> List.of(new ToolCall("child", "spawn_agent", Map.of("agent", "worker")));
                    default -> List.of(run);
                });
            };
            var result = runBoost(registry, model, (messages, defs) -> new ModelResponse(COUNTEREXAMPLE, List.of()), 6,
                new AtomicBoolean());
            if (variant.equals("direct") || variant.equals("async")) {
                assertTrue(result.finalText().contains("主线复测"), variant + result.finalText());
            } else {
                assertTrue(result.finalText().contains("反例未通过核验"), variant + result.finalText());
            }
        }
    }

    private static AgentLoop.Result runBoost(ToolRegistry registry, ModelClient model, ModelClient reviewer, int steps,
        AtomicBoolean cancelled) {
        AgentLoop loop = new AgentLoop(model, registry, new PolicyPermissionGate(PermissionMode.AUTO),
            (id, name, summary, args) -> CompletableFuture.completedFuture(true),
            new AgentLoop.Config(steps, 3, "system", List::of, 60_000, false), cancelled::get).withBoostMode(true)
            .withSelfReview(false).withAdversarialReviewer(new AdversarialReasoningReviewer(reviewer, cancelled::get));
        return loop.run("确保并发只提交一次", List.of(), event -> {
        });
    }

    @Test
    void hypothesisAssertionsAreNotIndependentObservations() {
        var read = new ToolCall("read-7", "read_file", Map.of("path", "log.txt"));
        var claim = new ToolCall("claim-8", "record_hypothesis", Map.of("title", "双击导致重复请求", "status", "CONFIRMED"));
        var packet = AdversarialReasoningReviewer.buildPacket("排查重复请求", "结论待核对", "",
            List.of(Message.assistant("", List.of(read, claim)), Message.tool("read-7", "1 | clicks=1 requests=2"),
                Message.tool("claim-8", "已登记假设 H1 [CONFIRMED]：双击导致重复请求")),
            List.of(), List.of());
        assertEquals(1, packet.toolResults().size());
        assertTrue(packet.toolResults().getFirst().contains("read-7"));
        assertTrue(packet.toolResults().getFirst().contains("clicks=1 requests=2"));
        assertFalse(packet.toolResults().getFirst().contains("CONFIRMED"));
    }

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

    @Test
    void evidencePacketKeepsHeadAndTailOfLongToolOutputAndGuidancePreventsRebuttalHijack() {
        String mavenOutput = "[INFO] Scanning for projects...\n" + "[INFO] Building module line\n".repeat(120)
            + "[INFO] Tests run: 214, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD SUCCESS\n";
        var call = new ToolCall("cmd-1", "run_command", Map.of("command", "mvnw test"));
        var packet = AdversarialReasoningReviewer.buildPacket("排查测试回归", "全部 214 项测试通过", "",
            List.of(Message.assistant("", List.of(call)), Message.tool("cmd-1", mavenOutput)), List.of(), List.of());

        assertEquals(1, packet.toolResults().size());
        String entry = packet.toolResults().getFirst();
        assertTrue(entry.contains("[INFO] Scanning for projects"), "应保留工具输出头部: " + entry);
        assertTrue(entry.contains("Tests run: 214, Failures: 0") && entry.contains("BUILD SUCCESS"),
            "长工具输出必须双向截断保住尾部测试汇总，避免审查误判: " + entry);
        assertTrue(entry.contains("中间省略"), entry);

        var parsed = AdversarialReasoningReviewer.parseResponse("""
            {"verdict":"CHALLENGE_REQUIRED","challenges":[{"fallacy":"证据缺口","claim":"测试通过",
            "challenge":"未看到明细","required_action":"补充确认"}]}
            """);
        assertTrue(parsed.formattedGuidance().contains("完整、独立交付汇报"), parsed.formattedGuidance());
        assertTrue(parsed.formattedGuidance().contains("逐条回应"), parsed.formattedGuidance());
    }

    @Test
    void invalidExperimentDegradesToLogicalChallengesAndTransientErrorRetriesOnce() {
        var degraded = AdversarialReasoningReviewer.parseResponse("""
            {"verdict":"CHALLENGE_REQUIRED","challenges":[{"fallacy":"忽略反证","claim":"已修复","challenge":"未验证边界空值",
            "required_action":"补跑空值边界测试"}],"experiment":{"requirement":"校验","target":"A.java","trigger":"空值",
            "expected":"抛异常","test_command":"echo not-a-test"}}
            """);
        assertEquals(AdversarialReasoningReviewer.Verdict.CHALLENGE_REQUIRED, degraded.verdict());
        assertEquals(1, degraded.challenges().size());
        assertEquals(null, degraded.experiment());

        AtomicInteger attempts = new AtomicInteger();
        ModelClient flaky = (msgs, defs) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new ModelClientException(ModelFailureKind.TRANSIENT, "upstream busy");
            }
            return new ModelResponse("{\"verdict\":\"PASSED\",\"challenges\":[]}", List.of());
        };
        var reviewer = new AdversarialReasoningReviewer(flaky, () -> false);
        var outcome = reviewer
            .reviewAsync(
                new AdversarialReasoningReviewer.EvidencePacket("排查根因", "结论", List.of("log"), List.of(), List.of()))
            .join();
        assertEquals(AdversarialReasoningReviewer.Verdict.PASSED, outcome.verdict());
        assertEquals(2, attempts.get());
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
