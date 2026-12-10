package com.pilot.server.memory;

import java.nio.file.Path;
import java.util.List;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * {@code search_memory}：在任务开始前或排查期间主动搜索长期持久记忆库（含会话自动提炼的发现、决策、踩坑与外置记忆主题）。
 */
@ToolMeta(name = ToolNames.SEARCH_MEMORY, readOnly = true, parallelSafe = true)
public final class SearchMemoryTool extends BoundTool.ParallelReadOnly<SearchMemoryTool.Args> {
    public record Args(@Param(desc = "搜索关键词（模块名、报错信息、技术决策或任务主题）", required = false) String query,
        @Param(desc = "返回条数上限（默认 5，最大 15）", required = false) Integer limit) {
    }

    private final MemoryService memories;
    private final Path workspace;

    public SearchMemoryTool(MemoryService memories, Path workspace) {
        super(Args.class);
        this.memories = memories;
        this.workspace = workspace;
    }

    @Override
    public String description() {
        return "搜索当前工作区的持久记忆库（历史踩坑、关键决策、仓库发现与已保存记忆主题），执行新任务前先检索背景，避免从零摸索或重踩旧坑。";
    }

    @Override
    public String execute(Args args) {
        String query = args == null || args.query() == null ? "" : args.query().strip();
        int limit = args == null || args.limit() == null || args.limit() <= 0 ? 5 : Math.min(args.limit(), 15);
        List<MemoryIndexStore.MemoryHit> hits = memories.search(workspace.toString(), query, limit);
        if (hits.isEmpty()) {
            return "持久记忆库中暂无匹配记录。";
        }
        StringBuilder out = new StringBuilder("## 持久记忆检索结果\n");
        for (MemoryIndexStore.MemoryHit hit : hits) {
            out.append("- [").append(hit.kind()).append("] **").append(hit.title()).append("**：").append(hit.content())
                .append('\n');
        }
        return out.toString().strip();
    }
}
