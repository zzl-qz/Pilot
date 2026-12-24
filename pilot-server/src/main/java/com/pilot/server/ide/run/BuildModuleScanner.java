package com.pilot.server.ide.run;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import com.pilot.core.workspace.PathValidator;
import com.pilot.core.workspace.WorkspaceViolationException;

import lombok.extern.slf4j.Slf4j;

/**
 * Maven / Gradle 多层子模块与子项目目录探测器（包内纯静态协作者，负责安全递归解析 pom.xml 与 settings.gradle）。
 */
@Slf4j
final class BuildModuleScanner {

    static final int MAX_CONFIG_FILE_BYTES = 512 * 1024; // 单配置文件读取字节上限 512 KiB
    static final int MAX_MODULES = 64; // 单构建工程最多收集的子模块数

    private static final int MAX_MAVEN_MODULE_DEPTH = 3; // Maven 聚合子模块最大递归深度
    private static final Pattern XML_MODULE_FALLBACK =
        Pattern.compile("<module>\\s*([^<\\s][^<]*?)\\s*</module>"); // DOM 失败时的兜底模块标签匹配
    private static final Pattern GRADLE_INCLUDE =
        Pattern.compile("(?m)^\\s*include\\s*(?:\\(([^)]+)\\)|([^\\r\\n]+))"); // Gradle settings include 声明匹配
    private static final Pattern QUOTED_TOKEN = Pattern.compile("['\"]([^'\"]+)['\"]"); // 单/双引号子项目路径提取
    private static final Pattern LEADING_COLONS = Pattern.compile("^:+"); // Gradle 子项目前导冒号

    private BuildModuleScanner() {
    }

    /** 根目录已经有 pom 时从它往下找模块，否则看看一级目录里有没有独立项目。 */
    static List<Path> findMavenRoots(Path root, Set<String> ignoredDirs) {
        if (isRegularNonLink(root.resolve("pom.xml"))) {
            return List.of(root);
        }
        return listDirectChildProjects(root, ignoredDirs, List.of("pom.xml"));
    }

    /** Gradle 的多模块项目在根目录可能只有 settings 文件，也算一个入口。 */
    static List<Path> findGradleRoots(Path root, Set<String> ignoredDirs) {
        if (!firstExistingFile(root,
            List.of("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")).isEmpty()) {
            return List.of(root);
        }
        return listDirectChildProjects(root, ignoredDirs,
            List.of("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle"));
    }

    /** 递归收集 Maven 多层子模块；若父 pom 未声明 modules，也自动兜底发现一级子目录中的 pom.xml。 */
    static List<String> collectMavenModules(Path projectDir, PathValidator validator, Set<String> ignoredDirs) {
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        Set<Path> visited = new HashSet<>();
        modules.add("");
        collectMavenRecursive(projectDir, projectDir, 0, validator, ignoredDirs, visited, modules);
        return List.copyOf(modules);
    }

    /** 沿每一层 pom 声明的模块向下找，见过的目录不再进去。 */
    private static void collectMavenRecursive(Path projectDir, Path currentDir, int depth, PathValidator validator,
        Set<String> ignoredDirs, Set<Path> visited, LinkedHashSet<String> modules) {
        if (depth >= MAX_MAVEN_MODULE_DEPTH || modules.size() >= MAX_MODULES || !visited.add(currentDir)) {
            return;
        }
        Path pomFile = currentDir.resolve("pom.xml");
        if (!isRegularNonLink(pomFile)) {
            return;
        }
        List<String> declared = parseMavenModules(pomFile);
        List<Path> nextDirs = new ArrayList<>();
        for (String rawModule : declared) {
            if (modules.size() >= MAX_MODULES) break;
            resolveMavenModule(projectDir, currentDir, rawModule, validator, modules, nextDirs);
        }
        // 部分仓库父 pom 仅做聚合或占位未列出 <modules>，补扫直接子目录中的独立 pom.xml
        if (declared.isEmpty() && depth == 0) {
            collectDirectChildPomModules(projectDir, currentDir, ignoredDirs, modules, nextDirs);
        }
        for (Path nextDir : nextDirs) {
            collectMavenRecursive(projectDir, nextDir, depth + 1, validator, ignoredDirs, visited, modules);
        }
    }

