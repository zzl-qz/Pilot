package com.pilot.core.flow;

import java.util.List;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code classify_request}：任务入口强制分流工具。
 *
 * <p>在工作流守卫启用时，模型收到新任务后必须先调用本工具完成结构化分类（纯问答 / 调研 / 需澄清 / 简单修改 / 复杂编码），
 * 分类本身严格只读且不触碰工作区文件；仅分类为编码任务并在后续通过计划审批后才会解锁写工具。
 */
@ToolMeta(name = ToolNames.CLASSIFY_REQUEST, readOnly = true)
public final class ClassifyRequestTool extends BoundTool.ReadOnly<ClassifyRequestTool.Args> {
    public record Args(@Param(
        desc = "任务类别：PURE_QA（纯知识问答/解释）、RESEARCH（只读调研/代码排查/方案分析）、NEEDS_CLARIFICATION（边界模糊需先澄清）、SIMPLE_EDIT（范围清晰的小改）、COMPLEX_CODING（复杂开发/重构/缺陷修复）",
        enumValues = {
            "PURE_QA", "RESEARCH", "NEEDS_CLARIFICATION", "SIMPLE_EDIT", "COMPLEX_CODING"}) String category,
        @Param(desc = "简明分类依据（1-2 句）") String reason,
        @Param(desc = "本次任务是否需要修改代码或工作区文件；仅 SIMPLE_EDIT / COMPLEX_CODING 可为 true") boolean needsCodeChanges,
        @Param(desc = "当 category 为 NEEDS_CLARIFICATION 时必填的具体澄清问题列表", required = false) List<
            String> clarificationQuestions){
    }

    private final WorkflowGuard guard;

    public ClassifyRequestTool(WorkflowGuard guard) {
        super(Args.class);
        this.guard = Objects.requireNonNull(guard, "guard must not be null");
    }

    @Override
    public String execute(Args args) {
        WorkflowGuard.RequestCategory parsed;
        try {
            parsed = WorkflowGuard.RequestCategory.parse(args.category());
        } catch (IllegalArgumentException e) {
            return "ERROR: 非法任务类别 " + args.category()
                + "；必须是 PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING";
        }
        return guard.recordClassification(parsed, args.reason(), args.needsCodeChanges(),
            args.clarificationQuestions());
    }
}
