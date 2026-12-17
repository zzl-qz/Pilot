use cookie::{Cookie, SameSite};
use std::collections::BTreeSet;
use std::fmt;
use std::path::PathBuf;
use url::{Host, Url};

pub const DEFAULT_WORKBENCH_PORT: u16 = 9999;
pub const LOCAL_CONTROL_COOKIE_NAME: &str = "PILOT_LOCAL_GUARD";
pub const MAX_EXTERNAL_URL_LEN: usize = 8192;
pub const MAX_DROPPED_PATHS: usize = 256;
pub const MAX_NOTIFICATION_TITLE_LEN: usize = 160;
pub const MAX_NOTIFICATION_BODY_LEN: usize = 400;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SecurityError {
    InvalidWorkbenchUrl(String),
    NonLoopbackHost(String),
    InvalidPort(String),
    InvalidExternalUrl(String),
    UntrustedIpcCaller(String),
}

impl fmt::Display for SecurityError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidWorkbenchUrl(msg) => write!(f, "invalid workbench URL: {msg}"),
            Self::NonLoopbackHost(host) => {
                write!(f, "workbench host must be loopback (127.0.0.1 / localhost / [::1]): {host}")
            }
            Self::InvalidPort(port) => write!(f, "invalid workbench port: {port}"),
            Self::InvalidExternalUrl(msg) => write!(f, "invalid external URL: {msg}"),
            Self::UntrustedIpcCaller(msg) => write!(f, "untrusted IPC caller: {msg}"),
        }
    }
}

impl std::error::Error for SecurityError {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NavigationDecision {
    Allow,
    OpenExternal(Url),
    Deny(String),
}

#[derive(Debug, Clone)]
pub struct WorkbenchPolicy {
    workbench_url: Url,
    origin: String,
    scheme: String,
    control_token: Option<String>,
    allowed_ports: BTreeSet<u16>,
}

impl WorkbenchPolicy {
    pub fn from_inputs(
        raw_url: Option<&str>,
        port: Option<u16>,
        cli_token: Option<&str>,
        env_token: Option<&str>,
        extra_ports: &[u16],
    ) -> Result<Self, SecurityError> {
        let initial = match raw_url.map(str::trim).filter(|s| !s.is_empty()) {
            Some(url_str) => parse_workbench_url(url_str)?,
            None => {
                let effective_port = port.unwrap_or(DEFAULT_WORKBENCH_PORT);
                if effective_port == 0 {
                    return Err(SecurityError::InvalidPort("0".to_string()));
                }
                parse_workbench_url(&format!("http://127.0.0.1:{effective_port}/"))?
            }
        };

        let (clean_url, query_token) = strip_control_token_query(&initial);
        let primary_port = clean_url
            .port_or_known_default()
            .ok_or_else(|| SecurityError::InvalidPort("missing port".to_string()))?;

        let mut allowed_ports = BTreeSet::new();
        allowed_ports.insert(primary_port);
        for &extra in extra_ports {
            if extra > 0 {
                allowed_ports.insert(extra);
            }
        }

        let control_token = cli_token
            .and_then(non_empty_trimmed)
            .or_else(|| env_token.and_then(non_empty_trimmed))
            .or(query_token);

        let origin = clean_url.origin().ascii_serialization();
        let scheme = clean_url.scheme().to_string();

        Ok(Self {
            workbench_url: clean_url,
            origin,
            scheme,
            control_token,
            allowed_ports,
        })
    }

    pub fn workbench_url(&self) -> &Url {
        &self.workbench_url
    }

    pub fn origin(&self) -> &str {
        &self.origin
    }

    pub fn control_token(&self) -> Option<&str> {
        self.control_token.as_deref()
    }

    pub fn allowed_ports(&self) -> &BTreeSet<u16> {
        &self.allowed_ports
    }

    /// Strict origin check for privileged IPC & drag-drop events:
    /// must match the exact primary workbench scheme, loopback host, and port
    /// (never trusts `--allowed-port` extra ports or alternate loopback hostnames).
    pub fn is_trusted_ipc_origin(&self, candidate: &Url) -> bool {
        if has_credentials(candidate) || !is_loopback_url(candidate) {
            return false;
        }
        candidate.origin().ascii_serialization() == self.origin
    }

