use crate::objects::{
    format_iso8601, git_blob_sha1_bytes, git_blob_sha1_file, hex_decode_20, hex_encode,
    ObjectKind, ObjectStore,
};
use crate::{
    create_unified_diff, is_valid_git_sha, read_bounded_text, read_u16_be, read_u32_be,
    read_varint, resolve_abs_dir, resolve_ref_sha, UnifiedDiffRequest, MAX_GIT_META_FILE_BYTES,
    MAX_INDEX_BYTES, MAX_INDEX_PATH_BYTES,
};
use ignore::WalkBuilder;
use serde::{Deserialize, Serialize};
use std::cmp::Ordering;
use std::collections::{BTreeMap, BinaryHeap, HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

const MAX_STATUS_ENTRIES: usize = 50_000;
const DEFAULT_STATUS_LIMIT: usize = 5_000;
const MAX_LOG_LIMIT: usize = 200;
const DEFAULT_LOG_LIMIT: usize = 20;
const MAX_WORKTREES: usize = 512;
const DEFAULT_WORKING_DIFF_BYTES: usize = 2 * 1024 * 1024;
const MAX_WORKING_DIFF_BYTES: usize = 16 * 1024 * 1024;
const MAX_WORKING_DIFF_FILE_BYTES: u64 = 4 * 1024 * 1024;
const BINARY_SNIFF_BYTES: usize = 8192;

#[derive(Clone, Debug)]
pub struct RepoLayout {
    pub work_tree: PathBuf,
    pub git_dir: PathBuf,
    pub common_dir: PathBuf,
}

#[derive(Clone, Debug)]
pub struct IndexEntry {
    pub path: String,
    pub sha1: [u8; 20],
    pub mode: u32,
    pub size: u32,
    pub mtime_sec: u32,
    pub mtime_nsec: u32,
    pub stage: u8,
    pub assume_valid: bool,
    pub skip_worktree: bool,
}

#[derive(Deserialize)]
pub struct StatusPorcelainRequest {
    pub workspace: String,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default = "default_true")]
    pub include_untracked: bool,
}

fn default_true() -> bool {
    true
}

#[derive(Serialize)]
pub struct StatusEntry {
    pub path: String,
    pub status: String,
    pub porcelain: String,
    pub index_status: String,
    pub worktree_status: String,
}

#[derive(Serialize)]
pub struct StatusPorcelainResponse {
    pub is_git_repo: bool,
    pub has_head: bool,
    pub branch: String,
    pub head_sha: String,
    pub possible_rename: bool,
    pub truncated: bool,
    pub entries: Vec<StatusEntry>,
}

#[derive(Deserialize)]
pub struct LogRecentRequest {
    pub workspace: String,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Serialize)]
pub struct CommitLogItem {
    pub sha: String,
    pub short_sha: String,
    pub author: String,
    pub author_email: String,
    pub timestamp: i64,
    pub iso_date: String,
    pub subject: String,
}

#[derive(Serialize)]
pub struct LogRecentResponse {
    pub is_git_repo: bool,
    pub branch: String,
    pub head_sha: String,
    pub commits: Vec<CommitLogItem>,
}

#[derive(Deserialize)]
pub struct WorktreesRequest {
    pub workspace: String,
}

#[derive(Serialize)]
pub struct WorktreeEntry {
    pub name: String,
    pub path: String,
    pub git_dir: String,
    pub branch: String,
    pub head_sha: String,
    pub detached: bool,
    pub is_main: bool,
    pub locked: bool,
    pub lock_reason: String,
    pub prunable: bool,
}

#[derive(Serialize)]
pub struct WorktreesResponse {
    pub is_git_repo: bool,
    pub main_worktree: String,
    pub worktrees: Vec<WorktreeEntry>,
}

#[derive(Deserialize)]
pub struct WorkingDiffRequest {
    pub workspace: String,
    #[serde(default)]
    pub paths: Option<Vec<String>>,
    #[serde(default)]
    pub against: Option<String>,
    #[serde(default)]
    pub context_lines: Option<usize>,
    #[serde(default)]
    pub max_diff_bytes: Option<usize>,
}

