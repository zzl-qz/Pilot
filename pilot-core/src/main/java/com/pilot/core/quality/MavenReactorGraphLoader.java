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

    /** 从根 pom.xml 递归加载多模块反应堆拓扑；单模块或少于 2 个有效子模块时返回 null */
    static ReactorGraph load(Path root) {
        Path rootPom = root.resolve("pom.xml");
        if (!Files.isRegularFile(rootPom)) {
            return null;
        }

        // 1. 递归发现所有声明的子模块目录（限制深度和数量防异常仓库拖慢）
        Set<String> modules = new LinkedHashSet<>();
        discoverModules(root, "", 0, modules);
        if (modules.size() < 2) {
            return null;
        }

        // 2. 读取每个子模块 pom.xml 并建立 artifactId -> 模块目录映射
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

        // 3. 按 artifactId 反查每个子模块依赖了哪些同仓库内部模块，拼出完整拓扑图
        Map<String, Set<String>> depsByModule = new HashMap<>();
        for (Map.Entry<String, String> entry : pomByModule.entrySet()) {
            depsByModule.put(entry.getKey(), extractReactorDeps(entry.getKey(), entry.getValue(), artifactToModule));
        }
        return new ReactorGraph(Set.copyOf(modules), Map.copyOf(artifactToModule), depsByModule);
    }

    /** 规整模块/文件路径：统一正斜杠并去掉开头的 ./、/ 以及末尾斜杠 */
    static String normalizePath(String raw) {
        if (raw == null) {
            return "";
        }

        // 统一路径分隔符，再依次剥离前导 ./、/ 和末尾多余斜杠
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

    /** 递归读取当前目录 pom.xml 中的 <modules> 区块，发掘多级嵌套子模块 */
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

    /** 解析单个 <modules> 块里的 <module> 项，拒绝 .. 越界路径且只收录确实含 pom.xml 的目录 */
    private static void discoverModulesInBlock(Path root, String prefix, int depth, String block, Set<String> out) {
        for (String rawMod : extractTagTexts(block, "module")) {
            String joined = normalizePath(prefix.isEmpty() ? rawMod : prefix + "/" + rawMod);
            if (joined.isEmpty() || joined.startsWith("..") || out.size() >= MAX_REACTOR_MODULES) continue;
            if (Files.isRegularFile(root.resolve(joined).resolve("pom.xml")) && out.add(joined)) {
                discoverModules(root, joined, depth + 1, out);
            }
        }
    }

    /** 提取模块依赖的内部同仓模块：剔除 dependencyManagement/build/exclusions，同时把内部 parent 算作依赖 */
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

    /** 扫描 XML 片段里的 artifactId，只收集映射到同仓其他模块的内部依赖 */
    private static void collectReactorDepArtifacts(String selfModule, String xmlFragment,
                                                   Map<String, String> artifactToModule, Set<String> deps) {
        for (String artifact : extractTagTexts(xmlFragment, "artifactId")) {
            String depModule = artifactToModule.get(artifact);
            if (depModule != null && !selfModule.equals(depModule)) deps.add(depModule);
        }
    }

    /** 提取模块自身的顶层 artifactId：先剥掉 parent/dependencies/build 等子区块防误匹配 */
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

    /** 安全读取单个 pom.xml 并剔除 XML 注释，超大文件或读取失败直接返回 null */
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

    /** 线性扫描剔除成对起止标记之间的内容，避免用正则回溯处理大 XML 引发性能风险 */
    private static String stripDelimitedBlocks(String xml, String open, String close) {
        StringBuilder out = new StringBuilder(xml.length());
        int pos = 0;

        // 找到一段起止标记就只拷贝前面的保留内容并把游标跳到结束标记之后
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

    /** 线性扫描提取指定标签的所有闭合正文块，未闭合时立即停止 */
    private static List<String> extractTagBlocks(String xml, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        List<String> blocks = new ArrayList<>();
        int pos = 0;

        // 逐段按 indexOf 配对提取标签体，避免引入完整 DOM 解析器开销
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

    /** 提取叶子标签的纯文本值，顺手过滤掉仍含嵌套子标签的脏块 */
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
