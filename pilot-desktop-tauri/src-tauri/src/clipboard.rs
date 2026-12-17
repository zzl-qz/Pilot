use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use clipboard_rs::{Clipboard, ClipboardContext};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use url::Url;

const DEFAULT_MAX_FILES: usize = 64;
const CAP_MAX_FILES: usize = 64;
const DEFAULT_MAX_FILE_BYTES: u64 = 2 * 1024 * 1024;
const CAP_MAX_FILE_BYTES: u64 = 64 * 1024 * 1024;
const DEFAULT_MAX_TOTAL_BYTES: u64 = 25 * 1024 * 1024;
const CAP_MAX_TOTAL_BYTES: u64 = 128 * 1024 * 1024;

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardFileLimits {
    pub max_files: Option<u64>,
    pub max_file_bytes: Option<u64>,
    pub max_total_bytes: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NormalizedLimits {
    pub max_files: usize,
    pub max_file_bytes: u64,
    pub max_total_bytes: u64,
}

impl NormalizedLimits {
    pub fn from_input(raw: Option<&ClipboardFileLimits>) -> Self {
        let resolve = |val: Option<u64>, fallback: u64, cap: u64| -> u64 {
            match val {
                Some(v) if v > 0 => v.min(cap),
                _ => fallback,
            }
        };
        let max_files = resolve(
            raw.and_then(|r| r.max_files),
            DEFAULT_MAX_FILES as u64,
            CAP_MAX_FILES as u64,
        ) as usize;
        let max_file_bytes = resolve(
            raw.and_then(|r| r.max_file_bytes),
            DEFAULT_MAX_FILE_BYTES,
            CAP_MAX_FILE_BYTES,
        );
        let max_total_bytes = resolve(
            raw.and_then(|r| r.max_total_bytes),
            DEFAULT_MAX_TOTAL_BYTES,
            CAP_MAX_TOTAL_BYTES,
        );
        Self {
            max_files,
            max_file_bytes,
            max_total_bytes,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardFileItem {
    pub name: String,
    pub mime_type: String,
    pub size: usize,
    pub data_base64: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardFilesResult {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files: Option<Vec<ClipboardFileItem>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ClipboardFilesResult {
    pub fn ok(files: Vec<ClipboardFileItem>) -> Self {
        Self {
            ok: true,
            files: Some(files),
            error: None,
        }
    }

    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            files: None,
            error: Some(msg.into()),
        }
    }
}

fn format_byte_size(bytes: u64) -> String {
    if bytes >= 1024 * 1024 {
        format!("{:.1} MB", bytes as f64 / (1024.0 * 1024.0))
    } else {
        format!("{} KB", (bytes as f64 / 1024.0).round() as u64)
    }
}

fn is_unc_path(raw: &str) -> bool {
    raw.starts_with(r"\\") || raw.starts_with("//")
}

fn is_windows_drive_path(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    bytes.len() >= 3
        && bytes[0].is_ascii_alphabetic()
        && bytes[1] == b':'
        && (bytes[2] == b'\\' || bytes[2] == b'/')
}

pub fn normalize_clipboard_path(raw: &str, windows_mode: bool) -> Option<PathBuf> {
    let trimmed = raw.trim_start_matches('\u{feff}').trim();
    if trimmed.is_empty() || trimmed == "copy" || trimmed == "cut" || trimmed.starts_with('#') {
        return None;
    }
    let unquoted = if (trimmed.starts_with('"') && trimmed.ends_with('"') && trimmed.len() >= 2)
        || (trimmed.starts_with('\'') && trimmed.ends_with('\'') && trimmed.len() >= 2)
    {
        &trimmed[1..trimmed.len() - 1]
    } else {
        trimmed
    };
    if unquoted.is_empty() {
        return None;
    }

    if unquoted
        .get(..5)
        .map(|p| p.eq_ignore_ascii_case("file:"))
        .unwrap_or(false)
    {
        let parsed = Url::parse(unquoted).ok()?;
        let path = parsed.to_file_path().ok()?;
        let path_str = path.to_string_lossy();
        if is_unc_path(&path_str) {
            return None;
        }
        return Some(path);
    }

    if is_unc_path(unquoted) {
        return None;
    }
    if windows_mode {
        if is_windows_drive_path(unquoted) {
            return Some(PathBuf::from(unquoted));
        }
        return None;
    }
    if unquoted.starts_with('/') {
        return Some(PathBuf::from(unquoted));
    }
    None
}

pub fn collect_unique_paths(
    candidates: &[String],
    limit: usize,
    windows_mode: bool,
) -> Vec<PathBuf> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for raw in candidates {
        if out.len() >= limit {
            break;
        }
        let Some(path) = normalize_clipboard_path(raw, windows_mode) else {
            continue;
        };
        let key = if windows_mode {
            path.to_string_lossy().to_ascii_lowercase()
        } else {
            path.to_string_lossy().into_owned()
        };
        if seen.insert(key) {
            out.push(path);
        }
    }
    out
}

fn infer_mime_type(file_name: &str) -> &'static str {
    let ext = Path::new(file_name)
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase());
    match ext.as_deref() {
        Some("png") => "image/png",
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("webp") => "image/webp",
        Some("gif") => "image/gif",
        _ => "application/octet-stream",
    }
}

pub fn load_clipboard_files_from_paths(
    paths: &[PathBuf],
    limits: &NormalizedLimits,
) -> ClipboardFilesResult {
    if paths.is_empty() {
        let shortcut = if cfg!(target_os = "macos") {
            "⌘V"
        } else {
            "Ctrl+V"
        };
        return ClipboardFilesResult::err(format!(
            "系统剪贴板中没有文件。复制文件后再按 {shortcut}，或直接拖入文件。"
        ));
    }

    let mut files = Vec::with_capacity(paths.len());
    let mut total_bytes: u64 = 0;

    for path in paths {
        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|s| !s.is_empty())
            .unwrap_or("附件")
            .to_string();

        let meta = match fs::symlink_metadata(path) {
            Ok(m) => m,
            Err(err) => {
                return ClipboardFilesResult::err(format!(
                    "无法读取「{file_name}」（{err}），文件可能已移动或没有权限。"
                ));
            }
        };

        if !meta.file_type().is_file() {
            return ClipboardFilesResult::err(format!(
                "「{file_name}」不是普通文件；文件夹请压缩后再拖入，或拖入其中的文件。"
            ));
        }

        let size = meta.len();
        if size == 0 {
            return ClipboardFilesResult::err(format!("「{file_name}」是空文件，无法添加。"));
        }
        if size > limits.max_file_bytes {
            return ClipboardFilesResult::err(format!(
                "「{file_name}」超过单文件上限（{}）。",
                format_byte_size(limits.max_file_bytes)
            ));
        }
        if total_bytes.saturating_add(size) > limits.max_total_bytes {
            return ClipboardFilesResult::err(format!(
                "附件总量超过单条消息上限（{}）。",
                format_byte_size(limits.max_total_bytes)
            ));
        }

        let bytes = match fs::read(path) {
            Ok(b) => b,
            Err(err) => {
                return ClipboardFilesResult::err(format!(
                    "无法读取「{file_name}」的内容（{err}）。"
                ));
            }
        };
        let actual_size = bytes.len() as u64;
        if actual_size == 0 {
            return ClipboardFilesResult::err(format!("「{file_name}」是空文件，无法添加。"));
        }
        if actual_size > limits.max_file_bytes {
            return ClipboardFilesResult::err(format!(
                "「{file_name}」超过单文件上限（{}）。",
                format_byte_size(limits.max_file_bytes)
            ));
        }
        if total_bytes.saturating_add(actual_size) > limits.max_total_bytes {
            return ClipboardFilesResult::err(format!(
                "附件总量超过单条消息上限（{}）。",
                format_byte_size(limits.max_total_bytes)
            ));
        }

        let mime = infer_mime_type(&file_name);
        let data_url = format!("data:{mime};base64,{}", BASE64.encode(&bytes));
        total_bytes = total_bytes.saturating_add(actual_size);
        files.push(ClipboardFileItem {
            name: file_name,
            mime_type: mime.to_string(),
            size: bytes.len(),
            data_base64: data_url,
        });
    }

    ClipboardFilesResult::ok(files)
}

