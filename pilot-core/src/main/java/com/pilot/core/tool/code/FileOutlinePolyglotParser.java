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

    /** 提取 Python 的类与函数定义，顺带跳过多行三引号 docstring 防止把示例里的 def 当成真函数 */
    static List<Symbol> extractPython(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        String tripleQuote = null;
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > FileOutlineParser.MAX_REGEX_LINE_LENGTH) {
                continue;
            }
            String trimmed = raw.strip();

            // 处于多行三引号字符串内时，出现奇数次结束符才算闭合退出
            if (tripleQuote != null) {
                tripleQuote = countTripleQuotes(trimmed, tripleQuote) % 2 == 1 ? null : tripleQuote;
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

            // 新遇到三引号开头且本行没成对闭合时，切入多行跳过状态
            String opened = openingTripleQuote(trimmed);
            if (opened != null) {
                tripleQuote = countTripleQuotes(trimmed, opened) % 2 == 1 ? opened : null;
                continue;
            }

            // 匹配 class / def；有前导缩进的 def 视作类内方法
            Matcher matcher = PYTHON_DECL.matcher(raw);
            if (matcher.find()) {
                boolean nested = !matcher.group(1).isEmpty();
                String kind = "class".equals(matcher.group(2)) ? "class" : (nested ? "method" : "function");
                symbols.add(new Symbol(i + 1, matcher.group(3), kind, FileOutlineParser.clipSignature(trimmed), nested));
            }
        }
        return symbols;
    }

    /** 提取 Go 的 type（struct/interface/别名）和 func（带接收者归为 method） */
    static List<Symbol> extractGo(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            // 先匹配类型定义
            Matcher typeMatch = GO_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kind = "struct".equals(typeMatch.group(2)) || "interface".equals(typeMatch.group(2))
                        ? typeMatch.group(2)
                        : "type";
                symbols.add(new Symbol(i + 1, typeMatch.group(1), kind,
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), false));
                return;
            }

            // 再匹配函数或带 receiver 的方法
            Matcher fn = GO_FUNC.matcher(raw);
            if (fn.find()) {
                boolean method = fn.group(1) != null;
                symbols.add(new Symbol(i + 1, fn.group(2), method ? "method" : "function",
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), method));
            }
        });
        return symbols;
    }

    /** 提取 Rust 的 struct/enum/trait/impl/mod/type 与 fn（带缩进的 fn 归为 impl 里的 method） */
    static List<Symbol> extractRust(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            // 先匹配类型或 impl/mod 块头
            Matcher typeMatch = RUST_TYPE.matcher(raw);
            if (typeMatch.find()) {
                symbols.add(new Symbol(i + 1, typeMatch.group(2), typeMatch.group(1),
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), false));
                return;
            }

            // 再匹配 fn 声明，按缩进区分顶层函数和 trait/impl 内方法
            Matcher fnMatch = RUST_FN.matcher(raw);
            if (fnMatch.find()) {
                boolean nested = FileOutlineParser.leadingSpaces(raw) >= 2;
                symbols.add(new Symbol(i + 1, fnMatch.group(1), nested ? "method" : "function",
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(raw.strip())), nested));
            }
        });
        return symbols;
    }

    /** 提取 C/C++/C# 的类型与函数声明，过滤预处理指令、赋值表达式和控制语句 */
    static List<Symbol> extractCFamily(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("#") || trimmed.startsWith("using ")) {
                return;
            }

            // 先匹配 class/struct/enum/namespace 等类型头，union 归入 struct 方便统一过滤
            Matcher typeMatch = C_FAMILY_TYPE.matcher(raw);
            if (typeMatch.find()) {
                String kw = typeMatch.group(1);
                String kind = "union".equals(kw) ? "struct" : kw;
                symbols.add(new Symbol(i + 1, typeMatch.group(2), kind,
                        FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(trimmed)),
                        FileOutlineParser.leadingSpaces(raw) >= 4));
                return;
            }

            // '(' 前出现 '=' 通常是变量初始化而不是函数声明，提前跳过
            int paren = trimmed.indexOf('(');
            int eq = trimmed.indexOf('=');
            if (paren < 0 || (eq >= 0 && eq < paren)) {
                return;
            }

            // 匹配函数定义，带类名限定（Foo::bar）或有缩进的视作方法
            Matcher fnMatch = C_FAMILY_FUNC.matcher(raw);
            if (!fnMatch.find()) return;
            String name = fnMatch.group(1);
            String simple = name.contains("::") ? name.substring(name.lastIndexOf("::") + 2) : name;
            if (FileOutlineParser.CONTROL_KEYWORDS.contains(simple)) return;
            boolean nested = FileOutlineParser.leadingSpaces(raw) >= 2 || name.contains("::");
            symbols.add(new Symbol(i + 1, name, nested ? "method" : "function",
                    FileOutlineParser.clipSignature(FileOutlineParser.trimTrailingBrace(trimmed)), nested));
        });
        return symbols;
    }

    /** 提取 Markdown 的 1-3 级标题作为大纲，自动跳过 ``` / ~~~ 代码块里的井号注释 */
    static List<Symbol> extractMarkdown(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        boolean inFence = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].strip();

            // 围栏代码块内的 # 是代码注释不是标题，进出围栏翻转状态
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence) {
                continue;
            }

            // 二三级标题记为 nested，渲染时自然缩进
            Matcher heading = MD_HEADING.matcher(trimmed);
            if (heading.find()) {
                String title = heading.group(2);
                symbols.add(new Symbol(i + 1, title, "heading", heading.group(1) + " " + title,
                        heading.group(1).length() > 1));
            }
        }
        return symbols;
    }

    /** 未单独适配的语言走通用关键词兜底，尽量扫出常见 class/func/def 声明 */
    static List<Symbol> extractGeneric(String[] lines) {
        List<Symbol> symbols = new ArrayList<>();
        FileOutlineParser.scanCStyleLines(lines, (i, raw) -> {
            // 跳过 shell/ruby 等 # 注释行
            if (raw.stripLeading().startsWith("#")) {
                return;
            }

            // 统一把 func/def/fn 归一为 function 类型
            Matcher matcher = GENERIC_DECL.matcher(raw);
            if (!matcher.find()) return;
            String kw = matcher.group(1);
            String kind = ("func".equals(kw) || "def".equals(kw) || "fn".equals(kw)) ? "function" : kw;
            symbols.add(new Symbol(i + 1, matcher.group(2), kind, kw + " " + matcher.group(2),
                    FileOutlineParser.leadingSpaces(raw) >= 2));
        });
        return symbols;
    }

    /** 检查一行是不是以三引号（兼容 r/u/f/b 字符串前缀）开头，返回对应的三引号串 */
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

    /** 统计一行里指定三引号出现了几次，用来判断多行字符串是否在本行闭合 */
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
