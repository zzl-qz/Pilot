mod index;

pub use index::{
    hybrid_search, index_delete, index_upsert, HybridSearchHit, HybridSearchRequest,
    HybridSearchResponse, IndexDeleteRequest, IndexDeleteResponse, IndexDocument,
    IndexUpsertRequest, IndexUpsertResponse, MAX_CACHED_INDEXES, MAX_DOC_BYTES, MAX_SEARCH_LIMIT,
};

use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;
use tiktoken_rs::{cl100k_base, o200k_base, CoreBPE};

static O200K: OnceLock<Option<CoreBPE>> = OnceLock::new();
static CL100K: OnceLock<Option<CoreBPE>> = OnceLock::new();

#[derive(Serialize)]
struct DispatchEnvelope<T: Serialize> {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn envelope_ok<T: Serialize>(value: T) -> String {
    serde_json::to_string(&DispatchEnvelope {
        ok: true,
        data: Some(value),
        error: None,
    })
    .unwrap_or_else(|e| envelope_err(&format!("Serialization error: {e}")))
}

fn envelope_err(msg: &str) -> String {
    serde_json::to_string(&DispatchEnvelope::<()> {
        ok: false,
        data: None,
        error: Some(msg.to_string()),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"internal serialization failure"}"#.to_string())
}

/// Extension dispatcher for Phase-2 Tantivy persistent hybrid NLP index operations.
pub fn dispatch_extra(op: &str, req_json: &str) -> Option<String> {
    match op {
        "nlp.index_upsert" => Some(match serde_json::from_str::<IndexUpsertRequest>(req_json) {
            Ok(req) => match index_upsert(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid nlp.index_upsert request: {e}")),
        }),
        "nlp.index_delete" => Some(match serde_json::from_str::<IndexDeleteRequest>(req_json) {
            Ok(req) => match index_delete(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid nlp.index_delete request: {e}")),
        }),
        "nlp.hybrid_search" => Some(match serde_json::from_str::<HybridSearchRequest>(req_json) {
            Ok(req) => match hybrid_search(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid nlp.hybrid_search request: {e}")),
        }),
        _ => None,
    }
}

#[derive(Deserialize)]
pub struct CountTokensRequest {
    pub text: String,
    #[serde(default)]
    pub encoding: Option<String>,
}

#[derive(Serialize)]
pub struct CountTokensResponse {
    pub tokens: usize,
    pub encoding: String,
}

#[derive(Deserialize)]
pub struct CountTokensBatchRequest {
    pub texts: Vec<String>,
    #[serde(default)]
    pub encoding: Option<String>,
}

#[derive(Serialize)]
pub struct CountTokensBatchResponse {
    pub counts: Vec<usize>,
    pub total: usize,
    pub encoding: String,
}

#[derive(Deserialize)]
pub struct Bm25Document {
    pub id: String,
    #[serde(default)]
    pub title: String,
    pub body: String,
}

#[derive(Deserialize)]
pub struct Bm25RankRequest {
    pub query: String,
    pub documents: Vec<Bm25Document>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Serialize)]
pub struct Bm25Hit {
    pub id: String,
    pub score: f64,
}

#[derive(Serialize)]
pub struct Bm25RankResponse {
    pub hits: Vec<Bm25Hit>,
}

fn normalize_encoding_name(encoding: Option<&str>) -> &'static str {
    if encoding.is_some_and(|e| e.eq_ignore_ascii_case("cl100k_base")) {
        "cl100k_base"
    } else {
        "o200k_base"
    }
}

fn get_bpe(encoding: Option<&str>) -> (&'static str, Option<&'static CoreBPE>) {
    let name = normalize_encoding_name(encoding);
    if name == "cl100k_base" {
        let bpe = CL100K.get_or_init(|| cl100k_base().ok()).as_ref();
        (name, bpe)
    } else {
        let bpe = O200K.get_or_init(|| o200k_base().ok()).as_ref();
        (name, bpe)
    }
}

fn fallback_estimate(text: &str) -> usize {
    let mut ascii = 0usize;
    let mut wide = 0usize;
    for ch in text.chars() {
        if (ch as u32) < 0x80 {
            ascii += 1;
        } else {
            wide += 1;
        }
    }
    ascii.div_ceil(4).saturating_add(wide)
}

const BPE_CHUNK_BYTES: usize = 4096;
const MAX_BM25_LIMIT: usize = 1000;

fn encode_chunked(bpe: &CoreBPE, text: &str) -> usize {
    if text.len() <= BPE_CHUNK_BYTES {
        return bpe.encode_ordinary(text).len();
    }
    let mut total = 0usize;
    let mut start = 0usize;
    while start < text.len() {
        let mut end = (start + BPE_CHUNK_BYTES).min(text.len());
        while end > start && !text.is_char_boundary(end) {
            end -= 1;
        }
        if end == start {
            end = text[start..]
                .chars()
                .next()
                .map_or(text.len(), |c| start + c.len_utf8());
        }
        total = total.saturating_add(bpe.encode_ordinary(&text[start..end]).len());
        start = end;
    }
    total
}

pub fn count_tokens(req: &CountTokensRequest) -> CountTokensResponse {
    if req.text.is_empty() {
        return CountTokensResponse {
            tokens: 0,
            encoding: normalize_encoding_name(req.encoding.as_deref()).to_string(),
        };
    }
    let (name, bpe_opt) = get_bpe(req.encoding.as_deref());
    let tokens = match bpe_opt {
        Some(bpe) => encode_chunked(bpe, &req.text),
        None => fallback_estimate(&req.text),
    };
    CountTokensResponse {
        tokens,
        encoding: name.to_string(),
    }
}

pub fn count_tokens_batch(req: &CountTokensBatchRequest) -> CountTokensBatchResponse {
    let (name, bpe_opt) = get_bpe(req.encoding.as_deref());
    let mut counts = Vec::with_capacity(req.texts.len());
    let mut total = 0usize;
    for text in &req.texts {
        let n = if text.is_empty() {
            0
        } else if let Some(bpe) = bpe_opt {
            encode_chunked(bpe, text)
        } else {
            fallback_estimate(text)
        };
        total = total.saturating_add(n);
        counts.push(n);
    }
    CountTokensBatchResponse {
        counts,
        total,
        encoding: name.to_string(),
    }
}

pub(crate) fn is_cjk(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0x3040..=0x30FF
            | 0xAC00..=0xD7AF
    )
}

/// Multilingual tokenizer: emits lowercased Latin/digit words (plus camelCase splits)
/// and CJK unigrams + overlapping bigrams so Chinese/Japanese/Korean queries rank accurately.
fn tokenize_multilingual(text: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut ascii_buf = String::new();
    let mut cjk_run: Vec<char> = Vec::new();

    let flush_ascii = |buf: &mut String, out: &mut Vec<String>| {
        if buf.is_empty() {
            return;
        }
        let lower = buf.to_ascii_lowercase();
        if lower.len() >= 2 {
            out.push(lower);
        }
        // Split camelCase and acronym runs (e.g. MemoryStore -> memory, store; HTTPServer -> http, server)
        let bytes = buf.as_bytes();
        let mut sub_start = 0usize;
        for i in 1..bytes.len() {
            let prev = bytes[i - 1];
            let curr = bytes[i];
            let next = bytes.get(i + 1).copied();
            let boundary = (curr.is_ascii_uppercase() && !prev.is_ascii_uppercase())
                || (curr.is_ascii_uppercase()
                    && prev.is_ascii_uppercase()
                    && next.is_some_and(|n| n.is_ascii_lowercase()));
            if boundary {
                if i - sub_start >= 2 {
                    out.push(buf[sub_start..i].to_ascii_lowercase());
                }
                sub_start = i;
            }
        }
        if sub_start > 0 && bytes.len() - sub_start >= 2 {
            out.push(buf[sub_start..].to_ascii_lowercase());
        }
        buf.clear();
    };

    let flush_cjk = |run: &mut Vec<char>, out: &mut Vec<String>| {
        if run.is_empty() {
            return;
        }
        for &ch in run.iter() {
            out.push(ch.to_string());
        }
        for pair in run.windows(2) {
            let mut bi = String::with_capacity(8);
            bi.push(pair[0]);
            bi.push(pair[1]);
            out.push(bi);
        }
        run.clear();
    };

    for ch in text.chars() {
        if ch.is_ascii_alphanumeric() {
            flush_cjk(&mut cjk_run, &mut tokens);
            ascii_buf.push(ch);
        } else if is_cjk(ch) {
            flush_ascii(&mut ascii_buf, &mut tokens);
            cjk_run.push(ch);
        } else {
            flush_ascii(&mut ascii_buf, &mut tokens);
            flush_cjk(&mut cjk_run, &mut tokens);
        }
    }
    flush_ascii(&mut ascii_buf, &mut tokens);
    flush_cjk(&mut cjk_run, &mut tokens);
    tokens
}

pub fn bm25_rank(req: &Bm25RankRequest) -> Bm25RankResponse {
    let query_tokens = tokenize_multilingual(&req.query);
    if query_tokens.is_empty() || req.documents.is_empty() {
        return Bm25RankResponse { hits: Vec::new() };
    }
    let query_set: HashSet<&str> = query_tokens.iter().map(String::as_str).collect();
    let n_docs = req.documents.len() as f64;
    let limit = req.limit.unwrap_or(20).clamp(1, MAX_BM25_LIMIT);

    // Pre-tokenize documents (title weighted 2.5x via virtual term repetition)
    let mut doc_tfs: Vec<(usize, HashMap<String, f64>, f64)> = Vec::with_capacity(req.documents.len());
    let mut df: HashMap<String, usize> = HashMap::new();
    let mut total_len = 0.0f64;

    for (idx, doc) in req.documents.iter().enumerate() {
        let mut tf: HashMap<String, f64> = HashMap::new();
        let title_toks = tokenize_multilingual(&doc.title);
        let body_toks = tokenize_multilingual(&doc.body);
        let dl = (title_toks.len() as f64) * 2.0 + (body_toks.len() as f64);
        total_len += dl;

        for t in title_toks {
            *tf.entry(t).or_insert(0.0) += 2.5;
        }
        for t in body_toks {
            *tf.entry(t).or_insert(0.0) += 1.0;
        }
        for term in tf.keys() {
            if query_set.contains(term.as_str()) {
                *df.entry(term.clone()).or_insert(0) += 1;
            }
        }
        doc_tfs.push((idx, tf, dl));
    }

    let avg_dl = (total_len / n_docs).max(1.0);
    let k1 = 1.5f64;
    let b = 0.75f64;
    let mut scored: Vec<Bm25Hit> = Vec::new();

    for (idx, tf, dl) in doc_tfs {
        let mut score = 0.0f64;
        for q in &query_tokens {
            if let Some(&freq) = tf.get(q) {
                let doc_freq = *df.get(q).unwrap_or(&0) as f64;
                let idf = ((n_docs - doc_freq + 0.5) / (doc_freq + 0.5) + 1.0).ln();
                let denom = freq + k1 * (1.0 - b + b * (dl / avg_dl));
                score += idf * (freq * (k1 + 1.0)) / denom;
            }
        }
        if score.is_finite() && score > 0.0 {
            scored.push(Bm25Hit {
                id: req.documents[idx].id.clone(),
                score,
            });
        }
    }

    scored.sort_by(|a, b| b.score.total_cmp(&a.score).then_with(|| a.id.cmp(&b.id)));
    scored.truncate(limit);
    Bm25RankResponse { hits: scored }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn counts_bpe_tokens_accurately_for_code_and_chinese() {
        let res = count_tokens(&CountTokensRequest {
            text: "public class PilotEngine { /* 中文注释与性能调优 */ }".to_string(),
            encoding: None,
        });
        assert_eq!(res.encoding, "o200k_base");
        assert!(res.tokens > 5 && res.tokens < 40);

        let batch = count_tokens_batch(&CountTokensBatchRequest {
            texts: vec!["hello world".to_string(), "".to_string(), "你好世界".to_string()],
            encoding: Some("cl100k_base".to_string()),
        });
        assert_eq!(batch.counts.len(), 3);
        assert_eq!(batch.counts[1], 0);
        assert_eq!(batch.total, batch.counts.iter().sum::<usize>());

        // Chunked BPE must stay linear-time on large repeated runs without regex backtracking.
        let huge = count_tokens(&CountTokensRequest {
            text: "x".repeat(200_000),
            encoding: None,
        });
        assert!(huge.tokens > 1_000);
    }

    #[test]
    fn ranks_cjk_and_camel_case_documents_with_bm25() {
        let ranked = bm25_rank(&Bm25RankRequest {
            query: "支付超时重试策略".to_string(),
            documents: vec![
                Bm25Document {
                    id: "unrelated".to_string(),
                    title: "前端主题色配置".to_string(),
                    body: "使用纯炭灰语义 Token 管理深浅模式。".to_string(),
                },
                Bm25Document {
                    id: "payment-retry".to_string(),
                    title: "支付网关超时与指数退避重试".to_string(),
                    body: "发生网络超时时采用带抖动的重试策略并保证幂等。".to_string(),
                },
            ],
            limit: Some(5),
        });
        assert_eq!(ranked.hits.len(), 1);
        assert_eq!(ranked.hits[0].id, "payment-retry");
        assert!(ranked.hits[0].score > 0.0);

        // Acronym-aware camelCase splitting: HTTPServer matches "http" and "server"
        let toks = tokenize_multilingual("HTTPServer OAuth2Token");
        assert!(toks.iter().any(|t| t == "http"), "{toks:?}");
        assert!(toks.iter().any(|t| t == "server"), "{toks:?}");
        assert!(toks.iter().any(|t| t == "token"), "{toks:?}");

        // Unknown encoding on empty text still normalizes to o200k_base
        let empty = count_tokens(&CountTokensRequest {
            text: String::new(),
            encoding: Some("invalid_enc".to_string()),
        });
        assert_eq!(empty.tokens, 0);
        assert_eq!(empty.encoding, "o200k_base");
    }

    #[test]
    fn tantivy_persistent_hybrid_index_supports_cjk_stemming_camelcase_upsert_delete_and_lru() {
        let base = std::env::temp_dir().join(format!("pilot-nlp-tantivy-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let dir_str = base.to_string_lossy().to_string();

        // 1. Upsert documents with CJK, camelCase, and inflected English terms
        let up = index_upsert(&IndexUpsertRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            documents: vec![
                IndexDocument {
                    id: "mem-retry".to_string(),
                    title: "PaymentGateway 超时重试策略".to_string(),
                    body: "Handling retrying network timeouts with exponential backoff and idempotency keys.".to_string(),
                    tags: "project feedback".to_string(),
                    updated_at: "2026-12-16".to_string(),
                },
                IndexDocument {
                    id: "mem-test".to_string(),
                    title: "Maven 单元测试规范".to_string(),
                    body: "后端代码改动后使用 Maven 运行完整单元测试，并确保 MemoryStore 持久化。".to_string(),
                    tags: "project".to_string(),
                    updated_at: "2026-12-16".to_string(),
                },
                IndexDocument {
                    id: "mem-ui".to_string(),
                    title: "深色主题调色板".to_string(),
                    body: "纯炭灰背景搭配高对比文字。".to_string(),
                    tags: "user".to_string(),
                    updated_at: "2026-12-16".to_string(),
                },
            ],
        })
        .unwrap();
        assert_eq!(up.indexed, 3);

        // 2. English stemming ("retry" matches "retrying") + camelCase ("gateway" matches "PaymentGateway")
        let eng = hybrid_search(&HybridSearchRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            query: "gateway retry timeout".to_string(),
            limit: Some(5),
            bm25_weight: None,
            semantic_weight: None,
            filter_tag: None,
        })
        .unwrap();
        assert!(!eng.hits.is_empty());
        assert_eq!(eng.hits[0].id, "mem-retry");
        assert!(eng.hits[0].bm25_score > 0.0);
        assert!(eng.hits[0].semantic_score > 0.0);

        // 3. CJK bigram + skip-bigram hybrid recall ("单测" matches "单元测试")
        let cjk = hybrid_search(&HybridSearchRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            query: "maven 单测".to_string(),
            limit: Some(5),
            bm25_weight: None,
            semantic_weight: None,
            filter_tag: Some("project".to_string()),
        })
        .unwrap();
        assert!(!cjk.hits.is_empty());
        assert_eq!(cjk.hits[0].id, "mem-test");

        // 4. Upsert overwrite + delete
        index_upsert(&IndexUpsertRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            documents: vec![IndexDocument {
                id: "mem-ui".to_string(),
                title: "亮色主题调色板".to_string(),
                body: "改用纸白高可读主题。".to_string(),
                tags: "user".to_string(),
                updated_at: "2026-12-16".to_string(),
            }],
        })
        .unwrap();
        let del = index_delete(&IndexDeleteRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            ids: vec!["mem-ui".to_string()],
            clear_all: false,
        })
        .unwrap();
        assert_eq!(del.deleted, 1);
        let after_del = hybrid_search(&HybridSearchRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            query: "调色板 纸白".to_string(),
            limit: Some(5),
            bm25_weight: None,
            semantic_weight: None,
            filter_tag: None,
        })
        .unwrap();
        assert!(after_del.hits.iter().all(|h| h.id != "mem-ui"));

        // 5. Resource safety limits: oversized doc (>256 KiB) & path traversal namespace rejected
        let oversized = index_upsert(&IndexUpsertRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            documents: vec![IndexDocument {
                id: "too-big".to_string(),
                title: "big".to_string(),
                body: "x".repeat(MAX_DOC_BYTES + 1),
                tags: String::new(),
                updated_at: String::new(),
            }],
        });
        assert!(oversized.is_err());

        let bad_ns = index_upsert(&IndexUpsertRequest {
            index_dir: dir_str.clone(),
            namespace: Some("../escape".to_string()),
            documents: vec![],
        });
        assert!(bad_ns.is_err());

        // 6. LRU cache eviction cap (<= 16 active handles) + disk persistence after eviction
        for i in 0..20 {
            index_upsert(&IndexUpsertRequest {
                index_dir: dir_str.clone(),
                namespace: Some(format!("ns-{i}")),
                documents: vec![IndexDocument {
                    id: format!("d-{i}"),
                    title: format!("Topic {i}"),
                    body: format!("Persisted content number {i}"),
                    tags: "lru".to_string(),
                    updated_at: String::new(),
                }],
            })
            .unwrap();
            assert!(index::cached_index_count() <= MAX_CACHED_INDEXES);
        }
        // Re-open evicted "proj-alpha" from disk: persisted data must still be searchable!
        let reopened = hybrid_search(&HybridSearchRequest {
            index_dir: dir_str.clone(),
            namespace: Some("proj-alpha".to_string()),
            query: "MemoryStore".to_string(),
            limit: Some(150),
            bm25_weight: None,
            semantic_weight: None,
            filter_tag: None,
        })
        .unwrap();
        assert!(!reopened.hits.is_empty());
        assert_eq!(reopened.hits[0].id, "mem-test");

        // 7. dispatch_extra routing
        let upsert_raw = dispatch_extra(
            "nlp.index_upsert",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-ns",
                "documents": [{"id": "k1", "title": "Hello", "body": "World hybrid search"}]
            })
            .to_string(),
        )
        .unwrap();
        let v: serde_json::Value = serde_json::from_str(&upsert_raw).unwrap();
        assert_eq!(v["ok"], true);

        let search_raw = dispatch_extra(
            "nlp.hybrid_search",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-ns",
                "query": "hybrid"
            })
            .to_string(),
        )
        .unwrap();
        let sv: serde_json::Value = serde_json::from_str(&search_raw).unwrap();
        assert_eq!(sv["ok"], true);
        assert_eq!(sv["data"]["hits"][0]["id"], "k1");

        let del_raw = dispatch_extra(
            "nlp.index_delete",
            &serde_json::json!({
                "index_dir": dir_str,
                "namespace": "dispatch-ns",
                "ids": ["k1"]
            })
            .to_string(),
        )
        .unwrap();
        let dv: serde_json::Value = serde_json::from_str(&del_raw).unwrap();
        assert_eq!(dv["ok"], true);

        assert!(dispatch_extra("nlp.unknown", "{}").is_none());

        let _ = std::fs::remove_dir_all(&base);
    }
}
