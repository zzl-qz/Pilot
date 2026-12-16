use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use reqwest::header::{HeaderMap, HeaderValue, ACCEPT, ACCEPT_LANGUAGE, LOCATION, USER_AGENT};
use reqwest::redirect::Policy;
use reqwest::{Client, Proxy};
use tokio::net::lookup_host;
use url::Url;

pub const MAX_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
const MAX_REDIRECTS: usize = 3;
const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
pub const API_BOT_USER_AGENT: &str =
    "PilotWebSearch/2.0 (https://github.com/pilot-agent/pilot; contact@pilot.local)";

#[derive(Debug, Clone, Copy)]
pub struct FetchPolicy {
    pub allow_private_for_tests: bool,
    pub strict_redirects_for_tests: bool,
}

impl FetchPolicy {
    pub const STRICT: Self = Self {
        allow_private_for_tests: false,
        strict_redirects_for_tests: true,
    };

    #[cfg(test)]
    pub const TEST_LOCAL: Self = Self {
        allow_private_for_tests: true,
        strict_redirects_for_tests: false,
    };

    /// Allows initial connection to a local mock server while still validating
    /// every redirect hop under full `STRICT` SSRF rules.
    #[cfg(test)]
    pub const TEST_LOCAL_STRICT_REDIRECTS: Self = Self {
        allow_private_for_tests: true,
        strict_redirects_for_tests: true,
    };
}

/// Validates URL syntax, scheme, absence of embedded credentials, hostname, and resolved IPs
/// against SSRF into loopback, RFC1918 private, link-local/cloud-metadata, and reserved ranges.
pub async fn validate_public_url(raw: &str, policy: FetchPolicy) -> Result<Url, String> {
    let parsed = Url::parse(raw.trim()).map_err(|e| format!("Invalid URL: {e}"))?;
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err(format!("Unsupported URL scheme '{scheme}': only http/https allowed"));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("URLs with embedded credentials are not allowed".to_string());
    }
    let host = parsed
        .host_str()
        .ok_or_else(|| "URL is missing a hostname".to_string())?;
    let port = parsed.port_or_known_default().unwrap_or(80);

    if policy.allow_private_for_tests {
        return Ok(parsed);
    }

    validate_hostname(host)?;

    // Check IP literal first before DNS lookup.
    let unbracketed = host.trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = unbracketed.parse::<IpAddr>() {
        if is_blocked_ip(ip) {
            return Err(format!("Blocked non-public IP address: {ip}"));
        }
        return Ok(parsed);
    }

    // Resolve DNS and reject if ANY returned address is private/loopback/link-local.
    // Validated public domains resolving into RFC 2544 (198.18.0.0/15) are permitted so OS-level
    // TUN Fake-IP proxies (Clash/Mihomo/Surge/Sing-box) work seamlessly while raw IP literals and
    // loopback/RFC1918/cloud-metadata targets remain strictly blocked.
    let resolved: Vec<SocketAddr> = lookup_host((host, port))
        .await
        .map_err(|e| format!("DNS resolution failed for '{host}': {e}"))?
        .collect();
    if resolved.is_empty() {
        return Err(format!("DNS resolution returned no addresses for '{host}'"));
    }
    for addr in &resolved {
        if is_blocked_resolved_ip(host, addr.ip()) {
            return Err(format!(
                "Blocked SSRF target '{host}' resolving to non-public IP {}",
                addr.ip()
            ));
        }
    }

    Ok(parsed)
}

/// Validates an optional proxy URL (must be http/https/socks5/socks5h without embedded credentials
/// and not pointing at cloud metadata or link-local ranges).
pub fn validate_proxy_url(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    let parsed = Url::parse(trimmed).map_err(|e| format!("Invalid proxy URL: {e}"))?;
    let scheme = parsed.scheme();
    if !matches!(scheme, "http" | "https" | "socks5" | "socks5h") {
        return Err(format!("Unsupported proxy scheme '{scheme}'"));
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("Proxy URL with embedded credentials is not allowed".to_string());
    }
    let raw_host = parsed
        .host_str()
        .ok_or_else(|| "Proxy URL missing host".to_string())?;
    let host = raw_host
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .trim_end_matches('.')
        .to_ascii_lowercase();
    if host.is_empty() {
        return Err("Proxy URL missing host".to_string());
    }
    if host == "metadata.google.internal"
        || host == "metadata.goog"
        || host == "instance-data"
        || host == "metadata.azure.com"
        || host == "metadata"
        || host.ends_with(".metadata.google.internal")
    {
        return Err("Proxy URL cannot target cloud metadata endpoints".to_string());
    }
    if let Ok(ip) = host.parse::<IpAddr>() {
        if is_proxy_metadata_ip(ip) {
            return Err(format!(
                "Proxy URL cannot target link-local or cloud metadata IP '{ip}'"
            ));
        }
    }
    Ok(trimmed.to_string())
}

