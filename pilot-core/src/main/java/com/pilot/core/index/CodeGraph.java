package com.pilot.core.index;

import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 代码依赖与影响图：基于 {@link CodeIndex} 计算符号精准定义、生产调用方与受影响测试集合
 */
public class CodeGraph {

    private static final Predicate<String> ALLOW_ALL_PATHS = path -> true; // 默认放行所有路径的可见性谓词
    private static final Set<String> GENERIC_METHOD_NAMES = Set.of("run", "get", "set", "close", "start", "stop",
            "execute", "apply", "build", "init", "open", "read", "write", "tostring", "equals", "hashcode", "valueof",
            "main", "call", "update"); // 高频通用方法名，单独出现不能证明存在调用关系

    private static class ImpactCollector {
        final Set<String> productionCallers = new LinkedHashSet<>(); // 直接调用的生产源码文件
        final Set<String> affectedTests = new LinkedHashSet<>(); // 受影响的测试文件
    }

    private final CodeIndex codeIndex; // 底层增量代码索引

    /** 绑定底层增量索引，用于查询定义和引用关系 */
    public CodeGraph(CodeIndex codeIndex) {
        this.codeIndex = Checks.isNotNull(codeIndex, "代码索引不能为空");
    }

    /**
     * 按符号名定位最匹配的定义，优先命中指定路径与生产代码符号
     */
    public Optional<SymbolEntry> locateDefinition(String symbolName, String preferredPath) {
        return locateDefinition(symbolName, preferredPath, ALLOW_ALL_PATHS);
    }

    /**
     * 在路径可见性约束下按符号名定位最匹配的定义，先过滤越权路径再排序
     */
    public Optional<SymbolEntry> locateDefinition(String symbolName, String preferredPath,
            Predicate<String> isPathVisible) {
        List<SymbolEntry> definitions = locateDefinitions(symbolName, preferredPath, isPathVisible);
        return definitions.isEmpty() ? Optional.empty() : Optional.of(definitions.getFirst());
    }

    /**
     * 按优先级返回全部可见同名定义列表，便于同名多定义时展示候选清单
     */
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