#[derive(Serialize)]
pub struct WorkingFileDiff {
    pub path: String,
    pub status: String,
    pub added: usize,
    pub removed: usize,
    pub binary: bool,
    pub diff: String,
}

#[derive(Serialize)]
pub struct WorkingDiffResponse {
    pub is_git_repo: bool,
    pub files: Vec<WorkingFileDiff>,
    pub diff: String,
    pub total_added: usize,
    pub total_removed: usize,
    pub truncated: bool,
}

pub fn discover_repo_layout(workspace: &Path) -> Option<RepoLayout> {
    let mut cursor = resolve_abs_dir(workspace);
    if cursor.is_file() {
        cursor.pop();
    }
    for _ in 0..32 {
        let dot_git = cursor.join(".git");
        if dot_git.is_dir() {
            return Some(RepoLayout {
                work_tree: cursor,
                git_dir: dot_git.clone(),
                common_dir: dot_git,
            });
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
            return Some(RepoLayout {
                work_tree: cursor,
                git_dir: resolved,
                common_dir: common,
            });
        }
        if !cursor.pop() {
            break;
        }
    }
    None
}

fn read_head_state(git_dir: &Path, common_dir: &Path) -> (String, String, bool) {
    let head_raw = read_bounded_text(&git_dir.join("HEAD"), MAX_GIT_META_FILE_BYTES).unwrap_or_default();
    let head = head_raw.trim();
    if let Some(ref_name) = head.strip_prefix("ref:") {
        let ref_clean = ref_name.trim();
        let branch = ref_clean
            .strip_prefix("refs/heads/")
            .unwrap_or(ref_clean)
            .to_string();
        let sha = resolve_ref_sha(git_dir, common_dir, ref_clean);
        (branch, sha, false)
    } else if is_valid_git_sha(head) {
        (String::new(), head.to_string(), true)
    } else {
        (String::new(), String::new(), false)
    }
}

pub fn read_index_entries(git_dir: &Path) -> Result<Vec<IndexEntry>, String> {
    let index_path = git_dir.join("index");
    let meta = match fs::metadata(&index_path) {
        Ok(m) => m,
        Err(_) => return Ok(Vec::new()),
    };
    if meta.len() > MAX_INDEX_BYTES as u64 {
        return Err("Git index exceeds 64 MiB safety limit".to_string());
    }
    let buf = fs::read(&index_path).map_err(|e| format!("Failed to read .git/index: {e}"))?;
    parse_index_entries_bytes(&buf)
}

