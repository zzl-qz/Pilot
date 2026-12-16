mod engine;
mod objects;

pub use engine::{
    log_recent, status_porcelain, working_diff, worktrees, CommitLogItem, LogRecentRequest,
    LogRecentResponse, StatusEntry, StatusPorcelainRequest, StatusPorcelainResponse,
    WorkingDiffRequest, WorkingDiffResponse, WorkingFileDiff, WorktreeEntry, WorktreesRequest,
    WorktreesResponse,
};

use imara_diff::intern::InternedInput;
use imara_diff::{diff, Algorithm};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

const MAX_DIFF_BYTES: usize = 16 * 1024 * 1024;
pub(crate) const MAX_INDEX_BYTES: usize = 64 * 1024 * 1024;
pub(crate) const MAX_INDEX_PATH_BYTES: usize = 4096;
const MAX_INDEX_OUTPUT_BYTES: usize = 64 * 1024 * 1024;
pub(crate) const MAX_GIT_META_FILE_BYTES: u64 = 64 * 1024;
const MAX_PACKED_REFS_BYTES: u64 = 64 * 1024 * 1024;
const DEFAULT_CONTEXT: usize = 3;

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

/// Extension dispatcher for Phase-2 in-process Git operations (zero-conflict hook for `pilot-core-native`).
pub fn dispatch_extra(op: &str, req_json: &str) -> Option<String> {
    match op {
        "git.status_porcelain" => {
            Some(match serde_json::from_str::<StatusPorcelainRequest>(req_json) {
                Ok(req) => match status_porcelain(&req) {
                    Ok(res) => envelope_ok(res),
                    Err(e) => envelope_err(&e),
                },
                Err(e) => envelope_err(&format!("Invalid git.status_porcelain request: {e}")),
            })
        }
        "git.log_recent" => Some(match serde_json::from_str::<LogRecentRequest>(req_json) {
            Ok(req) => match log_recent(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid git.log_recent request: {e}")),
        }),
        "git.worktrees" => Some(match serde_json::from_str::<WorktreesRequest>(req_json) {
            Ok(req) => match worktrees(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid git.worktrees request: {e}")),
        }),
        "git.working_diff" => Some(match serde_json::from_str::<WorkingDiffRequest>(req_json) {
            Ok(req) => match working_diff(&req) {
                Ok(res) => envelope_ok(res),
                Err(e) => envelope_err(&e),
            },
            Err(e) => envelope_err(&format!("Invalid git.working_diff request: {e}")),
        }),
        _ => None,
    }
}

#[derive(Deserialize)]
pub struct UnifiedDiffRequest {
    pub path: String,
    pub old_text: Option<String>,
    pub new_text: String,
    #[serde(default)]
    pub context_lines: Option<usize>,
}

#[derive(Serialize)]
pub struct UnifiedDiffResponse {
    pub diff: String,
    pub added: usize,
    pub removed: usize,
}

#[derive(Deserialize)]
pub struct RepoInfoRequest {
    pub workspace: String,
}

#[derive(Serialize)]
pub struct RepoInfoResponse {
    pub is_git_repo: bool,
    pub git_dir: String,
    pub branch: String,
    pub head_sha: String,
    pub detached: bool,
}

#[derive(Deserialize)]
pub struct LsFilesRequest {
    pub workspace: String,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Serialize)]
pub struct LsFilesResponse {
    pub is_git_repo: bool,
    pub files: Vec<String>,
    pub truncated: bool,
}

fn normalize_rel_path(path: &str) -> String {
    let mut s = path.replace('\\', "/").replace(['\r', '\n', '\0'], "");
    while s.starts_with("./") {
        s = s[2..].to_string();
    }
    s.trim_start_matches('/').to_string()
}

fn split_lines_preserve(text: &str) -> Vec<&str> {
    if text.is_empty() {
        return Vec::new();
    }
    let normalized = text
        .strip_suffix("\r\n")
        .or_else(|| text.strip_suffix('\n'))
        .unwrap_or(text);
    normalized
        .split('\n')
        .map(|l| l.strip_suffix('\r').unwrap_or(l))
        .collect()
}

pub fn create_unified_diff(req: &UnifiedDiffRequest) -> Result<UnifiedDiffResponse, String> {
    let old_len = req.old_text.as_ref().map_or(0, String::len);
    if old_len.saturating_add(req.new_text.len()) > MAX_DIFF_BYTES {
        return Err("Diff input exceeds 16 MiB safety limit".to_string());
    }
    let target = normalize_rel_path(&req.path);
    let context = req.context_lines.unwrap_or(DEFAULT_CONTEXT).min(20);

    let Some(old_text) = &req.old_text else {
        let lines = split_lines_preserve(&req.new_text);
        let mut out = String::new();
        out.push_str(&format!("diff --git a/{target} b/{target}\n"));
        out.push_str("new file mode 100644\n");
        out.push_str("--- /dev/null\n");
        out.push_str(&format!("+++ b/{target}\n"));
        out.push_str(&format!("@@ -0,0 +1,{} @@\n", lines.len()));
        for line in &lines {
            out.push('+');
            out.push_str(line);
            out.push('\n');
        }
        return Ok(UnifiedDiffResponse {
            diff: out,
            added: lines.len(),
            removed: 0,
        });
    };

    if old_text == &req.new_text {
        return Ok(UnifiedDiffResponse {
            diff: String::new(),
            added: 0,
            removed: 0,
        });
    }

    let before_lines = split_lines_preserve(old_text);
    let after_lines = split_lines_preserve(&req.new_text);
    let before_joined = before_lines.join("\n") + if before_lines.is_empty() { "" } else { "\n" };
    let after_joined = after_lines.join("\n") + if after_lines.is_empty() { "" } else { "\n" };

    let input = InternedInput::new(before_joined.as_str(), after_joined.as_str());
    let mut raw_hunks: Vec<(std::ops::Range<u32>, std::ops::Range<u32>)> = Vec::new();
    diff(
        Algorithm::Histogram,
        &input,
        |before: std::ops::Range<u32>, after: std::ops::Range<u32>| {
            raw_hunks.push((before, after));
        },
    );

    if raw_hunks.is_empty() {
        return Ok(UnifiedDiffResponse {
            diff: String::new(),
            added: 0,
            removed: 0,
        });
    }

    let mut total_added = 0usize;
    let mut total_removed = 0usize;
    for (b, a) in &raw_hunks {
        total_removed += (b.end - b.start) as usize;
        total_added += (a.end - a.start) as usize;
    }

    // Group hunks whose surrounding context overlaps (<= 2 * context unchanged lines between them).
    let mut grouped: Vec<Vec<(usize, usize, usize, usize)>> = Vec::new();
    for (b, a) in raw_hunks {
        let item = (b.start as usize, b.end as usize, a.start as usize, a.end as usize);
        if let Some(last_group) = grouped.last_mut() {
            let prev = last_group.last().unwrap();
            if item.0 <= prev.1 + context * 2 {
                last_group.push(item);
                continue;
            }
        }
        grouped.push(vec![item]);
    }

    let mut body = String::new();
    for group in grouped {
        let first = group.first().unwrap();
        let last = group.last().unwrap();
        let b_start = first.0.saturating_sub(context);
        let a_start = first.2.saturating_sub(context);
        let b_end = (last.1 + context).min(before_lines.len());
        let a_end = (last.3 + context).min(after_lines.len());
        let old_count = b_end - b_start;
        let new_count = a_end - a_start;
        // Align with Java UnifiedDiff 1-based hunk coordinates (even when old_count or new_count is 0).
        let old_header_start = b_start + 1;
        let new_header_start = a_start + 1;

        body.push_str(&format!(
            "@@ -{old_header_start},{old_count} +{new_header_start},{new_count} @@\n"
        ));

        let mut b_cur = b_start;
        for (hb_s, hb_e, ha_s, ha_e) in group {
            while b_cur < hb_s {
                body.push(' ');
                body.push_str(before_lines[b_cur]);
                body.push('\n');
                b_cur += 1;
            }
            for line in &before_lines[hb_s..hb_e] {
                body.push('-');
                body.push_str(line);
                body.push('\n');
            }
            for line in &after_lines[ha_s..ha_e] {
                body.push('+');
                body.push_str(line);
                body.push('\n');
            }
            b_cur = hb_e;
        }
        while b_cur < b_end {
            body.push(' ');
            body.push_str(before_lines[b_cur]);
            body.push('\n');
            b_cur += 1;
        }
    }

    let mut out = String::with_capacity(body.len() + 128);
    out.push_str(&format!("diff --git a/{target} b/{target}\n"));
    out.push_str(&format!("--- a/{target}\n"));
    out.push_str(&format!("+++ b/{target}\n"));
    out.push_str(&body);

    Ok(UnifiedDiffResponse {
        diff: out,
        added: total_added,
        removed: total_removed,
    })
}

pub(crate) fn read_bounded_text(path: &Path, max_bytes: u64) -> Option<String> {
    let meta = fs::metadata(path).ok()?;
    if !meta.is_file() || meta.len() > max_bytes {
        return None;
    }
    fs::read_to_string(path).ok()
}

pub(crate) fn resolve_abs_dir(path: &Path) -> PathBuf {
    if let Ok(canon) = fs::canonicalize(path) {
        return canon;
    }
    if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()
            .map(|cwd| cwd.join(path))
            .unwrap_or_else(|_| path.to_path_buf())
    }
}