    /** 规范化用户提示路径，统一斜杠并去掉开头的根斜杠 */
    private static String normalizeHintPath(String preferredPath) {
        String normalized = Copies.trimmed(preferredPath).replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    /**
     * 分析改动某个符号后的影响半径：返回定义位置、直接引用文件与一跳/两跳关联测试文件
     */
    public ImpactReport analyzeImpactRadius(String symbolName) {
        return analyzeImpactRadius(symbolName, ALLOW_ALL_PATHS);
    }

    /**
     * 在路径可见性约束下分析影响半径，不穿越不可见调用方也不泄漏隐藏路径
     */
    public ImpactReport analyzeImpactRadius(String symbolName, Predicate<String> isPathVisible) {
        String target = Checks.isNotBlank(symbolName, "符号名不能为空");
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

    /**
     * 按文件相对路径聚合文件内所有符号的影响半径（定义、生产调用方与关联测试文件）
     */
    public ImpactReport analyzeFileImpactRadius(String relativePath, Predicate<String> isPathVisible) {
        // 规范化输入路径，去掉 ./ 前缀，不可见文件直接跳过符号拉取
        String normalized = Checks.isNotBlank(relativePath, "文件路径不能为空").replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        Predicate<String> visibility = isPathVisible == null ? ALLOW_ALL_PATHS : isPathVisible;
        List<SymbolEntry> definitions =
                visibility.test(normalized) ? codeIndex.findSymbolsInFile(normalized) : List.of();

        // 逐个汇总文件内所有符号的直接调用方和测试，再把文件自身从调用方里剔除
        ImpactCollector collector = new ImpactCollector();
        for (SymbolEntry symbol : definitions) {
            classifyVisibleReferences(symbol.name(), List.of(symbol), visibility, collector);
        }
        collector.productionCallers.remove(normalized);

        // 补齐按命名约定匹配的同名测试，再沿生产调用方往外多追一跳关联测试
        addConventionMatchedTests(normalized, collector.affectedTests);
        collector.affectedTests.removeIf(path -> !visibility.test(path));
        collectTransitiveTests(collector.productionCallers, visibility, collector.affectedTests);
        return new ImpactReport(normalized, definitions, sortPaths(collector.productionCallers),
                sortPaths(collector.affectedTests));
    }

    /**
     * 根据已变更文件列表推导应当优先执行的定向测试文件清单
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

    /** 为单个变更文件找关联测试：本身就是测试直接加入，否则按符号引用 + 文件名约定双向匹配 */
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

    /** 把所有引用了目标符号的可见文件分流为生产调用方与受影响测试 */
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
            // 通用名必须与定义所属类型共现才算调用方，避免 get/set/run 把无关文件拉进来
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

    /** 沿着生产源码文件里的符号往外再追一跳，捞出间接覆盖它们的测试文件 */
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

    /** 收集直接引用了指定符号且可见的测试文件，低区分度方法名要求同文件也提到所属容器 */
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

    /** 极短名或 get/set/run 这类高频词区分度太低，单独出现不足以说明调用关系 */
    private static boolean isLowDiscrimination(String name) {
        String trimmed = name == null ? "" : name.strip();
        return trimmed.length() <= 2 || GENERIC_METHOD_NAMES.contains(trimmed.toLowerCase(Locale.ROOT));
    }

    /** 判断一组同名定义整体是否属于低区分度方法名 */
    private static boolean isLowDiscrimination(String symbolName, List<SymbolEntry> definitions) {
        // 目标符号全是类型定义或顶层函数时本身即为高区分度锚点，不做通用名过滤
        boolean anchored = !definitions.isEmpty() && definitions.stream().allMatch(entry -> isTypeSymbol(entry.kind())
                || (entry.kind() == SymbolKind.FUNCTION && entry.containerName().isEmpty()));
        if (anchored) {
            return false;
        }
        return isLowDiscrimination(symbolName);
    }

    /** 判断单个符号是否属于低区分度成员方法 */
    private static boolean isLowDiscrimination(SymbolEntry symbol) {
        if (symbol == null || isTypeSymbol(symbol.kind())) {
            return false;
        }
        if (symbol.kind() == SymbolKind.FUNCTION && symbol.containerName().isEmpty()) {
            return false;
        }
        return isLowDiscrimination(symbol.name());
    }

    /** 判断符号种类是否属于类型声明（类/接口/记录/枚举/类型别名） */
    private static boolean isTypeSymbol(SymbolKind kind) {
        return kind == SymbolKind.CLASS || kind == SymbolKind.INTERFACE || kind == SymbolKind.RECORD
                || kind == SymbolKind.ENUM || kind == SymbolKind.TYPE_ALIAS;
    }

    /** 检查候选文件是否同时引用了符号所属的容器类型，作为低区分度方法名的共现校验 */
    private boolean sharesContainer(SymbolEntry symbol, String candidatePath) {
        String container = symbol.containerName();
        if (container.isEmpty()) {
            return false;
        }
        return codeIndex.findSnapshot(candidatePath)
                .map(snapshot -> snapshot.referencedIdentifiers().contains(container)).orElse(false);
    }

    /** 检查候选文件是否引用了任意一个定义所属容器类型 */
    private boolean referencesAnyContainer(String candidatePath, Set<String> containers) {
        if (containers.isEmpty()) {
            return false;
        }
        return codeIndex.findSnapshot(candidatePath)
                .map(snapshot -> containers.stream().anyMatch(snapshot.referencedIdentifiers()::contains)).orElse(false);
    }

    /** 兜底按文件名约定捞测试（例如改了 Foo.java 就顺带匹配包含 foo 的测试路径） */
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

    /** 过滤掉对当前会话不可见路径上的符号定义 */
    private static List<SymbolEntry> filterVisibleDefinitions(List<SymbolEntry> definitions,
            Predicate<String> visibility) {
        return definitions.stream().filter(entry -> visibility.test(entry.relativePath())).toList();
    }

    /** 构造定义排序器：先比匹配分，再按路径和行号保持稳定顺序 */
    private static Comparator<SymbolEntry> buildDefinitionComparator(String preferredPath) {
        return Comparator.<SymbolEntry>comparingInt(entry -> rankDefinition(entry, preferredPath))
                .thenComparing(SymbolEntry::relativePath).thenComparingInt(SymbolEntry::startLine);
    }

    /** 给候选定义打分（分越低越靠前）：优先命中提示路径，其次生产代码优于测试代码 */
    private static int rankDefinition(SymbolEntry entry, String preferredPath) {
        int score = entry.isTestSymbol() ? 10 : 0;
        if (preferredPath.isEmpty()) {
            return score;
        }
        // 显式指定精确路径的优先级高于非测试文件默认偏好，确保查测试文件符号不被生产文件挤掉
        if (entry.relativePath().equals(preferredPath)) {
            return score - 100;
        }
        if (entry.relativePath().endsWith("/" + preferredPath)) {
            return score - 50;
        }
        return score;
    }

    /** 提取一组符号定义所涉及的去重文件路径集合 */
    private static Set<String> collectDefinitionFiles(List<SymbolEntry> definitions) {
        Set<String> files = new LinkedHashSet<>();
        for (SymbolEntry entry : definitions) {
            files.add(entry.relativePath());
        }
        return files;
    }

    /** 按字典序输出不可变路径列表 */
    private static List<String> sortPaths(Set<String> paths) {
        return paths.stream().sorted().toList();
    }

    /**
     * 按跨语言通用约定判断路径是否属于测试文件
     */
    public static boolean isTestPath(String relativePath) {
        if (Texts.isBlank(relativePath)) {
            return false;
        }

        // 统一斜杠并转小写，覆盖 Java/Kotlin/JS/TS/Go/Rust/Python 常见测试目录与后缀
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

        // 兜底识别 scripts/ 下的 check-*.js / verify-*.js 定向校验脚本
        return isTargetedCheckScriptPath(lower);
    }

    /** 判断路径是否为 scripts/ 目录下的 check-* 或 verify-* 校验脚本 */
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
