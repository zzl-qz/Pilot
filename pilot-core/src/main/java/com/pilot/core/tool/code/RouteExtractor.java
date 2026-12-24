package com.pilot.core.tool.code;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 多语言 HTTP 路由端点与架构角色线性提取器：零回溯正则，
 * 支持 Java/Kotlin (Spring/JAX-RS)、JS/TS (Express/Fastify/Hono/Next.js)、Python (FastAPI/Flask)、Go 与 Rust
 */
final class RouteExtractor {

    static final int MAX_LINE_CHARS = 1_024; // 单行扫描长度上限（防压缩产物干扰）
    private static final int MAX_LOOKAHEAD_LINES = 6; // 装饰器/属性向后查找处理函数的最大行数
    private static final Set<String> HTTP_VERBS = Set.of("get", "post", "put", "delete", "patch", "head", "options");
    private static final List<String> COMMON_HTTP_VERBS = List.of("GET", "POST", "PUT", "DELETE", "PATCH");
    private static final List<String> AXUM_HTTP_VERBS = List.of("get", "post", "put", "delete", "patch");
    private static final Set<String> ROUTER_RECEIVERS = Set.of(
            "app", "router", "server", "api", "fastify", "hono", "mux", "r", "e", "v1");

    enum ArchRole {
        ENTRYPOINT, CONTROLLER, SERVICE, FRONTEND_ENTRY
    }

    /**
     * 提取到的单条 HTTP 路由端点
     */
    @Getter
    static class RouteEndpoint {

        private final int line; // 1-based 源码行号
        private final String httpMethod; // HTTP 方法（如 GET/POST/ANY）
        private final String path; // 路由路径
        private final String handlerName; // 处理函数或方法名（可为空串）

        RouteEndpoint(int line, String httpMethod, String path, String handlerName) {
            this.line = line;
            this.httpMethod = httpMethod;
            this.path = path;
            this.handlerName = handlerName;
        }

        String displayLabel() {
            String base = httpMethod + " " + path;
            return handlerName == null || handlerName.isBlank() ? base : base + " -> " + handlerName;
        }
    }

    /**
     * 单文件识别出的路由集合与架构角色
     */
    @Getter
    static class FileArchitecture {

        static final FileArchitecture EMPTY = new FileArchitecture(List.of(), Set.of());

        private final List<RouteEndpoint> routes; // 文件内的路由端点列表
        private final Set<ArchRole> roles; // 文件承担的架构角色集合

        FileArchitecture(List<RouteEndpoint> routes, Set<ArchRole> roles) {
            this.routes = routes;
            this.roles = roles;
        }
    }

    private RouteExtractor() {
    }

    /** 按语言后缀分发路由与架构角色提取，只要文件里抽到了 HTTP 路由就顺带标为 CONTROLLER */
    static FileArchitecture analyze(String ext, String[] lines, List<FileOutline.Symbol> symbols) {
        if (ext == null || lines == null || lines.length == 0) {
            return FileArchitecture.EMPTY;
        }
        // 分语言抽取路由与入口/服务角色；凡含路由端点的文件自动归类 CONTROLLER
        EnumSet<ArchRole> roles = EnumSet.noneOf(ArchRole.class);
        List<RouteEndpoint> routes = switch (ext) {
            case "java", "kt", "kts" -> JvmRouteExtractor.extract(lines, symbols, roles);
            case "ts", "tsx", "js", "jsx", "mjs", "cjs" -> extractJsTs(lines, roles);
            case "py" -> extractPython(lines, roles);
            case "go" -> extractGo(lines, roles);
            case "rs" -> extractRust(lines, roles);
            default -> List.of();
        };
        if (!routes.isEmpty()) {
            roles.add(ArchRole.CONTROLLER);
        }
        return new FileArchitecture(List.copyOf(routes),
                roles.isEmpty() ? Set.of() : Collections.unmodifiableSet(roles));
    }