pub fn parse_index_entries_bytes(buf: &[u8]) -> Result<Vec<IndexEntry>, String> {
    if buf.len() < 12 || &buf[0..4] != b"DIRC" {
        return Err("Invalid .git/index header".to_string());
    }
    let version = read_u32_be(buf, 4).ok_or("Truncated index version")?;
    if !(2..=4).contains(&version) {
        return Err(format!("Unsupported .git/index version {version}"));
    }
    let entry_count = read_u32_be(buf, 8).ok_or("Truncated entry count")? as usize;
    let initial_cap = entry_count.min(buf.len() / 64).min(4096);

    let mut pos = 12usize;
    let mut entries = Vec::with_capacity(initial_cap);
    let mut prev_path_bytes: Vec<u8> = Vec::new();

    for _ in 0..entry_count {
        let entry_start = pos;
        let fixed_end = pos.checked_add(62).ok_or("Index offset overflow")?;
        if fixed_end > buf.len() {
            return Err("Truncated .git/index entry header".to_string());
        }
        let mtime_sec = read_u32_be(buf, pos + 8).ok_or("Truncated mtime_sec")?;
        let mtime_nsec = read_u32_be(buf, pos + 12).ok_or("Truncated mtime_nsec")?;
        let mode = read_u32_be(buf, pos + 24).ok_or("Truncated mode")?;
        let size = read_u32_be(buf, pos + 36).ok_or("Truncated size")?;
        let sha1: [u8; 20] = buf[pos + 40..pos + 60]
            .try_into()
            .map_err(|_| "Truncated sha1")?;
        let flags = read_u16_be(buf, pos + 60).ok_or("Truncated flags")?;
        let assume_valid = (flags & 0x8000) != 0;
        let extended = version >= 3 && (flags & 0x4000) != 0;
        let stage = ((flags >> 12) & 0x03) as u8;
        pos = fixed_end;
        let mut skip_worktree = false;
        if extended {
            let ext_end = pos.checked_add(2).ok_or("Index offset overflow")?;
            if ext_end > buf.len() {
                return Err("Truncated .git/index extended flags".to_string());
            }
            let ext_flags = read_u16_be(buf, pos).ok_or("Truncated extended flags")?;
            skip_worktree = (ext_flags & 0x4000) != 0;
            pos = ext_end;
        }

        let path_bytes = if version == 4 {
            let strip_len = read_varint(buf, &mut pos).ok_or("Truncated v4 prefix varint")?;
            if strip_len > prev_path_bytes.len() {
                return Err(
                    "Malformed v4 index prefix strip_len exceeds previous path length".to_string(),
                );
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
            entries.push(IndexEntry {
                path: String::from_utf8_lossy(&prev_path_bytes).into_owned(),
                sha1,
                mode,
                size,
                mtime_sec,
                mtime_nsec,
                stage,
                assume_valid,
                skip_worktree,
            });
        }
    }

    Ok(entries)
}

fn is_worktree_entry_modified(work_tree: &Path, entry: &IndexEntry, index_mtime_sec: u64) -> Option<char> {
    if entry.assume_valid || entry.skip_worktree {
        return None;
    }
    if entry.mode == 0o160000 {
        // Submodule gitlink: only report missing directory as deleted.
        let full = work_tree.join(&entry.path);
        return (!full.exists()).then_some('D');
    }
    let full = work_tree.join(&entry.path);
    let Ok(meta) = fs::symlink_metadata(&full) else {
        return Some('D');
    };
    if entry.mode == 0o120000 {
        if !meta.file_type().is_symlink() {
            return Some('M');
        }
        let Ok(target) = fs::read_link(&full) else {
            return Some('M');
        };
        let target_str = target.to_string_lossy();
        let hash = git_blob_sha1_bytes(target_str.as_bytes());
        return (hash != entry.sha1).then_some('M');
    }
    if !meta.is_file() {
        return Some('M');
    }
    // Fast stat check: size + mtime match avoids hashing untouched files (guarded against racy-git).
    let file_len = meta.len();
    if file_len == u64::from(entry.size) {
        if let Ok(modified) = meta.modified() {
            if let Ok(dur) = modified.duration_since(UNIX_EPOCH) {
                let sec = dur.as_secs();
                let sec_matches = (sec as u32) == entry.mtime_sec;
                let nsec_matches = entry.mtime_nsec == 0 || dur.subsec_nanos() == entry.mtime_nsec;
                let racy = index_mtime_sec > 0 && sec >= index_mtime_sec;
                if sec_matches && nsec_matches && !racy {
                    return None;
                }
            }
        }
    }
    match git_blob_sha1_file(&full) {
        Ok(hash) => (hash != entry.sha1).then_some('M'),
        Err(_) => Some('M'),
    }
}

fn simplify_status_code(x: char, y: char) -> String {
    if x == '?' && y == '?' {
        return "??".to_string();
    }
    if x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D') {
        return "U".to_string();
    }
    if x == 'A' || y == 'A' {
        return "A".to_string();
    }
    if x == 'D' || y == 'D' {
        return "D".to_string();
    }
    if x == 'M' || y == 'M' {
        return "M".to_string();
    }
    let s = format!("{x}{y}").trim().to_string();
    if s.is_empty() {
        "?".to_string()
    } else {
        s
    }
}

