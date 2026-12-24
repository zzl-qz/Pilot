package com.pilot.core.quality;

import com.pilot.core.quality.MavenReactorGraphLoader.ReactorGraph;
import com.pilot.core.quality.VerificationScope.ParsedMaven;
import lombok.Getter;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 校验多模块 Maven 验证命令是否联动编译了本轮已修改的上游模块：
 * 当上游存在主源码或 `pom.xml` 改动而下游仅单独运行 `-pl <downstream> test` 且未带 `-am`（也未先 `install` 上游）时，
 * 拦截可能误用本地 `~/.m2` 旧快照包造成的假绿；单模块或无依赖模块零误报
 */
public final class MavenReactorCoverage {

    private static final int RANK_TEST = 3; // 执行测试最低生命周期等级
    private static final int RANK_INSTALL = 7; // 安装产物到本地仓库的生命周期等级

    private MavenReactorCoverage() {
    }

    /**
     * 检查当前版本的通过验证命令是否存在跳过已修改上游模块的多模块 Maven 缺口；无缺口返回 null
     */
    public static String staleUpstreamGap(Path workspaceRoot, Collection<String> changedPaths,
            List<String> passingChecks) {
        if (workspaceRoot == null || changedPaths == null || changedPaths.isEmpty()
                || passingChecks == null || passingChecks.isEmpty()) {
            return null;
        }
        ReactorGraph graph = MavenReactorGraphLoader.load(workspaceRoot);
        if (graph == null) {
            return null;
        }
        Set<String> modifiedUpstream = modifiedUpstreamModules(changedPaths, graph.getModules());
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
            ParsedMaven mvn = VerificationScope.parseMavenCommand(VerificationCheck.commandKey(entry));
            if (mvn == null) {
                continue;
            }
            EffectiveTarget target = resolveTarget(mvn, graph);
            if (target == null) {
                continue;
            }
            if (mvn.getRawRank() >= RANK_INSTALL) {
                recordInstalled(target, graph, freshlyInstalled);
            }
            if (mvn.getEffectiveRank() < RANK_TEST) {
                continue;
            }
            if (target.isWholeReactor()) {
                rootReactorTested = true;
                continue;
            }
            recordTestedTargets(target, graph, modifiedUpstream, freshlyInstalled, safelyTested, staleByTarget);
        }
        if (rootReactorTested) {
            return null;
        }
        safelyTested.forEach(staleByTarget::remove);
        return staleByTarget.isEmpty() ? null : formatGapMessage(staleByTarget);
    }

    private static void recordInstalled(EffectiveTarget target, ReactorGraph graph, Set<String> freshlyInstalled) {
        if (target.isWholeReactor()) {
            freshlyInstalled.addAll(graph.getModules());
            return;
        }
        for (String mod : target.getModules()) {
            freshlyInstalled.add(mod);
            if (target.isAlsoMake()) {
                freshlyInstalled.addAll(transitiveDeps(mod, graph.getDepsByModule()));
            }
        }
    }

    private static void recordTestedTargets(EffectiveTarget target, ReactorGraph graph, Set<String> modifiedUpstream,
            Set<String> freshlyInstalled, Set<String> safelyTested, Map<String, Set<String>> staleByTarget) {
        for (String mod : target.getModules()) {
            Set<String> needed = transitiveDeps(mod, graph.getDepsByModule()).stream()
                    .filter(dep -> modifiedUpstream.contains(dep) && !freshlyInstalled.contains(dep))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (needed.isEmpty() || target.isAlsoMake() || target.getModules().containsAll(needed)) {
                safelyTested.add(mod);
            } else {
                staleByTarget.computeIfAbsent(mod, ignored -> new LinkedHashSet<>()).addAll(needed);
            }
        }
    }

    private static EffectiveTarget resolveTarget(ParsedMaven mvn, ReactorGraph graph) {
        if (!mvn.getWorkDir().isEmpty() && !".".equals(mvn.getWorkDir())) {
            String mod = matchModule(mvn.getWorkDir(), graph);
            return mod == null ? null : new EffectiveTarget(false, false, Set.of(mod));
        }
        if (!mvn.getPomFile().isEmpty() && !"pom.xml".equals(mvn.getPomFile())) {
            String dir = mvn.getPomFile().endsWith("/pom.xml")
                    ? mvn.getPomFile().substring(0, mvn.getPomFile().length() - "/pom.xml".length()) : mvn.getPomFile();
            String mod = matchModule(dir, graph);
            return mod == null ? null : new EffectiveTarget(false, false, Set.of(mod));
        }
        if (mvn.getModules().isEmpty()) {
            return new EffectiveTarget(true, true, Set.of());
        }
        Set<String> resolved = new LinkedHashSet<>();
        for (String raw : mvn.getModules()) {
            String mod = matchModule(raw, graph);
            if (mod != null) {
                resolved.add(mod);
            }
        }
        return resolved.isEmpty() ? null : new EffectiveTarget(false, mvn.isAlsoMake(), Set.copyOf(resolved));
    }

    private static String matchModule(String raw, ReactorGraph graph) {
        String normalized = MavenReactorGraphLoader.normalizePath(raw);
        if (graph.getModules().contains(normalized)) {
            return normalized;
        }
        String artifact = normalized.startsWith(":") ? normalized.substring(1) : normalized;
        int colon = artifact.lastIndexOf(':');
        if (colon >= 0) {
            artifact = artifact.substring(colon + 1);
        }
        return graph.getArtifactToModule().get(artifact);
    }

    private static Set<String> modifiedUpstreamModules(Collection<String> changedPaths, Set<String> modules) {
        Set<String> result = new LinkedHashSet<>();
        for (String raw : changedPaths) {
            String path = MavenReactorGraphLoader.normalizePath(raw);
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
            if (!visited.add(current)) continue;
            enqueueUnvisited(queue, visited, depsByModule.getOrDefault(current, Set.of()));
        }
        return visited;
    }

    private static void enqueueUnvisited(Deque<String> queue, Set<String> visited, Set<String> deps) {
        for (String next : deps) {
            if (!visited.contains(next)) queue.add(next);
        }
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

    @Getter
    private static class EffectiveTarget {

        private final boolean wholeReactor; // 是否覆盖整个根目录反应堆
        private final boolean alsoMake; // 是否联动编译上游依赖
        private final Set<String> modules; // 显式解析出的目标模块集合

        EffectiveTarget(boolean wholeReactor, boolean alsoMake, Set<String> modules) {
            this.wholeReactor = wholeReactor;
            this.alsoMake = alsoMake;
            this.modules = modules;
        }
    }
}
