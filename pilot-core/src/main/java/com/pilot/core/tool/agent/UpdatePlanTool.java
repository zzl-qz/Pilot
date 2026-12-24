package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolNames;
import com.pilot.core.plan.PlanItem;
import com.pilot.core.plan.PlanSink;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;

/**
 * 将多步任务外化为可持久化恢复的 checklist，通过 {@link PlanSink} 落库并广播计划更新
 * <p>
 * 声明为只读工具：不修改工作区文件，在任意权限档位均放行。
 */
@ToolMeta(name = ToolNames.UPDATE_PLAN, readOnly = true)
public class UpdatePlanTool extends BoundTool.ReadOnly<UpdatePlanTool.Args> {

    public record StepArg(
            @Param(desc = "步骤描述") String step,
            @Param(desc = "步骤状态；blocked/skipped 必须同时在 note 写原因",
                    enumValues = {PlanItem.PENDING, PlanItem.IN_PROGRESS, PlanItem.COMPLETED, PlanItem.BLOCKED,
                            PlanItem.SKIPPED}) String status,
            @Param(desc = "可选说明；blocked/skipped 时必填原因", required = false) String note,
            @Param(desc = "该步骤完成后的明确验证方式（测试命令、单测类名或可观测验收标准）；编码任务提交计划审批时每步必填",
                    required = false) String verification) {
    }

    public record Args(
            @Param(desc = "本次更新的原因（可选）", required = false) String explanation,
            @Param(desc = "完整步骤列表，整体替换上一次的计划；大型任务按 5–12 个可验证步骤拆分") List<StepArg> plan) {
    }

    private final PlanSink sink; // 计划落库与事件发布接收器
    private final Supplier<List<PlanItem>> current; // 当前已落库计划提供器（用于保住已完成步骤）

    public UpdatePlanTool(PlanSink sink) {
        this(sink, List::of);
    }

    public UpdatePlanTool(PlanSink sink, Supplier<List<PlanItem>> current) {
        super(Args.class);
        this.sink = Checks.isNotNull(sink, "计划接收器不能为空");
        this.current = current == null ? List::of : current;
    }

    @Override
    public String execute(Args args) {
        ArrayList<PlanItem> items = new ArrayList<>();
        for (StepArg entry : args.plan()) {
            try {
                items.add(new PlanItem(
                        entry.step(),
                        entry.status(),
                        entry.note() == null ? "" : entry.note(),
                        entry.verification() == null ? "" : entry.verification()));
            } catch (IllegalArgumentException e) {
                return "ERROR: " + e.getMessage();
            }
        }

        // 保留既有已完成步骤，并校验同一时间最多只有一个进行中步骤
        items = keepCompleted(items);
        long running = items.stream().filter(item -> PlanItem.IN_PROGRESS.equals(item.status())).count();
        if (running > 1) {
            return "ERROR: 同一时间最多一个步骤处于 in_progress，当前有 " + running + " 个";
        }

        sink.update(List.copyOf(items), args.explanation() == null ? "" : args.explanation());
        long done = items.stream().filter(PlanItem::done).count();

        // 将完整计划回传给模型作为后续步骤唯一副本，不再依赖每轮重写系统提示词
        StringBuilder detail = new StringBuilder("Plan updated（")
                .append(done).append('/').append(items.size()).append(" 已完成）\n");
        for (PlanItem item : items) {
            detail.append("- [").append(item.status()).append("] ").append(item.step());
            if (!item.verification().isBlank()) {
                detail.append(" [验证: ").append(item.verification()).append(']');
            }
            if (!item.note().isBlank()) {
                detail.append("（").append(item.note()).append("）");
            }
            detail.append('\n');
        }
        return detail.toString();
    }

    /**
     * 已完成步骤即使在重写计划时被漏掉，也保留在清单前部，防止退回未完成状态
     */
    private ArrayList<PlanItem> keepCompleted(ArrayList<PlanItem> incoming) {
        List<PlanItem> previous = current.get();
        if (previous == null || previous.isEmpty()) {
            return incoming;
        }

        // 先收集上版计划里已经勾掉的步骤；同名步骤在新计划里锁定为 COMPLETED，被漏掉的补回列表最前面
        LinkedHashMap<String, PlanItem> kept = new LinkedHashMap<>();
        for (PlanItem old : previous) {
            if (old.done()) {
                kept.put(old.step(), new PlanItem(old.step(), PlanItem.COMPLETED, old.note(), old.verification()));
            }
        }
        ArrayList<PlanItem> merged = new ArrayList<>();
        for (PlanItem item : incoming) {
            PlanItem done = kept.remove(item.step());
            merged.add(done == null ? item : done);
        }
        merged.addAll(0, kept.values());
        return merged;
    }
}
