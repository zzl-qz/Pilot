package com.pilot.core.tool.code;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * 暖 LSP 跨文件引用与诊断 Delta 桥接器：在严格剩余预算内拉取引用文件与新增诊断，超时立即优雅跳过
 */
@Slf4j
class InlineLspImpactBridge {

    private static final long MIN_LSP_SLICE_MILLIS = 20L; // 允许发起单次低预算 LSP 查询的最短剩余时间片
    private static final int MAX_IMPACT_LINES = 5; // 单次语义影响报告最多展示的条数
    private static final int MAX_REF_DIAG_FILES = 3; // 单次跨文件诊断最多检查的关联文件数

    private final PathValidator paths; // 工作区路径与可见性校验器
    private final LspManager lspManager; // 工作区 LSP 管理器（可空）
    private final InlineCodeDiagnostics.SharedState state; // 跨 run 复用的错误基线共享状态

    InlineLspImpactBridge(PathValidator paths, LspManager lspManager, InlineCodeDiagnostics.SharedState state) {
        this.paths = paths;
        this.lspManager = lspManager;
        this.state = state;
    }

    /** 写前把受影响引用文件的现有 LSP 缓存错误记成基线，方便写后只报净新增诊断 */
    void cacheWarmBaseline(String relativePath,
        Map<String, List<InlineCodeDiagnostics.BlockingError>> refErrorBaselines) {
        Path refFile = resolveAllowedFile(relativePath);
        if (refFile == null || lspManager == null) {
            return;
        }
        LspClient client = lspManager.runningClientFor(refFile);
        List<JsonNode> cached = client == null ? null : client.cachedDiagnostics(refFile);
        if (cached == null) return;
        String refKey = InlineCodeDiagnostics.canonicalFileKey(refFile);
        List<InlineCodeDiagnostics.BlockingError> errors = extractLspErrors(paths.display(refFile), cached);
        refErrorBaselines.putIfAbsent(refKey, errors);
        state.putBaseline(refKey, errors);
    }

    /** 在剩余预算内通过暖 LSP 查找符号被哪些其他文件引用 */
    Set<String> findReferences(InlineCodeDiagnostics.TargetFile target, SymbolEntry symbol, long deadlineNanos) {
        long remaining = remainingMillis(deadlineNanos);
        if (lspManager == null || symbol == null || remaining < MIN_LSP_SLICE_MILLIS) {
            return Set.of();
        }
        LspClient client = lspManager.runningClientFor(target.path());
        if (client == null || !client.supportsCapability("referencesProvider")) {
            return Set.of();
        }
        return requestReferences(client, target, symbol, remaining);
    }

    /** 逐个检查受影响引用文件的暖 LSP 新增诊断，受文件数、总条数和剩余时间三重截断 */
    void appendCrossFileDiagnostics(Set<Path> candidateFiles, InlineSemanticImpact.BaselineData baseline,
        List<String> lines, long deadlineNanos) {
        if (lspManager == null || candidateFiles.isEmpty()) {
            return;
        }

        // 每次发起请求前都重算剩余预算，一旦触及上限或线程被中断立刻收手
        int checked = 0;
        for (Path refFile : candidateFiles) {
            long remaining = remainingMillis(deadlineNanos);
            if (checked >= MAX_REF_DIAG_FILES || lines.size() >= MAX_IMPACT_LINES || remaining < MIN_LSP_SLICE_MILLIS
                || Thread.currentThread().isInterrupted()) {
                return;
            }
            LspClient client = lspManager.runningClientFor(refFile);
            if (client != null) {
                checked++;
                appendSingleFileDelta(client, refFile, baseline, lines);
            }
        }
    }

    /** 解析并核验相对路径是否在工作区允许范围内且为普通文件 */
    Path resolveAllowedFile(String relativePath) {
        try {
            Path resolved = paths.resolve(relativePath);
            return Files.isRegularFile(resolved) && paths.allows(resolved) ? resolved : null;
        } catch (RuntimeException invalidPath) {
            log.debug("跳过不可解析引用路径 ({}): {}", relativePath, invalidPath.getMessage());
            return null;
        }
    }

