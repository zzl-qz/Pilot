package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.RequestCategory;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.util.List;

/**
 * {@code classify_request} 工具：写入前区分用户意图，具体是否放行精确编辑由工作流结合会话权限与指定路径判断
 */
@ToolMeta(name = ToolNames.CLASSIFY_REQUEST, readOnly = true)
public class ClassifyRequestTool extends BoundTool.ReadOnly<ClassifyRequestTool.Args> {

    public record Args(
            @Param(
                    desc = "任务类别：PURE_QA（问答）、RESEARCH（只读）、NEEDS_CLARIFICATION（需澄清）、SIMPLE_EDIT（点名文件的低风险小改）、COMPLEX_CODING（复杂、高风险或用户要求先确认）",
                    enumValues = {"PURE_QA", "RESEARCH", "NEEDS_CLARIFICATION", "SIMPLE_EDIT", "COMPLEX_CODING"}
            ) String category,
            @Param(desc = "简明分类依据（1-2 句）") String reason,
            @Param(desc = "本次任务是否需要修改代码或工作区文件；仅 SIMPLE_EDIT / COMPLEX_CODING 可为 true") boolean needsCodeChanges,
            @Param(desc = "当 category 为 NEEDS_CLARIFICATION 时必填的具体澄清问题列表", required = false) List<String> clarificationQuestions) {
    }

    private final WorkflowGuard guard; // 关联的运行时工作流守卫

    public ClassifyRequestTool(WorkflowGuard guard) {
        super(Args.class);
        this.guard = Checks.isNotNull(guard, "guard 不能为空");
    }

    /**
     * 把模型传来的分类字符串解析成枚举，再交给守卫落地状态切换
     */
    @Override
    public String execute(Args args) {
        // 先校验类别名是否合法，拼错的话直接打回提示列表，不碰守卫状态
        RequestCategory parsed;
        try {
            parsed = RequestCategory.parse(args.category());
        } catch (IllegalArgumentException e) {
            return "ERROR: 非法任务类别 " + args.category()
                    + "；必须是 PURE_QA / RESEARCH / NEEDS_CLARIFICATION / SIMPLE_EDIT / COMPLEX_CODING";
        }

        // 解析通过后把分类依据和待澄清问题一起登记进状态机
        return guard.recordClassification(parsed, args.reason(), args.needsCodeChanges(),
                args.clarificationQuestions());
    }
}
