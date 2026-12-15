use imara_diff::intern::InternedInput;
use imara_diff::{diff, Algorithm};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

const MAX_DIFF_BYTES: usize = 16 * 1024 * 1024;
const MAX_INDEX_BYTES: usize = 64 * 1024 * 1024;
const DEFAULT_CONTEXT: usize = 3;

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
    let mut s = path.replace('\\', "/");
    while s.starts_with("./") {
        s = s[2..].to_string();
    }
    s.trim_start_matches('/').to_string()
}

fn split_lines_preserve(text: &str) -> Vec<&str> {
    if text.is_empty() {
        return Vec::new();
    }
    let normalized = text.strip_suffix('\n').unwrap_or(text);
    let normalized = normalized.strip_suffix('\r').unwrap_or(normalized);
    normalized
        .split('\n')
        .map(|l| l.strip_suffix('\r').unwrap_or(l))
        .collect()
}

pub fn create_unified_diff(req: &UnifiedDiffRequest) -> Result<UnifiedDiffResponse, String> {
    let old_len = req.old_text.as_ref().map_or(0, String::len);
    if old_len + req.new_text.len() > MAX_DIFF_BYTES {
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
        let old_header_start = if old_count == 0 { b_start } else { b_start + 1 };
        let new_header_start = if new_count == 0 { a_start } else { a_start + 1 };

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

fn discover_git_dir(workspace: &Path) -> Option<(PathBuf, PathBuf)> {
    let mut cursor = workspace.to_path_buf();
    for _ in 0..32 {
        let dot_git = cursor.join(".git");
        if dot_git.is_dir() {
            return Some((dot_git.clone(), dot_git));
        }
        if dot_git.is_file() {
            let content = fs::read_to_string(&dot_git).ok()?;
            let raw = content.trim().strip_prefix("gitdir:")?.trim();
            let resolved = if Path::new(raw).is_absolute() {
                PathBuf::from(raw)
            } else {
                cursor.join(raw)
            };
            let common = fs::read_to_string(resolved.join("commondir"))
                .ok()
                .map(|c| {
                    let p = Path::new(c.trim());
                    if p.is_absolute() {
                        p.to_path_buf()
                    } else {
                        resolved.join(p)
                    }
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

fn resolve_ref_sha(git_dir: &Path, common_dir: &Path, ref_name: &str) -> String {
    for base in [git_dir, common_dir] {
        let ref_file = base.join(ref_name);
        if let Ok(raw) = fs::read_to_string(&ref_file) {
            let trimmed = raw.trim();
            if trimmed.len() >= 40 {
                return trimmed.to_string();
            }
        }
    }
    if let Ok(packed) = fs::read_to_string(common_dir.join("packed-refs")) {
        for line in packed.lines() {
            let l = line.trim();
            if l.is_empty() || l.starts_with('#') || l.starts_with('^') {
                continue;
            }
            if let Some((sha, name)) = l.split_once(' ') {
                if name.trim() == ref_name {
                    return sha.trim().to_string();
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

    let head_raw = fs::read_to_string(git_dir.join("HEAD")).unwrap_or_default();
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
        RepoInfoResponse {
            is_git_repo: true,
            git_dir: git_dir.to_string_lossy().to_string(),
            branch: String::new(),
            head_sha: head.to_string(),
            detached: !head.is_empty(),
        }
    }
}

fn read_u32_be(buf: &[u8], pos: usize) -> Option<u32> {
    let slice: [u8; 4] = buf.get(pos..pos + 4)?.try_into().ok()?;
    Some(u32::from_be_bytes(slice))
}

fn read_u16_be(buf: &[u8], pos: usize) -> Option<u16> {
    let slice: [u8; 2] = buf.get(pos..pos + 2)?.try_into().ok()?;
    Some(u16::from_be_bytes(slice))
}

fn read_varint(buf: &[u8], pos: &mut usize) -> Option<usize> {
    let mut b = *buf.get(*pos)?;
    *pos += 1;
    let mut val = (b & 0x7f) as usize;
    while (b & 0x80) != 0 {
        val = val.checked_add(1)?.checked_shl(7)?;
        b = *buf.get(*pos)?;
        *pos += 1;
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
    if meta.len() as usize > MAX_INDEX_BYTES {
        return Err("Git index exceeds 64 MiB safety limit".to_string());
    }
    let buf = fs::read(&index_path).map_err(|e| format!("Failed to read .git/index: {e}"))?;
    if buf.len() < 12 || &buf[0..4] != b"DIRC" {
        return Err("Invalid .git/index header".to_string());
    }
    let version = read_u32_be(&buf, 4).ok_or("Truncated index version")?;
    if !(2..=4).contains(&version) {
        return Err(format!("Unsupported .git/index version {version}"));
    }
    let entry_count = read_u32_be(&buf, 8).ok_or("Truncated entry count")? as usize;
    let limit = req.limit.unwrap_or(100_000).max(1);

    let mut pos = 12usize;
    let mut files = Vec::with_capacity(entry_count.min(limit));
    let mut prev_path = String::new();
    let mut truncated = false;

    for _ in 0..entry_count {
        if files.len() >= limit {
            truncated = true;
            break;
        }
        let entry_start = pos;
        // 60 fixed bytes (timestamps, dev, ino, mode, uid, gid, size, 20-byte sha1) + 2-byte flags
        if pos + 62 > buf.len() {
            break;
        }
        let flags = read_u16_be(&buf, pos + 60).ok_or("Truncated flags")?;
        let extended = version >= 3 && (flags & 0x4000) != 0;
        pos += 62;
        if extended {
            if pos + 2 > buf.len() {
                break;
            }
            pos += 2;
        }

        let path = if version == 4 {
            let strip_len = read_varint(&buf, &mut pos).ok_or("Truncated v4 prefix varint")?;
            let nul_rel = buf[pos..].iter().position(|&b| b == 0).ok_or("Missing v4 NUL")?;
            let suffix = String::from_utf8_lossy(&buf[pos..pos + nul_rel]);
            pos += nul_rel + 1;
            let keep = prev_path.len().saturating_sub(strip_len);
            let mut full = String::with_capacity(keep + suffix.len());
            full.push_str(&prev_path[..keep]);
            full.push_str(&suffix);
            full
        } else {
            let nul_rel = buf[pos..].iter().position(|&b| b == 0).ok_or("Missing NUL")?;
            let p = String::from_utf8_lossy(&buf[pos..pos + nul_rel]).to_string();
            pos += nul_rel + 1;
            // v2/v3 pad entry length to multiple of 8 bytes
            let entry_len = pos - entry_start;
            let rem = entry_len % 8;
            if rem != 0 {
                pos += 8 - rem;
            }
            p
        };

        prev_path = path.clone();
        if !path.is_empty() {
            files.push(path);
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
}
