package com.pilot.core.tool.code;

import com.pilot.core.tool.code.RouteExtractor.ArchRole;
import com.pilot.core.tool.code.RouteExtractor.RouteEndpoint;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM（Java / Kotlin）HTTP 路由与架构角色提取器：识别 Spring MVC/WebFlux、JAX-RS 注解路由、
 * 类内常量路径拼装以及 SpringBoot/main/Service/Controller 角色
 */
final class JvmRouteExtractor {

    private static final int MAX_LOOKAHEAD_LINES = 6; // 路由注解向后查找处理方法的最大行数
    private static final List<String> SPRING_REQUEST_VERBS = List.of("GET", "POST", "PUT", "DELETE", "PATCH");
    private static final Map<String, String> SPRING_MAPPING_METHODS = Map.of(
            "@GetMapping", "GET",
            "@PostMapping", "POST",
            "@PutMapping", "PUT",
            "@DeleteMapping", "DELETE",
            "@PatchMapping", "PATCH",
            "@RequestMapping", "ANY");
    private static final Map<String, String> JAXRS_VERB_ANNOTATIONS = Map.of(
            "@GET", "GET",
            "@POST", "POST",
            "@PUT", "PUT",
            "@DELETE", "DELETE",
            "@PATCH", "PATCH");

    /**
     * 单文件扫描期间的类前缀路径与待绑定 JAX-RS 状态
     */
    @Getter
    @Setter
    private static class ScanState {

        private String classBasePath = ""; // 类级别公共路由前缀
        private String pendingJaxRsVerb = ""; // 待绑定到下一方法的 JAX-RS 动词
        private String pendingJaxRsPath = ""; // 待绑定到下一方法的 JAX-RS 路径
        private boolean seenClassDecl; // 是否已进入类体声明之后
    }

    private JvmRouteExtractor() {
    }

