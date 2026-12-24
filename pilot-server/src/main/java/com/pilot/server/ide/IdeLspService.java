package com.pilot.server.ide;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * IDE 实时语义 LSP 服务：将 {@link LspPool} / {@link LspClient} 的悬停类型文档（Hover）、
 * 快速修复与自动导包（Alt+Enter CodeAction）以及未保存草稿实时编译诊断暴露给 IDE 编辑器与 Agent；
 * JSON 协议解码与跨平台安装指引委托给 {@link IdeLspProtocolCodec}。
 */
@Service
@Slf4j
public class IdeLspService implements AutoCloseable {

    private static final long FAILURE_COOLDOWN_MS = 45_000L; // LSP 异常后的短冷却窗口（45s）
    private static final Duration LIVE_DIAG_BUDGET = Duration.ofMillis(450); // 实时草稿诊断等待预算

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

    private final LspPool pool; // 跨服务共享或独占的 LSP 进程池
    private final boolean ownsPool; // 是否由当前实例负责关闭 pool
    private final ConcurrentMap<String, Long> cooldownUntil = new ConcurrentHashMap<>(); // 按工作区+语言记录失败冷却截止时间戳

    @Autowired
    public IdeLspService(LspPool sharedPool) {
        this(sharedPool, false);
    }

    /** 导航已经在用语言服务时直接共用，只有自己建的进程池才由这里关闭。 */
    IdeLspService(IdeIntelligenceService intelligence) {
        LspPool shared = intelligence == null ? null : intelligence.lspPool();
        this.pool = shared != null ? shared : new LspPool();
        this.ownsPool = shared == null;
    }

    IdeLspService() {
        this(new LspPool(), true);
    }

    IdeLspService(LspPool pool, boolean ownsPool) {
        this.pool = Checks.isNotNull(pool, "pool 不能为空");
        this.ownsPool = ownsPool;
    }

    /** 查询工作区各语言的 LSP 可用状态（running / available / not installed）及安装指引 */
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

    /** 查询光标处的实时类型签名与文档（LSP textDocument/hover） */
    public HoverResponse hover(Path workspace, String relPath, int oneBasedLine, int oneBasedCol, String content) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveExistingFile(validator, relPath);
        Optional<ClientBinding> binding = acquireClient(validator.root(), file);
        if (binding.isEmpty()) {
            return new HoverResponse(false, "none", langKey(file), "");
        }
        ClientBinding target = binding.get();
        try {
            // 编辑器报第 1 行第 1 列，发给语言服务要写成第 0 行第 0 列。
            JsonNode result = target.getClient().hover(file, target.getSpec().languageId(),
                Math.max(0, oneBasedLine - 1), Math.max(0, oneBasedCol - 1), content);
            String markdown = extractHoverMarkdown(result);
            return new HoverResponse(!markdown.isBlank(), "lsp", target.getSpec().languageKey(), markdown);
        } catch (IOException | RuntimeException error) {
            // 鼠标移动会连续发请求，服务出错后先歇一会儿再试。
            markCooldown(validator.root(), file);
            log.debug("LSP hover 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new HoverResponse(false, "none", target.getSpec().languageKey(), "");
        }
    }