/// In-process zero-fork `git status --porcelain=v1 -uall` equivalent respecting `.gitignore`.
pub fn status_porcelain(req: &StatusPorcelainRequest) -> Result<StatusPorcelainResponse, String> {
    let workspace = Path::new(&req.workspace);
    let Some(layout) = discover_repo_layout(workspace) else {
        return Ok(StatusPorcelainResponse {
            is_git_repo: false,
            has_head: false,
            branch: String::new(),
            head_sha: String::new(),
            possible_rename: false,
            truncated: false,
            entries: Vec::new(),
        });
    };

    let (branch, head_sha, _) = read_head_state(&layout.git_dir, &layout.common_dir);
    let has_head = !head_sha.is_empty();
    let limit = req
        .limit
        .unwrap_or(DEFAULT_STATUS_LIMIT)
        .clamp(1, MAX_STATUS_ENTRIES);

    let index_mtime_sec = fs::metadata(layout.git_dir.join("index"))
        .ok()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs());
    let index_entries = read_index_entries(&layout.git_dir)?;
    let mut store = ObjectStore::open(&layout.common_dir);
    let head_tree: HashMap<String, ([u8; 20], u32)> = if let Some(head_oid) = hex_decode_20(&head_sha)
    {
        let commit = store.read_commit(&head_oid)?;
        store.read_tree_flat(&commit.tree)?
    } else {
        HashMap::new()
    };

    // Group index entries by path (handling merge conflict stages 1/2/3).
    let mut index_by_path: BTreeMap<String, Vec<&IndexEntry>> = BTreeMap::new();
    for entry in &index_entries {
        index_by_path
            .entry(entry.path.clone())
            .or_default()
            .push(entry);
    }

    let mut status_map: BTreeMap<String, (char, char)> = BTreeMap::new();
    let mut has_staged_add = false;
    let mut has_staged_delete = false;

    for (path, group) in &index_by_path {
        let is_unmerged = group.iter().any(|e| e.stage > 0);
        if is_unmerged {
            status_map.insert(path.clone(), ('U', 'U'));
            continue;
        }
        let entry = group[0];
        let x = match head_tree.get(path) {
            None => {
                has_staged_add = true;
                'A'
            }
            Some((head_oid, _)) => {
                if head_oid != &entry.sha1 {
                    'M'
                } else {
                    ' '
                }
            }
        };
        let y = is_worktree_entry_modified(&layout.work_tree, entry, index_mtime_sec).unwrap_or(' ');
        if x != ' ' || y != ' ' {
            status_map.insert(path.clone(), (x, y));
        }
    }

    // Files present in HEAD but removed from index (staged deletions).
    for head_path in head_tree.keys() {
        if !index_by_path.contains_key(head_path) {
            has_staged_delete = true;
            status_map.insert(head_path.clone(), ('D', ' '));
        }
    }

    let mut truncated = false;
    if req.include_untracked {
        let work_tree_canon = layout.work_tree.clone();
        let mut walker = WalkBuilder::new(&work_tree_canon);
        walker
            .hidden(false)
            .git_ignore(true)
            .git_global(true)
            .git_exclude(true)
            .parents(true)
            .require_git(false)
            .follow_links(false)
            .filter_entry(move |dent| {
                if dent.depth() == 0 {
                    return true;
                }
                let name = dent.file_name();
                if name == ".git" {
                    return false;
                }
                if dent.file_type().is_some_and(|ft| ft.is_dir()) && dent.path().join(".git").exists() {
                    return false;
                }
                true
            });

        for result in walker.build() {
            let Ok(dent) = result else {
                continue;
            };
            if dent.depth() == 0 {
                continue;
            }
            let Some(ft) = dent.file_type() else {
                continue;
            };
            if !ft.is_file() && !ft.is_symlink() {
                continue;
            }
            let Ok(rel) = dent.path().strip_prefix(&work_tree_canon) else {
                continue;
            };
            let rel_str = rel.to_string_lossy().replace('\\', "/");
            if rel_str.is_empty() || index_by_path.contains_key(&rel_str) {
                continue;
            }
            if status_map.len() >= limit {
                truncated = true;
                break;
            }
            status_map.entry(rel_str).or_insert(('?', '?'));
        }
    }

    let mut entries = Vec::with_capacity(status_map.len().min(limit));
    for (path, (x, y)) in status_map {
        if entries.len() >= limit {
            truncated = true;
            break;
        }
        entries.push(StatusEntry {
            path,
            status: simplify_status_code(x, y),
            porcelain: format!("{x}{y}"),
            index_status: x.to_string(),
            worktree_status: y.to_string(),
        });
    }

    Ok(StatusPorcelainResponse {
        is_git_repo: true,
        has_head,
        branch,
        head_sha,
        possible_rename: has_staged_add && has_staged_delete,
        truncated,
        entries,
    })
}