    /// Builds the `PILOT_LOCAL_GUARD` HttpOnly + SameSite=Strict cookie matching
    /// `LocalControlGuard` / `RemoteAccessFilter` for injection before workbench load.
    pub fn local_control_cookie(&self) -> Option<Cookie<'static>> {
        let token = self.control_token.as_deref()?;
        self.build_local_control_cookie(token)
    }

    /// Builds a `PILOT_LOCAL_GUARD` cookie for a freshly rotated server token while
    /// preserving the exact macOS-safe `Secure` semantics for this workbench origin.
    pub fn build_local_control_cookie(&self, raw_token: &str) -> Option<Cookie<'static>> {
        let token = non_empty_trimmed(raw_token)?;
        let domain = self.cookie_domain()?;
        let mut builder = Cookie::build((LOCAL_CONTROL_COOKIE_NAME, token))
            .domain(domain)
            .path("/")
            .http_only(true)
            .same_site(SameSite::Strict);
        // Only emit Secure on HTTPS origins. On macOS, wry maps `Some(false)` to
        // `NSHTTPCookieSecure = "FALSE"`, and Foundation treats ANY presence of that key as
        // `isSecure == true`, which blocks sending the cookie over http://127.0.0.1 and prevents
        // HTTP Set-Cookie refreshes from overwriting it.
        if self.scheme == "https" {
            builder = builder.secure(true);
        }
        Some(builder.build())
    }

    /// Fallback one-time bootstrap URL used only if native `set_cookie` fails:
    /// hits `RemoteAccessFilter`'s `GET /?controlToken=...` which sets the HttpOnly
    /// SameSite=Strict cookie and immediately responds with `302 /` (`Referrer-Policy: no-referrer`).
    pub fn control_exchange_url(&self) -> Option<Url> {
        let token = self.control_token.as_deref()?;
        self.build_control_exchange_url(token)
    }

    pub fn build_control_exchange_url(&self, raw_token: &str) -> Option<Url> {
        let token = non_empty_trimmed(raw_token)?;
        let mut exchange = self.workbench_url.clone();
        exchange.set_path("/");
        exchange.set_query(None);
        exchange.set_fragment(None);
        exchange
            .query_pairs_mut()
            .append_pair("controlToken", &token);
        Some(exchange)
    }

    fn cookie_domain(&self) -> Option<String> {
        match self.workbench_url.host()? {
            Host::Domain(domain) => Some(domain.to_ascii_lowercase()),
            Host::Ipv4(ip) => Some(ip.to_string()),
            Host::Ipv6(ip) => Some(ip.to_string()),
        }
    }

    pub fn is_authorized_navigation_url(&self, candidate: &Url) -> bool {
        if candidate.scheme() != self.scheme {
            return false;
        }
        if has_credentials(candidate) {
            return false;
        }
        if !is_loopback_url(candidate) {
            return false;
        }
        match candidate.port_or_known_default() {
            Some(port) => self.allowed_ports.contains(&port),
            None => false,
        }
    }

    pub fn decide_navigation(&self, candidate: &Url) -> NavigationDecision {
        if self.is_authorized_navigation_url(candidate) {
            return NavigationDecision::Allow;
        }
        if has_credentials(candidate) {
            return NavigationDecision::Deny(
                "URLs with embedded credentials are not allowed".to_string(),
            );
        }
        match candidate.scheme() {
            "http" | "https" => {
                if candidate.as_str().len() > MAX_EXTERNAL_URL_LEN {
                    NavigationDecision::Deny("external URL exceeds maximum length".to_string())
                } else {
                    NavigationDecision::OpenExternal(candidate.clone())
                }
            }
            other => NavigationDecision::Deny(format!("blocked unsupported scheme: {other}")),
        }
    }

    /// Resolves a workspace navigation target against the authorized loopback workbench.
    /// Accepts safe relative paths (starting with `/` but not `//`) or an explicit URL
    /// that already satisfies `is_authorized_navigation_url`.
    pub fn resolve_workspace_url(&self, target: Option<&str>) -> Result<Url, SecurityError> {
        let Some(raw) = target.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(self.workbench_url.clone());
        };
        if raw.starts_with("//") {
            return Err(SecurityError::InvalidWorkbenchUrl(
                "protocol-relative URLs are forbidden".to_string(),
            ));
        }
        if raw.starts_with('/') {
            let joined = self
                .workbench_url
                .join(raw)
                .map_err(|err| SecurityError::InvalidWorkbenchUrl(err.to_string()))?;
            let (clean, _) = strip_control_token_query(&joined);
            if self.is_authorized_navigation_url(&clean) {
                return Ok(clean);
            }
            return Err(SecurityError::InvalidWorkbenchUrl(
                "resolved workspace URL escaped loopback policy".to_string(),
            ));
        }
        let parsed = Url::parse(raw)
            .map_err(|err| SecurityError::InvalidWorkbenchUrl(err.to_string()))?;
        let (clean, _) = strip_control_token_query(&parsed);
        if self.is_authorized_navigation_url(&clean) {
            Ok(clean)
        } else {
            Err(SecurityError::NonLoopbackHost(clean.to_string()))
        }
    }
}

