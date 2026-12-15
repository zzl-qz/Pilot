use globset::{GlobBuilder, GlobSet, GlobSetBuilder};
use grep_regex::RegexMatcherBuilder;
use grep_searcher::sinks::UTF8;
use grep_searcher::{BinaryDetection, Searcher, SearcherBuilder, Sink, SinkContext, SinkMatch};
use ignore::gitignore::{Gitignore, GitignoreBuilder};
use ignore::{WalkBuilder, WalkState};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::UNIX_EPOCH;

const MAX_FILE_BYTES: u64 = 1024 * 1024;
const MAX_IGNORE_FILE_BYTES: u64 = 256 * 1024;
const IGNORE_FILE_NAMES: &[&str] = &[".aiexclude", ".cursorignore", ".pilotignore"];

const DEFAULT_SKIPPED_DIRS: &[&str] = &[
    ".git",
    ".idea",
    ".gradle",
    ".pilot",
    ".next",
    ".nuxt",
    ".turbo",
    ".cache",
    ".venv",
    "venv",
    "coverage",
    "__pycache__",
    "target",
    "build",
    "node_modules",
    "out",
    "dist",
];

const SAFE_ENV_TEMPLATES: &[&str] = &[
    ".env.example",
    ".env.sample",
    ".env.template",
    ".env.dist",
];

const SENSITIVE_EXACT_NAMES: &[&str] = &[
    ".env",
    ".netrc",
    ".npmrc",
    ".pypirc",
    ".git-credentials",
    "id_rsa",
    "id_ed25519",
    "id_ecdsa",
    "id_dsa",
    "authorized_keys",
];

const SENSITIVE_DIRECTORIES: &[&str] = &[".ssh", ".aws", ".gnupg"];

const SENSITIVE_EXTENSIONS: &[&str] = &[
    ".pem",
    ".key",
    ".p12",
    ".pfx",
    ".jks",
    ".keystore",
    ".kdbx",
];

const NON_SECRET_SOURCE_EXTENSIONS: &[&str] = &[
    ".java", ".kt", ".kts", ".groovy", ".scala", ".ts", ".tsx", ".mts", ".cts", ".js", ".jsx",
    ".mjs", ".cjs", ".py", ".go", ".rs", ".c", ".cc", ".cpp", ".h", ".hpp", ".cs", ".rb", ".php",
    ".swift", ".md", ".rst", ".adoc", ".html", ".htm", ".css", ".scss", ".less",
];

#[derive(Debug, Clone, Deserialize)]
pub struct SearchContentRequest {
    pub root: String,
    #[serde(default)]
    pub workspace_root: Option<String>,
    pub pattern: String,
    #[serde(default)]
    pub glob: Option<String>,
    #[serde(default)]
    pub context_lines: usize,
    #[serde(default = "default_content_limit")]
    pub limit: usize,
    #[serde(default)]
    pub skipped_dirs: Vec<String>,
}

fn default_content_limit() -> usize {
    200
}

