package com.pilot.server.architecture;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * 提示词单一出处架构守卫：扫描全仓 Java 生产源码，禁止把提示词正文重新硬编码回 Java 文本块、
 * 静态提示词常量或 {@code Message.system(...)} 长字面量中，确保提示词统一收口于
 * {@code pilot-core/src/main/resources/prompts/} 并经 {@code PromptLibrary} 渲染。
 */
class PromptSingleSourceArchitectureTest {

    // 命中任意一项即视为文本块内包含 LLM 角色/输出/约束提示词指令
    private static final List<String> PROMPT_BLOCK_MARKERS = List.of(
        "你是", "You are", "硬约束", "严禁调用", "只输出", "输出格式", "请基于", "独立对抗"
    );

    // 约定代表提示词正文的静态常量名后缀，其右值必须经由提示词库加载或引用
    private static final Pattern PROMPT_CONST_DECL = Pattern.compile(
        "\\bstatic\\s+final\\s+String\\s+"
            + "((?:[A-Za-z0-9_]++_)?(?:SYSTEM_PROMPT|USER_PROMPT|MAPPER_SYSTEM_PROMPT"
            + "|REDUCER_SYSTEM_PROMPT|ADVERSARIAL_ADDENDUM|ISOLATION_PROMPT"
            + "|PROTOCOL_PROMPT|ORCHESTRATION_GUIDANCE))\\b\\s*=");

    // 允许作为提示词常量右值来源的加载入口关键词
    private static final List<String> ALLOWED_PROMPT_SOURCES = List.of(
        "PromptLibrary", "LoopPromptCatalog", "SubagentService."
    );

    // Message.system(...) 调用起点匹配
    private static final Pattern MESSAGE_SYSTEM_CALL = Pattern.compile("\\bMessage\\s*\\.\\s*system\\s*\\(");

    // Message.system(...) 内联硬编码字面量长度阈值，超出必须迁入 prompts/ 模板
    private static final int MAX_INLINE_SYSTEM_MESSAGE_LENGTH = 30;

    /** 自测守卫规则：确认能拦截三类违规硬编码，且不对 SQL、脚本、注释和 PromptLibrary 调用产生误报。 */
    @Test
    void guardCatchesHardcodedPromptsAndIgnoresLegitimateCode() {
        String violationsSample = """
            class BadSample {
                private static final String SYSTEM_PROMPT = "你是审查员，"
                    + "请基于以下信息只输出 JSON";
                private static final String INLINE_BLOCK = \"""
                    你是独立对抗审查助手，严禁调用修改工具。
                    输出格式为 JSON。
                    \""";
                void run() {
                    Message.system("你是系统代理，请严格遵守以下全部硬约束并只输出结构化 JSON 结果，不得遗漏字段。");
                    Message.system("你是拼接出来的系统提示词，" + "请基于当前上下文完整分析并只输出最终结论。");
                }
            }
            """;

        List<String> caught = inspectSource("BadSample.java", violationsSample);
        assertTrue(caught.stream().anyMatch(v -> v.contains("[规则1-文本块提示词]")), () -> "未拦截文本块提示词：" + caught);
        assertTrue(caught.stream().anyMatch(v -> v.contains("[规则2-硬编码提示词常量]")), () -> "未拦截常量提示词：" + caught);
        long inlineHits = caught.stream().filter(v -> v.contains("[规则3-Message.system内联长提示词]")).count();
        assertTrue(inlineHits == 2, () -> "未完整拦截两处 Message.system 内联长提示词：" + caught);

        String cleanSample = """
            class GoodSample {
                // 注释里提到 你是 / 硬约束 / Message.system("你是很长的测试注释内容超过三十个字") 不应误报
                /* 多行注释：private static final String SYSTEM_PROMPT = "只输出"; */
                private static final String SQL_DDL = \"""
                    CREATE TABLE IF NOT EXISTS sessions (
                        id TEXT PRIMARY KEY,
                        title TEXT NOT NULL
                    )
                    \""";
                private static final String PYTHON_CHECK = \"""
                    import ast, sys
                    ast.parse(sys.stdin.read())
                    \""";
                private static final String SYSTEM_PROMPT =
                    PromptLibrary.standard().render("approval/guardian", Map.of());
                private static final String READ_ISOLATION_PROMPT = SubagentService.READ_ISOLATION_PROMPT;

                void run(PromptLibrary prompts) {
                    Message.system(prompts.render("ide/inline-edit", Map.of()));
                    Message.system("short-tag");
                }
            }
            """;

        List<String> falsePositives = inspectSource("GoodSample.java", cleanSample);
        assertTrue(falsePositives.isEmpty(), () -> "合法代码不应触发误报：" + falsePositives);
    }

