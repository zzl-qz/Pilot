package com.pilot.server.ide;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.server.ide.MultiLanguageSymbolExtractor.ExtractedSymbol;

import lombok.Getter;

/**
 * 多语言符号提取兜底语言集：负责 Go、Rust、CSS/SCSS/LESS、JSON/JSONC、Markdown、YAML、TOML、
 * Kotlin 及 C/C++/C# 等非 {@code pilot-core} 内建语言的轻量级符号提取。
 */
final class SymbolExtractorFallbackLanguages {

    private static final Set<String> CSS_EXTS = Set.of("css", "scss", "less"); // 样式表扩展名
    private static final Set<String> JSON_EXTS = Set.of("json", "jsonc"); // JSON 与 JSONC 扩展名
    private static final Set<String> C_FAMILY_EXTS = Set.of("c", "h", "cc", "cpp", "cxx", "hpp", "hh", "cs"); // C/C++/C# 扩展名

    private static final Pattern GO_TYPE =
        Pattern.compile("^\\s*type\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+(struct|interface|\\S+)"); // Go 类型声明
    private static final Pattern GO_FUNC =
        Pattern.compile("^\\s*func\\s+(?:\\(([^)]+)\\)\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^]]+])?\\s*\\("); // Go 函数与方法
    private static final Pattern GO_CONST_VAR = Pattern.compile("^(?:const|var)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b"); // Go 顶层常量/变量
    private static final Pattern RUST_TYPE = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:unsafe\\s+)?(struct|enum|trait|mod|type)\\s+([A-Za-z_][A-Za-z0-9_]*)"); // Rust 类型与模块
    private static final Pattern RUST_IMPL = Pattern
        .compile("^\\s*(?:unsafe\\s+)?impl(?:<[^>]+>)?\\s+(?:[A-Za-z0-9_:<>]+\\s+for\\s+)?([A-Za-z_][A-Za-z0-9_:]*)"); // Rust impl 块
    private static final Pattern RUST_FN = Pattern.compile(
        "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:async\\s+)?(?:unsafe\\s+)?(?:const\\s+)?fn\\s+([A-Za-z_][A-Za-z0-9_]*)"); // Rust 函数与方法
    private static final Pattern RUST_CONST =
        Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:const|static)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:"); // Rust 常量与静态项
    private static final Pattern CSS_KEYFRAMES = Pattern.compile("^\\s*@keyframes\\s+([A-Za-z0-9_-]+)"); // CSS 关键帧
    private static final Pattern CSS_MEDIA = Pattern.compile("^\\s*(@media\\s+[^{]+)\\{"); // CSS 媒体查询
    private static final Pattern CSS_VAR = Pattern.compile("^\\s*(--[A-Za-z0-9_-]+)\\s*:"); // CSS 自定义变量
    private static final Pattern CSS_SELECTOR = Pattern.compile("^\\s*([.#][A-Za-z0-9_-][^{};@]*?)\\s*\\{"); // CSS 类/ID 选择器
    private static final Pattern JSON_KEY = Pattern.compile("^(\\s*)\"([^\"]{1,120})\"\\s*:\\s*(.*)$"); // JSON 对象键
    private static final Pattern KT_DECL = Pattern.compile(
        "^\\s*(?:(?:public|protected|private|internal|open|final|abstract|sealed|data|value|enum|inner|override|"
            + "suspend|inline|operator|companion)\\s++)*+(class|interface|object|fun|typealias)\\s+(?:<[^>]+>\\s+)?"
            + "([A-Za-z_][A-Za-z0-9_]*)"); // Kotlin 类型与函数声明
    private static final Pattern C_TYPE =
        Pattern.compile("^\\s*(?:(?:public|private|protected|internal|static|sealed|abstract|partial|typedef)\\s++)*+"
            + "(class|struct|interface|enum|namespace)\\s+([A-Za-z_][A-Za-z0-9_:]*)"); // C/C++/C# 类型声明
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*#*$"); // Markdown 1-4 级标题
    private static final Pattern YAML_KEY = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*:(?:\\s|$)"); // YAML 顶层键
    private static final Pattern TOML_SECTION = Pattern.compile("^\\s*(\\[\\[?[^\\[\\]]+\\]\\]?)\\s*(?:#.*)?$"); // TOML 节头
    private static final Pattern TOML_KEY = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*="); // TOML 顶层键

    private SymbolExtractorFallbackLanguages() {
    }

    /** 按文件扩展名分派到对应语言的兜底符号提取逻辑 */
    static List<ExtractedSymbol> extract(String ext, String path, List<String> lines) {
        if ("go".equals(ext)) {
            return extractGo(path, lines);
        }
        if ("rs".equals(ext)) {
            return extractRust(path, lines);
        }
        if (CSS_EXTS.contains(ext)) {
            return extractCss(path, lines);
        }
        if (JSON_EXTS.contains(ext)) {
            return extractJson(path, lines);
        }
        if ("md".equals(ext) || "markdown".equals(ext) || "mdx".equals(ext)) {
            return extractMarkdown(path, lines);
        }
        if ("yml".equals(ext) || "yaml".equals(ext)) {
            return extractYaml(path, lines);
        }
        if ("toml".equals(ext)) {
            return extractToml(path, lines);
        }
        if ("kt".equals(ext) || "kts".equals(ext)) {
            return extractKotlin(path, lines);
        }
        if (C_FAMILY_EXTS.contains(ext)) {
            return extractCFamily(path, lines);
        }
        return List.of();
    }

    private static List<ExtractedSymbol> extractGo(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String maskedLine = masked.get(i);
            String raw = lines.get(i);
            Matcher typeMatch = GO_TYPE.matcher(maskedLine);
            if (typeMatch.find()) {
                String targetKind = typeMatch.group(2);
                String kind = "struct".equals(targetKind) || "interface".equals(targetKind) ? targetKind : "type";
                symbols.add(new ExtractedSymbol(typeMatch.group(1), kind, path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(raw), ""));
                continue;
            }
            Matcher fnMatch = GO_FUNC.matcher(maskedLine);
            if (fnMatch.find()) {
                String container = parseGoReceiverType(fnMatch.group(1));
                String name = fnMatch.group(2);
                symbols.add(new ExtractedSymbol(name, resolveGoFnKind(name, container), path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(raw), container));
                continue;
            }
            Matcher constVar = GO_CONST_VAR.matcher(maskedLine);
            if (constVar.find()) {
                symbols.add(new ExtractedSymbol(constVar.group(1), "constant", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private static List<ExtractedSymbol> extractRust(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        RustScanState state = new RustScanState();
        for (int i = 0; i < lines.size(); i++) {
            scanRustLine(path, lines, masked, i, state, symbols);
        }
        return List.copyOf(symbols);
    }

    private static void scanRustLine(String path, List<String> lines, List<String> masked, int index,
        RustScanState state, List<ExtractedSymbol> symbols) {
        int lineNo = index + 1;
        if (lineNo > state.implEnd) state.implName = "";
        String maskedLine = masked.get(index);
        String raw = lines.get(index);
        if (maskedLine.strip().startsWith("#[test]")) {
            state.pendingTest = true;
            return;
        }
        if (tryRustImpl(maskedLine, masked, index, state)) return;
        if (tryRustType(maskedLine, raw, path, masked, index, state, symbols)) return;
        if (tryRustFunction(maskedLine, raw, path, masked, index, state, symbols)) return;
        Matcher constMatch = RUST_CONST.matcher(maskedLine);
        if (!constMatch.find()) return;
        symbols.add(new ExtractedSymbol(constMatch.group(1), "constant", path, lineNo, lineNo,
            MultiLanguageSymbolExtractor.clip(raw), state.implName));
        state.pendingTest = false;
    }

    private static boolean tryRustImpl(String maskedLine, List<String> masked, int index, RustScanState state) {
        Matcher implMatch = RUST_IMPL.matcher(maskedLine);
        if (!implMatch.find()) return false;
        state.implName = simpleRustName(implMatch.group(1));
        state.implEnd = SourceLexHelper.findBraceEndLine(masked, index);
        state.pendingTest = false;
        return true;
    }

    private static boolean tryRustType(String maskedLine, String raw, String path, List<String> masked, int index,
        RustScanState state, List<ExtractedSymbol> symbols) {
        Matcher typeMatch = RUST_TYPE.matcher(maskedLine);
        if (!typeMatch.find()) return false;
        String kind = "mod".equals(typeMatch.group(1)) ? "module" : typeMatch.group(1);
        int endLine = SourceLexHelper.findBraceEndLine(masked, index);
        symbols.add(new ExtractedSymbol(typeMatch.group(2), kind, path, index + 1, endLine,
            MultiLanguageSymbolExtractor.clip(raw), ""));
        if ("trait".equals(kind)) {
            state.implName = typeMatch.group(2);
            state.implEnd = endLine;
        }
        state.pendingTest = false;
        return true;
    }

    private static boolean tryRustFunction(String maskedLine, String raw, String path, List<String> masked, int index,
        RustScanState state, List<ExtractedSymbol> symbols) {
        Matcher fnMatch = RUST_FN.matcher(maskedLine);
        if (!fnMatch.find()) return false;
        symbols.add(new ExtractedSymbol(fnMatch.group(1), resolveRustFnKind(state.pendingTest, state.implName), path,
            index + 1, SourceLexHelper.findBraceEndLine(masked, index), MultiLanguageSymbolExtractor.clip(raw),
            state.implName));
        state.pendingTest = false;
        return true;
    }

    private static List<ExtractedSymbol> extractCss(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String maskedLine = masked.get(i);
            String raw = lines.get(i);
            Matcher kf = CSS_KEYFRAMES.matcher(maskedLine);
            if (kf.find()) {
                symbols.add(new ExtractedSymbol(kf.group(1), "keyframes", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(raw), ""));
                continue;
            }
            Matcher media = CSS_MEDIA.matcher(maskedLine);
            if (media.find()) {
                symbols.add(new ExtractedSymbol(media.group(1).strip(), "media", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(raw), ""));
                continue;
            }
            Matcher cssVar = CSS_VAR.matcher(maskedLine);
            if (cssVar.find()) {
                symbols.add(new ExtractedSymbol(cssVar.group(1), "constant", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(raw), ""));
                continue;
            }
            Matcher sel = CSS_SELECTOR.matcher(maskedLine);
            if (sel.find()) {
                symbols.add(new ExtractedSymbol(sel.group(1).strip(), "selector", path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private static List<ExtractedSymbol> extractJson(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        Deque<JsonContainer> stack = new ArrayDeque<>();
        int braceDepth = 0;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            String trimmed = raw.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("//")) {
                continue;
            }
            while (!stack.isEmpty() && braceDepth < stack.peek().getDepth()) {
                stack.pop();
            }
            recordJsonKey(path, lines, i, braceDepth, stack, symbols);
            braceDepth = SourceLexHelper.updateJsonBraceDepth(trimmed, braceDepth);
        }
        return List.copyOf(symbols);
    }

    private static void recordJsonKey(String path, List<String> lines, int index, int braceDepth,
        Deque<JsonContainer> stack, List<ExtractedSymbol> symbols) {
        if (braceDepth < 1 || braceDepth > 2) return;
        String raw = lines.get(index);
        Matcher keyMatch = JSON_KEY.matcher(raw);
        if (!keyMatch.find()) return;
        String key = keyMatch.group(2);
        String rest = keyMatch.group(3).strip();
        String container = braceDepth == 2 && !stack.isEmpty() ? stack.peek().getName() : "";
        int endLine = (rest.startsWith("{") || rest.startsWith("["))
            ? SourceLexHelper.findJsonBlockEndLine(lines, index) : index + 1;
        symbols.add(new ExtractedSymbol(key, "key", path, index + 1, endLine, MultiLanguageSymbolExtractor.clip(raw),
            container));
        if (rest.startsWith("{") && braceDepth == 1) stack.push(new JsonContainer(key, 2));
    }

    private static List<ExtractedSymbol> extractMarkdown(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        boolean inFence = false;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher heading = MD_HEADING.matcher(trimmed);
            if (heading.find()) {
                symbols.add(new ExtractedSymbol(heading.group(2), "heading", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(trimmed), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private static List<ExtractedSymbol> extractYaml(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            Matcher matcher = YAML_KEY.matcher(raw);
            if (matcher.find()) {
                symbols.add(new ExtractedSymbol(matcher.group(1), "key", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(raw), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private static List<ExtractedSymbol> extractToml(String path, List<String> lines) {
        List<ExtractedSymbol> symbols = new ArrayList<>();
        String currentSection = "";
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            Matcher sec = TOML_SECTION.matcher(raw);
            if (sec.find()) {
                currentSection = sec.group(1).strip();
                symbols.add(new ExtractedSymbol(currentSection, "section", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(raw), ""));
                continue;
            }
            Matcher key = TOML_KEY.matcher(raw);
            if (key.find()) {
                symbols.add(new ExtractedSymbol(key.group(1), "key", path, i + 1, i + 1,
                    MultiLanguageSymbolExtractor.clip(raw), currentSection));
            }
        }
        return List.copyOf(symbols);
    }

    private static List<ExtractedSymbol> extractKotlin(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = KT_DECL.matcher(masked.get(i));
            if (!matcher.find()) continue;
            symbols.add(new ExtractedSymbol(matcher.group(2), mapKotlinKind(matcher.group(1)), path, i + 1,
                SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(lines.get(i)), ""));
        }
        return List.copyOf(symbols);
    }

    private static String mapKotlinKind(String raw) {
        return switch (raw) {
            case "fun" -> "function";
            case "typealias" -> "type";
            default -> raw;
        };
    }

    private static List<ExtractedSymbol> extractCFamily(String path, List<String> lines) {
        List<String> masked = SourceLexHelper.maskCStyle(lines);
        List<ExtractedSymbol> symbols = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher typeMatch = C_TYPE.matcher(masked.get(i));
            if (typeMatch.find()) {
                symbols.add(new ExtractedSymbol(typeMatch.group(2), typeMatch.group(1), path, i + 1,
                    SourceLexHelper.findBraceEndLine(masked, i), MultiLanguageSymbolExtractor.clip(lines.get(i)), ""));
            }
        }
        return List.copyOf(symbols);
    }

    private static String resolveGoFnKind(String name, String container) {
        if (name.startsWith("Test")) {
            return "test";
        }
        return container.isEmpty() ? "function" : "method";
    }

    private static String resolveRustFnKind(boolean pendingTest, String currentImpl) {
        if (pendingTest) {
            return "test";
        }
        return currentImpl.isEmpty() ? "function" : "method";
    }

    private static String parseGoReceiverType(String receiver) {
        if (receiver == null || receiver.isBlank()) {
            return "";
        }
        String[] parts = receiver.strip().split("\\s+");
        String rawType = parts[parts.length - 1].replace("*", "");
        int bracket = rawType.indexOf('[');
        return bracket > 0 ? rawType.substring(0, bracket) : rawType;
    }

    private static String simpleRustName(String raw) {
        if (raw == null) {
            return "";
        }
        int sep = raw.lastIndexOf("::");
        return sep >= 0 ? raw.substring(sep + 2) : raw;
    }

    private static class RustScanState {
        String implName = ""; // 当前所在的 impl 或 trait 容器名
        int implEnd; // 当前容器块结束行号
        boolean pendingTest; // 前一行是否出现 #[test] 标注
    }

    @Getter
    private static class JsonContainer {
        private final String name; // 外层 JSON 对象键名
        private final int depth; // 进入该对象时的花括号层级

        JsonContainer(String name, int depth) {
            this.name = name;
            this.depth = depth;
        }
    }
}
