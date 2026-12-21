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
    /**
     * 高频通用方法名：几乎每个类型都可能有，单独出现不能证明存在调用关系，
     * 否则改一个 {@code run()} 就会把全仓无关测试都算成受影响测试。
     */
    private static final Set<String> GENERIC_METHOD_NAMES =
        Set.of("run", "get", "set", "close", "start", "stop", "execute", "apply", "build", "init", "open", "read",
            "write", "tostring", "equals", "hashcode", "valueof", "main", "call", "update");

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
        List<SymbolEntry> definitions = locateDefinitions(symbolName, preferredPath, isPathVisible);
        return definitions.isEmpty() ? Optional.empty() : Optional.of(definitions.getFirst());
    }

    /** 按优先级返回全部可见同名定义列表（便于同名多定义时展示候选清单）。 */
    public List<SymbolEntry> locateDefinitions(String symbolName, String preferredPath,
        Predicate<String> isPathVisible) {
        Predicate<String> visibility = isPathVisible == null ? ALLOW_ALL_PATHS : isPathVisible;
        List<SymbolEntry> definitions = new ArrayList<>();
        for (SymbolEntry entry : codeIndex.findDefinitions(symbolName)) {
            if (visibility.test(entry.relativePath())) {
                definitions.add(entry);
            }
        }
        if (definitions.isEmpty()) {
            return List.of();
        }
        definitions.sort(buildDefinitionComparator(normalizeHintPath(preferredPath)));
        return List.copyOf(definitions);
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
        classifyVisibleReferences(target, definitions, visibility, collector);
        collectTransitiveTests(definitionFiles, visibility, collector.affectedTests);
        collectTransitiveTests(collector.productionCallers, visibility, collector.affectedTests);
        return new ImpactReport(target, definitions, sortPaths(collector.productionCallers),
            sortPaths(collector.affectedTests));
    }

    /** 按文件相对路径聚合文件内所有符号的影响半径（定义、生产调用方与关联测试文件）。 */
    public ImpactReport analyzeFileImpactRadius(String relativePath, Predicate<String> isPathVisible) {
        String normalized = Checks
            .isNotBlank(relativePath,
                () -> new IllegalArgumentException(
                    "File path \"" + relativePath + "\" is invalid: expected non-blank relative path"))
            .replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        Predicate<String> visibility = isPathVisible == null ? ALLOW_ALL_PATHS : isPathVisible;
        List<SymbolEntry> definitions =
            visibility.test(normalized) ? codeIndex.findSymbolsInFile(normalized) : List.of();
        ImpactCollector collector = new ImpactCollector();
        for (SymbolEntry symbol : definitions) {
            classifyVisibleReferences(symbol.name(), List.of(symbol), visibility, collector);
        }
        collector.productionCallers.remove(normalized);
        addConventionMatchedTests(normalized, collector.affectedTests);
        collector.affectedTests.removeIf(path -> !visibility.test(path));
        collectTransitiveTests(collector.productionCallers, visibility, collector.affectedTests);
        return new ImpactReport(normalized, definitions, sortPaths(collector.productionCallers),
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
            addReferencingTestFiles(symbol, ALLOW_ALL_PATHS, relatedTests);
        }
        addConventionMatchedTests(normalized, relatedTests);
    }

    private void classifyVisibleReferences(String symbolName, List<SymbolEntry> definitions,
        Predicate<String> visibility, ImpactCollector collector) {
        Set<String> definitionFiles = collectDefinitionFiles(definitions);
        Set<String> containers = new LinkedHashSet<>();
        for (SymbolEntry entry : definitions) {
            if (!entry.containerName().isEmpty()) {
                containers.add(entry.containerName());
            }
        }
        boolean lowDiscrimination = isLowDiscrimination(symbolName, definitions);
        for (String filePath : codeIndex.findFilesReferencing(symbolName)) {
            if (!visibility.test(filePath)) {
                continue;
            }
            // 通用名必须与定义所属类型共现才算调用方，避免 get/set/run 把全仓文件都拉进来
            if (lowDiscrimination && !referencesAnyContainer(filePath, containers)) {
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
                addReferencingTestFiles(symbol, visibility, affectedTests);
            }
        }
    }

    private void addReferencingTestFiles(SymbolEntry symbol, Predicate<String> visibility, Set<String> affectedTests) {
        for (String referencingFile : codeIndex.findFilesReferencing(symbol.name())) {
            if (!isTestPath(referencingFile) || !visibility.test(referencingFile)) {
                continue;
            }
            if (isLowDiscrimination(symbol) && !sharesContainer(symbol, referencingFile)) {
                continue;
            }
            affectedTests.add(referencingFile);
        }
    }

    /** 通用短名或高频方法名：没有类型归属就只是字面撞名，不能当作依赖证据。 */
    private static boolean isLowDiscrimination(String name) {
        String trimmed = name == null ? "" : name.strip();
        return trimmed.length() <= 2 || GENERIC_METHOD_NAMES.contains(trimmed.toLowerCase(Locale.ROOT));
    }

    /** 目标符号全是类型定义或顶层函数时不做通用名过滤：它们本身就是高区分度锚点。 */
    private static boolean isLowDiscrimination(String symbolName, List<SymbolEntry> definitions) {
        boolean anchored = !definitions.isEmpty() && definitions.stream().allMatch(entry -> isTypeSymbol(entry.kind())
            || (entry.kind() == SymbolKind.FUNCTION && entry.containerName().isEmpty()));
        if (anchored) {
            return false;
        }
        return isLowDiscrimination(symbolName);
    }

    /**
     * 符号级判断：类型符号与无宿主容器的顶层函数本身可区分，
     * 不能因为名字恰好是 {@code run}/{@code get}/{@code build} 就被整体丢掉。
     */
    private static boolean isLowDiscrimination(SymbolEntry symbol) {
        if (symbol == null || isTypeSymbol(symbol.kind())) {
            return false;
        }
        if (symbol.kind() == SymbolKind.FUNCTION && symbol.containerName().isEmpty()) {
            return false;
        }
        return isLowDiscrimination(symbol.name());
    }

    private static boolean isTypeSymbol(SymbolKind kind) {
        return kind == SymbolKind.CLASS || kind == SymbolKind.INTERFACE || kind == SymbolKind.RECORD
            || kind == SymbolKind.ENUM || kind == SymbolKind.TYPE_ALIAS;
    }

    /** 测试文件是否同时出现了符号所属的类型名（如 {@code OrderService} 与 {@code run} 共现）。 */
    private boolean sharesContainer(SymbolEntry symbol, String candidatePath) {
        String container = symbol.containerName();
        if (container.isEmpty()) {
            return false;
        }
        return codeIndex.findSnapshot(candidatePath)
            .map(snapshot -> snapshot.referencedIdentifiers().contains(container)).orElse(false);
    }

    private boolean referencesAnyContainer(String candidatePath, Set<String> containers) {
        if (containers.isEmpty()) {
            return false;
        }
        return codeIndex.findSnapshot(candidatePath)
            .map(snapshot -> containers.stream().anyMatch(snapshot.referencedIdentifiers()::contains)).orElse(false);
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
        if (lower.contains("/test/") || lower.contains("/tests/") || lower.contains("/__tests__/")
            || lower.endsWith("test.java") || lower.endsWith("tests.java") || lower.endsWith("it.java")
            || lower.endsWith("test.kt") || lower.endsWith("tests.kt") || lower.endsWith("it.kt")
            || lower.endsWith("spec.groovy") || lower.endsWith(".test.ts") || lower.endsWith(".test.tsx")
            || lower.endsWith(".test.js") || lower.endsWith(".test.jsx") || lower.endsWith(".test.mjs")
            || lower.endsWith(".test.cjs") || lower.endsWith(".spec.ts") || lower.endsWith(".spec.tsx")
            || lower.endsWith(".spec.js") || lower.endsWith(".spec.jsx") || lower.endsWith(".spec.mjs")
            || lower.endsWith(".spec.cjs") || lower.endsWith("_test.go") || lower.endsWith("_test.rs")
            || lower.endsWith("_test.py") || lower.contains("/test_") || lower.startsWith("test_")) {
            return true;
        }
        return isTargetedCheckScriptPath(lower);
    }

    private static boolean isTargetedCheckScriptPath(String lowerSlashPath) {
        int slash = lowerSlashPath.lastIndexOf('/');
        if (slash < 0) {
            return false;
        }
        String dir = lowerSlashPath.substring(0, slash);
        if (!dir.equals("scripts") && !dir.endsWith("/scripts")) {
            return false;
        }
        String file = lowerSlashPath.substring(slash + 1);
        boolean jsExt = file.endsWith(".cjs") || file.endsWith(".mjs") || file.endsWith(".js");
        return jsExt && (file.startsWith("check-") || file.startsWith("verify-"));
    }
}
