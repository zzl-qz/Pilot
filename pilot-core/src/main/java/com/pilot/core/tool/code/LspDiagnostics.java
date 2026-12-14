package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import tools.jackson.databind.JsonNode;

/**
 * 诊断统一出口：把服务端推送的 {@code publishDiagnostics} 快照与 LSP 3.17 {@code textDocument/diagnostic}
 * 收敛到同一处，调用方只关心「最新诊断」，不必为 push/pull 两种服务器行为分别等待。
 */
final class LspDiagnostics {
    private static final Duration DEFAULT_WAIT = Duration.ofMillis(300);

    private record Snapshot(long seq, Integer docVersion, List<JsonNode> items, String resultId) {
    }

    private final LspClient client;
    private final Map<String, Snapshot> byUri = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    /** 服务端明确回报 -32601 后，本次连接不再尝试 pull，退回 push 等待。 */
    private volatile boolean pullUnavailable;

    LspDiagnostics(LspClient client) {
        this.client = client;
    }

    /** readLoop 收到 publishDiagnostics 时写入快照，并唤醒正在等待该文件的调用方。 */
    synchronized void published(String uriKey, Integer docVersion, List<JsonNode> items) {
        byUri.put(uriKey, new Snapshot(sequence.incrementAndGet(), docVersion, List.copyOf(items), null));
        notifyAll();
    }

    /** 0ms 读取最近快照；尚未收到该文件诊断时返回 {@code null}。 */
    List<JsonNode> cachedOrNull(String uriKey) {
        Snapshot snapshot = byUri.get(uriKey);
        return snapshot == null ? null : snapshot.items();
    }

    /** 同步文档前取当前序号作为基线：只有比它新的快照才算「改动之后」。 */
    long currentSequence() {
        return sequence.get();
    }

    /** 连接结束/关闭时唤醒所有等待者，避免诊断等待被挂到超时。 */
    synchronized void wakeAll() {
        notifyAll();
    }

    /**
     * 同步文档（支持未保存草稿）后取最新诊断：支持 pull 的服务器直接拉取，否则等待对应版本的推送。
     * 预算内没拿到新诊断时返回 {@link Optional#empty()}，绝不把编辑前的陈旧快照冒充新诊断。
     */
    Optional<List<JsonNode>> diagnostics(Path file, String languageId, String contentOverride, Duration waitBudget)
        throws IOException {
        LspDocumentSync.SyncState sync = client.documents().syncTracked(file, languageId, contentOverride);
        if (client.supportsPullDiagnostics() && !pullUnavailable) {
            Optional<List<JsonNode>> pulled = pull(file, sync, waitBudget);
            if (!pullUnavailable) {
                return pulled;
            }
            // -32601：服务端不认 pull 诊断，本次连接内退回 push 等待
        }
        return awaitPush(sync, waitBudget);
    }

    /**
     * LSP 3.17 {@code textDocument/diagnostic}：{@code full} 写回缓存并返回，
     * {@code unchanged} 沿用缓存（没有缓存时返回 empty，不能伪造成空诊断列表）。
     */
    private Optional<List<JsonNode>> pull(Path file, LspDocumentSync.SyncState sync, Duration waitBudget) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()));
        String identifier = providerIdentifier();
        if (identifier != null) {
            params.put("identifier", identifier);
        }
        Snapshot cached = byUri.get(sync.uriKey());
        if (cached != null && cached.resultId() != null) {
            params.put("previousResultId", cached.resultId());
        }
        JsonNode report;
        try {
            report = client.request("textDocument/diagnostic", params, pullBudget(waitBudget));
        } catch (LspClient.LspRequestException error) {
            if (error.code() == LspClient.LspRequestException.METHOD_NOT_FOUND) {
                pullUnavailable = true;
            }
            // -32802（服务端取消）或其它协议错误：本轮没有可用新诊断
            return Optional.empty();
        } catch (IOException error) {
            // 超时或传输失败：不能拿旧快照冒充新诊断
            return Optional.empty();
        }
        String kind = report == null ? "" : report.path("kind").asText("");
        if ("unchanged".equals(kind)) {
            return cached == null ? Optional.empty() : Optional.of(cached.items());
        }
        List<JsonNode> items = new ArrayList<>();
        JsonNode node = report == null ? null : report.get("items");
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                items.add(item);
            }
        }
        List<JsonNode> snapshotItems = List.copyOf(items);
        synchronized (this) {
            byUri.put(sync.uriKey(),
                new Snapshot(sequence.incrementAndGet(), sync.version(), snapshotItems, text(report, "resultId")));
            notifyAll();
        }
        return Optional.of(snapshotItems);
    }

    private Optional<List<JsonNode>> awaitPush(LspDocumentSync.SyncState sync, Duration waitBudget) {
        Snapshot existing = byUri.get(sync.uriKey());
        if (isFresh(existing, sync)) {
            return Optional.of(existing.items());
        }
        long budgetMillis = waitBudget == null ? DEFAULT_WAIT.toMillis() : Math.max(0L, waitBudget.toMillis());
        if (budgetMillis == 0L) {
            return Optional.empty();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        synchronized (this) {
            while (client.isAlive()) {
                Snapshot current = byUri.get(sync.uriKey());
                if (isFresh(current, sync)) {
                    return Optional.of(current.items());
                }
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                try {
                    wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        Snapshot latest = byUri.get(sync.uriKey());
        return isFresh(latest, sync) ? Optional.of(latest.items()) : Optional.empty();
    }

    private static Duration pullBudget(Duration waitBudget) {
        if (waitBudget == null) {
            return DEFAULT_WAIT;
        }
        return waitBudget.isNegative() || waitBudget.isZero() ? Duration.ofMillis(1) : waitBudget;
    }

    /** 服务端在 capability 里给的诊断标识：多套诊断源并存时必须原样带回。 */
    private String providerIdentifier() {
        JsonNode capabilities = client.serverCapabilities();
        JsonNode provider = capabilities == null ? null : capabilities.get("diagnosticProvider");
        JsonNode identifier = provider == null ? null : provider.get("identifier");
        return identifier != null && identifier.isTextual() ? identifier.asText() : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static boolean isFresh(Snapshot snapshot, LspDocumentSync.SyncState sync) {
        if (snapshot == null) {
            return false;
        }
        return snapshot.seq() > sync.baselineSeq()
            && (snapshot.docVersion() == null || snapshot.docVersion() >= sync.version());
    }
}