pub fn parse_workbench_url(raw: &str) -> Result<Url, SecurityError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(SecurityError::InvalidWorkbenchUrl("URL is empty".to_string()));
    }
    let parsed = Url::parse(trimmed)
        .map_err(|err| SecurityError::InvalidWorkbenchUrl(err.to_string()))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(SecurityError::InvalidWorkbenchUrl(format!(
            "unsupported scheme: {}",
            parsed.scheme()
        )));
    }
    if has_credentials(&parsed) {
        return Err(SecurityError::InvalidWorkbenchUrl(
            "credentials in workbench URL are forbidden".to_string(),
        ));
    }
    if !is_loopback_url(&parsed) {
        return Err(SecurityError::NonLoopbackHost(
            parsed.host_str().unwrap_or("<missing>").to_string(),
        ));
    }
    if parsed.port_or_known_default().is_none() {
        return Err(SecurityError::InvalidPort("missing port".to_string()));
    }
    Ok(parsed)
}

pub fn is_loopback_host(host: &str) -> bool {
    let normalized = host.trim().to_ascii_lowercase();
    let unbracketed = normalized
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .unwrap_or(&normalized);
    matches!(unbracketed, "127.0.0.1" | "localhost" | "::1")
}

pub fn is_loopback_url(url: &Url) -> bool {
    match url.host() {
        Some(Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(ip)) => ip.octets() == [127, 0, 0, 1],
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

pub fn validate_external_http_url(raw: &str) -> Result<Url, SecurityError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_EXTERNAL_URL_LEN {
        return Err(SecurityError::InvalidExternalUrl(
            "URL must be non-empty and within length limits".to_string(),
        ));
    }
    let parsed = Url::parse(trimmed)
        .map_err(|err| SecurityError::InvalidExternalUrl(err.to_string()))?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return Err(SecurityError::InvalidExternalUrl(format!(
            "only http/https external URLs are permitted, got {}",
            parsed.scheme()
        )));
    }
    if has_credentials(&parsed) {
        return Err(SecurityError::InvalidExternalUrl(
            "external URLs must not contain embedded credentials".to_string(),
        ));
    }
    Ok(parsed)
}

pub fn is_trusted_window_label(label: &str) -> bool {
    if label == "main" {
        return true;
    }
    match label.strip_prefix("workspace-") {
        Some(suffix) if !suffix.is_empty() && suffix.len() <= 48 => suffix
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        _ => false,
    }
}

pub fn verify_ipc_caller(
    policy: &WorkbenchPolicy,
    webview_url: &Url,
    window_label: &str,
    is_main_frame: bool,
) -> Result<(), SecurityError> {
    if !is_main_frame {
        return Err(SecurityError::UntrustedIpcCaller(
            "subframe IPC invocation is forbidden".to_string(),
        ));
    }
    if !is_trusted_window_label(window_label) {
        return Err(SecurityError::UntrustedIpcCaller(format!(
            "untrusted window label: {window_label}"
        )));
    }
    if !policy.is_trusted_ipc_origin(webview_url) {
        return Err(SecurityError::UntrustedIpcCaller(format!(
            "caller origin does not match primary workbench origin {}: {}",
            policy.origin(),
            webview_url.origin().ascii_serialization()
        )));
    }
    Ok(())
}

