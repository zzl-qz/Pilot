package com.pilot.server.ide;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.tool.code.LspClient;
import com.pilot.core.tool.code.LspManager;
import com.pilot.core.tool.code.LspPool;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;

/**
 * IDE 实时语义 LSP 服务：将 {@link LspPool} / {@link LspClient} 的悬停类型文档（Hover）、
 * 快速修复与自动导包（Alt+Enter CodeAction）以及未保存草稿实时编译诊断暴露给 IDE 编辑器与 Agent。
 */
@Service
@Slf4j
public class IdeLspService implements AutoCloseable {
    private static final long FAILURE_COOLDOWN_MS = 45_000L;
    private static final Duration LIVE_DIAG_BUDGET = Duration.ofMillis(450);
    private static final int MAX_CODE_ACTIONS = 24;
    private static final int MAX_LIVE_DIAGS = 120;

    public record LspStatusItem(String language, String status, String installHint) {
    }

    public record LspStatusResponse(List<LspStatusItem> servers) {
    }

    public record HoverResponse(boolean available, String engine, String language, String contents) {
    }

    public record TextEditItem(int startLine, int startColumn, int endLine, int endColumn, String newText) {
    }

    public record CodeActionItem(String title, String kind, boolean isPreferred, List<TextEditItem> edits) {
    }

    public record CodeActionsResponse(boolean available, String language, List<CodeActionItem> actions) {
    }

    public record LiveDiagnosticsResponse(boolean available, String language,
        List<IdeIntelligenceService.DiagnosticItem> items) {
    }

    private final LspPool pool;
    private final boolean ownsPool;
    private final ConcurrentMap<String, Long> cooldownUntil = new ConcurrentHashMap<>();

    @Autowired
    public IdeLspService(LspPool sharedPool) {
        this(sharedPool, false);
    }

    IdeLspService(IdeIntelligenceService intelligence) {
        LspPool shared = intelligence == null ? null : intelligence.lspPool();
        this.pool = shared != null ? shared : new LspPool();
        this.ownsPool = shared == null;
    }

    IdeLspService() {
        this(new LspPool(), true);
    }

    IdeLspService(LspPool pool, boolean ownsPool) {
        this.pool = Objects.requireNonNull(pool, "pool must not be null");
        this.ownsPool = ownsPool;
    }

