package com.pilot.core.tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.memory.MemoryStore;
import com.pilot.core.memory.MemoryType;
import com.pilot.core.message.ToolCall;
import com.pilot.core.workspace.PathValidator;

/**
 * {@code remember}：把值得跨会话记住的条目写入外置候选区（不会修改目标代码仓库）。
 *
 * <p>优先写入 {@link MemoryStore}（位于 Pilot 数据目录），带闭合四分类与 {@code why} 依据；
 * 仅在未装配 {@code MemoryStore} 的纯工作区单测场景下回退写工作区 {@code .pilot/memory-draft.md}。
 * 候选条目不会自动注入提示词，只有用户在「设置 → 记忆」审阅采纳后才进入 {@code MEMORY.md}。
 *
 * <p>仍标记为 {@link WritesFiles} 走写操作权限档位控制（{@code READ_ONLY}/只读规划模式自动剥离，
 * {@code ASK} 需用户批准），但外置模式下 {@link #changedPath(ToolCall)} 返回 {@code null}，
 * 避免标脏工作区代码检查。
 */
public final class RememberTool implements Tool, WritesFiles {

    /** 兼容回退路径：仅无外置 MemoryStore 时使用。 */
    static final String DRAFT_PATH = ".pilot/memory-draft.md";
    private static final String DRAFT_HEADER = """
        # 记忆候选区（agent 沉淀，等待人工审阅）

        这里是 agent 通过 remember 工具追加的候选条目，不会注入任何提示词。
        审阅后把值得长期保留的整理进同目录或工作区的 MEMORY.md（那份才会注入），
        其余直接删除；建议定期清空本文件。
        """;
    private static final int MAX_NOTE_CHARS = MemoryStore.MAX_NOTE_CHARS;

    private final PathValidator paths;
    private final SnapshotSink snapshots;
    private final MemoryStore store;
    private final Path workspace;

    public RememberTool(PathValidator paths) {
        this(paths, SnapshotSink.none());
    }

    public RememberTool(PathValidator paths, SnapshotSink snapshots) {
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.snapshots = snapshots == null ? SnapshotSink.none() : snapshots;
        this.store = null;
        this.workspace = null;
    }

