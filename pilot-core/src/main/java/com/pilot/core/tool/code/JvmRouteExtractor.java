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

    static List<RouteEndpoint> extract(String[] lines, List<FileOutline.Symbol> symbols, EnumSet<ArchRole> roles) {
        Map<String, String> stringConstants = collectJavaStringConstants(lines);
        Map<Integer, FileOutline.Symbol> symbolByLine = indexSymbolsByLine(symbols);
        List<RouteEndpoint> routes = new ArrayList<>();
        ScanState state = new ScanState();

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

    private static void handleAnnotationLine(String[] lines, int lineIndex, String trimmed, ScanState state,
                                             Map<String, String> constants,
                                             Map<Integer, FileOutline.Symbol> symbolByLine,
                                             List<RouteEndpoint> routes) {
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

    private static void flushPendingJaxRs(int lineIndex, ScanState state,
                                          Map<Integer, FileOutline.Symbol> symbolByLine, List<RouteEndpoint> routes) {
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

    private static RouteEndpoint parseSpringMapping(String[] lines, int lineIndex, String trimmed, boolean insideClass,
                                                    String classBasePath, Map<String, String> constants,
                                                    Map<Integer, FileOutline.Symbol> symbolByLine) {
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

    private static String joinAnnotationCall(String[] lines, int startIndex, String firstLine) {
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

    private static String extractAnnotationPath(String annotation, Map<String, String> constants) {
        int open = annotation.indexOf('(');
        if (open < 0) {
            return "";
        }
        int close = findMatchingParen(annotation, open);
        String inside = (close > open ? annotation.substring(open + 1, close) : annotation.substring(open + 1)).strip();
        if (inside.isEmpty()) {
            return "";
        }
        String namedValue = extractNamedArg(inside, "path");
        if (namedValue.isEmpty()) {
            namedValue = extractNamedArg(inside, "value");
        }
        String candidate = namedValue.isEmpty() ? firstPositionalArg(inside) : namedValue;
        return resolvePathExpression(candidate, constants);
    }

    private static String extractNamedArg(String inside, String key) {
        int pos = 0;
        while (pos < inside.length()) {
            int idx = inside.indexOf(key, pos);
            if (idx < 0) {
                return "";
            }
            boolean leftBoundary = idx == 0 || !RouteExtractor.isIdentChar(inside.charAt(idx - 1));
            int afterKey = idx + key.length();
            if (leftBoundary && afterKey < inside.length()) {
                int eq = RouteExtractor.skipSpaces(inside, afterKey);
                if (eq < inside.length() && inside.charAt(eq) == '=') {
                    return readArgValue(inside, eq + 1);
                }
            }
            pos = afterKey;
        }
        return "";
    }

    private static String firstPositionalArg(String inside) {
        int firstComma = RouteExtractor.findTopLevelComma(inside);
        String first = (firstComma >= 0 ? inside.substring(0, firstComma) : inside).strip();
        return (first.contains("=") && !first.startsWith("\"")) ? "" : first;
    }

    private static String readArgValue(String inside, int from) {
        int start = RouteExtractor.skipSpaces(inside, from);
        int end = start;
        boolean inQuote = false;
        int braceDepth = 0;
        while (end < inside.length()) {
            char c = inside.charAt(end);
            if (inQuote) {
                if (c == '\\' && end + 1 < inside.length()) {
                    end += 2;
                    continue;
                }
                if (c == '"') {
                    inQuote = false;
                }
            } else if (c == '"') {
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

    private static String resolvePathExpression(String expr, Map<String, String> constants) {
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
        String resolved = constants.get(cleaned);
        if (resolved != null) {
            return resolved;
        }
        int dot = cleaned.lastIndexOf('.');
        if (dot > 0 && dot + 1 < cleaned.length()) {
            String suffixResolved = constants.get(cleaned.substring(dot + 1));
            if (suffixResolved != null) {
                return suffixResolved;
            }
            if (isConstantPathRef(cleaned)) {
                return cleaned;
            }
        }
        return "";
    }

    private static String stripArrayBraces(String expr) {
        String cleaned = expr == null ? "" : expr.strip();
        if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).strip();
            int comma = RouteExtractor.findTopLevelComma(cleaned);
            if (comma >= 0) {
                cleaned = cleaned.substring(0, comma).strip();
            }
        }
        return cleaned;
    }

    private static String evaluateSimpleConcat(String expr, Map<String, String> constants) {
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

    private static Map<String, String> collectJavaStringConstants(String[] lines) {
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

    private static int findMatchingParen(String text, int openIdx) {
        int depth = 0;
        boolean inQuote = false;
        for (int i = openIdx; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '"') {
                    inQuote = false;
                }
                continue;
            }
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