    /** 查询工作区各语言的 LSP 可用状态（running / available / not installed）及安装指引。 */
    public LspStatusResponse status(Path workspace) {
        PathValidator validator = new PathValidator(workspace);
        LspManager manager = pool.acquireCachedManager(validator.root());
        Map<String, String> raw = manager.statusSummary();
        List<LspStatusItem> items = new ArrayList<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String lang = entry.getKey();
            items.add(new LspStatusItem(lang, entry.getValue(), friendlyInstallCommand(lang)));
        }
        return new LspStatusResponse(List.copyOf(items));
    }

    /** 查询光标处的实时类型签名与文档（LSP textDocument/hover）。 */
    public HoverResponse hover(Path workspace, String relPath, int oneBasedLine, int oneBasedCol, String content) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveExistingFile(validator, relPath);
        Optional<ClientBinding> binding = acquireClient(validator.root(), file);
        if (binding.isEmpty()) {
            return new HoverResponse(false, "none", langKey(file), "");
        }
        ClientBinding target = binding.get();
        try {
            JsonNode result = target.client().hover(file, target.spec().languageId(), Math.max(0, oneBasedLine - 1),
                Math.max(0, oneBasedCol - 1), content);
            String markdown = extractHoverMarkdown(result);
            return new HoverResponse(!markdown.isBlank(), "lsp", target.spec().languageKey(), markdown);
        } catch (IOException | RuntimeException error) {
            markCooldown(validator.root(), file);
            log.debug("LSP hover 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new HoverResponse(false, "none", target.spec().languageKey(), "");
        }
    }

    /** 查询光标/选区的 LSP Quick Fix / 自动导包建议（Alt+Enter）。 */
    public CodeActionsResponse codeActions(Path workspace, String relPath, int startLine, int startCol, Integer endLine,
        Integer endCol, String content) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveExistingFile(validator, relPath);
        Optional<ClientBinding> binding = acquireClient(validator.root(), file);
        if (binding.isEmpty()) {
            return new CodeActionsResponse(false, langKey(file), List.of());
        }
        ClientBinding target = binding.get();
        int sLine0 = Math.max(0, startLine - 1);
        int sCol0 = Math.max(0, startCol - 1);
        int eLine0 = endLine == null ? sLine0 : Math.max(sLine0, endLine - 1);
        int eCol0 = endCol == null ? sCol0 : Math.max(0, endCol - 1);
        try {
            JsonNode result =
                target.client().codeActions(file, target.spec().languageId(), sLine0, sCol0, eLine0, eCol0, content);
            List<CodeActionItem> actions = parseCodeActions(result, file);
            return new CodeActionsResponse(true, target.spec().languageKey(), actions);
        } catch (IOException | RuntimeException error) {
            markCooldown(validator.root(), file);
            log.debug("LSP codeActions 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new CodeActionsResponse(false, target.spec().languageKey(), List.of());
        }
    }

    /** 推送当前未保存草稿并采集实时 LSP 编译诊断（用于编辑器 200–450ms 标红）。 */
    public LiveDiagnosticsResponse liveDiagnostics(Path workspace, String relPath, String content) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveExistingFile(validator, relPath);
        String cleanRel = validator.root().relativize(file).toString().replace('\\', '/');
        Optional<ClientBinding> binding = acquireClient(validator.root(), file);
        if (binding.isEmpty()) {
            return new LiveDiagnosticsResponse(false, langKey(file), List.of());
        }
        ClientBinding target = binding.get();
        try {
            Optional<List<JsonNode>> rawOpt =
                target.client().diagnostics(file, target.spec().languageId(), content, LIVE_DIAG_BUDGET);
            List<JsonNode> raw = rawOpt.orElseGet(() -> {
                List<JsonNode> cached = target.client().cachedDiagnostics(file);
                return cached == null ? List.of() : cached;
            });
            List<IdeIntelligenceService.DiagnosticItem> items = parseDiagnostics(cleanRel, raw);
            return new LiveDiagnosticsResponse(true, target.spec().languageKey(), items);
        } catch (IOException | RuntimeException error) {
            markCooldown(validator.root(), file);
            log.debug("LSP liveDiagnostics 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new LiveDiagnosticsResponse(false, target.spec().languageKey(), List.of());
        }
    }

    static String extractHoverMarkdown(JsonNode result) {
        if (result == null || result.isNull() || !result.has("contents")) {
            return "";
        }
        JsonNode contents = result.get("contents");
        if (contents == null || contents.isNull()) {
            return "";
        }
        if (contents.isString()) {
            return contents.asString("").strip();
        }
        if (contents.isObject()) {
            if (contents.has("value")) {
                String lang = contents.path("language").asString("").strip();
                String val = contents.path("value").asString("").strip();
                if (!lang.isEmpty() && !val.startsWith("```")) {
                    return "```" + lang + "\n" + val + "\n```";
                }
                return val;
            }
            return "";
        }
        if (contents.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode entry : contents) {
                String piece = extractSingleMarkedString(entry);
                if (!piece.isBlank()) {
                    parts.add(piece);
                }
            }
            return String.join("\n\n", parts);
        }
        return "";
    }

    private static String extractSingleMarkedString(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isString()) {
            return node.asString("").strip();
        }
        if (node.isObject() && node.has("value")) {
            String lang = node.path("language").asString("").strip();
            String val = node.path("value").asString("").strip();
            return !lang.isEmpty() && !val.startsWith("```") ? "```" + lang + "\n" + val + "\n```" : val;
        }
        return "";
    }

    static List<CodeActionItem> parseCodeActions(JsonNode result, Path targetFile) {
        if (result == null || !result.isArray()) {
            return List.of();
        }
        String targetUri = canonicalUri(targetFile);
        List<CodeActionItem> out = new ArrayList<>();
        for (JsonNode item : result) {
            if (out.size() >= MAX_CODE_ACTIONS || item == null || !item.isObject()) {
                continue;
            }
            String title = item.path("title").asString("").strip();
            if (title.isEmpty()) {
                continue;
            }
            List<TextEditItem> edits = extractTargetEdits(item.path("edit"), targetUri);
            if (edits.isEmpty()) {
                continue;
            }
            String kind = item.path("kind").asString("").strip();
            boolean preferred = item.path("isPreferred").asBoolean(false);
            out.add(new CodeActionItem(title, kind, preferred, edits));
        }
        return List.copyOf(out);
    }

    private static List<TextEditItem> extractTargetEdits(JsonNode editNode, String targetUri) {
        if (editNode == null || !editNode.isObject()) {
            return List.of();
        }
        List<TextEditItem> out = new ArrayList<>();
        JsonNode changes = editNode.get("changes");
        if (changes != null && changes.isObject()) {
            for (String uri : changes.propertyNames()) {
                if (canonicalUri(uri).equals(targetUri)) {
                    appendEdits(changes.get(uri), out);
                }
            }
        }
        JsonNode docChanges = editNode.get("documentChanges");
        if (docChanges != null && docChanges.isArray()) {
            for (JsonNode dc : docChanges) {
                String uri = dc.path("textDocument").path("uri").asString("");
                if (!uri.isEmpty() && canonicalUri(uri).equals(targetUri)) {
                    appendEdits(dc.get("edits"), out);
                }
            }
        }
        return List.copyOf(out);
    }

    private static void appendEdits(JsonNode arr, List<TextEditItem> out) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode edit : arr) {
            JsonNode start = edit.path("range").path("start");
            JsonNode end = edit.path("range").path("end");
            int sLine = Math.max(1, start.path("line").asInt(0) + 1);
            int sCol = Math.max(1, start.path("character").asInt(0) + 1);
            int eLine = Math.max(sLine, end.path("line").asInt(0) + 1);
            int eCol = Math.max(1, end.path("character").asInt(0) + 1);
            out.add(new TextEditItem(sLine, sCol, eLine, eCol, edit.path("newText").asString("")));
        }
    }

    static List<IdeIntelligenceService.DiagnosticItem> parseDiagnostics(String relPath, List<JsonNode> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<IdeIntelligenceService.DiagnosticItem> out = new ArrayList<>();
        for (JsonNode diag : raw) {
            if (out.size() >= MAX_LIVE_DIAGS || diag == null || !diag.isObject()) {
                continue;
            }
            String message = diag.path("message").asString("").strip();
            if (message.isEmpty()) {
                continue;
            }
            JsonNode range = diag.path("range");
            JsonNode start = range.path("start");
            int line = Math.max(1, start.path("line").asInt(0) + 1);
            int col = Math.max(1, start.path("character").asInt(0) + 1);
            DiagnosticEnd end = parseDiagnosticEnd(range.path("end"), line, col);
            int sevCode = diag.path("severity").asInt(1);
            String severity = switch (sevCode) {
                case 2 -> "warning";
                case 3, 4 -> "info";
                default -> "error";
            };
            String code = diag.has("code") && !diag.get("code").isNull() ? diag.get("code").asString("") : "";
            String source = diag.path("source").asString("lsp").strip();
            out.add(new IdeIntelligenceService.DiagnosticItem(relPath, line, col, severity, code, message,
                source.isEmpty() ? "lsp" : source, end.line(), end.column()));
        }
        return List.copyOf(out);
    }

    private static DiagnosticEnd parseDiagnosticEnd(JsonNode endNode, int startLine, int startCol) {
        if (endNode == null || !endNode.isObject() || !endNode.hasNonNull("line")) {
            return DiagnosticEnd.EMPTY;
        }
        int endLine = Math.max(startLine, endNode.path("line").asInt(0) + 1);
        Integer endCol = null;
        if (endNode.hasNonNull("character")) {
            int parsed = Math.max(1, endNode.path("character").asInt(0) + 1);
            endCol = endLine == startLine ? Math.max(startCol, parsed) : parsed;
        }
        return new DiagnosticEnd(endLine, endCol);
    }

    private Optional<ClientBinding> acquireClient(Path root, Path file) {
        String key = cooldownKey(root, file);
        Long until = cooldownUntil.get(key);
        if (until != null && System.currentTimeMillis() < until) {
            return Optional.empty();
        }
        LspManager manager = pool.acquireCachedManager(root);
        LspManager.ServerSpec spec = manager.detectForFile(file);
        if (spec.command().isEmpty()) {
            return Optional.empty();
        }
        LspClient running = manager.runningClientFor(file);
        if (running != null) {
            return Optional.of(new ClientBinding(running, spec));
        }
        if ("java".equals(spec.languageKey()) && !hasJavaDescriptor(root)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new ClientBinding(manager.clientFor(spec), spec));
        } catch (IOException | RuntimeException error) {
            markCooldown(root, file);
            log.debug("启动 LSP 服务器失败（{}）：{}", spec.languageKey(), error.getMessage());
            return Optional.empty();
        }
    }

    private static boolean hasJavaDescriptor(Path root) {
        return Files.exists(root.resolve("pom.xml")) || Files.exists(root.resolve("build.gradle"))
            || Files.exists(root.resolve("build.gradle.kts"));
    }

    private static Path resolveExistingFile(PathValidator validator, String relPath) {
        String trimmed = Checks.isNotBlank(relPath, () -> new IllegalArgumentException("文件路径不能为空"));
        Path resolved = validator.resolve(trimmed);
        Checks.isTrue(Files.isRegularFile(resolved), () -> new IllegalArgumentException("文件不存在：" + trimmed));
        return resolved;
    }

    private void markCooldown(Path root, Path file) {
        cooldownUntil.put(cooldownKey(root, file), System.currentTimeMillis() + FAILURE_COOLDOWN_MS);
    }

    private static String cooldownKey(Path root, Path file) {
        return root.toString().replace('\\', '/') + "|" + langKey(file);
    }

    private static String langKey(Path file) {
        return LspManager.languageKeyForExtension(FileNames.extension(file));
    }

    private static String canonicalUri(Path path) {
        return canonicalUri(path.toAbsolutePath().normalize().toUri().toString());
    }

    private static String canonicalUri(String rawUri) {
        try {
            String normalized = Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri().toString();
            return HostOs.isWindows() ? normalized.toLowerCase(java.util.Locale.ROOT) : normalized;
        } catch (RuntimeException ignored) {
            return rawUri;
        }
    }

    static String friendlyInstallCommand(String lang) {
        return friendlyInstallCommand(lang, HostOs.name());
    }

    static String friendlyInstallCommand(String lang, String osName) {
        if (lang == null) {
            return "";
        }
        return switch (lang) {
            case "java" -> javaInstallCommand(osName);
            case "cpp" -> cppInstallCommand(osName);
            case "typescript" -> "npm i -g typescript typescript-language-server";
            case "python" -> "pip install basedpyright";
            case "go" -> "go install golang.org/x/tools/gopls@latest";
            case "rust" -> "rustup component add rust-analyzer";
            default -> "";
        };
    }

    private static String javaInstallCommand(String osName) {
        if (HostOs.isMac(osName)) {
            return "brew install jdtls（或下载 Eclipse JDT Language Server 并加入 PATH）";
        }
        if (HostOs.isWindows(osName)) {
            return "scoop install jdtls（或下载 Eclipse JDT Language Server 并将 bin 目录加入 PATH）";
        }
        if (HostOs.isLinux(osName)) {
            return "使用发行版包管理器安装 jdtls（如 pacman -S jdtls / 下载 Eclipse JDT Language Server 并加入 PATH）";
        }
        return "下载 Eclipse JDT Language Server（jdtls）并将可执行目录加入 PATH";
    }

    private static String cppInstallCommand(String osName) {
        if (HostOs.isMac(osName)) {
            return "brew install llvm（或安装 Xcode Command Line Tools 获取 clangd）";
        }
        if (HostOs.isWindows(osName)) {
            return "winget install LLVM.LLVM（或 scoop install llvm 获取 clangd）";
        }
        if (HostOs.isLinux(osName)) {
            return "sudo apt install clangd（或 sudo dnf install clang-tools-extra / pacman -S clang）";
        }
        return "安装 LLVM/clangd 并加入 PATH";
    }

    @PreDestroy
    @Override
    public void close() {
        cooldownUntil.clear();
        if (ownsPool) {
            pool.close();
        }
    }

    private record ClientBinding(LspClient client, LspManager.ServerSpec spec) {
    }

    private record DiagnosticEnd(Integer line, Integer column) {
        private static final DiagnosticEnd EMPTY = new DiagnosticEnd(null, null);
    }
}
