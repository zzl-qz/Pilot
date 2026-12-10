package com.pilot.core.tool.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * {@code update_plan}：让模型把多步任务外化成可读的 checklist。
 *
 * <p>参数与 Codex 保持一致（explanation + plan[{step,status}]），减少模型适配成本；
 * 区别是这里通过 {@link PlanSink} 落库并发事件，因为我们要求计划能跨进程恢复。
 *
 * <p>声明为只读：它不碰文件系统，因此任何权限档位都应放行。
 */
@ToolMeta(name = ToolNames.UPDATE_PLAN, readOnly = true)
public final class UpdatePlanTool extends BoundTool.ReadOnly<UpdatePlanTool.Args> {
    public record StepArg(@Param(desc = "步骤描述") String step,
        @Param(desc = "步骤状态；blocked/skipped 必须同时在 note 写原因", enumValues = {
            PlanItem.PENDING, PlanItem.IN_PROGRESS, PlanItem.COMPLETED, PlanItem.BLOCKED,
            PlanItem.SKIPPED}) String status,
        @Param(desc = "可选说明；blocked/skipped 时必填原因", required = false) String note,
        @Param(desc = "该步骤完成后的明确验证方式（测试命令、单测类名或可观测验收标准）；编码任务提交计划审批时每步必填", required = false) String verification){
    }

    public record Args(@Param(desc = "本次更新的原因（可选）", required = false) String explanation,
        @Param(desc = "完整步骤列表，整体替换上一次的计划；大型任务按 5–12 个可验证步骤拆分") List<StepArg> plan) {
    }

    private final PlanSink sink;
    private final Supplier<List<PlanItem>> current;

    public UpdatePlanTool(PlanSink sink) {
        this(sink, List::of);
    }

    /** current 提供这次更新之前已经落库的计划，用来保住已完成步骤。 */
    public UpdatePlanTool(PlanSink sink, Supplier<List<PlanItem>> current) {
        super(Args.class);
        this.sink = Objects.requireNonNull(sink, "sink must not be null");
        this.current = current == null ? List::of : current;
    }

    @Override
    public String execute(Args args) {
        ArrayList<PlanItem> items = new ArrayList<>();
        for (StepArg entry : args.plan()) {
            try {
                items.add(new PlanItem(entry.step(), entry.status(), entry.note() == null ? "" : entry.note(),
                    entry.verification() == null ? "" : entry.verification()));
            } catch (IllegalArgumentException e) {
                return "ERROR: " + e.getMessage();
            }
        }
        items = keepCompleted(items);
        long running = items.stream().filter(item -> PlanItem.IN_PROGRESS.equals(item.status())).count();
        if (running > 1) {
            return "ERROR: 同一时间最多一个步骤处于 in_progress，当前有 " + running + " 个";
        }
        sink.update(List.copyOf(items), args.explanation() == null ? "" : args.explanation());
        long done = items.stream().filter(PlanItem::done).count();
        // 把完整计划回给模型，作为后续步骤的唯一可见副本；不再依赖每轮重写 system 的 planBrief。
        StringBuilder detail =
            new StringBuilder("Plan updated（").append(done).append("/").append(items.size()).append(" 已完成）\n");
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

    /** 已完成的步骤即使这次换了说法被漏掉，也留在清单前面，不能退回未做。 */
    private ArrayList<PlanItem> keepCompleted(ArrayList<PlanItem> incoming) {
        List<PlanItem> previous = current.get();
        if (previous == null || previous.isEmpty()) {
            return incoming;
        }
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