pub fn constant_time_eq(left: &[u8], right: &[u8]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&a, &b) in left.iter().zip(right.iter()) {
        diff |= a ^ b;
    }
    diff == 0
}

pub fn sanitize_dropped_paths(paths: Vec<PathBuf>) -> Vec<String> {
    paths
        .into_iter()
        .filter_map(|path| {
            let text = path.to_string_lossy().trim().to_string();
            if text.is_empty() || is_unc_network_path(&text) {
                return None;
            }
            Some(text)
        })
        .take(MAX_DROPPED_PATHS)
        .collect()
}

pub fn sanitize_notification_text(raw: &str, max_chars: usize) -> String {
    let cleaned: String = raw
        .chars()
        .filter(|ch| !ch.is_control() || *ch == '\n' || *ch == '\t')
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.chars().count() <= max_chars {
        return trimmed.to_string();
    }
    let prefix: String = trimmed.chars().take(max_chars.saturating_sub(1)).collect();
    format!("{prefix}…")
}

fn is_unc_network_path(path: &str) -> bool {
    path.starts_with(r"\\") || path.starts_with("//")
}

fn has_credentials(url: &Url) -> bool {
    !url.username().is_empty() || url.password().is_some()
}

fn non_empty_trimmed(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn strip_control_token_query(url: &Url) -> (Url, Option<String>) {
    let mut clean = url.clone();
    let mut extracted = None;
    let mut saw_control_token_key = false;
    let mut kept = Vec::new();
    for (k, v) in url.query_pairs() {
        if k == "controlToken" {
            saw_control_token_key = true;
            if extracted.is_none() {
                extracted = non_empty_trimmed(&v);
            }
        } else {
            kept.push((k.into_owned(), v.into_owned()));
        }
    }
    if saw_control_token_key {
        if kept.is_empty() {
            clean.set_query(None);
        } else {
            let mut pairs = clean.query_pairs_mut();
            pairs.clear();
            for (k, v) in kept {
                pairs.append_pair(&k, &v);
            }
        }
    }
    (clean, extracted)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_only_loopback_workbench_origins_and_strips_query_token() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:10420/app?controlToken=secret123&view=chat"),
            None,
            None,
            None,
            &[10421],
        )
        .expect("loopback URL should be accepted");

        assert_eq!(policy.origin(), "http://127.0.0.1:10420");
        assert_eq!(policy.workbench_url().as_str(), "http://127.0.0.1:10420/app?view=chat");
        assert_eq!(policy.control_token(), Some("secret123"));
        assert!(policy.allowed_ports().contains(&10420));
        assert!(policy.allowed_ports().contains(&10421));

        let ipv6 = WorkbenchPolicy::from_inputs(
            Some("https://[::1]:12800/"),
            None,
            Some("cli-tok"),
            Some("env-tok"),
            &[],
        )
        .expect("IPv6 loopback should be accepted");
        assert_eq!(ipv6.origin(), "https://[::1]:12800");
        assert_eq!(ipv6.control_token(), Some("cli-tok"));

        let localhost = WorkbenchPolicy::from_inputs(
            Some("http://localhost:9999/"),
            None,
            None,
            Some("env-tok"),
            &[],
        )
        .expect("localhost should be accepted");
        assert_eq!(localhost.origin(), "http://localhost:9999");
        assert_eq!(localhost.control_token(), Some("env-tok"));
    }

    #[test]
    fn rejects_non_loopback_or_credentialed_workbench_urls() {
        for bad in [
            "http://example.com:9999/",
            "http://127.0.0.1.evil.test:9999/",
            "http://192.168.1.10:9999/",
            "http://0.0.0.0:9999/",
            "http://user:pass@127.0.0.1:9999/",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,<h1>hi</h1>",
        ] {
            assert!(
                WorkbenchPolicy::from_inputs(Some(bad), None, None, None, &[]).is_err(),
                "must reject workbench URL: {bad}"
            );
        }
    }

    #[test]
    fn navigation_policy_routes_external_links_to_browser_and_blocks_dangerous_schemes() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/"),
            None,
            None,
            None,
            &[10000],
        )
        .unwrap();

        assert_eq!(
            policy.decide_navigation(&Url::parse("http://127.0.0.1:9999/sessions/1").unwrap()),
            NavigationDecision::Allow
        );
        assert_eq!(
            policy.decide_navigation(&Url::parse("http://localhost:10000/preview").unwrap()),
            NavigationDecision::Allow
        );

        // Unauthorized loopback port must not be navigated inside the privileged workbench
        assert!(matches!(
            policy.decide_navigation(&Url::parse("http://127.0.0.1:8888/").unwrap()),
            NavigationDecision::OpenExternal(_)
        ));
        // External HTTPS link opens in default OS browser
        assert!(matches!(
            policy.decide_navigation(&Url::parse("https://github.com/zzl-qz/Pilot").unwrap()),
            NavigationDecision::OpenExternal(_)
        ));
        // Dangerous schemes & credentials denied outright
        for denied in [
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,evil",
            "ftp://example.com/file",
            "https://user:pass@example.com/",
        ] {
            assert!(
                matches!(
                    policy.decide_navigation(&Url::parse(denied).unwrap()),
                    NavigationDecision::Deny(_)
                ),
                "must deny dangerous navigation: {denied}"
            );
        }
    }

    #[test]
    fn verify_ipc_caller_blocks_subframes_untrusted_origins_and_rogue_windows() {
        let policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/"),
            None,
            None,
            None,
            &[10000],
        )
        .unwrap();
        let trusted = Url::parse("http://127.0.0.1:9999/chat").unwrap();
        let extra_port = Url::parse("http://127.0.0.1:10000/preview").unwrap();
        let alt_loopback_host = Url::parse("http://localhost:9999/chat").unwrap();
        let ipv6_loopback_host = Url::parse("http://[::1]:9999/chat").unwrap();
        let untrusted = Url::parse("https://evil.example/phish").unwrap();
        let wrong_port = Url::parse("http://127.0.0.1:9998/").unwrap();
        let wrong_scheme = Url::parse("https://127.0.0.1:9999/").unwrap();

        assert!(verify_ipc_caller(&policy, &trusted, "main", true).is_ok());
        assert!(verify_ipc_caller(&policy, &trusted, "workspace-1", true).is_ok());

        // --allowed-port extra port is allowed for navigation, but MUST be denied privileged IPC
        assert_eq!(
            policy.decide_navigation(&extra_port),
            NavigationDecision::Allow
        );
        assert!(verify_ipc_caller(&policy, &extra_port, "main", true).is_err());

        // Different loopback hostname MUST be denied privileged IPC
        assert!(verify_ipc_caller(&policy, &alt_loopback_host, "main", true).is_err());
        assert!(verify_ipc_caller(&policy, &ipv6_loopback_host, "main", true).is_err());

        // Subframe denied even on trusted origin
        assert!(verify_ipc_caller(&policy, &trusted, "main", false).is_err());
        // Rogue window label denied
        assert!(verify_ipc_caller(&policy, &trusted, "popup-evil", true).is_err());
        assert!(verify_ipc_caller(&policy, &trusted, "workspace-../bad", true).is_err());
        // Untrusted origin / port / scheme denied
        assert!(verify_ipc_caller(&policy, &untrusted, "main", true).is_err());
        assert!(verify_ipc_caller(&policy, &wrong_port, "main", true).is_err());
        assert!(verify_ipc_caller(&policy, &wrong_scheme, "main", true).is_err());
    }

    #[test]
    fn builds_httponly_strict_local_control_cookie_and_strips_empty_control_token() {
        let http_policy = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/?controlToken=&view=chat"),
            None,
            None,
            Some("guard-secret-xyz"),
            &[],
        )
        .unwrap();
        // Empty ?controlToken= key must still be stripped from the workbench URL
        assert_eq!(
            http_policy.workbench_url().as_str(),
            "http://127.0.0.1:9999/?view=chat"
        );
        let cookie = http_policy
            .local_control_cookie()
            .expect("cookie should be built when control token exists");
        assert_eq!(cookie.name(), LOCAL_CONTROL_COOKIE_NAME);
        assert_eq!(cookie.value(), "guard-secret-xyz");
        assert_eq!(cookie.domain(), Some("127.0.0.1"));
        assert_eq!(cookie.path(), Some("/"));
        assert_eq!(cookie.http_only(), Some(true));
        assert_eq!(cookie.same_site(), Some(SameSite::Strict));
        // Must remain None (not Some(false)) for HTTP origins so macOS WKWebView never marks it Secure.
        assert_eq!(cookie.secure(), None);
        assert_eq!(
            http_policy.control_exchange_url().unwrap().as_str(),
            "http://127.0.0.1:9999/?controlToken=guard-secret-xyz"
        );

        let https_ipv6 = WorkbenchPolicy::from_inputs(
            Some("https://[::1]:12800/?controlToken=   "),
            None,
            Some("tok-tls"),
            None,
            &[],
        )
        .unwrap();
        assert_eq!(https_ipv6.workbench_url().as_str(), "https://[::1]:12800/");
        let tls_cookie = https_ipv6.local_control_cookie().unwrap();
        assert_eq!(tls_cookie.secure(), Some(true));
        assert_eq!(tls_cookie.domain(), Some("::1"));

        let no_token = WorkbenchPolicy::from_inputs(
            Some("http://127.0.0.1:9999/?controlToken="),
            None,
            None,
            None,
            &[],
        )
        .unwrap();
        assert_eq!(no_token.workbench_url().as_str(), "http://127.0.0.1:9999/");
        assert!(no_token.local_control_cookie().is_none());
        assert!(no_token.control_exchange_url().is_none());
    }

    #[test]
    fn resolve_workspace_url_allows_relative_and_rejects_escapes() {
        let policy =
            WorkbenchPolicy::from_inputs(Some("http://127.0.0.1:9999/"), None, None, None, &[])
                .unwrap();

        assert_eq!(
            policy.resolve_workspace_url(Some("/?workspace=alpha")).unwrap().as_str(),
            "http://127.0.0.1:9999/?workspace=alpha"
        );
        assert_eq!(
            policy
                .resolve_workspace_url(Some("http://127.0.0.1:9999/sessions/2?controlToken=leak"))
                .unwrap()
                .as_str(),
            "http://127.0.0.1:9999/sessions/2"
        );
        assert!(policy.resolve_workspace_url(Some("//evil.example/x")).is_err());
        assert!(policy.resolve_workspace_url(Some("https://evil.example/x")).is_err());
        assert!(policy.resolve_workspace_url(Some("http://127.0.0.1:8080/")).is_err());
    }

    #[test]
    fn sanitize_dropped_paths_filters_unc_and_empty_entries() {
        let sanitized = sanitize_dropped_paths(vec![
            PathBuf::from("/Users/demo/project/README.md"),
            PathBuf::from(r"\\evil-server\share\payload.exe"),
            PathBuf::from("//evil-server/share/payload"),
            PathBuf::from("   "),
            PathBuf::from(r"C:\Projects\pilot\Cargo.toml"),
        ]);
        assert_eq!(
            sanitized,
            vec![
                "/Users/demo/project/README.md".to_string(),
                r"C:\Projects\pilot\Cargo.toml".to_string(),
            ]
        );
    }

    #[test]
    fn constant_time_eq_and_loopback_host_checks() {
        assert!(constant_time_eq(b"token-abc", b"token-abc"));
        assert!(!constant_time_eq(b"token-abc", b"token-abd"));
        assert!(!constant_time_eq(b"token", b"token-longer"));

        assert!(is_loopback_host("127.0.0.1"));
        assert!(is_loopback_host("LOCALHOST"));
        assert!(is_loopback_host("[::1]"));
        assert!(is_loopback_host("::1"));
        assert!(!is_loopback_host("127.0.0.1.evil.test"));
        assert!(!is_loopback_host("10.0.0.1"));
    }
}
