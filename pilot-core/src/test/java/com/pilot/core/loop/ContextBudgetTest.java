package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.ContextCompacted;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.hook.Hooks;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelClientException;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.ModelUsage;
import com.pilot.core.model.RequestBudget;
import com.pilot.core.model.ToolDefinition;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.permission.PolicyPermissionGate;
import com.pilot.core.tool.ToolRegistry;

class ContextBudgetTest {

    @Test
    void hardDropAfterSuccessfulSummaryUsesTheNewBoundaryAndNeverTouchesThePendingBatch() {
        List<Message> history = toolHistory(10, 2_100);
        int observed = history.size();
        var pending = List.of(
            Message.assistant("",
                List.of(new ToolCall("a", "read_file", Map.of("path", "a")),
                    new ToolCall("b", "read_file", Map.of("path", "b")))),
            Message.tool("a", "a".repeat(5_100)), Message.tool("b", "b".repeat(5_100)),
            Message.toolImages("尚未观察", List.of()), Message.user("更正，只核对权限问题。"));
        history.addAll(pending);
        ModelClient summarizer = (request, tools) -> new ModelResponse("已读取早期文件。", List.of());
        ContextBudget budget = new ContextBudget(new ContextCompactor(summarizer, 2)::compact);
        List<SessionEvent> events = new ArrayList<>();

        assertTrue(budget.apply(history, 10_000, events::add, observed));

        assertFalse(events.isEmpty());
        assertEquals(pending, history.subList(history.size() - pending.size(), history.size()));
        RequestBudget.validateProtocol(history);
    }

