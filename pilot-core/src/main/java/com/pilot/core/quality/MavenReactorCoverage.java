package com.pilot.core.quality;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 校验多模块 Maven 验证命令是否联动编译了本轮已修改的上游模块。
 *
 * <p>当上游模块（如 {@code rover-common}）存在非测试源码或 {@code pom.xml} 改动，而下游模块仅通过
 * {@code mvn -pl <downstream> test}（不含 {@code -am/--also-make}、未把上游放进 {@code -pl}、
 * 也未在当前版本先行 {@code install} 上游）运行测试时，Maven 会静默加载本地 {@code ~/.m2} 中的旧快照包，
 * 造成假绿。本检查基于仓库内真实的 {@code pom.xml} 模块与依赖图发现此类缺口，单模块或无依赖模块零误报。
 */
public final class MavenReactorCoverage {
    private static final int MAX_REACTOR_DEPTH = 3;
    private static final int MAX_REACTOR_MODULES = 128;
    private static final long MAX_POM_BYTES = 512L * 1024L;
    private static final int RANK_TEST = 3;
    private static final int RANK_INSTALL = 7;

    private MavenReactorCoverage() {
    }

    private record ReactorGraph(Set<String> modules, Map<String, String> artifactToModule,
        Map<String, Set<String>> depsByModule) {
    }

    private record EffectiveTarget(boolean wholeReactor, boolean alsoMake, Set<String> modules) {
    }

    /**
     * 检查当前版本的通过验证命令是否存在“跳过已修改上游模块”的多模块 Maven 缺口。
     *
     * @param workspaceRoot 工作区根目录
     * @param changedPaths  当前任务净改动的文件路径（相对或反斜杠路径均可）
     * @param passingChecks 当前版本按执行先后排列的已通过验证记录或命令文本
     * @return 若存在缺口则返回可直接呈现给模型/用户的说明；否则返回 {@code null}
     */
    public static String staleUpstreamGap(Path workspaceRoot, Collection<String> changedPaths,
        List<String> passingChecks) {
        if (workspaceRoot == null || changedPaths == null || changedPaths.isEmpty() || passingChecks == null
            || passingChecks.isEmpty()) {
            return null;
        }
        ReactorGraph graph = loadReactorGraph(workspaceRoot);
        if (graph == null) {
            return null;
        }
        Set<String> modifiedUpstream = modifiedUpstreamModules(changedPaths, graph.modules);
        if (modifiedUpstream.isEmpty()) {
            return null;
        }
        return evaluateChecks(graph, modifiedUpstream, passingChecks);
    }

