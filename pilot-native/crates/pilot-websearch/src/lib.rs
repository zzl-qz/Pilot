mod engines;
mod extract;
mod rrf;
mod ssrf;

use std::sync::OnceLock;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use tokio::runtime::{Builder, Runtime};
use tokio::task::JoinSet;

use crate::engines::{run_engine, EngineEndpoints};
use crate::extract::{html_to_markdown, DEFAULT_MAX_CHARS, HARD_MAX_CHARS};
use crate::rrf::fuse_and_rank;
use crate::ssrf::{build_http_client, fetch_bounded_text, FetchPolicy, MAX_RESPONSE_BYTES};

const MAX_QUERY_CHARS: usize = 512;
const MAX_HTML_INPUT_BYTES: usize = 4 * 1024 * 1024;
const DEFAULT_MAX_RESULTS: usize = 10;
const HARD_MAX_RESULTS: usize = 30;
const DEFAULT_ENGINE_TIMEOUT_MS: u64 = 7_500;
const MIN_ENGINE_TIMEOUT_MS: u64 = 500;
const HARD_ENGINE_TIMEOUT_MS: u64 = 15_000;
const DEFAULT_TOTAL_TIMEOUT_MS: u64 = 12_000;
const MIN_TOTAL_TIMEOUT_MS: u64 = 1_000;
const HARD_TOTAL_TIMEOUT_MS: u64 = 20_000;