    @Test
    void leavesHistoryAloneWellUnderBudget() {
        List<Message> messages = textHistory(3, 100);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, covered(5)));
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();

        boolean compacted = budget.apply(messages, 100_000, events::add);

        assertFalse(compacted);
        assertEquals(0, calls.get(), "没到水位不该花模型调用");
        assertTrue(events.isEmpty());
        assertEquals(7, messages.size());
    }

    @Test
    void keepsRecentFileTextUntilTheBudgetFills() {
        List<Message> messages = toolHistory(12, 2_000);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));

        boolean compacted = budget.apply(messages, 400_000, event -> {
        });

        assertFalse(compacted);
        assertEquals(0, calls.get());
        assertTrue(messages.stream().filter(message -> "tool".equals(message.role()))
            .allMatch(message -> message.content().length() == 2_000), "预算还充裕时，读过的文件必须留在上下文里");
    }

    @Test
    void compactsAndReportsWhenOverTheThreshold() {
        List<Message> messages = textHistory(4, 1_000);
        int before = ContextCompactor.totalChars(messages);
        // usage ≈ 0.90：越过预压缩水位，但没到强制档，只压一轮
        int limit = (int)(before / 0.90);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, covered(5)));
        ArrayList<SessionEvent> events = new ArrayList<SessionEvent>();

        boolean compacted = budget.apply(messages, limit, events::add);

        assertTrue(compacted);
        assertEquals(1, calls.get(), "越过水位应压一次");
        assertEquals(1, events.size());
        assertTrue(events.get(0) instanceof ContextCompacted);
    }

    /** 摘要没有收益时不要每步都重试：退避到上下文再涨 5% 之后。 */
    @Test
    void backsOffAfterAFruitlessCompaction() {
        List<Message> messages = textHistory(4, 1_000);
        int limit = (int)(ContextCompactor.totalChars(messages) / 0.90);
        AtomicInteger calls = new AtomicInteger();
        // covered == 0 表示压不动（摘要不比原文短、或模型失败）
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));

        boolean first = budget.apply(messages, limit, event -> {
        });
        assertFalse(first, "没有收益的压缩不算压缩");
        assertEquals(1, calls.get());

        boolean second = budget.apply(messages, limit, event -> {
        });
        assertFalse(second);
        assertEquals(1, calls.get(), "退避期间不应再调用摘要模型");
    }

    @Test
    void retriesAfterContextGrowsPastTheBackoffWatermark() {
        List<Message> messages = textHistory(4, 1_000);
        int limit = (int)(ContextCompactor.totalChars(messages) / 0.90);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));

        budget.apply(messages, limit, event -> {
        });
        assertEquals(1, calls.get());

        // 又读了一大段文件：上下文涨过退避水位，应该再试一次
        messages.add(Message.assistant("新读到的内容".repeat(2_000), List.of()));
        messages.add(Message.user("继续"));
        budget.apply(messages, limit, event -> {
        });

        assertEquals(2, calls.get(), "上下文继续增长后应重新尝试压缩");
    }

    @Test
    void opensCircuitAfterThreeFruitlessCompactions() {
        List<Message> messages = textHistory(4, 1_000);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));

        for (int attempt = 0; attempt < 3; attempt++) {
            int limit = (int)(ContextCompactor.totalChars(messages) / 0.90);
            budget.apply(messages, limit, event -> {
            });
            messages.add(Message.assistant("新内容".repeat(300), List.of()));
            messages.add(Message.user("新观察".repeat(300)));
        }
        assertEquals(3, calls.get());

        int limit = (int)(ContextCompactor.totalChars(messages) / 0.90);
        budget.apply(messages, limit, event -> {
        });

        assertEquals(3, calls.get(), "连续三次无收益后应熔断摘要请求");
    }

    @Test
    void opensCircuitAfterThreeRapidRefills() {
        List<Message> messages = textHistory(4, 1_000);
        int limit = (int)(ContextCompactor.totalChars(messages) / 0.90);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, covered(5)));

        budget.apply(messages, limit, event -> {
        });
        budget.apply(messages, limit, event -> {
        });
        budget.apply(messages, limit, event -> {
        });
        budget.apply(messages, limit, event -> {
        });

        assertEquals(3, calls.get(), "第三次快速回填后应停止继续摘要");
    }

    /** 摘要失败也必须有兜底，否则下一次请求直接超窗。 */
    @Test
    void hardDropsWhenCompactionIsNotEnough() {
        List<Message> messages = toolHistory(30, 8_000);
        ModelClient failing = (request, tools) -> {
            throw new ModelClientException("摘要模型挂了");
        };
        ContextBudget budget = new ContextBudget(new ContextCompactor(failing, 2)::compact);

        budget.apply(messages, 60_000, event -> {
        });

        assertTrue(ContextCompactor.totalChars(messages) <= 60_000,
            "兜底后应回到预算内，实际 " + ContextCompactor.totalChars(messages));
        assertEquals("system", messages.get(0).role());
        // 不花模型调用的第一层兜底确实执行过：旧工具输出被换成了占位符
        assertTrue(
            messages.stream()
                .anyMatch(message -> "tool".equals(message.role()) && message.content().startsWith("[旧工具输出已清理")),
            "摘要失败时应该先靠占位符把体积降下来");
    }

    /** 跨过预压线但本地清理压不回 90%：摘要压缩必须收到没被提前改写的热前缀。 */
    @Test
    void compactionSeesTheUntouchedPrefixWhenLocalCleanupCannotReachTheLine() {
        List<Message> messages = withToolOutputs(textHistory(6, 5_000), 3, 4_500);
        List<Message> snapshot = List.copyOf(messages);
        AtomicInteger calls = new AtomicInteger();
        List<List<Message>> compacted = new ArrayList<List<Message>>();
        ContextBudget budget = new ContextBudget((prefix, charBudget, tokenBudget) -> {
            calls.incrementAndGet();
            compacted.add(List.copyOf(prefix));
            return notCompacted();
        });
        int limit = (int)((ContextCompactor.estimateTokens(messages) + 4_000) / 0.92);

        budget.apply(messages, limit, 400_000, 4_000, event -> {
        }, messages.size());

        assertEquals(1, calls.get(), "压不回 90% 时应直接走摘要压缩");
        assertEquals(snapshot, compacted.get(0), "摘要压缩收到的前缀必须与原地改写前一致");
        assertEquals(snapshot, messages, "只读预演不能留下任何副作用");
    }

    /** 纯本地提取压缩没有摘要模型调用需要保前缀：应先跑第一/二层工具输出清理，避免残留大块旧输出。 */
    @Test
    void localCompactionDoesNotSkipPreCompactionToolOutputPruning() {
        List<Message> base = toolHistory(16, 7_000);
        for (int i = 0; i < 8; i++) {
            base.add(Message.assistant("a".repeat(12_000), List.of()));
            base.add(Message.user("u".repeat(12_000)));
        }
        int limit = (int)((ContextCompactor.estimateTokens(base) + 4_000) / 1.30);

        List<Message> modelModeMessages = new ArrayList<>(base);
        List<List<Message>> modelModeSeen = new ArrayList<>();
        new ContextBudget((prefix, charBudget, tokenBudget) -> {
            modelModeSeen.add(List.copyOf(prefix));
            return notCompacted();
        }).apply(modelModeMessages, limit, 500_000, 4_000, event -> {
        }, modelModeMessages.size(), true);
        assertEquals(1, modelModeSeen.size());
        assertTrue(
            modelModeSeen.getFirst().stream()
                .noneMatch(message -> "tool".equals(message.role()) && message.content().startsWith("[旧工具输出已清理")),
            "模型摘要模式压不回预压线时应保留热前缀给摘要请求");

        List<Message> localModeMessages = new ArrayList<>(base);
        List<List<Message>> localModeSeen = new ArrayList<>();
        new ContextBudget((prefix, charBudget, tokenBudget) -> {
            localModeSeen.add(List.copyOf(prefix));
            return notCompacted();
        }).apply(localModeMessages, limit, 500_000, 4_000, event -> {
        }, localModeMessages.size(), false);
        assertEquals(1, localModeSeen.size(), "本地清理后仍高于预压线时继续进入本地摘要压缩");
        assertTrue(
            localModeSeen.getFirst().stream()
                .anyMatch(message -> "tool".equals(message.role()) && message.content().startsWith("[旧工具输出已清理")),
            "本地压缩模式应先完成旧工具输出占位符清理");
    }

    /** 本地清理就能压回 90% 以下时先清理，省掉一次摘要模型调用。 */
    @Test
    void localCleanupAloneAvoidsTheCompactionCallWhenItCanReachTheLine() {
        List<Message> messages = toolHistory(12, 18_000);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));
        int limit = (int)((ContextCompactor.estimateTokens(messages) + 4_000) / 0.92);

        boolean compacted = budget.apply(messages, limit, 400_000, 4_000, event -> {
        }, messages.size());

        assertFalse(compacted);
        assertEquals(0, calls.get(), "本地清理够用时不该调用摘要模型");
        assertTrue(
            messages.stream()
                .anyMatch(message -> "tool".equals(message.role()) && message.content().startsWith("[旧工具输出已清理")),
            "旧的工具输出应被换成占位符");
        assertTrue(ContextBudget.usage(messages, 400_000, limit, 4_000) < 0.90, "清理后应压回预压线以下");
    }

    @Test
    void usageTakesTheFullerOfCharsAndTokens() {
        List<Message> ascii = List.of(Message.user("a".repeat(400)));
        List<Message> chinese = List.of(Message.user("中".repeat(400)));

        // 同样 400 字符：英文约 100 token，中文约 400 token。字符预算宽松时取 token 口径
        assertTrue(ContextBudget.usage(chinese, 10_000, 1_000) > ContextBudget.usage(ascii, 10_000, 1_000));
        // 字符预算更紧时取字符口径：两者字符数相同，占用也应该相同
        assertEquals(ContextBudget.usage(chinese, 1_000, 10_000), ContextBudget.usage(ascii, 1_000, 10_000));
    }

    @Test
    void englishLogsAtThirtyOnePercentTokenUsagePerformZeroRewrites() {
        List<Message> messages = toolHistory(20, 6_200);
        List<Message> snapshot = List.copyOf(messages);
        AtomicInteger calls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(calls, notCompacted()));

        boolean compacted = budget.apply(messages, 104_000, 400_000, 8_000, event -> {
        }, messages.size());

        assertFalse(compacted);
        assertEquals(0, calls.get());
        assertEquals(snapshot, messages, "英文长日志占 31% token 窗口时严禁提前改写任何旧消息");
    }

    @Test
    void mediumPressureReadSessionAtSeventyFivePercentStaysAppendOnly() {
        // 15 * 18k 英文代码 ≈ 67.5k token + 10k overhead ≈ 77.5k / 104k (74.5%)：
        // 未到 80% 清理线时保留全部已读工作集，避免刚准备编辑时被提前清掉触发重读循环。
        List<Message> messages = toolHistory(15, 18_000);
        List<Message> snapshot = List.copyOf(messages);
        ContextBudget budget = new ContextBudget(recording(new AtomicInteger(), notCompacted()));

        budget.apply(messages, 104_000, 400_000, 10_000, event -> {
        }, messages.size());

        assertEquals(snapshot, messages, "74.5% 占用下严禁提前清理刚读完的核心源码");
    }

    @Test
    void hysteresisCooldownKeepsAppendOnlyForSubsequentStepsAfterPrune() {
        List<Message> messages = toolHistory(17, 18_000);
        ContextBudget budget = new ContextBudget(recording(new AtomicInteger(), notCompacted()));
        // 首次越过 80%（17*18k = 306k 字符 ≈ 76.5k token；加 10k overhead ≈ 86.5k/104k = 83%）触发一次批量清理
        budget.apply(messages, 104_000, 400_000, 10_000, event -> {
        }, messages.size());
        List<Message> afterPrune = List.copyOf(messages);
        assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role()) && m.content().startsWith("[旧工具输出已清理")));

        // 一次清理腾出足够宽的只追加跑道：随后 8 步持续读取都不应再次改写历史前缀
        for (int step = 0; step < 8; step++) {
            int prefixLen = messages.size();
            List<Message> prefixBefore = List.copyOf(messages);
            messages.add(Message.assistant("s" + step, List.of(new ToolCall("n" + step, "read_file", Map.of()))));
            messages.add(Message.tool("n" + step, "a".repeat(8_000)));
            budget.apply(messages, 104_000, 400_000, 10_000, event -> {
            }, prefixLen);
            assertEquals(prefixBefore, messages.subList(0, prefixLen), "冷却期内第 " + step + " 步不应改写历史前缀");
        }
        assertFalse(afterPrune.isEmpty());
    }

    @Test
    void circuitOpenHardDropFreesHysteresisHeadroomSoNextStepsDoNotRewriteIndexOne() {
        List<Message> messages = textHistory(30, 4_000);
        ModelClient failing = (request, tools) -> {
            throw new ModelClientException("摘要挂了");
        };
        ContextBudget budget = new ContextBudget(new ContextCompactor(failing, 2)::compact);

        budget.apply(messages, 80_000, 200_000, 4_000, event -> {
        }, messages.size());
        Message indexOne = messages.get(1);
        assertTrue(indexOne.content().contains("已因上下文超限丢弃"), indexOne.content());
        assertTrue(indexOne.content().endsWith("</pilot_context_metadata>"), indexOne.content());

        for (int step = 0; step < 5; step++) {
            int observed = messages.size();
            messages.add(Message.assistant("next " + step, List.of(new ToolCall("k" + step, "read_file", Map.of()))));
            messages.add(Message.tool("k" + step, "b".repeat(2_000)));
            budget.apply(messages, 80_000, 200_000, 4_000, event -> {
            }, observed);
            assertEquals(indexOne, messages.get(1), "硬裁剪滞回后连续 5 步不应重写 messages[1]");
        }
    }

    @Test
    void pruneBoundaryAdvancesTruncateCooldownSoSubsequentTurnsDoNotDoubleBreakCache() {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("sys"));
        // 混合大工具输出与较近的 10k 工具输出，使 Tier 1 清理将水位压回 80% 以下
        for (int i = 0; i < 6; i++) {
            messages.add(Message.assistant("old " + i, List.of(new ToolCall("o" + i, "read_file", Map.of()))));
            messages.add(Message.tool("o" + i, "x".repeat(6_000)));
        }
        messages.add(Message.assistant("recent", List.of(new ToolCall("r1", "read_file", Map.of()))));
        messages.add(Message.tool("r1", "r".repeat(10_000)));
        ContextBudget budget = new ContextBudget(recording(new AtomicInteger(), notCompacted()));

        // charBudget = 55_000，当前约 46_000 (83.6%) 触发一次 Tier 1 清理
        budget.apply(messages, 55_000, 55_000, 0, event -> {
        }, messages.size());
        int prefixAfterPrune = messages.size();
        List<Message> snapshotAfterPrune = List.copyOf(messages);
        assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role()) && m.content().startsWith("[旧工具输出已清理")));

        // 随后增长跨过 86% 但仍在冷却步长内（且未触及 95% 硬保护线），不应触发 Tier 2 二次改写 r1
        int charsAfterPrune = ContextCompactor.totalChars(messages);
        int fill = Math.max(1_000, (int)(55_000 * 0.87) - charsAfterPrune);
        if (fill < (int)(55_000 * 0.15)) {
            messages.add(Message.assistant("follow", List.of()));
            messages.add(Message.user("u".repeat(fill)));
            budget.apply(messages, 55_000, 55_000, 0, event -> {
            }, prefixAfterPrune);
            assertEquals(snapshotAfterPrune, messages.subList(0, prefixAfterPrune),
                "同一冷却窗口内不应在 Tier 1 清理后再触发 Tier 2 二次改写前缀");
        }
    }

    @Test
    void largeWindowModelScalesCharGuardrailSoHalfFullJavaSessionNeverPrematurelyPrunesKvPrefix() {
        // 复现 batch1-java 第 53 轮：256k 上下文模型（inputBudget=216_000）+ 默认 400_000 字符上限，
        // 读入 ~340k 字符英文 Java 源码（约 ~95k-113k tokens，仅占 216k 窗口 ~52%）时严禁提前触发裁剪击穿 KV Cache！
        ModelCapacity largeWindow = ModelCapacity.of(256_000L, 32_000);
        ModelClient client = new ModelClient() {
            @Override
            public ModelCapacity capacity() {
                return largeWindow;
            }

            @Override
            public ModelResponse chat(List<Message> messages, List<ToolDefinition> tools) {
                return new ModelResponse("ok", List.of());
            }
        };
        ToolRegistry tools = new ToolRegistry();
        ToolExecutor executor = new ToolExecutor(tools, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), (c, r, ms) -> {
            }, Hooks.none());
        AgentLoop.Config config = new AgentLoop.Config(60, 0, 3, "sys", List::of, 400_000, false);
        LoopContextFitter fitter = new LoopContextFitter(client, tools, config, executor, new AtomicBoolean(true),
            new LoopContextFitter.Callbacks(Hooks::none, () -> "", (msgs, g) -> msgs));

        assertEquals(216_000, fitter.admissionLimit());
        assertEquals(864_000, fitter.effectiveCharLimit(), "216k token 窗口的字符护栏应至少匹配 4 倍字符/token，避免 52% 处误触发");

        List<Message> messages = toolHistory(19, 18_000); // ~342k ASCII 字符 ≈ 85.5k tokens + overhead (~40-52% of 216k)
        List<Message> snapshot = List.copyOf(messages);
        fitter.markObserved(messages.size());
        fitter.applyStepBudget(messages, ignored -> {
        });

        assertEquals(snapshot, messages, "256k 窗口在 ~52% 占用下严禁改写任何历史前缀以保护 KV Cache");

        // 小测试预算（如 14_000）仍严格遵守原配置字符上限，不受大窗口自动扩展影响
        AgentLoop.Config smallConfig = new AgentLoop.Config(10, 0, 3, "sys", List::of, 14_000, false);
        LoopContextFitter smallFitter = new LoopContextFitter(client, tools, smallConfig, executor,
            new AtomicBoolean(false), new LoopContextFitter.Callbacks(Hooks::none, () -> "", (msgs, g) -> msgs));
        assertEquals(14_000, smallFitter.effectiveCharLimit());
    }

    @Test
    void tokenScaleCalibratedByEndpointUsageAvoidsPrematureCacheInvalidation() {
        List<Message> messages = toolHistory(16, 16_000);
        List<Message> snapshot = List.copyOf(messages);
        int rawTokens = ContextCompactor.estimateTokens(messages);
        // 原始估算占预算 86%（高于 82% PRUNE_RATIO），但端点实测仅占估算的 80%（真实占比 68.8% < 82%）
        int tokenBudget = (int)(rawTokens / 0.86);

        ContextBudget calibrated = new ContextBudget((prefix, charBudget, tokBudget) -> notCompacted());
        calibrated.setTokenScale(0.80);
        calibrated.apply(messages, tokenBudget, 800_000, 0, ignored -> {
        }, messages.size());
        assertEquals(snapshot, messages, "端点实测校准后真实水位低于 82%，不应提前清理旧工具输出破坏 KV 缓存");

        // 端点实际 token 高于估算（1.25x）时，真实水位 107.5% 应及时触发本地清理防超限
        ContextBudget defensive = new ContextBudget((prefix, charBudget, tokBudget) -> notCompacted());
        defensive.setTokenScale(1.25);
        defensive.apply(messages, tokenBudget, 800_000, 0, ignored -> {
        }, messages.size());
        assertTrue(
            messages.stream()
                .anyMatch(message -> "tool".equals(message.role()) && message.content().startsWith("[旧工具输出已清理")),
            "端点实测高于估算时应按校准后水位及时清理旧工具输出");
    }

    @Test
    void fitterCalibratesTokenScaleFromExactUsageAndResetsOnNewRun() {
        ModelClient client = (request, tools) -> new ModelResponse("ok", List.of());
        ToolRegistry tools = new ToolRegistry();
        ToolExecutor executor = new ToolExecutor(tools, new PolicyPermissionGate(PermissionMode.AUTO),
            ApprovalBroker.denyAll(), (c, r, ms) -> {
            }, Hooks.none());
        AgentLoop.Config config = new AgentLoop.Config(60, 0, 3, "sys", List::of, 400_000, false);
        LoopContextFitter fitter = new LoopContextFitter(client, tools, config, executor, new AtomicBoolean(true),
            new LoopContextFitter.Callbacks(Hooks::none, () -> "", (msgs, g) -> msgs));

        // 非精确或极小估算不校准
        fitter.recordObservedUsage(10_000, new ModelUsage(8_000, 100, 0, 0, 0, false));
        assertEquals(1.0, fitter.tokenScale(), 1e-6);
        fitter.recordObservedUsage(500, new ModelUsage(400, 50, 0, 0, 0, true));
        assertEquals(1.0, fitter.tokenScale(), 1e-6);

        // 首次精确观测（真实 / 估算 = 0.80）直接生效，极端偏低值夹取至 MIN_TOKEN_SCALE (0.68)
        fitter.recordObservedUsage(12_000, new ModelUsage(9_600, 120, 0, 0, 0, true));
        assertEquals(0.80, fitter.tokenScale(), 1e-6);
        fitter.recordObservedUsage(50_000, new ModelUsage(10_000, 120, 0, 0, 0, true));
        assertTrue(fitter.tokenScale() >= ContextBudget.MIN_TOKEN_SCALE && fitter.tokenScale() < 0.80);

        // 新一轮 seedObserved 重置校准系数
        fitter.seedObserved(List.of(Message.system("sys"), Message.user("hi")), false);
        assertEquals(1.0, fitter.tokenScale(), 1e-6);

        // 单次代理计费异常偏高（1.5x）时应从 1.0 平滑上调，不直接跃迁到上限压垮工作集
        fitter.recordObservedUsage(20_000, new ModelUsage(30_000, 100, 0, 0, 0, true));
        assertTrue(fitter.tokenScale() > 1.0 && fitter.tokenScale() <= 1.12, "单次偏高尖峰应平滑上调，实际 " + fitter.tokenScale());

        // assessBudget 必须与 RequestBudget.enforce 保持严格同口径，防止放行后被发送前硬门禁直接抛 CONTEXT_TOO_LARGE
        fitter.seedObserved(List.of(Message.system("sys"), Message.user("hi")), false);
        fitter.recordObservedUsage(20_000, new ModelUsage(16_000, 100, 0, 0, 0, true));
        assertEquals(0.80, fitter.tokenScale(), 1e-6);
        List<Message> large = toolHistory(6, 12_000);
        var admission = fitter.assessBudget(large);
        var wireBudget =
            RequestBudget.assessRequest(large, tools.definitions(), fitter.contextLimit(), client.capacity());
        assertEquals(wireBudget.estimatedInputTokens(), admission.estimatedInputTokens(),
            "assessBudget 必须与 RequestBudget 硬门禁保持同口径，避免放行后触发 BudgetExceeded");
    }

    @Test
    void warmPrefixCacheStaysAppendOnlyBelowPreCompactLineAndCompactsCleanlyWithoutMidRunMutation() {
        List<Message> messages = toolHistory(17, 18_000);
        List<Message> snapshot = List.copyOf(messages);
        AtomicInteger compactCalls = new AtomicInteger();
        ContextBudget budget = new ContextBudget(recording(compactCalls, covered(6)));

        // ~83% 占用（已越过 82% PRUNE_RATIO，但低于 90% PRE_COMPACT_RATIO）：热前缀缓存下必须严格保持只追加，禁止原地改写旧消息
        budget.setWarmPrefixCache(true);
        boolean compactedBelow = budget.apply(messages, 104_000, 400_000, 10_000, ignored -> {
        }, messages.size(), true);
        assertFalse(compactedBelow);
        assertEquals(0, compactCalls.get());
        assertEquals(snapshot, messages, "热前缀缓存命中时在 90% 预压线前严禁原地改写旧工具输出");

        // 跨过 90% 预压线：直接走一次干净的摘要压缩，不在摘要前用本地清理先击穿前缀
        int limitAt92 = (int)((ContextCompactor.estimateTokens(messages) + 10_000) / 0.92);
        List<List<Message>> seenPrefix = new ArrayList<>();
        ContextBudget compacting = new ContextBudget((prefix, charBudget, tokenBudget) -> {
            seenPrefix.add(List.copyOf(prefix));
            return covered(6);
        });
        compacting.setWarmPrefixCache(true);
        boolean compacted = compacting.apply(messages, limitAt92, 400_000, 10_000, ignored -> {
        }, messages.size(), true);
        assertTrue(compacted);
        assertEquals(1, seenPrefix.size());
        assertEquals(snapshot, seenPrefix.getFirst(), "热前缀压缩必须把未改动的原始前缀交给摘要调用以复用 KV 缓存");
    }

    /** 纯文本历史：prune / truncate 只处理 tool 消息，这里可以精确控制水位。 */
    private static List<Message> textHistory(int groups, int chars) {
        ArrayList<Message> messages = new ArrayList<Message>();
        messages.add(Message.system("sys"));
        for (int i = 0; i < groups; i++) {
            messages.add(Message.assistant("a".repeat(chars), List.of()));
            messages.add(Message.user("u".repeat(chars)));
        }
        return messages;
    }

    private static List<Message> toolHistory(int groups, int charsPerTool) {
        ArrayList<Message> messages = new ArrayList<Message>();
        messages.add(Message.system("sys"));
        for (int i = 0; i < groups; i++) {
            messages.add(
                Message.assistant("step " + i, List.of(new ToolCall("c" + i, "read_file", Map.of("path", "f" + i)))));
            messages.add(Message.tool("c" + i, "x".repeat(charsPerTool)));
        }
        return messages;
    }

    /** 在既有纯文本历史上追加一批工具输出：清理窗口还没轮到它们时，本地清理省不下体积。 */
    private static List<Message> withToolOutputs(List<Message> messages, int groups, int charsPerTool) {
        ArrayList<Message> appended = new ArrayList<Message>(messages);
        for (int i = 0; i < groups; i++) {
            appended.add(
                Message.assistant("read " + i, List.of(new ToolCall("t" + i, "read_file", Map.of("path", "g" + i)))));
            appended.add(Message.tool("t" + i, "y".repeat(charsPerTool)));
        }
        return appended;
    }

    private static ContextCompactor.Outcome covered(int messages) {
        return new ContextCompactor.Outcome(messages, 12_000, 8_000, "交接摘要");
    }

    private static ContextCompactor.Outcome notCompacted() {
        return new ContextCompactor.Outcome(0, 12_000, 12_000, "");
    }

    private static ContextBudget.Compactor recording(AtomicInteger calls, ContextCompactor.Outcome outcome) {
        return (messages, charBudget, tokenBudget) -> {
            calls.incrementAndGet();
            return outcome;
        };
    }
}
