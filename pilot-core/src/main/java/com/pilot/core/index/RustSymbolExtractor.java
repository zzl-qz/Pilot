package com.pilot.core.index;

import com.pilot.core.util.FileNames;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rust 源文件符号提取器：识别 struct/enum/trait/type/mod/impl 声明、函数与 #[test] 测试用例
 */
public class RustSymbolExtractor implements LanguageSymbolExtractor {

    private static final int MAX_SIGNATURE_LINE_LENGTH = 512; // 单行签名长度上限
    private static final Pattern TYPE_PATTERN = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:unsafe\\s++)?(struct|enum|trait|type|mod)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern IMPL_PATTERN = Pattern.compile(
            "^\\s*(?:unsafe\\s++)?impl(?:<[^>]*+>)?\\s+(?:[A-Za-z_][A-Za-z0-9_:<>]*+\\s+for\\s++)?([A-Za-z_][A-Za-z0-9_:]*)");
    private static final Pattern FN_PATTERN = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:async\\s++)?(?:unsafe\\s++)?(?:const\\s++)?(?:extern\\s++\\S++\\s++)?fn\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:<[^>]*+>)?\\s*\\(");

    @Getter
    private static class ImplScope {
        private final String targetType; // impl 块归属的目标类型名
        private final int endLine; // impl 作用域结束行号（1-based）

        /** 记录 impl 块对应的目标类型与结束行 */
        ImplScope(String targetType, int endLine) {
            this.targetType = targetType;
            this.endLine = endLine;
        }
    }

    @Override
    public boolean canExtractFile(Path filePath) {
        return "rs".equals(FileNames.extension(filePath));
    }

    /** 剥离注释和字符串后逐行扫描 Rust 源码，提取类型、impl 作用域内方法和测试函数 */
    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, "rs");
        List<SymbolEntry> symbols = new ArrayList<>();
        Deque<ImplScope> scopes = new ArrayDeque<>();
        boolean pendingTest = false;

        for (int i = 0; i < lines.size(); i++) {
            // 先弹掉已经走完的 impl 作用域，避免后面顶层 fn 被误挂到上一个 impl 类型里
            while (!scopes.isEmpty() && i + 1 > scopes.peek().getEndLine()) {
                scopes.pop();
            }
            String maskedLine = masked.get(i);
            if (maskedLine.length() > MAX_SIGNATURE_LINE_LENGTH) {
                continue;
            }

            // 记下 #[test] / #[tokio::test] 属性，紧随其后的 fn 会被标成 TEST
            String trimmed = maskedLine.strip();
            if (trimmed.startsWith("#[test]") || trimmed.startsWith("#[tokio::test")
                    || trimmed.startsWith("#[async_std::test")) {
                pendingTest = true;
                continue;
            }

            // 依次尝试匹配类型定义、impl 作用域入口和 fn 函数/方法
            String rawTrimmed = lines.get(i).strip();
            Matcher typeMatch = TYPE_PATTERN.matcher(maskedLine);
            if (typeMatch.find()) {
                int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, i);
                symbols.add(new SymbolEntry(typeMatch.group(2), mapKind(typeMatch.group(1)), relativePath, i + 1,
                        endLine, rawTrimmed, ""));
                pendingTest = false;
                continue;
            }
            Matcher implMatch = IMPL_PATTERN.matcher(maskedLine);
            if (implMatch.find()) {
                int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, i);
                scopes.push(new ImplScope(stripPathPrefix(implMatch.group(1)), endLine));
                pendingTest = false;
                continue;
            }

            // 命中 fn 时按是否在 impl 块内区分方法与顶层函数，并用完即清 pendingTest
            Matcher fnMatch = FN_PATTERN.matcher(maskedLine);
            if (!fnMatch.find()) continue;
            int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, i);
            String container = scopes.isEmpty() ? "" : scopes.peek().getTargetType();
            SymbolKind kind =
                    pendingTest ? SymbolKind.TEST : (container.isEmpty() ? SymbolKind.FUNCTION : SymbolKind.METHOD);
            symbols.add(new SymbolEntry(fnMatch.group(1), kind, relativePath, i + 1, endLine, rawTrimmed,
                    container));
            pendingTest = false;
        }
        return symbols;
    }

    /** 把 Rust 的 struct/enum/trait/type/mod 关键字映射到统一符号种类 */
    private static SymbolKind mapKind(String keyword) {
        return switch (keyword) {
            case "enum" -> SymbolKind.ENUM;
            case "trait" -> SymbolKind.INTERFACE;
            case "type" -> SymbolKind.TYPE_ALIAS;
            default -> SymbolKind.CLASS;
        };
    }

    /** 去掉 Rust 路径限定前缀（如 crate::foo::Bar 只留 Bar） */
    private static String stripPathPrefix(String rawType) {
        int sep = rawType.lastIndexOf("::");
        return sep >= 0 && sep + 2 < rawType.length() ? rawType.substring(sep + 2) : rawType;
    }
}