fn discover_git_dir(workspace: &Path) -> Option<(PathBuf, PathBuf)> {
    let mut cursor = resolve_abs_dir(workspace);
    if cursor.is_file() {
        cursor.pop();
    }
    for _ in 0..32 {
        let dot_git = cursor.join(".git");
        if dot_git.is_dir() {
            return Some((dot_git.clone(), dot_git));
        }
        if dot_git.is_file() {
            let content = read_bounded_text(&dot_git, MAX_GIT_META_FILE_BYTES)?;
            let first_line = content.lines().next()?.trim();
            let raw = first_line.strip_prefix("gitdir:")?.trim();
            if raw.is_empty() || raw.contains('\0') {
                return None;
            }
            let joined = if Path::new(raw).is_absolute() {
                PathBuf::from(raw)
            } else {
                cursor.join(raw)
            };
            let resolved = fs::canonicalize(&joined).unwrap_or(joined);
            if !resolved.is_dir() {
                return None;
            }
            let common = read_bounded_text(&resolved.join("commondir"), MAX_GIT_META_FILE_BYTES)
                .and_then(|c| {
                    let trimmed = c.lines().next()?.trim();
                    if trimmed.is_empty() || trimmed.contains('\0') {
                        return None;
                    }
                    let p = Path::new(trimmed);
                    let candidate = if p.is_absolute() {
                        p.to_path_buf()
                    } else {
                        resolved.join(p)
                    };
                    let canon = fs::canonicalize(&candidate).unwrap_or(candidate);
                    canon.is_dir().then_some(canon)
                })
                .unwrap_or_else(|| resolved.clone());
            return Some((resolved, common));
        }
        if !cursor.pop() {
            break;
        }
    }
    None
}

