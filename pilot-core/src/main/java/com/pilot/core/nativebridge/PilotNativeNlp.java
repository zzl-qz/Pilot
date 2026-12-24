package com.pilot.core.nativebridge;

import com.pilot.kit.util.Copies;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * 进程内 Rust NLP 能力桥接：tiktoken-rs 精确 BPE Token 计数、多语种 Okapi BM25 排序，
 * 以及持久化 tantivy 倒排索引与轻量混合语义召回
 */
public final class PilotNativeNlp {

    public record Bm25Doc(String id, String title, String body) {
    }

    public record Bm25Hit(String id, double score) {
    }

    public record IndexDoc(String id, String title, String body, String tags, String updatedAt) {

        public IndexDoc(String id, String title, String body) {
            this(id, title, body, "", "");
        }
    }

    public record HybridHit(String id, double score, double bm25Score, double semanticScore, String title,
                            String tags) {
    }

    private PilotNativeNlp() {
    }

    /**
     * 精确计算单段文本的 BPE Token 数量（默认 o200k_base）
     */
    public static OptionalInt countTokens(String text) {
        return countTokens(text, null);
    }

    /**
     * 按指定 BPE 编码（o200k_base 或 cl100k_base）精确计算单段文本的 Token 数量
     */
    public static OptionalInt countTokens(String text, String encoding) {
        if (text == null || text.isEmpty()) {
            return OptionalInt.of(0);
        }
        if (!PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }

        // 未指定编码时由 Rust 侧默认走 o200k_base，原生失败返回空供上层估算回退
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("text", text);
        if (encoding != null && !encoding.isBlank()) {
            req.put("encoding", encoding);
        }
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.count_tokens", req);
        if (data.isEmpty()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(Math.max(0, data.get().path("tokens").asInt(0)));
    }

    /**
     * 单次 FFM 批量计算多段文本的精确 BPE Token 总数，降低跨边界调用频次
     */
    public static OptionalInt countTokensBatch(List<String> texts) {
        return countTokensBatch(texts, null);
    }

    /**
     * 按指定 BPE 编码批量计算多段文本的精确 Token 总数
     */
    public static OptionalInt countTokensBatch(List<String> texts, String encoding) {
        if (texts == null || texts.isEmpty()) {
            return OptionalInt.of(0);
        }
        if (!PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }

        // 一次打包多段文本过 FFM 汇总总 token 数，减少高频短消息跨边界开销
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("texts", texts);
        if (encoding != null && !encoding.isBlank()) {
            req.put("encoding", encoding);
        }
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.count_tokens_batch", req);
        if (data.isEmpty()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(Math.max(0, data.get().path("total").asInt(0)));
    }

    /**
     * 使用 Okapi BM25（支持中英文混合分词与驼峰拆分）对候选文档列表进行相关性排序
     */
    public static Optional<List<Bm25Hit>> bm25Rank(String query, List<Bm25Doc> docs, int limit) {
        if (query == null || query.isBlank() || docs == null || docs.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // 过滤掉空 ID 文档并转成扁平 Map 列表，避免序列化无关字段
        List<Map<String, String>> wireDocs = new ArrayList<>(docs.size());
        for (Bm25Doc doc : docs) {
            if (doc == null || doc.id() == null || doc.id().isBlank()) {
                continue;
            }
            wireDocs.add(Map.of(
                    "id", doc.id(),
                    "title", Copies.text(doc.title()),
                    "body", Copies.text(doc.body())));
        }
        if (wireDocs.isEmpty()) {
            return Optional.empty();
        }

        // 交给 Rust 侧打分并解包成 (id, score) 命中列表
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

    /**
     * 向本地持久化 tantivy 索引增量写入或更新文档
     */
    public static OptionalInt indexUpsert(Path indexDir, String namespace, List<IndexDoc> docs) {
        if (indexDir == null || docs == null || docs.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }

        // 清洗有效文档条目，缺字段统一补空串保证 Rust 侧反序列化不报错
        List<Map<String, String>> wireDocs = new ArrayList<>(docs.size());
        for (IndexDoc doc : docs) {
            if (doc == null || doc.id() == null || doc.id().isBlank()) {
                continue;
            }
            wireDocs.add(Map.of(
                    "id", doc.id(),
                    "title", Copies.text(doc.title()),
                    "body", Copies.text(doc.body()),
                    "tags", Copies.text(doc.tags()),
                    "updated_at", Copies.text(doc.updatedAt())));
        }
        if (wireDocs.isEmpty()) {
            return OptionalInt.empty();
        }

        // 归一化索引目录路径并批量写入 tantivy
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("index_dir", indexDir.toAbsolutePath().normalize().toString());
        if (namespace != null && !namespace.isBlank()) {
            req.put("namespace", namespace);
        }
        req.put("documents", wireDocs);
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.index_upsert", req);
        return data.isPresent()
                ? OptionalInt.of(Math.max(0, data.get().path("indexed").asInt(0)))
                : OptionalInt.empty();
    }

    /**
     * 从本地持久化 tantivy 索引删除指定文档 ID
     */
    public static OptionalInt indexDelete(Path indexDir, String namespace, List<String> ids) {
        if (indexDir == null || ids == null || ids.isEmpty() || !PilotNativeLibrary.isAvailable()) {
            return OptionalInt.empty();
        }

        // 按目录与可选命名空间批量删文档，返回实际删除条数
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("index_dir", indexDir.toAbsolutePath().normalize().toString());
        if (namespace != null && !namespace.isBlank()) {
            req.put("namespace", namespace);
        }
        req.put("ids", ids);
        Optional<JsonNode> data = PilotNativeLibrary.call("nlp.index_delete", req);
        return data.isPresent()
                ? OptionalInt.of(Math.max(0, data.get().path("deleted").asInt(0)))
                : OptionalInt.empty();
    }

    /**
     * 在本地持久化 tantivy 索引执行 BM25 + 字符 n-gram/词向量余弦混合检索
     */
    public static Optional<List<HybridHit>> hybridSearch(Path indexDir, String namespace, String query, int limit) {
        return hybridSearch(indexDir, namespace, query, limit, null);
    }

    /**
     * 在本地持久化 tantivy 索引执行带可选标签过滤的混合检索
     */
    public static Optional<List<HybridHit>> hybridSearch(Path indexDir, String namespace, String query, int limit,
                                                         String filterTag) {
        if (indexDir == null || query == null || query.isBlank() || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // 条数夹紧在 [1, 100]，拼入可选命名空间与标签过滤条件后走原生混合召回
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("index_dir", indexDir.toAbsolutePath().normalize().toString());
        if (namespace != null && !namespace.isBlank()) {
            req.put("namespace", namespace);
        }
        req.put("query", query);
        req.put("limit", Math.max(1, Math.min(100, limit)));
        if (filterTag != null && !filterTag.isBlank()) {
            req.put("filter_tag", filterTag);
        }
        return PilotNativeLibrary.call("nlp.hybrid_search", req).map(PilotNativeNlp::parseHybridHits);
    }

    // 把 tantivy 返回的混合召回 JSON 数组解包成 HybridHit 列表
    private static List<HybridHit> parseHybridHits(JsonNode data) {
        JsonNode arr = data.path("hits");
        if (!arr.isArray()) return List.of();

        // 依次取出总分、BM25 分、语义分及文档标题和标签
        List<HybridHit> hits = new ArrayList<>();
        for (JsonNode n : arr) {
            hits.add(new HybridHit(
                    n.path("id").asString(""),
                    n.path("score").asDouble(0.0),
                    n.path("bm25_score").asDouble(0.0),
                    n.path("semantic_score").asDouble(0.0),
                    n.path("title").asString(""),
                    n.path("tags").asString("")));
        }
        return List.copyOf(hits);
    }
}
