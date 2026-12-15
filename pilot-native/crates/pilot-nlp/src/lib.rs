use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;
use tiktoken_rs::{cl100k_base, o200k_base, CoreBPE};

static O200K: OnceLock<Option<CoreBPE>> = OnceLock::new();
static CL100K: OnceLock<Option<CoreBPE>> = OnceLock::new();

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

fn is_cjk(ch: char) -> bool {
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
}