fn is_proxy_metadata_ipv4(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    // 169.254.0.0/16 (link-local & cloud metadata) or 0.0.0.0/8 (unspecified)
    (a == 169 && b == 254) || a == 0
}

fn is_proxy_metadata_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_proxy_metadata_ipv4(v4),
        IpAddr::V6(v6) => {
            if v6.is_unspecified() {
                return true;
            }
            if let Some(v4) = v6.to_ipv4_mapped().or_else(|| v6.to_ipv4()) {
                return is_proxy_metadata_ipv4(v4);
            }
            let segs = v6.segments();
            // NAT64 well-known prefix 64:ff9b::/96 -> inspect embedded IPv4
            if segs[0] == 0x0064 && segs[1] == 0xff9b && segs[2..6] == [0, 0, 0, 0] {
                let embedded = Ipv4Addr::from((u32::from(segs[6]) << 16) | u32::from(segs[7]));
                return is_proxy_metadata_ipv4(embedded);
            }
            // NAT64 local-use 64:ff9b:1::/48 -> block as metadata/internal risk
            if segs[0] == 0x0064 && segs[1] == 0xff9b && segs[2] == 0x0001 {
                return true;
            }
            // 6to4 (2002::/16) -> inspect embedded IPv4
            if segs[0] == 0x2002 {
                let embedded = Ipv4Addr::from((u32::from(segs[1]) << 16) | u32::from(segs[2]));
                return is_proxy_metadata_ipv4(embedded);
            }
            // IPv6 link-local fe80::/10
            (segs[0] & 0xffc0) == 0xfe80
        }
    }
}

fn validate_hostname(host: &str) -> Result<(), String> {
    let lower = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if lower.is_empty() {
        return Err("Empty hostname".to_string());
    }
    if lower == "localhost"
        || lower.ends_with(".localhost")
        || lower.ends_with(".local")
        || lower.ends_with(".internal")
        || lower == "metadata.google.internal"
        || lower == "metadata.goog"
        || lower == "instance-data"
    {
        return Err(format!("Blocked internal hostname '{host}'"));
    }
    Ok(())
}

pub fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_ipv4(v4),
        IpAddr::V6(v6) => is_blocked_ipv6(v6),
    }
}

/// Checks whether a DNS-resolved IP for an already-validated hostname must be blocked.
/// Allows RFC 2544 (`198.18.0.0/15`) Fake-IP addresses ONLY for multi-label public domain names
/// (used by Clash/Mihomo/Surge/Sing-box TUN proxies), while still blocking raw IP literals,
/// loopback, RFC 1918 LAN, link-local/cloud-metadata, CGNAT, and reserved ranges.
pub fn is_blocked_resolved_ip(host: &str, ip: IpAddr) -> bool {
    if !is_blocked_ip(ip) {
        return false;
    }
    if is_tun_fake_ip(ip) && is_multi_label_public_domain(host) {
        return false;
    }
    true
}

fn is_tun_fake_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let [a, b, _, _] = v4.octets();
            a == 198 && (18..=19).contains(&b)
        }
        IpAddr::V6(v6) => v6
            .to_ipv4_mapped()
            .map(|v4| {
                let [a, b, _, _] = v4.octets();
                a == 198 && (18..=19).contains(&b)
            })
            .unwrap_or(false),
    }
}

fn is_multi_label_public_domain(host: &str) -> bool {
    let trimmed = host.trim().trim_end_matches('.');
    trimmed.contains('.')
        && trimmed
            .trim_start_matches('[')
            .trim_end_matches(']')
            .parse::<IpAddr>()
            .is_err()
        && validate_hostname(trimmed).is_ok()
}

