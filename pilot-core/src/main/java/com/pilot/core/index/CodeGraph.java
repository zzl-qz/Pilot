// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.index;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 代码依赖与影响图：基于 {@link CodeIndex} 计算符号精准定义、调用方与受影响测试集合。
 */
public final class CodeGraph {
    private static final Predicate<String> ALLOW_ALL_PATHS = path -> true;

    private static final class ImpactCollector {
        final Set<String> productionCallers = new LinkedHashSet<>();
        final Set<String> affectedTests = new LinkedHashSet<>();
    }

    private final CodeIndex codeIndex;

    /**
     * 基于已有代码索引构造代码依赖图。
     *
     * <p>示例：{@code CodeGraph graph = new CodeGraph(index);}
     */
    public CodeGraph(CodeIndex codeIndex) {
        this.codeIndex = Checks.isNotNull(codeIndex,
            () -> new IllegalArgumentException("CodeIndex null is invalid: expected non-null CodeIndex"));
    }

    /**
     * 按符号名定位最匹配的定义，优先命中指定路径与生产代码符号。
     *
     * <p>示例：{@code Optional<SymbolEntry> target = graph.locateDefinition("CodeGraph", "src/CodeGraph.java");}
     */
    public Optional<SymbolEntry> locateDefinition(String symbolName, String preferredPath) {
        return locateDefinition(symbolName, preferredPath, ALLOW_ALL_PATHS);
    }

    /**
     * 在给定路径可见性约束下按符号名定位最匹配的定义，先过滤越权路径再排序。
     *
     * <p>示例：{@code Optional<SymbolEntry> target = graph.locateDefinition("CodeGraph", null, path -> true);}
     */
    public Optional<SymbolEntry> locateDefinition(String symbolName, String preferredPath,
        Predicate<String> isPathVisible) {
        Predicate<String> visibility = isPathVisible == null ? ALLOW_ALL_PATHS : isPathVisible;
        List<SymbolEntry> definitions = new ArrayList<>();
        for (SymbolEntry entry : codeIndex.findDefinitions(symbolName)) {
            if (visibility.test(entry.relativePath())) {
                definitions.add(entry);
            }
        }
        if (definitions.isEmpty()) {
            return Optional.empty();
        }
        String normalizedHint = normalizeHintPath(preferredPath);
        definitions.sort(buildDefinitionComparator(normalizedHint));
        return Optional.of(definitions.getFirst());
    }