    /** 模块名相对声明它的那份 pom 解析，保存时统一改成相对项目根目录的路径。 */
    private static void resolveMavenModule(Path projectDir, Path currentDir, String rawModule, PathValidator validator,
        LinkedHashSet<String> modules, List<Path> nextDirs) {
        String normalized = RunConfiguration.normalizeRelativePath(rawModule);
        if (normalized.isEmpty()) return;
        try {
            Path resolved = validator.resolve(currentDir.resolve(normalized).normalize().toString());
            if (!Files.isDirectory(resolved) || Files.isSymbolicLink(resolved) || !resolved.startsWith(projectDir)) {
                return;
            }
            String rel = RunConfiguration.normalizeRelativePath(projectDir.relativize(resolved).toString());
            if (modules.add(rel)) nextDirs.add(resolved);
        } catch (WorkspaceViolationException | IllegalArgumentException error) {
            log.warn("忽略越界或非法的 Maven 子模块声明 '{}'：{}", rawModule, error.getMessage());
        }
    }

    private static void collectDirectChildPomModules(Path projectDir, Path currentDir, Set<String> ignoredDirs,
        LinkedHashSet<String> modules, List<Path> nextDirs) {
        for (Path child : listDirectChildProjects(currentDir, ignoredDirs, List.of("pom.xml"))) {
            if (modules.size() >= MAX_MODULES) break;
            String rel = RunConfiguration.normalizeRelativePath(projectDir.relativize(child).toString());
            if (modules.add(rel)) nextDirs.add(child);
        }
    }

    /** 收集 Gradle 根目录及 settings.gradle(.kts) 中 include 的多模块子目录。 */
    static List<String> collectGradleModules(Path projectDir, PathValidator validator) {
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        modules.add("");
        String settingsName = firstExistingFile(projectDir, List.of("settings.gradle.kts", "settings.gradle"));
        if (settingsName.isEmpty()) return List.copyOf(modules);
        String content = readBoundedUtf8(projectDir.resolve(settingsName), MAX_CONFIG_FILE_BYTES);
        Matcher includeMatcher = GRADLE_INCLUDE.matcher(content);
        while (includeMatcher.find() && modules.size() < MAX_MODULES) {
            String args = includeMatcher.group(1) != null ? includeMatcher.group(1) : includeMatcher.group(2);
            collectGradleIncludeArgs(projectDir, validator, args, modules);
        }
        return List.copyOf(modules);
    }

    /** Gradle 写的是 :app:api，落到目录里就是 app/api。 */
    private static void collectGradleIncludeArgs(Path projectDir, PathValidator validator, String args,
        LinkedHashSet<String> modules) {
        Matcher tokenMatcher = QUOTED_TOKEN.matcher(args);
        while (tokenMatcher.find() && modules.size() < MAX_MODULES) {
            String raw = LEADING_COLONS.matcher(tokenMatcher.group(1).strip()).replaceFirst("").replace(':', '/');
            resolveGradleSubproject(projectDir, validator, raw, modules);
        }
    }

    /** 只接受项目内实际存在的子目录，链接指向的目录不参与扫描。 */
    private static void resolveGradleSubproject(Path projectDir, PathValidator validator, String raw,
        LinkedHashSet<String> modules) {
        String normalized = RunConfiguration.normalizeRelativePath(raw);
        if (normalized.isEmpty()) return;
        try {
            Path resolved = validator.resolve(projectDir.resolve(normalized).normalize().toString());
            if (!Files.isDirectory(resolved) || Files.isSymbolicLink(resolved) || !resolved.startsWith(projectDir)) {
                return;
            }
            modules.add(RunConfiguration.normalizeRelativePath(projectDir.relativize(resolved).toString()));
        } catch (WorkspaceViolationException | IllegalArgumentException error) {
            log.warn("忽略越界或非法的 Gradle 子项目声明 '{}'：{}", raw, error.getMessage());
        }
    }