#[derive(Debug, Clone, Serialize)]
pub struct ContentLine {
    pub path: String,
    pub line_number: u64,
    pub content: String,
    pub is_context: bool,
    pub separator_before: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct SearchContentResponse {
    pub lines: Vec<ContentLine>,
    pub truncated: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct SearchFilesRequest {
    pub root: String,
    #[serde(default)]
    pub workspace_root: Option<String>,
    pub pattern: String,
    #[serde(default)]
    pub glob: Option<String>,
    #[serde(default)]
    pub skipped_dirs: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct FileCountEntry {
    pub path: String,
    pub count: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct SearchFilesResponse {
    pub files: Vec<FileCountEntry>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct IdeSearchRequest {
    pub root: String,
    #[serde(default)]
    pub workspace_root: Option<String>,
    pub query: String,
    #[serde(default)]
    pub case_sensitive: bool,
    #[serde(default)]
    pub whole_word: bool,
    #[serde(default)]
    pub regex: bool,
    #[serde(default)]
    pub file_glob: Option<String>,
    #[serde(default = "default_ide_limit")]
    pub limit: usize,
    #[serde(default = "default_preview_radius")]
    pub preview_radius: usize,
    #[serde(default)]
    pub skipped_dirs: Vec<String>,
    #[serde(default)]
    pub respect_git_ignore: bool,
}

fn default_ide_limit() -> usize {
    120
}

fn default_preview_radius() -> usize {
    2
}

#[derive(Debug, Clone, Serialize)]
pub struct IdeMatch {
    pub path: String,
    pub line: usize,
    pub column: usize,
    pub match_length: usize,
    pub line_text: String,
    pub before_lines: Vec<String>,
    pub after_lines: Vec<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct IdeSearchResponse {
    pub total_matches: usize,
    pub file_count: usize,
    pub truncated: bool,
    pub items: Vec<IdeMatch>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct GlobFilesRequest {
    pub root: String,
    #[serde(default)]
    pub workspace_root: Option<String>,
    pub pattern: String,
    #[serde(default = "default_glob_limit")]
    pub limit: usize,
    #[serde(default)]
    pub skipped_dirs: Vec<String>,
}

fn default_glob_limit() -> usize {
    200
}

#[derive(Debug, Clone, Serialize)]
pub struct GlobFileEntry {
    pub path: String,
    pub modified_millis: i64,
}

#[derive(Debug, Clone, Serialize)]
pub struct GlobFilesResponse {
    pub files: Vec<GlobFileEntry>,
    pub truncated: bool,
}

/// Fail-closed sensitive path & `.aiexclude`/`.cursorignore`/`.pilotignore` filter matching Java `SensitiveFileGuard`.
#[derive(Clone)]
struct SensitiveWorkspaceFilter {
    workspace_root: PathBuf,
    ignore_matcher: Option<Gitignore>,
}

impl SensitiveWorkspaceFilter {
    fn load(workspace_root: &Path) -> Self {
        let canon = std::fs::canonicalize(workspace_root).unwrap_or_else(|_| workspace_root.to_path_buf());
        let mut builder = GitignoreBuilder::new(&canon);
        let mut added = false;
        for file_name in IGNORE_FILE_NAMES {
            let ignore_file = canon.join(file_name);
            let Ok(meta) = std::fs::symlink_metadata(&ignore_file) else {
                continue;
            };
            if meta.file_type().is_symlink() || !meta.is_file() || meta.len() > MAX_IGNORE_FILE_BYTES {
                continue;
            }
            if builder.add(&ignore_file).is_none() {
                added = true;
            }
        }
        let ignore_matcher = if added { builder.build().ok() } else { None };
        Self {
            workspace_root: canon,
            ignore_matcher,
        }
    }

    fn is_blocked(&self, path: &Path, is_dir: bool) -> bool {
        let rel_owned = if let Ok(r) = path.strip_prefix(&self.workspace_root) {
            r.to_string_lossy().replace('\\', "/")
        } else {
            let canon = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
            canon
                .strip_prefix(&self.workspace_root)
                .unwrap_or(&canon)
                .to_string_lossy()
                .replace('\\', "/")
        };
        let rel_str = rel_owned.as_str();

        if is_dir {
            if is_builtin_sensitive_dir(rel_str) {
                return true;
            }
        } else if is_builtin_sensitive_path(rel_str) {
            return true;
        }

        if let Some(matcher) = &self.ignore_matcher {
            let check_path = self.workspace_root.join(rel_str);
            if matcher.matched_path_or_any_parents(&check_path, is_dir).is_ignore() {
                return true;
            }
        }
        false
    }
}

fn is_builtin_sensitive_dir(raw_path: &str) -> bool {
    let lower = raw_path.trim().replace('\\', "/").to_ascii_lowercase();
    lower
        .trim_end_matches('/')
        .split('/')
        .any(|seg| SENSITIVE_DIRECTORIES.contains(&seg))
}

fn is_builtin_sensitive_path(raw_path: &str) -> bool {
    let lower = raw_path.trim().replace('\\', "/").to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    if lower
        .split('/')
        .any(|seg| SENSITIVE_DIRECTORIES.contains(&seg))
    {
        return true;
    }
    let name = lower.rsplit('/').next().unwrap_or("");
    if name.is_empty() || SAFE_ENV_TEMPLATES.contains(&name) {
        return false;
    }
    if SENSITIVE_EXACT_NAMES.contains(&name) || name.starts_with(".env.") {
        return true;
    }
    if SENSITIVE_EXTENSIONS.iter().any(|ext| name.ends_with(ext)) {
        return true;
    }
    if NON_SECRET_SOURCE_EXTENSIONS
        .iter()
        .any(|ext| name.ends_with(ext))
    {
        return false;
    }
    name.contains("credentials") || name.contains("secret")
}

struct GlobFilter {
    glob_set: Option<GlobSet>,
    negated: bool,
    substring_lower: Option<String>,
}

impl GlobFilter {
    fn compile(pattern: Option<&str>, case_insensitive: bool, allow_substring: bool) -> Result<Self, String> {
        let Some(raw) = pattern.map(str::trim).filter(|s| !s.is_empty()) else {
            return Ok(Self {
                glob_set: None,
                negated: false,
                substring_lower: None,
            });
        };
        let (negated, body) = if let Some(rest) = raw.strip_prefix('!') {
            (true, rest.trim())
        } else {
            (false, raw)
        };
        if body.is_empty() {
            return Ok(Self {
                glob_set: None,
                negated: false,
                substring_lower: None,
            });
        }
        let has_meta = body.contains('*') || body.contains('?') || body.contains('[') || body.contains('{');
        if allow_substring && !has_meta {
            return Ok(Self {
                glob_set: None,
                negated,
                substring_lower: Some(body.to_ascii_lowercase()),
            });
        }
        let mut builder = GlobSetBuilder::new();
        let normalized = body.replace('\\', "/");
        let glob = GlobBuilder::new(&normalized)
            .case_insensitive(case_insensitive)
            .build()
            .map_err(|e| format!("Invalid glob: {e}"))?;
        builder.add(glob);
        if !normalized.contains('/') && !normalized.starts_with("**/") {
            if let Ok(nested) = GlobBuilder::new(&format!("**/{normalized}"))
                .case_insensitive(case_insensitive)
                .build()
            {
                builder.add(nested);
            }
        }
        let set = builder
            .build()
            .map_err(|e| format!("Invalid glob set: {e}"))?;
        Ok(Self {
            glob_set: Some(set),
            negated,
            substring_lower: None,
        })
    }

    fn matches(&self, rel: &str, fname: &str) -> bool {
        if let Some(sub) = &self.substring_lower {
            let hit = rel.to_ascii_lowercase().contains(sub) || fname.to_ascii_lowercase().contains(sub);
            return if self.negated { !hit } else { hit };
        }
        let Some(gs) = &self.glob_set else {
            return true;
        };
        let hit = gs.is_match(rel) || gs.is_match(fname);
        if self.negated { !hit } else { hit }
    }
}

fn build_skip_set(extra: &[String]) -> HashSet<String> {
    let mut set: HashSet<String> = DEFAULT_SKIPPED_DIRS.iter().map(|s| s.to_string()).collect();
    for s in extra {
        if !s.trim().is_empty() {
            set.insert(s.trim().to_string());
        }
    }
    set
}

fn to_rel_slash(base: &Path, path: &Path) -> String {
    path.strip_prefix(base)
        .unwrap_or(path)
        .to_string_lossy()
        .replace('\\', "/")
}

fn resolve_workspace_root(base: &Path, workspace_root: Option<&str>) -> PathBuf {
    workspace_root
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            if base.is_file() {
                base.parent().unwrap_or(base).to_path_buf()
            } else {
                base.to_path_buf()
            }
        })
}

fn parallel_threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get().clamp(2, 8))
        .unwrap_or(4)
}

struct BatchFlusher<T> {
    buf: Vec<T>,
    target: Arc<Mutex<Vec<T>>>,
}

impl<T> BatchFlusher<T> {
    fn new(target: Arc<Mutex<Vec<T>>>) -> Self {
        Self {
            buf: Vec::with_capacity(64),
            target,
        }
    }

    fn push(&mut self, item: T) {
        self.buf.push(item);
        if self.buf.len() >= 128 {
            self.flush();
        }
    }

    fn flush(&mut self) {
        if self.buf.is_empty() {
            return;
        }
        if let Ok(mut guard) = self.target.lock() {
            guard.append(&mut self.buf);
        }
    }
}

impl<T> Drop for BatchFlusher<T> {
    fn drop(&mut self) {
        self.flush();
    }
}

fn collect_candidate_files(
    base_canon: &Path,
    filter: &SensitiveWorkspaceFilter,
    glob: &GlobFilter,
    skip_dirs: &HashSet<String>,
    respect_git_ignore: bool,
) -> Vec<PathBuf> {
    if base_canon.is_file() {
        if filter.is_blocked(base_canon, false) {
            return Vec::new();
        }
        return vec![base_canon.to_path_buf()];
    }
    let mut walker = WalkBuilder::new(base_canon);
    walker
        .threads(parallel_threads())
        .hidden(false)
        .follow_links(false)
        .require_git(false)
        .git_ignore(respect_git_ignore)
        .git_global(false)
        .git_exclude(respect_git_ignore)
        .parents(respect_git_ignore)
        .max_filesize(Some(MAX_FILE_BYTES));

    let collected = Arc::new(Mutex::new(Vec::<PathBuf>::new()));
    let base_for_walk = Arc::new(base_canon.to_path_buf());
    let skip_arc = Arc::new(skip_dirs.clone());
    let filter_arc = Arc::new(filter.clone());
    let glob_ref = glob;

    walker.build_parallel().run(|| {
        let mut flusher = BatchFlusher::new(Arc::clone(&collected));
        let base_for_walk = Arc::clone(&base_for_walk);
        let skip_arc = Arc::clone(&skip_arc);
        let filter_arc = Arc::clone(&filter_arc);
        Box::new(move |entry_res| {
            let Ok(entry) = entry_res else {
                return WalkState::Continue;
            };
            if entry.depth() == 0 {
                return WalkState::Continue;
            }
            let is_dir = entry.file_type().map(|ft| ft.is_dir()).unwrap_or(false);
            if is_dir {
                if let Some(name) = entry.file_name().to_str() {
                    if skip_arc.contains(name) {
                        return WalkState::Skip;
                    }
                }
                if filter_arc.is_blocked(entry.path(), true) {
                    return WalkState::Skip;
                }
                return WalkState::Continue;
            }
            if !entry.file_type().map(|ft| ft.is_file()).unwrap_or(false) {
                return WalkState::Continue;
            }
            let path = entry.into_path();
            if filter_arc.is_blocked(&path, false) {
                return WalkState::Continue;
            }
            let rel = to_rel_slash(&base_for_walk, &path);
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if glob_ref.matches(&rel, fname) {
                flusher.push(path);
            }
            WalkState::Continue
        })
    });

    let mut files = Arc::try_unwrap(collected)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_default();
    files.sort();
    files
}

struct ContentCollector {
    rel_path: String,
    limit: usize,
    out: Vec<ContentLine>,
    pending_sep: bool,
    truncated: bool,
}

impl Sink for ContentCollector {
    type Error = io::Error;

    fn matched(&mut self, _searcher: &Searcher, mat: &SinkMatch<'_>) -> Result<bool, io::Error> {
        if self.out.len() >= self.limit {
            self.truncated = true;
            return Ok(false);
        }
        let text = String::from_utf8_lossy(mat.bytes())
            .trim_end_matches(&['\r', '\n'][..])
            .to_string();
        let line_number = mat.line_number().unwrap_or(0);
        self.out.push(ContentLine {
            path: self.rel_path.clone(),
            line_number,
            content: text,
            is_context: false,
            separator_before: self.pending_sep,
        });
        self.pending_sep = false;
        Ok(self.out.len() < self.limit)
    }

    fn context(&mut self, _searcher: &Searcher, ctx: &SinkContext<'_>) -> Result<bool, io::Error> {
        if self.out.len() >= self.limit {
            self.truncated = true;
            return Ok(false);
        }
        let text = String::from_utf8_lossy(ctx.bytes())
            .trim_end_matches(&['\r', '\n'][..])
            .to_string();
        let line_number = ctx.line_number().unwrap_or(0);
        self.out.push(ContentLine {
            path: self.rel_path.clone(),
            line_number,
            content: text,
            is_context: true,
            separator_before: self.pending_sep,
        });
        self.pending_sep = false;
        Ok(self.out.len() < self.limit)
    }

    fn context_break(&mut self, _searcher: &Searcher) -> Result<bool, io::Error> {
        if !self.out.is_empty() {
            self.pending_sep = true;
        }
        Ok(true)
    }
}

pub fn search_content(req: &SearchContentRequest) -> Result<SearchContentResponse, String> {
    let raw_base = PathBuf::from(&req.root);
    if !raw_base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let base = std::fs::canonicalize(&raw_base).unwrap_or(raw_base);
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws);
    let matcher = Arc::new(
        RegexMatcherBuilder::new()
            .build(&req.pattern)
            .map_err(|e| format!("Invalid regex: {e}"))?,
    );
    let glob = GlobFilter::compile(req.glob.as_deref(), false, false)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let limit = req.limit.clamp(1, 2000);
    let ctx_lines = req.context_lines.min(5);

    if base.is_file() {
        if filter.is_blocked(&base, false) {
            return Ok(SearchContentResponse {
                lines: Vec::new(),
                truncated: false,
            });
        }
        let mut searcher = SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(b'\x00'))
            .line_number(true)
            .before_context(ctx_lines)
            .after_context(ctx_lines)
            .build();
        let rel = base
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut collector = ContentCollector {
            rel_path: rel,
            limit: limit + 1,
            out: Vec::new(),
            pending_sep: false,
            truncated: false,
        };
        let _ = searcher.search_path(&*matcher, &base, &mut collector);
        let truncated = collector.out.len() > limit || collector.truncated;
        collector.out.truncate(limit);
        return Ok(SearchContentResponse {
            lines: collector.out,
            truncated,
        });
    }

    let mut walker = WalkBuilder::new(&base);
    walker
        .threads(parallel_threads())
        .hidden(false)
        .follow_links(false)
        .require_git(false)
        .git_ignore(true)
        .git_global(false)
        .git_exclude(true)
        .parents(true)
        .max_filesize(Some(MAX_FILE_BYTES));

    let buckets = Arc::new(Mutex::new(Vec::<(String, Vec<ContentLine>)>::new()));
    let found_total = Arc::new(AtomicUsize::new(0));
    let any_truncated = Arc::new(AtomicBool::new(false));
    let base_arc = Arc::new(base);
    let skip_arc = Arc::new(skip);
    let filter_arc = Arc::new(filter);
    let glob_ref = &glob;

    walker.build_parallel().run(|| {
        let mut flusher = BatchFlusher::new(Arc::clone(&buckets));
        let found_total = Arc::clone(&found_total);
        let any_truncated = Arc::clone(&any_truncated);
        let base_arc = Arc::clone(&base_arc);
        let skip_arc = Arc::clone(&skip_arc);
        let filter_arc = Arc::clone(&filter_arc);
        let matcher = Arc::clone(&matcher);
        let mut searcher = SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(b'\x00'))
            .line_number(true)
            .before_context(ctx_lines)
            .after_context(ctx_lines)
            .build();
        Box::new(move |entry_res| {
            if found_total.load(Ordering::Relaxed) > limit {
                any_truncated.store(true, Ordering::Relaxed);
                return WalkState::Quit;
            }
            let Ok(entry) = entry_res else {
                return WalkState::Continue;
            };
            if entry.depth() == 0 {
                return WalkState::Continue;
            }
            let is_dir = entry.file_type().map(|ft| ft.is_dir()).unwrap_or(false);
            if is_dir {
                if let Some(name) = entry.file_name().to_str() {
                    if skip_arc.contains(name) {
                        return WalkState::Skip;
                    }
                }
                if filter_arc.is_blocked(entry.path(), true) {
                    return WalkState::Skip;
                }
                return WalkState::Continue;
            }
            if !entry.file_type().map(|ft| ft.is_file()).unwrap_or(false) {
                return WalkState::Continue;
            }
            let path = entry.into_path();
            if filter_arc.is_blocked(&path, false) {
                return WalkState::Continue;
            }
            let rel = to_rel_slash(&base_arc, &path);
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if !glob_ref.matches(&rel, fname) {
                return WalkState::Continue;
            }
            let mut collector = ContentCollector {
                rel_path: rel.clone(),
                limit: limit + 1,
                out: Vec::new(),
                pending_sep: false,
                truncated: false,
            };
            let _ = searcher.search_path(&*matcher, &path, &mut collector);
            if collector.truncated {
                any_truncated.store(true, Ordering::Relaxed);
            }
            if !collector.out.is_empty() {
                found_total.fetch_add(collector.out.len(), Ordering::Relaxed);
                flusher.push((rel, collector.out));
            }
            WalkState::Continue
        })
    });

