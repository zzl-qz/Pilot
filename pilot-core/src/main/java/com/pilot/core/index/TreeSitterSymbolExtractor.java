package com.pilot.core.index;

import com.pilot.core.nativebridge.PilotNativeAst;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.util.FileNames;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 Rust tree-sitter（JDK 25 FFM 进程内调用）的多语言真 AST 符号提取器；
 * 原生库不可用或显式关闭时 {@link #canExtractFile(Path)} 返回 false，自动交由内置提取器兜底
 */
public class TreeSitterSymbolExtractor implements LanguageSymbolExtractor {

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("java", "ts", "tsx", "mts", "cts", "js", "jsx",
            "mjs", "cjs", "py", "pyi", "go", "rs", "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs", "css", "scss",
            "less", "json", "jsonc"); // 原生 tree-sitter 支持的文件扩展名集合

    @Getter
    static class AstParseBundle {
        private final List<SymbolEntry> symbols; // 解析出的符号定义列表
        private final Set<String> identifiers; // 去注释与去字符串后的标识符集合

        AstParseBundle(List<SymbolEntry> symbols, Set<String> identifiers) {
            this.symbols = symbols;
            this.identifiers = identifiers;
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        if (filePath == null || !PilotNativeLibrary.isAvailable()) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(FileNames.extension(filePath));
    }

    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return List.of();
        }
        String ext = FileNames.extension(relativePath);
        Optional<PilotNativeAst.ExtractResult> result = PilotNativeAst.extract(ext, String.join("\n", lines), false);
        if (result.isEmpty()) {
            return List.of();
        }
        return toSymbolEntries(relativePath, result.get().symbols());
    }

    /**
     * 一次 FFM 调用同时返回真 AST 符号列表与去注释/去字符串标识符集合
     */
    Optional<AstParseBundle> extractWithIdentifiers(String relativePath, String ext, String content) {
        return PilotNativeAst.extract(ext, content, true)
                .map(res -> new AstParseBundle(toSymbolEntries(relativePath, res.symbols()), res.identifiers()));
    }

    static List<SymbolEntry> toSymbolEntries(String relativePath, List<PilotNativeAst.SymbolInfo> raw) {
        List<SymbolEntry> out = new ArrayList<>(raw.size());
        for (PilotNativeAst.SymbolInfo info : raw) {
            SymbolKind kind = mapKind(info.kind());
            out.add(new SymbolEntry(info.name(), kind, relativePath, info.startLine(), info.endLine(), info.signature(),
                    info.containerName()));
        }
        return List.copyOf(out);
    }

    private static SymbolKind mapKind(String raw) {
        if (raw == null) {
            return SymbolKind.FUNCTION;
        }
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "CLASS", "STRUCT", "MOD", "SELECTOR" -> SymbolKind.CLASS;
            case "INTERFACE", "TRAIT" -> SymbolKind.INTERFACE;
            case "RECORD" -> SymbolKind.RECORD;
            case "ENUM" -> SymbolKind.ENUM;
            case "METHOD" -> SymbolKind.METHOD;
            case "CONSTRUCTOR" -> SymbolKind.CONSTRUCTOR;
            case "TYPE_ALIAS" -> SymbolKind.TYPE_ALIAS;
            case "CONSTANT", "KEY" -> SymbolKind.CONSTANT;
            case "TEST" -> SymbolKind.TEST;
            default -> SymbolKind.FUNCTION;
        };
    }
}
