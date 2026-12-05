package com.pilot.core.loop;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunContinued;
import com.pilot.core.event.RunEnded;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.RunOutcome;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.plan.PlanItem;

/**
 * 一轮回复被接受后的收尾：完成门催办、部分交付说明、lint 放行说明与最终事件。
 *
 * <p>只决定“怎么结束这一轮”；是否该结束仍由 {@link CompletionGate}、执行策略与 Stop 钩子决定，
 * 那些判断留在 {@code AgentLoop.completeTurn}。
 */
final class RunFinisher {
    @FunctionalInterface
    interface FinalBlockEmitter {
        void emit(String content, String reasoning, Consumer<SessionEvent> events);
    }

    private final Supplier<String> lintNote;
    private final BooleanSupplier stopsOnLintFailure;
    private final BooleanSupplier completionChecks;
    private final FinalBlockEmitter finalBlock;
    private final UnaryOperator<List<Message>> conversation;
    private final Consumer<Consumer<SessionEvent>> rejectDraft;
    private final Consumer<List<Message>> checkpoint;

    RunFinisher(Supplier<String> lintNote, BooleanSupplier stopsOnLintFailure, BooleanSupplier completionChecks,
        FinalBlockEmitter finalBlock, UnaryOperator<List<Message>> conversation,
        Consumer<Consumer<SessionEvent>> rejectDraft, Consumer<List<Message>> checkpoint) {
        this.lintNote = lintNote;
        this.stopsOnLintFailure = stopsOnLintFailure;
        this.completionChecks = completionChecks;
        this.finalBlock = finalBlock;
        this.conversation = conversation;
        this.rejectDraft = rejectDraft;
        this.checkpoint = checkpoint;
    }

    /** 完成门halt：保留已生成文本作为部分交付，并发出 BLOCKED 结束事件。 */
    AgentLoop.Result nudge(CompletionGate.Nudge nudge, String content, String reasoning, List<PlanItem> plan,
        LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        if (!nudge.halt()) {
            rejectDraft.accept(events);
            context.runtimeGuidance().add(nudge.prompt());
            events.accept(new RunContinued(nudge.attempt(), nudge.max(), nudge.reason()));
            checkpoint.accept(messages);
            return null;
        }
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        String partial = content + "\n\n收尾门禁未通过，已停止：" + nudge.reason();
        messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
        finalBlock.emit(partial, reasoning, events);
        events.accept(RunEnded.of(RunOutcome.BLOCKED, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed,
            checksOut, plan, List.of("修复规范检查问题后继续")));
        return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
            changed, checksOut, plan);
    }

    /** 收尾：lint 说明、未完成计划的“部分交付”标注，最后发出 COMPLETED/PARTIAL 事件。 */
    AgentLoop.Result finish(String content, String reasoning, String summary, PlanSummary planSummary,
        LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        String note = lintNote.get();
        if (note != null && !note.isBlank() && !stopsOnLintFailure.getAsBoolean()) {
            content = content + "\n\n规范检查未通过，已记录并放行：\n" + note;
            messages.set(messages.size() - 1, Message.assistant(content, List.of(), reasoning));
            summary = content;
        }
        if (completionChecks.getAsBoolean()
            && (!planSummary.openSteps().isEmpty() || !planSummary.blockedSteps().isEmpty())) {
            String partial = appendPartialSummary(content, planSummary.openSteps(), planSummary.blockedSteps());
            messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
            finalBlock.emit(partial, reasoning, events);
            events.accept(RunEnded.of(RunOutcome.PARTIAL, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed,
                checksOut, planSummary.plan(), List.of("查看本轮差异", "继续执行未完成步骤")));
            return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
                changed, checksOut, planSummary.plan());
        }
        finalBlock.emit(content.isBlank() ? "" : content, reasoning, events);
        events.accept(new RunCompleted(summary, changed, checksOut, planSummary.done(), planSummary.plan().size(),
            planSummary.openSteps()));
        return new AgentLoop.Result(content, null, conversation.apply(messages), changed, checksOut,
            planSummary.plan());
    }

    private static String appendPartialSummary(String content, List<String> openSteps, List<String> blockedSteps) {
        if (content.contains("本轮为部分交付，尚未完成：")) {
            return content;
        }
        String partial =
            content + "\n\n本轮为部分交付，尚未完成：" + String.join("；", openSteps.isEmpty() ? blockedSteps : openSteps);
        if (!blockedSteps.isEmpty() && !openSteps.isEmpty()) {
            partial += "\n\n已阻塞：" + String.join("；", blockedSteps);
        }
        return partial;
    }
}