    /** 扫描 JS/TS 文件：识别服务/前端启动入口、Next.js App Router 导出及 Express/Fastify/Hono 路由调用 */
    private static List<RouteEndpoint> extractJsTs(String[] lines, EnumSet<ArchRole> roles) {
        // 跳过注释逐行识别启动点、Next.js 动词导出和 router.get(...) 调用
        List<RouteEndpoint> routes = new ArrayList<>();
        FileOutline.scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.contains(".listen(") || trimmed.contains("createServer(") || trimmed.contains("createRoot(")
                    || trimmed.contains("createApp(")) {
                roles.add(ArchRole.ENTRYPOINT);
            }
            RouteEndpoint nextHandler = matchNextJsRouteHandler(i + 1, trimmed);
            if (nextHandler != null) {
                routes.add(nextHandler);
                return;
            }
            RouteEndpoint callRoute = matchMethodCallRoute(i + 1, trimmed, false);
            if (callRoute != null) {
                routes.add(callRoute);
            }
        });
        return routes;
    }

    private static RouteEndpoint matchNextJsRouteHandler(int lineNumber, String trimmed) {
        if (!trimmed.startsWith("export ")) {
            return null;
        }
        for (String verb : COMMON_HTTP_VERBS) {
            if (trimmed.contains("function " + verb + "(") || trimmed.contains("const " + verb + " =")) {
                return new RouteEndpoint(lineNumber, verb, "(file-route)", verb);
            }
        }
        return null;
    }

    /** 扫描 Python 文件：识别 __main__/FastAPI/Flask 入口与 @app.get/@router.route 装饰器路由 */
    private static List<RouteEndpoint> extractPython(String[] lines, EnumSet<ArchRole> roles) {
        // 跳过超长压缩行和 # 注释，只对 @ 开头的装饰器行做路由解析
        List<RouteEndpoint> routes = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            if (raw.length() > MAX_LINE_CHARS) {
                continue;
            }
            String trimmed = raw.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if ((trimmed.contains("__name__") && trimmed.contains("__main__")) || trimmed.contains("FastAPI(")
                    || trimmed.contains("Flask(")) {
                roles.add(ArchRole.ENTRYPOINT);
            }
            if (!trimmed.startsWith("@")) continue;
            RouteEndpoint decoratorRoute = parsePythonDecoratorRoute(lines, i, trimmed);
            if (decoratorRoute != null) routes.add(decoratorRoute);
        }
        return routes;
    }

    /** 解析 FastAPI/Flask 路由装饰器，并向后最多看 6 行绑定紧随的 def/async def 处理函数 */
    private static RouteEndpoint parsePythonDecoratorRoute(String[] lines, int lineIndex, String trimmed) {
        // 解析装饰器点号后的动词（get/post/route/api_route），再取首个以 / 开头的字符串路径
        int dot = trimmed.indexOf('.');
        int open = trimmed.indexOf('(');
        if (dot < 0 || open < 0 || dot > open) {
            return null;
        }
        String verbToken = trimmed.substring(dot + 1, open).strip().toLowerCase(Locale.ROOT);
        String verb;
        if (HTTP_VERBS.contains(verbToken)) {
            verb = verbToken.toUpperCase(Locale.ROOT);
        } else if ("route".equals(verbToken) || "api_route".equals(verbToken)) {
            verb = extractPythonRouteMethod(trimmed);
        } else {
            return null;
        }
        String path = extractFirstQuotedLiteral(trimmed.substring(open + 1));
        if (!path.startsWith("/")) {
            return null;
        }
        String handler = findNextPythonDefName(lines, lineIndex + 1);
        int targetLine = handler.isEmpty() ? lineIndex + 1 : findNextPythonDefLine(lines, lineIndex + 1);
        return new RouteEndpoint(targetLine, verb, path, handler);
    }

    private static String extractPythonRouteMethod(String decorator) {
        for (String verb : COMMON_HTTP_VERBS) {
            if (decorator.contains("\"" + verb + "\"") || decorator.contains("'" + verb + "'")) {
                return verb;
            }
        }
        return "ANY";
    }

    private static String findNextPythonDefName(String[] lines, int from) {
        int end = Math.min(lines.length, from + MAX_LOOKAHEAD_LINES);
        for (int i = from; i < end; i++) {
            String t = lines[i].strip();
            if (t.startsWith("async def ")) {
                return extractIdentAfter(t, "async def ".length());
            }
            if (t.startsWith("def ")) {
                return extractIdentAfter(t, "def ".length());
            }
        }
        return "";
    }

    private static int findNextPythonDefLine(String[] lines, int from) {
        int end = Math.min(lines.length, from + MAX_LOOKAHEAD_LINES);
        for (int i = from; i < end; i++) {
            String t = lines[i].strip();
            if (t.startsWith("async def ") || t.startsWith("def ")) {
                return i + 1;
            }
        }
        return from;
    }

    private static List<RouteEndpoint> extractGo(String[] lines, EnumSet<ArchRole> roles) {
        List<RouteEndpoint> routes = new ArrayList<>();
        FileOutline.scanCStyleLines(lines, (i, raw) -> {
            String trimmed = raw.strip();
            if (trimmed.startsWith("func main(")) {
                roles.add(ArchRole.ENTRYPOINT);
            }
            RouteEndpoint route = matchMethodCallRoute(i + 1, trimmed, true);
            if (route != null) {
                routes.add(route);
            }
        });
        return routes;
    }

    private static List<RouteEndpoint> extractRust(String[] lines, EnumSet<ArchRole> roles) {
        List<RouteEndpoint> routes = new ArrayList<>();
        FileOutline.scanCStyleLines(lines, (i, raw) -> collectRustLine(lines, i, raw.strip(), roles, routes));
        return routes;
    }

    private static void collectRustLine(String[] lines, int lineIndex, String trimmed, EnumSet<ArchRole> roles,
                                        List<RouteEndpoint> routes) {
        if (trimmed.contains("fn main(")) roles.add(ArchRole.ENTRYPOINT);
        RouteEndpoint attr = trimmed.startsWith("#[") ? parseRustRouteAttribute(lines, lineIndex, trimmed) : null;
        if (attr != null) {
            routes.add(attr);
            return;
        }
        RouteEndpoint axum = parseRustAxumRoute(lineIndex, trimmed);
        if (axum != null) routes.add(axum);
    }

    private static RouteEndpoint parseRustAxumRoute(int lineIndex, String trimmed) {
        int routeIdx = trimmed.indexOf(".route(");
        if (routeIdx < 0) return null;
        String args = trimmed.substring(routeIdx + ".route(".length());
        String path = extractFirstQuotedLiteral(args);
        if (!path.startsWith("/")) return null;
        return new RouteEndpoint(lineIndex + 1, detectRustAxumVerb(args), path, "");
    }

    /** 解析 Actix/Rocket 的 #[get("/path")] 属性宏路由并向后关联处理 fn */
    private static RouteEndpoint parseRustRouteAttribute(String[] lines, int lineIndex, String trimmed) {
        // 支持带路径前缀的属性（如 #[actix_web::get("/...")]），剥出末段动词再提首个 '/' 路径
        int open = trimmed.indexOf('(');
        if (open <= 2) {
            return null;
        }
        String attrName = trimmed.substring(2, open).strip();
        int sep = attrName.lastIndexOf("::");
        String verbToken = (sep >= 0 ? attrName.substring(sep + 2) : attrName).toLowerCase(Locale.ROOT);
        if (!HTTP_VERBS.contains(verbToken)) {
            return null;
        }
        String path = extractFirstQuotedLiteral(trimmed.substring(open + 1));
        if (!path.startsWith("/")) {
            return null;
        }
        return new RouteEndpoint(lineIndex + 1, verbToken.toUpperCase(Locale.ROOT), path,
                findNextRustFnName(lines, lineIndex + 1));
    }

    private static String detectRustAxumVerb(String args) {
        for (String verb : AXUM_HTTP_VERBS) {
            if (args.contains(verb + "(")) {
                return verb.toUpperCase(Locale.ROOT);
            }
        }
        return "ANY";
    }

    private static String findNextRustFnName(String[] lines, int from) {
        int end = Math.min(lines.length, from + MAX_LOOKAHEAD_LINES);
        for (int i = from; i < end; i++) {
            String t = lines[i].strip();
            int fnIdx = t.indexOf("fn ");
            if (fnIdx >= 0) {
                return extractIdentAfter(t, fnIdx + 3);
            }
        }
        return "";
    }

    /** 线性识别 Express/Fastify/Hono/Gin/Chi/net/http 风格的路由注册调用 */
    private static RouteEndpoint matchMethodCallRoute(int lineNumber, String trimmed, boolean goMode) {
        // 顺着每个 receiver.method(...) 逐个检查：接收者像路由器、首参是以 '/' 开头的路径字面量即命中
        int dot = 0;
        while ((dot = trimmed.indexOf('.', dot)) >= 0) {
            int open = trimmed.indexOf('(', dot + 1);
            if (open <= dot + 1) break;
            String receiver = extractPrecedingIdent(trimmed, dot);
            String lower = trimmed.substring(dot + 1, open).strip().toLowerCase(Locale.ROOT);
            dot = open + 1;
            if (!isRouteMethod(receiver, lower, goMode)) continue;
            String argText = trimmed.substring(open + 1);
            String path = extractFirstQuotedLiteral(argText);
            if (!path.startsWith("/")) continue;
            String verb = HTTP_VERBS.contains(lower) ? lower.toUpperCase(Locale.ROOT) : "ANY";
            return new RouteEndpoint(lineNumber, verb, path, extractSecondArgHandler(argText));
        }
        return null;
    }

    private static boolean isRouteMethod(String receiver, String lowerMethod, boolean goMode) {
        if ("handlefunc".equals(lowerMethod) || "handle".equals(lowerMethod)) {
            return goMode;
        }
        if ("use".equals(lowerMethod) || "all".equals(lowerMethod) || HTTP_VERBS.contains(lowerMethod)) {
            return isRouterLikeReceiver(receiver);
        }
        return false;
    }

    private static boolean isRouterLikeReceiver(String receiver) {
        if (receiver.isEmpty()) {
            return false;
        }
        String lower = receiver.toLowerCase(Locale.ROOT);
        return ROUTER_RECEIVERS.contains(lower) || lower.endsWith("router") || lower.endsWith("routes")
                || lower.endsWith("group") || lower.endsWith("app");
    }

    private static String extractSecondArgHandler(String argText) {
        int comma = findTopLevelComma(argText);
        if (comma < 0 || comma + 1 >= argText.length()) {
            return "";
        }
        String ident = extractIdentAfter(argText.substring(comma + 1), 0);
        if (ident.isEmpty() || "async".equals(ident) || "function".equals(ident) || "func".equals(ident)) {
            return "";
        }
        return ident;
    }

    /** 拼接类前缀与方法子路径，自动去重多余斜杠或补斜杠（保留 ${CONST} 占位符原样连接） */
    static String joinPaths(String base, String sub) {
        // 避免出现 "//" 或漏掉中间 "/"，同时不破坏常量占位符拼接
        String a = base == null ? "" : base.strip();
        String b = sub == null ? "" : sub.strip();
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        if (b.startsWith("/") && a.endsWith("/")) {
            return a + b.substring(1);
        }
        if (!b.startsWith("/") && !a.endsWith("/") && b.charAt(0) != '$') {
            return a + "/" + b;
        }
        return a + b;
    }

    static String extractFirstQuotedLiteral(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char quote = text.charAt(i);
            if (quote != '"' && quote != '\'' && quote != '`') {
                continue;
            }
            return readUntilClosingQuote(text, i + 1, quote);
        }
        return "";
    }

    private static String readUntilClosingQuote(String text, int from, char quote) {
        // 按对应引号读到闭合位置（处理反斜杠转义），未闭合时返回空串防吞尾
        StringBuilder literal = new StringBuilder();
        int len = text.length();
        for (int j = from; j < len; j++) {
            char c = text.charAt(j);
            if (c == '\\' && j + 1 < len) {
                literal.append(text.charAt(++j));
                continue;
            }
            if (c == quote) {
                return literal.toString();
            }
            literal.append(c);
        }
        return "";
    }

    static int findTopLevelComma(String text) {
        // 跳过引号内容与嵌套 ()/{}/[]，只定位最外层参数分隔逗号
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\'' || c == '`') {
                i = skipQuotedSegment(text, i + 1, c);
            } else if (c == '(' || c == '{' || c == '[') {
                depth++;
            } else if ((c == ')' || c == '}' || c == ']') && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int skipQuotedSegment(String text, int from, char quote) {
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                i++;
                continue;
            }
            if (c == quote) return i;
        }
        return text.length();
    }

    private static String extractPrecedingIdent(String text, int beforeIdx) {
        int start = beforeIdx;
        while (start > 0 && isIdentChar(text.charAt(start - 1))) {
            start--;
        }
        return text.substring(start, beforeIdx);
    }

    private static String extractIdentAfter(String text, int start) {
        int i = skipSpaces(text, start);
        int begin = i;
        while (i < text.length() && isIdentChar(text.charAt(i))) {
            i++;
        }
        return text.substring(begin, i);
    }

    static int skipSpaces(String text, int from) {
        int i = from;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    static boolean isIdentChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '$';
    }
}
