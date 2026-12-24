package com.pilot.core.tool.file;

import com.pilot.core.tool.ToolSupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 为文件编辑 / 创建 / 重写 / 补丁工具生成紧凑的审批预览差异，兼顾可读性与卡片体积上限
 */
final class ApprovalDiffPreview {

    private static final int MAX_LINES = 36; // 审批预览最大行数
    private static final int MAX_CHARS = 1_800; // 审批预览最大字符数

    private ApprovalDiffPreview() {
    }

    /** 为单文件或批量 edit_file 构造紧凑的审批差异预览 */
    static Map<String, Object> forEdit(Map<String, Object> args) {
        if (args != null && args.get("files") != null) {
            return forEditBatch(args);
        }

        // 先写标准 diff 文件头，再把每条替换项拼成 -/+ 预览（参数不合法时降级为空预览不抛异常）
        String path = ToolSupport.stringArg(args, "path");
        StringBuilder out = new StringBuilder();
        if (path != null) {
            out.append("--- a/").append(path).append('\n');
            out.append("+++ b/").append(path).append('\n');
        }
        try {
            List<ExactEditBatch.Edit> edits = ExactEditBatch.parse(args);
            appendEdits(out, edits);
        } catch (IllegalArgumentException invalid) {
            return result(path, "");
        }
        return result(path, out.toString());
    }

    /** 展开批量 files 数组的差异预览，解析失败时清空预览避免审批弹窗抛错 */
    private static Map<String, Object> forEditBatch(Map<String, Object> args) {
        // 逐个文件项拼接差异；仅当整批只有 1 个文件时把 path 透传到审批元数据
        StringBuilder out = new StringBuilder();
        List<String> paths = new ArrayList<>();
        try {
            for (EditFileOperation.FileSpec spec : EditFileOperation.parseFiles(args)) {
                paths.add(spec.getRawPath());
                appendBatchSpec(out, spec);
            }
        } catch (IllegalArgumentException invalid) {
            out.setLength(0);
            paths.clear();
        }
        String summaryPath = paths.size() == 1 ? paths.getFirst() : null;
        return result(summaryPath, out.toString());
    }

    private static void appendBatchSpec(StringBuilder out, EditFileOperation.FileSpec spec) {
        if (spec.isCreate()) {
            out.append("--- /dev/null\n+++ b/").append(spec.getRawPath()).append("\n@@ 新建文件 @@\n");
            appendPrefixed(out, "+", spec.getContent());
            return;
        }
        out.append("--- a/").append(spec.getRawPath()).append("\n+++ b/").append(spec.getRawPath()).append('\n');
        appendEdits(out, spec.getEdits());
    }

    private static void appendEdits(StringBuilder out, List<ExactEditBatch.Edit> edits) {
        for (int i = 0; i < edits.size(); i++) {
            ExactEditBatch.Edit edit = edits.get(i);
            out.append("@@ 替换 #").append(i + 1).append(" @@\n");
            appendPrefixed(out, "-", edit.oldText());
            appendPrefixed(out, "+", edit.newText());
        }
    }

    /** 为新建文件生成“/dev/null -> b/path”审批预览 */
    static Map<String, Object> forCreate(Map<String, Object> args) {
        String path = ToolSupport.stringArg(args, "path");
        Object rawContent = args == null ? null : args.get("content");
        String content = rawContent == null ? "" : rawContent.toString();
        StringBuilder out = new StringBuilder();
        out.append("--- /dev/null\n");
        if (path != null) {
            out.append("+++ b/").append(path).append('\n');
        }
        out.append("@@ 新建文件 @@\n");
        appendPrefixed(out, "+", content);
        return result(path, out.toString());
    }

    /** 为整文件重写生成审批预览 */
    static Map<String, Object> forWrite(Map<String, Object> args) {
        String path = ToolSupport.stringArg(args, "path");
        Object rawContent = args == null ? null : args.get("content");
        String content = rawContent == null ? "" : rawContent.toString();
        StringBuilder out = new StringBuilder();
        if (path != null) {
            out.append("--- a/").append(path).append('\n');
            out.append("+++ b/").append(path).append('\n');
        }
        out.append("@@ 整文件重写 @@\n");
        appendPrefixed(out, "+", content);
        return result(path, out.toString());
    }

    static Map<String, Object> forPatch(Map<String, Object> args) {
        Object rawPatch = args == null ? null : args.get("patch");
        if (!(rawPatch instanceof String patch) || patch.isBlank()) {
            return Map.of();
        }
        return result(null, patch);
    }

    private static void appendPrefixed(StringBuilder out, String prefix, String text) {
        if (text == null) {
            return;
        }
        text.lines().forEach(line -> out.append(prefix).append(line).append('\n'));
        if (text.isEmpty()) {
            out.append(prefix).append('\n');
        }
    }

    private static Map<String, Object> result(String path, String rawDiff) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (path != null && !path.isBlank()) {
            map.put("path", path);
        }
        String capped = cap(rawDiff);
        if (!capped.isEmpty()) {
            map.put("previewDiff", capped);
        }
        return Map.copyOf(map);
    }

    /** 按行数（36 行）和字符数（1800 字符）双重截断预览文本，防止审批卡片被大文件撑爆 */
    static String cap(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }

        // 逐行累加，任一阈值先触达就截断并在末尾补提示语
        List<String> lines = text.lines().toList();
        StringBuilder sb = new StringBuilder();
        boolean truncated = false;
        int count = Math.min(lines.size(), MAX_LINES);
        for (int i = 0; i < count; i++) {
            String line = lines.get(i);
            if (sb.length() + line.length() + 1 > MAX_CHARS) {
                appendTruncatedLine(sb, line);
                truncated = true;
                break;
            }
            sb.append(line).append('\n');
        }
        if (lines.size() > MAX_LINES || truncated) {
            sb.append("…（差异已截断，完整内容将在改动后查看）");
        }
        return sb.toString().stripTrailing();
    }

    private static void appendTruncatedLine(StringBuilder sb, String line) {
        int remain = Math.max(0, MAX_CHARS - sb.length());
        if (remain > 0) sb.append(line, 0, Math.min(remain, line.length())).append('\n');
    }
}
