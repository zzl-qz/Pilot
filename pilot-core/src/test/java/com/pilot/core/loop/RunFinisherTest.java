package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;

class RunFinisherTest {

    @Test
    void haltSummaryNeverAppendsRawShellCommandsOrFileWallToMarkdown() {
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<String> emittedFinal = new AtomicReference<>();
        RunFinisher finisher = finisher(emittedFinal);
        List<String> checks = List.of("lsof -i :5185 → exit 1",
            "node -e \"const fs=require('fs');console.log(fs.existsSync('docs/a.html'))\" → exit 0");
        LoopContext context =
            context(events, new LinkedHashSet<>(List.of("src/A.java", "src/B.java")), checks, "已完成修改。");

        CompletionGate.Nudge nudge =
            new CompletionGate.Nudge("prompt", "达到验证提醒上限仍未验证，已停止", 2, 2, CompletionGate.HaltKind.VERIFICATION_MISSING);
        AgentLoop.Result result = finisher.nudge(nudge, "已完成修改。", "", List.of(), context);

        String text = result.finalText();
        assertEquals(text, emittedFinal.get());
        assertFalse(text.contains("已有检查记录"), text);
        assertFalse(text.contains("已完成改动"), text);
        assertFalse(text.contains("lsof -i :5185"), text);
        assertFalse(text.contains("node -e"), text);
        assertFalse(text.contains("src/A.java"), text);
        assertTrue(text.startsWith("已完成修改。"), text);
        assertEquals(2, text.lines().filter(line -> !line.isBlank()).count(), "最多保留 1 行简洁保底摘要：" + text);

        RunEnded ended = assertInstanceOf(RunEnded.class, events.getLast());
        assertEquals(RunOutcome.PARTIAL, ended.outcome());
        assertEquals(List.of("src/A.java", "src/B.java"), ended.changedFiles());
        assertEquals(checks, ended.checks());
    }

    @Test
    void haltSummaryHandlesVerificationFailedAndBlankAssistantReplyWithoutCommandDump() {
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<String> emittedFinal = new AtomicReference<>();
        RunFinisher finisher = finisher(emittedFinal);
        List<String> checks = List.of("sh ./mvnw test → exit 1");
        LoopContext context = context(events, Set.of("src/Order.java"), checks, "");

        CompletionGate.Nudge nudge =
            new CompletionGate.Nudge("prompt", "测试失败", 2, 2, CompletionGate.HaltKind.VERIFICATION_FAILED);
        AgentLoop.Result result = finisher.nudge(nudge, "", "", List.of(), context);

        String text = result.finalText();
        assertFalse(text.isBlank());
        assertFalse(text.startsWith("\n"), text);
        assertFalse(text.contains("sh ./mvnw"), text);
        assertFalse(text.contains("已有检查记录"), text);
        assertFalse(text.contains("src/Order.java"), text);
        assertEquals(1, text.lines().count(), text);

        RunEnded ended = assertInstanceOf(RunEnded.class, events.getLast());
        assertEquals(RunOutcome.BLOCKED, ended.outcome());
        assertEquals(checks, ended.checks());
        assertEquals(List.of("src/Order.java"), ended.changedFiles());
    }

    @Test
    void haltSummaryDoesNotAppendFallbackLineWhenNaturalNoticeAlreadyExists() {
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<String> emittedFinal = new AtomicReference<>();
        RunFinisher finisher = finisher(emittedFinal);
        String natural = "本轮已完成部分文件改动，尚未完成全部验证，可展开下方检查记录查看详情。";
        LoopContext context = context(events, Set.of("src/A.java"), List.of("mvn test → exit 1"), natural);

        CompletionGate.Nudge nudge =
            new CompletionGate.Nudge("prompt", "仍未验证", 2, 2, CompletionGate.HaltKind.VERIFICATION_MISSING);
        AgentLoop.Result result = finisher.nudge(nudge, natural, "", List.of(), context);

        assertEquals(natural, result.finalText());
        assertEquals(natural, emittedFinal.get());
        RunEnded ended = assertInstanceOf(RunEnded.class, events.getLast());
        assertEquals(List.of("mvn test → exit 1"), ended.checks());
    }

