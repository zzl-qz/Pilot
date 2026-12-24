package com.pilot.core.tool.file;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.PromptedTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 编辑文件工具公共基类：统一处理单文件/多文件批量参数校验、Schema 定义、写前新鲜度检查与审批差异预览
 */
abstract class EditFileOperation extends PromptedTool {

    private static final int MAX_BATCH_FILES = 64; // 单次批量编辑允许的最大文件数
    private static final List<String> PATH_ALIASES = List.of(
            "path", "file_path", "filePath", "target_file", "targetFile",
            "file", "filename", "fileName", "relative_path", "relativePath");

    /**
     * 批量编辑中的单个文件操作描述
     */
    @Getter
    static class FileSpec {

        private final String rawPath; // 原始相对文件路径
        private final List<ExactEditBatch.Edit> edits; // 该文件内的替换项列表
        private final boolean create; // 是否为原子新建文件
        private final String content; // 仅 create=true 时的新文件完整内容

        FileSpec(String rawPath, List<ExactEditBatch.Edit> edits, boolean create, String content) {
            this.rawPath = rawPath;
            this.edits = edits;
            this.create = create;
            this.content = content;
        }
    }

    final PathValidator paths; // 工作区路径校验器
    final ReadGuard reads; // 读取新鲜度守卫

