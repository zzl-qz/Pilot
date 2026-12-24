package com.pilot.core.quality;

import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Maven 多模块反应堆拓扑加载器：基于无正则 XML 线性扫描解析仓库真实 `pom.xml` 模块与内部依赖图
 */
final class MavenReactorGraphLoader {

    private static final int MAX_REACTOR_DEPTH = 3; // 递归发现子模块的最大层级
    private static final int MAX_REACTOR_MODULES = 128; // 单仓库最多解析的子模块数量
    private static final long MAX_POM_BYTES = 512L * 1024L; // 单个 pom.xml 读取上限

    private MavenReactorGraphLoader() {
    }

    static ReactorGraph load(Path root) {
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

    static String normalizePath(String raw) {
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
            discoverModulesInBlock(root, prefix, depth, block, out);
        }
    }

    private static void discoverModulesInBlock(Path root, String prefix, int depth, String block, Set<String> out) {
        for (String rawMod : extractTagTexts(block, "module")) {
            String joined = normalizePath(prefix.isEmpty() ? rawMod : prefix + "/" + rawMod);
            if (joined.isEmpty() || joined.startsWith("..") || out.size() >= MAX_REACTOR_MODULES) continue;
            if (Files.isRegularFile(root.resolve(joined).resolve("pom.xml")) && out.add(joined)) {
                discoverModules(root, joined, depth + 1, out);
            }
        }
    }

    private static Set<String> extractReactorDeps(String selfModule, String pom, Map<String, String> artifactToModule) {
        Set<String> deps = new LinkedHashSet<>();
        String withoutMgmt = stripTagBlocks(stripTagBlocks(pom, "dependencyManagement"), "build");
        for (String block : extractTagBlocks(withoutMgmt, "dependencies")) {
            collectReactorDepArtifacts(selfModule, stripTagBlocks(block, "exclusions"), artifactToModule, deps);
        }
        for (String parent : extractTagBlocks(pom, "parent")) {
            collectReactorDepArtifacts(selfModule, parent, artifactToModule, deps);
        }
        return deps;
    }

    private static void collectReactorDepArtifacts(String selfModule, String xmlFragment,
                                                   Map<String, String> artifactToModule, Set<String> deps) {
        for (String artifact : extractTagTexts(xmlFragment, "artifactId")) {
            String depModule = artifactToModule.get(artifact);
            if (depModule != null && !selfModule.equals(depModule)) deps.add(depModule);
        }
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

    private static String stripXmlComments(String xml) {
        return stripDelimitedBlocks(xml, "<!--", "-->");
    }

    private static String stripTagBlocks(String xml, String tag) {
        return stripDelimitedBlocks(xml, "<" + tag + ">", "</" + tag + ">");
    }

    private static String stripDelimitedBlocks(String xml, String open, String close) {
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

    @Getter
    static class ReactorGraph {

        private final Set<String> modules; // 反应堆模块相对目录集合
        private final Map<String, String> artifactToModule; // artifactId 到模块目录的映射
        private final Map<String, Set<String>> depsByModule; // 模块直接依赖的上游反应堆模块

        ReactorGraph(Set<String> modules, Map<String, String> artifactToModule, Map<String, Set<String>> depsByModule) {
            this.modules = modules;
            this.artifactToModule = artifactToModule;
            this.depsByModule = depsByModule;
        }
    }
}
