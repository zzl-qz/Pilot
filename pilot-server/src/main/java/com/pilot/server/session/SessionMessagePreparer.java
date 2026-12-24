package com.pilot.server.session;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.session.model.Session;
import com.pilot.core.skill.SkillProblem;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentService;
import com.pilot.server.run.GrillMode;
import com.pilot.server.run.RunStarter;
import com.pilot.server.run.TaskControlService;
import com.pilot.server.skill.SkillService;

import lombok.Getter;

/**
 * 会话消息预处理协作器：校验正文长度、解析 /effort 指令与模式/冲突策略、核验技能并落盘附件。
 */
class SessionMessagePreparer {

    private static final int MAX_MESSAGE_CONTENT_BYTES = 4 * 1024 * 1024; // 单条消息正文最大 UTF-8 字节数
    private static final String EFFORT_PREFIX = "/effort "; // 内联推理强度指令前缀
    private static final Set<String> VALID_CONFLICT_POLICIES =
        Set.of("reject", "queue", "worktree", "plan", "coordinate"); // 支持的工作区冲突处理策略
    private static final Set<String> VALID_EFFORT_LEVELS =
        Set.of("off", "none", "minimal", "low", "medium", "high", "max", "xhigh"); // 支持的推理强度挡位

    private final AttachmentService attachments; // 附件落盘与校验服务
    private final SkillService skills; // 技能目录校验服务

    SessionMessagePreparer(AttachmentService attachments, SkillService skills) {
        this.attachments = Checks.isNotNull(attachments, "attachments 不能为空");
        this.skills = Checks.isNotNull(skills, "skills 不能为空");
    }

    /** 把这次消息要用的技能、附件和执行选项先确定下来，排队和直接运行共用同一份。 */
    PreparedMessageRun prepare(Session session, MessageInputSpec input, HttpServletRequest httpRequest) {
        String skill = input.getSkill() == null || input.getSkill().isBlank() ? null : input.getSkill().strip();
        String mode = normalizeMode(input.getMode());
        String reasoningEffort = normalizeReasoningEffort(input.getReasoningEffort());
        String modelProfileId = input.getModelProfileId() == null || input.getModelProfileId().isBlank() ? null
            : input.getModelProfileId().strip();
        boolean boost = Boolean.TRUE.equals(input.getBoost());
        String contentInput = input.getRawContent();
        // 消息开头指定的推理强度优先于表单里的选择。
        EffortCommand parsedEffort = parseEffortPrefix(contentInput);
        if (parsedEffort != null) {
            reasoningEffort = parsedEffort.getEffort();
            contentInput = parsedEffort.getRemainingContent();
        }
        // 技能按当前工作区查，加载失败时把具体原因一起告诉用户。
        if (skill != null) {
            var catalog = skills.catalogFor(session.workspace());
            Checks.isTrue(catalog.find(skill).isPresent(),
                () -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "技能 " + skill + " 不可用：" + catalog.invalid().stream().filter(problem -> problem.name().equals(skill))
                        .map(SkillProblem::reason).findFirst().orElse("未找到")));
        }
        AttachmentService.Prepared prepared;
        try {
            prepared = attachments.prepare(session.id(), contentInput, input.getAttachments(),
                input.getImagePositions(), httpRequest != null && httpRequest.getHeader("X-Pilot-Device-Id") != null);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        String conflictPolicy = normalizeConflictPolicy(input.getConflictPolicy());
        // 侧边问答、追问需求和用户选了只做计划的冲突处理都不直接执行。
        if ("plan".equals(conflictPolicy) || session.isSide() || GrillMode.parse(prepared.content(), skill).active()) {
            mode = "plan";
        }
        RunStarter.StartOptions options = new RunStarter.StartOptions(prepared.attachments(),
            prepared.imagePositions(), input.getTask(), skill, mode, false, reasoningEffort, modelProfileId, boost);
        return new PreparedMessageRun(prepared.content(), options, conflictPolicy);
    }