#[derive(Clone, Eq, PartialEq)]
struct LogQueueItem {
    committer_ts: i64,
    seq: usize,
    oid: [u8; 20],
}

impl Ord for LogQueueItem {
    fn cmp(&self, other: &Self) -> Ordering {
        self.committer_ts
            .cmp(&other.committer_ts)
            .then_with(|| other.seq.cmp(&self.seq))
    }
}

impl PartialOrd for LogQueueItem {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

/// In-process zero-fork commit log traversal starting at HEAD.
pub fn log_recent(req: &LogRecentRequest) -> Result<LogRecentResponse, String> {
    let workspace = Path::new(&req.workspace);
    let Some(layout) = discover_repo_layout(workspace) else {
        return Ok(LogRecentResponse {
            is_git_repo: false,
            branch: String::new(),
            head_sha: String::new(),
            commits: Vec::new(),
        });
    };

    let (branch, head_sha, _) = read_head_state(&layout.git_dir, &layout.common_dir);
    let limit = req
        .limit
        .unwrap_or(DEFAULT_LOG_LIMIT)
        .clamp(1, MAX_LOG_LIMIT);
    let Some(head_oid) = hex_decode_20(&head_sha) else {
        return Ok(LogRecentResponse {
            is_git_repo: true,
            branch,
            head_sha,
            commits: Vec::new(),
        });
    };

    let mut store = ObjectStore::open(&layout.common_dir);
    let first = store.read_commit(&head_oid)?;
    let mut heap = BinaryHeap::new();
    let mut seen: HashSet<[u8; 20]> = HashSet::new();
    let mut seq = 0usize;
    let mut cached = HashMap::new();

    seen.insert(head_oid);
    heap.push(LogQueueItem {
        committer_ts: first.committer_timestamp,
        seq,
        oid: head_oid,
    });
    cached.insert(head_oid, first);

    let mut commits = Vec::with_capacity(limit);
    while commits.len() < limit {
        let Some(item) = heap.pop() else {
            break;
        };
        let Some(commit) = cached.remove(&item.oid) else {
            continue;
        };
        let sha = hex_encode(&commit.oid);
        let short_sha = sha[..7.min(sha.len())].to_string();
        let iso_date = format_iso8601(commit.author_timestamp, &commit.author_tz);
        let parents = commit.parents.clone();
        commits.push(CommitLogItem {
            sha,
            short_sha,
            author: commit.author_name,
            author_email: commit.author_email,
            timestamp: commit.author_timestamp,
            iso_date,
            subject: commit.subject,
        });

        for parent_oid in parents {
            if seen.insert(parent_oid) && seen.len() <= limit * 8 + 64 {
                if let Ok(parent_commit) = store.read_commit(&parent_oid) {
                    seq += 1;
                    heap.push(LogQueueItem {
                        committer_ts: parent_commit.committer_timestamp,
                        seq,
                        oid: parent_oid,
                    });
                    cached.insert(parent_oid, parent_commit);
                }
            }
        }
    }

    Ok(LogRecentResponse {
        is_git_repo: true,
        branch,
        head_sha,
        commits,
    })
}

fn is_bare_repo(common_dir: &Path) -> bool {
    let Some(cfg) = read_bounded_text(&common_dir.join("config"), MAX_GIT_META_FILE_BYTES) else {
        return false;
    };
    let mut in_core = false;
    for line in cfg.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with('[') && trimmed.ends_with(']') {
            in_core = trimmed.eq_ignore_ascii_case("[core]");
        } else if in_core {
            if let Some((k, v)) = trimmed.split_once('=') {
                if k.trim().eq_ignore_ascii_case("bare") {
                    return v.trim().eq_ignore_ascii_case("true");
                }
            }
        }
    }
    false
}

