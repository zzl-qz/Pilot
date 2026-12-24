package com.pilot.server.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.workspace.PathValidator;
import com.pilot.server.agent.PreFlightLocator.Candidate;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * Pre-flight 工作区作用域解析、前端 1-hop 相对引用扩散与定向 check:* 脚本匹配器。
 */
@Slf4j
final class PreFlightScopeResolver {

    private static final long ONE_HOP_MIN_REMAINING_MS = 120L; // 执行 1-hop import 扩散所需最低剩余预算
    private static final int MAX_SUBPROJECT_CACHE_SIZE = 64; // 子项目缓存工作区条目上限
    private static final int MAX_ONE_HOP_SOURCES = 2; // 参与 1-hop 扩散的 Top 源码文件数
    private static final int MAX_ONE_HOP_PER_SOURCE = 3; // 单文件最多扩散的相对引用数
    private static final int MAX_TARGETED_CHECKS = 4; // 最多推荐的定向检查脚本数

    private static final Map<Path, CachedSubprojects> SUBPROJECT_CACHE = new ConcurrentHashMap<>();
    private static final Pattern RELATIVE_IMPORT_PATTERN =
        Pattern.compile("(?:from|import)\\s+['\"](\\.\\.?/[^'\"\\r\\n]+)['\"]");
    private static final Pattern EXTENSIONLESS_DIR_TOKEN =
        Pattern.compile("(?<![\\w./\\\\-])([A-Za-z0-9_-]++(?:/[A-Za-z0-9_-]++)++)(?![\\w./\\\\-])");
    private static final List<String> JS_IMPORT_EXTENSIONS = List.of("", ".ts", ".tsx", ".mts", ".cts", ".js", ".jsx",
        ".mjs", ".cjs", ".vue", "/index.ts", "/index.tsx", "/index.js", "/index.jsx");
    private static final Set<String> GENERIC_DIR_SEGMENTS =
        Set.of("src", "main", "test", "java", "resources", "components", "pages", "hooks", "utils", "types", "styles");

    @Getter
    private static class CachedSubprojects {

        private final String manifestSig; // 工作区清单 stat 指纹
        private final List<String> relPaths; // 已缓存的 Node 子项目相对路径

        private CachedSubprojects(String manifestSig, List<String> relPaths) {
            this.manifestSig = manifestSig;
            this.relPaths = relPaths;
        }
    }

    private PreFlightScopeResolver() {
    }