    @Test
    void partialPlanFinishEmitsSingleLineNoticeAndKeepsStructuredDataInRunEnded() {
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<String> emittedFinal = new AtomicReference<>();
        RunFinisher finisher = finisher(emittedFinal);
        List<PlanItem> plan = List.of(new PlanItem("实现接口", PlanItem.COMPLETED), new PlanItem("补齐单测", PlanItem.PENDING),
            new PlanItem("真机验证", PlanItem.BLOCKED, "缺少环境"));
        PlanSummary summary = new PlanSummary(plan, 1, List.of("补齐单测"), List.of("真机验证"));
        LoopContext context = context(events, Set.of("src/Api.java"), List.of("mvn -q test → exit 0"), "接口代码已实现。");

        AgentLoop.Result result = finisher.finish("接口代码已实现。", "", "接口代码已实现。", summary, context, false, false);

        String text = result.finalText();
        assertFalse(text.contains("已完成改动"), text);
        assertFalse(text.contains("已完成计划"), text);
        assertFalse(text.contains("src/Api.java"), text);
        assertFalse(text.contains("mvn -q test"), text);
        assertTrue(text.contains("补齐单测"), text);
        assertEquals(2, text.lines().filter(line -> !line.isBlank()).count(), "最多追加 1 行摘要：" + text);

        RunEnded ended = assertInstanceOf(RunEnded.class, events.getLast());
        assertEquals(RunOutcome.PARTIAL, ended.outcome());
        assertEquals(List.of("src/Api.java"), ended.changedFiles());
        assertEquals(List.of("mvn -q test → exit 0"), ended.checks());
        assertEquals(List.of("补齐单测"), ended.openSteps());
        assertEquals(List.of("真机验证"), ended.blockedSteps());
    }

    @Test
    void blockedPlanAlwaysPreventsRunCompletedEvenWhenCompletionChecksDisabledUnlessReadOnly() {
        List<SessionEvent> events = new ArrayList<>();
        AtomicReference<String> emittedFinal = new AtomicReference<>();
        RunFinisher defaultModeFinisher = new RunFinisher(() -> "", () -> false, () -> false,
            (content, reasoning, ev) -> emittedFinal.set(content), List::copyOf, ev -> {
            }, messages -> {
            });
        List<PlanItem> plan =
            List.of(new PlanItem("定位问题", PlanItem.COMPLETED), new PlanItem("完成修复", PlanItem.BLOCKED, "尚未完成剩余修改"));
        PlanSummary summary = new PlanSummary(plan, 1, List.of(), List.of("完成修复"));
        LoopContext context = context(events, Set.of("src/Parser.rs"), List.of("cargo check → exit 0"), "修复未完成，不能交付。");

        AgentLoop.Result result =
            defaultModeFinisher.finish("修复未完成，不能交付。", "", "修复未完成，不能交付。", summary, context, false, true);

        assertEquals("TASK_INCOMPLETE", result.failureCode(), "默认模式下存在 blocked 计划项也绝不能误标为 RunCompleted");
        RunEnded ended = assertInstanceOf(RunEnded.class, events.getLast());
        assertEquals(RunOutcome.PARTIAL, ended.outcome());
        assertEquals(List.of("完成修复"), ended.blockedSteps());

        // 显式只读会话允许忽略历史 blocked 计划项干净收尾
        List<SessionEvent> readOnlyEvents = new ArrayList<>();
        LoopContext readOnlyCtx = context(readOnlyEvents, Set.of(), List.of(), "只读分析完成。");
        AgentLoop.Result readOnlyResult =
            defaultModeFinisher.finish("只读分析完成。", "", "只读分析完成。", summary, readOnlyCtx, true, false);
        assertEquals(null, readOnlyResult.failureCode());
        assertInstanceOf(RunCompleted.class, readOnlyEvents.getLast());
    }

    private static RunFinisher finisher(AtomicReference<String> emittedFinal) {
        return new RunFinisher(() -> "", () -> false, () -> true,
            (content, reasoning, events) -> emittedFinal.set(content), List::copyOf, events -> {
            }, messages -> {
            });
    }

    private static LoopContext context(List<SessionEvent> events, Set<String> changed, List<String> checks,
        String assistantText) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.user("执行任务"));
        messages.add(Message.assistant(assistantText, List.of()));
        return new LoopContext(messages, events::add, saved -> {
        }, new LinkedHashSet<>(changed), new ArrayList<>(checks), new RuntimeGuidance(), Set.of());
    }
}
