package com.pilot.server.pipeline;

import java.util.List;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.pipeline.AgenticMapReduceRunner.Finding;
import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * MapReduce 汇总报告生成器：调用 Reducer Agent 聚合去重后的分片发现，并在取消或模型异常时回退至确定性 Markdown 汇总。
 */
@Slf4j
final class MapReduceReducer {

    private static final String REDUCER_SYSTEM_PROMPT = """
        你是 Agentic MapReduce 的汇总去重 Reducer Agent。
        你会收到来自多个并行 Map 分片的结构化发现列表。请：
        1. 合并相同根因或重复文件的发现（保留最完整的一条并标注影响范围）；
        2. 按 HIGH -> MEDIUM -> LOW 严重度排序；
        3. 输出精炼、可直接执行的 Markdown 报告（总览统计 + 分级清单 + 统一迁移/修复建议），禁止倾倒原始源码。
        """;

    @Getter
    static class ReduceContext {
        private final SelectionResult selection; // 选择器命中上下文
        private final int shardCount; // 实际派发的分片总数
        private final int failedShards; // 失败或取消的分片数
        private final int droppedCandidates; // 超分片上限被丢弃的候选数
        private final List<Finding> deduplicated; // 确定性主键去重后的发现列表

        ReduceContext(SelectionResult selection, int shardCount, int failedShards, int droppedCandidates,
            List<Finding> deduplicated) {
            this.selection = selection;
            this.shardCount = shardCount;
            this.failedShards = failedShards;
            this.droppedCandidates = droppedCandidates;
            this.deduplicated = deduplicated;
        }
    }

    private MapReduceReducer() {
    }

    static String formatEmptySelectionReport(SelectionResult selection) {
        return "## Agentic MapReduce 结果（`" + selection.selectorName() + "` v" + selection.selectorVersion()
            + "）\n未匹配到任何候选目标（扫描文件 " + selection.scannedFiles() + " 个，引擎：" + selection.engineUsed() + "）。"
            + (selection.engineNote().isBlank() ? "" : "\n> " + selection.engineNote());
    }

    static String reduce(ReduceContext ctx, String reducePrompt, ModelClient model, BooleanSupplier cancelled) {
        SelectionResult selection = ctx.getSelection();
        String warnings = buildCoverageWarnings(ctx);
        if (ctx.getDeduplicated().isEmpty()) {
            return formatEmptyFindingsReport(ctx, warnings);
        }
        if (cancelled.getAsBoolean()) {
            return fallbackReducedMarkdown(ctx, warnings);
        }
        StringBuilder reducerInput = new StringBuilder();
        reducerInput.append("选择器：").append(selection.selectorName()).append(" v").append(selection.selectorVersion())
            .append("（引擎：").append(selection.engineUsed()).append("，候选 ").append(selection.candidates().size())
            .append(" 处，并行分片 ").append(ctx.getShardCount()).append(" 个");
        if (ctx.getFailedShards() > 0) {
            reducerInput.append("，失败/取消分片 ").append(ctx.getFailedShards()).append(" 个");
        }
        if (ctx.getDroppedCandidates() > 0) {
            reducerInput.append("，超上限未覆盖候选 ").append(ctx.getDroppedCandidates()).append(" 处");
        }
        reducerInput.append("）\n");
        if (reducePrompt != null && !reducePrompt.isBlank()) {
            reducerInput.append("汇总要求：").append(reducePrompt.strip()).append('\n');
        }
        reducerInput.append("\n去重后的分片发现（JSON）：\n")
            .append(Jsons.mapper().writeValueAsString(ctx.getDeduplicated()));

        try {
            ModelResponse reduced = model
                .chat(List.of(Message.system(REDUCER_SYSTEM_PROMPT), Message.user(reducerInput.toString())), List.of());
            if (reduced != null && reduced.content() != null && !reduced.content().isBlank()) {
                return formatReducedReport(ctx, warnings, reduced.content().strip());
            }
        } catch (RuntimeException e) {
            log.warn("Reducer Agent 调用失败，回退确定性汇总: {}", e.getMessage());
        }
        return fallbackReducedMarkdown(ctx, warnings);
    }

