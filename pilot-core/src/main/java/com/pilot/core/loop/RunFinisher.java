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

import lombok.Getter;

/**
 * 回复被接受后的收尾装配器：负责完成门催办/停机、部分交付说明、lint 放行提示与最终结束事件输出；
 * 是否允许结束的门禁判断留在完成评估器中
 */
class RunFinisher {

    @FunctionalInterface
    interface FinalBlockEmitter {
        void emit(String content, String reasoning, Consumer<SessionEvent> events);
    }

    /**
     * 收尾阶段所需的门禁与提示状态信号
     */
    @Getter
    static class Policy {

        private final Supplier<String> lintNote; // 非阻断 lint 摘要提供者
        private final BooleanSupplier stopsOnLintFailure; // lint 失败是否阻断交付
        private final BooleanSupplier completionChecks; // 是否启用严格完成检查
        private final BooleanSupplier goalVerified; // 是否已通过 Goal 独立核验

        Policy(Supplier<String> lintNote, BooleanSupplier stopsOnLintFailure, BooleanSupplier completionChecks,
            BooleanSupplier goalVerified) {
            this.lintNote = lintNote;
            this.stopsOnLintFailure = stopsOnLintFailure;
            this.completionChecks = completionChecks;
            this.goalVerified = goalVerified == null ? () -> false : goalVerified;
        }
    }

    private final Supplier<String> lintNote; // 非阻断 lint 摘要
    private final BooleanSupplier stopsOnLintFailure; // lint 失败是否阻断
    private final BooleanSupplier completionChecks; // 严格完成检查开关
    private final BooleanSupplier goalVerified; // Goal 独立核验标记
    private final FinalBlockEmitter finalBlock; // 终态文本块发布回调
    private final UnaryOperator<List<Message>> conversation; // 对话历史裁剪投影
    private final Consumer<Consumer<SessionEvent>> rejectDraft; // 草稿撤回回调
    private final Consumer<List<Message>> checkpoint; // 记忆快照落盘回调

    RunFinisher(Supplier<String> lintNote, BooleanSupplier stopsOnLintFailure, BooleanSupplier completionChecks,
        FinalBlockEmitter finalBlock, UnaryOperator<List<Message>> conversation,
        Consumer<Consumer<SessionEvent>> rejectDraft, Consumer<List<Message>> checkpoint) {
        this(new Policy(lintNote, stopsOnLintFailure, completionChecks, () -> false), finalBlock, conversation,
            rejectDraft, checkpoint);
    }

    RunFinisher(Policy policy, FinalBlockEmitter finalBlock, UnaryOperator<List<Message>> conversation,
        Consumer<Consumer<SessionEvent>> rejectDraft, Consumer<List<Message>> checkpoint) {
        this.lintNote = policy.getLintNote();
        this.stopsOnLintFailure = policy.getStopsOnLintFailure();
        this.completionChecks = policy.getCompletionChecks();
        this.goalVerified = policy.getGoalVerified();
        this.finalBlock = finalBlock;
        this.conversation = conversation;
        this.rejectDraft = rejectDraft;
        this.checkpoint = checkpoint;
    }

    /**
     * 处理完成门催办或 halt：非 halt 时撤回草稿注入引导续跑，halt 时保留正文并输出 BLOCKED 或 PARTIAL 结束事件
     */
    AgentLoop.Result nudge(CompletionGate.Nudge nudge, String content, String reasoning, List<PlanItem> plan,
        LoopContext context) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        // 还可以继续补救：撤回刚写的草稿、把催办要求塞进运行引导后返回 null 让主循环跑下一轮
        if (!nudge.halt()) {
            rejectDraft.accept(events);
            context.runtimeGuidance().add(nudge.prompt());
            events.accept(new RunContinued(nudge.attempt(), nudge.max(), nudge.reason()));
            checkpoint.accept(messages);
            return null;
        }

