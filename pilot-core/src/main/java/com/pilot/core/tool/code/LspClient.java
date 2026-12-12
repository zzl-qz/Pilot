package com.pilot.core.tool.code;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
import java.util.concurrent.atomic.AtomicLong;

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
    private final AtomicLong diagnosticSeq = new AtomicLong(0);
    private final ConcurrentMap<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DocumentState> openedDocuments = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DiagnosticSnapshot> diagnosticsByUri = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final Object docSyncLock = new Object();
    private final Object diagnosticMonitor = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private final AtomicBoolean readerStopped = new AtomicBoolean(false);
    private final Thread readerThread;

    private record DocumentState(int version, String contentHash, long syncedSeq) {
    }

    private record DiagnosticSnapshot(long seq, Integer docVersion, List<JsonNode> items) {
    }

    private record SyncState(int version, long baselineSeq, String uriKey) {
    }

    public static LspClient startProcess(Path workspace, List<String> command, Duration timeout) throws IOException {
        Objects.requireNonNull(workspace, "workspace must not be null");
        Checks.isTrue(command != null && !command.isEmpty(),
            () -> new IllegalArgumentException("LSP command must not be empty"));
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        Process process = builder.start();
        // 持续排空 stderr，防止子进程写满缓冲区卡死
        Thread.ofVirtual().name("lsp-stderr-drain").start(() -> LspClientIo.drainQuietly(process.getErrorStream()));
        LspClient client = new LspClient(workspace, process, process.getInputStream(), process.getOutputStream(),
            timeout == null ? DEFAULT_TIMEOUT : timeout);
        try {
            client.initialize();
            return client;
        } catch (IOException | RuntimeException e) {
            client.close();
            throw e;
        }
    }

    /** 供测试注入内存管道流，不依赖外部真实语言服务器二进制。 */
    static LspClient connectStreams(Path workspace, InputStream in, OutputStream out, Duration timeout)
        throws IOException {
        LspClient client = new LspClient(workspace, null, in, out, timeout == null ? DEFAULT_TIMEOUT : timeout);
        try {
            client.initialize();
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

    private void initialize() throws IOException {
        String rootUri = workspace.toUri().toString();
        Map<String,
            Object> capabilities = Map.of("textDocument",
                Map.of("definition", Map.of("linkSupport", true), "references", Map.of(), "hover",
                    Map.of("contentFormat", List.of("markdown", "plaintext")), "documentSymbol",
                    Map.of("hierarchicalDocumentSymbolSupport", true), "publishDiagnostics", Map.of()));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("processId", ProcessHandle.current().pid());
        params.put("rootUri", rootUri);
        params.put("rootPath", workspace.toString());
        params.put("capabilities", capabilities);
        params.put("workspaceFolders", List.of(Map.of("uri", rootUri, "name",
            workspace.getFileName() == null ? "workspace" : workspace.getFileName().toString())));
        request("initialize", params);
        notify("initialized", Map.of());
    }

    /** 按需向服务器打开或刷新文档内容，使定位与诊断基于磁盘最新代码。加锁防止并发首次访问重复发送 didOpen。 */
    public void syncDocument(Path file, String languageId) throws IOException {
        syncDocumentTracked(file, languageId, null);
    }

    /** 同步未保存的编辑器草稿到语言服务器，支持实时输入态诊断、悬停与快速修复。 */
    public void syncDocument(Path file, String languageId, String contentOverride) throws IOException {
        syncDocumentTracked(file, languageId, contentOverride);
    }

    private SyncState syncDocumentTracked(Path file, String languageId, String contentOverride) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        String uri = normalized.toUri().toString();
        String uriKey = LspClientIo.canonicalUriKey(uri);
        synchronized (docSyncLock) {
            String text =
                contentOverride != null ? contentOverride : Files.readString(normalized, StandardCharsets.UTF_8);
            String hash = Integer.toHexString(text.hashCode()) + ":" + text.length();
            DocumentState previous = openedDocuments.get(uriKey);
            if (previous == null) {
                long baselineSeq = diagnosticSeq.get();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("uri", uri);
                item.put("languageId", languageId);
                item.put("version", 1);
                item.put("text", text);
                notify("textDocument/didOpen", Map.of("textDocument", item));
                openedDocuments.put(uriKey, new DocumentState(1, hash, baselineSeq));
                return new SyncState(1, baselineSeq, uriKey);
            }
            if (previous.contentHash().equals(hash)) {
                return new SyncState(previous.version(), previous.syncedSeq(), uriKey);
            }
            long baselineSeq = diagnosticSeq.get();
            int nextVersion = previous.version() + 1;
            Map<String, Object> docId = Map.of("uri", uri, "version", nextVersion);
            notify("textDocument/didChange",
                Map.of("textDocument", docId, "contentChanges", List.of(Map.of("text", text))));
            openedDocuments.put(uriKey, new DocumentState(nextVersion, hash, baselineSeq));
            return new SyncState(nextVersion, baselineSeq, uriKey);
        }
    }

    /** 通知语言服务器文档已落盘保存（触发增量重新校验）。 */
    public void didSave(Path file, String text) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        Map<String, Object> doc = Map.of("uri", uri);
        notify("textDocument/didSave",
            text == null ? Map.of("textDocument", doc) : Map.of("textDocument", doc, "text", text));
    }

    /** 通知语言服务器文档已关闭并清理客户端打开状态。 */
    public void didClose(Path file) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        synchronized (docSyncLock) {
            openedDocuments.remove(LspClientIo.canonicalUriKey(uri));
        }
        notify("textDocument/didClose", Map.of("textDocument", Map.of("uri", uri)));
    }

    /** 0ms 读取最近已缓存的 publishDiagnostics 快照；尚未收到该文件诊断时返回 {@code null}。 */
    public List<JsonNode> cachedDiagnostics(Path file) {
        if (file == null) {
            return null;
        }
        String uriKey = LspClientIo.canonicalUriKey(file.toAbsolutePath().normalize().toUri().toString());
        DiagnosticSnapshot snapshot = diagnosticsByUri.get(uriKey);
        return snapshot == null ? null : snapshot.items();
    }

    public JsonNode definition(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter)
        throws IOException {
        syncDocument(file, languageId);
        return request("textDocument/definition", positionParams(file, zeroBasedLine, zeroBasedCharacter));
    }

    public JsonNode references(Path file, String languageId, int zeroBasedLine, int zeroBasedCharacter,
        boolean includeDeclaration) throws IOException {
        syncDocument(file, languageId);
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
        SyncState sync = syncDocumentTracked(file, languageId, contentOverride);
        DiagnosticSnapshot existing = diagnosticsByUri.get(sync.uriKey());
        if (isFreshDiagnostic(existing, sync)) {
            return Optional.of(existing.items());
        }
        long budgetMillis = waitBudget == null ? 300L : Math.max(0L, waitBudget.toMillis());
        if (budgetMillis == 0L) {
            return Optional.empty();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        synchronized (diagnosticMonitor) {
            while (isAlive()) {
                DiagnosticSnapshot current = diagnosticsByUri.get(sync.uriKey());
                if (isFreshDiagnostic(current, sync)) {
                    return Optional.of(current.items());
                }
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                try {
                    diagnosticMonitor.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        DiagnosticSnapshot latest = diagnosticsByUri.get(sync.uriKey());
        return isFreshDiagnostic(latest, sync) ? Optional.of(latest.items()) : Optional.empty();
    }

    private static boolean isFreshDiagnostic(DiagnosticSnapshot snapshot, SyncState sync) {
        if (snapshot == null) {
            return false;
        }
        return snapshot.seq() > sync.baselineSeq()
            && (snapshot.docVersion() == null || snapshot.docVersion() >= sync.version());
    }

    private static Map<String, Object> positionParams(Path file, int zeroBasedLine, int zeroBasedCharacter) {
        return Map.of("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()), "position",
            Map.of("line", Math.max(0, zeroBasedLine), "character", Math.max(0, zeroBasedCharacter)));
    }

    JsonNode request(String method, Object params) throws IOException {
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
            JsonNode response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.has("error") && !response.get("error").isNull()) {
                JsonNode err = response.get("error");
                String msg = err.has("message") ? err.get("message").asText() : err.toString();
                throw new IOException("LSP 请求失败（" + method + "）：" + msg);
            }
            return response.get("result");
        } catch (TimeoutException e) {
            pending.remove(id);
            throw new IOException("LSP 请求超时（" + method + "，" + timeout.toSeconds() + "s）", e);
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
            synchronized (diagnosticMonitor) {
                diagnosticMonitor.notifyAll();
            }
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
                    long seq = diagnosticSeq.incrementAndGet();
                    diagnosticsByUri.put(LspClientIo.canonicalUriKey(uri),
                        new DiagnosticSnapshot(seq, docVersion, List.copyOf(items)));
                    synchronized (diagnosticMonitor) {
                        diagnosticMonitor.notifyAll();
                    }
                }
                return;
            }
            // 服务端主动发来的请求（如 workspace/configuration、client/registerCapability）回复空成功避免阻塞
            if (hasId) {
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("jsonrpc", "2.0");
                reply.put("id", message.get("id"));
                reply.put("result", null);
                try {
                    writeMessage(reply);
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
        synchronized (diagnosticMonitor) {
            diagnosticMonitor.notifyAll();
        }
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
