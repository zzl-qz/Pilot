package com.pilot.core.tool.code;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.ImpactReport;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.file.FastSyntaxDiagnostics;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.verify.VerifyCoordinator;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 并行只读工具：分析修改某个符号或文件后的影响半径（定义位置、带行号调用点、关联测试与增量测试命令）
 */
@Slf4j
@ToolMeta(name = ToolNames.IMPACT_RADIUS, parallelSafe = true,
        description = "分析改动某个符号（symbol）或文件（path）后的影响半径：返回定义位置、带行号的直接引用调用点、关联测试文件与推荐增量测试命令。")
public class ImpactRadiusTool extends BoundTool.ParallelReadOnly<ImpactRadiusTool.Args> {

    public static final String NAME = ToolNames.IMPACT_RADIUS; // 工具注册名称
    private static final Duration REFRESH_COOLDOWN = Duration.ofSeconds(2); // 全仓索引刷新冷却窗口
    private static final int MAX_CALL_SITES_PER_FILE = 6; // 单文件最多展示的引用调用行号数
    private static final long MAX_CALL_SITE_FILE_BYTES = 512L * 1024; // 扫描调用点的单文件体积上限

    public record Args(
            @Param(required = false, desc = "要分析影响范围的符号名称（类、接口、函数或方法名）；与 path 二选一") String symbol,
            @Param(required = false, desc = "可选：工作区相对文件路径，按文件内所有定义符号聚合文件级影响半径") String path) {

        public Args(String symbol) {
            this(symbol, null);
        }
    }

    private final PathValidator pathValidator; // 工作区路径校验器
    private final CodeIndex codeIndex; // 本地代码符号与引用索引
    private final CodeGraph codeGraph; // 基于索引构建的调用影响图
    private final LspManager lspManager; // 可选 LSP 管理器（热启动时补充精确引用行号）

    public ImpactRadiusTool(PathValidator pathValidator) {
        this(pathValidator, new CodeIndex(Checks.isNotNull(pathValidator, "路径校验器不能为空").root()), null);
    }

    public ImpactRadiusTool(PathValidator pathValidator, CodeIndex codeIndex) {
        this(pathValidator, codeIndex, null);
    }

    public ImpactRadiusTool(PathValidator pathValidator, CodeIndex codeIndex, LspManager lspManager) {
        super(Args.class);
        this.pathValidator = Checks.isNotNull(pathValidator, "路径校验器不能为空");
        this.codeIndex = Checks.isNotNull(codeIndex, "代码索引不能为空");
        this.codeGraph = new CodeGraph(this.codeIndex);
        this.lspManager = lspManager;
    }

    @Override
    public String execute(Args args) {
        String rawSymbol = args == null || args.symbol() == null ? "" : args.symbol().strip();
        String rawPath = args == null || args.path() == null ? "" : args.path().strip();
        if (rawSymbol.isEmpty() && rawPath.isEmpty()) {
            return "ERROR: impact_radius 需要提供 symbol 或 path 参数";
        }
        try {
            if (!rawPath.isEmpty() && rawSymbol.isEmpty()) {
                return analyzeByPath(rawPath);
            }
            codeIndex.refreshWorkspace(REFRESH_COOLDOWN);
            ImpactReport report = codeGraph.analyzeImpactRadius(rawSymbol, this::isVisible);
            Set<String> targetNames = Set.of(rawSymbol);
            List<String> changedScope = report.definitions().stream().map(SymbolEntry::relativePath).distinct().toList();
            return formatReport(report, collectCallSites(report, targetNames), changedScope);
        } catch (IOException | RuntimeException failure) {
            String target = rawSymbol.isEmpty() ? rawPath : rawSymbol;
            log.warn("impact_radius 分析 {} 失败", target, failure);
            return "ERROR: impact_radius failed for \"" + target + "\": " + failure.getMessage();
        }
    }

    static boolean containsIdentifier(String line, String identifier) {
        if (Texts.isBlank(line) || Texts.isBlank(identifier)) {
            return false;
        }
        int len = identifier.length();
        int idx = line.indexOf(identifier);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !isIdentChar(line.charAt(idx - 1));
            int end = idx + len;
            boolean rightOk = end >= line.length() || !isIdentChar(line.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = line.indexOf(identifier, idx + 1);
        }
        return false;
    }

