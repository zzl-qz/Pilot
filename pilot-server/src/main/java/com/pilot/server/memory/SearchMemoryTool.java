package com.pilot.server.memory;

import java.nio.file.Path;
import java.util.List;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * {@code search_memory} 工具：在任务开始前或排查期间主动搜索长期持久记忆库（含会话自动提炼的发现、决策、踩坑与外置记忆主题）。
 */
@ToolMeta(name = ToolNames.SEARCH_MEMORY, readOnly = true, parallelSafe = true)
public class SearchMemoryTool extends BoundTool.ParallelReadOnly<SearchMemoryTool.Args> {

    private static final int DEFAULT_LIMIT = 5; // 默认返回记忆条数
    private static final int MAX_LIMIT = 15; // 工具调用允许的最大返回条数

    public record Args(@Param(desc = "搜索关键词（模块名、报错信息、技术决策或任务主题）", required = false) String query,
        @Param(desc = "返回条数上限（默认 5，最大 15）", required = false) Integer limit) {
    }

    private final MemoryService memories; // 长期记忆检索服务
    private final Path workspace; // 当前会话绑定的工作区目录

    public SearchMemoryTool(MemoryService memories, Path workspace) {
        super(Args.class);
        this.memories = Checks.isNotNull(memories, "MemoryService 不能为空");
        this.workspace = Checks.isNotNull(workspace, "工作区路径不能为空");
    }

    @Override
    public String description() {
        return "搜索当前工作区的持久记忆库（历史踩坑、关键决策、仓库发现与已保存记忆主题），执行新任务前先检索背景，避免从零摸索或重踩旧坑。";
    }

    /** 只在当前工作区查记忆，结果附上类型，方便分辨历史决定和踩坑记录。 */
    @Override
    public String execute(Args args) {
        String query = args == null || args.query() == null ? "" : args.query().strip();
        // 请求没写数量时用默认值，写得再大也不能让一次查询占满上下文。
        int limit = args == null || args.limit() == null || args.limit() <= 0
            ? DEFAULT_LIMIT : Math.min(args.limit(), MAX_LIMIT);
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