    /** 扫描 pilot-core 与 pilot-server 全部 Java 生产源码，确保零硬编码提示词回流。 */
    @Test
    void noJavaMainSourceHardcodesPromptsOutsidePromptLibrary() throws IOException {
        Path repoRoot = locateRepoRoot();
        List<String> violations = new ArrayList<>();

        for (String module : List.of("pilot-core", "pilot-server")) {
            Path srcMain = repoRoot.resolve(module).resolve("src/main/java");
            if (!Files.isDirectory(srcMain)) continue;

            try (Stream<Path> walk = Files.walk(srcMain)) {
                List<Path> files = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
                for (Path file : files) {
                    String rel = repoRoot.relativize(file).toString().replace('\\', '/');
                    violations.addAll(inspectSource(rel, Files.readString(file)));
                }
            }
        }

        assertTrue(violations.isEmpty(),
            "发现绕过 PromptLibrary 的硬编码提示词（请统一维护在 pilot-core/src/main/resources/prompts/ 下）：\n"
                + String.join("\n", violations));
    }

    /** 对单个 Java 源文件依次执行三条提示词单一出处规则检查。 */
    private static List<String> inspectSource(String relPath, String src) {
        String code = stripCommentsPreservingNewlines(src);
        List<String> violations = new ArrayList<>();
        checkPromptTextBlocks(relPath, code, violations);
        checkHardcodedPromptConstants(relPath, code, violations);
        checkInlineSystemMessages(relPath, code, violations);
        return violations;
    }

    /** 规则 1：扫描去注释后的全部 Java 文本块，命中提示词指令特征即报错。 */
    private static void checkPromptTextBlocks(String relPath, String code, List<String> violations) {
        int i = 0;
        while (i < code.length()) {
            char ch = code.charAt(i);
            if (code.startsWith("\"\"\"", i)) {
                int end = findTextBlockEnd(code, i + 3);
                String content = code.substring(i + 3, end);
                String matched = findPromptMarker(content);
                if (matched != null) {
                    int line = countLine(code, i);
                    violations.add(relPath + ":" + line + " [规则1-文本块提示词] 文本块命中指令词「" + matched + "」");
                }
                i = end < code.length() ? end + 3 : end;
                continue;
            }
            if (ch == '"') {
                i = skipStringLiteral(code, i + 1);
                continue;
            }
            if (ch == '\'') {
                i = skipCharLiteral(code, i + 1);
                continue;
            }
            i++;
        }
    }

    /** 规则 2：校验提示词语义静态常量右值，必须来自 PromptLibrary / LoopPromptCatalog / SubagentService 引用。 */
    private static void checkHardcodedPromptConstants(String relPath, String code, List<String> violations) {
        Matcher matcher = PROMPT_CONST_DECL.matcher(code);
        while (matcher.find()) {
            String constName = matcher.group(1);
            int exprEnd = findStatementEnd(code, matcher.end());
            String rhs = code.substring(matcher.end(), exprEnd).strip();
            if (usesAllowedPromptSource(rhs)) continue;

            // 只要右值不是受控提示词库调用且直接包含字面量或文本块，即视为硬编码提示词常量
            if (containsStringLiteral(rhs)) {
                int line = countLine(code, matcher.start());
                violations.add(relPath + ":" + line + " [规则2-硬编码提示词常量] " + constName
                    + " 必须经 PromptLibrary / LoopPromptCatalog 加载，禁止直接赋字面量");
            }
        }
    }