    EditFileOperation(PathValidator paths, ReadGuard reads) {
        super(ToolNames.EDIT_FILE);
        this.paths = Checks.isNotNull(paths, "paths 不能为空");
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    /** 声明 edit_file 的 JSON Schema：同时支持单文件单处、单文件多处 edits 与跨文件原子 files 数组 */
    @Override
    public Map<String, Object> parameters() {
        // 先定义单条替换项和 edits 数组，再复用到 files 子项与顶层参数
        Map<String, Object> editItem = ToolSchemas.object(Map.of(
                "old_string", ToolSchemas.string("唯一匹配的原文（空文件初始化时可为空字符串）"),
                "new_string", ToolSchemas.string("替换后的内容，可为空"),
                "start_line", ToolSchemas.integer("可选起始行号提示（1-based），用于多处命中时消歧"),
                "end_line", ToolSchemas.integer("可选结束行号提示（1-based，含），与 start_line 配合限定窗口"),
                "replace_all", ToolSchemas.bool("可选，为 true 时替换全部命中，默认 false")),
                List.of("old_string", "new_string"));
        Map<String, Object> editsArray = Map.of(
                "type", "array",
                "description", "同一文件内多处互不重叠的替换；均匹配原文件，整体成功或整体失败",
                "items", editItem);

        // 组装跨文件 files 子项与顶层参数（required 留空，因为 path 和 files 二选一）
        Map<String, Object> fileItem = ToolSchemas.object(Map.ofEntries(
                Map.entry("path", ToolSchemas.string("工作区内的相对文件路径")),
                Map.entry("edits", editsArray),
                Map.entry("old_string", ToolSchemas.string("单处替换原文（空文件初始化时可为空字符串）；与 edits 二选一")),
                Map.entry("new_string", ToolSchemas.string("单处替换新内容，可为空")),
                Map.entry("start_line", ToolSchemas.integer("可选起始行号提示（1-based）")),
                Map.entry("end_line", ToolSchemas.integer("可选结束行号提示（1-based，含）")),
                Map.entry("replace_all", ToolSchemas.bool("可选，为 true 时替换全部命中")),
                Map.entry("create", ToolSchemas.bool("可选，为 true 时与 content 配合原子新建文件")),
                Map.entry("content", ToolSchemas.string("仅 create=true 时使用的新文件完整内容"))),
                List.of("path"));
        return ToolSchemas.object(Map.ofEntries(
                Map.entry("path", ToolSchemas.string("工作区内的相对文件路径（单文件编辑必填；与 files 二选一）")),
                Map.entry("old_string", ToolSchemas.string("单处替换的原文，必须唯一匹配（空文件初始化时可为空字符串）；与 edits 二选一")),
                Map.entry("new_string", ToolSchemas.string("单处替换的新内容，可为空；与 edits 二选一")),
                Map.entry("start_line", ToolSchemas.integer("可选起始行号提示（1-based），多处命中时消歧")),
                Map.entry("end_line", ToolSchemas.integer("可选结束行号提示（1-based，含），与 start_line 配合限定匹配范围")),
                Map.entry("replace_all", ToolSchemas.bool("可选，为 true 时替换全部命中（或指定行范围内的全部命中），默认 false")),
                Map.entry("edits", editsArray),
                Map.entry("files", Map.of(
                        "type", "array",
                        "description", "跨文件原子批量编辑（整体成功或整体回滚；与 path 二选一，每项必须包含 path），支持同时修改多个文件及 create=true 新建文件",
                        "items", fileItem))),
                List.of());
    }

    @Override
    public final String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    /** 统一执行分发：优先识别 files 批量编辑，否则按单文件或兼容多文件 edits 自动路由 */
    @Override
    public final ToolResult executeResult(Map<String, Object> args) {
        // 1. 显式传了 files 数组直接走跨文件原子批量分支
        if (args != null && args.get("files") != null) {
            return executeFilesBatch(args);
        }

        // 2. 尝试解析单文件路径；缺顶层 path 但 edits 里各条目自带不同 path 时，自动兼容转成批量编辑
        String rawPath = resolveSinglePath(args);
        if (rawPath == null) {
            List<FileSpec> inferredBatch = tryParseMultiFileEdits(args);
            if (inferredBatch != null) {
                return editFiles(inferredBatch);
            }
            return ToolResult.text(formatMissingPathError(args));
        }

        // 3. 解析替换项和工作区目标路径后交给子类执行单文件编辑
        List<ExactEditBatch.Edit> edits;
        try {
            edits = ExactEditBatch.parse(args);
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: [" + rawPath + "] " + e.getMessage());
        }
        Path file;
        try {
            file = resolveTarget(rawPath);
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        return ToolResult.text(edit(file, rawPath, edits));
    }

    /** 解析并执行 files 批量编辑；若调用方同时错传了冲突的顶层 path，给出二选一纠错提示 */
    private ToolResult executeFilesBatch(Map<String, Object> args) {
        // 解析 files 并拦截“同时传了顶层 path 且与 files 指向不一致”的参数冲突
        List<FileSpec> specs;
        String topPath = extractPathAlias(args);
        try {
            specs = parseFiles(args);
        } catch (IllegalArgumentException e) {
            if (hasConcretePathArg(topPath)) {
                return ToolResult.text(formatFilesPathConflict());
            }
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        if (hasConcretePathArg(topPath) && !matchesSoleFilePath(topPath, specs)) {
            return ToolResult.text(formatFilesPathConflict());
        }
        return editFiles(specs);
    }

    /** 兼容模型把多个不同文件的修改平铺在 edits 数组里的常见误用：按 path 自动分组转成 FileSpec 批次 */
    private static List<FileSpec> tryParseMultiFileEdits(Map<String, Object> args) {
        // 仅当 edits 至少含 2 项且覆盖 >= 2 个不同文件（每项都带有效 path）时才自动折算成跨文件批次
        Object rawEdits = args == null ? null : args.get("edits");
        if (!(rawEdits instanceof List<?> entries) || entries.size() < 2 || entries.size() > MAX_BATCH_FILES) {
            return null;
        }
        Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> map)) {
                return null;
            }
            String path = extractPathAlias(map);
            if (path == null) {
                return null;
            }
            grouped.computeIfAbsent(path, ignored -> new ArrayList<>()).add(copyStringKeyMap(map));
        }
        if (grouped.size() < 2) {
            return null;
        }

        // 逐个文件解析对应 edits 列表，任一子项格式不对时退回 null 交给常规报错
        List<FileSpec> specs = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<Map<String, Object>>> entry : grouped.entrySet()) {
            try {
                specs.add(new FileSpec(
                        entry.getKey(), ExactEditBatch.parse(Map.of("edits", entry.getValue())), false, null));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return List.copyOf(specs);
    }

    private static String formatMissingPathError(Map<String, Object> args) {
        if (args != null && args.containsKey("plan") && !args.containsKey("edits")
                && !args.containsKey("old_string") && !args.containsKey("old_text")) {
            return "ERROR: 缺少参数 path，且传入参数包含 plan/explanation（看起来误调用了 edit_file，更新计划请改用 update_plan 工具）";
        }
        return "ERROR: 缺少参数 path（单文件编辑需提供顶层 path，跨文件批量编辑请使用 files 数组）。\n"
                + "最小纠正示例：\n"
                + "- 单文件编辑：{\"path\": \"src/App.java\", \"old_string\": \"...\", \"new_string\": \"...\"}\n"
                + "- 跨文件批量编辑：{\"files\": [{\"path\": \"src/A.java\", \"edits\": [{\"old_string\": \"...\", \"new_string\": \"...\"}]}]}";
    }

    private static boolean hasConcretePathArg(Object rawPath) {
        if (rawPath == null) {
            return false;
        }
        String text = String.valueOf(rawPath).strip().replace('\\', '/');
        return !text.isEmpty() && !".".equals(text) && !"./".equals(text);
    }

    private static boolean matchesSoleFilePath(Object rawTopPath, List<FileSpec> specs) {
        if (specs == null || specs.size() != 1 || rawTopPath == null) {
            return false;
        }
        String top = normalizeRelativePath(String.valueOf(rawTopPath));
        String sole = normalizeRelativePath(specs.getFirst().getRawPath());
        return !top.isEmpty() && top.equals(sole);
    }

    private static String normalizeRelativePath(String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return normalized;
    }

    private static String formatFilesPathConflict() {
        return "ERROR: files 与 path 不能同时提供（files 与顶层 path 二选一）。\n"
                + "最小纠正示例：\n"
                + "- 单文件编辑：{\"path\": \"src/App.java\", \"edits\": [{\"old_string\": \"...\", \"new_string\": \"...\"}]}\n"
                + "- 跨文件原子批量编辑：{\"files\": [{\"path\": \"src/A.java\", \"old_string\": \"...\", \"new_string\": \"...\"}, "
                + "{\"path\": \"src/B.java\", \"old_string\": \"...\", \"new_string\": \"...\"}]}";
    }

    static List<FileSpec> parseFiles(Map<String, Object> args) {
        Object rawFiles = args == null ? null : args.get("files");
        Checks.isTrue(rawFiles instanceof List<?> && !((List<?>) rawFiles).isEmpty()
                        && ((List<?>) rawFiles).size() <= MAX_BATCH_FILES,
                "files 必须包含 1 到 " + MAX_BATCH_FILES + " 个文件项");
        List<?> list = (List<?>) rawFiles;
        List<FileSpec> specs = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Checks.isTrue(list.get(i) instanceof Map<?, ?>, "files[" + i + "] 必须是对象");
            specs.add(parseFileEntry((Map<?, ?>) list.get(i), i));
        }
        return List.copyOf(specs);
    }

