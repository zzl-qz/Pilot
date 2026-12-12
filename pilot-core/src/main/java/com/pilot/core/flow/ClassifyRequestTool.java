package com.pilot.core.flow;

import java.util.List;
import java.util.Objects;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code classify_request}：写入前区分用户意图。
 *
 * <p>分类只读。是否允许精确编辑由工作流结合会话权限和用户指定的路径判断。
 */
@ToolMeta(name = ToolNames.CLASSIFY_REQUEST, readOnly = true)
public final class ClassifyRequestTool extends BoundTool.ReadOnly<ClassifyRequestTool.Args> {
    public record Args(@Param(
        desc = "任务类别：PURE_QA（问答）、RESEARCH（只读）、NEEDS_CLARIFICATION（需澄清）、SIMPLE_EDIT（点名文件的低风险小改）、COMPLEX_CODING（复杂、高风险或用户要求先确认）",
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
