package com.pilot.core.tool.agent;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.memory.MemoryType;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.WritesFiles;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 将值得跨会话沉淀的条目写入外置候选区或管理已采纳记忆（不修改目标代码仓库）
 * <p>
 * 仍实现 {@link WritesFiles} 以走写操作权限档位控制，同时 {@link #changedPath(ToolCall)} 始终返回 {@code null}，避免标脏工作区检查。
 */
@ToolMeta(name = "remember")
public class RememberTool extends BoundTool<RememberTool.Args> implements WritesFiles {

    private static final int LIST_LIMIT = 30; // 列出已采纳记忆的条数上限

    public record Args(
            @Param(desc = "操作类型：save（默认，记入候选区）/ update（按 slug 更新已采纳记忆）/ delete（按 slug 删除过期或冲突记忆）/ list（列出现有记忆与草稿）",
                    enumValues = {"save", "update", "delete", "list"}, required = false) String action,
            @Param(desc = "要沉淀或更新的一条经验/决策/偏好/外部指针，一行以内；含时间必须用绝对日期 YYYY-MM-DD（save/update 必填）",
                    required = false) String note,
            @Param(desc = "闭合分类：user(用户背景) / feedback(偏好与踩坑，默认) / project(项目决策) / reference(外部系统链接)",
                    enumValues = {"user", "feedback", "project", "reference"}, required = false) String type,
            @Param(desc = "作用域：project（当前项目）或 user（跨项目个人偏好）；不填时 type=user 默认 user，其余默认 project",
                    enumValues = {MemoryStore.SCOPE_PROJECT, MemoryStore.SCOPE_USER}, required = false) String scope,
            @Param(desc = "已采纳记忆的唯一标识 slug（action=update 或 delete 必填）", required = false) String slug,
            @Param(desc = "简短标题（可选，80 字以内）", required = false) String title,
            @Param(desc = "为什么这样做或触发条件（可选，建议填写）", required = false) String why) {
    }

    private final MemoryStore store; // 外置记忆存储
    private final Path workspace; // 当前工作区路径

    public RememberTool(MemoryStore store, Path workspace) {
        super(Args.class);
        this.store = Checks.isNotNull(store, "记忆存储不能为空");
        this.workspace = Checks.isNotNull(workspace, "工作区路径不能为空");
    }

    // 按 action 分发：默认 save 写待审草稿，支持 list / update / delete 管理已有记忆
    @Override
    public String execute(Args args) {
        // 归一化 action，空值默认走 save
        String action = args.action() == null || args.action().isBlank()
                ? "save" : args.action().strip().toLowerCase(Locale.ROOT);
        String scope = args.scope();
        if ("list".equals(action)) {
            return listMemories(scope);
        }
        if ("delete".equals(action)) {
            return deleteMemory(args.slug(), scope);
        }
        if ("update".equals(action)) {
            return updateMemory(args, scope);
        }
        if (!"save".equals(action)) {
            return "ERROR: 不支持的 action：" + action + "（仅支持 save / update / delete / list）";
        }
        return saveDraft(args, scope);
    }

    @Override
    public String changedPath(ToolCall call) {
        return null;
    }

    // 把一条新经验记入待审阅草稿区，必须经用户在设置里采纳后才会真正注入后续会话
    private String saveDraft(Args args, String scope) {
        String note = args.note();
        if (note == null || note.isBlank()) {
            return "ERROR: 缺少参数 note";
        }

        // 未传 type 时默认归类为 feedback，落盘失败直接转成 ERROR 文案
        MemoryType type;
        try {
            type = MemoryType.parseOrDefault(args.type(), MemoryType.FEEDBACK);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        try {
            MemoryStore.Draft draft = store.addDraft(workspace, scope, type, args.title(), note, args.why());
            return "已记入外置候选区（" + draft.id() + "，作用域 " + draft.scope() + "，分类 " + draft.type()
                    + "，未改动工作区代码）。用户在「设置 → 记忆」审阅采纳后才会注入后续会话。";
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    // 汇总列出已采纳记忆（最多 30 条）与待审阅草稿
    private String listMemories(String scope) {
        try {
            StringBuilder out = new StringBuilder();
            appendEntries(out, store.searchEntries(workspace, scope, null, null, LIST_LIMIT));
            appendDrafts(out, store.listDrafts(workspace));
            return out.toString();
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    // 追加已采纳记忆摘要行
    private static void appendEntries(StringBuilder out, List<MemoryStore.Entry> entries) {
        if (entries.isEmpty()) {
            out.append("已采纳记忆：无");
            return;
        }
        out.append("已采纳记忆（").append(entries.size()).append(" 条）：");
        for (MemoryStore.Entry entry : entries) {
            out.append("\n- [").append(entry.slug()).append("] (").append(entry.scope()).append('/')
                    .append(entry.type()).append(") ").append(entry.title());
        }
    }

    // 追加待审阅草稿摘要行
    private static void appendDrafts(StringBuilder out, List<MemoryStore.Draft> drafts) {
        if (drafts.isEmpty()) return;
        out.append("\n待审阅草稿（").append(drafts.size()).append(" 条）：");
        for (MemoryStore.Draft draft : drafts) {
            out.append("\n- [").append(draft.id()).append("] (").append(draft.scope()).append('/')
                    .append(draft.type()).append(") ").append(draft.title());
        }
    }

    // 按 slug 原地更新已采纳记忆；未传的 type 和 title 沿用原条目值
    private String updateMemory(Args args, String scope) {
        String slug = args.slug();
        if (slug == null || slug.isBlank()) {
            return "ERROR: action=update 缺少参数 slug";
        }
        String note = args.note();
        if (note == null || note.isBlank()) {
            return "ERROR: action=update 缺少参数 note";
        }

        // 先查出原条目以保留原作用域与未改字段，再保存覆盖
        try {
            var existing = store.readEntry(workspace, scope, slug.strip());
            if (existing.isEmpty()) {
                return "ERROR: 未找到可更新的记忆条目：" + slug.strip();
            }
            MemoryStore.Entry current = existing.get();
            String rawType = args.type();
            MemoryType type = rawType == null || rawType.isBlank()
                    ? MemoryType.parseOrDefault(current.type(), MemoryType.FEEDBACK) : MemoryType.parse(rawType);
            String title = args.title();
            MemoryStore.Entry updated = store.saveEntry(workspace, current.scope(), current.slug(), type,
                    title == null || title.isBlank() ? current.title() : title, note, args.why());
            return "已更新记忆条目 [" + updated.slug() + "]（作用域 " + updated.scope() + "，分类 " + updated.type() + "）。";
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    // 按 slug 删除过期或冲突的已采纳记忆
    private String deleteMemory(String slug, String scope) {
        if (slug == null || slug.isBlank()) {
            return "ERROR: action=delete 缺少参数 slug";
        }

        // 先确认条目存在，再按条目实际归属的作用域执行删除
        try {
            var existing = store.readEntry(workspace, scope, slug.strip());
            if (existing.isEmpty()) {
                return "ERROR: 未找到可删除的记忆条目：" + slug.strip();
            }
            MemoryStore.Entry current = existing.get();
            store.deleteEntry(workspace, current.scope(), current.slug());
            return "已删除过期记忆条目 [" + current.slug() + "]（作用域 " + current.scope() + "）。";
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }
}