    /** 查询光标/选区的 LSP Quick Fix / 自动导包建议（Alt+Enter） */
    public CodeActionsResponse codeActions(Path workspace, String relPath, int startLine, int startCol, Integer endLine,
        Integer endCol, String content) {
        PathValidator validator = new PathValidator(workspace);
        Path file = resolveExistingFile(validator, relPath);
        Optional<ClientBinding> binding = acquireClient(validator.root(), file);
        if (binding.isEmpty()) {
            return new CodeActionsResponse(false, langKey(file), List.of());
        }
        ClientBinding target = binding.get();
        // 没有选区时终点就取光标所在位置，这样也能查询单点修复。
        int sLine0 = Math.max(0, startLine - 1);
        int sCol0 = Math.max(0, startCol - 1);
        int eLine0 = endLine == null ? sLine0 : Math.max(sLine0, endLine - 1);
        int eCol0 = endCol == null ? sCol0 : Math.max(0, endCol - 1);
        try {
            JsonNode result = target.getClient().codeActions(file, target.getSpec().languageId(), sLine0, sCol0, eLine0,
                eCol0, content);
            // 服务可用但没有适合当前文件的修复，和服务调用失败要分开返回。
            List<CodeActionItem> actions = parseCodeActions(result, file);
            return new CodeActionsResponse(true, target.getSpec().languageKey(), actions);
        } catch (IOException | RuntimeException error) {
            markCooldown(validator.root(), file);
            log.debug("LSP codeActions 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new CodeActionsResponse(false, target.getSpec().languageKey(), List.of());
        }
    }

    /** 推送当前未保存草稿并采集实时 LSP 编译诊断（用于编辑器 200–450ms 标红） */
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
                target.getClient().diagnostics(file, target.getSpec().languageId(), content, LIVE_DIAG_BUDGET);
            // 没等到新结果才查缓存，明确返回空列表表示旧错误已经消失。
            List<JsonNode> raw = rawOpt.orElseGet(() -> {
                List<JsonNode> cached = target.getClient().cachedDiagnostics(file);
                return cached == null ? List.of() : cached;
            });
            List<IdeIntelligenceService.DiagnosticItem> items = parseDiagnostics(cleanRel, raw);
            return new LiveDiagnosticsResponse(true, target.getSpec().languageKey(), items);
        } catch (IOException | RuntimeException error) {
            markCooldown(validator.root(), file);
            log.debug("LSP liveDiagnostics 降级（{}）：{}", file.getFileName(), error.getMessage());
            return new LiveDiagnosticsResponse(false, target.getSpec().languageKey(), List.of());
        }
    }

    static String extractHoverMarkdown(JsonNode result) {
        return IdeLspProtocolCodec.extractHoverMarkdown(result);
    }

    static List<CodeActionItem> parseCodeActions(JsonNode result, Path targetFile) {
        return IdeLspProtocolCodec.parseCodeActions(result, targetFile);
    }

    static List<IdeIntelligenceService.DiagnosticItem> parseDiagnostics(String relPath, List<JsonNode> raw) {
        return IdeLspProtocolCodec.parseDiagnostics(relPath, raw);
    }

    static String friendlyInstallCommand(String lang) {
        return IdeLspProtocolCodec.friendlyInstallCommand(lang);
    }

    static String friendlyInstallCommand(String lang, String osName) {
        return IdeLspProtocolCodec.friendlyInstallCommand(lang, osName);
    }

    /** 同一个项目尽量复用已经启动的语言服务，刚启动失败的先跳过。 */
    private Optional<ClientBinding> acquireClient(Path root, Path file) {
        // 1. 处于失败冷却期时直接快速降级
        String key = cooldownKey(root, file);
        Long until = cooldownUntil.get(key);
        if (until != null && System.currentTimeMillis() < until) {
            return Optional.empty();
        }

        // 2. 探测文件对应的语言服务器并复用已运行实例
        LspManager manager = pool.acquireCachedManager(root);
        LspManager.ServerSpec spec = manager.detectForFile(file);
        if (spec.command().isEmpty()) {
            return Optional.empty();
        }
        LspClient running = manager.runningClientFor(file);
        if (running != null) {
            return Optional.of(new ClientBinding(running, spec));
        }

        // 3. Java 工程缺少 Maven/Gradle 描述文件时不盲目拉起 jdtls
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

    /** 编辑器即使传了草稿，文件本身也要能在工作区里找到。 */
    private static Path resolveExistingFile(PathValidator validator, String relPath) {
        String trimmed = Checks.isNotBlank(relPath, "文件路径不能为空");
        Path resolved = validator.resolve(trimmed);
        Checks.isTrue(Files.isRegularFile(resolved), "文件不存在：" + trimmed);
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

    /** 服务池可能还在给定义跳转用，只有本实例创建的才在这里关闭。 */
    @PreDestroy
    @Override
    public void close() {
        cooldownUntil.clear();
        if (ownsPool) {
            pool.close();
        }
    }

    @Getter
    private static class ClientBinding {
        private final LspClient client; // 目标语言服务器客户端
        private final LspManager.ServerSpec spec; // 探测到的服务器规格

        ClientBinding(LspClient client, LspManager.ServerSpec spec) {
            this.client = client;
            this.spec = spec;
        }
    }
}