    private static String normalizeHintPath(String preferredPath) {
        String normalized = Copies.trimmed(preferredPath).replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    /**
     * 分析改动某个符号后的影响半径：返回定义位置、直接引用文件以及一跳/两跳关联测试文件。
     *
     * <p>示例：{@code ImpactReport report = graph.analyzeImpactRadius("calculatePrice");}
     */
    public ImpactReport analyzeImpactRadius(String symbolName) {
        return analyzeImpactRadius(symbolName, ALLOW_ALL_PATHS);
    }

    /**
     * 在路径可见性约束下分析影响半径，不穿越不可见调用方也不泄漏隐藏路径。
     *
     * <p>示例：{@code ImpactReport report = graph.analyzeImpactRadius("calculatePrice", path -> true);}
     */
    public ImpactReport analyzeImpactRadius(String symbolName, Predicate<String> isPathVisible) {
        String target = Checks.isNotBlank(symbolName, () -> new IllegalArgumentException(
            "Symbol name \"" + symbolName + "\" is invalid: expected non-blank symbol"));
        Predicate<String> visibility = isPathVisible == null ? ALLOW_ALL_PATHS : isPathVisible;
        List<SymbolEntry> definitions = filterVisibleDefinitions(codeIndex.findDefinitions(target), visibility);
        Set<String> definitionFiles = collectDefinitionFiles(definitions);
        ImpactCollector collector = new ImpactCollector();
        classifyVisibleReferences(target, definitionFiles, visibility, collector);
        collectTransitiveTests(definitionFiles, visibility, collector.affectedTests);
        collectTransitiveTests(collector.productionCallers, visibility, collector.affectedTests);
        return new ImpactReport(target, definitions, sortPaths(collector.productionCallers),
            sortPaths(collector.affectedTests));
    }

    /**
     * 根据已变更文件列表推导应当优先执行的定向测试文件清单。
     *
     * <p>示例：{@code List<String> tests = graph.findRelatedTestFiles(List.of("src/OrderService.java"));}
     */
    public List<String> findRelatedTestFiles(List<String> changedRelativePaths) {
        if (changedRelativePaths == null || changedRelativePaths.isEmpty()) {
            return List.of();
        }
        Set<String> relatedTests = new LinkedHashSet<>();
        for (String rawPath : changedRelativePaths) {
            collectTestsForChangedPath(rawPath, relatedTests);
        }
        return sortPaths(relatedTests);
    }

    private void collectTestsForChangedPath(String rawPath, Set<String> relatedTests) {
        if (Texts.isBlank(rawPath)) {
            return;
        }
        String normalized = rawPath.strip().replace('\\', '/');
        if (isTestPath(normalized)) {
            relatedTests.add(normalized);
            return;
        }
        for (SymbolEntry symbol : codeIndex.findSymbolsInFile(normalized)) {
            addReferencingTestFiles(symbol.name(), ALLOW_ALL_PATHS, relatedTests);
        }
        addConventionMatchedTests(normalized, relatedTests);
    }

    private void classifyVisibleReferences(String symbolName, Set<String> definitionFiles, Predicate<String> visibility,
        ImpactCollector collector) {
        for (String filePath : codeIndex.findFilesReferencing(symbolName)) {
            if (!visibility.test(filePath)) {
                continue;
            }
            if (isTestPath(filePath)) {
                collector.affectedTests.add(filePath);
            } else if (!definitionFiles.contains(filePath)) {
                collector.productionCallers.add(filePath);
            }
        }
    }

    private void collectTransitiveTests(Set<String> sourceFiles, Predicate<String> visibility,
        Set<String> affectedTests) {
        for (String sourceFile : sourceFiles) {
            if (!visibility.test(sourceFile)) {
                continue;
            }
            for (SymbolEntry symbol : codeIndex.findSymbolsInFile(sourceFile)) {
                addReferencingTestFiles(symbol.name(), visibility, affectedTests);
            }
        }
    }

    private void addReferencingTestFiles(String symbolName, Predicate<String> visibility, Set<String> affectedTests) {
        for (String referencingFile : codeIndex.findFilesReferencing(symbolName)) {
            if (isTestPath(referencingFile) && visibility.test(referencingFile)) {
                affectedTests.add(referencingFile);
            }
        }
    }

    private void addConventionMatchedTests(String sourcePath, Set<String> relatedTests) {
        String baseName = FileNames.stem(sourcePath);
        if (baseName.isEmpty()) {
            return;
        }
        String lowerBase = baseName.toLowerCase(Locale.ROOT);
        for (String candidate : codeIndex.listIndexedPaths()) {
            String lowerCandidate = candidate.toLowerCase(Locale.ROOT);
            if (isTestPath(candidate) && lowerCandidate.contains(lowerBase)) {
                relatedTests.add(candidate);
            }
        }
    }

    private static List<SymbolEntry> filterVisibleDefinitions(List<SymbolEntry> definitions,
        Predicate<String> visibility) {
        return definitions.stream().filter(entry -> visibility.test(entry.relativePath())).toList();
    }

    private static Comparator<SymbolEntry> buildDefinitionComparator(String preferredPath) {
        return Comparator.<SymbolEntry>comparingInt(entry -> rankDefinition(entry, preferredPath))
            .thenComparing(SymbolEntry::relativePath).thenComparingInt(SymbolEntry::startLine);
    }

    private static int rankDefinition(SymbolEntry entry, String preferredPath) {
        int score = entry.isTestSymbol() ? 10 : 0;
        if (preferredPath.isEmpty()) {
            return score;
        }
        if (entry.relativePath().equals(preferredPath)) {
            // 显式指定精确路径的优先级高于“非测试文件”默认偏好，确保查测试文件符号不被生产文件挤掉。
            return score - 100;
        }
        if (entry.relativePath().endsWith("/" + preferredPath)) {
            return score - 50;
        }
        return score;
    }

    private static Set<String> collectDefinitionFiles(List<SymbolEntry> definitions) {
        Set<String> files = new LinkedHashSet<>();
        for (SymbolEntry entry : definitions) {
            files.add(entry.relativePath());
        }
        return files;
    }

    private static List<String> sortPaths(Set<String> paths) {
        return paths.stream().sorted().toList();
    }

    /**
     * 按跨语言通用约定判断路径是否属于测试文件。
     *
     * <p>示例：{@code boolean isTest = CodeGraph.isTestPath("src/test/java/OrderTest.java");}
     */
    public static boolean isTestPath(String relativePath) {
        if (Texts.isBlank(relativePath)) {
            return false;
        }
        String lower = relativePath.replace('\\', '/').toLowerCase(Locale.ROOT);
        return lower.contains("/test/") || lower.contains("/tests/") || lower.contains("/__tests__/")
            || lower.endsWith("test.java") || lower.endsWith("tests.java") || lower.endsWith(".test.ts")
            || lower.endsWith(".test.tsx") || lower.endsWith(".test.js") || lower.endsWith(".test.mjs")
            || lower.endsWith(".spec.ts") || lower.endsWith(".spec.js") || lower.contains("/test_")
            || lower.startsWith("test_");
    }
}