    /** 尽量从 XML 结构里找模块，正在编辑的 pom 即使暂时不完整也可以试着读。 */
    static List<String> parseMavenModules(Path pomFile) {
        String content = readBoundedUtf8(pomFile, MAX_CONFIG_FILE_BYTES);
        if (content.isBlank()) return List.of();
        List<String> modules = new ArrayList<>();
        try {
            collectXmlModuleNodes(parseXmlSafely(content), modules);
        } catch (ParserConfigurationException | SAXException | IOException error) {
            log.warn("安全解析 pom.xml 失败，回退正则提取子模块（{}）：{}", pomFile.getFileName(), error.getMessage());
            // 这里只提取模块名，后面还要逐个检查路径能不能用。
            Matcher matcher = XML_MODULE_FALLBACK.matcher(content);
            while (matcher.find() && modules.size() < MAX_MODULES) {
                modules.add(matcher.group(1).strip());
            }
        }
        return modules;
    }

    /** 只看 modules 直接包含的 module，避免把其他同名标签当成项目。 */
    private static void collectXmlModuleNodes(Document doc, List<String> modules) {
        NodeList nodes = doc.getElementsByTagName("module");
        for (int i = 0; i < nodes.getLength() && modules.size() < MAX_MODULES; i++) {
            Node node = nodes.item(i);
            if (!(node.getParentNode() instanceof Element parent) || !"modules".equals(parent.getTagName())) continue;
            String text = node.getTextContent();
            if (text == null || text.isBlank()) continue;
            modules.add(text.strip());
        }
    }

    /** 扫描陌生项目的 pom 时，不能让 XML 解析器额外读本地文件或访问网络。 */
    static Document parseXmlSafely(String content) throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(content)));
    }

    /** 根目录没有构建文件时只往下找一级，避免把整棵依赖目录都扫一遍。 */
    private static List<Path> listDirectChildProjects(Path root, Set<String> ignoredDirs, List<String> markerFiles) {
        List<Path> subProjects = new ArrayList<>();
        try (Stream<Path> children = Files.list(root)) {
            children.filter(Files::isDirectory)
                .filter(c -> !Files.isSymbolicLink(c) && !isIgnoredDir(c.getFileName(), ignoredDirs)).sorted()
                .filter(c -> !firstExistingFile(c, markerFiles).isEmpty()).limit(MAX_MODULES).forEach(subProjects::add);
        } catch (IOException | RuntimeException error) {
            log.warn("扫描一级子目录构建文件失败（{}）：{}", root, error.getMessage());
        }
        return subProjects;
    }

    static String firstExistingFile(Path root, List<String> names) {
        return names.stream().filter(name -> isRegularNonLink(root.resolve(name))).findFirst().orElse("");
    }

    static boolean isIgnoredDir(Path name, Set<String> ignoredDirs) {
        return name == null || name.toString().startsWith(".") || ignoredDirs.contains(name.toString());
    }

    static boolean isRegularNonLink(Path path) {
        return path != null && Files.isRegularFile(path) && !Files.isSymbolicLink(path);
    }

    /** 太大的配置文件直接跳过，检查大小后文件还可能继续增长，所以读取也要限量。 */
    static String readBoundedUtf8(Path file, int maxBytes) {
        try (InputStream input =
            Files.size(file) > maxBytes ? InputStream.nullInputStream() : Files.newInputStream(file)) {
            return new String(input.readNBytes(maxBytes), StandardCharsets.UTF_8);
        } catch (IOException error) {
            log.warn("读取探测文件失败（{}）：{}", file, error.getMessage());
            return "";
        }
    }
}