static RUNTIME: OnceLock<Runtime> = OnceLock::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("pilot-websearch")
            .enable_all()
            .build()
            .expect("failed to initialize pilot-websearch tokio runtime")
    })
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct WebSearchQueryRequest {
    pub query: String,
    #[serde(default)]
    pub engines: Vec<String>,
    #[serde(default)]
    pub category: Option<String>,
    #[serde(default)]
    pub language: Option<String>,
    #[serde(default, alias = "maxResults", alias = "count", alias = "limit")]
    pub max_results: Option<usize>,
    #[serde(default, alias = "engineTimeoutMs")]
    pub engine_timeout_ms: Option<u64>,
    #[serde(default, alias = "totalTimeoutMs", alias = "timeoutMs", alias = "timeout_ms")]
    pub total_timeout_ms: Option<u64>,
    #[serde(default)]
    pub proxy: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct SearchHit {
    pub title: String,
    pub url: String,
    pub snippet: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub published_date: Option<String>,
    pub engines: Vec<String>,
    pub score: f64,
}

#[derive(Debug, Clone, Serialize)]
pub struct EngineError {
    pub engine: String,
    pub reason: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct WebSearchQueryResponse {
    pub query: String,
    pub results: Vec<SearchHit>,
    pub engines_used: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub unresponsive_engines: Vec<EngineError>,
    pub elapsed_ms: u64,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct ExtractMarkdownRequest {
    #[serde(default)]
    pub html: Option<String>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub fetch: Option<bool>,
    #[serde(default, alias = "maxChars")]
    pub max_chars: Option<usize>,
    #[serde(default, alias = "timeoutMs")]
    pub timeout_ms: Option<u64>,
    #[serde(default)]
    pub proxy: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ExtractMarkdownResponse {
    pub title: String,
    pub markdown: String,
    pub text_length: usize,
    pub truncated: bool,
}

pub fn query(req: &WebSearchQueryRequest) -> Result<WebSearchQueryResponse, String> {
    let endpoints = EngineEndpoints::default();
    runtime().block_on(query_async(req, &endpoints))
}

pub fn extract_markdown(req: &ExtractMarkdownRequest) -> Result<ExtractMarkdownResponse, String> {
    extract_markdown_with_policy(req, FetchPolicy::STRICT)
}

fn extract_markdown_with_policy(
    req: &ExtractMarkdownRequest,
    policy: FetchPolicy,
) -> Result<ExtractMarkdownResponse, String> {
    let max_chars = req
        .max_chars
        .unwrap_or(DEFAULT_MAX_CHARS)
        .clamp(256, HARD_MAX_CHARS);

    if let Some(html) = req.html.as_deref() {
        if html.len() > MAX_HTML_INPUT_BYTES {
            return Err(format!(
                "HTML payload exceeds {MAX_HTML_INPUT_BYTES} byte safety limit"
            ));
        }
        return Ok(html_to_markdown(html, req.url.as_deref(), max_chars));
    }

    let url = req
        .url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Provide either 'html' or 'url' for extract_markdown".to_string())?;

    if req.fetch == Some(false) {
        return Err("No 'html' provided and fetch=false".to_string());
    }

    let timeout_ms = req
        .timeout_ms
        .unwrap_or(DEFAULT_ENGINE_TIMEOUT_MS)
        .clamp(MIN_ENGINE_TIMEOUT_MS, HARD_ENGINE_TIMEOUT_MS);

    let total_timeout = Duration::from_millis(timeout_ms);
    runtime().block_on(async {
        let client = build_http_client(total_timeout, req.proxy.as_deref(), policy)?;
        let resp = tokio::time::timeout(
            total_timeout,
            fetch_bounded_text(
                &client,
                url,
                &[("Accept", "text/html,application/xhtml+xml")],
                policy,
                MAX_RESPONSE_BYTES,
            ),
        )
        .await
        .map_err(|_| format!("Fetch timed out after {timeout_ms}ms"))??;
        if resp.status >= 400 {
            return Err(format!("Target URL returned HTTP {}", resp.status));
        }
        Ok(html_to_markdown(&resp.body, Some(&resp.final_url), max_chars))
    })
}

async fn query_async(
    req: &WebSearchQueryRequest,
    endpoints: &EngineEndpoints,
) -> Result<WebSearchQueryResponse, String> {
    let started = Instant::now();
    let query_text = req.query.trim();
    if query_text.is_empty() {
        return Err("Search query must not be empty".to_string());
    }
    if query_text.chars().count() > MAX_QUERY_CHARS {
        return Err(format!(
            "Search query exceeds {MAX_QUERY_CHARS} character limit"
        ));
    }

    let max_results = req
        .max_results
        .unwrap_or(DEFAULT_MAX_RESULTS)
        .clamp(1, HARD_MAX_RESULTS);
    let engine_timeout = Duration::from_millis(
        req.engine_timeout_ms
            .unwrap_or(DEFAULT_ENGINE_TIMEOUT_MS)
            .clamp(MIN_ENGINE_TIMEOUT_MS, HARD_ENGINE_TIMEOUT_MS),
    );
    let total_timeout = Duration::from_millis(
        req.total_timeout_ms
            .unwrap_or(DEFAULT_TOTAL_TIMEOUT_MS)
            .clamp(MIN_TOTAL_TIMEOUT_MS, HARD_TOTAL_TIMEOUT_MS),
    );

    let selected_engines = select_engines(&req.engines, req.category.as_deref(), query_text)?;
    let language = req
        .language
        .as_deref()
        .map(str::trim)
        .unwrap_or("all")
        .to_string();

    let client = build_http_client(engine_timeout, req.proxy.as_deref(), endpoints.policy)?;

    let mut join_set = JoinSet::new();
    for engine in &selected_engines {
        let client_cloned = client.clone();
        let engine_name = engine.clone();
        let q = query_text.to_string();
        let lang = language.clone();
        let ep = endpoints.clone();
        let per_engine_limit = max_results.min(20);
        join_set.spawn(async move {
            let outcome = tokio::time::timeout(
                engine_timeout,
                run_engine(&client_cloned, &engine_name, &q, &lang, per_engine_limit, &ep),
            )
            .await;
            match outcome {
                Ok(res) => (engine_name, res),
                Err(_) => (
                    engine_name,
                    Err(format!("timed out after {}ms", engine_timeout.as_millis())),
                ),
            }
        });
    }

    let mut all_hits = Vec::new();
    let mut unresponsive = Vec::new();
    let deadline = tokio::time::Instant::now() + total_timeout;

    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            join_set.abort_all();
            unresponsive.push(EngineError {
                engine: "aggregator".to_string(),
                reason: format!("total timeout {}ms reached", total_timeout.as_millis()),
            });
            break;
        }
        match tokio::time::timeout(remaining, join_set.join_next()).await {
            Ok(Some(Ok((engine, Ok(hits))))) => {
                all_hits.extend(hits);
                let _ = engine;
            }
            Ok(Some(Ok((engine, Err(reason))))) => {
                unresponsive.push(EngineError { engine, reason });
            }
            Ok(Some(Err(join_err))) => {
                unresponsive.push(EngineError {
                    engine: "worker".to_string(),
                    reason: format!("task failed: {join_err}"),
                });
            }
            Ok(None) => break,
            Err(_) => {
                join_set.abort_all();
                unresponsive.push(EngineError {
                    engine: "aggregator".to_string(),
                    reason: format!("total timeout {}ms reached", total_timeout.as_millis()),
                });
                break;
            }
        }
    }

    let results = fuse_and_rank(all_hits, query_text, max_results);

    Ok(WebSearchQueryResponse {
        query: query_text.to_string(),
        results,
        engines_used: selected_engines,
        unresponsive_engines: unresponsive,
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

fn select_engines(
    requested: &[String],
    category: Option<&str>,
    query: &str,
) -> Result<Vec<String>, String> {
    if !requested.is_empty() {
        let mut out = Vec::new();
        for raw in requested {
            let norm = match raw.trim().to_ascii_lowercase().as_str() {
                "duckduckgo" | "ddg" => "duckduckgo",
                "wikipedia" | "wiki" => "wikipedia",
                "github" => "github",
                "arxiv" => "arxiv",
                "" => continue,
                other => {
                    return Err(format!(
                        "Unknown search engine '{other}': supported engines are duckduckgo, wikipedia, github, arxiv"
                    ));
                }
            };
            if !out.iter().any(|e| e == norm) {
                out.push(norm.to_string());
            }
        }
        if !out.is_empty() {
            return Ok(out);
        }
    }

    let cat = category.unwrap_or("general").trim().to_ascii_lowercase();
    let list: Vec<&str> = match cat.as_str() {
        "it" | "code" | "tech" => vec!["duckduckgo", "github", "wikipedia"],
        "science" | "academic" | "paper" => vec!["arxiv", "wikipedia", "duckduckgo"],
        "news" => vec!["duckduckgo", "wikipedia"],
        _ => {
            if looks_technical(query) {
                vec!["duckduckgo", "wikipedia", "github"]
            } else {
                vec!["duckduckgo", "wikipedia"]
            }
        }
    };
    Ok(list.into_iter().map(str::to_string).collect())
}

fn looks_technical(query: &str) -> bool {
    let lower = query.to_ascii_lowercase();
    [
        "rust", "java", "python", "github", "api", "sdk", "spring", "typst", "tokio", "react",
        "crate", "maven", "cargo", "error", "exception",
    ]
    .iter()
    .any(|kw| lower.contains(kw))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    async fn spawn_mock_http_server(
        handler: impl Fn(String) -> (u16, &'static str, String, u64) + Send + Sync + 'static,
    ) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handler = std::sync::Arc::new(handler);
        tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else {
                    break;
                };
                let h = std::sync::Arc::clone(&handler);
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    let n = socket.read(&mut buf).await.unwrap_or(0);
                    let req_line = String::from_utf8_lossy(&buf[..n])
                        .lines()
                        .next()
                        .unwrap_or("")
                        .to_string();
                    let (status, content_type, body, delay_ms) = h(req_line);
                    if delay_ms > 0 {
                        tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    }
                    let resp = format!(
                        "HTTP/1.1 {status} OK\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(resp.as_bytes()).await;
                    let _ = socket.shutdown().await;
                });
            }
        });
        format!("http://127.0.0.1:{}", addr.port())
    }

    #[test]
    fn rrf_fuses_deduplicates_and_handles_timeout_across_mock_engines() {
        runtime().block_on(async {
            let base = spawn_mock_http_server(|req_line| {
                if req_line.contains("/ddg-html") {
                    let html = r#"
                    <html><body>
                      <div class="result">
                        <a class="result__a" href="https://typst.app/docs/?utm_source=ddg">Typst Documentation</a>
                        <a class="result__snippet">Modern markup-based typesetting system written in Rust.</a>
                      </div>
                      <div class="result">
                        <a class="result__a" href="/l/?uddg=https%3A%2F%2Fgithub.com%2Ftypst%2Ftypst">typst/typst</a>
                        <a class="result__snippet">A new markup-based typesetting system.</a>
                      </div>
                    </body></html>
                    "#;
                    (200, "text/html; charset=utf-8", html.to_string(), 0)
                } else if req_line.contains("/wiki") {
                    let json = r#"{
                      "query": {
                        "search": [
                          {"title": "Typst", "snippet": "<span>Typst</span> is a typesetting system", "timestamp": "2026-01-15T10:00:00Z"}
                        ]
                      }
                    }"#;
                    (200, "application/json", json.to_string(), 0)
                } else if req_line.contains("/github") {
                    let json = r#"{
                      "items": [
                        {
                          "full_name": "typst/typst",
                          "html_url": "https://github.com/typst/typst",
                          "description": "A new markup-based typesetting system that is powerful and easy to learn.",
                          "stargazers_count": 42000,
                          "language": "Rust",
                          "updated_at": "2026-10-01T12:00:00Z"
                        }
                      ]
                    }"#;
                    (200, "application/json", json.to_string(), 0)
                } else if req_line.contains("/arxiv") {
                    // Simulate slow engine exceeding per-engine timeout
                    (200, "application/xml", "<feed></feed>".to_string(), 2_500)
                } else {
                    (404, "text/plain", "not found".to_string(), 0)
                }
            })
            .await;

            let endpoints = EngineEndpoints {
                ddg_html_base: format!("{base}/ddg-html"),
                ddg_lite_base: format!("{base}/ddg-lite"),
                wikipedia_en_base: format!("{base}/wiki"),
                wikipedia_zh_base: format!("{base}/wiki"),
                github_api_base: format!("{base}/github"),
                arxiv_api_base: format!("{base}/arxiv"),
                policy: FetchPolicy::TEST_LOCAL,
            };

            let req = WebSearchQueryRequest {
                query: "typst rust".to_string(),
                engines: vec![
                    "duckduckgo".to_string(),
                    "wikipedia".to_string(),
                    "github".to_string(),
                    "arxiv".to_string(),
                ],
                max_results: Some(10),
                engine_timeout_ms: Some(600),
                total_timeout_ms: Some(3_000),
                ..Default::default()
            };

            let res = query_async(&req, &endpoints)
                .await
                .expect("concurrent search should succeed despite one slow engine");

            assert!(res.elapsed_ms < 2_000, "slow engine must time out fast: {}ms", res.elapsed_ms);
            assert_eq!(res.unresponsive_engines.len(), 1);
            assert_eq!(res.unresponsive_engines[0].engine, "arxiv");

            // typst/typst appeared in BOTH duckduckgo and github -> deduplicated & boosted to top!
            assert!(!res.results.is_empty());
            let top = &res.results[0];
            assert_eq!(top.url, "https://github.com/typst/typst");
            assert_eq!(top.engines.len(), 2);
            assert!(top.engines.contains(&"duckduckgo".to_string()));
            assert!(top.engines.contains(&"github".to_string()));

            // Tracking param utm_source stripped during canonicalization, no duplicate github entry
            let gh_count = res
                .results
                .iter()
                .filter(|h| h.url.contains("github.com/typst/typst"))
                .count();
            assert_eq!(gh_count, 1);
        });
    }

    #[test]
    fn extracts_clean_markdown_stripping_scripts_nav_and_ads() {
        let html = r#"
        <!doctype html>
        <html>
          <head>
            <title>Pilot Architecture Notes</title>
            <style>.hidden { display: none; }</style>
            <script>window.evil = true;</script>
          </head>
          <body>
            <nav><a href="/home">Home</a><a href="/pricing">Pricing</a></nav>
            <div class="cookie-banner">Accept cookies!</div>
            <article>
              <h1>Embedded Rust Engine</h1>
              <p>Pilot uses <strong>Typst</strong> and <code>reqwest</code> with <a href="/docs">docs</a>.</p>
              <div class="ad-container">Buy now!</div>
              <pre>fn hello() { println!("hi"); }</pre>
              <ul>
                <li>Fast cold start</li>
                <li>Zero Python dependency</li>
              </ul>
              <table>
                <tr><th>Engine</th><th>Status</th></tr>
                <tr><td>Typst</td><td>Ready</td></tr>
              </table>
            </article>
            <footer>Copyright 2026</footer>
          </body>
        </html>
        "#;

        let req = ExtractMarkdownRequest {
            html: Some(html.to_string()),
            url: Some("https://pilot.example/blog/rust".to_string()),
            max_chars: Some(10_000),
            ..Default::default()
        };
        let res = extract_markdown(&req).expect("extract_markdown should succeed");
        assert_eq!(res.title, "Pilot Architecture Notes");
        assert!(res.markdown.contains("# Embedded Rust Engine"));
        assert!(res.markdown.contains("**Typst**"));
        assert!(res.markdown.contains("[docs](https://pilot.example/docs)"));
        assert!(res.markdown.contains("```"));
        assert!(res.markdown.contains("- Fast cold start"));
        assert!(res.markdown.contains("| Engine | Status |"));
        assert!(!res.markdown.contains("window.evil"));
        assert!(!res.markdown.contains("Accept cookies"));
        assert!(!res.markdown.contains("Buy now!"));
        assert!(!res.markdown.contains("Copyright 2026"));
        assert!(!res.truncated);
    }

    #[test]
    fn blocks_ssrf_targets_for_loopback_private_metadata_and_ipv6() {
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))));
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 5))));
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(172, 16, 0, 1))));
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 1))));
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254))));
        assert!(ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(100, 64, 0, 1))));
        assert!(ssrf::is_blocked_ip(IpAddr::V6(Ipv6Addr::LOCALHOST)));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("fe80::1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("fc00::1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("::ffff:127.0.0.1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("::127.0.0.1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("::169.254.169.254".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("64:ff9b::169.254.169.254".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("64:ff9b::127.0.0.1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("64:ff9b:1::1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("100::1".parse().unwrap())));
        assert!(ssrf::is_blocked_ip(IpAddr::V6("2002:7f00:0001::1".parse().unwrap())));
        assert!(!ssrf::is_blocked_ip(IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1))));
        assert!(!ssrf::is_blocked_ip(IpAddr::V6("64:ff9b::1.1.1.1".parse().unwrap())));

        // Proxy URL metadata & link-local blocking (including trailing dots and IPv6-encoded metadata)
        for bad_proxy in [
            "http://169.254.169.254:80",
            "http://169.254.169.254.:80",
            "http://169.254.42.1:8080",
            "http://[::ffff:169.254.169.254]:80",
            "http://[::169.254.169.254]:80",
            "http://[64:ff9b::169.254.169.254]:80",
            "http://[64:ff9b:1::1]:8080",
            "http://[fe80::1]:8080",
            "http://metadata.google.internal.:80",
        ] {
            assert!(
                ssrf::validate_proxy_url(bad_proxy).is_err(),
                "proxy metadata target must be rejected: {bad_proxy}"
            );
        }
        assert!(ssrf::validate_proxy_url("http://127.0.0.1:7890").is_ok());
        assert!(ssrf::validate_proxy_url("socks5://127.0.0.1:1080").is_ok());

        for target in [
            "http://127.0.0.1:8080/admin",
            "http://localhost/secret",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/internal",
            "http://[::1]:8080/",
            "http://[::127.0.0.1]:8080/",
            "http://[64:ff9b::169.254.169.254]/latest/meta-data/",
            "file:///etc/passwd",
            "http://user:pass@example.com/",
        ] {
            let err = extract_markdown(&ExtractMarkdownRequest {
                url: Some(target.to_string()),
                fetch: Some(true),
                ..Default::default()
            })
            .expect_err(&format!("SSRF target must be blocked: {target}"));
            assert!(
                err.contains("Blocked")
                    || err.contains("Unsupported")
                    || err.contains("credentials"),
                "unexpected error for {target}: {err}"
            );
        }
    }

    #[test]
    fn blocks_ssrf_redirect_excessive_hops_and_enforces_total_timeout() {
        async fn spawn_redirect_mock() -> String {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            tokio::spawn(async move {
                loop {
                    let Ok((mut socket, _)) = listener.accept().await else {
                        break;
                    };
                    tokio::spawn(async move {
                        let mut buf = [0u8; 2048];
                        let n = socket.read(&mut buf).await.unwrap_or(0);
                        let req_line = String::from_utf8_lossy(&buf[..n])
                            .lines()
                            .next()
                            .unwrap_or("")
                            .to_string();
                        let resp = if req_line.contains("GET /to-metadata") {
                            "HTTP/1.1 302 Found\r\nLocation: http://169.254.169.254/latest/meta-data/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .to_string()
                        } else if req_line.contains("GET /loop") {
                            "HTTP/1.1 302 Found\r\nLocation: /loop\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .to_string()
                        } else if req_line.contains("GET /slow-hop") {
                            tokio::time::sleep(Duration::from_millis(280)).await;
                            "HTTP/1.1 302 Found\r\nLocation: /slow-hop\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .to_string()
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 14\r\nConnection: close\r\n\r\n<p>reached</p>"
                                .to_string()
                        };
                        let _ = socket.write_all(resp.as_bytes()).await;
                        let _ = socket.shutdown().await;
                    });
                }
            });
            format!("http://127.0.0.1:{}", addr.port())
        }

        let base = runtime().block_on(spawn_redirect_mock());

        // 1. Redirect from allowed host -> cloud metadata IP must be blocked on redirect hop.
        let metadata_err = extract_markdown_with_policy(
            &ExtractMarkdownRequest {
                url: Some(format!("{base}/to-metadata")),
                fetch: Some(true),
                timeout_ms: Some(2_000),
                ..Default::default()
            },
            FetchPolicy::TEST_LOCAL_STRICT_REDIRECTS,
        )
        .expect_err("redirect to 169.254.169.254 must be blocked");
        assert!(
            metadata_err.contains("Blocked"),
            "unexpected redirect SSRF error: {metadata_err}"
        );

        // 2. More than 3 redirects must fail cleanly.
        let loop_err = extract_markdown_with_policy(
            &ExtractMarkdownRequest {
                url: Some(format!("{base}/loop")),
                fetch: Some(true),
                timeout_ms: Some(2_000),
                ..Default::default()
            },
            FetchPolicy::TEST_LOCAL,
        )
        .expect_err("redirect loop >3 hops must be rejected");
        assert!(
            loop_err.contains("Too many HTTP redirects"),
            "unexpected redirect loop error: {loop_err}"
        );

        // 3. Cumulative slow redirects must obey the single total timeout (not 4x timeout).
        let started = Instant::now();
        let timeout_err = extract_markdown_with_policy(
            &ExtractMarkdownRequest {
                url: Some(format!("{base}/slow-hop")),
                fetch: Some(true),
                timeout_ms: Some(500),
                ..Default::default()
            },
            FetchPolicy::TEST_LOCAL,
        )
        .expect_err("cumulative slow redirects must hit total timeout");
        let elapsed = started.elapsed();
        assert!(
            timeout_err.contains("timed out"),
            "unexpected total timeout error: {timeout_err}"
        );
        assert!(
            elapsed < Duration::from_millis(900),
            "total timeout should cap multi-hop fetch near 500ms, took {:?}",
            elapsed
        );
    }

    #[test]
    fn allows_tun_fake_ip_only_for_public_domains_not_literals_or_internal_hosts() {
        let fake_ip = IpAddr::V4(Ipv4Addr::new(198, 18, 0, 15));
        assert!(ssrf::is_blocked_ip(fake_ip));
        assert!(!ssrf::is_blocked_resolved_ip("api.github.com", fake_ip));
        assert!(!ssrf::is_blocked_resolved_ip("zh.wikipedia.org", fake_ip));
        assert!(ssrf::is_blocked_resolved_ip("198.18.0.15", fake_ip));
        assert!(ssrf::is_blocked_resolved_ip("localhost", fake_ip));
        assert!(ssrf::is_blocked_resolved_ip("svc.internal", fake_ip));
        assert!(ssrf::is_blocked_resolved_ip(
            "api.github.com",
            IpAddr::V4(Ipv4Addr::new(127, 0, 0, 1))
        ));
        assert!(ssrf::is_blocked_resolved_ip(
            "api.github.com",
            IpAddr::V4(Ipv4Addr::new(169, 254, 169, 254))
        ));
        assert!(ssrf::is_blocked_resolved_ip(
            "api.github.com",
            IpAddr::V4(Ipv4Addr::new(10, 0, 0, 1))
        ));
    }
}
