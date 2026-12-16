use std::collections::{HashMap, HashSet};

use url::Url;

use crate::SearchHit;

const RRF_K: f64 = 60.0;

#[derive(Debug, Clone)]
pub struct EngineHit {
    pub title: String,
    pub url: String,
    pub snippet: String,
    pub published_date: Option<String>,
    pub engine: String,
    pub rank: usize,
    pub engine_weight: f64,
}

/// Normalizes a URL for cross-engine deduplication (lowercase host, strip tracking params,
/// strip fragment, normalize trailing slash).
pub fn canonicalize_url(raw: &str) -> String {
    let trimmed = raw.trim();
    let Ok(mut parsed) = Url::parse(trimmed) else {
        return trimmed.to_ascii_lowercase();
    };
    parsed.set_fragment(None);

    // Strip common tracking query parameters
    let kept_pairs: Vec<(String, String)> = parsed
        .query_pairs()
        .filter(|(k, _)| {
            let lower = k.to_ascii_lowercase();
            !lower.starts_with("utm_")
                && !matches!(
                    lower.as_str(),
                    "fbclid" | "gclid" | "msclkid" | "mc_cid" | "mc_eid" | "spm" | "ref"
                )
        })
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();

    if kept_pairs.is_empty() {
        parsed.set_query(None);
    } else {
        let mut pairs = parsed.query_pairs_mut();
        pairs.clear();
        for (k, v) in kept_pairs {
            pairs.append_pair(&k, &v);
        }
    }

    let mut out = parsed.to_string();
    while out.ends_with('/') && out.len() > "https://x".len() {
        out.pop();
    }
    out
}

/// Applies Reciprocal Rank Fusion (RRF) with URL deduplication, multi-engine consensus bonus,
/// and lexical query-term overlap boost.
pub fn fuse_and_rank(
    raw_hits: Vec<EngineHit>,
    query: &str,
    max_results: usize,
) -> Vec<SearchHit> {
    let query_tokens = tokenize_query(query);

    struct Aggregated {
        title: String,
        url: String,
        snippet: String,
        published_date: Option<String>,
        engines: Vec<String>,
        rrf_score: f64,
    }

    let mut by_key: HashMap<String, Aggregated> = HashMap::new();

    for hit in raw_hits {
        if hit.url.trim().is_empty() && hit.title.trim().is_empty() {
            continue;
        }
        let key = if hit.url.trim().is_empty() {
            hit.title.trim().to_ascii_lowercase()
        } else {
            canonicalize_url(&hit.url)
        };
        let contribution = hit.engine_weight / (RRF_K + hit.rank as f64);

        by_key
            .entry(key)
            .and_modify(|agg| {
                agg.rrf_score += contribution;
                if !agg.engines.iter().any(|e| e == &hit.engine) {
                    agg.engines.push(hit.engine.clone());
                }
                if hit.title.len() > agg.title.len() && !hit.title.trim().is_empty() {
                    agg.title = hit.title.clone();
                }
                if hit.snippet.len() > agg.snippet.len() {
                    agg.snippet = hit.snippet.clone();
                }
                if agg.published_date.is_none() && hit.published_date.is_some() {
                    agg.published_date = hit.published_date.clone();
                }
            })
            .or_insert_with(|| Aggregated {
                title: hit.title,
                url: hit.url,
                snippet: hit.snippet,
                published_date: hit.published_date,
                engines: vec![hit.engine],
                rrf_score: contribution,
            });
    }

    let mut ranked: Vec<SearchHit> = by_key
        .into_values()
        .map(|agg| {
            let consensus_bonus = if agg.engines.len() > 1 {
                0.008 * (agg.engines.len() as f64 - 1.0)
            } else {
                0.0
            };
            let lexical_bonus = lexical_overlap(&query_tokens, &agg.title, &agg.snippet) * 0.012;
            let raw_score = agg.rrf_score + consensus_bonus + lexical_bonus;
            // Scale RRF into a human-friendly 0..10 range with 4 decimal precision
            let scaled = ((raw_score * 60.0) * 10_000.0).round() / 10_000.0;
            SearchHit {
                title: agg.title,
                url: agg.url,
                snippet: agg.snippet,
                published_date: agg.published_date,
                engines: agg.engines,
                score: scaled,
            }
        })
        .collect();

    ranked.sort_by(|a, b| {
        b.score
            .total_cmp(&a.score)
            .then_with(|| b.engines.len().cmp(&a.engines.len()))
            .then_with(|| a.url.cmp(&b.url))
    });
    ranked.truncate(max_results);
    ranked
}

fn tokenize_query(query: &str) -> Vec<String> {
    let mut tokens = HashSet::new();
    for part in query.split(|c: char| !c.is_alphanumeric()) {
        let lower = part.trim().to_ascii_lowercase();
        if lower.chars().count() >= 2 {
            tokens.insert(lower);
        }
    }
    tokens.into_iter().collect()
}

fn lexical_overlap(tokens: &[String], title: &str, snippet: &str) -> f64 {
    if tokens.is_empty() {
        return 0.0;
    }
    let title_lower = title.to_ascii_lowercase();
    let snippet_lower = snippet.to_ascii_lowercase();
    let mut hits = 0.0;
    for tok in tokens {
        if title_lower.contains(tok) {
            hits += 1.0;
        } else if snippet_lower.contains(tok) {
            hits += 0.5;
        }
    }
    (hits / tokens.len() as f64).min(1.0)
}
