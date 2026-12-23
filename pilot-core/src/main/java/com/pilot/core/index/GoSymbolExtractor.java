package com.pilot.core.index;

import com.pilot.core.util.FileNames;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Go 源文件符号提取器：识别 struct/interface/type 声明、函数、方法接收者与 Test/Benchmark 测试函数
 */
public class GoSymbolExtractor implements LanguageSymbolExtractor {

    private static final int MAX_SIGNATURE_LINE_LENGTH = 512; // 单行签名长度上限
    private static final Pattern TYPE_PATTERN = Pattern.compile(
            "^\\s*type\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+(struct|interface|\\S+)");
    private static final Pattern FUNC_PATTERN = Pattern.compile(
            "^\\s*func\\s+(?:\\(([^)]++)\\)\\s++)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*+\\])?\\s*\\(");

    @Override
    public boolean canExtractFile(Path filePath) {
        return "go".equals(FileNames.extension(filePath));
    }

    @Override
    public List<SymbolEntry> extractSymbols(String relativePath, List<String> lines) {
        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(lines, "go");
        List<SymbolEntry> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String maskedLine = masked.get(i);
            if (maskedLine.length() > MAX_SIGNATURE_LINE_LENGTH) {
                continue;
            }
            String rawTrimmed = lines.get(i).strip();
            Matcher typeMatch = TYPE_PATTERN.matcher(maskedLine);
            if (typeMatch.find()) {
                int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, i);
                SymbolKind kind = mapTypeKind(typeMatch.group(2));
                symbols.add(new SymbolEntry(typeMatch.group(1), kind, relativePath, i + 1, endLine, rawTrimmed, ""));
                continue;
            }
            Matcher fnMatch = FUNC_PATTERN.matcher(maskedLine);
            if (fnMatch.find()) {
                String receiver = extractReceiverType(fnMatch.group(1));
                String name = fnMatch.group(2);
                int endLine = BraceBlockSupport.findMatchingBraceEndLine(masked, i);
                SymbolKind kind = resolveFuncKind(name, receiver);
                symbols.add(new SymbolEntry(name, kind, relativePath, i + 1, endLine, rawTrimmed, receiver));
            }
        }
        return symbols;
    }

    private static SymbolKind mapTypeKind(String rawKind) {
        if ("interface".equals(rawKind)) {
            return SymbolKind.INTERFACE;
        }
        if ("struct".equals(rawKind)) {
            return SymbolKind.CLASS;
        }
        return SymbolKind.TYPE_ALIAS;
    }

    private static SymbolKind resolveFuncKind(String name, String receiver) {
        if (receiver.isEmpty() && (name.startsWith("Test") || name.startsWith("Benchmark"))) {
            return SymbolKind.TEST;
        }
        return receiver.isEmpty() ? SymbolKind.FUNCTION : SymbolKind.METHOD;
    }

    private static String extractReceiverType(String rawReceiver) {
        if (rawReceiver == null || rawReceiver.isBlank()) {
            return "";
        }
        String[] tokens = rawReceiver.strip().split("\\s+");
        String typeToken = tokens[tokens.length - 1];
        while (typeToken.startsWith("*")) {
            typeToken = typeToken.substring(1);
        }
        int generic = typeToken.indexOf('[');
        return generic > 0 ? typeToken.substring(0, generic) : typeToken;
    }
}
