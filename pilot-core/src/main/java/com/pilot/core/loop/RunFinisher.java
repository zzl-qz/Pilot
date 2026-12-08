package com.pilot.core.loop;

import java.util.ArrayList;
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

    /** 完成门 halt：保留已生成文本，按真实阻断/缺验证类型发出 BLOCKED 或 PARTIAL 结束事件。 */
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
        RunOutcome outcome =
            nudge.haltKind() == CompletionGate.HaltKind.VERIFICATION_MISSING ? RunOutcome.PARTIAL : RunOutcome.BLOCKED;
        List<String> nextActions = nextActionsFor(nudge.haltKind());
        String partial = appendHaltSummary(content, outcome, nudge.reason(), changed, checksOut);
        messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
        finalBlock.emit(partial, reasoning, events);
        events.accept(RunEnded.of(outcome, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed, checksOut, plan,
            nextActions));
        return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
            changed, checksOut, plan);
    }

    /** 收尾：非阻断提示、真实未完成/阻塞的“部分交付”标注，最后发出 COMPLETED/PARTIAL 事件。 */
    AgentLoop.Result finish(String content, String reasoning, String summary, PlanSummary planSummary,
        LoopContext context, boolean readOnlySession, boolean verifiedDelivery) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        boolean completionEnabled = completionChecks.getAsBoolean();
        boolean hasBlocked = !planSummary.blockedSteps().isEmpty();
        boolean hasOpen = !planSummary.openSteps().isEmpty();
        String lintSummary = lintNote.get();
        boolean showLintNote =
            !changed.isEmpty() && lintSummary != null && !lintSummary.isBlank() && !stopsOnLintFailure.getAsBoolean();
        if (completionEnabled && !readOnlySession && (hasBlocked || (hasOpen && !verifiedDelivery))) {
            if (showLintNote) {
                content = appendNoteBlock(content, List.of("代码规范检查提示（" + lintSummary + "），已记录并放行，可在后续按需处理。"));
            }
            String partial = appendPartialSummary(content, planSummary, changed);
            messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
            finalBlock.emit(partial, reasoning, events);
            events.accept(
                RunEnded.of(RunOutcome.PARTIAL, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed, checksOut,
                    planSummary.plan(), hasBlocked ? List.of("处理阻塞项后继续", "查看本轮差异") : List.of("查看本轮差异", "继续执行未完成步骤")));
            return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
                changed, checksOut, planSummary.plan());
        }
        ArrayList<String> notes = new ArrayList<>(2);
        if (showLintNote) {
            notes.add("代码规范检查提示（" + lintSummary + "），已记录并放行，可在后续按需处理。");
        }
        if (completionEnabled && !readOnlySession && hasOpen && verifiedDelivery) {
            notes.add("核心改动已验证通过；任务计划中仍有未同步勾选的步骤（" + String.join("；", planSummary.openSteps()) + "），如需补充请直接告知。");
        }
        if (!notes.isEmpty()) {
            content = appendNoteBlock(content, notes);
            messages.set(messages.size() - 1, Message.assistant(content, List.of(), reasoning));
            summary = content;
        }
        List<String> reportedOpenSteps =
            completionEnabled && (readOnlySession || verifiedDelivery) ? List.of() : planSummary.openSteps();
        finalBlock.emit(content.isBlank() ? "" : content, reasoning, events);
        events.accept(new RunCompleted(summary, changed, checksOut, planSummary.done(), planSummary.plan().size(),
            reportedOpenSteps));
        return new AgentLoop.Result(content, null, conversation.apply(messages), changed, checksOut,
            planSummary.plan());
    }

    private static String appendNoteBlock(String content, List<String> lines) {
        StringBuilder out = new StringBuilder(content);
        out.append("\n\n> [!NOTE]");
        for (String line : lines) {
            out.append("\n> ").append(line);
        }
        return out.toString();
    }

    private static List<String> nextActionsFor(CompletionGate.HaltKind kind) {
        return switch (kind) {
            case VERIFICATION_MISSING -> List.of("运行构建或测试验证当前改动", "查看本轮差异");
            case VERIFICATION_FAILED -> List.of("修复失败的测试或构建后继续", "查看本轮差异");
            case LINT_BLOCKED -> List.of("还原规范配置或移除抑制注释后修复问题");
            case LINT_STOP, NONE -> List.of("按规范检查结果修复问题后继续");
        };
    }

    private static String appendHaltSummary(String content, RunOutcome outcome, String reason, List<String> changed,
        List<String> checks) {
        StringBuilder out = new StringBuilder(content);
        if (outcome == RunOutcome.PARTIAL) {
            out.append("\n\n本轮为部分交付，尚未完成验证：").append(reason);
        } else {
            out.append("\n\n收尾门禁未通过，已停止：").append(reason);
        }
        if (!changed.isEmpty()) {
            out.append("\n已完成改动：").append(String.join("、", changed));
        }
        if (!checks.isEmpty()) {
            out.append("\n已有检查记录：").append(String.join("；", checks));
        }
        return out.toString();
    }

    private static String appendPartialSummary(String content, PlanSummary planSummary, List<String> changed) {
        if (content.contains("本轮为部分交付，尚未完成：")) {
            return content;
        }
        List<String> openSteps = planSummary.openSteps();
        List<String> blockedSteps = planSummary.blockedSteps();
        StringBuilder out = new StringBuilder(content);
        out.append("\n\n本轮为部分交付，尚未完成：").append(String.join("；", openSteps.isEmpty() ? blockedSteps : openSteps));
        if (planSummary.done() > 0) {
            out.append("\n已完成计划：").append(planSummary.done()).append('/').append(planSummary.plan().size());
        }
        if (!changed.isEmpty()) {
            out.append("\n已完成改动：").append(String.join("、", changed));
        }
        if (!blockedSteps.isEmpty() && !openSteps.isEmpty()) {
            out.append("\n\n已阻塞：").append(String.join("；", blockedSteps));
        }
        return out.toString();
    }
}