    private static String formatReducedReport(ReduceContext ctx, String warnings, String content) {
        SelectionResult selection = ctx.getSelection();
        StringBuilder header = new StringBuilder();
        header.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append(" · 候选 ").append(selection.candidates().size())
            .append(" / 分片 ").append(ctx.getShardCount()).append(" / 去重后 ")
            .append(ctx.getDeduplicated().size()).append(" 项）\n");
        if (!selection.engineNote().isBlank()) header.append("> ").append(selection.engineNote()).append('\n');
        header.append(warnings).append('\n');
        return header + content;
    }

    private static String formatEmptyFindingsReport(ReduceContext ctx, String warnings) {
        SelectionResult selection = ctx.getSelection();
        StringBuilder out = new StringBuilder();
        out.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append("）\n- 引擎：").append(selection.engineUsed()).append("（候选 ")
            .append(selection.candidates().size()).append(" 处 / ").append(ctx.getShardCount()).append(" 分片）\n");
        if (!selection.engineNote().isBlank()) {
            out.append("> ").append(selection.engineNote()).append('\n');
        }
        out.append(warnings);
        if (ctx.getFailedShards() > 0) {
            out.append("- 结论：本次分析未完整完成（失败/取消分片 ").append(ctx.getFailedShards()).append('/')
                .append(ctx.getShardCount()).append(" 个），存在未复核分片，不能判定无问题或全部通过。");
        } else if (ctx.getDroppedCandidates() > 0) {
            out.append("- 结论：已执行的分片未发现需要处理的有效问题，但仍有 ").append(ctx.getDroppedCandidates())
                .append(" 处候选因超出分片上限未纳入分析，不可视为全量通过。");
        } else {
            out.append("- 结论：经并行分片复核，未发现需要处理的有效问题。");
        }
        return out.toString().strip();
    }

    private static String buildCoverageWarnings(ReduceContext ctx) {
        StringBuilder out = new StringBuilder();
        if (ctx.getFailedShards() > 0) {
            out.append("> ⚠️ 警告：共 ").append(ctx.getFailedShards()).append('/').append(ctx.getShardCount())
                .append(" 个并行 Map 分片执行失败或被取消，结果不完整，不可视为全部通过。\n");
        }
        if (ctx.getDroppedCandidates() > 0) {
            out.append("> ⚠️ 警告：受最大分片上限（").append(AgenticMapReduceRunner.MAX_SHARDS).append("）限制，另有 ")
                .append(ctx.getDroppedCandidates()).append(" 处候选未纳入本轮 Map 分析（可增大 shard_size 或收窄选择器范围）。\n");
        }
        if (ctx.getSelection().truncated()) {
            out.append("> ⚠️ 提示：选择器命中候选已达上限并被截断。\n");
        }
        return out.toString();
    }

    private static String fallbackReducedMarkdown(ReduceContext ctx, String warnings) {
        SelectionResult selection = ctx.getSelection();
        List<Finding> items = ctx.getDeduplicated();
        StringBuilder out = new StringBuilder();
        out.append("## Agentic MapReduce 汇总（`").append(selection.selectorName()).append("` v")
            .append(selection.selectorVersion()).append(" · 候选 ").append(selection.candidates().size()).append(" / 分片 ")
            .append(ctx.getShardCount()).append(" / 去重后 ").append(items.size()).append(" 项）\n");
        if (!selection.engineNote().isBlank()) {
            out.append("> ").append(selection.engineNote()).append('\n');
        }
        out.append(warnings);
        for (Finding f : items) {
            out.append("- [").append(f.severity()).append("] `").append(f.file()).append(':').append(f.line())
                .append("` (").append(f.category()).append(")：").append(f.summary());
            if (!f.fix().isEmpty()) {
                out.append(" → 建议：").append(f.fix());
            }
            out.append('\n');
        }
        return out.toString().strip();
    }
}
