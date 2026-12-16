use reqwest::Client;
use scraper::{Html, Selector};
use serde_json::Value;
use url::Url;

use crate::extract::collapse_whitespace;
use crate::rrf::EngineHit;
use crate::ssrf::{
    fetch_bounded_text, FetchPolicy, API_BOT_USER_AGENT, MAX_RESPONSE_BYTES,
};

#[derive(Debug, Clone)]
pub struct EngineEndpoints {
    pub ddg_html_base: String,
    pub ddg_lite_base: String,
    pub wikipedia_en_base: String,
    pub wikipedia_zh_base: String,
    pub github_api_base: String,
    pub arxiv_api_base: String,
    pub policy: FetchPolicy,
}

impl Default for EngineEndpoints {
    fn default() -> Self {
        Self {
            ddg_html_base: "https://html.duckduckgo.com/html/".to_string(),
            ddg_lite_base: "https://lite.duckduckgo.com/lite/".to_string(),
            wikipedia_en_base: "https://en.wikipedia.org/w/api.php".to_string(),
            wikipedia_zh_base: "https://zh.wikipedia.org/w/api.php".to_string(),
            github_api_base: "https://api.github.com/search/repositories".to_string(),
            arxiv_api_base: "https://export.arxiv.org/api/query".to_string(),
            policy: FetchPolicy::STRICT,
        }
    }
}

pub async fn run_engine(
    client: &Client,
    engine: &str,
    query: &str,
    language: &str,
    limit: usize,
    endpoints: &EngineEndpoints,
) -> Result<Vec<EngineHit>, String> {
    match engine {
        "duckduckgo" | "ddg" => search_duckduckgo(client, query, limit, endpoints).await,
        "wikipedia" | "wiki" => search_wikipedia(client, query, language, limit, endpoints).await,
        "github" => search_github(client, query, limit, endpoints).await,
        "arxiv" => search_arxiv(client, query, limit, endpoints).await,
        other => Err(format!("Unsupported search engine: '{other}'")),
    }
}

async fn search_duckduckgo(
    client: &Client,
    query: &str,
    limit: usize,
    endpoints: &EngineEndpoints,
) -> Result<Vec<EngineHit>, String> {
    let mut url = Url::parse(&endpoints.ddg_html_base).map_err(|e| format!("Bad DDG URL: {e}"))?;
    url.query_pairs_mut().append_pair("q", query);

    let html_res = fetch_bounded_text(
        client,
        url.as_str(),
        &[("Accept", "text/html,application/xhtml+xml")],
        endpoints.policy,
        MAX_RESPONSE_BYTES,
    )
    .await;

    if let Ok(resp) = html_res {
        if resp.status == 200 {
            let hits = parse_duckduckgo_html(&resp.body, limit);
            if !hits.is_empty() {
                return Ok(hits);
            }
        }
    }

    // Fallback to DuckDuckGo Lite
    let mut lite_url =
        Url::parse(&endpoints.ddg_lite_base).map_err(|e| format!("Bad DDG Lite URL: {e}"))?;
    lite_url.query_pairs_mut().append_pair("q", query);
    let resp = fetch_bounded_text(
        client,
        lite_url.as_str(),
        &[("Accept", "text/html,application/xhtml+xml")],
        endpoints.policy,
        MAX_RESPONSE_BYTES,
    )
    .await?;
    if resp.status != 200 {
        return Err(format!("DuckDuckGo returned HTTP {}", resp.status));
    }
    Ok(parse_duckduckgo_lite(&resp.body, limit))
}

fn parse_duckduckgo_html(html: &str, limit: usize) -> Vec<EngineHit> {
    let doc = Html::parse_document(html);
    let Ok(result_sel) = Selector::parse(".result, .results_links") else {
        return Vec::new();
    };
    let Ok(link_sel) = Selector::parse("a.result__a") else {
        return Vec::new();
    };
    let Ok(snippet_sel) = Selector::parse(".result__snippet") else {
        return Vec::new();
    };

    let mut hits = Vec::new();
    for item in doc.select(&result_sel) {
        let Some(link) = item.select(&link_sel).next() else {
            continue;
        };
        let title = collapse_whitespace(&link.text().collect::<String>());
        let raw_href = link.value().attr("href").unwrap_or("");
        let resolved_url = unwrap_ddg_redirect(raw_href);
        if title.is_empty() || resolved_url.is_empty() {
            continue;
        }
        let snippet = item
            .select(&snippet_sel)
            .next()
            .map(|el| collapse_whitespace(&el.text().collect::<String>()))
            .unwrap_or_default();
        hits.push(EngineHit {
            title,
            url: resolved_url,
            snippet: truncate_chars(&snippet, 360),
            published_date: None,
            engine: "duckduckgo".to_string(),
            rank: hits.len() + 1,
            engine_weight: 1.25,
        });
        if hits.len() >= limit {
            break;
        }
    }
    hits
}