    /** 规则 3：禁止向 Message.system(...) 直接传入长度超过 30 字符的硬编码字面量或字面量拼接。 */
    private static void checkInlineSystemMessages(String relPath, String code, List<String> violations) {
        Matcher matcher = MESSAGE_SYSTEM_CALL.matcher(code);
        while (matcher.find()) {
            int closeParen = findMatchingParen(code, matcher.end() - 1);
            String argExpr = code.substring(matcher.end(), closeParen).strip();
            String literalValue = evaluatePureLiteralConcat(argExpr);
            if (literalValue == null) continue;
            if (literalValue.length() <= MAX_INLINE_SYSTEM_MESSAGE_LENGTH) continue;

            int line = countLine(code, matcher.start());
            violations.add(relPath + ":" + line + " [规则3-Message.system内联长提示词] 内联字面量长度 "
                + literalValue.length() + " > " + MAX_INLINE_SYSTEM_MESSAGE_LENGTH);
        }
    }

    /** 检查文本块内容是否命中任一 LLM 提示词特征词。 */
    private static String findPromptMarker(String content) {
        for (String marker : PROMPT_BLOCK_MARKERS) {
            if (content.contains(marker)) return marker;
        }
        return null;
    }

    /** 判断常量右值是否经由受控提示词加载入口获取。 */
    private static boolean usesAllowedPromptSource(String rhs) {
        for (String source : ALLOWED_PROMPT_SOURCES) {
            if (rhs.contains(source)) return true;
        }
        return false;
    }

    /** 判断表达式是否包含普通字符串字面量或文本块。 */
    private static boolean containsStringLiteral(String expr) {
        int i = 0;
        while (i < expr.length()) {
            char ch = expr.charAt(i);
            if (ch == '"') return true;
            if (ch == '\'') {
                i = skipCharLiteral(expr, i + 1);
                continue;
            }
            i++;
        }
        return false;
    }

    /**
     * 解析纯字符串字面量/文本块及其 + 拼接表达式；若包含任何方法调用、变量引用或非字面量则返回 null。
     */
    private static String evaluatePureLiteralConcat(String expr) {
        if (expr.isEmpty()) return null;
        StringBuilder out = new StringBuilder();
        boolean sawLiteral = false;
        boolean expectOperand = true;
        int i = 0;

        while (i < expr.length()) {
            char ch = expr.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (!expectOperand) {
                if (ch != '+') return null;
                expectOperand = true;
                i++;
                continue;
            }
            if (expr.startsWith("\"\"\"", i)) {
                int end = findTextBlockEnd(expr, i + 3);
                if (end >= expr.length()) return null;
                out.append(expr, i + 3, end);
                sawLiteral = true;
                expectOperand = false;
                i = end + 3;
                continue;
            }
            if (ch == '"') {
                i = readStringLiteral(expr, i + 1, out);
                sawLiteral = true;
                expectOperand = false;
                continue;
            }
            return null;
        }

        if (!sawLiteral || expectOperand) return null;
        return out.toString();
    }