fn is_blocked_ipv4(ip: Ipv4Addr) -> bool {
    let [a, b, c, _d] = ip.octets();
    // 0.0.0.0/8 (unspecified/current network)
    if a == 0 {
        return true;
    }
    // 10.0.0.0/8 (RFC 1918)
    if a == 10 {
        return true;
    }
    // 100.64.0.0/10 (Carrier-grade NAT / RFC 6598)
    if a == 100 && (64..=127).contains(&b) {
        return true;
    }
    // 127.0.0.0/8 (loopback)
    if a == 127 {
        return true;
    }
    // 169.254.0.0/16 (link-local & cloud metadata)
    if a == 169 && b == 254 {
        return true;
    }
    // 172.16.0.0/12 (RFC 1918)
    if a == 172 && (16..=31).contains(&b) {
        return true;
    }
    // 192.0.0.0/24 (IETF protocol assignments) & 192.0.2.0/24 (TEST-NET-1)
    if a == 192 && b == 0 && (c == 0 || c == 2) {
        return true;
    }
    // 192.168.0.0/16 (RFC 1918)
    if a == 192 && b == 168 {
        return true;
    }
    // 198.18.0.0/15 (benchmarking) & 198.51.100.0/24 (TEST-NET-2)
    if a == 198 && ((18..=19).contains(&b) || (b == 51 && c == 100)) {
        return true;
    }
    // 203.0.113.0/24 (TEST-NET-3)
    if a == 203 && b == 0 && c == 113 {
        return true;
    }
    // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved + 255.255.255.255 broadcast)
    if a >= 224 {
        return true;
    }
    false
}

fn is_blocked_ipv6(ip: Ipv6Addr) -> bool {
    if ip.is_unspecified() || ip.is_loopback() || ip.is_multicast() {
        return true;
    }
    // Check both IPv4-mapped (::ffff:a.b.c.d) and deprecated IPv4-compatible (::a.b.c.d)
    if let Some(embedded_v4) = ip.to_ipv4_mapped().or_else(|| ip.to_ipv4()) {
        return is_blocked_ipv4(embedded_v4);
    }
    let segs = ip.segments();
    let seg0 = segs[0];
    // NAT64 well-known prefix 64:ff9b::/96 (RFC 6052) -> inspect embedded IPv4
    if seg0 == 0x0064 && segs[1] == 0xff9b && segs[2..6] == [0, 0, 0, 0] {
        let embedded = Ipv4Addr::from((u32::from(segs[6]) << 16) | u32::from(segs[7]));
        return is_blocked_ipv4(embedded);
    }
    // NAT64 local-use prefix 64:ff9b:1::/48 (RFC 8215)
    if seg0 == 0x0064 && segs[1] == 0xff9b && segs[2] == 0x0001 {
        return true;
    }
    // Discard-only prefix 100::/64 (RFC 6666)
    if seg0 == 0x0100 && segs[1] == 0 && segs[2] == 0 && segs[3] == 0 {
        return true;
    }
    // 6to4 prefix 2002::/16 -> inspect embedded IPv4
    if seg0 == 0x2002 {
        let embedded = Ipv4Addr::from((u32::from(segs[1]) << 16) | u32::from(segs[2]));
        return is_blocked_ipv4(embedded);
    }
    // Teredo tunneling 2001:0000::/32
    if seg0 == 0x2001 && segs[1] == 0x0000 {
        return true;
    }
    // fc00::/7 (Unique Local Address)
    if (seg0 & 0xfe00) == 0xfc00 {
        return true;
    }
    // fe80::/10 (Link-local)
    if (seg0 & 0xffc0) == 0xfe80 {
        return true;
    }
    // fec0::/10 (Deprecated site-local)
    if (seg0 & 0xffc0) == 0xfec0 {
        return true;
    }
    // 2001:db8::/32 (Documentation)
    if seg0 == 0x2001 && segs[1] == 0x0db8 {
        return true;
    }
    false
}

/// Connection-time DNS resolver that blocks non-public IPs to eliminate DNS rebinding SSRF.
pub struct SsrfSafeDnsResolver;

impl Resolve for SsrfSafeDnsResolver {
    fn resolve(&self, name: Name) -> Resolving {
        let host = name.as_str().to_string();
        Box::pin(async move {
            if let Err(msg) = validate_hostname(&host) {
                return Err(Box::new(io::Error::new(io::ErrorKind::PermissionDenied, msg))
                    as Box<dyn std::error::Error + Send + Sync>);
            }
            let resolved: Vec<SocketAddr> = lookup_host((host.as_str(), 0))
                .await
                .map_err(|e| Box::new(e) as Box<dyn std::error::Error + Send + Sync>)?
                .collect();
            if resolved.is_empty() {
                return Err(Box::new(io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("No DNS records for '{host}'"),
                )) as Box<dyn std::error::Error + Send + Sync>);
            }
            for addr in &resolved {
                if is_blocked_resolved_ip(&host, addr.ip()) {
                    return Err(Box::new(io::Error::new(
                        io::ErrorKind::PermissionDenied,
                        format!(
                            "Blocked SSRF DNS resolution for '{host}' -> {}",
                            addr.ip()
                        ),
                    )) as Box<dyn std::error::Error + Send + Sync>);
                }
            }
            let iter: Addrs = Box::new(resolved.into_iter());
            Ok(iter)
        })
    }
}