    private static String evaluateChecks(ReactorGraph graph, Set<String> modifiedUpstream, List<String> passingChecks) {
        Set<String> freshlyInstalled = new HashSet<>();
        Set<String> safelyTested = new HashSet<>();
        Map<String, Set<String>> staleByTarget = new LinkedHashMap<>();
        boolean rootReactorTested = false;

        for (String entry : passingChecks) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            if (entry.contains(" → ") && VerificationCheck.passingKind(entry) == VerificationCheck.Kind.OTHER) {
                continue;
            }
            VerificationScope.ParsedMaven mvn = VerificationScope.parseMavenCommand(VerificationCheck.commandKey(entry));
            if (mvn == null) {
                continue;
            }
            EffectiveTarget target = resolveTarget(mvn, graph);
            if (target == null) {
                continue;
            }
            if (mvn.rawRank() >= RANK_INSTALL) {
                recordInstalled(target, graph, freshlyInstalled);
            }
            if (mvn.effectiveRank() < RANK_TEST) {
                continue;
            }
            if (target.wholeReactor) {
                rootReactorTested = true;
                continue;
            }
            recordTestedTargets(target, graph, modifiedUpstream, freshlyInstalled, safelyTested, staleByTarget);
        }
        if (rootReactorTested) {
            return null;
        }
        safelyTested.forEach(staleByTarget::remove);
        if (staleByTarget.isEmpty()) {
            return null;
        }
        return formatGapMessage(staleByTarget);
    }

    private static void recordInstalled(EffectiveTarget target, ReactorGraph graph, Set<String> freshlyInstalled) {
        if (target.wholeReactor) {
            freshlyInstalled.addAll(graph.modules);
            return;
        }
        for (String mod : target.modules) {
            freshlyInstalled.add(mod);
            if (target.alsoMake) {
                freshlyInstalled.addAll(transitiveDeps(mod, graph.depsByModule));
            }
        }
    }

    private static void recordTestedTargets(EffectiveTarget target, ReactorGraph graph, Set<String> modifiedUpstream,
        Set<String> freshlyInstalled, Set<String> safelyTested, Map<String, Set<String>> staleByTarget) {
        for (String mod : target.modules) {
            Set<String> needed = transitiveDeps(mod, graph.depsByModule).stream()
                .filter(dep -> modifiedUpstream.contains(dep) && !freshlyInstalled.contains(dep))
                .collect(Collectors.toCollection(LinkedHashSet::new));
            if (needed.isEmpty() || target.alsoMake || target.modules.containsAll(needed)) {
                safelyTested.add(mod);
            } else {
                staleByTarget.computeIfAbsent(mod, ignored -> new LinkedHashSet<>()).addAll(needed);
            }
        }
    }

    private static EffectiveTarget resolveTarget(VerificationScope.ParsedMaven mvn, ReactorGraph graph) {
        if (!mvn.workDir().isEmpty() && !".".equals(mvn.workDir())) {
            String mod = matchModule(mvn.workDir(), graph);
            return mod == null ? null : new EffectiveTarget(false, false, Set.of(mod));
        }
        if (!mvn.pomFile().isEmpty() && !"pom.xml".equals(mvn.pomFile())) {
            String dir = mvn.pomFile().endsWith("/pom.xml")
                ? mvn.pomFile().substring(0, mvn.pomFile().length() - "/pom.xml".length()) : mvn.pomFile();
            String mod = matchModule(dir, graph);
            return mod == null ? null : new EffectiveTarget(false, false, Set.of(mod));
        }
        if (mvn.modules().isEmpty()) {
            return new EffectiveTarget(true, true, Set.of());
        }
        Set<String> resolved = new LinkedHashSet<>();
        for (String raw : mvn.modules()) {
            String mod = matchModule(raw, graph);
            if (mod != null) {
                resolved.add(mod);
            }
        }
        return resolved.isEmpty() ? null : new EffectiveTarget(false, mvn.alsoMake(), Set.copyOf(resolved));
    }

    private static String matchModule(String raw, ReactorGraph graph) {
        String normalized = normalizePath(raw);
        if (graph.modules.contains(normalized)) {
            return normalized;
        }
        String artifact = normalized.startsWith(":") ? normalized.substring(1) : normalized;
        int colon = artifact.lastIndexOf(':');
        if (colon >= 0) {
            artifact = artifact.substring(colon + 1);
        }
        return graph.artifactToModule.get(artifact);
    }

    private static Set<String> modifiedUpstreamModules(Collection<String> changedPaths, Set<String> modules) {
        Set<String> result = new LinkedHashSet<>();
        for (String raw : changedPaths) {
            String path = normalizePath(raw);
            if (path.isEmpty()) {
                continue;
            }
            String owner = longestOwnerModule(path, modules);
            if (owner == null) {
                continue;
            }
            String relative = path.substring(owner.length() + 1);
            if (relative.startsWith("src/test/")) {
                continue;
            }
            if ("pom.xml".equals(relative) || VerificationCheck.touchesVerifiableCode(List.of(path))) {
                result.add(owner);
            }
        }
        return result;
    }

    private static String longestOwnerModule(String path, Set<String> modules) {
        String best = null;
        for (String mod : modules) {
            if (path.startsWith(mod + "/") && (best == null || mod.length() > best.length())) {
                best = mod;
            }
        }
        return best;
    }

    private static Set<String> transitiveDeps(String start, Map<String, Set<String>> depsByModule) {
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(depsByModule.getOrDefault(start, Set.of()));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!visited.add(current)) {
                continue;
            }
            for (String next : depsByModule.getOrDefault(current, Set.of())) {
                if (!visited.contains(next)) {
                    queue.add(next);
                }
            }
        }
        return visited;
    }

    private static String formatGapMessage(Map<String, Set<String>> staleByTarget) {
        String details = staleByTarget.entrySet().stream()
            .map(e -> "模块 " + e.getKey() + " 依赖已修改的上游模块 " + String.join("、", e.getValue()))
            .collect(Collectors.joining("；"));
        String suggested = String.join(",", staleByTarget.keySet());
        return "检测到多模块 Maven 验证未联动编译上游改动（" + details
            + "），当前通过的测试命令仅单独指定了下游模块且未带 -am/--also-make（也未在当前版本先行 install 上游模块），"
            + "可能误用了本地 ~/.m2 中的旧快照包。请改用 mvn -pl " + suggested + " -am ... 或仓库根目录完整命令重新验证当前版本。";
    }

    /* ---------- Reactor Discovery ---------- */

    private static ReactorGraph loadReactorGraph(Path root) {
        Path rootPom = root.resolve("pom.xml");
        if (!Files.isRegularFile(rootPom)) {
            return null;
        }
        Set<String> modules = new LinkedHashSet<>();
        discoverModules(root, "", 0, modules);
        if (modules.size() < 2) {
            return null;
        }
        Map<String, String> artifactToModule = new HashMap<>();
        Map<String, String> pomByModule = new LinkedHashMap<>();
        for (String mod : modules) {
            String pom = readPomText(root.resolve(mod).resolve("pom.xml"));
            if (pom == null) {
                continue;
            }
            pomByModule.put(mod, pom);
            String artifactId = extractProjectArtifactId(pom);
            if (!artifactId.isEmpty()) {
                artifactToModule.putIfAbsent(artifactId, mod);
            }
        }
        if (artifactToModule.size() < 2) {
            return null;
        }
        Map<String, Set<String>> depsByModule = new HashMap<>();
        for (Map.Entry<String, String> entry : pomByModule.entrySet()) {
            depsByModule.put(entry.getKey(), extractReactorDeps(entry.getKey(), entry.getValue(), artifactToModule));
        }
        return new ReactorGraph(Set.copyOf(modules), Map.copyOf(artifactToModule), depsByModule);
    }

    private static void discoverModules(Path root, String prefix, int depth, Set<String> out) {
        if (depth >= MAX_REACTOR_DEPTH || out.size() >= MAX_REACTOR_MODULES) {
            return;
        }
        Path pomFile = prefix.isEmpty() ? root.resolve("pom.xml") : root.resolve(prefix).resolve("pom.xml");
        String pom = readPomText(pomFile);
        if (pom == null) {
            return;
        }
        for (String block : extractTagBlocks(pom, "modules")) {
            for (String rawMod : extractTagTexts(block, "module")) {
                String joined = normalizePath(prefix.isEmpty() ? rawMod : prefix + "/" + rawMod);
                if (joined.isEmpty() || joined.startsWith("..") || out.size() >= MAX_REACTOR_MODULES) {
                    continue;
                }
                if (Files.isRegularFile(root.resolve(joined).resolve("pom.xml")) && out.add(joined)) {
                    discoverModules(root, joined, depth + 1, out);
                }
            }
        }
    }

    private static Set<String> extractReactorDeps(String selfModule, String pom, Map<String, String> artifactToModule) {
        Set<String> deps = new LinkedHashSet<>();
        String withoutMgmt = stripTagBlocks(stripTagBlocks(pom, "dependencyManagement"), "build");
        for (String block : extractTagBlocks(withoutMgmt, "dependencies")) {
            String clean = stripTagBlocks(block, "exclusions");
            for (String artifact : extractTagTexts(clean, "artifactId")) {
                String depModule = artifactToModule.get(artifact);
                if (depModule != null && !selfModule.equals(depModule)) {
                    deps.add(depModule);
                }
            }
        }
        for (String parent : extractTagBlocks(pom, "parent")) {
            for (String artifact : extractTagTexts(parent, "artifactId")) {
                String depModule = artifactToModule.get(artifact);
                if (depModule != null && !selfModule.equals(depModule)) {
                    deps.add(depModule);
                }
            }
        }
        return deps;
    }

    private static String extractProjectArtifactId(String pom) {
        String stripped = stripTagBlocks(pom, "parent");
        stripped = stripTagBlocks(stripped, "dependencyManagement");
        stripped = stripTagBlocks(stripped, "dependencies");
        stripped = stripTagBlocks(stripped, "build");
        stripped = stripTagBlocks(stripped, "profiles");
        stripped = stripTagBlocks(stripped, "reporting");
        List<String> ids = extractTagTexts(stripped, "artifactId");
        return ids.isEmpty() ? "" : ids.getFirst();
    }

    private static String readPomText(Path pomFile) {
        try {
            if (!Files.isRegularFile(pomFile) || Files.size(pomFile) > MAX_POM_BYTES) {
                return null;
            }
            return stripXmlComments(Files.readString(pomFile, StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            return null;
        }
    }

    /* ---------- Zero-Regex XML Helpers ---------- */

    private static String stripXmlComments(String xml) {
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;
        while (pos < xml.length()) {
            int start = xml.indexOf("<!--", pos);
            if (start < 0) {
                out.append(xml, pos, xml.length());
                break;
            }
            out.append(xml, pos, start);
            int end = xml.indexOf("-->", start + 4);
            pos = end < 0 ? xml.length() : end + 3;
        }
        return out.toString();
    }

    private static String stripTagBlocks(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;
        while (pos < xml.length()) {
            int start = xml.indexOf(open, pos);
            if (start < 0) {
                out.append(xml, pos, xml.length());
                break;
            }
            out.append(xml, pos, start);
            int end = xml.indexOf(close, start + open.length());
            pos = end < 0 ? xml.length() : end + close.length();
        }
        return out.toString();
    }

    private static List<String> extractTagBlocks(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        List<String> blocks = new ArrayList<>();
        int pos = 0;
        while (pos < xml.length()) {
            int start = xml.indexOf(open, pos);
            if (start < 0) {
                break;
            }
            int bodyStart = start + open.length();
            int end = xml.indexOf(close, bodyStart);
            if (end < 0) {
                break;
            }
            blocks.add(xml.substring(bodyStart, end));
            pos = end + close.length();
        }
        return blocks;
    }

    private static List<String> extractTagTexts(String xml, String tag) {
        List<String> values = new ArrayList<>();
        for (String block : extractTagBlocks(xml, tag)) {
            String trimmed = block.strip();
            if (!trimmed.isEmpty() && !trimmed.contains("<")) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private static String normalizePath(String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw.strip().replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