    let mut per_file = Arc::try_unwrap(buckets)
        .map(|m| m.into_inner().unwrap_or_default())
        .unwrap_or_default();
    per_file.sort_by(|a, b| a.0.cmp(&b.0));

    let mut all_lines = Vec::new();
    let mut truncated = any_truncated.load(Ordering::Relaxed);
    for (_, mut lines) in per_file {
        if all_lines.len() >= limit {
            truncated = true;
            break;
        }
        if !all_lines.is_empty() && ctx_lines > 0 {
            if let Some(first) = lines.first_mut() {
                first.separator_before = true;
            }
        }
        let remaining = limit - all_lines.len();
        if lines.len() > remaining {
            truncated = true;
            lines.truncate(remaining);
        }
        all_lines.extend(lines);
    }

    Ok(SearchContentResponse {
        lines: all_lines,
        truncated,
    })
}

pub fn search_files(req: &SearchFilesRequest) -> Result<SearchFilesResponse, String> {
    let raw_base = PathBuf::from(&req.root);
    if !raw_base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let base = std::fs::canonicalize(&raw_base).unwrap_or(raw_base);
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws);
    let matcher = RegexMatcherBuilder::new()
        .build(&req.pattern)
        .map_err(|e| format!("Invalid regex: {e}"))?;
    let glob = GlobFilter::compile(req.glob.as_deref(), false, false)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &filter, &glob, &skip, true);

    let mut searcher = SearcherBuilder::new()
        .binary_detection(BinaryDetection::quit(b'\x00'))
        .line_number(true)
        .build();

    let mut counts: BTreeMap<String, usize> = BTreeMap::new();
    for file in files {
        let mut count = 0usize;
        let _ = searcher.search_path(
            &matcher,
            &file,
            UTF8(|_, _| {
                count += 1;
                Ok(true)
            }),
        );
        if count > 0 {
            let rel = if base.is_file() {
                file.file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .unwrap_or_default()
            } else {
                to_rel_slash(&base, &file)
            };
            *counts.entry(rel).or_insert(0) += count;
        }
    }

    let mut entries: Vec<FileCountEntry> = counts
        .into_iter()
        .map(|(path, count)| FileCountEntry { path, count })
        .collect();
    entries.sort_by(|a, b| b.count.cmp(&a.count).then_with(|| a.path.cmp(&b.path)));
    Ok(SearchFilesResponse { files: entries })
}

