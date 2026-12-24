package com.pilot.server.pipeline;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.prompt.PromptLibrary;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.pipeline.AgenticMapReduceRunner.Finding;
import com.pilot.server.pipeline.DeterministicSelectorEngine.SelectionResult;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 负责把各批次的问题写成一份报告。即使模型没能写出总结，也保留位置、建议和没查完的范围。
 */
@Slf4j
final class MapReduceReducer {

    private static final String REDUCER_PROMPT = "mapreduce/reducer"; // 汇总去重系统提示词模板名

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

    /** 连候选都没找到时，报告只交代扫描范围和所用规则。 */
    static String formatEmptySelectionReport(SelectionResult selection) {
        return "## Agentic MapReduce 结果（`" + selection.selectorName() + "` v" + selection.selectorVersion()
            + "）\n未匹配到任何候选目标（扫描文件 " + selection.scannedFiles() + " 个，引擎：" + selection.engineUsed() + "）。"
            + (selection.engineNote().isBlank() ? "" : "\n> " + selection.engineNote());
    }

    /** 把已去重的问题交给模型写总结，模型不可用时直接列出原始问题。 */
    static String reduce(ReduceContext ctx, String reducePrompt, ModelClient model, BooleanSupplier cancelled) {
        return reduce(ctx, reducePrompt, model, cancelled, PromptLibrary.standard());
    }

    static String reduce(ReduceContext ctx, String reducePrompt, ModelClient model, BooleanSupplier cancelled,
        PromptLibrary prompts) {
        SelectionResult selection = ctx.getSelection();
        String warnings = buildCoverageWarnings(ctx);
        // 没有条目可汇总也要交代哪些批次没查完。
        if (ctx.getDeduplicated().isEmpty()) {
            return formatEmptyFindingsReport(ctx, warnings);
        }
        if (cancelled.getAsBoolean()) {
            return fallbackReducedMarkdown(ctx, warnings);
        }
        // 把失败和漏查的数量一并告诉模型，免得把局部结果写成全部通过。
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
            PromptLibrary activePrompts = prompts == null ? PromptLibrary.standard() : prompts;
            String systemPrompt = activePrompts.render(REDUCER_PROMPT, Map.of()).strip();
            ModelResponse reduced =
                model.chat(List.of(Message.system(systemPrompt), Message.user(reducerInput.toString())), List.of());
            if (reduced != null && reduced.content() != null && !reduced.content().isBlank()) {
                return formatReducedReport(ctx, warnings, reduced.content().strip());
            }
        } catch (RuntimeException e) {
            log.warn("Reducer Agent 调用失败，回退确定性汇总: {}", e.getMessage());
        }
        // 写总结失败不能丢掉已经查出的问题。
        return fallbackReducedMarkdown(ctx, warnings);
    }

    /** 批次统计和提醒由程序写在报告开头，避免模型遗漏。 */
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

    /** 查到了代码却没收到问题时，根据实际完成的范围下结论。 */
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
        // 只要有一批失败，没收到问题也不能当作检查通过。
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

    /** 分别说明哪些没做完、哪些没分到批次、哪些在挑选时就被截掉了。 */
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
        // 挑选时就被截掉的部分没有进入候选列表，不能只看前面的批次统计。
        if (ctx.getSelection().truncated()) {
            out.append("> ⚠️ 提示：选择器命中候选已达上限并被截断。\n");
        }
        return out.toString();
    }

    /** 无需再请求模型，照原顺序把问题逐条列出来。 */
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
        // 留下文件和行号方便手动复查，有修改建议才追加。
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
