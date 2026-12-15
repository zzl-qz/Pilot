package com.pilot.server.ide;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.tool.code.LspClient;
import com.pilot.core.tool.code.LspManager;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;

import tools.jackson.databind.JsonNode;

/**
 * LSP 导航桥接层：基于 {@link LspPool} 与 {@link LspManager} 优先查询本机已安装的语言服务器，
 * 将 {@code Location} / {@code LocationLink} 规范化为工作区相对路径，并在不可用或异常时触发短冷却以便无缝降级。
 */
final class LspNavigationBridge implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LspNavigationBridge.class);
    private static final long FAILURE_COOLDOWN_MS = 60_000L;
    private static final int MAX_LSP_RESULTS = 200;
    private static final int MAX_PREVIEW_CHARS = 160;

    /** 供测试替换 LSP 查询后端，生产默认直接调用 {@link LspPool} / {@link LspManager}。 */
    @FunctionalInterface
    interface QueryExecutor {
        JsonNode execute(PathValidator validator, Path file, int zeroBasedLine, int zeroBasedCol, boolean references)
            throws IOException;
    }

    /** 供测试替换支持未保存草稿透传的 LSP 查询后端。 */
    @FunctionalInterface
    interface DraftQueryExecutor {
        JsonNode execute(PathValidator validator, Path file, int zeroBasedLine, int zeroBasedCol, boolean references,
            String contentOverride) throws IOException;
    }

    private final LspPool lspPool;
    private final boolean ownsPool;
    private final DraftQueryExecutor executor;
    private final ConcurrentMap<String, Long> cooldownUntil = new ConcurrentHashMap<>();

    LspNavigationBridge(LspPool lspPool) {
        this(lspPool, lspPool == null);
    }

    LspNavigationBridge(LspPool lspPool, boolean ownsPool) {
        this.lspPool = lspPool == null ? new LspPool() : lspPool;
        this.ownsPool = lspPool == null || ownsPool;
        this.executor = this::executeWithPool;
    }

    LspNavigationBridge(QueryExecutor customExecutor) {
        this((validator, file, line, col, refs, ignoredContent) -> customExecutor.execute(validator, file, line, col,
            refs));
    }

    LspNavigationBridge(DraftQueryExecutor customExecutor) {
        this.lspPool = null;
        this.ownsPool = false;
        this.executor = customExecutor;
    }

    LspPool pool() {
        return lspPool;
    }

    /** 查询 LSP 跳转定义；语言服务器未安装、冷却中、失败或无结果时返回空列表供上层降级。 */
    List<IdeIntelligenceService.NavigationLocation> definition(PathValidator validator, Path file, int oneBasedLine,
        int oneBasedCol) {
        return definition(validator, file, oneBasedLine, oneBasedCol, null);
    }

    /** 查询 LSP 跳转定义（支持传入未保存草稿内容同步给语言服务器）。 */
    List<IdeIntelligenceService.NavigationLocation> definition(PathValidator validator, Path file, int oneBasedLine,
        int oneBasedCol, String contentOverride) {
        return query(validator, file, oneBasedLine, oneBasedCol, false, contentOverride);
    }

    /** 查询 LSP 全部引用；语言服务器未安装、冷却中、失败或无结果时返回空列表供上层降级。 */
    List<IdeIntelligenceService.NavigationLocation> references(PathValidator validator, Path file, int oneBasedLine,
        int oneBasedCol) {
        return references(validator, file, oneBasedLine, oneBasedCol, null);
    }

    /** 查询 LSP 全部引用（支持传入未保存草稿内容同步给语言服务器）。 */
    List<IdeIntelligenceService.NavigationLocation> references(PathValidator validator, Path file, int oneBasedLine,
        int oneBasedCol, String contentOverride) {
        return query(validator, file, oneBasedLine, oneBasedCol, true, contentOverride);
    }

    private List<IdeIntelligenceService.NavigationLocation> query(PathValidator validator, Path file, int oneBasedLine,
        int oneBasedCol, boolean references, String contentOverride) {
        String cooldownKey = cooldownKey(validator.root(), file);
        if (isCoolingDown(cooldownKey)) {
            return List.of();
        }
        try {
            int zeroLine = Math.max(0, oneBasedLine - 1);
            int zeroCol = Math.max(0, oneBasedCol - 1);
            JsonNode result = executor.execute(validator, file, zeroLine, zeroCol, references, contentOverride);
            if (result == null || result.isNull()) {
                return List.of();
            }
            return parseLocations(validator, result, references ? "reference" : "definition", file, contentOverride);
        } catch (IOException | RuntimeException e) {
            cooldownUntil.put(cooldownKey, System.currentTimeMillis() + FAILURE_COOLDOWN_MS);
            LOGGER.debug("LSP {} 查询失败，已降级到符号索引引擎（{}）：{}", references ? "references" : "definition", file.getFileName(),
                e.getMessage());
            return List.of();
        }
    }

    private JsonNode executeWithPool(PathValidator validator, Path file, int zeroLine, int zeroCol, boolean references,
        String contentOverride) throws IOException {
        if (lspPool == null) {
            return null;
        }
        LspManager manager = lspPool.acquireCachedManager(validator.root());
        LspManager.ServerSpec spec = manager.detectForFile(file);
        if (spec.command().isEmpty()) {
            return null;
        }
        LspClient running = manager.runningClientFor(file);
        if (running == null && "java".equals(spec.languageKey()) && !hasJavaBuildDescriptor(validator.root())) {
            return null;
        }
        LspClient client = running != null ? running : manager.clientFor(spec);
        if (references) {
            return client.references(file, spec.languageId(), zeroLine, zeroCol, true, contentOverride);
        }
        return client.definition(file, spec.languageId(), zeroLine, zeroCol, contentOverride);
    }

    private static boolean hasJavaBuildDescriptor(Path root) {
        return Files.exists(root.resolve("pom.xml")) || Files.exists(root.resolve("build.gradle"))
            || Files.exists(root.resolve("build.gradle.kts"));
    }

    static List<IdeIntelligenceService.NavigationLocation> parseLocations(PathValidator validator, JsonNode result,
        String defaultKind) {
        return parseLocations(validator, result, defaultKind, null, null);
    }

    static List<IdeIntelligenceService.NavigationLocation> parseLocations(PathValidator validator, JsonNode result,
        String defaultKind, Path draftFile, String contentOverride) {
        List<JsonNode> nodes = collectLocationNodes(result);
        if (nodes.isEmpty()) {
            return List.of();
        }
        Map<String, List<String>> lineCache = new LinkedHashMap<>();
        if (draftFile != null && contentOverride != null) {
            lineCache.put(canonicalPathKey(draftFile), SourceLexHelper.splitLines(contentOverride));
        }
        Map<String, IdeIntelligenceService.NavigationLocation> unique = new LinkedHashMap<>();
        for (JsonNode item : nodes) {
            if (unique.size() >= MAX_LSP_RESULTS) {
                break;
            }
            IdeIntelligenceService.NavigationLocation loc = toLocation(validator, item, defaultKind, lineCache);
            if (loc != null) {
                String dedupKey = loc.path() + ":" + loc.line() + ":" + loc.column();
                unique.putIfAbsent(dedupKey, loc);
            }
        }
        return List.copyOf(unique.values());
    }

    private static String canonicalPathKey(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            return Files.exists(normalized) ? normalized.toRealPath().toString() : normalized.toString();
        } catch (IOException e) {
            LOGGER.debug("规范化草稿文件路径失败 {}: {}", file, e.getMessage());
            return normalized.toString();
        }
    }

    private static List<JsonNode> collectLocationNodes(JsonNode result) {
        List<JsonNode> nodes = new ArrayList<>();
        if (result == null || result.isNull()) {
            return nodes;
        }
        if (result.isArray()) {
            for (JsonNode item : result) {
                if (item != null && item.isObject()) {
                    nodes.add(item);
                }
            }
        } else if (result.isObject()) {
            nodes.add(result);
        }
        return nodes;
    }

    private static IdeIntelligenceService.NavigationLocation toLocation(PathValidator validator, JsonNode item,
        String defaultKind, Map<String, List<String>> lineCache) {
        String rawUri = item.has("targetUri") ? item.path("targetUri").asText("") : item.path("uri").asText("");
        if (rawUri.isBlank()) {
            return null;
        }
        JsonNode range = selectRange(item);
        int line = Math.max(1, range.path("start").path("line").asInt(0) + 1);
        int col = Math.max(1, range.path("start").path("character").asInt(0) + 1);
        ResolvedUri resolved = resolveUri(validator, rawUri);
        if (resolved == null) {
            return null;
        }
        String preview = "";
        if (resolved.insideWorkspace() && resolved.file() != null) {
            preview = loadPreviewLine(resolved.file(), line, lineCache);
        }
        return new IdeIntelligenceService.NavigationLocation(resolved.displayPath(), line, col, preview, defaultKind,
            "lsp");
    }

    private static JsonNode selectRange(JsonNode item) {
        if (item.has("targetSelectionRange")) {
            return item.get("targetSelectionRange");
        }
        if (item.has("targetRange")) {
            return item.get("targetRange");
        }
        return item.path("range");
    }

    private static ResolvedUri resolveUri(PathValidator validator, String rawUri) {
        try {
            Path target = Path.of(URI.create(rawUri)).toAbsolutePath().normalize();
            Path canonical = Files.exists(target) ? target.toRealPath() : target;
            if (canonical.startsWith(validator.root()) && validator.allows(canonical)) {
                String rel = validator.root().relativize(canonical).toString().replace('\\', '/');
                return new ResolvedUri(rel, canonical, true);
            }
            return new ResolvedUri(canonical.toString().replace('\\', '/'), null, false);
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("解析 LSP 位置 URI 失败 {}: {}", rawUri, e.getMessage());
            return null;
        }
    }

    private static String loadPreviewLine(Path file, int oneBasedLine, Map<String, List<String>> lineCache) {
        String key = file.toString();
        List<String> lines = lineCache.computeIfAbsent(key, ignored -> {
            String content = SourceLexHelper.readUtf8Bounded(file, WorkspaceSymbolCache.MAX_SYMBOL_FILE_BYTES);
            return content == null ? List.of() : SourceLexHelper.splitLines(content);
        });
        if (oneBasedLine < 1 || oneBasedLine > lines.size()) {
            return "";
        }
        return Texts.oneLine(lines.get(oneBasedLine - 1), MAX_PREVIEW_CHARS);
    }

    private boolean isCoolingDown(String key) {
        Long until = cooldownUntil.get(key);
        if (until == null) {
            return false;
        }
        if (System.currentTimeMillis() < until) {
            return true;
        }
        cooldownUntil.remove(key, until);
        return false;
    }

    private static String cooldownKey(Path root, Path file) {
        String lang = LspManager.languageKeyForExtension(FileNames.extension(file));
        String rootStr = root.toString().replace('\\', '/');
        if (HostOs.isWindows()) {
            rootStr = rootStr.toLowerCase(Locale.ROOT);
        }
        return rootStr + "|" + lang;
    }

    @Override
    public void close() {
        cooldownUntil.clear();
        if (ownsPool && lspPool != null) {
            lspPool.close();
        }
    }

    private record ResolvedUri(String displayPath, Path file, boolean insideWorkspace) {
    }
}