fn parse_duckduckgo_lite(html: &str, limit: usize) -> Vec<EngineHit> {
    let doc = Html::parse_document(html);
    let Ok(link_sel) = Selector::parse("a.result-link") else {
        return Vec::new();
    };
    let Ok(snippet_sel) = Selector::parse("td.result-snippet") else {
        return Vec::new();
    };

    let links: Vec<_> = doc.select(&link_sel).collect();
    let snippets: Vec<String> = doc
        .select(&snippet_sel)
        .map(|el| collapse_whitespace(&el.text().collect::<String>()))
        .collect();

    let mut hits = Vec::new();
    for (idx, link) in links.into_iter().enumerate() {
        let title = collapse_whitespace(&link.text().collect::<String>());
        let raw_href = link.value().attr("href").unwrap_or("");
        let resolved_url = unwrap_ddg_redirect(raw_href);
        if title.is_empty() || resolved_url.is_empty() {
            continue;
        }
        let snippet = snippets.get(idx).cloned().unwrap_or_default();
        hits.push(EngineHit {
            title,
            url: resolved_url,
            snippet: truncate_chars(&snippet, 360),
            published_date: None,
            engine: "duckduckgo".to_string(),
            rank: hits.len() + 1,
            engine_weight: 1.2,
        });
        if hits.len() >= limit {
            break;
        }
    }
    hits
}

fn unwrap_ddg_redirect(href: &str) -> String {
    let trimmed = href.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let candidate = if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else if trimmed.starts_with('/') {
        format!("https://duckduckgo.com{trimmed}")
    } else {
        trimmed.to_string()
    };
    if let Ok(parsed) = Url::parse(&candidate) {
        if parsed.path().starts_with("/l/") {
            for (k, v) in parsed.query_pairs() {
                if k == "uddg" && (v.starts_with("http://") || v.starts_with("https://")) {
                    return v.into_owned();
                }
            }
        }
        if matches!(parsed.scheme(), "http" | "https") {
            return parsed.to_string();
        }
    }
    String::new()
}

async fn search_wikipedia(
    client: &Client,
    query: &str,
    language: &str,
    limit: usize,
    endpoints: &EngineEndpoints,
) -> Result<Vec<EngineHit>, String> {
    let use_zh = language.eq_ignore_ascii_case("zh") || query.chars().any(is_cjk);
    let base = if use_zh {
        &endpoints.wikipedia_zh_base
    } else {
        &endpoints.wikipedia_en_base
    };
    let mut url = Url::parse(base).map_err(|e| format!("Bad Wikipedia URL: {e}"))?;
    url.query_pairs_mut()
        .append_pair("action", "query")
        .append_pair("list", "search")
        .append_pair("srsearch", query)
        .append_pair("srlimit", &limit.min(20).to_string())
        .append_pair("format", "json")
        .append_pair("utf8", "1");

    let resp = fetch_bounded_text(
        client,
        url.as_str(),
        &[
            ("Accept", "application/json"),
            ("User-Agent", API_BOT_USER_AGENT),
        ],
        endpoints.policy,
        MAX_RESPONSE_BYTES,
    )
    .await?;
    if resp.status != 200 {
        return Err(format!("Wikipedia returned HTTP {}", resp.status));
    }

    let root: Value =
        serde_json::from_str(&resp.body).map_err(|e| format!("Invalid Wikipedia JSON: {e}"))?;
    let wiki_host = if use_zh {
        "https://zh.wikipedia.org/wiki/"
    } else {
        "https://en.wikipedia.org/wiki/"
    };

    let mut hits = Vec::new();
    if let Some(items) = root
        .get("query")
        .and_then(|q| q.get("search"))
        .and_then(Value::as_array)
    {
        for item in items.iter().take(limit) {
            let title = item
                .get("title")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim()
                .to_string();
            if title.is_empty() {
                continue;
            }
            let snippet_raw = item
                .get("snippet")
                .and_then(Value::as_str)
                .unwrap_or("");
            let snippet = strip_html_tags(snippet_raw);
            let published = item
                .get("timestamp")
                .and_then(Value::as_str)
                .map(|s| s.chars().take(10).collect());
            let page_slug = title.replace(' ', "_");
            let page_url = format!("{wiki_host}{}", url_encode_path_segment(&page_slug));
            hits.push(EngineHit {
                title,
                url: page_url,
                snippet: truncate_chars(&snippet, 360),
                published_date: published,
                engine: "wikipedia".to_string(),
                rank: hits.len() + 1,
                engine_weight: 1.0,
            });
        }
    }
    Ok(hits)
}

