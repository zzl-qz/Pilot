package com.pilot.core.tool.agent;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.memory.MemoryType;
import com.pilot.core.tool.BoundTool;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * 按 {@code slug} 读取外置记忆正文，或按关键词与分类检索已采纳记忆
 * <p>
 * 配合启动时注入的静态薄索引按需调用，陈旧度提示在读取时动态计算，避免改写系统提示词破坏前缀缓存。
 */
@ToolMeta(name = ReadMemoryTool.NAME, parallelSafe = true)
public class ReadMemoryTool extends BoundTool.ParallelReadOnly<ReadMemoryTool.Args> {

    public static final String NAME = "read_memory"; // 工具注册名称

    static final int STALE_DAYS = 7; // 触发陈旧度提示的间隔天数阈值
    private static final int SEARCH_LIMIT = 20; // 单次检索最多返回条目数

    public record Args(
            @Param(required = false, desc = "MEMORY.md 索引条目前方方括号中的记忆标识 slug（按条读取必填其一）") String slug,
            @Param(required = false, desc = "按关键词检索已采纳记忆的标题与正文（不传 slug 时使用）") String query,
            @Param(required = false, enumValues = {"user", "feedback", "project", "reference"},
                    desc = "可选：检索时按闭合分类过滤") String type,
            @Param(required = false, enumValues = {MemoryStore.SCOPE_PROJECT, MemoryStore.SCOPE_USER},
                    desc = "可选：project 或 user；留空先查当前项目记忆再查个人全局记忆") String scope) {
    }

    private final MemoryStore store; // 外置记忆存储
    private final Path workspace; // 当前工作区路径
    private final Clock clock; // 用于计算陈旧度的时钟

    public ReadMemoryTool(MemoryStore store, Path workspace) {
        this(store, workspace, Checks.isNotNull(store, "记忆存储不能为空").clock());
    }

    public ReadMemoryTool(MemoryStore store, Path workspace, Clock clock) {
        super(Args.class);
        this.store = Checks.isNotNull(store, "记忆存储不能为空");
        this.workspace = Checks.isNotNull(workspace, "工作区路径不能为空");
        this.clock = Checks.isNotNull(clock, "时钟不能为空");
    }

    // 按入参路由：给了 slug 读单条详情，否则按 query/type 检索已采纳记忆列表
    @Override
    public String execute(Args args) {
        // 优先走按 slug 精准读取
        if (args.slug() != null && !args.slug().isBlank()) {
            return readSingleEntry(args.slug(), args.scope());
        }

        // 未给 slug 时必须至少提供 query 或 type 之一，校验分类合法后执行检索
        if ((args.query() == null || args.query().isBlank()) && (args.type() == null || args.type().isBlank())) {
            return "ERROR: 请提供 slug（读取单条详情）或 query / type（检索记忆列表）";
        }
        MemoryType type;
        try {
            type = args.type() == null || args.type().isBlank() ? null : MemoryType.parse(args.type());
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        return searchEntries(args.scope(), args.query(), type);
    }

    // 读取单条记忆全文，并按更新时间动态补上陈旧度提醒
    private String readSingleEntry(String slug, String scope) {
        Optional<MemoryStore.Entry> found;
        try {
            found = store.readEntry(workspace, scope, slug);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (found.isEmpty()) {
            return "ERROR: 未找到记忆条目 " + slug;
        }

        // 拼装元信息头、可选陈旧提示与正文内容
        MemoryStore.Entry entry = found.get();
        String staleNote = staleCaveat(entry.updated());
        return "[" + entry.slug() + "] scope=" + entry.scope() + " type=" + entry.type()
                + (entry.updated().isEmpty() ? "" : " updated=" + entry.updated())
                + "\n标题：" + entry.title() + staleNote + "\n\n" + entry.body();
    }

    // 按作用域、关键词与分类检索最多 20 条记忆摘要
    private String searchEntries(String scope, String query, MemoryType type) {
        List<MemoryStore.Entry> hits;
        try {
            hits = store.searchEntries(workspace, scope, query, type, SEARCH_LIMIT);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (hits.isEmpty()) {
            return "未找到匹配的记忆条目。";
        }

        // 逐条输出 [slug] (scope/type, date) 标题与补充说明
        StringBuilder out = new StringBuilder();
        for (MemoryStore.Entry entry : hits) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append("- [").append(entry.slug()).append("] (").append(entry.scope()).append('/').append(entry.type());
            if (!entry.updated().isEmpty()) {
                out.append(", ").append(entry.updated());
            }
            out.append(") ").append(entry.title());
            if (!entry.description().isEmpty() && !entry.description().equals(entry.title())) {
                out.append(" — ").append(entry.description());
            }
        }
        return out.toString();
    }

    // 记忆超过 7 天未更新时提醒模型核对当前代码，防拿过时结论当事实
    private String staleCaveat(String updated) {
        if (updated == null || updated.isBlank()) {
            return "";
        }
        try {
            LocalDate updatedDate = LocalDate.parse(updated.strip());
            long ageDays = ChronoUnit.DAYS.between(updatedDate, LocalDate.now(clock));
            if (ageDays >= STALE_DAYS) {
                return "\n提示：该记忆更新于 " + updatedDate + "（距今 " + ageDays + " 天），若涉及代码路径、符号或配置现状，请先查证当前代码再采信。";
            }
        } catch (DateTimeParseException ignored) {
            // 非标准日期字段忽略陈旧度提示，不阻断正常读取
        }
        return "";
    }
}
