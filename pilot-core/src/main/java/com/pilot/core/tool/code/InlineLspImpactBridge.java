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

    void appendCrossFileDiagnostics(Set<Path> candidateFiles, InlineSemanticImpact.BaselineData baseline,
        List<String> lines, long deadlineNanos) {
        if (lspManager == null || candidateFiles.isEmpty()) {
            return;
        }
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

    Path resolveAllowedFile(String relativePath) {
        try {
            Path resolved = paths.resolve(relativePath);
            return Files.isRegularFile(resolved) && paths.allows(resolved) ? resolved : null;
        } catch (RuntimeException invalidPath) {
            log.debug("跳过不可解析引用路径 ({}): {}", relativePath, invalidPath.getMessage());
            return null;
        }
    }

    static List<InlineCodeDiagnostics.BlockingError> extractLspErrors(String displayPath, List<JsonNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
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

    static String formatReport(List<String> lines) {
        int limit = Math.min(lines.size(), MAX_IMPACT_LINES);
        StringBuilder output = new StringBuilder("[语义影响] 本次编辑新增受影响引用/诊断（").append(limit).append(" 条）：");
        for (int i = 0; i < limit; i++) {
            output.append("\n- ").append(Texts.oneLine(lines.get(i), 160));
        }
        return output.toString();
    }

    private void appendSingleFileDelta(LspClient client, Path refFile, InlineSemanticImpact.BaselineData baseline,
        List<String> lines) {
        String refKey = InlineCodeDiagnostics.canonicalFileKey(refFile);
        List<InlineCodeDiagnostics.BlockingError> fromSnapshot = baseline.refErrorsByFileKey().get(refKey);
        List<InlineCodeDiagnostics.BlockingError> before = fromSnapshot != null ? fromSnapshot : state.baseline(refKey);
        List<InlineCodeDiagnostics.BlockingError> after = queryRefErrors(client, refFile, MIN_LSP_SLICE_MILLIS * 2);
        if (after == null) {
            return;
        }
        state.putBaseline(refKey, after);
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

    private Set<String> requestReferences(LspClient client, InlineCodeDiagnostics.TargetFile target, SymbolEntry symbol,
        long timeoutMillis) {
        int lineIndex = Math.max(0, symbol.startLine() - 1);
        int columnIndex = findSymbolColumnZeroBased(target.path(), symbol.startLine(), symbol.name());
        Map<String, Object> params = Map.of(
            "textDocument", Map.of("uri", target.path().toAbsolutePath().normalize().toUri().toString()),
            "position", Map.of("line", lineIndex, "character", columnIndex),
            "context", Map.of("includeDeclaration", false));
        try {
            JsonNode refsNode = client.request("textDocument/references", params, Duration.ofMillis(timeoutMillis));
            return extractRefPaths(refsNode, target.displayPath().replace('\\', '/'));
        } catch (IOException | RuntimeException failure) {
            log.debug("低预算 LSP 引用查询跳过 ({}): {}", symbol.name(), failure.getMessage());
            return Set.of();
        }
    }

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

    private Optional<String> resolveRefPath(String uriText, String editedPath) {
        if (uriText.isBlank()) {
            return Optional.empty();
        }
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
