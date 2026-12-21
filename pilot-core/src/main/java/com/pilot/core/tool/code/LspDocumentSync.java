package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

import com.pilot.core.util.Sha256;

/**
 * 已打开文档的版本管理与生命周期通知（LSP 3.17）。
 *
 * <p>协议要求 {@code didSave} 只能发给已经 {@code didOpen} 的文档，且保存前必须先把磁盘内容同步到服务端
 * （{@code didChange}），否则服务器会在旧 buffer 上跑保存检查；文件被删除时要先 {@code didClose} 再用
 * {@code FileChangeType.Deleted} 通知，不能按「修改」处理。
 */
final class LspDocumentSync {
    static final int FILE_CREATED = 1;
    static final int FILE_CHANGED = 2;
    static final int FILE_DELETED = 3;

    @FunctionalInterface
    interface Notifier {
        void notify(String method, Object params) throws IOException;
    }

    private record DocumentState(int version, String contentHash, long syncedSeq) {
    }

    /** 一次文档同步的基线：诊断快照必须比它新、且版本不低于它才算「改动之后」。 */
    record SyncState(int version, long baselineSeq, String uriKey) {
    }

    private final ConcurrentMap<String, DocumentState> openedDocuments = new ConcurrentHashMap<>();
    /** 词法 URI（不解析软链）：文件被删除后仍能识别「这个文档曾经打开过」。 */
    private final Set<String> openedLexicalUris = ConcurrentHashMap.newKeySet();
    private final Object lock = new Object();
    private final Notifier notifier;
    private final LongSupplier diagnosticSequence;

    LspDocumentSync(Notifier notifier, LongSupplier diagnosticSequence) {
        this.notifier = notifier;
        this.diagnosticSequence = diagnosticSequence;
    }

    void syncDocument(Path file, String languageId) throws IOException {
        syncTracked(file, languageId, null);
    }

    void syncDocument(Path file, String languageId, String contentOverride) throws IOException {
        syncTracked(file, languageId, contentOverride);
    }

    /** 加锁防止并发首次访问重复发送 {@code didOpen}。 */
    SyncState syncTracked(Path file, String languageId, String contentOverride) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        String uri = normalized.toUri().toString();
        String uriKey = LspClientIo.canonicalUriKey(uri);
        synchronized (lock) {
            String text =
                contentOverride != null ? contentOverride : Files.readString(normalized, StandardCharsets.UTF_8);
            String hash = Sha256.hex(text.getBytes(StandardCharsets.UTF_8));
            DocumentState previous = openedDocuments.get(uriKey);
            if (previous == null) {
                long baselineSeq = diagnosticSequence.getAsLong();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("uri", uri);
                item.put("languageId", languageId);
                item.put("version", 1);
                item.put("text", text);
                notifier.notify("textDocument/didOpen", Map.of("textDocument", item));
                openedDocuments.put(uriKey, new DocumentState(1, hash, baselineSeq));
                openedLexicalUris.add(LspClientIo.lexicalUriKey(uri));
                return new SyncState(1, baselineSeq, uriKey);
            }
            if (previous.contentHash().equals(hash)) {
                return new SyncState(previous.version(), previous.syncedSeq(), uriKey);
            }
            long baselineSeq = diagnosticSequence.getAsLong();
            int nextVersion = previous.version() + 1;
            Map<String, Object> docId = Map.of("uri", uri, "version", nextVersion);
            notifier.notify("textDocument/didChange",
                Map.of("textDocument", docId, "contentChanges", List.of(Map.of("text", text))));
            openedDocuments.put(uriKey, new DocumentState(nextVersion, hash, baselineSeq));
            return new SyncState(nextVersion, baselineSeq, uriKey);
        }
    }

    void didSave(Path file, String text) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        Map<String, Object> doc = Map.of("uri", uri);
        notifier.notify("textDocument/didSave",
            text == null ? Map.of("textDocument", doc) : Map.of("textDocument", doc, "text", text));
    }

    void didChangeWatchedFiles(Path file, int changeType) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        notifier.notify("workspace/didChangeWatchedFiles",
            Map.of("changes", List.of(Map.of("uri", uri, "type", changeType))));
    }

    void didChangeWatchedFiles(Path file) throws IOException {
        didChangeWatchedFiles(file, FILE_CHANGED);
    }

    boolean isDocumentOpen(Path file) {
        if (file == null) {
            return false;
        }
        return openedLexicalUris
            .contains(LspClientIo.lexicalUriKey(file.toAbsolutePath().normalize().toUri().toString()));
    }

    void didClose(Path file) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        synchronized (lock) {
            openedDocuments.remove(LspClientIo.canonicalUriKey(uri));
            openedLexicalUris.remove(LspClientIo.lexicalUriKey(uri));
        }
        notifier.notify("textDocument/didClose", Map.of("textDocument", Map.of("uri", uri)));
    }
}