fn is_ident_word_char(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_' || ch == '$'
}

fn has_word_boundaries(line: &str, byte_start: usize, byte_end: usize) -> bool {
    let left_ok = line[..byte_start]
        .chars()
        .next_back()
        .is_none_or(|c| !is_ident_word_char(c));
    let right_ok = line[byte_end..]
        .chars()
        .next()
        .is_none_or(|c| !is_ident_word_char(c));
    left_ok && right_ok
}

pub fn search_ide(req: &IdeSearchRequest) -> Result<IdeSearchResponse, String> {
    let raw_base = PathBuf::from(&req.root);
    if !raw_base.exists() {
        return Err(format!("Path does not exist: {}", req.root));
    }
    let base = std::fs::canonicalize(&raw_base).unwrap_or(raw_base);
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws);
    let pattern = if req.regex {
        req.query.clone()
    } else {
        regex_escape(&req.query)
    };
    let matcher = RegexMatcherBuilder::new()
        .case_insensitive(!req.case_sensitive)
        .build(&pattern)
        .map_err(|e| format!("Invalid regex: {e}"))?;
    let glob = GlobFilter::compile(req.file_glob.as_deref(), true, true)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &filter, &glob, &skip, req.respect_git_ignore);

    let limit = req.limit.clamp(1, 300);
    let radius = req.preview_radius.min(5);
    let mut items = Vec::new();
    let mut matched_files = 0usize;
    let mut truncated = false;

    for file in files {
        if items.len() >= limit {
            truncated = true;
            break;
        }
        let fname = file.file_name().and_then(|n| n.to_str()).unwrap_or("");
        if fname.ends_with(".min.js") || fname.ends_with(".min.css") {
            continue;
        }
        let Ok(bytes) = std::fs::read(&file) else {
            continue;
        };
        if bytes.len() > 512 * 1024 || bytes.iter().take(4096).any(|&b| b == 0) {
            continue;
        }
        let Ok(content) = String::from_utf8(bytes) else {
            continue;
        };
        let rel = to_rel_slash(&base, &file);
        let lines: Vec<&str> = content.lines().collect();
        let before_count = items.len();
        let mut per_file = 0usize;

        for (idx, line) in lines.iter().enumerate() {
            if line.is_empty() {
                continue;
            }
            let mut cursor = 0usize;
            while cursor <= line.len() {
                let slice = &line.as_bytes()[cursor..];
                let Ok(Some(m)) = grep_matcher::Matcher::find(&matcher, slice) else {
                    break;
                };
                let byte_start = cursor + m.start();
                let byte_end = cursor + m.end();
                if !req.whole_word || has_word_boundaries(line, byte_start, byte_end) {
                    if items.len() >= limit || per_file >= 40 {
                        truncated = true;
                        break;
                    }
                    let col_chars = line[..byte_start].chars().count() + 1;
                    let len_chars = line[byte_start..byte_end].chars().count().max(1);
                    let before_from = idx.saturating_sub(radius);
                    let after_to = (idx + 1 + radius).min(lines.len());
                    items.push(IdeMatch {
                        path: rel.clone(),
                        line: idx + 1,
                        column: col_chars,
                        match_length: len_chars,
                        line_text: truncate_line(line, 240),
                        before_lines: lines[before_from..idx]
                            .iter()
                            .map(|s| truncate_line(s, 240))
                            .collect(),
                        after_lines: lines[(idx + 1)..after_to]
                            .iter()
                            .map(|s| truncate_line(s, 240))
                            .collect(),
                    });
                    per_file += 1;
                }
                let step = m.end().max(m.start() + 1);
                cursor += step;
                while cursor < line.len() && !line.is_char_boundary(cursor) {
                    cursor += 1;
                }
            }
            if items.len() >= limit || per_file >= 40 {
                break;
            }
        }
        if items.len() > before_count {
            matched_files += 1;
        }
    }

    Ok(IdeSearchResponse {
        total_matches: items.len(),
        file_count: matched_files,
        truncated,
        items,
    })
}

