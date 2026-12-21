package com.pilot.core.tool.code;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 标准 JSON-RPC 2.0 over stdio LSP 客户端（严格按 UTF-8 字节数编解码 {@code Content-Length} 头）。
 *
 * <p>负责单台语言服务器的初始化握手、文档同步（{@code didOpen}/{@code didChange}）、定义跳转、引用查找、
 * 悬停类型、文档符号与 {@code textDocument/publishDiagnostics} 诊断采集。
 */
public final class LspClient implements AutoCloseable {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(LspClient.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;

    private final ObjectMapper mapper;
    private final Path workspace;
    private final Process process;
    private final InputStream input;
    private final OutputStream output;
    private final Duration timeout;
    private final AtomicInteger idSeq = new AtomicInteger(1);
    private final ConcurrentMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final LspDiagnostics diagnostics = new LspDiagnostics(this);
    private final LspDocumentSync documentSync = new LspDocumentSync(this::notify, diagnostics::currentSequence);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean readerStopped = new AtomicBoolean(false);
    private final Thread readerThread;
    private volatile JsonNode serverCapabilities;

    public static LspClient startProcess(Path workspace, List<String> command, Duration timeout) throws IOException {
        return startProcess(workspace, command, timeout, timeout);
    }

    public static LspClient startProcess(Path workspace, List<String> command, Duration handshakeTimeout,
        Duration requestTimeout) throws IOException {
        Objects.requireNonNull(workspace, "workspace must not be null");
        Checks.isTrue(command != null && !command.isEmpty(),
            () -> new IllegalArgumentException("LSP command must not be empty"));
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        BuildToolEnvironment.alignProjectJdk(builder.environment(), workspace);
        Process process = builder.start();
        Thread.ofVirtual().name("lsp-stderr-drain").start(() -> LspClientIo.drainQuietly(process.getErrorStream()));
        Duration reqTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        Duration initTimeout = handshakeTimeout == null ? reqTimeout : handshakeTimeout;
        LspClient client =
            new LspClient(workspace, process, process.getInputStream(), process.getOutputStream(), reqTimeout);
        try {
            client.initialize(initTimeout);
            return client;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    /** 供测试注入内存管道流，不依赖外部真实语言服务器二进制。 */
    static LspClient connectStreams(Path workspace, InputStream in, OutputStream out, Duration timeout)
        throws IOException {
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
        this.mapper = JsonMapper.builder().build();
        this.workspace = workspace.toAbsolutePath().normalize();
        this.process = process;
        this.input = new BufferedInputStream(Objects.requireNonNull(input, "input must not be null"));
        this.output = Objects.requireNonNull(output, "output must not be null");
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.readerThread = Thread.ofVirtual().name("lsp-jsonrpc-reader").start(this::readLoop);
    }

    public boolean isAlive() {
        if (closed.get() || readerStopped.get()) {
            return false;
        }
        return process == null || process.isAlive();
    }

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

    /** 服务端声明的能力；未握手或未声明时返回 {@code null}。 */
    public JsonNode serverCapabilities() {
        return serverCapabilities;
    }

    /**
     * 能力探测：声明为 {@code false}/null 视为不支持，对象或数组形式的声明视为支持。
     * 完全未知（未握手）时不提前降级，让真实请求暴露问题。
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

    /** 服务端是否声明支持 LSP 3.17 pull 诊断（{@code diagnosticProvider}）。 */
    public boolean supportsPullDiagnostics() {
        JsonNode capabilities = serverCapabilities;
        if (capabilities == null) {
            return false;
        }
        JsonNode provider = capabilities.get("diagnosticProvider");
        return provider != null && !provider.isNull() && (!provider.isBoolean() || provider.booleanValue());
    }

    /** LSP 3.17 {@code FileChangeType}。 */
    public static final int FILE_CREATED = LspDocumentSync.FILE_CREATED;
    public static final int FILE_CHANGED = LspDocumentSync.FILE_CHANGED;
    public static final int FILE_DELETED = LspDocumentSync.FILE_DELETED;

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

    /** 0ms 读取最近已缓存的 publishDiagnostics 快照；尚未收到该文件诊断时返回 {@code null}。 */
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

    /** 查询指定位置/选区的 LSP CodeAction（如 Alt+Enter 自动导包与快速修复）。 */
    public JsonNode codeActions(Path file, String languageId, int startZeroLine, int startZeroChar, int endZeroLine,
        int endZeroChar, String contentOverride) throws IOException {
        syncDocument(file, languageId, contentOverride);
        List<JsonNode> cached = cachedDiagnostics(file);
        List<JsonNode> matchingDiags = new ArrayList<>();
        if (cached != null) {
            for (JsonNode diag : cached) {
                int diagLine = diag.path("range").path("start").path("line").asInt(-1);
                if (diagLine >= startZeroLine - 1 && diagLine <= endZeroLine + 1) {
                    matchingDiags.add(diag);
                }
            }
        }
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

    public JsonNode documentSymbols(Path file, String languageId) throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/documentSymbol",
            Map.of("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString())));
    }

    /** LSP 3.17 {@code workspace/symbol}：按查询串在整个工作区里找符号。 */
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

    /** LSP 3.17 {@code textDocument/prepareCallHierarchy}：取当前位置的调用层次条目。 */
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

    /** 返回最近收到的 publishDiagnostics；如文档有变化或尚未推送，给服务器极短窗口（最多 300ms）回报。 */
    public List<JsonNode> diagnostics(Path file, String languageId) throws IOException {
        return diagnostics(file, languageId, null, Duration.ofMillis(300)).orElse(List.of());
    }

    public Optional<List<JsonNode>> diagnostics(Path file, String languageId, Duration waitBudget) throws IOException {
        return diagnostics(file, languageId, null, waitBudget);
    }

    /**
     * 同步文档（支持未保存草稿）并等待服务器推送对应最新版本的 {@code publishDiagnostics}。
     * 若文档未变更且已有缓存快照则 0ms 返回；若文档刚发生变更但预算内未收到新推送，返回 {@link Optional#empty()}，
     * 绝不将编辑前的陈旧快照冒充新诊断返回。
     */
    public Optional<List<JsonNode>> diagnostics(Path file, String languageId, String contentOverride,
        Duration waitBudget) throws IOException {
        return diagnostics.diagnostics(file, languageId, contentOverride, waitBudget);
    }

    private static Map<String, Object> positionParams(Path file, int zeroBasedLine, int zeroBasedCharacter) {
        return Map.of("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()), "position",
            Map.of("line", Math.max(0, zeroBasedLine), "character", Math.max(0, zeroBasedCharacter)));
    }

    JsonNode request(String method, Object params) throws IOException {
        return request(method, params, timeout);
    }

    /** 带显式超时的请求：Pull 诊断必须遵守调用方预算，不能一律等默认 10s。 */
    JsonNode request(String method, Object params, Duration requestTimeout) throws IOException {
        Checks.isTrue(isAlive(), () -> new IOException("LSP 服务器已退出"));
        int id = idSeq.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        try {
            writeMessage(message);
            JsonNode response = future.get(Math.max(1L, requestTimeout.toMillis()), TimeUnit.MILLISECONDS);
            if (response.has("error") && !response.get("error").isNull()) {
                JsonNode err = response.get("error");
                String msg = err.has("message") ? err.get("message").asText() : err.toString();
                throw new LspRequestException(err.path("code").asInt(0), "LSP 请求失败（" + method + "）：" + msg);
            }
            return response.get("result");
        } catch (TimeoutException e) {
            pending.remove(id);
            cancelQuietly(id);
            throw new IOException("LSP 请求超时（" + method + "，" + requestTimeout.toMillis() + "ms）", e);
        } catch (InterruptedException e) {
            pending.remove(id);
            Thread.currentThread().interrupt();
            throw new IOException("LSP 请求被中断（" + method + "）", e);
        } catch (ExecutionException e) {
            pending.remove(id);
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("LSP 请求异常（" + method + "）：" + (cause == null ? e.getMessage() : cause.getMessage()),
                cause);
        }
    }

    private void cancelQuietly(int id) {
        try {
            notify("$/cancelRequest", Map.of("id", id));
        } catch (IOException ignored) {
            // 连接已断开，取消通知发不出去也没有意义
        }
    }

    /** JSON-RPC 错误响应：调用方按 code 决定降级（-32601 方法不存在、-32802 服务端取消）。 */
    static final class LspRequestException extends IOException {
        static final int METHOD_NOT_FOUND = -32601;
        static final int SERVER_CANCELLED = -32802;
        private final int code;

        LspRequestException(int code, String message) {
            super(message);
            this.code = code;
        }

        int code() {
            return code;
        }
    }

    void notify(String method, Object params) throws IOException {
        Checks.isTrue(isAlive(), () -> new IOException("LSP 服务器已退出"));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        writeMessage(message);
    }

    private void writeMessage(Map<String, Object> payload) throws IOException {
        byte[] body = mapper.writeValueAsBytes(payload);
        byte[] header = ("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (writeLock) {
            output.write(header);
            output.write(body);
            output.flush();
        }
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                int contentLength = readContentLength();
                if (contentLength < 0) {
                    break;
                }
                Checks.isTrue(contentLength <= MAX_FRAME_BYTES, () -> new IOException("LSP 消息体超过上限：" + contentLength));
                byte[] body = input.readNBytes(contentLength);
                if (body.length < contentLength) {
                    break;
                }
                JsonNode node = mapper.readTree(body);
                dispatchIncoming(node);
            }
        } catch (IOException | RuntimeException e) {
            failAllPending(new IOException("LSP 传输连接关闭：" + e.getMessage(), e));
        } finally {
            readerStopped.set(true);
            diagnostics.wakeAll();
            failAllPending(new IOException("LSP 服务器连接已结束"));
        }
    }

    private int readContentLength() throws IOException {
        int contentLength = -1;
        while (true) {
            String line = readHeaderLine();
            if (line == null) {
                return -1;
            }
            if (line.isEmpty()) {
                if (contentLength >= 0) {
                    return contentLength;
                }
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                if ("content-length".equals(key)) {
                    contentLength = Integer.parseInt(line.substring(colon + 1).strip());
                }
            }
        }
    }

    private String readHeaderLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\n') {
                byte[] raw = buf.toByteArray();
                int len = raw.length;
                if (len > 0 && raw[len - 1] == '\r') {
                    len--;
                }
                return new String(raw, 0, len, StandardCharsets.US_ASCII);
            }
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.US_ASCII);
    }

    private void dispatchIncoming(JsonNode message) {
        if (message == null || !message.isObject()) {
            return;
        }
        boolean hasId = message.has("id") && !message.get("id").isNull();
        boolean hasMethod = message.has("method") && message.get("method").isTextual();
        if (hasId && !hasMethod) {
            int id = message.get("id").asInt(-1);
            CompletableFuture<JsonNode> waiter = pending.remove(id);
            if (waiter != null) {
                waiter.complete(message);
            }
            return;
        }
        if (hasMethod) {
            String method = message.get("method").asText();
            if ("textDocument/publishDiagnostics".equals(method)) {
                JsonNode params = message.get("params");
                if (params != null && params.has("uri")) {
                    String uri = params.get("uri").asText("");
                    List<JsonNode> items = new ArrayList<>();
                    JsonNode diags = params.get("diagnostics");
                    if (diags != null && diags.isArray()) {
                        for (JsonNode d : diags) {
                            items.add(d);
                        }
                    }
                    JsonNode versionNode = params.get("version");
                    Integer docVersion =
                        versionNode != null && versionNode.isIntegralNumber() ? versionNode.asInt() : null;
                    diagnostics.published(LspClientIo.canonicalUriKey(uri), docVersion, items);
                }
                return;
            }
            // 服务端主动发来的请求（如 workspace/configuration、client/registerCapability）必须及时应答，否则服务器阻塞
            if (hasId) {
                try {
                    writeMessage(LspServerReplies.reply(message, method, workspace));
                } catch (IOException ignored) {
                    // 连接已断开
                }
            }
        }
    }

    private void failAllPending(IOException cause) {
        for (Map.Entry<Integer, CompletableFuture<JsonNode>> entry : pending.entrySet()) {
            CompletableFuture<JsonNode> removed = pending.remove(entry.getKey());
            if (removed != null) {
                removed.completeExceptionally(cause);
            }
        }
    }

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        try {
            if (isAlive()) {
                sendShutdownQuietly();
                writeMessage(Map.of("jsonrpc", "2.0", "method", "exit"));
            }
        } catch (IOException error) {
            LOGGER.debug("关闭 LSP 客户端发送退出帧时连接已关闭: {}", error.getMessage());
        } finally {
            closed.set(true);
        }
        LspClientIo.closeQuietly(output);
        LspClientIo.closeQuietly(input);
        if (process != null) {
            ProcessSupport.terminate(process);
        }
        readerThread.interrupt();
        diagnostics.wakeAll();
        failAllPending(new IOException("LSP 客户端已关闭"));
    }

    private void sendShutdownQuietly() {
        int id = idSeq.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            writeMessage(Map.of("jsonrpc", "2.0", "id", id, "method", "shutdown"));
            future.get(250, TimeUnit.MILLISECONDS);
        } catch (IOException | TimeoutException | ExecutionException error) {
            LOGGER.debug("LSP shutdown 握手未完成，直接发送 exit: {}", error.getMessage());
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            pending.remove(id);
        }
    }
}