/// Reads file paths currently copied in the OS clipboard (macOS NSPasteboard /
/// Windows CF_HDROP / Linux URI list, with plain-text path fallback) and encodes
/// validated regular files into base64 data URLs.
pub fn read_system_clipboard_files(raw_limits: Option<&ClipboardFileLimits>) -> ClipboardFilesResult {
    let limits = NormalizedLimits::from_input(raw_limits);
    let windows_mode = cfg!(target_os = "windows");

    let mut raw_candidates: Vec<String> = Vec::new();
    if let Ok(ctx) = ClipboardContext::new() {
        if let Ok(files) = ctx.get_files() {
            raw_candidates.extend(files);
        }
        if raw_candidates.is_empty() {
            if let Ok(text) = ctx.get_text() {
                raw_candidates.extend(text.lines().map(str::to_string));
            }
        }
    }

    let paths = collect_unique_paths(&raw_candidates, limits.max_files, windows_mode);
    load_clipboard_files_from_paths(&paths, &limits)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("pilot-clip-{tag}-{nanos}"));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn normalizes_and_deduplicates_paths_while_rejecting_unc_and_comments() {
        let unix_candidates = vec![
            "# comment".to_string(),
            "copy".to_string(),
            "\"/tmp/a.png\"".to_string(),
            "/tmp/a.png".to_string(),
            "//evil-host/share/file.txt".to_string(),
            "relative/path.txt".to_string(),
            "file:///tmp/b%20c.txt".to_string(),
        ];
        let unix = collect_unique_paths(&unix_candidates, 10, false);
        assert_eq!(
            unix,
            vec![PathBuf::from("/tmp/a.png"), PathBuf::from("/tmp/b c.txt")]
        );

        let win_candidates = vec![
            r"\\evil-server\share\a.txt".to_string(),
            r"C:\Users\Demo\Report.PDF".to_string(),
            r"c:\users\demo\report.pdf".to_string(),
            "/unix/only".to_string(),
        ];
        let win = collect_unique_paths(&win_candidates, 10, true);
        assert_eq!(win, vec![PathBuf::from(r"C:\Users\Demo\Report.PDF")]);
    }

    #[test]
    fn loads_valid_files_and_rejects_empty_directories_and_oversized() {
        let dir = unique_temp_dir("load");
        let img = dir.join("sample.png");
        fs::write(&img, b"\x89PNG\r\n\x1a\nhello").unwrap();

        let limits = NormalizedLimits {
            max_files: 4,
            max_file_bytes: 1024,
            max_total_bytes: 2048,
        };
        let ok = load_clipboard_files_from_paths(std::slice::from_ref(&img), &limits);
        assert!(ok.ok);
        let items = ok.files.unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].name, "sample.png");
        assert_eq!(items[0].mime_type, "image/png");
        assert!(items[0].data_base64.starts_with("data:image/png;base64,"));

        // Reject directory
        let dir_err = load_clipboard_files_from_paths(std::slice::from_ref(&dir), &limits);
        assert!(!dir_err.ok);
        assert!(dir_err.error.unwrap().contains("不是普通文件"));

        // Reject empty file
        let empty = dir.join("empty.txt");
        fs::write(&empty, b"").unwrap();
        let empty_err = load_clipboard_files_from_paths(&[empty], &limits);
        assert!(!empty_err.ok);
        assert!(empty_err.error.unwrap().contains("空文件"));

        // Reject oversized file
        let big = dir.join("big.bin");
        fs::write(&big, vec![b'x'; 2048]).unwrap();
        let big_err = load_clipboard_files_from_paths(&[big], &limits);
        assert!(!big_err.ok);
        assert!(big_err.error.unwrap().contains("单文件上限"));

        let _ = fs::remove_dir_all(&dir);
    }
}
