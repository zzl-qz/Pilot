package com.pilot.core.nativebridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/**
 * 基于 Rust {@code ripgrep} 核心（{@code grep-searcher} + {@code ignore} + {@code globset}）的进程内搜索与 Glob 桥接。
 */
public final class PilotNativeSearch {
    public record ContentLine(String path, int lineNumber, String content, boolean context, boolean separatorBefore) {
    }

    public record ContentResult(List<ContentLine> lines, boolean truncated) {
    }

    public record FileCount(String path, int count) {
    }

    public record IdeMatch(String path, int line, int column, int matchLength, String lineText,
        List<String> beforeLines, List<String> afterLines) {
    }

    public record IdeResult(int totalMatches, int fileCount, boolean truncated, List<IdeMatch> items) {
    }

    public record GlobEntry(String path, long modifiedMillis) {
    }

    public record GlobResult(List<GlobEntry> files, boolean truncated) {
    }

    private PilotNativeSearch() {
    }

    /** 工作区正文正则搜索（支持上下文行与截断上限）。 */
    public static Optional<ContentResult> searchContent(Path root, String pattern, String glob, int contextLines,
        int limit, Set<String> skippedDirs) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("root", root.toAbsolutePath().normalize().toString());
        req.put("pattern", pattern);
        if (glob != null && !glob.isBlank()) {
            req.put("glob", glob);
        }
        req.put("context_lines", Math.max(0, contextLines));
        req.put("limit", Math.max(1, limit));
        req.put("skipped_dirs", skippedDirs == null ? List.of() : List.copyOf(skippedDirs));

        return PilotNativeLibrary.call("search.content", req).map(data -> {
            List<ContentLine> lines = new ArrayList<>();
            JsonNode arr = data.path("lines");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    lines.add(new ContentLine(n.path("path").asString(""), n.path("line_number").asInt(0),
                        n.path("content").asString(""), n.path("is_context").asBoolean(false),
                        n.path("separator_before").asBoolean(false)));
                }
            }
            return new ContentResult(List.copyOf(lines), data.path("truncated").asBoolean(false));
        });
    }

    /** 工作区按文件统计命中次数（对应 {@code files_only=true}）。 */
    public static Optional<List<FileCount>> searchFiles(Path root, String pattern, String glob,
        Set<String> skippedDirs) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("root", root.toAbsolutePath().normalize().toString());
        req.put("pattern", pattern);
        if (glob != null && !glob.isBlank()) {
            req.put("glob", glob);
        }
        req.put("skipped_dirs", skippedDirs == null ? List.of() : List.copyOf(skippedDirs));

        return PilotNativeLibrary.call("search.files", req).map(data -> {
            List<FileCount> out = new ArrayList<>();
            JsonNode arr = data.path("files");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    out.add(new FileCount(n.path("path").asString(""), n.path("count").asInt(0)));
                }
            }
            return List.copyOf(out);
        });
    }

    /** IDE 全文代码搜索（返回精确行列与前后预览上下文）。 */
    public static Optional<IdeResult> searchIde(Path root, String query, boolean caseSensitive, boolean wholeWord,
        boolean regex, String fileGlob, int limit, int previewRadius, Set<String> skippedDirs) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("root", root.toAbsolutePath().normalize().toString());
        req.put("query", query);
        req.put("case_sensitive", caseSensitive);
        req.put("whole_word", wholeWord);
        req.put("regex", regex);
        if (fileGlob != null && !fileGlob.isBlank()) {
            req.put("file_glob", fileGlob);
        }
        req.put("limit", Math.max(1, limit));
        req.put("preview_radius", Math.max(0, previewRadius));
        req.put("skipped_dirs", skippedDirs == null ? List.of() : List.copyOf(skippedDirs));

        return PilotNativeLibrary.call("search.ide", req).map(data -> {
            List<IdeMatch> items = new ArrayList<>();
            JsonNode arr = data.path("items");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    items.add(new IdeMatch(n.path("path").asString(""), n.path("line").asInt(1),
                        n.path("column").asInt(1), n.path("match_length").asInt(1), n.path("line_text").asString(""),
                        readStringList(n.path("before_lines")), readStringList(n.path("after_lines"))));
                }
            }
            return new IdeResult(data.path("total_matches").asInt(items.size()), data.path("file_count").asInt(0),
                data.path("truncated").asBoolean(false), List.copyOf(items));
        });
    }

    /** 工作区并行 Glob 文件检索（按修改时间倒序）。 */
    public static Optional<GlobResult> globFiles(Path root, String pattern, int limit, Set<String> skippedDirs) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("root", root.toAbsolutePath().normalize().toString());
        req.put("pattern", pattern);
        req.put("limit", Math.max(1, limit));
        req.put("skipped_dirs", skippedDirs == null ? List.of() : List.copyOf(skippedDirs));

        return PilotNativeLibrary.call("glob.files", req).map(data -> {
            List<GlobEntry> files = new ArrayList<>();
            JsonNode arr = data.path("files");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    files.add(new GlobEntry(n.path("path").asString(""), n.path("modified_millis").asLong(0L)));
                }
            }
            return new GlobResult(List.copyOf(files), data.path("truncated").asBoolean(false));
        });
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            out.add(item.asString(""));
        }
        return List.copyOf(out);
    }
}