pub fn glob_files(req: &GlobFilesRequest) -> Result<GlobFilesResponse, String> {
    let raw_base = PathBuf::from(&req.root);
    if !raw_base.is_dir() {
        return Err(format!("Not a directory: {}", req.root));
    }
    let base = std::fs::canonicalize(&raw_base).unwrap_or(raw_base);
    let ws = resolve_workspace_root(&base, req.workspace_root.as_deref());
    let filter = SensitiveWorkspaceFilter::load(&ws);
    let glob = GlobFilter::compile(Some(&req.pattern), false, false)?;
    let skip = build_skip_set(&req.skipped_dirs);
    let files = collect_candidate_files(&base, &filter, &glob, &skip, true);

    let limit = req.limit.clamp(1, 1000);
    let mut entries: Vec<GlobFileEntry> = files
        .into_iter()
        .map(|p| {
            let modified_millis = std::fs::metadata(&p)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_millis() as i64)
                .unwrap_or(0);
            GlobFileEntry {
                path: to_rel_slash(&base, &p),
                modified_millis,
            }
        })
        .collect();

    entries.sort_by(|a, b| {
        b.modified_millis
            .cmp(&a.modified_millis)
            .then_with(|| a.path.cmp(&b.path))
    });
    let truncated = entries.len() > limit;
    if truncated {
        entries.truncate(limit);
    }
    Ok(GlobFilesResponse {
        files: entries,
        truncated,
    })
}