    /** 识别用户在任务描述中点名的 Monorepo 子应用目录或唯一短名（如 apps/crm_web / crm_web）。 */
    static WorkspaceScope resolveWorkspaceScope(Path root, String query) {
        if (root == null || query == null || query.isBlank()) {
            return WorkspaceScope.NONE;
        }
        List<String> subprojects = cachedSubprojects(root);
        String normalizedQuery = query.replace('\\', '/');
        String lowerQuery = normalizedQuery.toLowerCase(Locale.ROOT);
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        LinkedHashSet<String> scopeTokens = new LinkedHashSet<>();

        // 1. 匹配已发现的 Monorepo 子项目路径或唯一子目录短名
        Map<String, Integer> baseNameFreq = new HashMap<>();
        for (String sub : subprojects) {
            baseNameFreq.merge(subBaseName(sub).toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        for (String sub : subprojects) {
            String lowerSub = sub.toLowerCase(Locale.ROOT);
            String lowerBase = subBaseName(sub).toLowerCase(Locale.ROOT);
            if (containsBoundedToken(lowerQuery, lowerSub)) {
                targets.add(sub);
                scopeTokens.add(lowerSub);
                scopeTokens.add(lowerBase);
            } else if (lowerBase.length() >= 3 && baseNameFreq.getOrDefault(lowerBase, 0) == 1
                && containsBoundedToken(lowerQuery, lowerBase)) {
                targets.add(sub);
                scopeTokens.add(lowerBase);
            }
        }

        // 2. 补充识别文本中直接给出的真实存在子目录路径（排除通用目录段）
        Matcher dirMatcher = EXTENSIONLESS_DIR_TOKEN.matcher(normalizedQuery);
        while (dirMatcher.find()) {
            String dirRel = PreFlightModels.stripLeadingDotSlash(dirMatcher.group(1));
            if (targets.contains(dirRel) || isGenericDirPath(dirRel)) {
                continue;
            }
            Path resolved = root.resolve(dirRel).normalize();
            if (resolved.startsWith(root) && Files.isDirectory(resolved) && !Files.isSymbolicLink(resolved)) {
                targets.add(dirRel);
                scopeTokens.add(dirRel.toLowerCase(Locale.ROOT));
                scopeTokens.add(subBaseName(dirRel).toLowerCase(Locale.ROOT));
            }
        }
        if (targets.isEmpty()) {
            return WorkspaceScope.NONE;
        }
        return new WorkspaceScope(List.copyOf(targets), subprojects, Set.copyOf(scopeTokens));
    }

    /** 剩余预算充足时，对 Top 2 高置信前端源码沿相对 import 做零进程 1-hop 公共 helper 扩散。 */
    static void expandOneHopImports(ScanContext base, long hardDeadline) {
        if (hardDeadline - System.nanoTime() < TimeUnit.MILLISECONDS.toNanos(ONE_HOP_MIN_REMAINING_MS)) {
            return;
        }
        List<String> topSources = base.getState().getScores().entrySet().stream()
            .filter(e -> e.getValue() >= PreFlightLocator.MIN_SCORE && !base.getExcluded().contains(e.getKey())
                && !PreFlightModels.isTestOrDocPath(e.getKey()) && isJsOrVueSource(e.getKey()))
            .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                .thenComparing(Map.Entry::getKey))
            .limit(MAX_ONE_HOP_SOURCES).map(Map.Entry::getKey).toList();
        for (String sourceDisplay : topSources) {
            if (System.nanoTime() >= hardDeadline) {
                return;
            }
            resolveAndAddRelativeImports(base, sourceDisplay);
        }
    }

    /** 基于作用域或 Top 候选所属子应用，匹配与任务关键词/候选路径相关的定向 check:* 脚本。 */
    static List<String> matchTargetedChecks(Path root, String query, List<Candidate> ranked, WorkspaceScope scope) {
        LinkedHashSet<String> appDirs = resolveCandidateAppDirs(ranked, scope);
        if (appDirs.isEmpty()) return List.of();
        StringBuilder context = new StringBuilder(query.toLowerCase(Locale.ROOT));
        for (Candidate candidate : ranked) {
            context.append(' ').append(candidate.displayPath().toLowerCase(Locale.ROOT));
        }
        String haystack = context.toString();
        LinkedHashSet<String> matched = new LinkedHashSet<>();
        for (String appRel : appDirs) {
            collectAppTargetedChecks(root, appRel, haystack, matched);
            if (matched.size() >= MAX_TARGETED_CHECKS) break;
        }
        return List.copyOf(matched);
    }

    private static LinkedHashSet<String> resolveCandidateAppDirs(List<Candidate> ranked, WorkspaceScope scope) {
        LinkedHashSet<String> appDirs = new LinkedHashSet<>(scope.getTargetDirs());
        if (!appDirs.isEmpty() || scope.getAllSubprojects().isEmpty()) return appDirs;
        for (Candidate candidate : ranked) {
            collectMatchingSubprojects(candidate.displayPath(), scope.getAllSubprojects(), appDirs);
        }
        return appDirs;
    }

    private static void collectMatchingSubprojects(String displayPath, List<String> subprojects,
        LinkedHashSet<String> target) {
        for (String sub : subprojects) {
            if (displayPath.startsWith(sub + "/")) target.add(sub);
        }
    }

    private static void collectAppTargetedChecks(Path root, String appRel, String haystack,
        LinkedHashSet<String> matched) {
        Path appDir = root.resolve(appRel);
        var summary = MonorepoWorkspaceScanner.inspectPackageScripts(appDir.resolve("package.json"));
        for (String script : summary.getTargetedScripts()) {
            if (!scriptMatchesContext(script, haystack)) continue;
            matched.add(appRel + ": `" + script + "`");
            if (matched.size() >= MAX_TARGETED_CHECKS) return;
        }
    }

    private static List<String> cachedSubprojects(Path root) {
        Path normalized = root.toAbsolutePath().normalize();
        String sig = MonorepoWorkspaceScanner.quickWorkspaceManifestSig(normalized);
        CachedSubprojects cached = SUBPROJECT_CACHE.get(normalized);
        if (cached != null && cached.getManifestSig().equals(sig)) {
            return cached.getRelPaths();
        }
        List<String> relPaths = MonorepoWorkspaceScanner.discoverAllNodeSubprojectRelPaths(normalized);
        if (SUBPROJECT_CACHE.size() >= MAX_SUBPROJECT_CACHE_SIZE) {
            SUBPROJECT_CACHE.clear();
        }
        SUBPROJECT_CACHE.put(normalized, new CachedSubprojects(sig, relPaths));
        return relPaths;
    }

    private static boolean containsBoundedToken(String lowerQuery, String lowerToken) {
        int from = 0;
        while ((from = lowerQuery.indexOf(lowerToken, from)) >= 0) {
            int end = from + lowerToken.length();
            boolean leftOk = from == 0 || !isScopeBoundaryChar(lowerQuery.charAt(from - 1));
            boolean rightOk = end >= lowerQuery.length() || !isScopeBoundaryChar(lowerQuery.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = end;
        }
        return false;
    }

    private static boolean isScopeBoundaryChar(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-';
    }

    private static String subBaseName(String rel) {
        int slash = rel.lastIndexOf('/');
        return slash >= 0 ? rel.substring(slash + 1) : rel;
    }

    private static boolean isGenericDirPath(String dirRel) {
        for (String seg : dirRel.toLowerCase(Locale.ROOT).split("/")) {
            if (!GENERIC_DIR_SEGMENTS.contains(seg)) {
                return false;
            }
        }
        return true;
    }

    private static void resolveAndAddRelativeImports(ScanContext base, String sourceDisplay) {
        try {
            Path sourceFile = base.getValidator().resolve(sourceDisplay);
            if (!Files.isRegularFile(sourceFile) || Files.size(sourceFile) > PreFlightModels.MAX_SCAN_FILE_BYTES) {
                return;
            }
            Path parent = sourceFile.getParent();
            if (parent == null) return;
            String content = Files.readString(sourceFile, StandardCharsets.UTF_8);
            addMatchedRelativeImports(base, parent, sourceFile.getFileName().toString(), content);
        } catch (IOException | RuntimeException e) {
            log.debug("1-hop 相对引用扩散跳过 ({}): {}", sourceDisplay, e.getMessage());
        }
    }

    private static void addMatchedRelativeImports(ScanContext base, Path parent, String sourceName, String content) {
        Matcher matcher = RELATIVE_IMPORT_PATTERN.matcher(content);
        int added = 0;
        while (matcher.find() && added < MAX_ONE_HOP_PER_SOURCE) {
            Path target = resolveRelativeJsTarget(parent, matcher.group(1), base.getValidator());
            if (target == null) continue;
            String display = base.getValidator().display(target);
            if (PreFlightModels.isSensitivePath(display) || base.getExcluded().contains(display)
                || base.getState().getScores().containsKey(display)) {
                continue;
            }
            base.getState().getScores().put(display, PreFlightLocator.MIN_SCORE + 5);
            base.getState().getReasons().computeIfAbsent(display, ignored -> new LinkedHashSet<>())
                .add("被 " + sourceName + " 直接引用");
            added++;
        }
    }

    private static Path resolveRelativeJsTarget(Path parent, String spec, PathValidator validator) {
        for (String suffix : JS_IMPORT_EXTENSIONS) {
            Path candidate = parent.resolve(spec + suffix).normalize();
            if (Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate) && validator.allows(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isJsOrVueSource(String displayPath) {
        String lower = displayPath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".mts") || lower.endsWith(".cts")
            || lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")
            || lower.endsWith(".vue");
    }

    private static boolean scriptMatchesContext(String scriptName, String lowerContext) {
        int sep = Math.max(scriptName.indexOf(':'), Math.max(scriptName.indexOf('-'), scriptName.indexOf('_')));
        if (sep < 0 || sep + 1 >= scriptName.length()) {
            return false;
        }
        String domain = scriptName.substring(sep + 1).toLowerCase(Locale.ROOT);
        if (domain.length() < 3) {
            return false;
        }
        if (lowerContext.contains(domain)) {
            return true;
        }
        for (String part : domain.split("[-_:]")) {
            if (part.length() >= 4 && lowerContext.contains(part)) {
                return true;
            }
        }
        return false;
    }
}
