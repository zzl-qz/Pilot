package com.pilot.core.tool.code;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * 标准 LSP 客户端：负责单台语言服务器的初始化握手、能力协商、文档同步、语义查询与诊断采集，
 * 底层 JSON-RPC 2.0 帧读写与断连清理由 {@link LspJsonRpcTransport} 承担
 */
public class LspClient implements AutoCloseable {

    /** LSP 3.17 FileChangeType 常量 */
    public static final int FILE_CREATED = LspDocumentSync.FILE_CREATED;
    public static final int FILE_CHANGED = LspDocumentSync.FILE_CHANGED;
    public static final int FILE_DELETED = LspDocumentSync.FILE_DELETED;

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10); // 默认请求超时时间

    private final Path workspace; // 规范化的工作区根目录
    private final Process process; // 关联语言服务器子进程（流式测试连接时为 null）
    private final Duration timeout; // 单次请求默认超时
    private final LspDiagnostics diagnostics; // push/pull 统一诊断管理器
    private final LspDocumentSync documentSync; // 已打开文档版本与通知管理器
    private final LspJsonRpcTransport transport; // 底层 JSON-RPC over stdio 传输层
    private volatile JsonNode serverCapabilities; // 服务端 initialize 响应声明的能力节点

    /**
     * JSON-RPC 错误响应异常：调用方按错误码决定降级（-32601 方法不存在、-32802 服务端取消）
     */
    @Getter
    static class LspRequestException extends IOException {

        static final int METHOD_NOT_FOUND = -32601;
        static final int SERVER_CANCELLED = -32802;

        private final int code; // JSON-RPC 错误码

        LspRequestException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static LspClient startProcess(Path workspace, List<String> command, Duration timeout) throws IOException {
        return startProcess(workspace, command, timeout, timeout);
    }

    /** 启动语言服务器子进程、后台排空 stderr 并完成 initialize/initialized 握手，握手失败立即关进程防泄漏 */
    public static LspClient startProcess(Path workspace, List<String> command, Duration handshakeTimeout,
        Duration requestTimeout) throws IOException {
        Checks.isNotNull(workspace, "工作区路径不能为空");
        Checks.isTrue(command != null && !command.isEmpty(), "LSP 启动命令不能为空");

        // 启动子进程并对齐项目 JDK；必须开虚拟线程把 stderr 排空，否则语言服务器打日志写满缓冲区会直接卡死
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        BuildToolEnvironment.alignProjectJdk(builder.environment(), workspace);
        Process started = builder.start();
        Thread.ofVirtual().name("lsp-stderr-drain").start(() -> LspClientIo.drainQuietly(started.getErrorStream()));

        // 建立传输层并完成初始化握手；任何失败都要立刻 close 回收子进程与读线程
        Duration reqTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        Duration initTimeout = handshakeTimeout == null ? reqTimeout : handshakeTimeout;
        LspClient client =
            new LspClient(workspace, started, started.getInputStream(), started.getOutputStream(), reqTimeout);
        try {
            client.initialize(initTimeout);
            return client;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    /**
     * 供测试注入内存管道流，不依赖外部真实语言服务器二进制
     */
    static LspClient connectStreams(Path workspace, InputStream in, OutputStream out, Duration timeout)
        throws IOException {
        Checks.isNotNull(workspace, "工作区路径不能为空");
        Duration effective = timeout == null ? DEFAULT_TIMEOUT : timeout;
        LspClient client = new LspClient(workspace, null, in, out, effective);
        try {
            client.initialize(effective);
            return client;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    private LspClient(Path workspace, Process process, InputStream input, OutputStream output, Duration timeout) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.process = process;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.diagnostics = new LspDiagnostics(this);
        this.documentSync = new LspDocumentSync(this::notify, diagnostics::currentSequence);
        this.transport = new LspJsonRpcTransport(this.workspace, input, output,
            () -> this.process == null || this.process.isAlive(), diagnostics::published, diagnostics::wakeAll);
        this.transport.start();
    }

    public boolean isAlive() {
        return transport.isAlive();
    }

    /**
     * 返回服务端声明的能力；未握手或未声明时返回 null
     */
    public JsonNode serverCapabilities() {
        return serverCapabilities;
    }

    /**
     * 能力探测：声明为 false/null 视为不支持，对象或数组形式的声明视为支持；未握手时不提前降级
     */
    public boolean supportsCapability(String capability) {
        JsonNode capabilities = serverCapabilities;
        if (capabilities == null || capability == null) {
            return true;
        }
        JsonNode node = capabilities.get(capability);
        if (node == null || node.isNull()) {
            return false;
        }
        return !node.isBoolean() || node.booleanValue();
    }

    /**
     * 判断服务端是否声明支持 LSP 3.17 pull 诊断（diagnosticProvider）
     */
    public boolean supportsPullDiagnostics() {
        JsonNode capabilities = serverCapabilities;
        if (capabilities == null) {
            return false;
        }
        JsonNode provider = capabilities.get("diagnosticProvider");
        return provider != null && !provider.isNull() && (!provider.isBoolean() || provider.booleanValue());
    }

    public LspDocumentSync documents() {
        return documentSync;
    }

    public void syncDocument(Path file, String languageId) throws IOException {
        documentSync.syncDocument(file, languageId);
    }

    public void syncDocument(Path file, String languageId, String contentOverride) throws IOException {
        documentSync.syncDocument(file, languageId, contentOverride);
    }

    public void didSave(Path file, String text) throws IOException {
        documentSync.didSave(file, text);
    }

    public void didChangeWatchedFiles(Path file, int changeType) throws IOException {
        documentSync.didChangeWatchedFiles(file, changeType);
    }

    public void didChangeWatchedFiles(Path file) throws IOException {
        documentSync.didChangeWatchedFiles(file);
    }

    public boolean isDocumentOpen(Path file) {
        return documentSync.isDocumentOpen(file);
    }

    public void didClose(Path file) throws IOException {
        documentSync.didClose(file);
    }

    /**
     * 0ms 读取最近已缓存的 publishDiagnostics 快照；尚未收到该文件诊断时返回 null
     */
    public List<JsonNode> cachedDiagnostics(Path file) {
        if (file == null) {
            return null;
        }
        String uriKey = LspClientIo.canonicalUriKey(file.toAbsolutePath().normalize().toUri().toString());
        return diagnostics.cachedOrNull(uriKey);
    }

    public JsonNode definition(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter)
        throws IOException {
        return definition(file, languageId, zeroBasedLine, zeroBasedCharacter, null);
    }

    public JsonNode definition(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter,
        String contentOverride) throws IOException {
        syncDocument(file, languageId, contentOverride);
        return request("textDocument/definition", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    public JsonNode references(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter,
        boolean includeDeclaration) throws IOException {
        return references(file, languageId, zeroBasedLine, zeroBasedCharacter, includeDeclaration, null);
    }

    public JsonNode references(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter,
        boolean includeDeclaration, String contentOverride) throws IOException {
        syncDocument(file, languageId, contentOverride);
        Map<String, Object> params = new LinkedHashMap<>(positionParams(file, zeroBasedLine, zeroBasedCharacter));
        params.put("context", Map.of("includeDeclaration", includeDeclaration));
        return request("textDocument/references", params);
    }

    public JsonNode hover(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter) throws IOException {
        return hover(file, languageId, zeroBasedLine, zeroBasedCharacter, null);
    }

    public JsonNode hover(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter,
        String contentOverride) throws IOException {
        syncDocument(file, languageId, contentOverride);
        return request("textDocument/hover", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    /**
     * 查询指定位置或选区的 LSP CodeAction（如 Alt+Enter 自动导包与快速修复）
     */
    public JsonNode codeActions(Path file, String languageId, int startZeroLine, int startZeroChar, int endZeroLine,
        int endZeroChar, String contentOverride) throws IOException {
        syncDocument(file, languageId, contentOverride);
        List<JsonNode> matchingDiags = collectMatchingDiagnostics(cachedDiagnostics(file), startZeroLine, endZeroLine);
        Map<String, Object> range =
            Map.of("start", Map.of("line", Math.max(0, startZeroLine), "character", Math.max(0, startZeroChar)), "end",
                Map.of("line", Math.max(startZeroLine, endZeroLine), "character", Math.max(0, endZeroChar)));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()));
        params.put("range", range);
        params.put("context",
            Map.of("diagnostics", matchingDiags, "only", List.of("quickfix", "source.organizeImports")));
        return request("textDocument/codeAction", params);
    }

    /** 从已缓存诊断里挑出与当前选区相交（上下各放宽 1 行）的条目，传给 codeAction 生成精准 quickfix */
    private static List<JsonNode> collectMatchingDiagnostics(List<JsonNode> cached, int startZeroLine,
        int endZeroLine) {
        if (cached == null) return List.of();
        List<JsonNode> matching = new ArrayList<>();
        for (JsonNode diag : cached) {
            int diagLine = diag.path("range").path("start").path("line").asInt(-1);
            if (diagLine >= startZeroLine - 1 && diagLine <= endZeroLine + 1) matching.add(diag);
        }
        return matching;
    }

    public JsonNode documentSymbols(Path file, String languageId) throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/documentSymbol",
            Map.of("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString())));
    }

    public JsonNode workspaceSymbols(String query) throws IOException {
        return request("workspace/symbol", Map.of("query", query == null ? "" : query));
    }

    public JsonNode implementation(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter)
        throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/implementation", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    public JsonNode typeDefinition(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter)
        throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/typeDefinition", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    public JsonNode prepareCallHierarchy(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter)
        throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/prepareCallHierarchy", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    public JsonNode incomingCalls(JsonNode item) throws IOException {
        return request("callHierarchy/incomingCalls", Map.of("item", item));
    }

    public JsonNode outgoingCalls(JsonNode item) throws IOException {
        return request("callHierarchy/outgoingCalls", Map.of("item", item));
    }

    /**
     * 返回最近收到的诊断；若文档有变化或尚未推送，在短窗口（300ms）内等待服务端回报
     */
    public List<JsonNode> diagnostics(Path file, String languageId) throws IOException {
        return diagnostics(file, languageId, null, Duration.ofMillis(300)).orElse(List.of());
    }

    public Optional<List<JsonNode>> diagnostics(Path file, String languageId, Duration waitBudget) throws IOException {
        return diagnostics(file, languageId, null, waitBudget);
    }

    /**
     * 同步文档（支持未保存草稿）并等待对应最新版本的诊断；预算内未收到新结果时返回 empty，避免陈旧快照冒充新诊断
     */
    public Optional<List<JsonNode>> diagnostics(Path file, String languageId, String contentOverride,
        Duration waitBudget) throws IOException {
        return diagnostics.diagnostics(file, languageId, contentOverride, waitBudget);
    }

    JsonNode request(String method, Object params) throws IOException {
        return request(method, params, timeout);
    }

    JsonNode request(String method, Object params, Duration requestTimeout) throws IOException {
        return transport.request(method, params, requestTimeout);
    }

    void notify(String method, Object params) throws IOException {
        transport.notify(method, params);
    }

    @Override
    public void close() {
        transport.close(process);
    }

    /** 发送 LSP initialize 握手并声明客户端支持的能力，拿到服务端 capabilities 后再发 initialized 通知 */
    private void initialize(Duration initTimeout) throws IOException {
        String rootUri = workspace.toUri().toString();
        Map<String, Object> textDocument = new LinkedHashMap<>();
        textDocument.put("definition", Map.of("linkSupport", true));
        textDocument.put("references", Map.of());
        textDocument.put("hover", Map.of("contentFormat", List.of("markdown", "plaintext")));
        textDocument.put("documentSymbol", Map.of("hierarchicalDocumentSymbolSupport", true));
        textDocument.put("implementation", Map.of("linkSupport", true));
        textDocument.put("typeDefinition", Map.of("linkSupport", true));
        textDocument.put("callHierarchy", Map.of());
        textDocument.put("publishDiagnostics", Map.of());
        // 声明可接收 pull 诊断（服务端只有在自身声明 diagnosticProvider 时才会真正使用）
        textDocument.put("diagnostic", Map.of());

        Map<String, Object> capabilities = Map.of("textDocument", textDocument, "workspace", Map.of("configuration",
            true, "workspaceFolders", true, "didChangeWatchedFiles", Map.of("dynamicRegistration", false)));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("processId", ProcessHandle.current().pid());
        params.put("rootUri", rootUri);
        params.put("rootPath", workspace.toString());
        params.put("capabilities", capabilities);
        params.put("workspaceFolders", List.of(Map.of("uri", rootUri, "name",
            workspace.getFileName() == null ? "workspace" : workspace.getFileName().toString())));

        JsonNode initializeResult = request("initialize", params, initTimeout == null ? timeout : initTimeout);
        JsonNode capabilitiesNode = initializeResult == null ? null : initializeResult.get("capabilities");
        this.serverCapabilities = capabilitiesNode != null && capabilitiesNode.isObject() ? capabilitiesNode : null;
        notify("initialized", Map.of());
    }

    private static Map<String, Object> positionParams(Path file, int zeroBasedLine, int zeroBasedCharacter) {
        return Map.of("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()), "position",
            Map.of("line", Math.max(0, zeroBasedLine), "character", Math.max(0, zeroBasedCharacter)));
    }
}
