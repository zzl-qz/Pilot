package com.pilot.server.run;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.pilot.core.message.Attachment;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;
import com.pilot.server.workspace.WorkspaceLockPort;

/**
 * 控制器通过这里启动、暂停或继续一轮任务。真正调模型的代码在 AgentRunService。
 */
public interface RunStarter extends WorkspaceLockPort, RunStarterQueue {

    void start(String sessionId, String runId, String input);

    /** 带附件启动；默认忽略附件以兼容测试桩。 */
    default void start(String sessionId, String runId, String input, List<Attachment> attachments) {
        start(sessionId, runId, input);
    }

    default void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task) {
        start(sessionId, runId, input, attachments);
    }

    /** 指定技能启动；技能存在性由控制器校验，默认转发至无技能重载。 */
    default void start(String sessionId, String runId, String input, List<Attachment> attachments,
        TaskControlService.Requirements task, String skill) {
        start(sessionId, runId, input, attachments, task);
    }

    default void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task) {
        start(sessionId, runId, input, attachments, task);
    }

    /** 同时支持图片位置与技能的完整启动入口，默认忽略技能以兼容测试桩。 */
    default void start(String sessionId, String runId, String input, List<Attachment> attachments,
        List<Integer> imagePositions, TaskControlService.Requirements task, String skill) {
        start(sessionId, runId, input, attachments, imagePositions, task);
    }

    /** 带显式执行模式（plan / act）与高级选项的完整启动入口。 */
    default void start(String sessionId, String runId, String input, StartOptions options) {
        StartOptions opts = options == null ? new StartOptions(List.of(), List.of(), null, null, null) : options;
        start(sessionId, runId, input, opts.attachments(), opts.imagePositions(), opts.task(), opts.skill());
    }

    /** 暂停在当前安全步骤结束后生效，保留任务契约及排队消息。 */
    default boolean pause(String runId) {
        return false;
    }

    /** 请求取消一次运行；未知或已结束的 run 返回 false。 */
    default boolean cancel(String runId) {
        return false;
    }

    /** 当前会话是否仍有运行在进行，用于断线重连后的状态校准。 */
    default Optional<String> activeRun(String sessionId) {
        return Optional.empty();
    }

    /** 抢占式申请运行槽位，同一会话已有运行则返回空；占位后若启动失败必须调用 {@link #abandon(String)} 释放。 */
    default Optional<String> claimRun(String sessionId) {
        if (activeRun(sessionId).isPresent()) {
            return Optional.empty();
        }
        return Optional.of("run_" + UUID.randomUUID());
    }

    /** 按执行模式（plan 只读可并发 / act 写模式互斥）抢占运行槽位。 */
    default Optional<String> claimRun(String sessionId, String mode) {
        return claimRun(sessionId);
    }

    /** 支持同目录协同并行（collaborative=true）的运行槽位抢占；默认回落标准模式。 */
    default Optional<String> claimRun(String sessionId, String mode, boolean collaborative) {
        return claimRun(sessionId, mode);
    }

    /** 工作区被其他写会话或独占操作占住时，返回结构化冲突详情供前端决策。 */
    default Optional<WorkspaceConflict> workspaceWriteConflict(String sessionId) {
        return Optional.empty();
    }

    /** 释放 {@link #claimRun(String)} 占到但未能启动的槽位。 */
    default void abandon(String runId) {
    }

    /** 独占文件恢复或切分支期间的工作区，abandon 时释放。 */
    default boolean lockWorkspace(String operationId, Path workspace) {
        return true;
    }

    /** 查询当前占用指定工作区的可读描述；无占用或实现方不关心时返回空。 */
    default Optional<String> workspaceOccupant(Path workspace) {
        return Optional.empty();
    }

    /** 删除会话时清理其内存状态（队列、续跑计数等）。 */
    default void forget(String sessionId) {
    }

    /** 重新生成：丢弃上一轮对话并以原用户输入重新执行。 */
    default void regenerate(String sessionId, String runId, String input) {
        start(sessionId, runId, input);
    }

    /** 按指定检查点恢复模型记忆后重新生成，默认转发至三参版本。 */
    default void regenerate(String sessionId, String runId, String input, String targetRunId) {
        regenerate(sessionId, runId, input);
    }

    /** 保留原用户轮次附件与图片位置的完整重新生成，默认转发至四参版本。 */
    default void regenerate(String sessionId, String runId, String input, String targetRunId,
        List<Attachment> attachments, List<Integer> imagePositions) {
        regenerate(sessionId, runId, input, targetRunId);
    }

    /** 续跑：不追加用户消息，直接基于已落盘的对话记忆继续被中断的一轮。 */
    default void resume(String sessionId, String runId) {
        start(sessionId, runId, "继续上一次未完成的任务");
    }

    /** 该会话是否存在可续跑的模型记忆。 */
    default boolean resumable(String sessionId) {
        return false;
    }

    /** 返回上次可恢复运行的执行模式（plan 或 act），避免 /continue 静默提权。 */
    default String resumableExecutionMode(String sessionId) {
        return "act";
    }

    /** 当前模型记忆的上下文占用估算。 */
    default ContextStatus contextStatus(String sessionId) {
        return new ContextStatus(0, 0, 1, true, false);
    }

    /** 主动压缩已落盘的模型记忆；聊天事件历史不删除。 */
    default CompactionResult compactContext(String sessionId) {
        return new CompactionResult(false, 0, 0, 0, "当前运行器不支持主动压缩");
    }

    /** 带保留重点提示的主动压缩，默认兼容无参入口。 */
    default CompactionResult compactContext(String sessionId, String focus) {
        return compactContext(sessionId);
    }

    /** 从指定历史消息下标开始向后折叠摘要，保留此前原始记忆。 */
    default CompactionResult summarizeFrom(String sessionId, int fromIndex, String focus) {
        return new CompactionResult(false, 0, 0, 0, "当前运行器不支持片段摘要");
    }

    /** 为空闲会话生成一条温和的下一步输入建议。 */
    default NextStepSuggestionResponse suggestNextStep(String sessionId, boolean force) {
        return new NextStepSuggestionResponse("", true, "unsupported");
    }

    /** 将纠正绑定到用户所见的运行，避免任务交接后转发给下一条任务。 */
    default boolean steer(String sessionId, String expectedRunId, String text) {
        return activeRun(sessionId).filter(expectedRunId::equals).isPresent() && steer(sessionId, text);
    }

    /** 按 targetRunId 对应的对话检查点精确恢复模型记忆与计划状态。 */
    default void rewindToRun(String sessionId, String targetRunId) {
    }

    static String queueRevision(List<QueuedMessage> messages) {
        return Sha256.hex(messages.toString());
    }

    /** 启动选项参数对象，避免长参数列表继续膨胀。 */
    record StartOptions(List<Attachment> attachments, List<Integer> imagePositions,
        TaskControlService.Requirements task, String skill, String mode, boolean collaborative, String reasoningEffort,
        String modelProfileId, boolean boost) {
        /** 没指定模型或推理强度时保留空值，交给本轮的默认设置决定。 */
        public StartOptions {
            attachments = Copies.list(attachments);
            imagePositions = Copies.list(imagePositions);
            reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort.strip();
            modelProfileId = modelProfileId == null || modelProfileId.isBlank() ? null : modelProfileId.strip();
        }

        public StartOptions(List<Attachment> attachments, List<Integer> imagePositions,
            TaskControlService.Requirements task, String skill, String mode) {
            this(attachments, imagePositions, task, skill, mode, false, null, null, false);
        }

        public StartOptions(List<Attachment> attachments, List<Integer> imagePositions,
            TaskControlService.Requirements task, String skill, String mode, boolean collaborative) {
            this(attachments, imagePositions, task, skill, mode, collaborative, null, null, false);
        }

        public StartOptions withReasoningEffort(String effort) {
            return new StartOptions(attachments, imagePositions, task, skill, mode, collaborative, effort,
                modelProfileId, boost);
        }

        public StartOptions withModelProfileId(String profileId) {
            return new StartOptions(attachments, imagePositions, task, skill, mode, collaborative, reasoningEffort,
                profileId, boost);
        }
    }

    /** 排队消息附带的独立约束与验收条件；为空表示沿用默认空要求。 */
    record QueueRequirements(List<String> constraints, List<String> acceptance) {
        /** 排队时只保留有内容的约束和验收项，去掉表单里尚未填写的空行。 */
        public QueueRequirements {
            constraints = constraints == null ? List.of()
                : constraints.stream().filter(item -> item != null && !item.isBlank()).map(String::strip).toList();
            acceptance = acceptance == null ? List.of()
                : acceptance.stream().filter(item -> item != null && !item.isBlank()).map(String::strip).toList();
        }

        public boolean empty() {
            return constraints.isEmpty() && acceptance.isEmpty();
        }

        /** 队列里的验收项只是要求，真正开工时都还没通过，也没有证据。 */
        public TaskControlService.Requirements toRequirements() {
            return new TaskControlService.Requirements(constraints,
                acceptance.stream().map(text -> new TaskControlService.Acceptance(text, false, "")).toList());
        }
    }

    /** 排队中的一条消息：正文已内联文本文件，另附多模态图片、可选模式与技能名。 */
    record QueuedMessage(String content, List<Attachment> attachments, List<Integer> imagePositions,
        QueueRequirements requirements, String mode, String skill, String reasoningEffort, String modelProfileId,
        Boolean boost) {
        public QueuedMessage(String content, List<Attachment> attachments, List<Integer> imagePositions,
            QueueRequirements requirements, String mode, String skill) {
            this(content, attachments, imagePositions, requirements, mode, skill, null, null, false);
        }

        /** 一条消息排队时要一起保存附件和图片位置，执行模式只单独记住只读规划。 */
        public QueuedMessage {
            content = Copies.text(content);
            boost = Boolean.TRUE.equals(boost);
            mode = "plan".equalsIgnoreCase(mode) ? "plan" : null;
            attachments = Copies.list(attachments);
            imagePositions = Copies.list(imagePositions);
            skill = skill == null || skill.isBlank() ? null : skill.strip();
        }

        public QueuedMessage(String content, List<Attachment> attachments, List<Integer> imagePositions) {
            this(content, attachments, imagePositions, null, null, null);
        }

        public QueuedMessage(String content, List<Attachment> attachments, List<Integer> imagePositions,
            QueueRequirements requirements) {
            this(content, attachments, imagePositions, requirements, null, null);
        }

        public QueuedMessage(String content, List<Attachment> attachments, List<Integer> imagePositions,
            QueueRequirements requirements, String mode) {
            this(content, attachments, imagePositions, requirements, mode, null);
        }

        public QueuedMessage withContent(String text) {
            return new QueuedMessage(text, attachments, imagePositions, requirements, mode, skill, reasoningEffort,
                modelProfileId, boost);
        }

        public QueuedMessage withRequirements(QueueRequirements value) {
            return new QueuedMessage(content, attachments, imagePositions, value, mode, skill, reasoningEffort,
                modelProfileId, boost);
        }
    }

    /** 工作区写冲突结构化详情，供 409 响应与前端提供 worktree / 排队 / plan 选项。 */
    record WorkspaceConflict(String code, String occupantSessionId, String occupantSessionTitle, String occupantRunId,
        String workspace, boolean gitRepository, boolean operation, String message) {
        public static final String CODE = "WORKSPACE_BUSY";
    }

    record NextStepSuggestionResponse(String suggestion, boolean skipped, String reason) {
        public NextStepSuggestionResponse {
            suggestion = Copies.trimmed(suggestion);
            reason = Copies.trimmed(reason);
        }
    }

    record ContextStatus(int messages, int usedTokens, int limitTokens, boolean estimated, boolean canCompact,
        int percent, List<Segment> segments) {
        /** 旧调用方只提供用量和上限时，补算进度百分比，避免上限为零时除零。 */
        public ContextStatus(int messages, int usedTokens, int limitTokens, boolean estimated, boolean canCompact) {
            this(messages, usedTokens, limitTokens, estimated, canCompact,
                Math.min(100, (int)Math.round(Math.max(0, usedTokens) * 100.0 / Math.max(1, limitTokens))), List.of());
        }

        /** 兼容旧调用：构成未提供时视为空。 */
        public ContextStatus(int messages, int usedTokens, int limitTokens, boolean estimated, boolean canCompact,
            int percent) {
            this(messages, usedTokens, limitTokens, estimated, canCompact, percent, List.of());
        }

        /** 模型记忆按角色的构成（条数与字符数），供前端叠加展示占比条。 */
        public record Segment(String role, int messages, int chars) {
            public Segment {
                role = Copies.trimmed(role);
                messages = Math.max(0, messages);
                chars = Math.max(0, chars);
            }
        }

        /** 界面用这份数据画进度，超出预算时显示满格，实际用量另行保留。 */
        public ContextStatus {
            messages = Math.max(0, messages);
            usedTokens = Math.max(0, usedTokens);
            limitTokens = Math.max(1, limitTokens);
            percent = Math.max(0, Math.min(100, percent));
            segments = Copies.list(segments);
        }
    }

    record CompactionResult(boolean compacted, int coveredMessages, int tokensBefore, int tokensAfter, String message) {
        public CompactionResult {
            coveredMessages = Math.max(0, coveredMessages);
            tokensBefore = Math.max(0, tokensBefore);
            tokensAfter = Math.max(0, tokensAfter);
            message = Copies.text(message);
        }
    }
}
