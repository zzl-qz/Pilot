package com.pilot.core.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code request_plan_approval}：编码前强制计划审批卡点工具。
 *
 * <p>校验计划非空且每一步均写明验证方式（{@code verification}），落盘至工作区
 * {@code .pilot/workflows/<sessionId>/plan.md} 后暂停等待用户明确确认；确认前不解锁任何写工具。
 */
@ToolMeta(name = ToolNames.REQUEST_PLAN_APPROVAL, readOnly = true)
public final class RequestPlanApprovalTool extends BoundTool.ReadOnly<RequestPlanApprovalTool.Args> {
    public record StepArg(@Param(desc = "步骤描述") String step,
        @Param(desc = "该步骤完成后的明确验证方式（测试命令、单测类名或可观测验收标准）") String verification,
        @Param(desc = "可选备注", required = false) String note) {
    }

    public record Args(@Param(desc = "实施计划核心方案摘要（涉及模块、关键改动与风险）") String summary,
        @Param(desc = "整体验证与测试策略（将运行哪些项目测试命令，若项目无测试则说明如何先补测）") String testStrategy,
        @Param(desc = "可选：完整任务分解列表（若此前已通过 update_plan 提交过带 verification 的完整步骤，可省略）", required = false) List<
            StepArg> plan) {
    }

    private final WorkflowGuard guard;
    private final PlanSink planSink;
    private final Supplier<List<PlanItem>> currentPlan;

    public RequestPlanApprovalTool(WorkflowGuard guard, PlanSink planSink, Supplier<List<PlanItem>> currentPlan) {
        super(Args.class);
        this.guard = Objects.requireNonNull(guard, "guard must not be null");
        this.planSink = planSink;
        this.currentPlan = currentPlan == null ? List::of : currentPlan;
    }

    @Override
    public String execute(Args args) {
        List<PlanItem> items = resolvePlan(args);
        if (items == null) {
            return "ERROR: 计划步骤格式无效，请检查 step 与 verification 字段。";
        }
        if (args.plan() != null && !args.plan().isEmpty() && planSink != null) {
            planSink.update(items, "提交编码前计划等待用户审批");
        }
        WorkflowGuard.PlanSubmissionResult result =
            guard.submitPlanForApproval(new WorkflowGuard.PlanSubmission(args.summary(), args.testStrategy(), items));
        return result.message();
    }

    private List<PlanItem> resolvePlan(Args args) {
        if (args.plan() == null || args.plan().isEmpty()) {
            List<PlanItem> existing = currentPlan.get();
            return existing == null ? List.of() : existing;
        }
        ArrayList<PlanItem> built = new ArrayList<>(args.plan().size());
        for (StepArg step : args.plan()) {
            try {
                built.add(new PlanItem(step.step(), PlanItem.PENDING, step.note() == null ? "" : step.note(),
                    step.verification() == null ? "" : step.verification()));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return List.copyOf(built);
    }
}
