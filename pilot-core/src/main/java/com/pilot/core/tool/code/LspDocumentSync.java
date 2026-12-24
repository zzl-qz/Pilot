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

import lombok.Getter;

/**
 * 已打开文档的版本管理与生命周期通知（LSP 3.17）：严格遵守 didOpen -> didChange -> didSave 与 didClose 顺序
 */
class LspDocumentSync {

    static final int FILE_CREATED = 1; // LSP FileChangeType.Created
    static final int FILE_CHANGED = 2; // LSP FileChangeType.Changed
    static final int FILE_DELETED = 3; // LSP FileChangeType.Deleted

    @FunctionalInterface
    interface Notifier {
        void notify(String method, Object params) throws IOException;
    }

    @Getter
    private static class DocumentState {
        private final int version; // 已同步至服务端的文档版本号
        private final String contentHash; // 上次同步文本的 SHA-256 摘要
        private final long syncedSeq; // 同步前记录的诊断基线序号

        private DocumentState(int version, String contentHash, long syncedSeq) {
            this.version = version;
            this.contentHash = contentHash;
            this.syncedSeq = syncedSeq;
        }
    }

    /**
     * 单次文档同步基线：诊断快照必须比 baselineSeq 新且版本不低于 version 才算“改动之后”
     */
    @Getter
    static class SyncState {
        private final int version; // 当前同步后的文档版本号
        private final long baselineSeq; // 本次同步对应的诊断序号基线
        private final String uriKey; // 规范化后的文档 URI 键

        SyncState(int version, long baselineSeq, String uriKey) {
            this.version = version;
            this.baselineSeq = baselineSeq;
            this.uriKey = uriKey;
        }
    }

    private final ConcurrentMap<String, DocumentState> openedDocuments = new ConcurrentHashMap<>(); // 规范化 URI 对应的已打开文档状态
    private final Set<String> openedLexicalUris = ConcurrentHashMap.newKeySet(); // 词法 URI 集合（文件删除后仍可判定曾打开）
    private final Object lock = new Object(); // 防止并发首次访问重复发送 didOpen 的互斥锁
    private final Notifier notifier; // 底层 JSON-RPC 通知发送器
    private final LongSupplier diagnosticSequence; // 当前诊断到达序号探针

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

    /**
     * 加锁同步文档内容并在必要时发送 didOpen 或 didChange，返回对应诊断新鲜度基线
     */
    SyncState syncTracked(Path file, String languageId, String contentOverride) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        String uri = normalized.toUri().toString();
        String uriKey = LspClientIo.canonicalUriKey(uri);
        synchronized (lock) {
            // 优先使用未保存草稿内容，否则读盘并算 SHA-256 用来判断文本是否真的变了
            String text =
                contentOverride != null ? contentOverride : Files.readString(normalized, StandardCharsets.UTF_8);
            String hash = Sha256.hex(text.getBytes(StandardCharsets.UTF_8));
            DocumentState previous = openedDocuments.get(uriKey);

            // 1. 首次打开该文档：必须先记下当前诊断序号，再发 didOpen（version=1），顺序不能反，否则早到的推送会被当旧快照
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

            // 2. 内容哈希没变说明无需再推 didChange，直接沿用上次版本与基线
            if (previous.getContentHash().equals(hash)) {
                return new SyncState(previous.getVersion(), previous.getSyncedSeq(), uriKey);
            }

            // 3. 内容已变：先锁基线序号、版本号 +1，再发全量 didChange 更新服务端内存缓冲
            long baselineSeq = diagnosticSequence.getAsLong();
            int nextVersion = previous.getVersion() + 1;
            Map<String, Object> docId = Map.of("uri", uri, "version", nextVersion);
            notifier.notify("textDocument/didChange",
                Map.of("textDocument", docId, "contentChanges", List.of(Map.of("text", text))));
            openedDocuments.put(uriKey, new DocumentState(nextVersion, hash, baselineSeq));
            return new SyncState(nextVersion, baselineSeq, uriKey);
        }
    }

    /** 发送 textDocument/didSave 通知，触发依赖保存事件才重算诊断的语言服务器 */
    void didSave(Path file, String text) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        Map<String, Object> doc = Map.of("uri", uri);
        notifier.notify("textDocument/didSave",
            text == null ? Map.of("textDocument", doc) : Map.of("textDocument", doc, "text", text));
    }

    /** 发送 workspace/didChangeWatchedFiles 通知外部磁盘改动（新建/修改/删除） */
    void didChangeWatchedFiles(Path file, int changeType) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        notifier.notify("workspace/didChangeWatchedFiles",
            Map.of("changes", List.of(Map.of("uri", uri, "type", changeType))));
    }

    void didChangeWatchedFiles(Path file) throws IOException {
        didChangeWatchedFiles(file, FILE_CHANGED);
    }

    /** 判断文件是否已 didOpen（查词法 URI 集合，文件刚被删掉也能正确认出） */
    boolean isDocumentOpen(Path file) {
        if (file == null) {
            return false;
        }
        return openedLexicalUris
            .contains(LspClientIo.lexicalUriKey(file.toAbsolutePath().normalize().toUri().toString()));
    }

    /** 先从本地打开记录里摘除，再通知服务端 textDocument/didClose 释放文档缓存 */
    void didClose(Path file) throws IOException {
        String uri = file.toAbsolutePath().normalize().toUri().toString();
        synchronized (lock) {
            openedDocuments.remove(LspClientIo.canonicalUriKey(uri));
            openedLexicalUris.remove(LspClientIo.lexicalUriKey(uri));
        }
        notifier.notify("textDocument/didClose", Map.of("textDocument", Map.of("uri", uri)));
    }
}
