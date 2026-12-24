package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorKind;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

/**
 * Pre-flight 锚点抽取器：从任务文本抽取路径/堆栈帧、类型与路由标识符、引号/界面字面量及中文领域词，
 * 同时过滤构建产物、CLI 命令与通用停用词，按权重优先级截断。
 */
final class PreFlightAnchorExtractor {

    private static final int STRONG_ASCII_THRESHOLD = 3; // 强 ASCII 锚点数达阈值后收缩中文领域词预算
    private static final int MIXED_MODE_MAX_DOMAIN_TERMS = 3; // 混合模式下保留的中文领域词上限

    private static final Pattern TRIVIAL_INPUT =
        Pattern.compile("^(?:你好|您好|嗨|hi|hello|ok|okay|好的|好|可以|继续|开始|开始吧|谢谢|thanks|thank you|收到|没问题)[！!。.~～\\s]*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATH_OR_FILE = Pattern.compile(
        "(?<![\\w./\\\\-])([\\w.-]++(?:[/\\\\][\\w.-]++)++|[A-Za-z0-9_.-]++\\.(?:java|kt|kts|ts|tsx|js|jsx|mjs|cjs|vue|py|go|rs|md|yml|yaml|json|sql|xml|css|scss|html|sh|cmd|ps1|c|h|cpp))(?:(?:#L?|:|L)([1-9]\\d{0,8}))?(?![\\w.-])");
    private static final Pattern JAVA_FRAME = Pattern
        .compile("\\bat\\s+(?:[\\w.$@-]+/)?([\\w$]++(?:\\.[\\w$<>]++)++)\\(([\\w$]++\\.java):([1-9]\\d{0,8})\\)");
    private static final Pattern CAMEL_IDENTIFIER = Pattern
        .compile("(?<![\\w./\\\\-])([A-Z][a-z0-9]++(?:[A-Z]++[a-z0-9]*+)++|[a-z]++[A-Z][A-Za-z0-9]{2,})(?![\\w-])");
    private static final Pattern DELIMITED_IDENTIFIER =
        Pattern.compile("(?<![\\w./\\\\-])([A-Za-z][A-Za-z0-9]*+(?:[_-][A-Za-z0-9]++)++)(?![\\w-])");
    private static final Pattern ROUTE_ANCHOR =
        Pattern.compile("(?<![\\w])(/[a-zA-Z0-9_-]++(?:/[a-zA-Z0-9_{}:-]++)++)");
    private static final Pattern BACKTICK_OR_QUOTED =
        Pattern.compile("`[^`\\r\\n]{2,80}`|\"[^\"\\r\\n]{2,80}\"|「[^」\\r\\n]{2,80}」|“[^”\\r\\n]{2,80}”");
    private static final Pattern UI_LABEL = Pattern.compile("(?:点击?|按下|选择)\\s*([\\p{IsHan}]{2,12}?)(?:按钮|以后|之后|后|时)");
    // 任务描述中常见的 CLI / Git / 构建 / 静态检查命令字面量，不作为源码内容锚点以免污染候选槽位
    private static final Pattern CLI_OR_BUILD_LITERAL = Pattern.compile(
        "^(?:(?:sh|bash|zsh|cmd|powershell)\\s+)?(?:\\./)?(?:git|mvnw?|npm|pnpm|yarn|npx|node|python3?|pytest|cargo|go|docker|curl|rg|grep|sed|awk|java|javac|jlink)\\b.*"
            + "|^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*(?:\\s.*)?$" + "|^-[a-zA-Z][-a-zA-Z0-9=.:]*$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern IGNORED_ARTIFACT_TOKEN = Pattern.compile(
        "(?<![\\w./\\\\-])[A-Za-z0-9_./\\\\-]+\\.(?:jar|war|zip|tar|gz|tgz|png|jpe?g|gif|webp|ico|log|lock|map|pdf|dmg|exe)(?![\\w.-])",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern HAN_ONLY = Pattern.compile("\\p{IsHan}+");
    private static final Pattern FILE_EXT = Pattern.compile(".*\\.[A-Za-z0-9]{1,6}$");
    private static final Pattern VERSION_OR_DATE = Pattern.compile("^[vV]?\\d++(?:[-_]\\d++)++$");

    private static final Set<String> LINT_OR_GATE_NOISE = Set.of("quality-gate", "high-cyclomatic-complexity",
        "too-many-statements", "long-method", "too-many-parameters", "deep-nesting", "duplicate-code",
        "checkstyle-strict", "spotless-check", "checkstyle-check");
    private static final Set<String> STOP_WORDS = Set.of("error", "config", "service", "controller", "manager",
        "helper", "utils", "index", "main", "test", "tests", "readme", "build", "target", "status", "result", "state",
        "value", "default", "false", "true", "null", "string", "object", "number", "boolean", "button", "input",
        "output", "message", "request", "response", "client", "server", "model", "agent", "pilot", "window", "system",
        "local", "start", "update", "create", "delete", "check", "enable", "disable", "failed", "success", "warning",
        "package", "typescript", "javascript", "springboot", "playwright", "electron", "markdown", "checkstyle",
        "spotless", "eslint", "prettier", "vitest", "webpack", "tsconfig", "localhost");

    private PreFlightAnchorExtractor() {
    }

    static boolean isTrivialInput(String query) {
        return query.length() < 6 || TRIVIAL_INPUT.matcher(query).matches();
    }

    static List<Anchor> extractAnchors(String query, WorkspaceScope scope) {
        LinkedHashMap<String, Anchor> found = new LinkedHashMap<>();
        String sanitized = IGNORED_ARTIFACT_TOKEN.matcher(query).replaceAll(" ");

        // 1. 抽取路径、堆栈帧、API 路由与代码标识符
        extractPathAndRouteAnchors(sanitized, found);
        extractIdentifierAnchors(sanitized, found, scope.getScopeTokens());
        long strongAsciiCount = found.values().stream()
            .filter(a -> a.getKind() == AnchorKind.PATH || a.getKind() == AnchorKind.IDENTIFIER).count();

        // 2. 抽取引号字面量、界面按钮文案与中文领域词
        extractQuotedAnchors(query, found);
        int domainLimit =
            strongAsciiCount < STRONG_ASCII_THRESHOLD ? PreFlightLocator.MAX_DOMAIN_TERMS : MIXED_MODE_MAX_DOMAIN_TERMS;
        String unquoted = BACKTICK_OR_QUOTED.matcher(sanitized).replaceAll(" ");
        for (ChineseDomainAnchors.DomainTerm term : ChineseDomainAnchors.extract(unquoted, domainLimit)) {
            addAnchor(found, term.text(), AnchorKind.DOMAIN_TERM, PreFlightModels.TIER_DOMAIN_TERM, null,
                term.groupKey());
        }

        // 3. 按权重与长度优先级截断至 MAX_ANCHORS，并附带显式作用域目录锚点
        List<Anchor> ranked = new ArrayList<>(found.values().stream()
            .sorted(Comparator.comparingInt(Anchor::getWeight).reversed()
                .thenComparingInt(a -> a.getKind() == AnchorKind.DOMAIN_TERM ? 0 : -a.getText().length()))
            .limit(PreFlightLocator.MAX_ANCHORS).toList());
        for (String targetDir : scope.getTargetDirs()) {
            ranked.add(new Anchor(targetDir, AnchorKind.SCOPE_DIR, PreFlightModels.TIER_PATH, null));
        }
        return List.copyOf(ranked);
    }

    static void addAnchor(Map<String, Anchor> found, String text, AnchorKind kind, int weight, String line) {
        addAnchor(found, text, kind, weight, line, text.toLowerCase(Locale.ROOT));
    }

    static void addAnchor(Map<String, Anchor> found, String text, AnchorKind kind, int weight, String line,
        String groupKey) {
        String key = text.toLowerCase(Locale.ROOT);
        Anchor existing = found.get(key);
        if (existing == null || existing.getWeight() < weight || (line != null && existing.getLine() == null)) {
            found.put(key, new Anchor(text, kind, weight, line, groupKey));
        }
    }

    static boolean isStopWord(String text) {
        return STOP_WORDS.contains(text.toLowerCase(Locale.ROOT));
    }

    static boolean looksLikeTypeStem(String value) {
        return value.length() >= 6 && Character.isUpperCase(value.charAt(0))
            && value.chars().anyMatch(Character::isLowerCase);
    }

    static Set<String> normalizeExcluded(Set<String> excludePaths) {
        if (excludePaths == null || excludePaths.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String path : excludePaths) {
            if (path != null && !path.isBlank()) {
                result.add(PreFlightModels.stripLeadingDotSlash(path.strip().replace('\\', '/')));
            }
        }
        return result;
    }

    private static void extractPathAndRouteAnchors(String query, Map<String, Anchor> found) {
        Set<Integer> frameFileOffsets = new LinkedHashSet<>();
        Matcher frame = JAVA_FRAME.matcher(query);
        while (frame.find()) {
            String pkgPrefix = javaFramePackagePrefix(frame.group(1));
            if (pkgPrefix.isEmpty()) {
                continue;
            }
            frameFileOffsets.add(frame.start(2));
            String suffix = pkgPrefix.replace('.', '/') + frame.group(2);
            addAnchor(found, suffix, AnchorKind.PATH, PreFlightModels.TIER_PATH, frame.group(3));
        }
        Matcher pathMatcher = PATH_OR_FILE.matcher(query);
        while (pathMatcher.find()) {
            // 栈帧里的文件名属于该包，不是另外点名的仓库根路径
            if (frameFileOffsets.contains(pathMatcher.start(1))) {
                continue;
            }
            String rawPath = pathMatcher.group(1);
            if (!hasPathExtension(rawPath)) {
                continue;
            }
            String clean = PreFlightModels.stripLeadingDotSlash(rawPath.strip().replace('\\', '/'));
            if (clean.length() >= 4 && !isStopWord(clean)) {
                addAnchor(found, clean, AnchorKind.PATH, PreFlightModels.TIER_PATH, pathMatcher.group(2));
            }
        }
        Matcher routeMatcher = ROUTE_ANCHOR.matcher(query);
        while (routeMatcher.find()) {
            String route = routeMatcher.group(1).strip();
            if (route.length() >= 5 && !route.startsWith("//") && !looksLikeFilePath(route)) {
                addAnchor(found, route, AnchorKind.IDENTIFIER, PreFlightModels.TIER_IDENTIFIER, null);
            }
        }
    }

    private static void extractIdentifierAnchors(String query, Map<String, Anchor> found, Set<String> scopeTokens) {
        Matcher camelMatcher = CAMEL_IDENTIFIER.matcher(query);
        while (camelMatcher.find()) {
            String id = camelMatcher.group(1);
            if (id.length() >= 6 && !isStopWord(id) && !scopeTokens.contains(id.toLowerCase(Locale.ROOT))) {
                addAnchor(found, id, AnchorKind.IDENTIFIER, PreFlightModels.TIER_IDENTIFIER, null);
            }
        }
        Matcher delimMatcher = DELIMITED_IDENTIFIER.matcher(query);
        while (delimMatcher.find()) {
            String id = delimMatcher.group(1);
            if (id.length() >= 6 && !isStopWord(id) && !looksLikeVersionOrDate(id) && !looksLikeCliOrGateNoise(id)
                && !scopeTokens.contains(id.toLowerCase(Locale.ROOT))) {
                addAnchor(found, id, AnchorKind.IDENTIFIER, PreFlightModels.TIER_IDENTIFIER, null);
            }
        }
    }

    private static void extractQuotedAnchors(String query, Map<String, Anchor> found) {
        Matcher quotedMatcher = BACKTICK_OR_QUOTED.matcher(query);
        while (quotedMatcher.find()) {
            String quoted = quotedMatcher.group();
            String trimmed = quoted.substring(1, quoted.length() - 1).strip();
            if (trimmed.length() < 2 || (trimmed.length() < 4 && !HAN_ONLY.matcher(trimmed).matches())
                || isStopWord(trimmed) || looksLikeCliOrGateNoise(trimmed) || isPathOrFileToken(trimmed)) {
                continue;
            }
            if (!trimmed.contains("  ")) {
                addAnchor(found, trimmed, AnchorKind.LITERAL, PreFlightModels.TIER_LITERAL, null);
            }
        }
        Matcher label = UI_LABEL.matcher(query);
        while (label.find()) {
            addAnchor(found, label.group(1), AnchorKind.LITERAL, PreFlightModels.TIER_LITERAL, null);
        }
    }

    private static boolean looksLikeCliOrGateNoise(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return LINT_OR_GATE_NOISE.contains(lower) || CLI_OR_BUILD_LITERAL.matcher(text).matches()
            || IGNORED_ARTIFACT_TOKEN.matcher(text).matches();
    }

    private static boolean looksLikeFilePath(String value) {
        return FILE_EXT.matcher(value).matches();
    }

    private static boolean looksLikeVersionOrDate(String value) {
        return VERSION_OR_DATE.matcher(value).matches();
    }

    private static boolean isPathOrFileToken(String value) {
        Matcher matcher = PATH_OR_FILE.matcher(value);
        return matcher.matches() && hasPathExtension(matcher.group(1));
    }

    private static boolean hasPathExtension(String rawPath) {
        int lastSep = Math.max(rawPath.lastIndexOf('/'), rawPath.lastIndexOf('\\'));
        if (lastSep < 0) {
            return true;
        }
        int lastDot = rawPath.lastIndexOf('.');
        int extLen = rawPath.length() - lastDot - 1;
        if (lastDot <= lastSep || extLen < 1 || extLen > 8) {
            return false;
        }
        for (int i = lastDot + 1; i < rawPath.length(); i++) {
            char ch = rawPath.charAt(i);
            if (!((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9'))) {
                return false;
            }
        }
        return true;
    }

    private static String javaFramePackagePrefix(String qualifiedMethod) {
        int methodDot = qualifiedMethod.lastIndexOf('.');
        if (methodDot <= 0) {
            return "";
        }
        int classDot = qualifiedMethod.lastIndexOf('.', methodDot - 1);
        return classDot > 0 ? qualifiedMethod.substring(0, classDot + 1) : "";
    }
}