    /** 解析单文件路径：先查顶层 path 别名，若没传但 edits 内所有项都指向同一个 path 则自动复用 */
    private static String resolveSinglePath(Map<String, Object> args) {
        String direct = extractPathAlias(args);
        if (direct != null) {
            return direct;
        }

        // 兜底：模型把 path 写进 edits[] 每项且全指向同一文件时，视作单文件编辑
        Object rawEdits = args == null ? null : args.get("edits");
        if (!(rawEdits instanceof List<?> entries) || entries.isEmpty()) {
            return null;
        }
        String shared = null;
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> map)) {
                return null;
            }
            String candidate = extractPathAlias(map);
            if (candidate == null) {
                return null;
            }
            if (shared == null) {
                shared = candidate;
            } else if (!shared.equals(candidate)) {
                return null;
            }
        }
        return shared;
    }

    /** 按常用别名顺序提取非空路径参数（兼容 file_path / target_file 等模型习惯写法） */
    private static String extractPathAlias(Map<?, ?> map) {
        if (map == null) {
            return null;
        }
        for (String key : PATH_ALIASES) {
            Object raw = map.get(key);
            if (raw instanceof String text && !text.isBlank()) {
                return text.strip();
            }
        }
        return null;
    }

    /** 解析 files 数组中的单个文件条目：支持 create=true 原子新建（带占位符检查）和已有文件替换两种形态 */
    private static FileSpec parseFileEntry(Map<?, ?> entry, int index) {
        String rawPath = extractPathAlias(entry);
        Checks.isTrue(rawPath != null && !rawPath.isBlank(),
                "files[" + index + "] 缺少非空 path（files 数组每项代表一个文件且必须包含 path；同文件多处替换请放入该文件项的 edits 数组）");

        // 新建分支：互斥校验 edits/old_string，拦住省略占位注释后封装 FileSpec
        boolean create = parseOptionalCreateFlag(entry.get("create"), index);
        if (create) {
            Checks.isTrue(!entry.containsKey("edits") && !entry.containsKey("old_string") && !entry.containsKey("old_text"),
                    "files[" + index + "] 设置 create=true 时不能同时提供 edits 或 old_string");
            Object rawContent = entry.get("content");
            Checks.isTrue(rawContent instanceof String, "files[" + index + "] 设置 create=true 时需要字符串 content");
            String content = (String) rawContent;
            String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(content, "");
            if (placeholder != null) {
                throw new IllegalArgumentException(
                        OmissionPlaceholderGuard.formatError("files[" + index + "] (" + rawPath + ")", placeholder));
            }
            return new FileSpec(rawPath, List.of(), true, content);
        }

        // 修改分支：禁止误传 content 而不开 create，其余交给 ExactEditBatch 解析替换项
        Checks.isTrue(!entry.containsKey("content"), "files[" + index + "] 提供 content 新建文件时请同时设置 create: true");
        Map<String, Object> editArgs = copyStringKeyMap(entry);
        try {
            return new FileSpec(rawPath, ExactEditBatch.parse(editArgs), false, null);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("files[" + index + "] (" + rawPath + ") " + e.getMessage());
        }
    }

    private static Map<String, Object> copyStringKeyMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> kv : source.entrySet()) {
            if (kv.getKey() instanceof String key) copy.put(key, kv.getValue());
        }
        return copy;
    }

    private static boolean parseOptionalCreateFlag(Object raw, int index) {
        if (raw == null) return false;
        if (raw instanceof Boolean flag) return flag;
        if (!(raw instanceof String text)) {
            throw new IllegalArgumentException("files[" + index + "] 的 create 必须是布尔值");
        }
        String trimmed = text.strip();
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        throw new IllegalArgumentException("files[" + index + "] 的 create 必须是布尔值");
    }

    Path resolveTarget(String rawPath) {
        return paths.resolveWritable(rawPath);
    }

    /**
     * 校验已读文件的新鲜度；唯一 old_string 本身即为定位约束，未读文件允许尝试
     */
    String checkObserved(Path file, String rawPath, boolean checkFresh) {
        if (!reads.isObserved(file)) {
            return null;
        }
        if (checkFresh && !reads.isFresh(file)) {
            return "ERROR: 文件 " + rawPath + " 自上次读取后已被外部修改，请先 read_file 查看最新内容后再编辑。";
        }
        return null;
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return ApprovalDiffPreview.forEdit(args);
    }

    /** 提取本次 edit_file 涉及的全部写入路径（供审批门禁与敏感文件检查复用） */
    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        if (args == null) {
            return List.of();
        }

        // 按 files 数组 -> 单文件路径 -> 兼容多文件 edits 的顺序提取目标路径
        if (args.get("files") instanceof List<?> rawFiles) return extractBatchPaths(rawFiles);
        String single = resolveSinglePath(args);
        if (single != null) {
            return List.of(single);
        }
        List<FileSpec> inferredBatch = tryParseMultiFileEdits(args);
        if (inferredBatch != null) {
            return inferredBatch.stream().map(FileSpec::getRawPath).toList();
        }
        return List.of();
    }

    private static List<String> extractBatchPaths(List<?> rawFiles) {
        List<String> result = new ArrayList<>();
        for (Object item : rawFiles) {
            if (!(item instanceof Map<?, ?> map)) continue;
            String path = extractPathAlias(map);
            if (path != null) result.add(path);
        }
        return List.copyOf(result);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return writtenPaths(args).stream().anyMatch(path -> FileWriteTool.isSensitiveTarget(paths, path));
    }

    abstract String edit(Path file, String rawPath, List<ExactEditBatch.Edit> edits);

    abstract ToolResult editFiles(List<FileSpec> specs);
}
