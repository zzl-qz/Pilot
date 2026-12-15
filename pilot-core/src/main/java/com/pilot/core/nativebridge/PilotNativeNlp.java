package com.pilot.core.nativebridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import tools.jackson.databind.JsonNode;

/**
 * 进程内 Rust NLP 能力桥接：{@code tiktoken-rs} 精确 BPE Token 计数与多语种（含 CJK 二元组）Okapi BM25 排序。
 */
public final class PilotNativeNlp {
    public record Bm25Doc(String id, String title, String body) {
    }

    public record Bm25Hit(String id, double score) {
    }

    private PilotNativeNlp() {
    }

    /** 精确计算单段文本的 BPE Token 数量（默认 {@code o200k_base}）。 */
    public static OptionalInt countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return OptionalInt.of(0);
        }
        if (!PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.count_tokens", Map.of("text", text));
        if (data.isEmpty()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(Math.max(0, data.get().path("tokens").asInt(0)));
    }

    /** 单次 FFM 批量计算多段文本的精确 BPE Token 总数，降低跨边界调用频次。 */
    public static OptionalInt countTokensBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return OptionalInt.of(0);
        }
        if (!PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.count_tokens_batch", Map.of("texts", texts));
        if (data.isEmpty()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(Math.max(0, data.get().path("total").asInt(0)));
    }

    /** 使用 Okapi BM25（支持中英文混合分词与驼峰拆分）对候选文档列表进行相关性排序。 */
    public static Optional<List<Bm25Hit>> bm25Rank(String query, List<Bm25Doc> docs, int limit) {
        if (query == null || query.isBlank() || docs == null || docs.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        List<Map<String, String>> wireDocs = new ArrayList<>(docs.size());
        for (Bm25Doc doc : docs) {
            if (doc == null || doc.id() == null || doc.id().isBlank()) {
                continue;
            }
            wireDocs.add(Map.of("id", doc.id(), "title", doc.title() == null ? "" : doc.title(), "body",
                doc.body() == null ? "" : doc.body()));
        }
        if (wireDocs.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("query", query);
        req.put("documents", wireDocs);
        req.put("limit", Math.max(1, limit));
        return PilotNativeLibrary.call("nlp.bm25_rank", req).map(data -> {
            List<Bm25Hit> hits = new ArrayList<>();
            JsonNode arr = data.path("hits");
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    hits.add(new Bm25Hit(n.path("id").asString(""), n.path("score").asDouble(0.0)));
                }
            }
            return List.copyOf(hits);
        });
    }
}