    /**
     * 词法级剥离 Java 单行/多行注释，同时完整保留字符串、文本块、字符字面量与换行符，保证行号准确。
     */
    private static String stripCommentsPreservingNewlines(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int i = 0;
        int len = src.length();

        while (i < len) {
            if (src.startsWith("\"\"\"", i)) {
                int end = findTextBlockEnd(src, i + 3);
                int copyEnd = end < len ? end + 3 : len;
                out.append(src, i, copyEnd);
                i = copyEnd;
                continue;
            }
            char ch = src.charAt(i);
            if (ch == '"') {
                int end = skipStringLiteral(src, i + 1);
                out.append(src, i, end);
                i = end;
                continue;
            }
            if (ch == '\'') {
                int end = skipCharLiteral(src, i + 1);
                out.append(src, i, end);
                i = end;
                continue;
            }
            if (src.startsWith("//", i)) {
                i = skipLineComment(src, i + 2);
                continue;
            }
            if (src.startsWith("/*", i)) {
                i = skipBlockCommentPreservingNewlines(src, i + 2, out);
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static int skipLineComment(String src, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '\n') i++;
        return i;
    }

    private static int skipBlockCommentPreservingNewlines(String src, int start, StringBuilder out) {
        int i = start;
        while (i < src.length()) {
            if (src.startsWith("*/", i)) return i + 2;
            if (src.charAt(i) == '\n') out.append('\n');
            i++;
        }
        return i;
    }

    /** 定位 Java 文本块结束分隔符 """，跳过反斜杠转义避免误判 \"\"\"。 */
    private static int findTextBlockEnd(String src, int start) {
        int i = start;
        while (i < src.length()) {
            if (src.charAt(i) == '\\' && i + 1 < src.length()) {
                i += 2;
                continue;
            }
            if (src.startsWith("\"\"\"", i)) return i;
            i++;
        }
        return src.length();
    }

    private static int skipStringLiteral(String src, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '"') {
            i += src.charAt(i) == '\\' && i + 1 < src.length() ? 2 : 1;
        }
        return i < src.length() ? i + 1 : i;
    }

    private static int skipCharLiteral(String src, int start) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '\'') {
            i += src.charAt(i) == '\\' && i + 1 < src.length() ? 2 : 1;
        }
        return i < src.length() ? i + 1 : i;
    }

    private static int readStringLiteral(String src, int start, StringBuilder out) {
        int i = start;
        while (i < src.length() && src.charAt(i) != '"') {
            char ch = src.charAt(i);
            if (ch == '\\' && i + 1 < src.length()) {
                char next = src.charAt(i + 1);
                if (next == 'n') out.append('\n');
                else if (next == 'r') out.append('\r');
                else if (next == 't') out.append('\t');
                else out.append(next);
                i += 2;
                continue;
            }
            out.append(ch);
            i++;
        }
        return i < src.length() ? i + 1 : i;
    }

    /** 从常量等号之后扫描到分号语句结束，跳过嵌套字符串、文本块与括号。 */
    private static int findStatementEnd(String code, int start) {
        int i = start;
        while (i < code.length()) {
            if (code.startsWith("\"\"\"", i)) {
                int end = findTextBlockEnd(code, i + 3);
                i = end < code.length() ? end + 3 : end;
                continue;
            }
            char ch = code.charAt(i);
            if (ch == '"') {
                i = skipStringLiteral(code, i + 1);
                continue;
            }
            if (ch == '\'') {
                i = skipCharLiteral(code, i + 1);
                continue;
            }
            if (ch == ';') return i;
            i++;
        }
        return code.length();
    }

    private static int findMatchingParen(String code, int openIndex) {
        int i = openIndex + 1;
        int depth = 1;
        while (i < code.length()) {
            if (code.startsWith("\"\"\"", i)) {
                int end = findTextBlockEnd(code, i + 3);
                i = end < code.length() ? end + 3 : end;
                continue;
            }
            char ch = code.charAt(i);
            if (ch == '"') {
                i = skipStringLiteral(code, i + 1);
                continue;
            }
            if (ch == '\'') {
                i = skipCharLiteral(code, i + 1);
                continue;
            }
            if (ch == '(') depth++;
            else if (ch == ')') {
                depth--;
                if (depth == 0) return i;
            }
            i++;
        }
        return code.length();
    }

    private static int countLine(String src, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < src.length(); i++) {
            if (src.charAt(i) == '\n') line++;
        }
        return line;
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isDirectory(current.resolve("pilot-core"))
                && Files.isDirectory(current.resolve("pilot-server"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位 Pilot 仓库根目录");
    }
}