pub fn build_http_client(
    timeout: Duration,
    proxy_url: Option<&str>,
    policy: FetchPolicy,
) -> Result<Client, String> {
    let mut headers = HeaderMap::new();
    headers.insert(USER_AGENT, HeaderValue::from_static(DEFAULT_USER_AGENT));
    headers.insert(
        ACCEPT,
        HeaderValue::from_static("text/html,application/json,application/xml;q=0.9,*/*;q=0.8"),
    );
    headers.insert(ACCEPT_LANGUAGE, HeaderValue::from_static("zh-CN,zh;q=0.9,en;q=0.8"));

    let mut builder = Client::builder()
        .default_headers(headers)
        .connect_timeout(timeout.min(Duration::from_secs(5)))
        .timeout(timeout)
        .redirect(Policy::none());

    if let Some(raw_proxy) = proxy_url.filter(|s| !s.trim().is_empty()) {
        let valid_proxy = validate_proxy_url(raw_proxy)?;
        let proxy = Proxy::all(&valid_proxy).map_err(|e| format!("Invalid proxy config: {e}"))?;
        builder = builder.proxy(proxy);
    } else {
        builder = builder.no_proxy();
        if !policy.allow_private_for_tests {
            builder = builder.dns_resolver(Arc::new(SsrfSafeDnsResolver));
        }
    }

    builder
        .build()
        .map_err(|e| format!("Failed to build HTTP client: {e}"))
}

pub struct BoundedResponse {
    pub status: u16,
    pub final_url: String,
    pub body: String,
}

/// Performs an SSRF-safe GET request with manual redirect validation and a strict 2 MiB body cap.
pub async fn fetch_bounded_text(
    client: &Client,
    initial_url: &str,
    extra_headers: &[(&str, &str)],
    policy: FetchPolicy,
    max_bytes: usize,
) -> Result<BoundedResponse, String> {
    let cap = max_bytes.min(MAX_RESPONSE_BYTES);
    let mut current = validate_public_url(initial_url, policy).await?;

    for hop in 0..=MAX_REDIRECTS {
        let mut req = client.get(current.clone());
        for &(k, v) in extra_headers {
            req = req.header(k, v);
        }
        let mut resp = req
            .send()
            .await
            .map_err(|e| format!("HTTP request failed: {e}"))?;
        let status = resp.status();

        if status.is_redirection() {
            if hop == MAX_REDIRECTS {
                return Err("Too many HTTP redirects".to_string());
            }
            let loc = resp
                .headers()
                .get(LOCATION)
                .and_then(|v| v.to_str().ok())
                .ok_or_else(|| "Redirect response missing Location header".to_string())?;
            let next = current
                .join(loc)
                .map_err(|e| format!("Invalid redirect URL: {e}"))?;
            let redirect_policy = if policy.strict_redirects_for_tests {
                FetchPolicy::STRICT
            } else {
                policy
            };
            current = validate_public_url(next.as_str(), redirect_policy).await?;
            continue;
        }

        if let Some(len) = resp.content_length() {
            if len > cap as u64 {
                return Err(format!(
                    "Response Content-Length {len} exceeds {cap} byte safety limit"
                ));
            }
        }

        let mut buf = Vec::with_capacity(16 * 1024);
        while let Some(chunk) = resp
            .chunk()
            .await
            .map_err(|e| format!("Failed reading HTTP body: {e}"))?
        {
            if buf.len().saturating_add(chunk.len()) > cap {
                let remaining = cap.saturating_sub(buf.len());
                buf.extend_from_slice(&chunk[..remaining]);
                break;
            }
            buf.extend_from_slice(&chunk);
        }

        let body = String::from_utf8_lossy(&buf).into_owned();
        return Ok(BoundedResponse {
            status: status.as_u16(),
            final_url: current.to_string(),
            body,
        });
    }

    Err("Redirect loop exhausted".to_string())
}
