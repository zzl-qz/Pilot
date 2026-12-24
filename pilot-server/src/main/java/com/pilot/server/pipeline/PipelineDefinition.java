package com.pilot.server.pipeline;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 一条流水线把要做的事按执行顺序列出来，每一步都可以单独要求人工确认。
 */
public record PipelineDefinition(String name, String description, String source, List<Step> steps,
    boolean requireApproval) {

    public static final String KIND_PER_FILE_REVIEW = "per_file_review"; // 逐文件并行只读审查步骤
    public static final String KIND_TEST_THEN_FIX = "test_then_fix"; // 先测后修自动验证闭环步骤
    public static final String KIND_SUBAGENT = "subagent"; // 单次子代理派发步骤
    public static final String KIND_COMMAND = "command"; // 本地受限命令步骤
    public static final String KIND_WALKTHROUGH = "walkthrough"; // 走查文档产物生成步骤

    private static final Set<String> VALID_KINDS =
        Set.of(KIND_PER_FILE_REVIEW, KIND_TEST_THEN_FIX, KIND_SUBAGENT, KIND_COMMAND, KIND_WALKTHROUGH);

    public PipelineDefinition(String name, String description, String source, List<Step> steps) {
        this(name, description, source, steps, false);
    }

    public record Step(String id, String kind, String title, String command, String role, String prompt, int maxRetries,
        boolean parallel, boolean requireApproval, String approvalPrompt) {

        /** 不同写法的步骤名统一后再校验，并给自动修正次数设上限。 */
        public Step {
            id = Copies.trimmed(id);
            String cleanKind = kind == null ? "" : kind.strip().toLowerCase(Locale.ROOT).replace('-', '_');
            Checks.isTrue(VALID_KINDS.contains(cleanKind),
                "不支持的流水线步骤类型：" + cleanKind + "；可选：per_file_review / test_then_fix / subagent / command / walkthrough");
            kind = cleanKind;
            title = Copies.trimmed(title);
            command = Copies.trimmed(command);
            role = Copies.trimmed(role);
            prompt = Copies.trimmed(prompt);
            maxRetries = maxRetries <= 0 ? 3 : Math.min(maxRetries, 5);
            approvalPrompt = Copies.trimmed(approvalPrompt);
        }

        public String displayName() {
            return title.isEmpty() ? id : title;
        }
    }

    /** 名字会用作文件名，保存或读取配置时都在这里检查，空流水线也不接受。 */
    public PipelineDefinition {
        String rawName = name;
        String cleanName = rawName == null ? "" : rawName.strip().toLowerCase(Locale.ROOT);
        Checks.isTrue(cleanName.matches("[a-z0-9][a-z0-9_-]{0,63}"), "流水线名称仅支持小写字母、数字、连字符和下划线：" + rawName);
        name = cleanName;
        description = Copies.trimmed(description);
        source = source == null || source.isBlank() ? "project" : source.strip().toLowerCase(Locale.ROOT);
        steps = steps == null ? List.of() : List.copyOf(steps);
        Checks.isTrue(!steps.isEmpty(), "流水线至少需要包含 1 个步骤");
    }
}