    private String analyzeByPath(String rawPath) throws IOException {
        Path resolved = pathValidator.resolve(rawPath);
        if (!Files.isRegularFile(resolved)) {
            return "ERROR: 文件不存在或不是普通文件: " + rawPath;
        }
        codeIndex.refreshFile(resolved);
        codeIndex.refreshWorkspace(REFRESH_COOLDOWN);
        String relPath = pathValidator.display(resolved).replace('\\', '/');
        ImpactReport report = codeGraph.analyzeFileImpactRadius(relPath, this::isVisible);
        Set<String> targetNames = new LinkedHashSet<>();
        for (SymbolEntry def : report.definitions()) {
            if (def.name().length() > 2) {
                targetNames.add(def.name());
            }
        }
        return formatReport(report, collectCallSites(report, targetNames), List.of(relPath));
    }

    private Map<String, Set<Integer>> collectCallSites(ImpactReport report, Set<String> targetNames) {
        Map<String, Set<Integer>> linesByFile = new LinkedHashMap<>();
        mergeWarmLspCallSites(report, linesByFile);
        for (String relPath : report.referencingFiles()) {
            Set<Integer> lines = linesByFile.computeIfAbsent(relPath, ignored -> new TreeSet<>());
            if (lines.isEmpty() && !targetNames.isEmpty()) {
                lines.addAll(findCodeLinesInFile(relPath, targetNames));
            }
        }
        return linesByFile;
    }

    private void mergeWarmLspCallSites(ImpactReport report, Map<String, Set<Integer>> linesByFile) {
        if (lspManager == null || report.definitions().isEmpty()) {
            return;
        }
        SymbolEntry primary = report.definitions().getFirst();
        Path defFile;
        try {
            defFile = pathValidator.resolve(primary.relativePath());
        } catch (RuntimeException e) {
            log.debug("跳过无法解析的定义路径 {}: {}", primary.relativePath(), e.getMessage());
            return;
        }
        LspClient client = lspManager.runningClientFor(defFile);
        if (client == null || !client.supportsCapability("referencesProvider")) {
            return;
        }
        String langId = LspManager.languageIdForExtension(FileNames.extension(defFile));
        if (langId.isEmpty()) {
            return;
        }
        int col = findSymbolColumnZeroBased(defFile, primary.startLine(), primary.name());
        try {
            JsonNode refs = client.references(defFile, langId, Math.max(0, primary.startLine() - 1), col, false);
            recordLspLocations(refs, linesByFile);
        } catch (IOException e) {
            log.debug("热 LSP references 查询失败，回退本地索引: {}", e.getMessage());
        }
    }

    private void recordLspLocations(JsonNode refs, Map<String, Set<Integer>> linesByFile) {
        if (refs == null || !refs.isArray()) return;
        for (JsonNode ref : refs) {
            recordLspLocation(ref, linesByFile);
        }
    }

    private void recordLspLocation(JsonNode ref, Map<String, Set<Integer>> linesByFile) {
        String uri = ref.path("uri").asText("");
        if (uri.isEmpty()) {
            return;
        }
        try {
            Path p = Path.of(URI.create(uri));
            if (!pathValidator.allows(p)) {
                return;
            }
            String rel = pathValidator.display(p).replace('\\', '/');
            int line = ref.path("range").path("start").path("line").asInt(-1) + 1;
            if (line > 0) {
                linesByFile.computeIfAbsent(rel, ignored -> new TreeSet<>()).add(line);
            }
        } catch (RuntimeException e) {
            log.debug("跳过非法 LSP URI {}: {}", uri, e.getMessage());
        }
    }

    private int findSymbolColumnZeroBased(Path file, int oneBasedLine, String symbolName) {
        try {
            List<String> lines = readDecodedLines(file);
            if (oneBasedLine >= 1 && oneBasedLine <= lines.size()) {
                return Math.max(0, lines.get(oneBasedLine - 1).indexOf(symbolName));
            }
        } catch (IOException e) {
            log.debug("读取符号定义行失败 {}: {}", file, e.getMessage());
        }
        return 0;
    }