    public RememberTool(MemoryStore store, Path workspace) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null");
        this.paths = null;
        this.snapshots = SnapshotSink.none();
    }

    @Override
    public String name() {
        return "remember";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("action", Map.of("type", "string", "enum", List.of("save", "update", "delete", "list"),
            "description", "操作类型：save（默认，记入候选区）/ update（按 slug 更新已采纳记忆）/ delete（按 slug 删除过期或冲突记忆）/ list（列出现有记忆与草稿）"));
        properties.put("note", ToolSchemas.string("要沉淀或更新的一条经验/决策/偏好/外部指针，一行以内；含时间必须用绝对日期 YYYY-MM-DD（save/update 必填）"));
        properties.put("type", Map.of("type", "string", "enum", List.of("user", "feedback", "project", "reference"),
            "description", "闭合分类：user(用户背景) / feedback(偏好与踩坑，默认) / project(项目决策) / reference(外部系统链接)"));
        properties.put("scope",
            Map.of("type", "string", "enum", List.of(MemoryStore.SCOPE_PROJECT, MemoryStore.SCOPE_USER), "description",
                "作用域：project（当前项目）或 user（跨项目个人偏好）；不填时 type=user 默认 user，其余默认 project"));
        properties.put("slug", ToolSchemas.string("已采纳记忆的唯一标识 slug（action=update 或 delete 必填）"));
        properties.put("title", ToolSchemas.string("简短标题（可选，80 字以内）"));
        properties.put("why", ToolSchemas.string("为什么这样做或触发条件（可选，建议填写）"));
        return ToolSchemas.object(properties, List.of());
    }

    /** 仍走写权限档位（READ_ONLY/plan 模式不可写，ASK 需审批）。 */
    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public String execute(Map<String, Object> args) {
        String rawAction = ToolSupport.stringArg(args, "action");
        String action = rawAction == null || rawAction.isBlank() ? "save" : rawAction.strip().toLowerCase();
        String scope = ToolSupport.stringArg(args, "scope");
        if ("list".equals(action)) {
            return listMemories(scope);
        }
        if ("delete".equals(action)) {
            return deleteMemory(ToolSupport.stringArg(args, "slug"), scope);
        }
        if ("update".equals(action)) {
            return updateMemory(args, scope);
        }
        if (!"save".equals(action)) {
            return "ERROR: 不支持的 action：" + action + "（仅支持 save / update / delete / list）";
        }
        String note = ToolSupport.stringArg(args, "note");
        if (note == null || note.isBlank()) {
            return "ERROR: 缺少参数 note";
        }
        String rawType = ToolSupport.stringArg(args, "type");
        MemoryType type;
        try {
            type = MemoryType.parseOrDefault(rawType, MemoryType.FEEDBACK);
        } catch (IllegalArgumentException e) {
            return "ERROR: " + e.getMessage();
        }
        String title = ToolSupport.stringArg(args, "title");
        String why = ToolSupport.stringArg(args, "why");

        if (store != null) {
            try {
                MemoryStore.Draft draft = store.addDraft(workspace, scope, type, title, note, why);
                return "已记入外置候选区（" + draft.id() + "，作用域 " + draft.scope() + "，分类 " + draft.type()
                    + "，未改动工作区代码）。用户在「设置 → 记忆」审阅采纳后才会注入后续会话。";
            } catch (RuntimeException e) {
                return "ERROR: " + e.getMessage();
            }
        }
        return writeLegacyDraft(type, note, why);
    }

    private String listMemories(String scope) {
        if (store == null) {
            return "当前为本地工作区草稿模式，仅支持追加候选条目，不支持结构化列出外置记忆。";
        }
        try {
            StringBuilder out = new StringBuilder();
            List<MemoryStore.Entry> entries = store.searchEntries(workspace, scope, null, null, 30);
            if (entries.isEmpty()) {
                out.append("已采纳记忆：无");
            } else {
                out.append("已采纳记忆（").append(entries.size()).append(" 条）：");
                for (MemoryStore.Entry entry : entries) {
                    out.append("\n- [").append(entry.slug()).append("] (").append(entry.scope()).append('/')
                        .append(entry.type()).append(") ").append(entry.title());
                }
            }
            List<MemoryStore.Draft> drafts = store.listDrafts(workspace);
            if (!drafts.isEmpty()) {
                out.append("\n待审阅草稿（").append(drafts.size()).append(" 条）：");
                for (MemoryStore.Draft draft : drafts) {
                    out.append("\n- [").append(draft.id()).append("] (").append(draft.scope()).append('/')
                        .append(draft.type()).append(") ").append(draft.title());
                }
            }
            return out.toString();
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private String updateMemory(Map<String, Object> args, String scope) {
        if (store == null) {
            return "ERROR: 当前为本地草稿模式，不支持按 slug 更新已采纳记忆";
        }
        String slug = ToolSupport.stringArg(args, "slug");
        if (slug == null || slug.isBlank()) {
            return "ERROR: action=update 缺少参数 slug";
        }
        String note = ToolSupport.stringArg(args, "note");
        if (note == null || note.isBlank()) {
            return "ERROR: action=update 缺少参数 note";
        }
        try {
            var existing = store.readEntry(workspace, scope, slug.strip());
            if (existing.isEmpty()) {
                return "ERROR: 未找到可更新的记忆条目：" + slug.strip();
            }
            MemoryStore.Entry current = existing.get();
            String rawType = ToolSupport.stringArg(args, "type");
            MemoryType type = rawType == null || rawType.isBlank()
                ? MemoryType.parseOrDefault(current.type(), MemoryType.FEEDBACK) : MemoryType.parse(rawType);
            String title = ToolSupport.stringArg(args, "title");
            String why = ToolSupport.stringArg(args, "why");
            MemoryStore.Entry updated = store.saveEntry(workspace, current.scope(), current.slug(), type,
                title == null || title.isBlank() ? current.title() : title, note, why);
            return "已更新记忆条目 [" + updated.slug() + "]（作用域 " + updated.scope() + "，分类 " + updated.type() + "）。";
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private String deleteMemory(String slug, String scope) {
        if (store == null) {
            return "ERROR: 当前为本地草稿模式，不支持删除已采纳记忆";
        }
        if (slug == null || slug.isBlank()) {
            return "ERROR: action=delete 缺少参数 slug";
        }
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

    @Override
    public String changedPath(ToolCall call) {
        if (store != null) {
            return null;
        }
        try {
            return paths.display(paths.resolve(DRAFT_PATH));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String writeLegacyDraft(MemoryType type, String rawNote, String rawWhy) {
        String note = rawNote.strip();
        if (note.length() > MAX_NOTE_CHARS) {
            return "ERROR: note 超过 " + MAX_NOTE_CHARS + " 字符上限，请提炼成一行";
        }
        Path file;
        try {
            file = paths.resolve(DRAFT_PATH);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        try {
            Files.createDirectories(file.getParent());
            boolean first = !Files.exists(file);
            snapshots.beforeWrite(file);
            if (first) {
                Files.writeString(file, DRAFT_HEADER, StandardCharsets.UTF_8);
            }
            String line = "\n- [" + LocalDate.now() + "] [" + type.wire() + "] " + note.replace("\n", " ");
            if (rawWhy != null && !rawWhy.isBlank()) {
                line += " (Why: " + rawWhy.strip().replace("\n", " ") + ")";
            }
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
            snapshots.afterWrite(file);
            return "已记入候选区 " + paths.display(file) + "（用户审阅后整理进 MEMORY.md 才会注入后续会话）。"
                + (first ? " 首次创建，文件头已说明审阅规则。" : "");
        } catch (IOException e) {
            return "ERROR: 写入候选区失败: " + e.getMessage();
        }
    }
}