    /** 扫描单个 Java/Kotlin 文件，顺便识别架构角色并提取 Spring MVC 与 JAX-RS 路由 */
    static List<RouteEndpoint> extract(String[] lines, List<FileOutline.Symbol> symbols, EnumSet<ArchRole> roles) {
        // 先收集类内 static/final 字符串常量和行号->符号表，后面解析 @RequestMapping(BASE_PATH + "/list") 要用
        Map<String, String> stringConstants = collectJavaStringConstants(lines);
        Map<Integer, FileOutline.Symbol> symbolByLine = indexSymbolsByLine(symbols);
        List<RouteEndpoint> routes = new ArrayList<>();
        ScanState state = new ScanState();

        // 跳过注释行逐行推进：类声明前的路由注解当类前缀，进入类体后才绑定到具体方法
        FileOutline.scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            detectRoles(trimmed, roles);
            if (!state.isSeenClassDecl() && isTypeDeclaration(trimmed)) {
                state.setSeenClassDecl(true);
            }
            if (trimmed.startsWith("@")) {
                handleAnnotationLine(lines, i, trimmed, state, stringConstants, symbolByLine, routes);
                return;
            }
            flushPendingJaxRs(i, state, symbolByLine, routes);
        });
        return routes;
    }

    /** 处理注解行：区分 JAX-RS（@GET/@Path 分两行）和 Spring Mapping，在类头记前缀、在类内记端点 */
    private static void handleAnnotationLine(String[] lines, int lineIndex, String trimmed, ScanState state,
                                             Map<String, String> constants,
                                             Map<Integer, FileOutline.Symbol> symbolByLine,
                                             List<RouteEndpoint> routes) {
        // JAX-RS 动词注解和 @Path 通常分开写，先暂存到 state 等遇到方法行时一并结算
        String jaxVerb = matchJaxRsVerb(trimmed);
        if (!jaxVerb.isEmpty()) {
            state.setPendingJaxRsVerb(jaxVerb);
        }
        if (trimmed.startsWith("@Path(")) {
            String pathArg = extractAnnotationPath(trimmed, constants);
            if (!state.isSeenClassDecl()) {
                state.setClassBasePath(pathArg);
            } else {
                state.setPendingJaxRsPath(pathArg);
            }
            return;
        }

        // Spring 注解直接解析出路由，类上方的 @RequestMapping 当类前缀，方法上的才加入结果
        RouteEndpoint springRoute = parseSpringMapping(lines, lineIndex, trimmed, state.isSeenClassDecl(),
                state.getClassBasePath(), constants, symbolByLine);
        if (springRoute == null) {
            return;
        }
        if (!state.isSeenClassDecl()) {
            state.setClassBasePath(springRoute.getPath());
        } else {
            routes.add(springRoute);
        }
    }

    /** 遇到类内非注解方法行时，把前面攒下的 JAX-RS 动词和子路径拼成完整路由并清空暂存 */
    private static void flushPendingJaxRs(int lineIndex, ScanState state,
                                          Map<Integer, FileOutline.Symbol> symbolByLine, List<RouteEndpoint> routes) {
        // 只绑定到非类型符号（真正的方法），绑定后清空暂存防止串到下一个方法
        if (!state.isSeenClassDecl()
                || (state.getPendingJaxRsVerb().isEmpty() && state.getPendingJaxRsPath().isEmpty())) {
            return;
        }
        FileOutline.Symbol handler = symbolByLine.get(lineIndex + 1);
        if (handler == null || FileOutline.isTypeKind(handler.getKind())) {
            return;
        }
        String verb = state.getPendingJaxRsVerb().isEmpty() ? "ANY" : state.getPendingJaxRsVerb();
        String fullPath = RouteExtractor.joinPaths(state.getClassBasePath(), state.getPendingJaxRsPath());
        if (!fullPath.isEmpty()) {
            routes.add(new RouteEndpoint(lineIndex + 1, verb, fullPath, handler.getName()));
        }
        state.setPendingJaxRsVerb("");
        state.setPendingJaxRsPath("");
    }

    /** 按注解和 main 入口打上架构角色标签（入口/控制器/服务层） */
    private static void detectRoles(String trimmed, EnumSet<ArchRole> roles) {
        if (trimmed.startsWith("@SpringBootApplication") || trimmed.contains("public static void main(")
                || trimmed.startsWith("fun main(")) {
            roles.add(ArchRole.ENTRYPOINT);
        }
        if (trimmed.startsWith("@RestController") || trimmed.startsWith("@Controller")
                || trimmed.startsWith("@Path(")) {
            roles.add(ArchRole.CONTROLLER);
        }
        if (trimmed.startsWith("@Service") || trimmed.startsWith("@Repository")) {
            roles.add(ArchRole.SERVICE);
        }
    }

    private static boolean isTypeDeclaration(String trimmed) {
        return trimmed.contains(" class ") || trimmed.contains(" interface ") || trimmed.contains(" record ")
                || trimmed.startsWith("class ") || trimmed.startsWith("interface ") || trimmed.startsWith("record ");
    }

    private static String matchJaxRsVerb(String trimmed) {
        for (Map.Entry<String, String> entry : JAXRS_VERB_ANNOTATIONS.entrySet()) {
            String ann = entry.getKey();
            if (trimmed.equals(ann) || trimmed.startsWith(ann + " ") || trimmed.startsWith(ann + "(")) {
                return entry.getValue();
            }
        }
        return "";
    }

    /** 解析 @GetMapping/@RequestMapping 等 Spring 路由注解，拼上类前缀并向后找对应处理方法 */
    private static RouteEndpoint parseSpringMapping(String[] lines, int lineIndex, String trimmed, boolean insideClass,
                                                    String classBasePath, Map<String, String> constants,
                                                    Map<Integer, FileOutline.Symbol> symbolByLine) {
        // 先匹配是不是 Spring 路由注解，确定默认 HTTP 动词
        String matchedAnn = null;
        String defaultVerb = null;
        for (Map.Entry<String, String> entry : SPRING_MAPPING_METHODS.entrySet()) {
            String ann = entry.getKey();
            if (trimmed.equals(ann) || trimmed.startsWith(ann + "(") || trimmed.startsWith(ann + " ")) {
                matchedAnn = ann;
                defaultVerb = entry.getValue();
                break;
            }
        }
        if (matchedAnn == null) {
            return null;
        }

        // 合并多行注解参数，解出动词和路径；类内注解再拼上类前缀并向后关联处理方法名
        String joined = joinAnnotationCall(lines, lineIndex, trimmed);
        String verb = "@RequestMapping".equals(matchedAnn) ? parseSpringRequestMethod(joined) : defaultVerb;
        String rawPath = extractAnnotationPath(joined, constants);
        if (!insideClass) {
            return rawPath.isEmpty() ? null : new RouteEndpoint(lineIndex + 1, verb, rawPath, "");
        }
        String fullPath = RouteExtractor.joinPaths(classBasePath, rawPath);
        if (fullPath.isEmpty()) {
            return null;
        }
        FileOutline.Symbol handler = findNextMethodSymbol(symbolByLine, lineIndex + 1);
        int targetLine = handler != null ? handler.getLine() : lineIndex + 1;
        String handlerName = handler != null ? handler.getName() : "";
        return new RouteEndpoint(targetLine, verb, fullPath, handlerName);
    }

    /** 把折成多行的注解调用拼成一行（最多往后拼 3 行，遇到 ')' 就停） */
    private static String joinAnnotationCall(String[] lines, int startIndex, String firstLine) {
        // 没有左括号或者本行已闭合就直接返回
        if (!firstLine.contains("(") || firstLine.contains(")")) {
            return firstLine;
        }
        StringBuilder sb = new StringBuilder(firstLine);
        int end = Math.min(lines.length, startIndex + 4);
        for (int i = startIndex + 1; i < end; i++) {
            String next = lines[i].strip();
            sb.append(' ').append(next);
            if (next.contains(")")) {
                break;
            }
        }
        return sb.toString();
    }

    private static String parseSpringRequestMethod(String ann) {
        for (String verb : SPRING_REQUEST_VERBS) {
            if (ann.contains("RequestMethod." + verb)) {
                return verb;
            }
        }
        return "ANY";
    }

    /** 从注解括号里按 path -> value -> 首个位置参数的优先级提取并求值路由路径 */
    private static String extractAnnotationPath(String annotation, Map<String, String> constants) {
        // 截出最外层 (...) 里的参数文本
        int open = annotation.indexOf('(');
        if (open < 0) {
            return "";
        }
        int close = findMatchingParen(annotation, open);
        String inside = (close > open ? annotation.substring(open + 1, close) : annotation.substring(open + 1)).strip();
        if (inside.isEmpty()) {
            return "";
        }

        // 按 path=、value=、位置参数依次取值并展开常量/字符串拼接
        String namedValue = extractNamedArg(inside, "path");
        if (namedValue.isEmpty()) {
            namedValue = extractNamedArg(inside, "value");
        }
        String candidate = namedValue.isEmpty() ? firstPositionalArg(inside) : namedValue;
        return resolvePathExpression(candidate, constants);
    }

    /** 提取注解里的命名参数（如 path = "..."），带左侧标识符边界检查防止把 basepath 误当 path */
    private static String extractNamedArg(String inside, String key) {
        int pos = 0;
        while (pos < inside.length()) {
            int idx = inside.indexOf(key, pos);
            if (idx < 0) return "";
            boolean leftBoundary = idx == 0 || !RouteExtractor.isIdentChar(inside.charAt(idx - 1));
            int afterKey = idx + key.length();
            pos = afterKey;
            if (!leftBoundary || afterKey >= inside.length()) continue;
            int eq = RouteExtractor.skipSpaces(inside, afterKey);
            if (eq < inside.length() && inside.charAt(eq) == '=') return readArgValue(inside, eq + 1);
        }
        return "";
    }

    private static String firstPositionalArg(String inside) {
        int firstComma = RouteExtractor.findTopLevelComma(inside);
        String first = (firstComma >= 0 ? inside.substring(0, firstComma) : inside).strip();
        return (first.contains("=") && !first.startsWith("\"")) ? "" : first;
    }

    /** 读取等号后的完整参数表达式，正确跳过引号内和数组花括号 {...} 内的逗号 */
    private static String readArgValue(String inside, int from) {
        // 扫描到顶层逗号（不在引号也不在 {...} 里）为止
        int start = RouteExtractor.skipSpaces(inside, from);
        int end = start;
        boolean inQuote = false;
        int braceDepth = 0;
        while (end < inside.length()) {
            char c = inside.charAt(end);
            if (inQuote && c == '\\' && end + 1 < inside.length()) {
                end += 2;
                continue;
            }
            if (inQuote && c == '"') {
                inQuote = false;
                end++;
                continue;
            }
            if (inQuote) {
                end++;
                continue;
            }
            if (c == '"') {
                inQuote = true;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}' && braceDepth > 0) {
                braceDepth--;
            } else if (c == ',' && braceDepth == 0) {
                break;
            }
            end++;
        }
        return inside.substring(start, end).strip();
    }

    /** 解析路径表达式：支持纯字面量、"+" 拼接、本文件常量以及外部类常量引用（如 ApiPaths.USERS） */
    private static String resolvePathExpression(String expr, Map<String, String> constants) {
        // 数组写法 {"/a", "/b"} 只取第一个路径，先处理字面量和 + 拼接
        String cleaned = stripArrayBraces(expr);
        if (cleaned.isEmpty()) {
            return "";
        }
        String literal = RouteExtractor.extractFirstQuotedLiteral(cleaned);
        if (!literal.isEmpty() && !cleaned.contains("+")) {
            return literal;
        }
        if (cleaned.contains("+")) {
            return evaluateSimpleConcat(cleaned, constants);
        }

        // 再查本文件常量表（兼容 Foo.BAR 后缀名），查不到但长得像大写常量名时原样保留
        String resolved = constants.get(cleaned);
        if (resolved != null) {
            return resolved;
        }
        int dot = cleaned.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= cleaned.length()) return "";
        String suffixResolved = constants.get(cleaned.substring(dot + 1));
        if (suffixResolved != null) return suffixResolved;
        return isConstantPathRef(cleaned) ? cleaned : "";
    }

    private static String stripArrayBraces(String expr) {
        String cleaned = expr == null ? "" : expr.strip();
        if (!cleaned.startsWith("{") || !cleaned.endsWith("}")) return cleaned;
        cleaned = cleaned.substring(1, cleaned.length() - 1).strip();
        int comma = RouteExtractor.findTopLevelComma(cleaned);
        return comma >= 0 ? cleaned.substring(0, comma).strip() : cleaned;
    }

    /** 按引号外的 '+' 拆分拼接表达式，逐段展开字面量或常量后拼成完整路径 */
    private static String evaluateSimpleConcat(String expr, Map<String, String> constants) {
        // 末尾多迭代一次并虚拟一个 '+'，把最后一段统一冲刷进结果里
        StringBuilder out = new StringBuilder();
        int start = 0;
        boolean inQuote = false;
        for (int i = 0; i <= expr.length(); i++) {
            char c = i < expr.length() ? expr.charAt(i) : '+';
            if (i < expr.length() && c == '"') {
                inQuote = !inQuote;
            }
            if (!inQuote && c == '+') {
                appendConcatPart(out, expr.substring(start, i).strip(), constants);
                start = i + 1;
            }
        }
        return out.toString();
    }

    private static void appendConcatPart(StringBuilder out, String part, Map<String, String> constants) {
        String lit = RouteExtractor.extractFirstQuotedLiteral(part);
        if (!lit.isEmpty()) {
            out.append(lit);
        } else if (constants.containsKey(part)) {
            out.append(constants.get(part));
        } else if (isConstantPathRef(part)) {
            out.append("${").append(part).append('}');
        }
    }

    private static boolean isConstantPathRef(String token) {
        if (token.isEmpty() || token.length() > 80 || !Character.isUpperCase(token.charAt(0))) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!RouteExtractor.isIdentChar(c) && c != '.') {
                return false;
            }
        }
        return true;
    }

    /** 预先扫出文件里以 '/' 开头的 static/final String 路径常量，用于还原注解里的常量引用 */
    private static Map<String, String> collectJavaStringConstants(String[] lines) {
        // 只收声明了 static 或 final 且字面量以 '/' 开头的字符串，过滤普通业务字符串
        Map<String, String> constants = new HashMap<>();
        for (String raw : lines) {
            if (raw.length() > RouteExtractor.MAX_LINE_CHARS || !raw.contains("String") || !raw.contains("=")) {
                continue;
            }
            String trimmed = raw.strip();
            if (!trimmed.contains("final ") && !trimmed.contains("static ")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String[] parts = trimmed.substring(0, eq).strip().split("\\s+");
            String name = parts.length == 0 ? "" : parts[parts.length - 1];
            String value = RouteExtractor.extractFirstQuotedLiteral(trimmed.substring(eq + 1));
            if (!name.isEmpty() && value.startsWith("/")) {
                constants.put(name, value);
            }
        }
        return constants;
    }

    /** 在注解行往后最多 MAX_LOOKAHEAD_LINES 行内寻找紧跟的处理方法符号 */
    private static FileOutline.Symbol findNextMethodSymbol(Map<Integer, FileOutline.Symbol> symbolByLine,
                                                           int afterLine) {
        for (int line = afterLine; line <= afterLine + MAX_LOOKAHEAD_LINES; line++) {
            FileOutline.Symbol sym = symbolByLine.get(line);
            if (sym != null && !FileOutline.isTypeKind(sym.getKind())) {
                return sym;
            }
        }
        return null;
    }

    private static Map<Integer, FileOutline.Symbol> indexSymbolsByLine(List<FileOutline.Symbol> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        Map<Integer, FileOutline.Symbol> byLine = new HashMap<>(symbols.size());
        for (FileOutline.Symbol sym : symbols) {
            byLine.putIfAbsent(sym.getLine(), sym);
        }
        return byLine;
    }

    /** 找与 openIdx 处的 '(' 配对的 ')'，忽略字符串字面量与转义引号里的括号 */
    private static int findMatchingParen(String text, int openIdx) {
        // 维护括号嵌套深度，引号里的括号和 \" 转义不参与配对
        int depth = 0;
        boolean inQuote = false;
        for (int i = openIdx; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuote && c == '\\' && i + 1 < text.length()) {
                i++;
                continue;
            }
            if (inQuote && c == '"') {
                inQuote = false;
                continue;
            }
            if (inQuote) continue;
            if (c == '"') {
                inQuote = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }
}
