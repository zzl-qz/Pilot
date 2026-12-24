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

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * 诊断统一出口：收敛服务端推送的 publishDiagnostics 快照与 LSP 3.17 textDocument/diagnostic 拉取，
 * 让调用方统一获取最新诊断且不误用编辑前陈旧快照
 */
class LspDiagnostics {

    private static final Duration DEFAULT_WAIT = Duration.ofMillis(300); // 默认等待推送或拉取预算

    @Getter
    private static class Snapshot {
        private final long seq; // 诊断快照单调递增序号
        private final Integer docVersion; // 关联文档版本号（服务端未回报时为 null）
        private final List<JsonNode> items; // 不可变诊断条目列表
        private final String resultId; // Pull 诊断服务端返回的增量 resultId

        private Snapshot(long seq, Integer docVersion, List<JsonNode> items, String resultId) {
            this.seq = seq;
            this.docVersion = docVersion;
            this.items = items;
            this.resultId = resultId;
        }
    }

    private final LspClient client; // 所属 LSP 客户端
    private final Map<String, Snapshot> byUri = new ConcurrentHashMap<>(); // 规范化 URI 对应的最新诊断快照
    private final AtomicLong sequence = new AtomicLong(); // 诊断到达序号计数器
    private volatile boolean pullUnavailable; // 服务端明确回报 -32601 后，本次连接不再尝试 pull 诊断

    LspDiagnostics(LspClient client) {
        this.client = client;
    }

    /**
     * 读循环收到 publishDiagnostics 时写入快照，并唤醒正在等待该文件的调用方
     */
    synchronized void published(String uriKey, Integer docVersion, List<JsonNode> items) {
        byUri.put(uriKey, new Snapshot(sequence.incrementAndGet(), docVersion, List.copyOf(items), null));
        notifyAll();
    }

    /**
     * 0ms 读取最近快照；尚未收到该文件诊断时返回 null
     */
    List<JsonNode> cachedOrNull(String uriKey) {
        Snapshot snapshot = byUri.get(uriKey);
        return snapshot == null ? null : snapshot.getItems();
    }

    /**
     * 同步文档前取当前序号作为基线：只有比它新的快照才算“改动之后”
     */
    long currentSequence() {
        return sequence.get();
    }

    /**
     * 连接结束或关闭时唤醒所有等待者，避免诊断等待被挂到超时
     */
    synchronized void wakeAll() {
        notifyAll();
    }

    /**
     * 同步文档（支持未保存草稿）后获取最新诊断：支持 pull 的服务器直接拉取，否则等待对应版本推送；
     * 预算内未拿到新诊断时返回 empty，绝不把编辑前的陈旧快照冒充新诊断
     */
    Optional<List<JsonNode>> diagnostics(Path file, String languageId, String contentOverride, Duration waitBudget)
        throws IOException {
        LspDocumentSync.SyncState sync = client.documents().syncTracked(file, languageId, contentOverride);
        if (!client.supportsPullDiagnostics() || pullUnavailable) return awaitPush(sync, waitBudget);
        Optional<List<JsonNode>> pulled = pull(file, sync, waitBudget);
        // -32601：服务端不认 pull 诊断，本次连接内退回 push 等待
        return pullUnavailable ? awaitPush(sync, waitBudget) : pulled;
    }

    /**
     * LSP 3.17 textDocument/diagnostic：full 写回缓存并返回，unchanged 沿用缓存（无缓存时返回 empty）
     */
    private Optional<List<JsonNode>> pull(Path file, LspDocumentSync.SyncState sync, Duration waitBudget) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("textDocument", Map.of("uri", file.toAbsolutePath().normalize().toUri().toString()));
        String identifier = providerIdentifier();
        if (identifier != null) {
            params.put("identifier", identifier);
        }
        Snapshot cached = byUri.get(sync.getUriKey());
        if (cached != null && cached.getResultId() != null) {
            params.put("previousResultId", cached.getResultId());
        }
        JsonNode report;
        try {
            report = client.request("textDocument/diagnostic", params, pullBudget(waitBudget));
        } catch (LspClient.LspRequestException error) {
            if (error.getCode() == LspClient.LspRequestException.METHOD_NOT_FOUND) {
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
            return cached == null ? Optional.empty() : Optional.of(cached.getItems());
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
            byUri.put(sync.getUriKey(),
                new Snapshot(sequence.incrementAndGet(), sync.getVersion(), snapshotItems, text(report, "resultId")));
            notifyAll();
        }
        return Optional.of(snapshotItems);
    }

    /** 在预算时间内等待服务端推送比同步基线更新的 publishDiagnostics；预算耗尽或断连返回 empty */
    private Optional<List<JsonNode>> awaitPush(LspDocumentSync.SyncState sync, Duration waitBudget) {
        // 先快检一次，如果推送已经抢在等待前到达直接返回
        Snapshot existing = byUri.get(sync.getUriKey());
        if (isFresh(existing, sync)) {
            return Optional.of(existing.getItems());
        }
        long budgetMillis = waitBudget == null ? DEFAULT_WAIT.toMillis() : Math.max(0L, waitBudget.toMillis());
        if (budgetMillis == 0L) {
            return Optional.empty();
        }

        // 在截止时间前循环 wait，每次被 publishDiagnostics 或断连 wakeAll 唤醒后重检新鲜度
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        synchronized (this) {
            while (client.isAlive()) {
                Snapshot current = byUri.get(sync.getUriKey());
                if (isFresh(current, sync)) {
                    return Optional.of(current.getItems());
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

        // 退出循环后再兜底检查一次最新快照，避免刚好在超时边界写入的诊断漏掉
        Snapshot latest = byUri.get(sync.getUriKey());
        return isFresh(latest, sync) ? Optional.of(latest.getItems()) : Optional.empty();
    }

    private static Duration pullBudget(Duration waitBudget) {
        if (waitBudget == null) {
            return DEFAULT_WAIT;
        }
        return waitBudget.isNegative() || waitBudget.isZero() ? Duration.ofMillis(1) : waitBudget;
    }

    /**
     * 读取服务端在 capability 里提供的诊断标识（多诊断源并存时需原样带回）
     */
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

    /** 判定诊断快照是否新鲜：序号必须晚于本次同步前，且服务端回传了版本号时不能低于本次版本 */
    private static boolean isFresh(Snapshot snapshot, LspDocumentSync.SyncState sync) {
        if (snapshot == null) {
            return false;
        }
        return snapshot.getSeq() > sync.getBaselineSeq()
            && (snapshot.getDocVersion() == null || snapshot.getDocVersion() >= sync.getVersion());
    }
}
