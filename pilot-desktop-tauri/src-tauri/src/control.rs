use crate::security::{constant_time_eq, SecurityError, WorkbenchPolicy, DEFAULT_WORKBENCH_PORT};
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::env;
use std::fmt;
use std::fs;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

pub const MAX_CONTROL_BODY_BYTES: usize = 1024 * 1024;
pub const MAX_CONTROL_HEADER_BYTES: usize = 16 * 1024;
const MAX_HEADER_LINES: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ControlError {
    BadArgs(String),
    Security(SecurityError),
    Io(String),
    Rejected(u16, String),
}

impl fmt::Display for ControlError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadArgs(msg) => write!(f, "invalid launch arguments: {msg}"),
            Self::Security(err) => write!(f, "{err}"),
            Self::Io(msg) => write!(f, "control I/O error: {msg}"),
            Self::Rejected(code, msg) => write!(f, "control request rejected ({code}): {msg}"),
        }
    }
}

impl std::error::Error for ControlError {}

impl From<SecurityError> for ControlError {
    fn from(value: SecurityError) -> Self {
        Self::Security(value)
    }
}

#[derive(Debug, Clone)]
pub struct LaunchConfig {
    pub policy: WorkbenchPolicy,
    pub control_port: u16,
    pub endpoint_file: Option<PathBuf>,
    pub minimize_to_tray: bool,
    pub disable_single_instance: bool,
}

impl LaunchConfig {
    pub fn from_process_env() -> Result<Self, ControlError> {
        let args: Vec<String> = env::args().skip(1).collect();
        let envs: HashMap<String, String> = env::vars().collect();
        Self::parse(&args, &envs)
    }