/// In-process zero-fork `.git/worktrees/*` and main worktree metadata inspector.
pub fn worktrees(req: &WorktreesRequest) -> Result<WorktreesResponse, String> {
    let workspace = Path::new(&req.workspace);
    let Some(layout) = discover_repo_layout(workspace) else {
        return Ok(WorktreesResponse {
            is_git_repo: false,
            main_worktree: String::new(),
            worktrees: Vec::new(),
        });
    };

    let bare = is_bare_repo(&layout.common_dir);
    let main_worktree_path = if !bare && layout.common_dir.file_name().and_then(|s| s.to_str()) == Some(".git") {
        layout
            .common_dir
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(|| layout.common_dir.clone())
    } else {
        layout.common_dir.clone()
    };
    let main_worktree_str = main_worktree_path.to_string_lossy().to_string();
    let (main_branch, main_sha, main_detached) = read_head_state(&layout.common_dir, &layout.common_dir);

    let mut list = vec![WorktreeEntry {
        name: "main".to_string(),
        path: main_worktree_str.clone(),
        git_dir: layout.common_dir.to_string_lossy().to_string(),
        branch: main_branch,
        head_sha: main_sha,
        detached: main_detached,
        is_main: true,
        locked: false,
        lock_reason: String::new(),
        prunable: !main_worktree_path.exists(),
    }];

    let wt_root = layout.common_dir.join("worktrees");
    if let Ok(read_dir) = fs::read_dir(&wt_root) {
        let mut dirs: Vec<PathBuf> = read_dir
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir())
            .collect();
        dirs.sort();
        dirs.truncate(MAX_WORKTREES);

        for wt_admin in dirs {
            let name = wt_admin
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_default();
            let gitdir_raw = match read_bounded_text(&wt_admin.join("gitdir"), MAX_GIT_META_FILE_BYTES) {
                Some(s) => s.lines().next().unwrap_or("").trim().to_string(),
                None => continue,
            };
            if gitdir_raw.is_empty() || gitdir_raw.contains('\0') {
                continue;
            }
            let dot_git_path = if Path::new(&gitdir_raw).is_absolute() {
                PathBuf::from(&gitdir_raw)
            } else {
                wt_admin.join(&gitdir_raw)
            };
            let wt_path = if dot_git_path.file_name().and_then(|s| s.to_str()) == Some(".git") {
                dot_git_path
                    .parent()
                    .map(Path::to_path_buf)
                    .unwrap_or(dot_git_path)
            } else {
                dot_git_path
            };
            let wt_path_resolved = fs::canonicalize(&wt_path).unwrap_or(wt_path);
            let (branch, head_sha, detached) = read_head_state(&wt_admin, &layout.common_dir);
            let lock_file = wt_admin.join("locked");
            let locked = lock_file.exists();
            let lock_reason = if locked {
                read_bounded_text(&lock_file, 4096)
                    .map(|s| s.trim().to_string())
                    .unwrap_or_default()
            } else {
                String::new()
            };
            let prunable = !wt_path_resolved.exists();
            list.push(WorktreeEntry {
                name,
                path: wt_path_resolved.to_string_lossy().to_string(),
                git_dir: wt_admin.to_string_lossy().to_string(),
                branch,
                head_sha,
                detached,
                is_main: false,
                locked,
                lock_reason,
                prunable,
            });
        }
    }

    Ok(WorktreesResponse {
        is_git_repo: true,
        main_worktree: main_worktree_str,
        worktrees: list,
    })
}