async fn search_github(
    client: &Client,
    query: &str,
    limit: usize,
    endpoints: &EngineEndpoints,
) -> Result<Vec<EngineHit>, String> {
    let mut url =
        Url::parse(&endpoints.github_api_base).map_err(|e| format!("Bad GitHub URL: {e}"))?;
    url.query_pairs_mut()
        .append_pair("q", query)
        .append_pair("per_page", &limit.min(20).to_string());

    let resp = fetch_bounded_text(
        client,
        url.as_str(),
        &[
            ("Accept", "application/vnd.github+json"),
            ("User-Agent", API_BOT_USER_AGENT),
        ],
        endpoints.policy,
        MAX_RESPONSE_BYTES,
    )
    .await?;
    if resp.status != 200 {
        return Err(format!("GitHub returned HTTP {}", resp.status));
    }
    let root: Value =
        serde_json::from_str(&resp.body).map_err(|e| format!("Invalid GitHub JSON: {e}"))?;
    let mut hits = Vec::new();
    if let Some(items) = root.get("items").and_then(Value::as_array) {
        for item in items.iter().take(limit) {
            let full_name = item
                .get("full_name")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            let html_url = item
                .get("html_url")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            if full_name.is_empty() || html_url.is_empty() {
                continue;
            }
            let desc = item
                .get("description")
                .and_then(Value::as_str)
                .unwrap_or("")
                .trim();
            let stars = item
                .get("stargazers_count")
                .and_then(Value::as_u64)
                .unwrap_or(0);
            let lang = item.get("language").and_then(Value::as_str).unwrap_or("");
            let mut snippet = desc.to_string();
            let meta = if lang.is_empty() {
                format!("[★ {stars}]")
            } else {
                format!("[{lang} · ★ {stars}]")
            };
            if snippet.is_empty() {
                snippet = meta;
            } else {
                snippet = format!("{snippet} {meta}");
            }
            let published = item
                .get("updated_at")
                .and_then(Value::as_str)
                .map(|s| s.chars().take(10).collect());
            hits.push(EngineHit {
                title: full_name.to_string(),
                url: html_url.to_string(),
                snippet: truncate_chars(&snippet, 360),
                published_date: published,
                engine: "github".to_string(),
                rank: hits.len() + 1,
                engine_weight: 0.95,
            });
        }
    }
    Ok(hits)
}

async fn search_arxiv(
    client: &Client,
    query: &str,
    limit: usize,
    endpoints: &EngineEndpoints,
) -> Result<Vec<EngineHit>, String> {
    let mut url =
        Url::parse(&endpoints.arxiv_api_base).map_err(|e| format!("Bad ArXiv URL: {e}"))?;
    url.query_pairs_mut()
        .append_pair("search_query", &format!("all:{query}"))
        .append_pair("start", "0")
        .append_pair("max_results", &limit.min(20).to_string());

    let resp = fetch_bounded_text(
        client,
        url.as_str(),
        &[
            ("Accept", "application/atom+xml,application/xml,text/xml"),
            ("User-Agent", API_BOT_USER_AGENT),
        ],
        endpoints.policy,
        MAX_RESPONSE_BYTES,
    )
    .await?;
    if resp.status != 200 {
        return Err(format!("ArXiv returned HTTP {}", resp.status));
    }
    Ok(parse_arxiv_atom(&resp.body, limit))
}

fn parse_arxiv_atom(xml: &str, limit: usize) -> Vec<EngineHit> {
    let mut hits = Vec::new();
    let mut rest = xml;
    while let Some(start) = rest.find("<entry>") {
        rest = &rest[start + "<entry>".len()..];
        let Some(end) = rest.find("</entry>") else {
            break;
        };
        let entry = &rest[..end];
        rest = &rest[end + "</entry>".len()..];

        let title = extract_xml_tag(entry, "title").unwrap_or_default();
        let url = extract_xml_tag(entry, "id").unwrap_or_default();
        let summary = extract_xml_tag(entry, "summary").unwrap_or_default();
        let published = extract_xml_tag(entry, "published").map(|s| s.chars().take(10).collect());

        if title.is_empty() || url.is_empty() {
            continue;
        }
        hits.push(EngineHit {
            title: collapse_whitespace(&decode_basic_entities(&title)),
            url: url.trim().to_string(),
            snippet: truncate_chars(&collapse_whitespace(&decode_basic_entities(&summary)), 360),
            published_date: published,
            engine: "arxiv".to_string(),
            rank: hits.len() + 1,
            engine_weight: 0.95,
        });
        if hits.len() >= limit {
            break;
        }
    }
    hits
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    let start = xml.find(&open)?;
    let after_open = &xml[start + open.len()..];
    let gt = after_open.find('>')?;
    let content = &after_open[gt + 1..];
    let end = content.find(&close)?;
    Some(content[..end].to_string())
}

fn strip_html_tags(input: &str) -> String {
    let frag = Html::parse_fragment(input);
    collapse_whitespace(&frag.root_element().text().collect::<String>())
}

fn decode_basic_entities(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
}

fn url_encode_path_segment(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for byte in s.as_bytes() {
        let ch = *byte as char;
        if ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_' | '.' | '~' | '(' | ')' | ':') {
            out.push(ch);
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

fn truncate_chars(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        let mut cut: String = s.chars().take(max.saturating_sub(1)).collect();
        cut.push('…');
        cut
    }
}

fn is_cjk(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF
    )
}
