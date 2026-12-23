package com.pilot.core.tool.code;

import com.pilot.core.tool.code.FileOutline.Symbol;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python、Go、Rust、C/C++/C#、Markdown 与通用语言的兜底结构符号提取器（占有量词正则防回溯）
 */
final class FileOutlinePolyglotParser {

    private static final Pattern PYTHON_DECL = Pattern.compile("^(\\s*)(?:async\\s++)?(class|def)\\s++([A-Za-z_]\\w*)");
    private static final Pattern GO_TYPE = Pattern.compile("^\\s*type\\s++([A-Za-z_]\\w*)\\s++(struct|interface|\\S+)");
    private static final Pattern GO_FUNC = Pattern.compile(
            "^\\s*func\\s++(?:\\(([^)]++)\\)\\s++)?([A-Za-z_]\\w*)\\s*+(?:\\[[^\\]]*+\\])?\\s*+\\(");
    private static final Pattern RUST_TYPE = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:unsafe\\s++)?(struct|enum|trait|impl|mod|type)\\s++([A-Za-z_][\\w:]*)");
    private static final Pattern RUST_FN = Pattern.compile(
            "^\\s*(?:pub(?:\\([^)]*+\\))?\\s++)?(?:async\\s++)?(?:unsafe\\s++)?(?:const\\s++)?fn\\s++([A-Za-z_]\\w*)");
    private static final Pattern C_FAMILY_TYPE = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|internal|static|sealed|abstract|partial|readonly|ref|unsafe|extern|typedef|template\\s*+<[^>]*+>)\\s++)*+(class|struct|interface|enum|record|namespace|union)\\s++([A-Za-z_][\\w:]*)");
    private static final Pattern C_FAMILY_FUNC = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|internal|static|virtual|override|abstract|sealed|async|inline|constexpr|extern|friend|explicit|unsafe|const|unsigned|signed|struct|typename)\\s++)*+(?:[A-Za-z_~][\\w:<>*&\\[\\],]*+\\s++)++([A-Za-z_~][\\w:~]*)\\s*+\\(([^;{}]*?)\\)\\s*+(?:const\\s*+)?(?:noexcept\\s*+)?(?:override\\s*+)?(?:final\\s*+)?(?:where\\s++[^{]++)?\\{");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,3})\\s++(.+?)\\s*+#*$");
    private static final Pattern GENERIC_DECL = Pattern.compile(
            "^\\s*(?:public\\s++|private\\s++|protected\\s++|export\\s++)?(class|interface|enum|struct|trait|func|function|def|fn|type)\\s++([A-Za-z_][\\w$]*)");

    private FileOutlinePolyglotParser() {
    }

    static List<Symbol> extractPython(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        String tripleQuote = null;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > FileOutlineParser.MAX_REGEX_LINE_LENGTH) {
                continue;
            }
            String trimmed = raw.strip();
            if (tripleQuote != null) {
                if (countTripleQuotes(trimmed, tripleQuote) % 2 == 1) {
                    tripleQuote = null;
                }
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String opened = openingTripleQuote(trimmed);
            if (opened != null) {
                if (countTripleQuotes(trimmed, opened) % 2 == 1) {
                    tripleQuote = opened;
                }
                continue;
            }
            Matcher matcher = PYTHON_DECL.matcher(raw);
            if (matcher.find()) {
                boolean nested = !matcher.group(1).isEmpty();
                String kind = "class".equals(matcher.group(2)) ? "class" : (nested ? "method" : "function");
                symbols.add(new Symbol(i + 1, matcher.group(3), kind, FileOutlineParser.clipSignature(trimmed), nested));
            }
        }
        return symbols;
    }

    static List<Symbol> extractGo(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            Matcher typeMatch = GO_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kind = "struct".equals(typeMatch.group(2)) || "interface".equals(typeMatch.group(2))
                        ? typeMatch.group(2)
                        : "type";
                symbols.add(new Symbol(i + 1, typeMatch.group(1), kind,
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), false));
                return;
            }
            Matcher fn = GO_FUNC.matcher(raw);
            if (fn.find()) {
                boolean method = fn.group(1) != null;
                symbols.add(new Symbol(i + 1, fn.group(2), method ? "method" : "function",
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), method));
            }
        });
        return symbols;
    }

    static List<Symbol> extractRust(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            Matcher typeMatch = RUST_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), false));
                return;
            }
            Matcher fnMatch = RUST_FN.matcher(raw);
            if (fnMatch.find()) {
                boolean nested = FileOutlineParser.leadingSpaces(raw) >= 2;
                symbols.add(new Symbol(i + 1, fnMatch.group(1), nested ? "method" : "function",
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), nested));
            }
        });
        return symbols;
    }

    static List<Symbol> extractCFamily(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("#") || trimmed.startsWith("using ")) {
                return;
            }
            Matcher typeMatch = C_FAMILY_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kw = typeMatch.group(1);
                String kind = "union".equals(kw) ? "struct" : kw;
                symbols.add(new Symbol(i + 1, typeMatch.group(2), kind,
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(trimmed)),
                        FileOutlineParser.leadingSpaces(raw) >= 4));
                return;
            }
            int paren = trimmed.indexOf('(');
            int eq = trimmed.indexOf('=');
            if (paren < 0 || (eq >= 0 && eq < paren)) {
                return;
            }
            Matcher fnMatch = C_FAMILY_FUNC.matcher(raw);
            if (fnMatch.find()) {
                String name = fnMatch.group(1);
                String simple = name.contains("::") ? name.substring(name.lastIndexOf("::") + 2) : name;
                if (!FileOutlineParser.CONTROL_KEYWORDS.contains(simple)) {
                    boolean nested = FileOutlineParser.leadingSpaces(raw) >= 2 || name.contains("::");
                    symbols.add(new Symbol(i + 1, name, nested ? "method" : "function",
                            FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(trimmed)), nested));
                }
            }
        });
        return symbols;
    }

    static List<Symbol> extractMarkdown(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].strip();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }
            Matcher heading = MD_HEADING.matcher(trimmed);
            if (heading.find()) {
                String title = heading.group(2);
                symbols.add(new Symbol(i + 1, title, "heading", heading.group(1) + " " + title,
                        heading.group(1).length() > 1));
            }
        }
        return symbols;
    }

    static List<Symbol> extractGeneric(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            if (raw.stripLeading().startsWith("#")) {
                return;
            }
            Matcher matcher = GENERIC_DECL.matcher(raw);
            if (matcher.find()) {
                String kw = matcher.group(1);
                String kind = ("func".equals(kw) || "def".equals(kw) || "fn".equals(kw)) ? "function" : kw;
                symbols.add(new Symbol(i + 1, matcher.group(2), kind, kw + " " + matcher.group(2),
                        FileOutlineParser.leadingSpaces(raw) >= 2));
            }
        });
        return symbols;
    }

    private static String openingTripleQuote(String trimmed) {
        String candidate = trimmed;
        if (candidate.length() >= 4 && "rRuUfFbB".indexOf(candidate.charAt(0)) >= 0) {
            candidate = candidate.substring(1);
        }
        if (candidate.startsWith("\"\"\"")) {
            return "\"\"\"";
        }
        if (candidate.startsWith("'''")) {
            return "'''";
        }
        return null;
    }

    private static int countTripleQuotes(String text, String quote) {
        int count = 0;
        int pos = 0;
        while ((pos = text.indexOf(quote, pos)) >= 0) {
            count++;
            pos += 3;
        }
        return count;
    }
}