fn is_binary_bytes(bytes: &[u8]) -> bool {
    let sample_len = bytes.len().min(BINARY_SNIFF_BYTES);
    bytes[..sample_len].contains(&0)
}

fn sanitize_rel_filter(raw: &str) -> Option<String> {
    let mut s = raw.replace('\\', "/").trim().to_string();
    while s.starts_with("./") {
        s = s[2..].to_string();
    }
    if s.is_empty()
        || s.starts_with('/')
        || s.contains('\0')
        || (s.len() >= 2 && s.as_bytes()[1] == b':')
    {
        return None;
    }
    if s.split('/').any(|seg| seg.is_empty() || seg == "." || seg == "..") {
        return None;
    }
    Some(s)
}

fn has_symlink_component(work_tree: &Path, rel: &str) -> bool {
    let mut cur = work_tree.to_path_buf();
    for seg in rel.split('/') {
        cur.push(seg);
        if let Ok(meta) = fs::symlink_metadata(&cur) {
            if meta.file_type().is_symlink() {
                return true;
            }
        }
    }
    false
}

fn build_deleted_file_diff(path: &str, old_text: &str) -> (String, usize) {
    let normalized = old_text
        .strip_suffix("\r\n")
        .or_else(|| old_text.strip_suffix('\n'))
        .unwrap_or(old_text);
    let lines: Vec<&str> = if old_text.is_empty() {
        Vec::new()
    } else {
        normalized
            .split('\n')
            .map(|l| l.strip_suffix('\r').unwrap_or(l))
            .collect()
    };
    let mut out = String::new();
    out.push_str(&format!("diff --git a/{path} b/{path}\n"));
    out.push_str("deleted file mode 100644\n");
    out.push_str(&format!("--- a/{path}\n"));
    out.push_str("+++ /dev/null\n");
    out.push_str(&format!("@@ -1,{} +0,0 @@\n", lines.len()));
    for line in &lines {
        out.push('-');
        out.push_str(line);
        out.push('\n');
    }
    (out, lines.len())
}