    static void requireContentWithinLimit(String content) {
        Checks.isTrue(content == null || content.getBytes(StandardCharsets.UTF_8).length <= MAX_MESSAGE_CONTENT_BYTES,
            () -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "消息正文超过 4 MB 上限，请拆分发送或改用附件上传"));
    }

    static String normalizeReasoningEffort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        return VALID_EFFORT_LEVELS.contains(normalized) ? normalized : null;
    }

    /** 没指定冲突处理方式时直接拒绝，不能擅自换目录或并行写入。 */
    private static String normalizeConflictPolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            return "reject";
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if (VALID_CONFLICT_POLICIES.contains(normalized)) {
            return normalized;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "不支持的冲突处理策略: " + raw + "，可选: reject / queue / worktree / plan / coordinate");
    }

    /** 省略模式表示执行，写了不认识的值则提示用户改正。 */
    private static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "act";
        }
        String normalized = raw.strip().toLowerCase(Locale.ROOT);
        if ("plan".equals(normalized) || "act".equals(normalized)) {
            return normalized;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的执行模式: " + raw + "，可选: plan / act");
    }

    /** 只认消息开头的强度指令，正文中提到同样的词不用处理。 */
    private static EffortCommand parseEffortPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith(EFFORT_PREFIX)) {
            return null;
        }
        // 第一段是强度，空格后面才是用户真正想问的内容。
        String after = trimmed.substring(EFFORT_PREFIX.length()).strip();
        int space = after.indexOf(' ');
        String levelToken = space < 0 ? after : after.substring(0, space);
        String normalized = normalizeReasoningEffort(levelToken);
        if (normalized == null) {
            return null;
        }
        // 只有指令没有正文时保留原文，别把一条消息变成空输入。
        String rest = space < 0 ? "" : after.substring(space + 1).strip();
        return new EffortCommand(normalized, rest.isBlank() ? trimmed : rest);
    }

    @Getter
    static class MessageInputSpec {

        private final String rawContent; // 原始用户输入文本
        private final List<AttachmentService.Inbound> attachments; // 待落盘入站附件列表
        private final List<Integer> imagePositions; // 图片在正文中的插入位置索引
        private final String skill; // 指定启用的技能名称
        private final String mode; // 请求执行模式（plan / act）
        private final String reasoningEffort; // 请求推理强度挡位
        private final String modelProfileId; // 指定模型配置标识
        private final Boolean boost; // 是否开启增强模式
        private final TaskControlService.Requirements task; // 任务约束与验收条件
        private final String conflictPolicy; // 工作区写冲突处理策略

        MessageInputSpec(String rawContent, List<AttachmentService.Inbound> attachments, List<Integer> imagePositions,
            String skill, String mode, String reasoningEffort, String modelProfileId, Boolean boost,
            TaskControlService.Requirements task, String conflictPolicy) {
            this.rawContent = rawContent;
            this.attachments = attachments;
            this.imagePositions = imagePositions;
            this.skill = skill;
            this.mode = mode;
            this.reasoningEffort = reasoningEffort;
            this.modelProfileId = modelProfileId;
            this.boost = boost;
            this.task = task;
            this.conflictPolicy = conflictPolicy;
        }
    }

    @Getter
    static class PreparedMessageRun {

        private final String content; // 处理后的最终用户输入文本
        private final RunStarter.StartOptions options; // 组装完成的运行启动选项
        private final String conflictPolicy; // 归一化后的冲突处理策略

        PreparedMessageRun(String content, RunStarter.StartOptions options, String conflictPolicy) {
            this.content = content;
            this.options = options;
            this.conflictPolicy = conflictPolicy;
        }
    }

    @Getter
    private static class EffortCommand {

        private final String effort; // 解析出的推理强度挡位
        private final String remainingContent; // 剥离 /effort 前缀后的消息正文

        private EffortCommand(String effort, String remainingContent) {
            this.effort = effort;
            this.remainingContent = remainingContent;
        }
    }
}
