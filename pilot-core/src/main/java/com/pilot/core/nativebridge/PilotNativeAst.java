package com.pilot.core.nativebridge;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 Rust tree-sitter 的进程内多语言 AST 符号与标识符抽取桥接
 */
public final class PilotNativeAst {

    /**
     * AST 提取出的单个符号定义
     */
    public record SymbolInfo(String name, String kind, int startLine, int endLine, String signature,
                             String containerName, boolean nested) {
    }

    /**
     * 多语言 AST 符号与标识符抽取结果
     */
    public record ExtractResult(boolean supported, String language, List<SymbolInfo> symbols, Set<String> identifiers) {
    }

    private PilotNativeAst() {
    }

    /**
     * 抽取指定扩展名源码的 AST 符号与（可选）去注释/去字符串标识符集合
     */
    public static Optional<ExtractResult> extract(String ext, String content, boolean includeIdentifiers) {
        if (ext == null || ext.isBlank() || content == null) {
            return Optional.empty();
        }

        // 调用 Rust tree-sitter 解析；不支持该后缀或动态库不可用时返回空，让上层平滑回退 Java 正则提取
        Optional<JsonNode> raw = PilotNativeLibrary.call("ast.extract",
                Map.of("ext", ext, "content", content, "include_identifiers", includeIdentifiers));
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        JsonNode data = raw.get();
        if (!data.path("supported").asBoolean(false)) {
            return Optional.empty();
        }

        String language = data.path("language").asString("text");
        return Optional.of(new ExtractResult(
                true,
                language,
                parseSymbols(data.path("symbols")),
                parseIdentifiers(data.path("identifiers"))));
    }

    // 解析符号数组并兜底合法 1-based 行号区间（endLine >= startLine >= 1）
    private static List<SymbolInfo> parseSymbols(JsonNode symArray) {
        if (!symArray.isArray()) return List.of();
        List<SymbolInfo> symbols = new ArrayList<>();

        // 跳过空名占位节点，补齐默认类型与行号边界
        for (JsonNode item : symArray) {
            String name = item.path("name").asString("");
            if (name.isBlank()) continue;
            int start = Math.max(1, item.path("start_line").asInt(1));
            int end = Math.max(start, item.path("end_line").asInt(start));
            symbols.add(new SymbolInfo(
                    name,
                    item.path("kind").asString("FUNCTION"),
                    start,
                    end,
                    item.path("signature").asString(""),
                    item.path("container_name").asString(""),
                    item.path("nested").asBoolean(false)));
        }
        return List.copyOf(symbols);
    }

    // 收集去重且保序的源码标识符集合
    private static Set<String> parseIdentifiers(JsonNode idArray) {
        if (!idArray.isArray()) return Set.of();
        Set<String> identifiers = new LinkedHashSet<>();
        for (JsonNode id : idArray) {
            String text = id.asString("");
            if (!text.isBlank()) identifiers.add(text);
        }
        return Set.copyOf(identifiers);
    }
}