/// In-process Histogram Diff comparing HEAD (or index) objects directly against working tree files.
pub fn working_diff(req: &WorkingDiffRequest) -> Result<WorkingDiffResponse, String> {
    let workspace = Path::new(&req.workspace);
    let Some(layout) = discover_repo_layout(workspace) else {
        return Ok(WorkingDiffResponse {
            is_git_repo: false,
            files: Vec::new(),
            diff: String::new(),
            total_added: 0,
            total_removed: 0,
            truncated: false,
        });
    };

    let against_index = req
        .against
        .as_deref()
        .is_some_and(|s| s.eq_ignore_ascii_case("index"));
    let context_lines = req.context_lines.unwrap_or(3).min(20);
    let max_diff_bytes = req
        .max_diff_bytes
        .unwrap_or(DEFAULT_WORKING_DIFF_BYTES)
        .clamp(4096, MAX_WORKING_DIFF_BYTES);

    let (_, head_sha, _) = read_head_state(&layout.git_dir, &layout.common_dir);
    let mut store = ObjectStore::open(&layout.common_dir);
    let index_entries = read_index_entries(&layout.git_dir)?;

    let mut base_blobs: HashMap<String, [u8; 20]> = HashMap::new();
    if !against_index {
        if let Some(head_oid) = hex_decode_20(&head_sha) {
            let commit = store.read_commit(&head_oid)?;
            for (p, (oid, mode)) in store.read_tree_flat(&commit.tree)? {
                if mode != 0o160000 {
                    base_blobs.insert(p, oid);
                }
            }
        }
    }
    if against_index || head_sha.is_empty() {
        for entry in &index_entries {
            if entry.stage == 0 && entry.mode != 0o160000 {
                base_blobs.insert(entry.path.clone(), entry.sha1);
            }
        }
    }

    let target_paths: Vec<String> = if let Some(explicit) = &req.paths {
        let mut seen = HashSet::new();
        let mut filtered = Vec::new();
        for p in explicit {
            if let Some(clean) = sanitize_rel_filter(p) {
                if seen.insert(clean.clone()) {
                    filtered.push(clean);
                }
            }
        }
        filtered
    } else {
        let scan = status_porcelain(&StatusPorcelainRequest {
            workspace: req.workspace.clone(),
            limit: Some(1000),
            include_untracked: false,
        })?;
        scan.entries
            .into_iter()
            .filter(|e| e.status != "??")
            .map(|e| e.path)
            .collect()
    };

    let mut files = Vec::new();
    let mut combined = String::new();
    let mut total_added = 0usize;
    let mut total_removed = 0usize;
    let mut truncated = false;

    for rel in target_paths {
        let base_bytes: Option<Vec<u8>> = match base_blobs.get(&rel) {
            Some(oid) => match store.read_object(oid) {
                Ok(obj) if obj.kind == ObjectKind::Blob => Some(obj.data),
                _ => None,
            },
            None => None,
        };

        let abs = layout.work_tree.join(&rel);
        let work_bytes: Option<Vec<u8>> = if has_symlink_component(&layout.work_tree, &rel) {
            None
        } else {
            match fs::symlink_metadata(&abs) {
                Ok(meta) if meta.is_file() => {
                    if meta.len() > MAX_WORKING_DIFF_FILE_BYTES {
                        truncated = true;
                        files.push(WorkingFileDiff {
                            path: rel,
                            status: if base_bytes.is_some() { "M" } else { "A" }.to_string(),
                            added: 0,
                            removed: 0,
                            binary: false,
                            diff: String::new(),
                        });
                        continue;
                    }
                    fs::read(&abs).ok()
                }
                _ => None,
            }
        };

        let (status, file_diff, added, removed, binary) = match (base_bytes, work_bytes) {
            (None, None) => continue,
            (Some(old_b), Some(new_b)) => {
                if old_b == new_b {
                    continue;
                }
                if is_binary_bytes(&old_b) || is_binary_bytes(&new_b) {
                    ("M".to_string(), String::new(), 0, 0, true)
                } else {
                    let old_s = String::from_utf8_lossy(&old_b).into_owned();
                    let new_s = String::from_utf8_lossy(&new_b).into_owned();
                    let res = create_unified_diff(&UnifiedDiffRequest {
                        path: rel.clone(),
                        old_text: Some(old_s),
                        new_text: new_s,
                        context_lines: Some(context_lines),
                    })?;
                    if res.diff.is_empty() {
                        continue;
                    }
                    ("M".to_string(), res.diff, res.added, res.removed, false)
                }
            }
            (None, Some(new_b)) => {
                if is_binary_bytes(&new_b) {
                    ("A".to_string(), String::new(), 0, 0, true)
                } else {
                    let new_s = String::from_utf8_lossy(&new_b).into_owned();
                    let res = create_unified_diff(&UnifiedDiffRequest {
                        path: rel.clone(),
                        old_text: None,
                        new_text: new_s,
                        context_lines: Some(context_lines),
                    })?;
                    ("A".to_string(), res.diff, res.added, res.removed, false)
                }
            }
            (Some(old_b), None) => {
                if is_binary_bytes(&old_b) {
                    ("D".to_string(), String::new(), 0, 0, true)
                } else {
                    let old_s = String::from_utf8_lossy(&old_b).into_owned();
                    let (diff_text, removed_lines) = build_deleted_file_diff(&rel, &old_s);
                    ("D".to_string(), diff_text, 0, removed_lines, false)
                }
            }
        };

        total_added = total_added.saturating_add(added);
        total_removed = total_removed.saturating_add(removed);

        let kept_diff = if combined.len().saturating_add(file_diff.len()) <= max_diff_bytes {
            combined.push_str(&file_diff);
            file_diff
        } else {
            truncated = true;
            String::new()
        };

        files.push(WorkingFileDiff {
            path: rel,
            status,
            added,
            removed,
            binary,
            diff: kept_diff,
        });
    }

    Ok(WorkingDiffResponse {
        is_git_repo: true,
        files,
        diff: combined,
        total_added,
        total_removed,
        truncated,
    })
}