        // 已触达停机条件：缺验证算部分交付（PARTIAL），真失败或规范拦截算阻断（BLOCKED）
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        RunOutcome outcome =
            nudge.haltKind() == CompletionGate.HaltKind.VERIFICATION_MISSING ? RunOutcome.PARTIAL : RunOutcome.BLOCKED;
        List<String> nextActions = nextActionsFor(nudge.haltKind());
        String partial = appendHaltSummary(content, nudge.haltKind(), outcome, nudge.reason(), changed, checksOut);
        messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
        finalBlock.emit(partial, reasoning, events);
        events.accept(RunEnded.of(outcome, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed, checksOut, plan,
            nextActions));
        return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
            changed, checksOut, plan);
    }

    /**
     * 正式收尾：附加上下文非阻断提示或部分交付说明，并发布 RunCompleted 或 RunEnded(PARTIAL) 事件
     */
    AgentLoop.Result finish(String content, String reasoning, String summary, PlanSummary planSummary,
        LoopContext context, boolean readOnlySession, boolean verifiedDelivery) {
        List<Message> messages = context.messages();
        Consumer<SessionEvent> events = context.events();
        List<String> changed = List.copyOf(context.changedFiles());
        List<String> checksOut = List.copyOf(context.checks());
        boolean completionEnabled = completionChecks.getAsBoolean();
        boolean verifiedByGoal = goalVerified.getAsBoolean();
        boolean hasBlocked = !planSummary.blockedSteps().isEmpty();
        boolean hasOpen = !planSummary.openSteps().isEmpty();
        String lintSummary = lintNote.get();
        boolean showLintNote =
            !changed.isEmpty() && lintSummary != null && !lintSummary.isBlank() && !stopsOnLintFailure.getAsBoolean();
        // 计划里明确卡住的步骤，和只是还没打勾的步骤，决定能否结束时要分开看
        boolean blockedIncomplete = !readOnlySession && !verifiedByGoal && hasBlocked;
        boolean openIncomplete =
            completionEnabled && !readOnlySession && !verifiedByGoal && hasOpen && !verifiedDelivery;
        if (blockedIncomplete || openIncomplete) {
            if (showLintNote) {
                content = appendNoteBlock(content, List.of("代码规范检查提示（" + lintSummary + "），已记录并放行，可在后续按需处理。"));
            }

            // 还有事情没做完，历史记录和页面都要显示同一份进度，下轮才知道从哪里继续
            String partial = appendPartialSummary(content, planSummary);
            messages.set(messages.size() - 1, Message.assistant(partial, List.of(), reasoning));
            finalBlock.emit(partial, reasoning, events);
            events.accept(RunEnded.of(RunOutcome.PARTIAL, RunFailureCode.TASK_INCOMPLETE.name(), partial, changed,
                checksOut, planSummary.plan(),
                hasBlocked ? List.of("处理阻塞项后继续", "查看本轮差异") : List.of("查看本轮差异", "继续执行未完成步骤")));
            return new AgentLoop.Result(partial, RunFailureCode.TASK_INCOMPLETE.name(), conversation.apply(messages),
                changed, checksOut, planSummary.plan());
        }

        // 改动已经验证过但清单还没勾完时，保留结果，同时把未同步的步骤告诉用户
        ArrayList<String> notes = new ArrayList<>(2);
        if (showLintNote) {
            notes.add("代码规范检查提示（" + lintSummary + "），已记录并放行，可在后续按需处理。");
        }
        if (completionEnabled && !verifiedByGoal && !readOnlySession && hasOpen && verifiedDelivery) {
            notes.add("核心改动已验证通过；任务计划中仍有未同步勾选的步骤（" + String.join("；", planSummary.openSteps()) + "），如需补充请直接告知。");
        }
        if (!notes.isEmpty()) {
            content = appendNoteBlock(content, notes);
            messages.set(messages.size() - 1, Message.assistant(content, List.of(), reasoning));
            summary = content;
        }
        List<String> reportedOpenSteps =
            (completionEnabled || verifiedByGoal) && (readOnlySession || verifiedDelivery || verifiedByGoal) ? List.of()
                : planSummary.openSteps();

        // 先发完最后一段回答再通知任务结束，免得前端收到完成消息就停止监听
        finalBlock.emit(content.isBlank() ? "" : content, reasoning, events);
        events.accept(new RunCompleted(summary, changed, checksOut, planSummary.done(), planSummary.plan().size(),
            reportedOpenSteps));
        return new AgentLoop.Result(content, null, conversation.apply(messages), changed, checksOut,
            planSummary.plan());
    }

    /**
     * 把多条提示文案拼成 Markdown NOTE 引用块贴到正文末尾
     */
    private static String appendNoteBlock(String content, List<String> lines) {
        StringBuilder out = new StringBuilder(content);
        out.append("\n\n> [!NOTE]");
        for (String line : lines) {
            out.append("\n> ").append(line);
        }
        return out.toString();
    }

    /**
     * 按停机原因给出前端展示的下一步快捷建议
     */
    private static List<String> nextActionsFor(CompletionGate.HaltKind kind) {
        return switch (kind) {
            case VERIFICATION_MISSING -> List.of("运行构建或测试验证当前改动", "查看本轮差异");
            case VERIFICATION_FAILED -> List.of("修复失败的测试或构建后继续", "查看本轮差异");
            case LINT_BLOCKED -> List.of("还原规范配置或移除抑制注释后修复问题");
            case LINT_STOP, NONE -> List.of("按规范检查结果修复问题后继续");
        };
    }

    /**
     * 停机时在正文末尾补一句通俗状态说明（正文自己已经交代过的就不重复补）
     */
    private static String appendHaltSummary(String content, CompletionGate.HaltKind haltKind, RunOutcome outcome,
        String reason, List<String> changed, List<String> checks) {
        if (hasHaltNote(content, outcome)) {
            return content;
        }
        String line;
        // 分三档措辞：缺验证走部分交付提醒、验证真挂了明确指出失败或语法错、其余走规范门禁提示
        if (outcome == RunOutcome.PARTIAL) {
            if (!changed.isEmpty() && !checks.isEmpty()) {
                line = "本轮已改动 " + changed.size() + " 个文件，尚有检查步骤待确认，可展开下方检查记录或继续执行。";
            } else if (!changed.isEmpty()) {
                line = "本轮已改动 " + changed.size() + " 个文件，尚未完成全部验证，可在下方查看改动详情或继续执行。";
            } else if (!checks.isEmpty()) {
                line = "本轮尚有检查步骤待确认，可展开下方检查记录或继续执行。";
            } else {
                line = "本轮尚未完成全部验证，可继续执行或补充验证步骤。";
            }
        } else if (haltKind == CompletionGate.HaltKind.VERIFICATION_FAILED) {
            String compactReason = singleLineReason(reason);
            if (compactReason.contains("语法错误")) {
                line = "本轮改动仍存在未修复语法错误（" + compactReason + "），请先修复语法错误并验证后再交付。";
            } else if (!changed.isEmpty() && !checks.isEmpty()) {
                line = "本轮已改动 " + changed.size() + " 个文件，但验证尚未通过，可展开下方检查记录查看详情并继续修复。";
            } else if (!checks.isEmpty()) {
                line = "本轮验证尚未通过，可展开下方检查记录查看详情并继续修复。";
            } else {
                line = "本轮验证尚未通过，请核对失败原因后继续修复。";
            }
        } else {
            String compactReason = singleLineReason(reason);
            line = compactReason.isEmpty() ? "本轮收尾规范检查未通过，请按提示调整后继续。" : "本轮收尾规范检查未通过（" + compactReason + "），请按提示调整后继续。";
        }
        return appendSingleLine(content, line);
    }

    /**
     * 计划里还有未完成或阻塞项时，在正文末尾补一句“部分交付”明细
     */
    private static String appendPartialSummary(String content, PlanSummary planSummary) {
        if (content != null && content.contains("本轮为部分交付")) {
            return content;
        }
        List<String> openSteps = planSummary.openSteps();
        List<String> blockedSteps = planSummary.blockedSteps();
        List<String> primary = openSteps.isEmpty() ? blockedSteps : openSteps;
        StringBuilder note = new StringBuilder("本轮为部分交付，尚未完成：");
        note.append(String.join("；", primary));
        if (!blockedSteps.isEmpty() && !openSteps.isEmpty()) {
            note.append("（另有阻塞项：").append(String.join("；", blockedSteps)).append("）");
        }
        return appendSingleLine(content, note.toString());
    }

    /**
     * 判断模型正文里是不是已经自己写过类似的未完成/失败声明，避免尾巴上叠罗汉
     */
    private static boolean hasHaltNote(String content, RunOutcome outcome) {
        if (content == null || content.isBlank()) {
            return false;
        }
        if (outcome == RunOutcome.PARTIAL) {
            return content.contains("部分交付") || content.contains("尚未完成") || content.contains("尚未验证")
                || content.contains("还没验证") || content.contains("暂未验证") || content.contains("未完成验证")
                || content.contains("待确认");
        }
        return content.contains("尚未通过") || content.contains("未通过") || content.contains("验证失败")
            || content.contains("测试失败") || content.contains("构建失败") || content.contains("门禁未通过")
            || content.contains("已停止");
    }

    /**
     * 空行分隔后在正文末尾追加一行提示，原正文为空时直接返回该行
     */
    private static String appendSingleLine(String content, String line) {
        String base = content == null ? "" : content;
        return base.isBlank() ? line : base.stripTrailing() + "\n\n" + line;
    }

    /**
     * 把多行失败原因压成单行，方便嵌进括号提示语
     */
    private static String singleLineReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        return reason.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s{2,}", " ").strip();
    }
}
