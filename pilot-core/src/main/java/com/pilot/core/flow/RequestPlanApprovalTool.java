package com.pilot.core.flow;

import com.pilot.core.flow.WorkflowGuard.PlanSubmission;
import com.pilot.core.flow.WorkflowGuard.PlanSubmissionResult;
import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * {@code request_plan_approval} 工具：校验计划非空且每步含验证方式，落盘 {@code plan.md} 后等待用户确认
 */
@ToolMeta(name = ToolNames.REQUEST_PLAN_APPROVAL, readOnly = true)
public class RequestPlanApprovalTool extends BoundTool.ReadOnly<RequestPlanApprovalTool.Args> {

    public record StepArg(
            @Param(desc = "步骤描述") String step,
            @Param(desc = "该步骤完成后的明确验证方式（测试命令、单测类名或可观测验收标准）") String verification,
            @Param(desc = "可选备注", required = false) String note) {
    }

    public record Args(
            @Param(desc = "实施计划核心方案摘要（涉及模块、关键改动与风险）") String summary,
            @Param(desc = "整体验证与测试策略（将运行哪些项目测试命令，若项目无测试则说明如何先补测）") String testStrategy,
            @Param(desc = "可选：完整任务分解列表（若此前已通过 update_plan 提交过带 verification 的完整步骤，可省略）", required = false) List<StepArg> plan) {
    }

    private final WorkflowGuard guard; // 关联的运行时工作流守卫
    private final PlanSink planSink; // 计划列表同步输出槽
    private final Supplier<List<PlanItem>> currentPlan; // 已提交计划的回退读取器

    public RequestPlanApprovalTool(WorkflowGuard guard, PlanSink planSink, Supplier<List<PlanItem>> currentPlan) {
        super(Args.class);
        this.guard = Checks.isNotNull(guard, "guard 不能为空");
        this.planSink = planSink;
        this.currentPlan = currentPlan == null ? List::of : currentPlan;
    }

    /**
     * 组装计划步骤、同步给界面计划面板，再交给工作流守卫走审批流
     */
    @Override
    public String execute(Args args) {
        // 先把入参或历史计划转成标准 PlanItem，格式不对直接打回
        List<PlanItem> items = resolvePlan(args);
        if (items == null) {
            return "ERROR: 计划步骤格式无效，请检查 step 与 verification 字段。";
        }

        // 本次新传了步骤列表时顺手同步给 UI 面板，让用户看到最新分解
        if (args.plan() != null && !args.plan().isEmpty() && planSink != null) {
            planSink.update(items, "提交编码前计划等待用户审批");
        }

        // 提交给工作流守卫落盘 plan.md 并挂起等待审批
        PlanSubmissionResult result =
                guard.submitPlanForApproval(new PlanSubmission(args.summary(), args.testStrategy(), items));
        return result.message();
    }

    /**
     * 解析本次提交的步骤清单：没传就复用之前 update_plan 存好的清单，传了就逐条转成 PENDING 项
     */
    private List<PlanItem> resolvePlan(Args args) {
        // 省略 plan 字段时兜底取会话里已有的计划列表，避免模型重复搬运
        if (args.plan() == null || args.plan().isEmpty()) {
            List<PlanItem> existing = currentPlan.get();
            return existing == null ? List.of() : existing;
        }

        // 把每条参数封装成不可变 PlanItem，任意一条缺必填内容就返回 null 让外层报错
        List<PlanItem> built = new ArrayList<>(args.plan().size());
        for (StepArg step : args.plan()) {
            try {
                built.add(new PlanItem(
                        step.step(), PlanItem.PENDING,
                        step.note() == null ? "" : step.note(),
                        step.verification() == null ? "" : step.verification()));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return List.copyOf(built);
    }
}