    private Set<Integer> findCodeLinesInFile(String relativePath, Set<String> targetNames) {
        try {
            Path file = pathValidator.resolve(relativePath);
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_CALL_SITE_FILE_BYTES) return new TreeSet<>();
            List<String> lines = readDecodedLines(file);
            List<String> masked = CodeIndex.stripCommentsAndStrings(lines, FileNames.extension(file));
            return collectMatchedLineNumbers(masked, targetNames);
        } catch (IOException | RuntimeException e) {
            log.debug("扫描调用点行号失败 {}: {}", relativePath, e.getMessage());
            return new TreeSet<>();
        }
    }

    private static Set<Integer> collectMatchedLineNumbers(List<String> masked, Set<String> targetNames) {
        Set<Integer> matched = new TreeSet<>();
        for (int i = 0; i < masked.size() && matched.size() < MAX_CALL_SITES_PER_FILE; i++) {
            if (containsAnyIdentifier(masked.get(i), targetNames)) matched.add(i + 1);
        }
        return matched;
    }

    private static boolean containsAnyIdentifier(String codeLine, Set<String> targetNames) {
        for (String name : targetNames) {
            if (containsIdentifier(codeLine, name)) return true;
        }
        return false;
    }

    private String formatReport(ImpactReport report, Map<String, Set<Integer>> callSites, List<String> changedScope) {
        StringBuilder output = new StringBuilder();
        output.append("Impact radius for ").append(report.symbolName()).append('\n');
        appendDefinitions(output, report.definitions());
        appendReferencingSection(output, report.referencingFiles(), callSites);
        appendPathSection(output, "Affected test files", report.affectedTestFiles());
        List<String> recommended = VerifyCoordinator.recommendCommandsForTests(
                pathValidator.root(), changedScope, report.affectedTestFiles());
        if (!recommended.isEmpty()) {
            appendPathSection(output, "Recommended test commands", recommended);
        }
        return output.toString().stripTrailing();
    }

    private boolean isVisible(String relativePath) {
        Path candidate = pathValidator.root().resolve(relativePath).normalize();
        return pathValidator.allows(candidate);
    }

    private static boolean isIdentChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
    }

    private static List<String> readDecodedLines(Path file) throws IOException {
        String text = FastSyntaxDiagnostics.decodeText(Files.readAllBytes(file));
        return text.replace("\r\n", "\n").replace('\r', '\n').lines().toList();
    }

    private static void appendDefinitions(StringBuilder output, List<SymbolEntry> definitions) {
        output.append("Definitions (").append(definitions.size()).append("):\n");
        if (definitions.isEmpty()) {
            output.append("  (none)\n");
            return;
        }
        for (SymbolEntry entry : definitions) {
            output.append("  - ").append(entry.kind()).append(' ').append(entry.formatLocation()).append('\n');
        }
    }

    private static void appendReferencingSection(StringBuilder output, List<String> paths,
                                                 Map<String, Set<Integer>> callSites) {
        output.append("Referencing files (").append(paths.size()).append("):\n");
        if (paths.isEmpty()) {
            output.append("  (none)\n");
            return;
        }
        for (String path : paths) {
            output.append("  - ").append(path);
            appendCallSiteLines(output, callSites.get(path));
            output.append('\n');
        }
    }

    private static void appendCallSiteLines(StringBuilder output, Set<Integer> lines) {
        if (lines == null || lines.isEmpty()) return;
        List<String> formatted = new ArrayList<>(lines.size());
        for (Integer ln : lines) {
            formatted.add("L" + ln);
        }
        output.append(" (").append(String.join(", ", formatted)).append(')');
    }

    private static void appendPathSection(StringBuilder output, String heading, List<String> paths) {
        output.append(heading).append(" (").append(paths.size()).append("):\n");
        if (paths.isEmpty()) {
            output.append("  (none)\n");
            return;
        }
        for (String path : paths) {
            output.append("  - ").append(path).append('\n');
        }
    }
}