    pub fn parse(args: &[String], envs: &HashMap<String, String>) -> Result<Self, ControlError> {
        let mut cli_url: Option<String> = None;
        let mut cli_port: Option<u16> = None;
        let mut cli_token: Option<String> = None;
        let mut control_port: u16 = 0;
        let mut extra_ports: Vec<u16> = Vec::new();
        let mut endpoint_file: Option<PathBuf> = None;
        let mut minimize_to_tray = false;
        let mut disable_single_instance = false;

        let mut i = 0;
        while i < args.len() {
            let arg = args[i].as_str();
            if let Some(val) = arg.strip_prefix("--url=") {
                cli_url = Some(val.to_string());
            } else if arg == "--url" {
                cli_url = Some(next_value(args, &mut i, "--url")?);
            } else if let Some(val) = arg.strip_prefix("--port=") {
                cli_port = Some(parse_port(val, "--port")?);
            } else if arg == "--port" {
                let raw = next_value(args, &mut i, "--port")?;
                cli_port = Some(parse_port(&raw, "--port")?);
            } else if let Some(val) = arg.strip_prefix("--token=") {
                cli_token = Some(val.to_string());
            } else if arg == "--token" {
                cli_token = Some(next_value(args, &mut i, "--token")?);
            } else if let Some(val) = arg.strip_prefix("--control-port=") {
                control_port = parse_optional_port(val, "--control-port")?;
            } else if arg == "--control-port" {
                let raw = next_value(args, &mut i, "--control-port")?;
                control_port = parse_optional_port(&raw, "--control-port")?;
            } else if let Some(val) = arg.strip_prefix("--allowed-port=") {
                extra_ports.push(parse_port(val, "--allowed-port")?);
            } else if arg == "--allowed-port" {
                let raw = next_value(args, &mut i, "--allowed-port")?;
                extra_ports.push(parse_port(&raw, "--allowed-port")?);
            } else if let Some(val) = arg.strip_prefix("--endpoint-file=") {
                if !val.trim().is_empty() {
                    endpoint_file = Some(PathBuf::from(val.trim()));
                }
            } else if arg == "--endpoint-file" {
                let raw = next_value(args, &mut i, "--endpoint-file")?;
                if !raw.trim().is_empty() {
                    endpoint_file = Some(PathBuf::from(raw.trim()));
                }
            } else if arg == "--minimize-to-tray" {
                minimize_to_tray = true;
            } else if arg == "--disable-single-instance" {
                disable_single_instance = true;
            }
            i += 1;
        }

        let env_url = env_trimmed(envs, "PILOT_URL");
        let env_port = match env_trimmed(envs, "SERVER_PORT") {
            Some(raw) => Some(parse_port(&raw, "SERVER_PORT")?),
            None => None,
        };
        let env_token = env_trimmed(envs, "PILOT_CONTROL_TOKEN");

        if control_port == 0 {
            if let Some(raw) = env_trimmed(envs, "PILOT_DESKTOP_CONTROL_PORT") {
                control_port = parse_optional_port(&raw, "PILOT_DESKTOP_CONTROL_PORT")?;
            }
        }
        if let Some(raw_extra) = env_trimmed(envs, "PILOT_ALLOWED_PORTS") {
            for token in raw_extra.split(',').map(str::trim).filter(|s| !s.is_empty()) {
                extra_ports.push(parse_port(token, "PILOT_ALLOWED_PORTS")?);
            }
        }
        if endpoint_file.is_none() {
            endpoint_file = resolve_endpoint_path(envs);
        }
        if !minimize_to_tray && env_trimmed(envs, "PILOT_MINIMIZE_TO_TRAY").as_deref() == Some("1")
        {
            minimize_to_tray = true;
        }
        if !disable_single_instance
            && env_trimmed(envs, "PILOT_DISABLE_SINGLE_INSTANCE").as_deref() == Some("1")
        {
            disable_single_instance = true;
        }

        let effective_url = cli_url.or(env_url);
        let effective_port = cli_port.or(env_port).or(Some(DEFAULT_WORKBENCH_PORT));
        let policy = WorkbenchPolicy::from_inputs(
            effective_url.as_deref(),
            effective_port,
            cli_token.as_deref(),
            env_token.as_deref(),
            &extra_ports,
        )?;

        Ok(Self {
            policy,
            control_port,
            endpoint_file,
            minimize_to_tray,
            disable_single_instance,
        })
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct OpenWorkspaceRequest {
    pub path: Option<String>,
    pub url: Option<String>,
    pub title: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SyncControlTokenRequest {
    pub control_token: Option<String>,
    pub focus: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusSnapshot {
    pub ok: bool,
    pub runtime: String,
    pub version: String,
    pub pid: u32,
    pub control_port: u16,
    pub workbench_origin: String,
    pub open_windows: Vec<String>,
    pub minimize_to_tray: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActionResult {
    pub ok: bool,
    pub action: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub window_label: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
}

pub trait ControlHandler: Send + Sync + 'static {
    fn status(&self) -> StatusSnapshot;
    fn focus_main(&self) -> Result<ActionResult, ControlError>;
    fn open_workspace(&self, req: OpenWorkspaceRequest) -> Result<ActionResult, ControlError>;
    fn sync_control_token(&self, req: SyncControlTokenRequest)
        -> Result<ActionResult, ControlError>;
    fn request_shutdown(&self) -> Result<ActionResult, ControlError>;
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EndpointDescriptor {
    pub pid: u32,
    pub start_millis: u64,
    pub cdp_port: u16,
    pub control_port: u16,
    pub token: String,
    pub runtime: String,
    pub host: String,
    #[serde(default)]
    pub workbench_origin: String,
}

pub fn generate_control_token() -> String {
    let mut bytes = [0u8; 24];
    OsRng.fill_bytes(&mut bytes);
    let mut out = String::with_capacity(48);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

pub fn current_epoch_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn write_endpoint_file(path: &Path, descriptor: &EndpointDescriptor) -> Result<(), ControlError> {
    let parent = path
        .parent()
        .ok_or_else(|| ControlError::Io("endpoint path has no parent directory".to_string()))?;
    fs::create_dir_all(parent).map_err(|e| ControlError::Io(e.to_string()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
    }

    let payload = serde_json::to_string(descriptor)
        .map_err(|e| ControlError::Io(format!("failed to serialize endpoint: {e}")))?;
    let temp_name = format!(
        ".{}.tmp-{}",
        path.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("desktop-browser.json"),
        std::process::id()
    );
    let temp_path = parent.join(temp_name);

    {
        let mut file = create_restricted_file(&temp_path)?;
        file.write_all(payload.as_bytes())
            .map_err(|e| ControlError::Io(e.to_string()))?;
        file.sync_all().map_err(|e| ControlError::Io(e.to_string()))?;
    }

    replace_file_cross_platform(&temp_path, path).map_err(|e| {
        let _ = fs::remove_file(&temp_path);
        ControlError::Io(e.to_string())
    })?;

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

/// Replaces `dst` with `src` across Unix and Windows (where `fs::rename` fails if `dst` already exists).
fn replace_file_cross_platform(src: &Path, dst: &Path) -> io::Result<()> {
    match fs::rename(src, dst) {
        Ok(()) => Ok(()),
        Err(_err) if cfg!(windows) && dst.exists() => {
            let _ = fs::remove_file(dst);
            fs::rename(src, dst)
        }
        Err(err) => Err(err),
    }
}

pub fn remove_endpoint_file(path: &Path, expected_pid: u32) {
    let Ok(raw) = fs::read_to_string(path) else {
        return;
    };
    let Ok(parsed) = serde_json::from_str::<serde_json::Value>(&raw) else {
        return;
    };
    if parsed.get("pid").and_then(|v| v.as_u64()) == Some(u64::from(expected_pid)) {
        let _ = fs::remove_file(path);
    }
}

fn create_restricted_file(path: &Path) -> Result<fs::File, ControlError> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .mode(0o600)
            .open(path)
            .map_err(|e| ControlError::Io(e.to_string()))
    }
    #[cfg(not(unix))]
    {
        fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(path)
            .map_err(|e| ControlError::Io(e.to_string()))
    }
}

pub struct ControlServer {
    port: u16,
    token: String,
    stop: Arc<AtomicBool>,
    handle: Option<JoinHandle<()>>,
}

impl ControlServer {
    pub fn start(
        requested_port: u16,
        token: String,
        handler: Arc<dyn ControlHandler>,
    ) -> Result<Self, ControlError> {
        let addr = SocketAddr::from(([127, 0, 0, 1], requested_port));
        let listener =
            TcpListener::bind(addr).map_err(|e| ControlError::Io(format!("bind {addr}: {e}")))?;
        let bound_port = listener
            .local_addr()
            .map_err(|e| ControlError::Io(e.to_string()))?
            .port();
        listener
            .set_nonblocking(true)
            .map_err(|e| ControlError::Io(e.to_string()))?;

        let stop = Arc::new(AtomicBool::new(false));
        let stop_flag = Arc::clone(&stop);
        let expected_token = token.clone();

        let handle = thread::Builder::new()
            .name("pilot-tauri-control".to_string())
            .spawn(move || {
                while !stop_flag.load(Ordering::Acquire) {
                    match listener.accept() {
                        Ok((stream, _peer)) => {
                            let _ = stream.set_nonblocking(false);
                            let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                            let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                            handle_connection(stream, &expected_token, handler.as_ref());
                        }
                        Err(err) if err.kind() == io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(25));
                        }
                        Err(_) => {
                            if stop_flag.load(Ordering::Acquire) {
                                break;
                            }
                            thread::sleep(Duration::from_millis(50));
                        }
                    }
                }
            })
            .map_err(|e| ControlError::Io(e.to_string()))?;

        Ok(Self {
            port: bound_port,
            token,
            stop,
            handle: Some(handle),
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn token(&self) -> &str {
        &self.token
    }

    pub fn shutdown(&mut self) {
        self.stop.store(true, Ordering::Release);
        let _ = TcpStream::connect_timeout(
            &SocketAddr::from(([127, 0, 0, 1], self.port)),
            Duration::from_millis(100),
        );
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

impl Drop for ControlServer {
    fn drop(&mut self) {
        self.shutdown();
    }
}

struct HttpRequest {
    method: String,
    path: String,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

fn handle_connection(mut stream: TcpStream, expected_token: &str, handler: &dyn ControlHandler) {
    let request = match read_http_request(&mut stream) {
        Ok(req) => req,
        Err((status, msg)) => {
            let _ = write_json_response(&mut stream, status, &serde_json::json!({ "ok": false, "error": msg }));
            return;
        }
    };

    // Unauthenticated minimal liveness endpoint for quick health probes.
    if request.method == "GET" && request.path == "/health" {
        let _ = write_json_response(
            &mut stream,
            200,
            &serde_json::json!({
                "ok": true,
                "runtime": "tauri",
                "version": env!("CARGO_PKG_VERSION")
            }),
        );
        return;
    }

    let provided = request
        .headers
        .get("x-pilot-token")
        .map(String::as_str)
        .unwrap_or("");
    if !constant_time_eq(provided.as_bytes(), expected_token.as_bytes()) {
        let _ = write_json_response(
            &mut stream,
            401,
            &serde_json::json!({ "ok": false, "error": "unauthorized" }),
        );
        return;
    }

    let (status, payload) = dispatch_request(&request, handler);
    let _ = write_json_response(&mut stream, status, &payload);
}

fn dispatch_request(request: &HttpRequest, handler: &dyn ControlHandler) -> (u16, serde_json::Value) {
    match (request.method.as_str(), request.path.as_str()) {
        ("GET", "/status") => (200, serde_json::to_value(handler.status()).unwrap_or_default()),
        ("GET", "/tabs") => (
            200,
            serde_json::json!({
                "tabs": [],
                "activeId": null,
                "runtime": "tauri"
            }),
        ),
        ("POST", "/focus") => match handler.focus_main() {
            Ok(result) => (200, serde_json::to_value(result).unwrap_or_default()),
            Err(err) => error_to_response(err),
        },
        ("POST", "/open-workspace") => match parse_json_body::<OpenWorkspaceRequest>(&request.body) {
            Ok(body) => match handler.open_workspace(body) {
                Ok(result) => (200, serde_json::to_value(result).unwrap_or_default()),
                Err(err) => error_to_response(err),
            },
            Err((code, msg)) => (code, serde_json::json!({ "ok": false, "error": msg })),
        },
        ("POST", "/sync-control-token") => {
            match parse_json_body::<SyncControlTokenRequest>(&request.body) {
                Ok(body) => match handler.sync_control_token(body) {
                    Ok(result) => (200, serde_json::to_value(result).unwrap_or_default()),
                    Err(err) => error_to_response(err),
                },
                Err((code, msg)) => (code, serde_json::json!({ "ok": false, "error": msg })),
            }
        }
        ("POST", "/shutdown") => match handler.request_shutdown() {
            Ok(result) => (200, serde_json::to_value(result).unwrap_or_default()),
            Err(err) => error_to_response(err),
        },
        _ => (404, serde_json::json!({ "ok": false, "error": "not found" })),
    }
}

fn error_to_response(err: ControlError) -> (u16, serde_json::Value) {
    match err {
        ControlError::Rejected(code, msg) => (code, serde_json::json!({ "ok": false, "error": msg })),
        ControlError::Security(sec) => (400, serde_json::json!({ "ok": false, "error": sec.to_string() })),
        ControlError::BadArgs(msg) => (400, serde_json::json!({ "ok": false, "error": msg })),
        ControlError::Io(msg) => (500, serde_json::json!({ "ok": false, "error": msg })),
    }
}

fn parse_json_body<T: for<'de> Deserialize<'de> + Default>(
    bytes: &[u8],
) -> Result<T, (u16, String)> {
    if bytes.is_empty() || bytes.iter().all(|b| b.is_ascii_whitespace()) {
        return Ok(T::default());
    }
    let val: serde_json::Value = serde_json::from_slice(bytes)
        .map_err(|e| (400, format!("invalid JSON body: {e}")))?;
    if !val.is_object() {
        return Err((400, "request body must be a JSON object".to_string()));
    }
    serde_json::from_value(val).map_err(|e| (400, format!("invalid request schema: {e}")))
}

fn read_bounded_line(
    reader: &mut BufReader<&mut TcpStream>,
    remaining_budget: &mut usize,
) -> Result<String, (u16, String)> {
    if *remaining_budget == 0 {
        return Err((431, "request headers exceed 16 KiB limit".to_string()));
    }
    let mut buf = Vec::new();
    let limit = (*remaining_budget).saturating_add(1) as u64;
    let bytes_read = reader
        .take(limit)
        .read_until(b'\n', &mut buf)
        .map_err(|_| (400, "failed to read request header".to_string()))?;
    if bytes_read > *remaining_budget {
        return Err((431, "request headers exceed 16 KiB limit".to_string()));
    }
    *remaining_budget -= bytes_read;
    String::from_utf8(buf).map_err(|_| (400, "request header must be valid UTF-8".to_string()))
}

fn read_http_request(stream: &mut TcpStream) -> Result<HttpRequest, (u16, String)> {
    let mut reader = BufReader::new(stream);
    let mut header_budget = MAX_CONTROL_HEADER_BYTES;
    let request_line = read_bounded_line(&mut reader, &mut header_budget)?;
    if request_line.is_empty() {
        return Err((400, "empty request".to_string()));
    }
    if !request_line.ends_with('\n') {
        return Err((400, "unterminated request line".to_string()));
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        return Err((400, "malformed request line".to_string()));
    }
    let method = parts[0].to_ascii_uppercase();
    let raw_target = parts[1];
    let path = raw_target
        .split_once('?')
        .map(|(p, _)| p)
        .unwrap_or(raw_target)
        .to_string();

    let mut headers = HashMap::new();
    let mut saw_header_end = false;
    for _ in 0..MAX_HEADER_LINES {
        let line = read_bounded_line(&mut reader, &mut header_budget)?;
        if line.is_empty() || line == "\r\n" || line == "\n" {
            saw_header_end = true;
            break;
        }
        if let Some((name, value)) = line.split_once(':') {
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_string());
        }
    }
    if !saw_header_end {
        return Err((431, "too many request headers".to_string()));
    }

    let content_length = match headers.get("content-length") {
        Some(raw) => raw
            .parse::<usize>()
            .map_err(|_| (400, "invalid Content-Length".to_string()))?,
        None => 0,
    };
    if content_length > MAX_CONTROL_BODY_BYTES {
        return Err((413, "request body exceeds 1 MiB limit".to_string()));
    }

    let mut body = vec![0u8; content_length];
    if content_length > 0 {
        reader
            .read_exact(&mut body)
            .map_err(|_| (400, "incomplete request body".to_string()))?;
    }

    Ok(HttpRequest {
        method,
        path,
        headers,
        body,
    })
}

fn write_json_response(
    stream: &mut TcpStream,
    status: u16,
    body: &serde_json::Value,
) -> io::Result<()> {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        413 => "Payload Too Large",
        431 => "Request Header Fields Too Large",
        _ => "Internal Server Error",
    };
    let json = serde_json::to_string(body).unwrap_or_else(|_| "{}".to_string());
    let header = format!(
        "HTTP/1.1 {status} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        json.len()
    );
    stream.write_all(header.as_bytes())?;
    stream.write_all(json.as_bytes())?;
    stream.flush()
}

fn next_value(args: &[String], index: &mut usize, flag: &str) -> Result<String, ControlError> {
    if *index + 1 >= args.len() {
        return Err(ControlError::BadArgs(format!("missing value for {flag}")));
    }
    *index += 1;
    Ok(args[*index].clone())
}

fn parse_port(raw: &str, name: &str) -> Result<u16, ControlError> {
    let port = raw
        .trim()
        .parse::<u16>()
        .map_err(|_| ControlError::BadArgs(format!("{name} must be an integer 1..=65535")))?;
    if port == 0 {
        return Err(ControlError::BadArgs(format!("{name} must be 1..=65535")));
    }
    Ok(port)
}

fn parse_optional_port(raw: &str, name: &str) -> Result<u16, ControlError> {
    raw.trim()
        .parse::<u16>()
        .map_err(|_| ControlError::BadArgs(format!("{name} must be an integer 0..=65535")))
}

fn env_trimmed(envs: &HashMap<String, String>, key: &str) -> Option<String> {
    envs.get(key)
        .or_else(|| {
            envs.iter()
                .find(|(k, _)| k.eq_ignore_ascii_case(key))
                .map(|(_, v)| v)
        })
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

fn resolve_endpoint_path(envs: &HashMap<String, String>) -> Option<PathBuf> {
    if let Some(explicit) = env_trimmed(envs, "PILOT_DESKTOP_ENDPOINT") {
        return Some(PathBuf::from(explicit));
    }
    if let Some(browser_home) = env_trimmed(envs, "PILOT_BROWSER_HOME") {
        return Some(PathBuf::from(browser_home).join("desktop-browser.json"));
    }
    if cfg!(target_os = "windows") {
        if let Some(local_app_data) = env_trimmed(envs, "LOCALAPPDATA") {
            return Some(
                PathBuf::from(local_app_data)
                    .join("Pilot")
                    .join("run")
                    .join("desktop-browser.json"),
            );
        }
    }
    env_trimmed(envs, "HOME")
        .or_else(|| env_trimmed(envs, "USERPROFILE"))
        .map(|home| {
            PathBuf::from(home)
                .join(".pilot")
                .join("run")
                .join("desktop-browser.json")
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    struct StubHandler {
        policy: WorkbenchPolicy,
        focus_calls: AtomicUsize,
        shutdown_calls: AtomicUsize,
    }

    impl ControlHandler for StubHandler {
        fn status(&self) -> StatusSnapshot {
            StatusSnapshot {
                ok: true,
                runtime: "tauri".to_string(),
                version: "0.1.0".to_string(),
                pid: std::process::id(),
                control_port: 12345,
                workbench_origin: self.policy.origin().to_string(),
                open_windows: vec!["main".to_string()],
                minimize_to_tray: false,
            }
        }

        fn focus_main(&self) -> Result<ActionResult, ControlError> {
            self.focus_calls.fetch_add(1, Ordering::SeqCst);
            Ok(ActionResult {
                ok: true,
                action: "focus".to_string(),
                window_label: Some("main".to_string()),
                url: None,
            })
        }

        fn open_workspace(&self, req: OpenWorkspaceRequest) -> Result<ActionResult, ControlError> {
            let target = req.url.as_deref().or(req.path.as_deref());
            let resolved = self.policy.resolve_workspace_url(target)?;
            Ok(ActionResult {
                ok: true,
                action: "open-workspace".to_string(),
                window_label: Some("workspace-1".to_string()),
                url: Some(resolved.to_string()),
            })
        }

        fn sync_control_token(
            &self,
            req: SyncControlTokenRequest,
        ) -> Result<ActionResult, ControlError> {
            let token = req
                .control_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| ControlError::BadArgs("missing controlToken".to_string()))?;
            let _ = self.policy.build_local_control_cookie(token);
            if req.focus.unwrap_or(true) {
                self.focus_calls.fetch_add(1, Ordering::SeqCst);
            }
            Ok(ActionResult {
                ok: true,
                action: "sync-control-token".to_string(),
                window_label: Some("main".to_string()),
                url: None,
            })
        }

        fn request_shutdown(&self) -> Result<ActionResult, ControlError> {
            self.shutdown_calls.fetch_add(1, Ordering::SeqCst);
            Ok(ActionResult {
                ok: true,
                action: "shutdown".to_string(),
                window_label: None,
                url: None,
            })
        }
    }

    fn send_raw_http(port: u16, raw: &str) -> (u16, String) {
        let mut stream =
            TcpStream::connect(("127.0.0.1", port)).expect("connect to control server");
        stream.write_all(raw.as_bytes()).unwrap();
        stream.flush().unwrap();
        let mut response = String::new();
        stream.read_to_string(&mut response).unwrap();
        let (head, body) = response
            .split_once("\r\n\r\n")
            .expect("valid HTTP response");
        let status = head
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|code| code.parse::<u16>().ok())
            .expect("HTTP status code");
        (status, body.to_string())
    }

    #[test]
    fn launch_config_parses_cli_flags_and_env_fallbacks() {
        let mut envs = HashMap::new();
        envs.insert("PILOT_URL".to_string(), "http://127.0.0.1:9999/?controlToken=env-q".to_string());
        envs.insert("PILOT_CONTROL_TOKEN".to_string(), "env-secret".to_string());
        envs.insert("PILOT_BROWSER_HOME".to_string(), "/tmp/pilot-browser".to_string());

        let args = vec![
            "--port".to_string(),
            "11000".to_string(),
            "--control-port=45678".to_string(),
            "--allowed-port".to_string(),
            "11001".to_string(),
            "--minimize-to-tray".to_string(),
        ];

        let cfg = LaunchConfig::parse(&args, &envs).expect("valid config");
        assert_eq!(cfg.policy.origin(), "http://127.0.0.1:9999");
        assert_eq!(cfg.policy.control_token(), Some("env-secret"));
        assert!(cfg.policy.allowed_ports().contains(&11001));
        assert_eq!(cfg.control_port, 45678);
        assert!(cfg.minimize_to_tray);
        assert_eq!(
            cfg.endpoint_file,
            Some(PathBuf::from("/tmp/pilot-browser/desktop-browser.json"))
        );

        let cli_override = LaunchConfig::parse(
            &[
                "--url".to_string(),
                "http://localhost:12345/".to_string(),
                "--token".to_string(),
                "cli-secret".to_string(),
            ],
            &envs,
        )
        .expect("CLI url/token should override env");
        assert_eq!(cli_override.policy.origin(), "http://localhost:12345");
        assert_eq!(cli_override.policy.control_token(), Some("cli-secret"));

        assert!(LaunchConfig::parse(&["--port=0".to_string()], &HashMap::new()).is_err());
        assert!(LaunchConfig::parse(
            &["--url".to_string(), "https://evil.example/".to_string()],
            &HashMap::new()
        )
        .is_err());
    }

    #[test]
    fn control_server_enforces_token_auth_and_dispatches_routes() {
        let policy =
            WorkbenchPolicy::from_inputs(Some("http://127.0.0.1:9999/"), None, None, None, &[])
                .unwrap();
        let handler = Arc::new(StubHandler {
            policy,
            focus_calls: AtomicUsize::new(0),
            shutdown_calls: AtomicUsize::new(0),
        });
        let token = "test-control-secret-token".to_string();
        let mut server =
            ControlServer::start(0, token.clone(), handler.clone()).expect("server starts");
        let port = server.port();

        // Health probe succeeds without token
        let (status, body) = send_raw_http(port, "GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
        assert_eq!(status, 200);
        assert!(body.contains("\"runtime\":\"tauri\""));

        // Missing or wrong token rejected with 401
        let (status, _) = send_raw_http(port, "POST /focus HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n");
        assert_eq!(status, 401);
        let (status, _) = send_raw_http(
            port,
            "GET /status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: wrong\r\n\r\n",
        );
        assert_eq!(status, 401);

        // Authorized focus call succeeds
        let (status, body) = send_raw_http(
            port,
            &format!("POST /focus HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\n\r\n"),
        );
        assert_eq!(status, 200);
        assert!(body.contains("\"action\":\"focus\""));
        assert_eq!(handler.focus_calls.load(Ordering::SeqCst), 1);

        // Authorized open-workspace with valid relative path succeeds
        let req_body = r#"{"path":"/?workspace=proj-a","title":"Project A"}"#;
        let (status, body) = send_raw_http(
            port,
            &format!(
                "POST /open-workspace HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\nContent-Length: {}\r\n\r\n{req_body}",
                req_body.len()
            ),
        );
        assert_eq!(status, 200);
        assert!(body.contains("http://127.0.0.1:9999/?workspace=proj-a"));

        // Authorized open-workspace attempting cross-origin escape is rejected with 400
        let evil_body = r#"{"url":"https://evil.example/phish"}"#;
        let (status, _) = send_raw_http(
            port,
            &format!(
                "POST /open-workspace HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\nContent-Length: {}\r\n\r\n{evil_body}",
                evil_body.len()
            ),
        );
        assert_eq!(status, 400);

        // Oversized Content-Length rejected with 413
        let (status, _) = send_raw_http(
            port,
            &format!(
                "POST /open-workspace HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\nContent-Length: {}\r\n\r\n",
                MAX_CONTROL_BODY_BYTES + 1
            ),
        );
        assert_eq!(status, 413);

        // Oversized header line without newline rejected with 431 before allocating unbounded memory
        let huge_line = "X".repeat(MAX_CONTROL_HEADER_BYTES + 128);
        let (status, _) = send_raw_http(port, &format!("GET /health HTTP/1.1\r\nX-Padding: {huge_line}"));
        assert_eq!(status, 431);

        // Authorized sync-control-token updates token and focuses main window
        let sync_body = r#"{"controlToken":"rotated-guard-token-456","focus":true}"#;
        let (status, body) = send_raw_http(
            port,
            &format!(
                "POST /sync-control-token HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\nContent-Length: {}\r\n\r\n{sync_body}",
                sync_body.len()
            ),
        );
        assert_eq!(status, 200);
        assert!(body.contains("\"action\":\"sync-control-token\""));
        assert_eq!(handler.focus_calls.load(Ordering::SeqCst), 2);

        // sync-control-token without controlToken is rejected with 400
        let empty_sync = r#"{"controlToken":"   "}"#;
        let (status, _) = send_raw_http(
            port,
            &format!(
                "POST /sync-control-token HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\nContent-Length: {}\r\n\r\n{empty_sync}",
                empty_sync.len()
            ),
        );
        assert_eq!(status, 400);

        // Shutdown call succeeds
        let (status, body) = send_raw_http(
            port,
            &format!("POST /shutdown HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Pilot-Token: {token}\r\n\r\n"),
        );
        assert_eq!(status, 200);
        assert!(body.contains("\"action\":\"shutdown\""));
        assert_eq!(handler.shutdown_calls.load(Ordering::SeqCst), 1);

        server.shutdown();
    }

    #[test]
    fn endpoint_file_writes_atomically_and_guards_cleanup_by_pid() {
        let dir = env::temp_dir().join(format!("pilot-tauri-ep-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let file = dir.join("desktop-browser.json");
        let desc = EndpointDescriptor {
            pid: 424242,
            start_millis: 1_700_000_000_000,
            cdp_port: 0,
            control_port: 55123,
            token: generate_control_token(),
            runtime: "tauri".to_string(),
            host: "localhost".to_string(),
            workbench_origin: "http://127.0.0.1:9999".to_string(),
        };

        write_endpoint_file(&file, &desc).expect("write endpoint");
        let raw = fs::read_to_string(&file).expect("read endpoint");
        assert!(raw.contains("\"pid\":424242"));
        assert!(raw.contains("\"controlPort\":55123"));
        assert!(raw.contains("\"token\":"));
        assert!(raw.contains("\"workbenchOrigin\":\"http://127.0.0.1:9999\""));

        // Overwriting an existing endpoint file must succeed cross-platform (including Windows)
        let updated = EndpointDescriptor {
            control_port: 55999,
            ..desc.clone()
        };
        write_endpoint_file(&file, &updated).expect("overwrite existing endpoint");
        let raw_updated = fs::read_to_string(&file).expect("read overwritten endpoint");
        assert!(raw_updated.contains("\"controlPort\":55999"));

        // Different PID must not delete our endpoint file
        remove_endpoint_file(&file, 999999);
        assert!(file.exists());

        // Matching PID cleans up endpoint file
        remove_endpoint_file(&file, 424242);
        assert!(!file.exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