    /** 从 LSP 诊断节点数组里只筛 severity=1（ERROR）的阻塞级错误并转为 1-based 行列 */
    static List<InlineCodeDiagnostics.BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }

        // 跳过 warning/info/hint（severity != 1），把多行报错正文压成单行方便拼接展示
        List<InlineCodeDiagnostics.BlockingError> errors = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node.path("severity").asInt(1) != 1) {
                continue;
            }
            int line = node.path("range").path("start").path("line").asInt(0) + 1;
            int column = node.path("range").path("start").path("character").asInt(0) + 1;
            String message = node.path("message").asText("").replace('\n', ' ').strip();
            if (!message.isEmpty()) {
                errors.add(new InlineCodeDiagnostics.BlockingError(displayPath, line, column, message));
            }
        }
        return errors.isEmpty() ? List.of() : List.copyOf(errors);
    }

    /** 生成跨平台稳定的规范化路径键：解析最近存在父目录的真实路径，Windows 统一转小写 */
    static String canonicalPathKey(Path path, boolean isWindows) {
        Path normalized = path.toAbsolutePath().normalize();
        Path existing = normalized;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        Path resolved = resolveCanonicalPath(normalized, existing);
        String text = resolved.toString().replace('\\', '/');
        return isWindows ? text.toLowerCase(Locale.ROOT) : text;
    }

    private static Path resolveCanonicalPath(Path normalized, Path existing) {
        if (existing == null) return normalized;
        try {
            return existing.toRealPath().resolve(existing.relativize(normalized)).normalize();
        } catch (IOException failure) {
            log.debug("规范化路径回退 ({}): {}", normalized, failure.getMessage());
            return normalized;
        }
    }

    /** 把某个变更符号的受影响文件拆成“调用方”和“关联测试”拼成一行紧凑摘要 */
    static String formatSymbolImpactLine(InlineSymbolDelta.SymbolChange delta, Set<String> refPaths) {
        List<String> callers = refPaths.stream().filter(path -> !CodeGraph.isTestPath(path)).toList();
        List<String> tests = refPaths.stream().filter(CodeGraph::isTestPath).toList();
        StringBuilder summary = new StringBuilder("符号 ").append(delta.symbolName()).append("（")
            .append(delta.changeKind()).append("）受影响引用: ");
        if (!callers.isEmpty()) {
            summary.append(joinBounded(callers, 3));
        }
        if (!tests.isEmpty()) {
            summary.append(callers.isEmpty() ? "" : "；").append("关联测试: ").append(joinBounded(tests, 2));
        }
        return summary.toString();
    }

    /** 拼装最终语义影响小节，最多展示 MAX_IMPACT_LINES 条并把每条裁成单行 */
    static String formatReport(List<String> lines) {
        int limit = Math.min(lines.size(), MAX_IMPACT_LINES);
        StringBuilder output = new StringBuilder("[语义影响] 本次编辑新增受影响引用/诊断（").append(limit).append(" 条）：");
        for (int i = 0; i < limit; i++) {
            output.append("\n- ").append(Texts.oneLine(lines.get(i), 160));
        }
        return output.toString();
    }

    /** 拉取单个引用文件的写后诊断并与写前基线做差集，没有写前基线时只刷新缓存不上报存量错 */
    private void appendSingleFileDelta(LspClient client, Path refFile, InlineSemanticImpact.BaselineData baseline,
        List<String> lines) {
        // 先找写前快照或共享状态里的旧基线，再在短超时内拉取当前诊断并回写缓存
        String refKey = InlineCodeDiagnostics.canonicalFileKey(refFile);
        List<InlineCodeDiagnostics.BlockingError> fromSnapshot = baseline.refErrorsByFileKey().get(refKey);
        List<InlineCodeDiagnostics.BlockingError> before = fromSnapshot != null ? fromSnapshot : state.baseline(refKey);
        List<InlineCodeDiagnostics.BlockingError> after = queryRefErrors(client, refFile, MIN_LSP_SLICE_MILLIS * 2);
        if (after == null) {
            return;
        }
        state.putBaseline(refKey, after);

        // 缺少写前基线时绝不盲目上报，防止把关联文件原本就有的编译错当成这次改坏的
        if (before == null) {
            return;
        }
        for (InlineCodeDiagnostics.BlockingError added : InlineCodeDiagnostics.computeDelta(before, after)) {
            if (lines.size() >= MAX_IMPACT_LINES) {
                return;
            }
            lines.add("关联诊断新增 " + added.format());
        }
    }

    /** 优先向 LSP 拉一次最新诊断，超时或无响应时退回读取 LSP 缓存诊断 */
    private List<InlineCodeDiagnostics.BlockingError> queryRefErrors(LspClient client, Path refFile,
        long timeoutMillis) {
        String displayPath = paths.display(refFile);
        String languageId = LspManager.languageIdForExtension(FileNames.extension(refFile));
        List<InlineCodeDiagnostics.BlockingError> fresh =
            requestFreshRefErrors(client, refFile, displayPath, languageId, timeoutMillis);
        if (fresh != null) return fresh;
        List<JsonNode> cached = client.cachedDiagnostics(refFile);
        return cached == null ? null : extractLspErrors(displayPath, cached);
    }

    /** 以短超时主动调用 LSP 拉取单文件最新诊断，失败静默返回 null 以便回退缓存 */
    private List<InlineCodeDiagnostics.BlockingError> requestFreshRefErrors(LspClient client, Path refFile,
        String displayPath, String languageId, long timeoutMillis) {
        if (languageId.isEmpty()) return null;
        try {
            return client.diagnostics(refFile, languageId, Duration.ofMillis(timeoutMillis))
                .map(items -> extractLspErrors(displayPath, items))
                .orElse(null);
        } catch (IOException | RuntimeException failure) {
            log.debug("跨文件 LSP 诊断超时或失败 ({}): {}", displayPath, failure.getMessage());
            return null;
        }
    }

    /** 向 LSP 发送低预算 textDocument/references 请求，排除声明本身只取外部调用文件 */
    private Set<String> requestReferences(LspClient client, InlineCodeDiagnostics.TargetFile target, SymbolEntry symbol,
        long timeoutMillis) {
        // 拼好 0-based 行列坐标和请求参数（includeDeclaration=false 只看调用方）
        int lineIndex = Math.max(0, symbol.startLine() - 1);
        int columnIndex = findSymbolColumnZeroBased(target.path(), symbol.startLine(), symbol.name());
        Map<String, Object> params = Map.of(
            "textDocument", Map.of("uri", target.path().toAbsolutePath().normalize().toUri().toString()),
            "position", Map.of("line", lineIndex, "character", columnIndex),
            "context", Map.of("includeDeclaration", false));

        // 发起超时受控的 RPC 请求，超时或协议异常时直接跳过不拖慢写盘
        try {
            JsonNode refsNode = client.request("textDocument/references", params, Duration.ofMillis(timeoutMillis));
            return extractRefPaths(refsNode, target.displayPath().replace('\\', '/'));
        } catch (IOException | RuntimeException failure) {
            log.debug("低预算 LSP 引用查询跳过 ({}): {}", symbol.name(), failure.getMessage());
            return Set.of();
        }
    }

    /** 从 LSP references 返回数组里提取去重后的跨文件相对路径 */
    private Set<String> extractRefPaths(JsonNode refsNode, String editedPath) {
        if (refsNode == null || !refsNode.isArray()) {
            return Set.of();
        }
        Set<String> refPaths = new LinkedHashSet<>();
        for (JsonNode refNode : refsNode) {
            resolveRefPath(refNode.path("uri").asText(""), editedPath).ifPresent(refPaths::add);
        }
        return refPaths;
    }

    /** 把引用 URI 转成工作区相对路径，过滤掉越权路径和刚被编辑的文件自身 */
    private Optional<String> resolveRefPath(String uriText, String editedPath) {
        if (uriText.isBlank()) {
            return Optional.empty();
        }

        // 只保留工作区允许访问且不等于当前编辑文件的路径，非 file:// URI 直接忽略
        try {
            Path refPath = Path.of(URI.create(uriText)).toAbsolutePath().normalize();
            if (!paths.allows(refPath)) {
                return Optional.empty();
            }
            String relative = paths.display(refPath).replace('\\', '/');
            return relative.equals(editedPath) ? Optional.empty() : Optional.of(relative);
        } catch (IllegalArgumentException invalidUri) {
            log.debug("跳过非本地 LSP 引用 URI ({}): {}", uriText, invalidUri.getMessage());
            return Optional.empty();
        }
    }

    /** 找符号名在定义行中的 0-based 列偏移，找不到时回退到第 0 列 */
    private static int findSymbolColumnZeroBased(Path file, int oneBasedLine, String symbolName) {
        try {
            List<String> lines = Files.readAllLines(file);
            if (oneBasedLine >= 1 && oneBasedLine <= lines.size()) {
                return Math.max(0, lines.get(oneBasedLine - 1).indexOf(symbolName));
            }
        } catch (IOException readFailure) {
            log.debug("读取符号列偏移失败 ({}): {}", file, readFailure.getMessage());
        }
        return 0;
    }

    private static String joinBounded(List<String> items, int maxShown) {
        int shown = Math.min(items.size(), maxShown);
        String joined = String.join(", ", items.subList(0, shown));
        return items.size() > shown ? joined + " 等 " + items.size() + " 处" : joined;
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }
}