fn regex_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 8);
    for ch in input.chars() {
        if matches!(
            ch,
            '\\' | '.' | '+' | '*' | '?' | '(' | ')' | '|' | '[' | ']' | '{' | '}' | '^' | '$'
        ) {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

fn truncate_line(line: &str, max_chars: usize) -> String {
    let trimmed = line.replace('\t', "  ");
    let mut out = String::new();
    for (i, ch) in trimmed.chars().enumerate() {
        if i >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn filters_sensitive_and_pilotignore_before_applying_limit() {
        let dir = std::env::temp_dir().join(format!("pilot-search-sec-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(dir.join("src")).unwrap();
        fs::create_dir_all(dir.join("vault")).unwrap();
        fs::create_dir_all(dir.join("gen")).unwrap();
        fs::write(dir.join(".gitignore"), "gen/\n").unwrap();
        fs::write(dir.join(".pilotignore"), "vault/\n").unwrap();
        // 250 lines in sensitive .env and pilotignored vault/ must NEVER consume limit or trigger truncated=true
        let spam = "NEEDLE_TOKEN\n".repeat(250);
        fs::write(dir.join(".env"), &spam).unwrap();
        fs::write(dir.join("vault/secret.txt"), &spam).unwrap();
        fs::write(dir.join("gen/Generated.java"), "class Generated { void NEEDLE_TOKEN() {} }\n").unwrap();
        fs::write(dir.join("src/App.java"), "class App {\n  void NEEDLE_TOKEN() {}\n}\n").unwrap();

        let content = search_content(&SearchContentRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "NEEDLE_TOKEN".to_string(),
            glob: None,
            context_lines: 0,
            limit: 10,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(!content.truncated);
        assert_eq!(content.lines.len(), 1);
        assert_eq!(content.lines[0].path, "src/App.java");

        let ide = search_ide(&IdeSearchRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            query: "NEEDLE_TOKEN".to_string(),
            case_sensitive: true,
            whole_word: true,
            regex: false,
            file_glob: Some("App".to_string()),
            limit: 10,
            preview_radius: 1,
            skipped_dirs: vec![],
            respect_git_ignore: false,
        })
        .unwrap();
        assert!(!ide.truncated);
        assert_eq!(ide.total_matches, 1);
        assert_eq!(ide.items[0].path, "src/App.java");

        let counts = search_files(&SearchFilesRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "NEEDLE_TOKEN".to_string(),
            glob: Some("!*Test.java".to_string()),
            skipped_dirs: vec![],
        })
        .unwrap();
        assert_eq!(counts.files.len(), 1);
        assert_eq!(counts.files[0].path, "src/App.java");

        let globs = glob_files(&GlobFilesRequest {
            root: dir.to_string_lossy().to_string(),
            workspace_root: Some(dir.to_string_lossy().to_string()),
            pattern: "**/*".to_string(),
            limit: 50,
            skipped_dirs: vec![],
        })
        .unwrap();
        assert!(globs.files.iter().any(|f| f.path == "src/App.java"));
        assert!(!globs.files.iter().any(|f| f.path == ".env" || f.path.starts_with("vault/")));

        let _ = fs::remove_dir_all(&dir);
    }
}