pub(crate) fn is_valid_git_sha(s: &str) -> bool {
    (s.len() == 40 || s.len() == 64) && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn is_safe_ref_name(ref_name: &str) -> bool {
    if ref_name.is_empty()
        || ref_name.starts_with('/')
        || ref_name.contains('\0')
        || ref_name.contains('\\')
    {
        return false;
    }
    ref_name
        .split('/')
        .all(|seg| !seg.is_empty() && seg != "." && seg != "..")
}

pub(crate) fn resolve_ref_sha(git_dir: &Path, common_dir: &Path, ref_name: &str) -> String {
    resolve_ref_sha_depth(git_dir, common_dir, ref_name, 0)
}

fn resolve_ref_sha_depth(git_dir: &Path, common_dir: &Path, ref_name: &str, depth: usize) -> String {
    if depth >= 4 || !is_safe_ref_name(ref_name) {
        return String::new();
    }
    for base in [git_dir, common_dir] {
        let ref_file = base.join(ref_name);
        if let Some(raw) = read_bounded_text(&ref_file, MAX_GIT_META_FILE_BYTES) {
            let trimmed = raw.trim();
            if let Some(target) = trimmed.strip_prefix("ref:") {
                let next_ref = target.trim();
                let resolved = resolve_ref_sha_depth(git_dir, common_dir, next_ref, depth + 1);
                if !resolved.is_empty() {
                    return resolved;
                }
            } else if is_valid_git_sha(trimmed) {
                return trimmed.to_string();
            }
        }
    }
    if let Some(packed) = read_bounded_text(&common_dir.join("packed-refs"), MAX_PACKED_REFS_BYTES) {
        for line in packed.lines() {
            let l = line.trim();
            if l.is_empty() || l.starts_with('#') || l.starts_with('^') {
                continue;
            }
            let mut parts = l.split_whitespace();
            if let (Some(sha), Some(name)) = (parts.next(), parts.next()) {
                if name == ref_name && is_valid_git_sha(sha) {
                    return sha.to_string();
                }
            }
        }
    }
    String::new()
}

pub fn repo_info(req: &RepoInfoRequest) -> RepoInfoResponse {
    let workspace = Path::new(&req.workspace);
    let Some((git_dir, common_dir)) = discover_git_dir(workspace) else {
        return RepoInfoResponse {
            is_git_repo: false,
            git_dir: String::new(),
            branch: String::new(),
            head_sha: String::new(),
            detached: false,
        };
    };

    let head_raw = read_bounded_text(&git_dir.join("HEAD"), MAX_GIT_META_FILE_BYTES).unwrap_or_default();
    let head = head_raw.trim();
    if let Some(ref_name) = head.strip_prefix("ref:") {
        let ref_clean = ref_name.trim();
        let branch = ref_clean
            .strip_prefix("refs/heads/")
            .unwrap_or(ref_clean)
            .to_string();
        let sha = resolve_ref_sha(&git_dir, &common_dir, ref_clean);
        RepoInfoResponse {
            is_git_repo: true,
            git_dir: git_dir.to_string_lossy().to_string(),
            branch,
            head_sha: sha,
            detached: false,
        }
    } else {
        let sha = if is_valid_git_sha(head) {
            head.to_string()
        } else {
            String::new()
        };
        RepoInfoResponse {
            is_git_repo: true,
            git_dir: git_dir.to_string_lossy().to_string(),
            branch: String::new(),
            detached: !sha.is_empty(),
            head_sha: sha,
        }
    }
}

pub(crate) fn read_u32_be(buf: &[u8], pos: usize) -> Option<u32> {
    let end = pos.checked_add(4)?;
    let slice: [u8; 4] = buf.get(pos..end)?.try_into().ok()?;
    Some(u32::from_be_bytes(slice))
}

pub(crate) fn read_u16_be(buf: &[u8], pos: usize) -> Option<u16> {
    let end = pos.checked_add(2)?;
    let slice: [u8; 2] = buf.get(pos..end)?.try_into().ok()?;
    Some(u16::from_be_bytes(slice))
}

pub(crate) fn read_varint(buf: &[u8], pos: &mut usize) -> Option<usize> {
    let mut b = *buf.get(*pos)?;
    *pos = pos.checked_add(1)?;
    let mut val = (b & 0x7f) as usize;
    while (b & 0x80) != 0 {
        val = val.checked_add(1)?.checked_shl(7)?;
        b = *buf.get(*pos)?;
        *pos = pos.checked_add(1)?;
        val |= (b & 0x7f) as usize;
    }
    Some(val)
}

/// Zero-fork Git index (v2/v3/v4) binary reader returning tracked relative paths.
pub fn ls_files(req: &LsFilesRequest) -> Result<LsFilesResponse, String> {
    let workspace = Path::new(&req.workspace);
    let Some((git_dir, _)) = discover_git_dir(workspace) else {
        return Ok(LsFilesResponse {
            is_git_repo: false,
            files: Vec::new(),
            truncated: false,
        });
    };

    let index_path = git_dir.join("index");
    let meta = match fs::metadata(&index_path) {
        Ok(m) => m,
        Err(_) => {
            return Ok(LsFilesResponse {
                is_git_repo: true,
                files: Vec::new(),
                truncated: false,
            });
        }
    };
    if meta.len() > MAX_INDEX_BYTES as u64 {
        return Err("Git index exceeds 64 MiB safety limit".to_string());
    }
    let buf = fs::read(&index_path).map_err(|e| format!("Failed to read .git/index: {e}"))?;
    parse_git_index_bytes(&buf, req.limit)
}

fn parse_git_index_bytes(buf: &[u8], limit_opt: Option<usize>) -> Result<LsFilesResponse, String> {
    if buf.len() < 12 || &buf[0..4] != b"DIRC" {
        return Err("Invalid .git/index header".to_string());
    }
    let version = read_u32_be(buf, 4).ok_or("Truncated index version")?;
    if !(2..=4).contains(&version) {
        return Err(format!("Unsupported .git/index version {version}"));
    }
    let entry_count = read_u32_be(buf, 8).ok_or("Truncated entry count")? as usize;
    let limit = limit_opt.unwrap_or(100_000).clamp(1, 500_000);
    let initial_cap = entry_count.min(limit).min(buf.len() / 64).min(4096);

    let mut pos = 12usize;
    let mut files: Vec<String> = Vec::with_capacity(initial_cap);
    let mut prev_path_bytes: Vec<u8> = Vec::new();
    let mut total_output_bytes = 0usize;
    let mut truncated = false;

    for _ in 0..entry_count {
        if files.len() >= limit {
            truncated = true;
            break;
        }
        let entry_start = pos;
        let fixed_end = pos.checked_add(62).ok_or("Index offset overflow")?;
        if fixed_end > buf.len() {
            return Err("Truncated .git/index entry header".to_string());
        }
        let flags = read_u16_be(buf, pos + 60).ok_or("Truncated flags")?;
        let extended = version >= 3 && (flags & 0x4000) != 0;
        pos = fixed_end;
        if extended {
            let ext_end = pos.checked_add(2).ok_or("Index offset overflow")?;
            if ext_end > buf.len() {
                return Err("Truncated .git/index extended flags".to_string());
            }
            pos = ext_end;
        }

        let path_bytes = if version == 4 {
            let strip_len = read_varint(buf, &mut pos).ok_or("Truncated v4 prefix varint")?;
            if strip_len > prev_path_bytes.len() {
                return Err("Malformed v4 index prefix strip_len exceeds previous path length".to_string());
            }
            let nul_rel = buf
                .get(pos..)
                .and_then(|s| s.iter().position(|&b| b == 0))
                .ok_or("Missing v4 NUL")?;
            let suffix = &buf[pos..pos + nul_rel];
            pos = pos.checked_add(nul_rel + 1).ok_or("Index offset overflow")?;
            let keep = prev_path_bytes.len() - strip_len;
            let full_len = keep.checked_add(suffix.len()).ok_or("Path length overflow")?;
            if full_len > MAX_INDEX_PATH_BYTES {
                return Err("Git index entry path exceeds safety limit".to_string());
            }
            let mut full = Vec::with_capacity(full_len);
            full.extend_from_slice(&prev_path_bytes[..keep]);
            full.extend_from_slice(suffix);
            full
        } else {
            let nul_rel = buf
                .get(pos..)
                .and_then(|s| s.iter().position(|&b| b == 0))
                .ok_or("Missing NUL")?;
            if nul_rel > MAX_INDEX_PATH_BYTES {
                return Err("Git index entry path exceeds safety limit".to_string());
            }
            let p = buf[pos..pos + nul_rel].to_vec();
            pos = pos.checked_add(nul_rel + 1).ok_or("Index offset overflow")?;
            let entry_len = pos - entry_start;
            let rem = entry_len % 8;
            if rem != 0 {
                let pad = 8 - rem;
                pos = pos.checked_add(pad).ok_or("Index padding overflow")?;
                if pos > buf.len() {
                    return Err("Truncated .git/index entry padding".to_string());
                }
            }
            p
        };

        prev_path_bytes = path_bytes;
        if !prev_path_bytes.is_empty() {
            let decoded = String::from_utf8_lossy(&prev_path_bytes);
            // Deduplicate consecutive merge-conflict stage entries (stages 1/2/3 share the same path).
            if files.last().map(String::as_str) != Some(decoded.as_ref()) {
                total_output_bytes = total_output_bytes.saturating_add(decoded.len());
                if total_output_bytes > MAX_INDEX_OUTPUT_BYTES {
                    truncated = true;
                    break;
                }
                files.push(decoded.into_owned());
            }
        }
    }

    Ok(LsFilesResponse {
        is_git_repo: true,
        files,
        truncated,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_git_compatible_histogram_unified_diff() {
        let old = "line1\nline2\nline3\nline4\nline5\n";
        let new = "line1\nline2\nline3_changed\nline4\nline5\nline6\n";
        let res = create_unified_diff(&UnifiedDiffRequest {
            path: "src/Demo.java".to_string(),
            old_text: Some(old.to_string()),
            new_text: new.to_string(),
            context_lines: Some(3),
        })
        .unwrap();
        assert_eq!(res.removed, 1);
        assert_eq!(res.added, 2);
        assert!(res.diff.contains("diff --git a/src/Demo.java b/src/Demo.java"));
        assert!(res.diff.contains("-line3\n+line3_changed\n"));
        assert!(res.diff.contains("+line6\n"));
    }

    #[test]
    fn reads_current_workspace_git_repo_info_and_index() {
        let cwd = std::env::current_dir().unwrap();
        let info = repo_info(&RepoInfoRequest {
            workspace: cwd.to_string_lossy().to_string(),
        });
        assert!(info.is_git_repo);
        assert!(!info.head_sha.is_empty());

        let tracked = ls_files(&LsFilesRequest {
            workspace: cwd.to_string_lossy().to_string(),
            limit: Some(50),
        })
        .unwrap();
        assert!(tracked.is_git_repo);
        assert!(!tracked.files.is_empty());
    }

    #[test]
    fn empty_old_and_empty_new_text_use_one_based_hunk_coordinates() {
        let ins = create_unified_diff(&UnifiedDiffRequest {
            path: "a.txt".to_string(),
            old_text: Some(String::new()),
            new_text: "first\nsecond\n".to_string(),
            context_lines: Some(3),
        })
        .unwrap();
        assert!(ins.diff.contains("@@ -1,0 +1,2 @@\n"), "{}", ins.diff);

        let del = create_unified_diff(&UnifiedDiffRequest {
            path: "a.txt".to_string(),
            old_text: Some("first\nsecond\n".to_string()),
            new_text: String::new(),
            context_lines: Some(3),
        })
        .unwrap();
        assert!(del.diff.contains("@@ -1,2 +1,0 @@\n"), "{}", del.diff);
    }

    #[test]
    fn v4_index_handles_multibyte_utf8_shared_prefix_and_rejects_malformed_strip_len() {
        // "文档一.md" (bytes: E6 96 87 E6 A1 A3 E4 B8 80 2E 6D 64)
        // "文档七.md" (bytes: E6 96 87 E6 A1 A3 E4 B8 83 2E 6D 64)
        // They share 8 bytes including E4 B8 (mid-UTF-8 char!), strip_len = 4, suffix = [0x83, b'.', b'm', b'd'].
        let mut buf = Vec::new();
        buf.extend_from_slice(b"DIRC");
        buf.extend_from_slice(&4u32.to_be_bytes());
        buf.extend_from_slice(&2u32.to_be_bytes());
        // Entry 1
        buf.extend_from_slice(&[0u8; 62]);
        buf.push(0); // strip_len = 0
        buf.extend_from_slice("文档一.md".as_bytes());
        buf.push(0);
        // Entry 2: strip last 4 bytes ("80 2E 6D 64") leaving mid-UTF-8 prefix ending in E4 B8
        buf.extend_from_slice(&[0u8; 62]);
        buf.push(4); // strip_len = 4
        buf.extend_from_slice(&[0x83, b'.', b'm', b'd']);
        buf.push(0);

        let parsed = parse_git_index_bytes(&buf, None).unwrap();
        assert_eq!(parsed.files, vec!["文档一.md".to_string(), "文档七.md".to_string()]);

        // Malformed strip_len > prev_path.len() must fail cleanly without panic
        let mut bad = Vec::new();
        bad.extend_from_slice(b"DIRC");
        bad.extend_from_slice(&4u32.to_be_bytes());
        bad.extend_from_slice(&1u32.to_be_bytes());
        bad.extend_from_slice(&[0u8; 62]);
        bad.push(50);
        bad.extend_from_slice(b"a\0");
        assert!(parse_git_index_bytes(&bad, None).is_err());

        // Malformed huge entry_count must fail cleanly without OOM
        let mut huge_count = Vec::new();
        huge_count.extend_from_slice(b"DIRC");
        huge_count.extend_from_slice(&2u32.to_be_bytes());
        huge_count.extend_from_slice(&u32::MAX.to_be_bytes());
        assert!(parse_git_index_bytes(&huge_count, None).is_err());

        // Corrupt header and unsupported version must fail cleanly
        assert!(parse_git_index_bytes(b"NOPE", None).is_err());
        let mut bad_ver = Vec::new();
        bad_ver.extend_from_slice(b"DIRC");
        bad_ver.extend_from_slice(&5u32.to_be_bytes());
        bad_ver.extend_from_slice(&0u32.to_be_bytes());
        assert!(parse_git_index_bytes(&bad_ver, None).is_err());
    }

    #[test]
    fn v3_index_supports_extended_flags_and_deduplicates_merge_stages() {
        fn push_v2_v3_entry(buf: &mut Vec<u8>, flags: u16, extended: bool, name: &[u8]) {
            let start = buf.len();
            buf.extend_from_slice(&[0u8; 60]);
            buf.extend_from_slice(&flags.to_be_bytes());
            if extended {
                buf.extend_from_slice(&0u16.to_be_bytes());
            }
            buf.extend_from_slice(name);
            buf.push(0);
            let rem = (buf.len() - start) % 8;
            if rem != 0 {
                buf.resize(buf.len() + (8 - rem), 0);
            }
        }

        let mut buf = Vec::new();
        buf.extend_from_slice(b"DIRC");
        buf.extend_from_slice(&3u32.to_be_bytes());
        buf.extend_from_slice(&3u32.to_be_bytes());
        // Entry 1: extended flag set (0x4000) + stage 1
        push_v2_v3_entry(&mut buf, 0x4000 | (1 << 12), true, b"conflict.rs");
        // Entry 2: same path stage 2 -> must deduplicate
        push_v2_v3_entry(&mut buf, 2 << 12, false, b"conflict.rs");
        // Entry 3: normal entry
        push_v2_v3_entry(&mut buf, 0, false, b"src/lib.rs");

        let parsed = parse_git_index_bytes(&buf, None).unwrap();
        assert_eq!(parsed.files, vec!["conflict.rs".to_string(), "src/lib.rs".to_string()]);

        // Truncated entry padding must fail cleanly
        let mut trunc = buf.clone();
        trunc.pop();
        assert!(parse_git_index_bytes(&trunc, None).is_err());
    }

    #[test]
    fn resolves_worktree_relative_gitdir_commondir_and_packed_refs() {
        let dir = std::env::temp_dir().join(format!("pilot-git-wt-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let common = dir.join("main/.git");
        let wt_git = common.join("worktrees/feat");
        let wt_dir = dir.join("wt-feat/nested/sub");
        fs::create_dir_all(&wt_git).unwrap();
        fs::create_dir_all(&wt_dir).unwrap();

        // Worktree .git file using relative gitdir: path
        fs::write(
            dir.join("wt-feat/.git"),
            "gitdir: ../main/.git/worktrees/feat\r\n",
        )
        .unwrap();
        fs::write(wt_git.join("commondir"), "../..\n").unwrap();
        fs::write(wt_git.join("HEAD"), "ref: refs/heads/feature/demo\n").unwrap();

        let sha = "0123456789abcdef0123456789abcdef01234567";
        let peeled = "fedcba9876543210fedcba9876543210fedcba98";
        fs::write(
            common.join("packed-refs"),
            format!(
                "# pack-refs with: peeled fully-peeled sorted\n\
                 {sha} refs/tags/v1.0\n\
                 ^{peeled}\n\
                 {sha}   refs/heads/feature/demo\n"
            ),
        )
        .unwrap();

        let info = repo_info(&RepoInfoRequest {
            workspace: wt_dir.to_string_lossy().to_string(),
        });
        assert!(info.is_git_repo);
        assert!(!info.detached);
        assert_eq!(info.branch, "feature/demo");
        assert_eq!(info.head_sha, sha);

        // Path traversal in HEAD ref must not escape git_dir
        assert!(!is_safe_ref_name("../../etc/passwd"));
        assert!(!is_safe_ref_name("/abs/ref"));
        assert!(is_safe_ref_name("refs/heads/main"));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn handles_crlf_no_trailing_newline_and_long_lines_in_unified_diff() {
        // CRLF-only change yields empty diff
        let crlf_same = create_unified_diff(&UnifiedDiffRequest {
            path: "dir/file.txt\nFAKE".to_string(),
            old_text: Some("alpha\r\nbeta\r\n".to_string()),
            new_text: "alpha\nbeta\n".to_string(),
            context_lines: Some(3),
        })
        .unwrap();
        assert!(crlf_same.diff.is_empty());
        assert_eq!(crlf_same.added, 0);
        assert_eq!(crlf_same.removed, 0);

        // No trailing newline + super-long 200 KiB line + sanitized path header
        let long_a = "a".repeat(200_000);
        let long_b = format!("{long_a}_tail");
        let res = create_unified_diff(&UnifiedDiffRequest {
            path: "./sub/long.txt\r\nINJECT".to_string(),
            old_text: Some(format!("head\n{long_a}")),
            new_text: format!("head\n{long_b}"),
            context_lines: Some(2),
        })
        .unwrap();
        assert_eq!(res.added, 1);
        assert_eq!(res.removed, 1);
        assert!(res.diff.starts_with("diff --git a/sub/long.txtINJECT b/sub/long.txtINJECT\n"));
        assert!(!res.diff.lines().any(|l| l == "INJECT"));
    }

    fn run_git_cmd(dir: &Path, args: &[&str]) -> bool {
        std::process::Command::new("git")
            .args(args)
            .current_dir(dir)
            .env("GIT_AUTHOR_NAME", "Pilot Tester")
            .env("GIT_AUTHOR_EMAIL", "tester@pilot.local")
            .env("GIT_COMMITTER_NAME", "Pilot Tester")
            .env("GIT_COMMITTER_EMAIL", "tester@pilot.local")
            .output()
            .is_ok_and(|o| o.status.success())
    }

    #[test]
    fn in_process_status_log_worktrees_and_working_diff_cover_loose_and_packed_repos() {
        let base = std::env::temp_dir().join(format!(
            "pilot-git-engine-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&base);
        let repo = base.join("repo");
        fs::create_dir_all(&repo).unwrap();
        if !run_git_cmd(&repo, &["init", "-b", "main"]) && !run_git_cmd(&repo, &["init"]) {
            let _ = fs::remove_dir_all(&base);
            return;
        }
        assert!(run_git_cmd(&repo, &["config", "core.autocrlf", "false"]));

        fs::write(repo.join(".gitignore"), "*.ignored\nbuild/\n").unwrap();
        fs::write(repo.join("keep.txt"), "line1\nline2\nline3\n").unwrap();
        fs::write(repo.join("remove.txt"), "bye1\nbye2\n").unwrap();
        fs::write(repo.join("bin.dat"), [0u8, 1, 2, 3]).unwrap();
        assert!(run_git_cmd(&repo, &["add", "."]));
        assert!(run_git_cmd(&repo, &["commit", "-m", "initial commit"]));

        fs::write(repo.join("keep.txt"), "line1\nline2_v2\nline3\n").unwrap();
        assert!(run_git_cmd(&repo, &["add", "keep.txt"]));
        assert!(run_git_cmd(&repo, &["commit", "-m", "second commit: 更新 keep.txt"]));

        // Pack objects to exercise packfile v2 + OFS_DELTA/REF_DELTA reader.
        assert!(run_git_cmd(&repo, &["gc", "--quiet"]));

        // Create worktree changes: modified, deleted, untracked, ignored, staged add, binary change.
        fs::write(repo.join("keep.txt"), "line1\nline2_v3\nline3\nline4\n").unwrap();
        fs::remove_file(repo.join("remove.txt")).unwrap();
        fs::write(repo.join("untracked.txt"), "fresh\n").unwrap();
        fs::write(repo.join("secret.ignored"), "should ignore\n").unwrap();
        fs::create_dir_all(repo.join("build")).unwrap();
        fs::write(repo.join("build/out.txt"), "ignored dir\n").unwrap();
        fs::write(repo.join("staged_new.txt"), "added\n").unwrap();
        assert!(run_git_cmd(&repo, &["add", "staged_new.txt"]));
        fs::write(repo.join("bin.dat"), [0u8, 1, 2, 9]).unwrap();

        let repo_str = repo.to_string_lossy().to_string();
        let st = status_porcelain(&StatusPorcelainRequest {
            workspace: repo_str.clone(),
            limit: Some(100),
            include_untracked: true,
        })
        .unwrap();
        assert!(st.is_git_repo);
        assert!(st.has_head);
        assert!(!st.head_sha.is_empty());
        assert!(st.entries.iter().any(|e| e.path == "keep.txt" && e.status == "M"));
        assert!(st.entries.iter().any(|e| e.path == "remove.txt" && e.status == "D"));
        assert!(st.entries.iter().any(|e| e.path == "untracked.txt" && e.status == "??"));
        assert!(st.entries.iter().any(|e| e.path == "staged_new.txt" && e.status == "A"));
        assert!(st.entries.iter().any(|e| e.path == "bin.dat" && e.status == "M"));
        assert!(!st.entries.iter().any(|e| e.path.contains("ignored") || e.path.starts_with("build/")));

        let log = log_recent(&LogRecentRequest {
            workspace: repo_str.clone(),
            limit: Some(5),
        })
        .unwrap();
        assert!(log.is_git_repo);
        assert_eq!(log.commits.len(), 2);
        assert_eq!(log.commits[0].subject, "second commit: 更新 keep.txt");
        assert_eq!(log.commits[1].subject, "initial commit");
        assert_eq!(log.commits[0].author, "Pilot Tester");
        assert!(log.commits[0].iso_date.contains('T'));

        let wdiff = working_diff(&WorkingDiffRequest {
            workspace: repo_str.clone(),
            paths: None,
            against: Some("head".to_string()),
            context_lines: Some(3),
            max_diff_bytes: None,
        })
        .unwrap();
        assert!(wdiff.is_git_repo);
        assert!(wdiff.diff.contains("-line2_v2\n+line2_v3\n"), "{}", wdiff.diff);
        assert!(wdiff.diff.contains("+line4\n"), "{}", wdiff.diff);
        assert!(wdiff.diff.contains("deleted file mode 100644"), "{}", wdiff.diff);
        assert!(wdiff.files.iter().any(|f| f.path == "bin.dat" && f.binary && f.diff.is_empty()));
        assert!(wdiff.total_added >= 3);
        assert!(wdiff.total_removed >= 3);

        // Linked worktree test
        let wt_dir = base.join("wt-extra");
        assert!(run_git_cmd(
            &repo,
            &["worktree", "add", "-b", "feat/wt-test", &wt_dir.to_string_lossy()]
        ));
        let wts = worktrees(&WorktreesRequest {
            workspace: wt_dir.to_string_lossy().to_string(),
        })
        .unwrap();
        assert!(wts.is_git_repo);
        assert_eq!(wts.worktrees.len(), 2);
        assert!(wts.worktrees.iter().any(|w| w.is_main));
        assert!(wts
            .worktrees
            .iter()
            .any(|w| !w.is_main && w.branch == "feat/wt-test" && !w.prunable));

        // Verify dispatch_extra routes all 4 new ops and returns None for unknown ops
        for op in [
            "git.status_porcelain",
            "git.log_recent",
            "git.worktrees",
            "git.working_diff",
        ] {
            let req = serde_json::json!({ "workspace": repo_str }).to_string();
            let raw = dispatch_extra(op, &req).expect("expected handled op");
            let v: serde_json::Value = serde_json::from_str(&raw).unwrap();
            assert_eq!(v["ok"], true, "{op} failed: {raw}");
        }
        assert!(dispatch_extra("git.unknown_op", "{}").is_none());

        let _ = run_git_cmd(
            &repo,
            &["worktree", "remove", "--force", &wt_dir.to_string_lossy()],
        );
        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn reads_current_packed_workspace_log_and_worktrees() {
        let cwd = std::env::current_dir().unwrap();
        let ws = cwd.to_string_lossy().to_string();
        let log = log_recent(&LogRecentRequest {
            workspace: ws.clone(),
            limit: Some(5),
        })
        .unwrap();
        assert!(log.is_git_repo);
        assert!(!log.commits.is_empty());
        assert_eq!(log.commits[0].sha.len(), 40);

        let wts = worktrees(&WorktreesRequest { workspace: ws }).unwrap();
        assert!(wts.is_git_repo);
        assert!(!wts.worktrees.is_empty());
    }
}
